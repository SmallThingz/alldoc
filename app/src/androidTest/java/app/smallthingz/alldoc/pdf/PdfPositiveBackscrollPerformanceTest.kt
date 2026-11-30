package app.smallthingz.alldoc.pdf

import android.graphics.Bitmap
import android.graphics.Color
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.engine.DocumentEngine
import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.engine.PdfReaderBase
import app.smallthingz.alldoc.engine.PdfReaderSource
import app.smallthingz.alldoc.engine.pdfReaderDisplay
import app.smallthingz.alldoc.sources.OwnedHeadlessGuard
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PdfPositiveBackscrollPerformanceTest {
    @Test(timeout = 20_000)
    fun appliedPagesRevisitAfterLiveRendererEviction() =
        measure(8, "appliedPagesRevisitAfterLiveRendererEviction",
            "c4b5555180ccee53fbb2164be3f0acfb9b71cd58a9956c4cd51f84f6c76a1cec")

    @Test(timeout = 20_000)
    fun twentyAppliedPagesRevisitBeyondTheBackingCount() =
        measure(20, "twentyAppliedPagesRevisitBeyondTheBackingCount",
            "8e39b04729a78b1399232a78d75884cca03690a6076250041c4e434557542b75")

    private fun measure(pageCount: Int, method: String, expectedSha: String) {
        OwnedHeadlessGuard.admitIfRequested("${javaClass.name}#$method")
        val label = if (pageCount == 8) "pdf-positive-backscroll" else "pdf-backing-count"
        fun emit(report: JSONObject) = this.emit(label, report)
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val signal = CancellationSignal()
        val guardDeadline = InstrumentationRegistry.getArguments().getString("alldocDeadlineElapsedMs")?.toLongOrNull()
        val allowedMs = minOf(15_000L, guardDeadline?.let { it - SystemClock.elapsedRealtime() - 2_000 } ?: 15_000L)
        require(allowedMs >= 8_000) { "Insufficient time for the PDF workload" }
        val input = File.createTempFile("pdf-positive-backscroll-", ".pdf", context.cacheDir)
        val timer = Executors.newSingleThreadScheduledExecutor()
        try {
            timer.schedule({ signal.cancel() }, allowedMs, TimeUnit.MILLISECONDS)
            input.writeBytes(fixture(pageCount))
            val sourceSha = sha(input)
            assertEquals(expectedSha, sourceSha)
            emit(JSONObject().put("phase", "start").put("sourceSha256", sourceSha)
                .put("targetApkSha256", sha(File(context.applicationInfo.sourceDir)))
                .put("testApkSha256", sha(File(inst.context.applicationInfo.sourceDir)))
                .put("pages", pageCount).put("width", 128).put("colors", "000000/ffffff")
                .put("nativeProducerInvocations", JSONObject.NULL))

            DocumentEngine.openSnapshot(context, input, input.name, "application/pdf", signal).use { session ->
                val display = requireNotNull(session.pdfReaderDisplay)
                assertEquals(pageCount, session.info.pageCount)
                var originalPageZero: PdfReaderSource? = null
                var revisitedPageZero: PdfReaderSource? = null

                fun phase(label: String, order: IntProgression) {
                    val rows = JSONArray()
                    val probes = if (PDF_COLD_PHASE_TRACE && pageCount == 8) ArrayList<PdfColdPhaseProbe>(8) else null
                    for (page in order) {
                        signal.throwIfCanceled()
                        assertEquals(1f, session.pageAspect(page, signal), 0f)
                        val probe = probes?.let { list -> PdfColdPhaseProbe(page, 128).also { list.add(it) } }
                        var elapsed = 0L
                        fun timedBase(): PdfReaderBase {
                            val before = SystemClock.elapsedRealtimeNanos()
                            try { return display.readerBase(page, 128, Color.BLACK, Color.WHITE, signal) }
                            finally { elapsed = SystemClock.elapsedRealtimeNanos() - before }
                        }
                        fun row(pagePassed: Boolean) = JSONObject().put("page", page).put("readerBaseNs", elapsed).apply {
                            if (probe != null) put("coldPhaseProbe", phaseRow(probe, pagePassed))
                        }
                        try {
                            val base = if (probe == null) timedBase() else PdfColdPhaseProbe.capture(probe, ::timedBase)
                            try {
                                assertTrue("Page $page must use an applied derivative", base.source.applied)
                                assertPixels(base.bitmap, page, pageCount)
                                if (page == 0) {
                                    if (originalPageZero == null) originalPageZero = base.source
                                    else revisitedPageZero = base.source
                                }
                            } finally { base.bitmap.recycle() }
                        } catch (failure: Throwable) {
                            if (probe != null) {
                                try {
                                    rows.put(row(pagePassed = false))
                                    emit(JSONObject().put("phase", label).put("complete", false).put("rows", rows))
                                } catch (reportFailure: Throwable) {
                                    if (reportFailure !== failure) failure.addSuppressed(reportFailure)
                                }
                            }
                            throw failure
                        }
                        rows.put(row(pagePassed = true))
                    }
                    assertEquals(sourceSha, sha(input))
                    emit(JSONObject().put("phase", label).put("rows", rows))
                    if (probes != null) assertPhases(label, probes)
                }

                val region = PageRegion(0f, 0f, 1f, 1f, 128, 128)
                phase("first", 0 until pageCount)
                val first = requireNotNull(originalPageZero)
                assertNull("Live renderer for the first base should be evicted", display.readerDetail(first, region, signal))
                phase("backscroll", pageCount - 1 downTo 0)
                val revisited = requireNotNull(revisitedPageZero)
                assertNotSame(first.selection, revisited.selection)
                assertNull("The first token must stay stale after reopen", display.readerDetail(first, region, signal))
                val detail = requireNotNull(display.readerDetail(revisited, region, signal))
                try { assertPixels(detail, 0, pageCount) } finally { detail.recycle() }
                phase("forward", 0 until pageCount)
                assertEquals(sourceSha, sha(input))
            }
        } finally {
            timer.shutdownNow()
            assertTrue(!input.exists() || input.delete())
        }
        emit(JSONObject().put("phase", "final").put("complete", true))
    }

    private fun phaseRow(probe: PdfColdPhaseProbe, pagePassed: Boolean): JSONObject {
        val stages = JSONObject()
        for (stage in PdfColdStage.entries) {
            stages.put(stage.traceName, JSONObject()
                .put("attempts", probe.attempts(stage)).put("completed", probe.completions(stage))
                .put("elapsedNs", probe.elapsedNs(stage) ?: JSONObject.NULL))
        }
        val native = probe.nativePhases?.takeIf { probe.readerBaseCalls == 1 && probe.nativeRecordsSeen == 1 }?.let {
            JSONObject().put("page", it.page).put("loadNs", it.loadNs)
                .put("eligibilityNs", it.eligibilityNs).put("outputNs", it.outputNs)
        }
        val wait = probe.waitParts?.takeIf { pagePassed && probe.completed && probe.readerBaseCalls == 1 }?.let {
            JSONObject().put("dispatchNs", it.dispatchNs).put("blockingWaitNs", it.blockingWaitNs)
                .put("acceptanceNs", it.acceptanceNs)
        }
        return JSONObject().put("waitRecords", probe.waitRecords).put("waitParts", wait ?: JSONObject.NULL)
            .put("readerBaseCalls", probe.readerBaseCalls).put("admitted", probe.admitted)
            .put("completed", probe.completed).put("width", probe.width).put("stages", stages)
            .put("nativeRecordsSeen", probe.nativeRecordsSeen).put("nativePhases", native ?: JSONObject.NULL)
    }

    private fun assertPhases(visit: String, probes: List<PdfColdPhaseProbe>) {
        val first = visit == "first"
        val nativeStages = listOf(PdfColdStage.SLOT, PdfColdStage.PREPARE_INPUT, PdfColdStage.START_PROCESS,
            PdfColdStage.WAIT_FOR_CHILD, PdfColdStage.ADMIT_RECEIPT)
        assertEquals(8, probes.size)
        for (probe in probes) {
            val call = "$visit page ${probe.page}"
            assertEquals(call, 1, probe.readerBaseCalls)
            assertTrue(call, probe.admitted && probe.completed)
            fun stageCount(stage: PdfColdStage, expected: Int) {
                val description = "$call ${stage.traceName}"
                assertEquals(description, expected, probe.attempts(stage))
                assertEquals(description, expected, probe.completions(stage))
            }
            for (stage in nativeStages) stageCount(stage, if (first) 1 else 0)
            assertEquals(call, if (first) 1 else 0, probe.nativeRecordsSeen)
            if (first) assertEquals(call, probe.page, requireNotNull(probe.nativePhases).page)
            else assertNull(call, probe.nativePhases)
            assertEquals(call, if (first) 1 else 0, probe.waitRecords)
            if (first) {
                val parts = requireNotNull(probe.waitParts)
                assertTrue(call, parts.dispatchNs + parts.blockingWaitNs + parts.acceptanceNs <=
                    requireNotNull(probe.elapsedNs(PdfColdStage.WAIT_FOR_CHILD)))
            } else assertNull(call, probe.waitParts)
            val opens = probe.completions(PdfColdStage.PLATFORM_OPEN)
            assertTrue(call, opens in (if (first) 1..1 else 0..1))
            stageCount(PdfColdStage.PLATFORM_OPEN, opens)
            stageCount(PdfColdStage.VALIDATE_PAGE, opens)
            stageCount(PdfColdStage.DRAW_DERIVATIVE, 1)
            stageCount(PdfColdStage.DRAW_AUTHORED, 0)
        }
        assertEquals(visit, if (first) 8 else 5, probes.sumOf { it.completions(PdfColdStage.PLATFORM_OPEN) })
    }

    private fun assertPixels(bitmap: Bitmap, page: Int, pageCount: Int) {
        assertEquals(128, bitmap.width)
        assertEquals(128, bitmap.height)
        assertEquals(Color.BLACK, bitmap.getPixel(6, 6))
        for (marker in 0 until pageCount) {
            assertEquals("Page $page marker $marker", if (marker == page) Color.WHITE else Color.BLACK,
                bitmap.getPixel(14 + 13 * (marker % 8), 26 + 13 * (marker / 8)))
        }
    }

    private fun emit(label: String, report: JSONObject) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
            putString("stream", "[$label] $report\n")
        })
    }

    private fun fixture(pageCount: Int): ByteArray {
        val kids = (0 until pageCount).joinToString(" ") { "${4 + 2 * it} 0 R" }
        val objects = mutableListOf(
            "<< /Type /Catalog /Pages 2 0 R >>",
            "<< /Type /Pages /Kids [$kids] /Count $pageCount >>",
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
        )
        repeat(pageCount) { page ->
            val markerX = 10 + 13 * (page % 8)
            val markerY = 96 - 13 * (page / 8)
            val instructions = "0 g $markerX $markerY 8 12 re f\n" +
                "BT /F 12 Tf 12 48 Td (Positive page $page) Tj ET\n"
            objects += "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 128 128] " +
                "/Resources << /Font << /F 3 0 R >> >> /Contents ${5 + 2 * page} 0 R >>"
            objects += "<< /Length ${instructions.length} >>\nstream\n${instructions}endstream"
        }
        val output = ByteArrayOutputStream()
        fun write(text: String) { output.write(text.toByteArray(Charsets.US_ASCII)) }
        write("%PDF-1.4\n")
        val offsets = objects.mapIndexed { index, obj ->
            output.size().also { write("${index + 1} 0 obj\n$obj\nendobj\n") }
        }
        val xref = output.size()
        write("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
        for (offset in offsets) write(offset.toString().padStart(10, '0') + " 00000 n \n")
        write("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        return output.toByteArray()
    }

    private fun sha(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
