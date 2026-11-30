package app.smallthingz.alldoc.engine

import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.sources.OwnedHeadlessGuard
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PptxPageTimingTest {
    @Test fun sampleOpenFirstRepeatNextAndRevisit() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.PPTX_PAGE_TIMING)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val samples = JSONArray()
        val stageSamples = JSONArray()
        val stageReport = JSONObject().put("schema", 2).put("clock", "elapsedRealtimeNanos")
            .put("scope", "OfficeSession.renderPageObserved; constructor warmup excluded")
            .put("samples", stageSamples)
        val report = JSONObject().put("schema", 2).put("asset", "office/sample.pptx")
            .put("bytes", 29135).put("pages", 2).put("mode", "ORIGINAL")
            .put("clock", "elapsedRealtimeNanos").put("samples", samples)
        val file = File.createTempFile("pptx-timing-", ".pptx", context.cacheDir)
        try {
            instrumentation.context.assets.open("office/sample.pptx").use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                .joinToString("") { "%02x".format(it) }
            report.put("inputSha256", digest)
            check(file.length() == 29135L && digest == "6698cbc8264ceb47a64be1cc1f9133cfd9e24bd9b517f03485a96aa75dbd3bee")
            val settings = ThemeSettings(ReadingMode.ORIGINAL, ImageTreatment.AUTO, 20, false, false)
            val signal = CancellationSignal()
            val pageHashes = mutableMapOf<Int, String>()
            for (round in listOf("firstSession", "sameProcessReopen")) {
                val open = JSONObject().put("session", round).put("op", "open")
                samples.put(open)
                // DocumentEngine.open adopts fd immediately, including on failure.
                val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                timed(open) {
                    DocumentEngine.open(context, fd, "sample.pptx",
                        "application/vnd.openxmlformats-officedocument.presentationml.presentation", signal, null, false)
                }.use { session ->
                    val info = session.info
                    check(info.pageCount == 2 && info.fidelity == "VISUAL_BEST_EFFORT" &&
                        info.warnings.none { it.startsWith("Original-layout view unavailable:") })
                    for ((phase, page) in listOf("first" to 0, "immediateRepeat" to 0, "next" to 1, "revisit" to 0)) {
                        val row = JSONObject().put("session", round).put("op", phase)
                            .put("page", page).put("widthRequested", 320)
                        samples.put(row)
                        // Installation/storage allocation and JSON stay outside timed(row).
                        val probe = OfficePageStageProbe()
                        val stageRow = JSONObject().put("session", round).put("op", phase).put("page", page)
                        stageSamples.put(stageRow)
                        val bitmap = try {
                            OfficePageStageProbe.capture(probe) {
                                timed(row) { session.renderPage(page, 320, settings, signal) }
                            }
                        } catch (failure: Throwable) {
                            try { appendStages(stageRow, probe) }
                            catch (diagnosticFailure: Throwable) {
                                if (diagnosticFailure !== failure) failure.addSuppressed(diagnosticFailure)
                            }
                            throw failure
                        }
                        try {
                            appendStages(stageRow, probe) // Inside bitmap's recycling finally, after outer timer.
                            check(probe.count == 1 && probe.dropped == 0)
                            val stage = probe.calls[0]
                            check(stage.status == OfficePageStageProbe.SUCCESS && stage.path == 1 && stage.finalHitKnown)
                            check(stage.nativeStarted == stage.nativeCompleted)
                            if (stage.authoredRasterHit) {
                                check(stage.finalHit && stage.copyOutAttempted && stage.copyOutCompleted)
                                check(!stage.decodeAttempted && !stage.decodeCompleted && stage.decodeElapsedNs == 0L)
                                check(!stage.scaleAttempted && !stage.scaleCompleted && stage.scaleElapsedNs == 0L)
                                check(!stage.copyInAttempted && !stage.authoredRasterStored)
                            } else check(stage.decodeAttempted && stage.decodeCompleted)
                            check(!stage.copyInCompleted || stage.copyInAttempted)
                            check(!stage.copyOutCompleted || stage.copyOutAttempted)
                            check(!stage.authoredRasterStored || stage.copyInCompleted)
                            check(stage.copyInElapsedNs >= 0 && stage.copyOutElapsedNs >= 0)
                            check(stage.copyInAttempted || stage.copyInElapsedNs == 0L)
                            check(stage.copyOutAttempted || stage.copyOutElapsedNs == 0L)
                            check(stage.page == page && stage.widthRequested == 320)
                            check(stage.outputWidth == bitmap.width && stage.outputHeight == bitmap.height)
                            check(stage.endNs >= stage.startNs && stage.endNs - stage.startNs <= row.getLong("elapsedNs"))
                            check(stage.decodeElapsedNs >= 0 && stage.scaleElapsedNs >= 0 && stage.nativeElapsedNs >= 0)
                            check(stage.decodeElapsedNs + stage.scaleElapsedNs + stage.nativeElapsedNs + stage.copyInElapsedNs + stage.copyOutElapsedNs <= stage.endNs - stage.startNs)
                            check(if (stage.finalHit) stage.nativeStarted == 0 else stage.nativeStarted in 1..2)
                            check(if (stage.scaleAttempted) stage.scaleCompleted else stage.scaleElapsedNs == 0L && !stage.separateScaledBitmap)
                            row.put("width", bitmap.width).put("height", bitmap.height)
                            check(bitmap.width == 320 && bitmap.height in 1..2048)
                            val pixels = IntArray(bitmap.width * bitmap.height)
                            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                            var opaque = 0
                            var paper = 0
                            var ink = 0
                            val bytes = java.nio.ByteBuffer.allocate(pixels.size * 4)
                            bytes.asIntBuffer().put(pixels) // Big-endian ARGB, row-major.
                            val sha = MessageDigest.getInstance("SHA-256").digest(bytes.array())
                                .joinToString("") { "%02x".format(it) }
                            val crc = java.util.zip.CRC32()
                            for (argb in pixels) {
                                if (argb ushr 24 != 255) continue
                                opaque++
                                val red = argb ushr 16 and 255
                                val green = argb ushr 8 and 255
                                val blue = argb and 255
                                if (minOf(red, green, blue) >= 224) paper++
                                if (maxOf(red, green, blue) <= 128) ink++
                            }
                            crc.update(bytes.array())
                            row.put("opaquePixels", opaque).put("lightPaperPixels", paper)
                                .put("darkInkPixels", ink).put("argbCrc32", crc.value).put("argbSha256", sha)
                            check(opaque >= pixels.size * 9 / 10 && paper >= pixels.size / 4 && ink >= 32) {
                                "Expected opaque slide paper and visible text on page $page"
                            }
                            check(pageHashes.getOrPut(page) { sha } == sha)
                            if (pageHashes.size == 2) check(pageHashes[0] != pageHashes[1])
                            row.put("validated", true)
                        } finally { bitmap.recycle() }
                    }
                }
            }
            stageReport.put("status", "passed")
            report.put("status", "passed")
        } catch (failure: Throwable) {
            stageReport.put("status", "failed")
            report.put("status", "failed").put("failure", failure.javaClass.name)
                .put("message", failure.message.orEmpty().take(512))
            throw failure
        } finally {
            file.delete()
            instrumentation.sendStatus(2, Bundle().apply {
                putString("pptxPageTiming", report.toString()) // Existing strict schema-2 payload unchanged.
                putString("pptxPageStages", stageReport.toString()) // Separate diagnostic appendix.
            })
        }
    }

    private fun appendStages(row: JSONObject, probe: OfficePageStageProbe) {
        val calls = JSONArray()
        row.put("dropped", probe.dropped).put("calls", calls)
        for (index in 0 until probe.count) {
            val c = probe.calls[index]
            calls.put(JSONObject().put("page", c.page).put("widthRequested", c.widthRequested)
                .put("startNs", c.startNs).put("endNs", c.endNs).put("status", c.status).put("path", c.path)
                .put("totalNs", c.endNs - c.startNs).put("finalHitKnown", c.finalHitKnown).put("finalHit", c.finalHit)
                .put("authoredRasterHit", c.authoredRasterHit).put("authoredRasterStored", c.authoredRasterStored)
                .put("copyInAttempted", c.copyInAttempted).put("copyInCompleted", c.copyInCompleted).put("copyInElapsedNs", c.copyInElapsedNs)
                .put("copyOutAttempted", c.copyOutAttempted).put("copyOutCompleted", c.copyOutCompleted).put("copyOutElapsedNs", c.copyOutElapsedNs)
                .put("nativeStarted", c.nativeStarted).put("nativeCompleted", c.nativeCompleted).put("nativeElapsedNs", c.nativeElapsedNs)
                .put("pngBytes", c.pngBytes).put("side", c.side).put("sample", c.sample)
                .put("decodeAttempted", c.decodeAttempted).put("decodeCompleted", c.decodeCompleted).put("decodeElapsedNs", c.decodeElapsedNs)
                .put("decodedWidth", c.decodedWidth).put("decodedHeight", c.decodedHeight).put("decodedConfig", c.decodedConfig)
                .put("decodedDensity", c.decodedDensity).put("decodedAllocationBytes", c.decodedAllocationBytes)
                .put("scaleAttempted", c.scaleAttempted).put("scaleCompleted", c.scaleCompleted).put("scaleElapsedNs", c.scaleElapsedNs)
                .put("separateScaledBitmap", c.separateScaledBitmap)
                .put("outputWidth", c.outputWidth).put("outputHeight", c.outputHeight).put("outputConfig", c.outputConfig)
                .put("outputDensity", c.outputDensity).put("outputAllocationBytes", c.outputAllocationBytes))
        }
    }

    private inline fun <T> timed(row: JSONObject, call: () -> T): T {
        val start = SystemClock.elapsedRealtimeNanos()
        try {
            val value = call()
            val end = SystemClock.elapsedRealtimeNanos()
            row.put("elapsedNs", end - start).put("returned", true)
            return value
        } catch (failure: Throwable) {
            row.put("elapsedNs", SystemClock.elapsedRealtimeNanos() - start).put("returned", false)
            throw failure
        }
    }
}
