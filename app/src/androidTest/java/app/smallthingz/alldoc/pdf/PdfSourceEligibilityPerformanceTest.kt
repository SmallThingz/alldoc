package app.smallthingz.alldoc.pdf

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextSelection
import app.smallthingz.alldoc.sources.OwnedHeadlessGuard
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Same test APK on both targets: existing PdfDocument API only, no v2/cache-class references. */
@RunWith(AndroidJUnit4::class)
class PdfSourceEligibilityPerformanceTest {
    @Test(timeout = 20_000) fun fiveSourceColorPagesAndRepeatedBackscrollPreserveAuthoredContent() {
        OwnedHeadlessGuard.admitIfRequested(SELECTOR)
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val pair = requireNotNull(args.getString("pdfEligibilityPairId"))
        val run = requireNotNull(args.getString("pdfEligibilityRunId"))
        val variant = requireNotNull(args.getString("pdfEligibilityVariant"))
        require(pair.matches(Regex("[a-zA-Z0-9_-]{1,48}")))
        require(run.matches(Regex("[a-f0-9]{8,64}")))
        require(variant in setOf("baseline", "candidate"))
        val expectedApp = requireNotNull(args.getString("pdfEligibilityAppSha256"))
        val expectedTest = requireNotNull(args.getString("pdfEligibilityTestSha256"))
        require(expectedApp.matches(SHA) && expectedTest.matches(SHA))
        val startedMs = SystemClock.elapsedRealtime()
        val deadlineMs = minOf(startedMs + 15_000L,
            args.getString("alldocDeadlineElapsedMs")?.toLong()?.minus(2_000L) ?: Long.MAX_VALUE)
        require(deadlineMs - startedMs >= 8_000L) { "Insufficient remaining measurement/cleanup window" }
        val signal = CancellationSignal()
        val timer = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "pdf-perf-deadline").apply { isDaemon = true }
        }
        val cancellation = timer.schedule({ signal.cancel() }, deadlineMs - startedMs, TimeUnit.MILLISECONDS)
        fun checkpoint() {
            signal.throwIfCanceled()
            check(SystemClock.elapsedRealtime() < deadlineMs) { "PDF measurement deadline expired" }
        }
        val context = inst.targetContext
        val report = JSONObject().put("schema", 1).put("workload", "source-color-five-page-backscroll-v1")
            .put("pairId", pair).put("runId", run).put("variant", variant)
            .put("fixtureSha256", FIXTURE_SHA).put("widthPx", 128).put("pageCount", 5)
            .put("paper", "ff000000").put("ink", "ffeeeeee")
            .put("sdk", Build.VERSION.SDK_INT).put("fingerprint", Build.FINGERPRINT).put("model", Build.MODEL)
            .put("clock", "SystemClock.elapsedRealtimeNanos; durations in ns")
            .put("endpoint", "PdfDocument.readerBase return, NOT UI presentation or gesture latency")
            .put("firstVisitScope", "fresh source-session semantic/derivative metadata; oracle already warms file and PDFium caches")
            .put("conditioning", "APK/native hashing and independent original-page oracle precede measured session; not cold OS/process caches")
            .put("warmScope", "same PdfDocument; newly requested base bitmap each call; no caller bitmap reuse")
            .put("nativeCallCount", JSONObject.NULL).put("nativeCallEvidence", "unavailable; no production hook; never inferred from timing")
            .put("eligibilityReasonObserved", false).put("fixtureSourcePredicate", "valid non-gray authored rg on every page")
            .put("performanceClaim", false).put("completeWorkload", false).put("cleanupCompleted", false)
            .put("identityScope", "identityHashCode samples valid only within this run; not globally unique native identities")
            .put("deadlineElapsedMs", deadlineMs).put("phases", JSONArray())
        fun emit(kind: String, value: JSONObject) {
            inst.sendStatus(2, Bundle().apply {
                putString("stream", "[pdf-source-eligibility-perf] " + JSONObject()
                    .put("kind", kind).put("runId", run).put("pairId", pair).put("value", value) + "\n")
            })
        }
        var root: File? = null
        val originals = mutableListOf<Bitmap>()
        val originalHashes = mutableListOf<String>()
        val originalText = mutableListOf<PageText>()
        val originalSelection = mutableListOf<PageTextSelection>()
        try {
            checkpoint()
            val appHash = hashFile(File(context.applicationInfo.sourceDir))
            val testHash = hashFile(File(inst.context.applicationInfo.sourceDir))
            report.put("appSha256", appHash).put("testApkSha256", testHash)
            assertEquals("Wrong installed target", expectedApp, appHash)
            assertEquals("Comparison requires the exact same test APK", expectedTest, testHash)
            val native = File(context.applicationInfo.nativeLibraryDir, "liballpdf.so")
            report.put("nativePdfSha256", if (native.isFile) hashFile(native) else JSONObject.NULL)
            checkpoint()
            root = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "pdf-source-perf-").toFile()
            val file = File(root, "fixture.pdf")
            inst.context.assets.open("pdf-performance/source-color-five-pages.pdf").use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            assertEquals(FIXTURE_SHA, hashFile(file))
            PdfDocument.configure(context)
            fun open(snapshot: Boolean): PdfDocument {
                checkpoint()
                val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                return if (snapshot) PdfDocument.openSnapshot(fd, file.name, null, signal, file)
                    else PdfDocument.open(fd, file.name, null, signal)
            }
            fun selection(pdf: PdfDocument, page: Int): PageTextSelection {
                val selected = requireNotNull(pdf.selectPageText(page, 15f / 128, 77f / 128,
                    80f / 128, 77f / 128, signal))
                assertTrue("Measured selection must contain fixture text", selected.text.contains("Page$page") && selected.text.contains("stable"))
                assertTrue("Measured selection needs real bounds", selected.boxes.isNotEmpty())
                return selected
            }
            val oracleStart = SystemClock.elapsedRealtimeNanos()
            open(false).use { oracle ->
                assertEquals(5, oracle.pageCount)
                assertTrue("Selector requires platform text and selection; do not silently omit preservation", oracle.supportsPageText && oracle.supportsPointSelection)
                for (page in 0 until 5) {
                    checkpoint()
                    val image = oracle.renderPage(page, 128, signal)
                    originals += image // Own before any assertion can fail.
                    assertEquals(128, image.width); assertEquals(128, image.height)
                    assertEquals("Authored non-gray rectangle", Color.BLUE, image.getPixel(20, 24))
                    assertEquals("Authored page remains white", Color.WHITE, image.getPixel(120, 8))
                    originalHashes += bitmapHash(image)
                    originalText += requireNotNull(oracle.pageText(page, signal)).also {
                        assertTrue(it.complete && it.text.contains("Page$page stable"))
                    }
                    originalSelection += selection(oracle, page)
                }
            }
            report.put("oracleSetupNs", SystemClock.elapsedRealtimeNanos() - oracleStart)
                .put("referencePixelHashes", JSONArray(originalHashes))
            checkpoint()
            val openStart = SystemClock.elapsedRealtimeNanos()
            open(true).use { pdf ->
                report.put("measuredSessionOpenNs", SystemClock.elapsedRealtimeNanos() - openStart)
                    .put("sessionIdentity", System.identityHashCode(pdf))
                assertEquals(5, pdf.pageCount)
                val plans = listOf(
                    "first-semantic-visits" to (0..4).toList(),
                    "backscroll-1" to (4 downTo 0).toList(),
                    "forward-1" to (0..4).toList(),
                    "backscroll-2" to (4 downTo 0).toList(),
                    "forward-2" to (0..4).toList())
                emit("start", report)
                var ordinal = 0
                for ((phaseIndex, plan) in plans.withIndex()) {
                    val (label, pages) = plan
                    val phase = JSONObject().put("phase", label).put("phaseIndex", phaseIndex)
                        .put("cacheState", if (phaseIndex == 0) "first-visit-in-fresh-source-session" else "same-session-revisit")
                        .put("pageOrder", JSONArray(pages)).put("rows", JSONArray()).put("completed", false)
                    report.getJSONArray("phases").put(phase)
                    val phaseStart = SystemClock.elapsedRealtimeNanos()
                    var baseTotal = 0L
                    try {
                        for (page in pages) {
                            checkpoint()
                            val row = JSONObject().put("ordinal", ordinal++).put("page", page)
                                .put("readerBaseNs", JSONObject.NULL).put("completed", false)
                            phase.getJSONArray("rows").put(row)
                            val aspectStart = SystemClock.elapsedRealtimeNanos()
                            val aspect = pdf.pageAspect(page, signal)
                            row.put("pageAspectNs", SystemClock.elapsedRealtimeNanos() - aspectStart)
                            assertEquals(1f, aspect, 0f)
                            val start = SystemClock.elapsedRealtimeNanos()
                            val base = try { pdf.readerBase(page, 128, Color.BLACK, 0xffeeeeee.toInt(), signal) }
                            catch (error: Throwable) {
                                row.put("failedCallNs", SystemClock.elapsedRealtimeNanos() - start)
                                row.put("failure", error.javaClass.name)
                                throw error
                            }
                            val elapsed = SystemClock.elapsedRealtimeNanos() - start
                            baseTotal += elapsed
                            try {
                                row.put("readerBaseNs", elapsed).put("baseIdentity", System.identityHashCode(base))
                                    .put("sourceTokenIdentity", System.identityHashCode(base.source))
                                    .put("bitmapIdentity", System.identityHashCode(base.bitmap))
                                    .put("semanticApplied", base.source.applied)
                                assertFalse("Source-color page must remain authored", base.source.applied)
                                assertTrue("Authored pixels changed at $label page $page", originals[page].sameAs(base.bitmap))
                                row.put("pixelSha256", bitmapHash(base.bitmap)).put("completed", true)
                            } finally { base.bitmap.recycle() }
                        }
                        assertEquals(FIXTURE_SHA, hashFile(file))
                        phase.put("sourceUnchanged", true).put("completed", true)
                    } finally {
                        phase.put("sumReaderBaseNs", baseTotal)
                            .put("phaseWallNsIncludingChecks", SystemClock.elapsedRealtimeNanos() - phaseStart)
                        emit("phase", phase)
                    }
                }
                for (page in 0 until 5) {
                    checkpoint()
                    assertEquals("Original text changed", originalText[page], pdf.pageText(page, signal))
                    assertEquals("Original point selection changed", originalSelection[page], selection(pdf, page))
                }
                report.put("selectionAndTextPreserved", true).put("measuredBaseCalls", ordinal)
                assertEquals(25, ordinal)
            }
            assertEquals(FIXTURE_SHA, hashFile(file))
            report.put("sourceUnchanged", true).put("completeWorkload", true).put("status", "pass")
        } catch (failure: Throwable) {
            report.put("status", "failed").put("failure", failure.javaClass.name + ": " + failure.message)
            throw failure
        } finally {
            cancellation.cancel(false)
            timer.shutdownNow()
            originals.forEach { if (!it.isRecycled) it.recycle() }
            val cleaned = root?.deleteRecursively() ?: true
            report.put("cleanupCompleted", cleaned).put("totalElapsedMs", SystemClock.elapsedRealtime() - startedMs)
            if (!cleaned) report.put("status", "failed").put("cleanupFailure", "Private fixture directory remains")
            emit("final", report)
            if (!cleaned && report.optBoolean("completeWorkload")) error("Private fixture cleanup failed")
        }
    }

    private fun bitmapHash(bitmap: Bitmap): String {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val bytes = ByteBuffer.allocate(pixels.size * 4)
        bytes.asIntBuffer().put(pixels)
        return digest(bytes.array())
    }
    private fun hashFile(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val count = input.read(buffer); if (count < 0) break; hash.update(buffer, 0, count) }
        }
        return hex(hash.digest())
    }
    private fun digest(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    private companion object {
        const val SELECTOR = "app.smallthingz.alldoc.pdf.PdfSourceEligibilityPerformanceTest#fiveSourceColorPagesAndRepeatedBackscrollPreserveAuthoredContent"
        const val FIXTURE_SHA = "da204b3217988d072fab30a034e4632d5afbdb13d206c0d360d6799a57b4ad4b"
        val SHA = Regex("[a-f0-9]{64}")
    }
}
