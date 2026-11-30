package app.smallthingz.alldoc.engine

import android.graphics.Color
import android.graphics.pdf.PdfDocument as PdfWriter
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.BuildConfig
import app.smallthingz.alldoc.pdf.PdfDocument
import app.smallthingz.alldoc.ui.writeReaderPdf
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReaderTimingTest {
    @Test fun alternatingPdfPageAspectsWorkload() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val file = File.createTempFile("reader-aspects-", ".pdf", instrumentation.targetContext.cacheDir)
        try {
            val writer = PdfWriter()
            try {
                writer.finishPage(writer.startPage(PdfWriter.PageInfo.Builder(480, 720, 0).create()))
                writer.finishPage(writer.startPage(PdfWriter.PageInfo.Builder(840, 420, 1).create()))
                file.outputStream().use(writer::writeTo)
            } finally { writer.close() }
            PdfDocument.open(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), file.name).use { pdf ->
                val signal = CancellationSignal()
                val expected = floatArrayOf(1.5f, 0.5f)
                assertEquals(expected.size, pdf.pageCount)
                for (index in expected.indices) assertEquals(expected[index], pdf.pageAspect(index, signal), 0f)

                val repetitions = 1_000
                val results = FloatArray(repetitions * expected.size)
                val started = SystemClock.elapsedRealtimeNanos()
                for (query in results.indices) results[query] = pdf.pageAspect(query % expected.size, signal)
                val elapsedNanos = SystemClock.elapsedRealtimeNanos() - started
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("stream", "[reader-timing] workload=alternatingPdfPageAspects " +
                        "reps=$repetitions queries=${results.size} elapsedNanos=$elapsedNanos\n")
                })
                for (query in results.indices) assertEquals(expected[query % expected.size], results[query], 0f)

                signal.cancel()
                for (index in expected.indices) {
                    assertThrows(OperationCanceledException::class.java) { pdf.pageAspect(index, signal) }
                }
                val recoverySignal = CancellationSignal()
                for (index in expected.indices) assertEquals(expected[index], pdf.pageAspect(index, recoverySignal), 0f)
            }
        } finally { file.delete() }
    }

    @Test fun observationDoesNotExposePayloadOrRepeatNullResults() {
        val lines = ArrayList<String>()
        var tick = 0L
        val timing = ReaderTiming(ReaderTiming.Origin.SOURCE, { tick.also { tick += 1_000 } }, lines::add)
        val payload = "private document body and content://private/source"
        assertSame(payload, timing.complete(CancellationSignal()) {
            it?.mark(ReaderTiming.Stage.SNAPSHOT_READY)
            payload
        })
        assertEquals(3, lines.size)
        assertTrue(lines.all { it.matches(Regex("job=\\d+ origin=SOURCE phase=[A-Z_]+ elapsedUs=\\d+")) })
        assertTrue(lines.none { it.contains(payload) })
        assertTrue(lines.last().contains("phase=PREPARED"))
        var calls = 0
        assertNull(timing.complete(CancellationSignal()) { calls++; null })
        assertEquals(1, calls)
    }

    @Test fun observerAndClockFailuresCannotReplacePreparationOutcome() {
        for (diagnosticFailure in listOf(IllegalStateException("observer"), OutOfMemoryError("observer"))) {
            for (clockFails in listOf(false, true)) {
                val timing = ReaderTiming(ReaderTiming.Origin.INDEXED,
                    clock = { if (clockFails) throw diagnosticFailure else 1L },
                    emit = { throw diagnosticFailure })
                val result = Any()
                assertSame(result, timing.complete(CancellationSignal()) { result })
                val failure = IOException("original failure")
                val cleanup = IOException("existing cleanup failure")
                failure.addSuppressed(cleanup)
                val caught = try { timing.complete(CancellationSignal()) { throw failure }; null }
                    catch (actual: Throwable) { actual }
                assertSame(failure, caught)
                assertArrayEquals(arrayOf(cleanup), failure.suppressed)
            }
        }
        checkOpenStageFailures()
        checkPdfEngineStageFailures()
    }

    private fun checkOpenStageFailures() {
        val epoch = 7L
        val expectedHash = "a".repeat(64)
        val phase = ReaderTiming.Open.Phase.PREPARE
        for (cancel in listOf(false, true)) {
            val observation = ReaderTiming.Open(epoch, expectedHash)
            assertFalse(observation.acceptEpoch(epoch - 1))
            assertTrue(observation.acceptEpoch(epoch))
            assertFalse(observation.acceptEpoch(epoch))
            val signal = CancellationSignal()
            val original = IOException("private source failure")
            val caught = assertThrows(IOException::class.java) {
                observation.measureOpenStage(phase, signal) {
                    if (cancel) signal.cancel()
                    throw original
                }
            }
            assertSame(original, caught)
            val expected = if (cancel) ReaderTiming.Open.Outcome.CANCELLED else ReaderTiming.Open.Outcome.FAILED
            observation.finish(expected)
            observation.finish(ReaderTiming.Open.Outcome.COMPLETE)
            observation.start(ReaderTiming.Open.Phase.PAGINATE)
            val result = requireNotNull(observation.snapshot(epoch))
            assertEquals(expected, result.outcome)
            assertNull(result.sourceMatched)
            val span = result.spans.single()
            assertEquals(phase, span.phase)
            assertEquals(expected, span.outcome)
            val end = requireNotNull(span.endNs)
            assertTrue(span.startNs <= end && end <= requireNotNull(result.finishedNs))
            assertNull(observation.snapshot(epoch + 1))
        }

        val wrongSource = ReaderTiming.Open(epoch, expectedHash)
        assertTrue(wrongSource.acceptEpoch(epoch))
        wrongSource.admitSource("b".repeat(64))
        assertNull(wrongSource.snapshot(epoch))
    }

    private fun checkPdfEngineStageFailures() {
        val epoch = 8L
        val expectedHash = "a".repeat(64)
        val probe = ReaderTiming.Open.PdfEnginePhase.DOCUMENT_PROBE
        val font = ReaderTiming.Open.PdfEnginePhase.FONT_ADMISSION
        val platform = ReaderTiming.Open.PdfEnginePhase.PLATFORM_PDF_OPEN
        val complete = ReaderTiming.Open.Outcome.COMPLETE
        val failed = ReaderTiming.Open.Outcome.FAILED
        val cancelled = ReaderTiming.Open.Outcome.CANCELLED
        for ((cancel, failure, expected) in listOf(
            Triple(false, OperationCanceledException(), failed),
            Triple(true, OperationCanceledException(), cancelled),
            Triple(false, CancellationException(), failed),
            Triple(true, CancellationException(), failed),
            Triple(false, IOException("original font failure"), failed),
            Triple(true, IOException("original font failure"), failed),
        )) {
            val observation = ReaderTiming.Open(epoch, expectedHash)
            assertTrue(observation.acceptEpoch(epoch))
            var tick = 100L
            val lines = ArrayList<String>()
            val timing = ReaderTiming(ReaderTiming.Origin.SOURCE, { tick++ }, lines::add, observation)
            val signal = CancellationSignal()
            val probed = Any()
            assertSame(probed, timing.measurePdfEnginePhase(probe, signal) { probed })
            assertNull(requireNotNull(observation.snapshot(epoch)).pdfEngineSpans)
            assertTrue("Engine detail adds no log rows", lines.isEmpty())
            timing.confirmPdfEngineRoute()

            var calls = 0
            val actual = assertThrows(Throwable::class.java) {
                timing.complete(signal) { owned ->
                    owned.measurePdfEnginePhase(font, signal) {
                        calls++
                        if (cancel) signal.cancel()
                        throw failure
                    }
                }
            }
            assertSame(failure, actual)
            assertEquals(1, calls)
            assertEquals("Only the existing SOURCE marks emit rows", 2, lines.size)
            assertTrue(lines.last().contains("phase=$expected "))
            observation.finish(expected)
            val snapshot = requireNotNull(observation.snapshot(epoch))
            assertEquals(expected, snapshot.outcome)
            assertNull(snapshot.sourceMatched)
            assertEquals(listOf(
                ReaderTiming.Open.PdfEngineSpan(probe, 101L, 102L, complete),
                ReaderTiming.Open.PdfEngineSpan(font, 104L, 105L, expected),
            ), snapshot.pdfEngineSpans)
            assertNull(observation.snapshot(epoch + 1))
            timing.measurePdfEnginePhase(platform, signal) {}
            assertEquals(snapshot, observation.snapshot(epoch))
        }

        val laterCancelled = ReaderTiming.Open(epoch, expectedHash)
        assertTrue(laterCancelled.acceptEpoch(epoch))
        val laterLogs = ArrayList<String>()
        val laterTiming = ReaderTiming(ReaderTiming.Origin.SOURCE, emit = laterLogs::add, openObservation = laterCancelled)
        laterTiming.confirmPdfEngineRoute()
        val laterSignal = CancellationSignal()
        val laterFailure = OperationCanceledException()
        val completedValue = Any()
        assertSame(laterFailure, assertThrows(OperationCanceledException::class.java) {
            laterTiming.complete(laterSignal) { owned ->
                assertSame(completedValue, owned.measurePdfEnginePhase(platform, laterSignal) { completedValue })
                laterSignal.cancel()
                throw laterFailure
            }
        })
        assertTrue(laterLogs.last().contains("phase=$cancelled "))
        laterCancelled.finish(cancelled)
        val stopped = requireNotNull(laterCancelled.snapshot(epoch))
        assertEquals(cancelled, stopped.outcome)
        assertEquals(complete, requireNotNull(stopped.pdfEngineSpans).single().outcome)

        val wrongSource = ReaderTiming.Open(epoch, expectedHash)
        assertTrue(wrongSource.acceptEpoch(epoch))
        var clockReads = 0
        val timing = ReaderTiming(ReaderTiming.Origin.SOURCE, {
            if (++clockReads == 2) throw IllegalStateException("optional clock failure")
            clockReads.toLong()
        }, openObservation = wrongSource)
        timing.confirmPdfEngineRoute()
        val result = Any()
        assertSame(result, timing.measurePdfEnginePhase(platform, CancellationSignal()) { result })
        assertEquals(emptyList<ReaderTiming.Open.PdfEngineSpan>(), wrongSource.snapshot(epoch)?.pdfEngineSpans)
        timing.measurePdfEnginePhase(platform, CancellationSignal()) {}
        assertEquals(1, wrongSource.snapshot(epoch)?.pdfEngineSpans?.size)
        wrongSource.admitSource("b".repeat(64))
        assertNull(wrongSource.snapshot(epoch))

        var unownedReads = 0
        val unowned = ReaderTiming(ReaderTiming.Origin.SOURCE, { (++unownedReads).toLong() })
        assertSame(result, unowned.measurePdfEnginePhase(platform, CancellationSignal()) { result })
        assertEquals("Legacy logging alone must not take detail timestamps", 1, unownedReads)
    }

    @Test fun cancellationRequiresBothCancellationSignalAndCancellationFailure() {
        for ((cancelled, failure) in listOf(
            true to OperationCanceledException(), false to OperationCanceledException(), true to IOException("read failed"),
        )) {
            val signal = CancellationSignal().also { if (cancelled) it.cancel() }
            val lines = ArrayList<String>()
            val timing = ReaderTiming(ReaderTiming.Origin.SOURCE, { 1L }, lines::add)
            val caught = try { timing.complete(signal) { throw failure }; null } catch (actual: Throwable) { actual }
            assertSame(failure, caught)
            val expected = if (cancelled && failure is OperationCanceledException) "CANCELLED" else "FAILED"
            assertTrue(lines.last().contains("phase=$expected "))
        }
        val signal = CancellationSignal().also { it.cancel() }
        val lines = ArrayList<String>()
        val timing = ReaderTiming(ReaderTiming.Origin.SOURCE, { 1L }, lines::add)
        assertEquals("prepared", timing.complete(signal) { "prepared" })
        assertTrue(lines.last().contains("phase=PREPARED "))
    }

    @Test fun cancelledPdfBaseBeforeAdmissionLeavesTheFirstProbeArmed() {
        assumeTrue(BuildConfig.DEBUG && BuildConfig.READER_TIMING)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("cancelled-pdf-base-", ".pdf", context.cacheDir)
        try {
            writeReaderPdf(file, pages = 1)
            val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                .joinToString("") { "%02x".format(it) }
            val epoch = 1L
            val observation = requireNotNull(ReaderTiming.observeOpen(epoch, hash, captureFirstPdfBase = true))
            assertTrue(observation.acceptEpoch(epoch))
            val timing = ReaderTiming(ReaderTiming.Origin.SOURCE, emit = {}, openObservation = observation)
            timing.confirmPdfEngineRoute()
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            PdfDocument.openSnapshot(fd, file.name, null, CancellationSignal(), file, timing).use { pdf ->
                observation.admitSource(hash)
                observation.publishMetadata()
                observation.finish(ReaderTiming.Open.Outcome.COMPLETE)
                val cancelled = CancellationSignal().also { it.cancel() }
                assertThrows(OperationCanceledException::class.java) {
                    pdf.readerBase(0, 128, Color.BLACK, Color.WHITE, cancelled)
                }
                val base = pdf.readerBase(0, 128, Color.BLACK, Color.WHITE, CancellationSignal())
                try {
                    val sample = requireNotNull(observation.firstPdfBase(epoch, base.bitmap))
                    assertTrue(sample.probe.admitted && sample.probe.completed)
                    assertEquals(1, sample.probe.readerBaseCalls)
                } finally { base.bitmap.recycle() }
            }
        } finally { file.delete() }
    }
}
