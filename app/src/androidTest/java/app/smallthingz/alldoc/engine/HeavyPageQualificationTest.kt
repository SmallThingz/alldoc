package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.CancellationSignal
import android.os.Debug
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.theme.BitmapTheme
import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import app.smallthingz.alldoc.ui.pageDetailBudget
import app.smallthingz.alldoc.ui.pageDetailHalo
import app.smallthingz.alldoc.ui.pageDetailRegion
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in checks for the pinned generated fixtures, not a universal document-fidelity oracle. */
@RunWith(AndroidJUnit4::class)
class HeavyPageQualificationTest {
    @Test fun layeredPdfKeepsSharpTextDarkPaperAndPhotos() = qualify(Fixture(
        "layered-48.pdf", "820967cd1f39ef0447d874741361cef94f56a5dfd0dadfa2aa5f776ff7ddb273",
        "application/pdf", 48, true))

    @Test fun layeredPresentationKeepsSharpTextDarkPaperAndPhotos() = qualify(Fixture(
        "layered-96.pptx", "755a8fbfd237b1dd90965defeec7af6af5dcd4f5d988907d34a32fc12eb47a8c",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation", 96, false))

    private data class Fixture(val name: String, val sha256: String, val mime: String, val pages: Int, val pdf: Boolean)
    private data class Area(val left: Double, val top: Double, val right: Double, val bottom: Double) {
        fun bounds(bitmap: Bitmap): IntArray = intArrayOf(
            floor(left * bitmap.width).toInt(), floor(top * bitmap.height).toInt(),
            ceil(right * bitmap.width).toInt(), ceil(bottom * bitmap.height).toInt())
    }

    private fun qualify(fixture: Fixture) {
        app.smallthingz.alldoc.sources.OwnedHeadlessGuard.admitIfRequested(
            if (fixture.pdf) app.smallthingz.alldoc.sources.OwnedHeadlessGuard.HEAVY_PDF
            else app.smallthingz.alldoc.sources.OwnedHeadlessGuard.HEAVY_PRESENTATION)
        val arguments = InstrumentationRegistry.getArguments()
        val token = arguments.getString("heavyToken")
        assumeTrue("No staged heavy-page qualification requested", token != null)
        require(requireNotNull(token).matches(Regex("[a-z0-9][a-z0-9-]{0,47}")))
        check(Looper.myLooper() != Looper.getMainLooper())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val directory = File(context.cacheDir.canonicalFile, "heavy-qualification/" + token)
        val input = File(directory, "input")
        require(directory.isDirectory && directory.canonicalFile == directory)
        require(input.isFile && input.canonicalFile == input && input.length() in 1..8L * 1024 * 1024)
        val appHash = requireNotNull(arguments.getString("heavyAppSha256"))
        require(appHash.matches(Regex("[a-f0-9]{64}")))
        val page = arguments.getString("heavyPage")?.toInt() ?: 0
        require(page in 0 until fixture.pages)
        val profiling = arguments.getString("heavyProfile", "false").also { require(it == "true" || it == "false") } == "true"
        val trace = if (profiling) File(directory, "theme.trace") else null
        val regionRequests = preparedRegionRequests(arguments.getString("heavyRegionRequests"), fixture.pages)
        require(arguments.getString("heavyThemeRows", "off") == "off") { "Row-worker comparisons have been removed" }
        for (name in listOf("report.json", "detail.png", "auto.png") + if (profiling) listOf("theme.trace") else emptyList()) {
            require(!File(directory, name).exists() && !File(directory, name + ".part").exists())
        }
        val signal = CancellationSignal()
        val started = SystemClock.elapsedRealtime()
        val report = JSONObject().put("schema", 1).put("token", token).put("fixture", fixture.name)
            .put("inputSha256", fixture.sha256).put("page", page).put("wholeCaseTimeoutMs", JSONObject.NULL)
            .put("deviceFingerprint", Build.FINGERPRINT).put("sdk", Build.VERSION.SDK_INT)
            .put("startedElapsedMs", started).put("themeRowsMode", "off")
            .put("darkPaperQualified", false).put("timingMode", if (profiling) "sampled" else "unprofiled")
            .put("timingScope", "themeMs covers the bitmap call alone. shadowMs covers mask acquisition. sessionAdaptiveRenderMs is a later render on the same, potentially warm session. These phases do not establish a speedup.")
            .put("qualification", "Fixture-specific source-color parity and native-detail checks. Dark-paper rendering is unqualified. No UI jank or universal fidelity claim. Input hashing warms the file cache; Android PDF native drawing cannot be interrupted mid-call.")
        var tracing = false
        fun finishTrace() {
            if (!tracing) return
            tracing = false
            Debug.stopMethodTracing()
            val file = requireNotNull(trace)
            check(file.isFile && file.length() in 1..16L * 1024 * 1024) { "Missing or oversized theme trace" }
            val prefix = ByteArray(1024)
            val length = file.inputStream().use { it.read(prefix) }
            val header = String(prefix, 0, length.coerceAtLeast(0), Charsets.US_ASCII)
            val overflow = Regex("(?m)^data-file-overflow=(true|false)$").find(header)?.groupValues?.get(1)
            report.put("profile", JSONObject().put("file", file.name).put("bytes", file.length())
                .put("sha256", hash(file, 16L * 1024 * 1024, CancellationSignal()))
                .put("intervalUs", 1000).put("bufferBytes", 8 * 1024 * 1024)
                .put("status", when (overflow) { "false" -> "complete"; "true" -> "truncated"; else -> "unknown" })
                .put("qualification", "ART sampling changes execution cost; use only for hotspot attribution, not baseline timing."))
        }
        try {
            check(hash(input, 8L * 1024 * 1024, signal) == fixture.sha256) { "Wrong staged fixture" }
            check(hash(File(context.applicationInfo.sourceDir), 256L * 1024 * 1024, signal) == appHash) { "Wrong installed app" }
            report.put("appSha256", appHash)
                .put("testApkSha256", hash(File(instrumentation.context.applicationInfo.sourceDir), 256L * 1024 * 1024, signal))
            val openStarted = SystemClock.elapsedRealtime()
            DocumentEngine.open(context, ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY),
                fixture.name, fixture.mime, signal).use { session ->
                report.put("openMs", SystemClock.elapsedRealtime() - openStarted)
                check(session.pageCount(signal) == fixture.pages) { "Fixture pages were lost" }
                report.put("fidelity", session.info.fidelity).put("warnings", JSONArray(session.info.warnings))
                if (!fixture.pdf) check(session.info.fidelity == "VISUAL_BEST_EFFORT" &&
                    session.info.warnings.none { it.startsWith("Original-layout view unavailable:") }) {
                    "Native presentation rendering was replaced by a fallback"
                }
                val original = ThemeSettings(ReadingMode.ORIGINAL)
                val adaptive = ThemeSettings(ReadingMode.ADAPTIVE)
                val renderStarted = SystemClock.elapsedRealtime()
                val base = session.renderPage(page, 1080, original, signal)
                try {
                    val detail = session.renderPage(page, 2160, original, signal)
                    try {
                        report.put("renderMs", SystemClock.elapsedRealtime() - renderStarted)
                            .put("baseWidth", base.width).put("baseHeight", base.height)
                            .put("width", detail.width).put("height", detail.height)
                        check(base.width == 1080 && detail.width == 2160 && detail.height > base.height)
                        check(detail.width.toLong() * detail.height <= 8_000_000)
                        val title = if (fixture.pdf) Area(.04, .012, .95, .065) else Area(.022, .02, .94, .13)
                        val regions = session.rasterRegions(page, signal)
                        report.put("rasterRegions", regions?.let { values -> JSONArray(values.map {
                            JSONArray(listOf(it.left, it.top, it.right, it.bottom))
                        }) } ?: JSONObject.NULL)
                        val generation = detail.generationId
                        val shadowStarted = SystemClock.elapsedRealtimeNanos()
                        val shadow = (session as? OfficeRasterDiagnostics)?.pageShadow(page, detail, signal)
                        val themeMs: Double
                        val automatic = try {
                            report.put("shadowMs", elapsedMs(shadowStarted))
                                .put("shadowAllocationBytes", shadow?.allocationByteCount ?: 0)
                            if (!fixture.pdf) check(shadow != null) { "Authored black shadow roles were missing" }
                            if (trace != null) {
                                Debug.startMethodTracingSampling(trace.path, 8 * 1024 * 1024, 1000)
                                tracing = true
                            }
                            val themeStarted = SystemClock.elapsedRealtimeNanos()
                            val result = BitmapTheme.apply(detail, adaptive, signal, regions, shadow = shadow)
                            themeMs = elapsedMs(themeStarted)
                            result
                        } finally {
                            shadow?.recycle()
                        }
                        try {
                            report.put("themeMs", themeMs)
                            finishTrace()
                            report.put("themeOutputAliasesSource", automatic === detail)
                                .put("themeAllocationBytes", if (automatic === detail) 0 else automatic.allocationByteCount)
                            check(!detail.isRecycled && detail.generationId == generation)
                            check(automatic.width == detail.width && automatic.height == detail.height)
                            report.put("originalPng", png(detail, File(directory, "detail.png"), signal))
                                .put("autoPng", png(automatic, File(directory, "auto.png"), signal))
                            sharpness(base, detail, title, fixture, signal, report)
                            val counters = JSONObject()
                            report.put("pixels", counters)
                            val originalHash = argbHash(detail, signal)
                            val adaptiveHash = argbHash(automatic, signal)
                            counters.put("originalArgbSha256", originalHash).put("adaptiveArgbSha256", adaptiveHash)
                                .put("argbHashesEqual", originalHash == adaptiveHash)
                            check(originalHash == adaptiveHash) { "Adaptive raster changed source ARGB pixels" }
                            if (page % (if (fixture.pdf) 4 else 8) == 0)
                                photograph(detail, automatic, regions, fixture, signal, counters)
                        } finally { if (automatic !== detail) automatic.recycle() }
                    } finally { detail.recycle() }
                } finally { base.recycle() }
                val referenceStarted = SystemClock.elapsedRealtimeNanos()
                val reference = session.renderPage(page, 2160, adaptive, signal)
                try {
                    report.put("sessionAdaptiveRenderMs", elapsedMs(referenceStarted))
                    check(reference.width == report.getInt("width") && reference.height == report.getInt("height"))
                    val pixels = report.getJSONObject("pixels")
                    val digest = argbHash(reference, signal)
                    val matches = digest == pixels.getString("originalArgbSha256")
                    pixels.put("sessionAdaptiveArgbSha256", digest).put("sessionAdaptiveMatchesOriginal", matches)
                    check(matches) { "Adaptive session render changed source ARGB pixels" }
                } finally { reference.recycle() }
                if (regionRequests.isNotEmpty()) qualifyPreparedRegions(session, regionRequests, signal, report,
                    requireOfficeRaster = !fixture.pdf)
            }
            check(hash(input, 8L * 1024 * 1024, signal) == fixture.sha256) { "Staged fixture changed" }
            signal.throwIfCanceled()
            if (profiling) check(report.optJSONObject("profile")?.optString("status") == "complete") { "Theme profile is incomplete" }
            report.put("status", "passed")
        } catch (failure: Throwable) {
            report.put("status", "failed").put("errorClass", failure.javaClass.name)
                .put("error", failure.message.orEmpty().take(2048))
            throw failure
        } finally {
            if (tracing) try { finishTrace() }
            catch (failure: Throwable) { report.put("profileStopError", failure.javaClass.name + ": " + failure.message.orEmpty().take(512)) }
            report.put("elapsedMs", SystemClock.elapsedRealtime() - started)
            val temporary = File(directory, "report.json.part")
            try { temporary.writeText(report.toString(2)); check(temporary.renameTo(File(directory, "report.json"))) }
            finally { temporary.delete() }
        }
    }

    private data class RegionRequest(val page: Int, val wanted: PageRegion)

    private fun preparedRegionRequests(raw: String?, pages: Int): List<RegionRequest> {
        if (raw == null) return emptyList()
        require(raw.length <= 4096)
        val values = JSONArray(raw)
        require(values.length() in 1..2)
        return List(values.length()) { index ->
            val value = values.getJSONObject(index)
            val page = value.getInt("page")
            require(page in 0 until pages)
            RegionRequest(page, PageRegion(value.getDouble("left").toFloat(), value.getDouble("top").toFloat(),
                value.getDouble("right").toFloat(), value.getDouble("bottom").toFloat(),
                value.getInt("width"), value.getInt("height")))
        }.also { require(it.map { request -> request.page }.distinct().size == it.size) }
    }

    private fun qualifyPreparedRegions(session: DocumentSession, requests: List<RegionRequest>,
        signal: CancellationSignal, report: JSONObject, requireOfficeRaster: Boolean) {
        val settings = ThemeSettings(ReadingMode.ADAPTIVE)
        val budget = pageDetailBudget(requests.size)
        fun geometry(region: PageRegion) = JSONObject().put("left", region.left).put("top", region.top)
            .put("right", region.right).put("bottom", region.bottom).put("width", region.width).put("height", region.height)
        val regions = requests.map { pageDetailHalo(it.wanted, requests.size) }
        val samples = requests.mapIndexed { index, request ->
            JSONObject().put("page", request.page).put("wanted", geometry(request.wanted))
                .put("fitted", geometry(pageDetailRegion(request.wanted, requests.size)))
                .put("halo", geometry(regions[index]))
        }
        val bytes = regions.sumOf { it.width.toLong() * it.height * 4 }
        val attribution = JSONObject().put("samples", JSONArray(samples)).put("perPatchBudgetBytes", budget)
            .put("reservedBitmapBytes", 2 * bytes).put("serialBitmapEnvelopeBytes", 2 * budget)
            .put("pairReservationEligible", requests.size == 2 && bytes <= budget).put("complete", false)
            .put("qualification", "Region requests are sequential. Raw time includes rendering and decode, plus Office shadow acquisition when requested. Theme time measures the current bitmap call. splitMeasurementWallMs includes bookkeeping, hashing and cleanup. Session reference is a separate render. Reservations model separate raw and themed buffers. Actual bitmap bytes count distinct bitmaps; shadows and contexts are reported separately. Native and transient allocations are outside these totals.")
        report.put("regionAttribution", attribution)
        // Warm exactly the requested base policies, retaining no base bitmap between requests.
        val contexts = requests.mapIndexed { index, request ->
            signal.throwIfCanceled()
            val started = SystemClock.elapsedRealtimeNanos()
            val base = session.renderPage(request.page, 1080, settings, signal)
            try {
                val context = session.pageThemeContext(request.page, settings, signal)
                samples[index].put("warmBaseAndContextMs", elapsedMs(started)).put("contextBytes", context?.byteCount ?: 0L)
                    .put("contextAvailable", context != null)
                context
            } finally { base.recycle() }
        }
        attribution.put("retainedContextBytes", contexts.filterNotNull().distinct().sumOf { it.byteCount })
        var actualBytes = 0L
        var actualPeakBitmapBytes = 0L
        var reservationBytes = 0L
        val measurementStarted = SystemClock.elapsedRealtimeNanos()
        requests.forEachIndexed { index, request ->
            signal.throwIfCanceled()
            val region = regions[index]
            val sample = samples[index]
            val started = SystemClock.elapsedRealtimeNanos()
            val raster = (session as? OfficeRasterDiagnostics)?.renderRegionRaster(request.page, region, signal, withShadow = true)
            check(!requireOfficeRaster || raster != null) { "Native Office region diagnostics were missing" }
            val raw = raster?.bitmap ?: requireNotNull(session.renderRegion(request.page, region, ThemeSettings(ReadingMode.ORIGINAL), signal))
            val shadow = raster?.shadow
            try {
                sample.put("rawMs", elapsedMs(started)).put("rawAllocationBytes", raw.allocationByteCount)
                    .put("shadowAllocationBytes", shadow?.allocationByteCount ?: 0)
                check(raw.width == region.width && raw.height == region.height && raw.allocationByteCount.toLong() <= budget)
                val generation = raw.generationId
                val themeStarted = SystemClock.elapsedRealtimeNanos()
                val themed = BitmapTheme.apply(raw, settings, signal, raster?.regions, contexts[index], region, shadow)
                val themeMs = elapsedMs(themeStarted)
                try {
                    val aliasesRaw = themed === raw
                    sample.put("themeMs", themeMs).put("themeOutputAliasesSource", aliasesRaw)
                        .put("themeAllocationBytes", if (aliasesRaw) 0 else themed.allocationByteCount)
                    check(!raw.isRecycled && raw.generationId == generation)
                    check(themed.width == region.width && themed.height == region.height && themed.allocationByteCount.toLong() <= budget)
                    val bitmapBytes = raw.allocationByteCount.toLong() + if (aliasesRaw) 0L else themed.allocationByteCount.toLong()
                    sample.put("actualBitmapBytes", bitmapBytes)
                    actualBytes += bitmapBytes
                    actualPeakBitmapBytes = maxOf(actualPeakBitmapBytes, bitmapBytes)
                    reservationBytes += maxOf(raw.allocationByteCount, themed.allocationByteCount).toLong()
                    val rawHash = argbHash(raw, signal)
                    val themedHash = argbHash(themed, signal)
                    sample.put("rawArgbSha256", rawHash).put("splitArgbSha256", themedHash)
                        .put("sourceArgbHashesEqual", rawHash == themedHash)
                    check(rawHash == themedHash) { "Adaptive region changed source ARGB pixels" }
                } finally { if (themed !== raw) themed.recycle() }
            } finally { shadow?.recycle(); raw.recycle() }
        }
        attribution.put("splitMeasurementWallMs", elapsedMs(measurementStarted))
            .put("actualReservedBitmapBytes", 2 * reservationBytes)
            .put("actualPairReservationEligible", requests.size == 2 && reservationBytes <= budget)
            .put("actualSplitBitmapBytesAcrossSamples", actualBytes)
            .put("actualSplitPeakBitmapBytes", actualPeakBitmapBytes)
        // Compare every ARGB pixel through a canonical digest; keep no extra full patch alive.
        requests.forEachIndexed { index, request ->
            signal.throwIfCanceled()
            val started = SystemClock.elapsedRealtimeNanos()
            val reference = requireNotNull(session.renderRegionWithContext(request.page, regions[index], settings, signal, contexts[index]))
            try {
                samples[index].put("sessionReferenceMs", elapsedMs(started))
                check(reference.width == regions[index].width && reference.height == regions[index].height &&
                    reference.allocationByteCount.toLong() <= budget)
                val digest = argbHash(reference, signal)
                samples[index].put("sessionArgbSha256", digest)
                    .put("argbHashesEqual", digest == samples[index].getString("splitArgbSha256"))
                check(samples[index].getBoolean("argbHashesEqual")) { "Split prepared-region pixels differ from the session path" }
            } finally { reference.recycle() }
        }
        signal.throwIfCanceled()
        attribution.put("complete", true)
    }

    private fun elapsedMs(start: Long) = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0

    private fun argbHash(bitmap: Bitmap, signal: CancellationSignal): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val pixels = IntArray(bitmap.width)
        val bytes = ByteArray(bitmap.width * 4)
        val words = ByteBuffer.wrap(bytes).asIntBuffer()
        for (y in 0 until bitmap.height) {
            signal.throwIfCanceled()
            bitmap.getPixels(pixels, 0, bitmap.width, 0, y, bitmap.width, 1)
            words.clear(); words.put(pixels)
            digest.update(bytes)
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun titlePaper(fixture: Fixture) = if (fixture.pdf) 0xfffafaf7.toInt() else 0xfff7f8f4.toInt()
    // The pinned PDF leaves nonstroking alpha .66 active: .12/.12/.13 over .98/.98/.97.
    private fun titleInk(fixture: Fixture) = if (fixture.pdf) 0xff69696a.toInt() else Color.BLACK

    private data class TitleDetail(val ink: Int, val differences: Int, val nativeEdge: Int, val scaledEdge: Int) {
        fun accepts(minimumEdge: Int) = ink > 100 && differences > 100 &&
            nativeEdge >= minimumEdge && nativeEdge >= scaledEdge + 12
        fun json() = JSONObject().put("inkPixels", ink).put("differentTitlePixels", differences)
            .put("nativeMaxEdge", nativeEdge).put("enlargedMaxEdge", scaledEdge)
    }

    private fun titleDetail(actual: Bitmap, enlarged: Bitmap, inkColor: Int, signal: CancellationSignal): TitleDetail {
        val source = IntArray(actual.width)
        val scaled = IntArray(actual.width)
        var differences = 0
        var ink = 0
        var nativeEdge = 0
        var scaledEdge = 0
        for (y in 0 until actual.height) {
            signal.throwIfCanceled()
            actual.getPixels(source, 0, actual.width, 0, y, actual.width, 1)
            enlarged.getPixels(scaled, 0, actual.width, 0, y, actual.width, 1)
            for (x in source.indices) {
                if (source[x] != scaled[x]) differences++
                if (near(source[x], inkColor, 3)) ink++
                if (x > 0) {
                    nativeEdge = maxOf(nativeEdge, abs(Color.red(source[x]) - Color.red(source[x - 1])))
                    scaledEdge = maxOf(scaledEdge, abs(Color.red(scaled[x]) - Color.red(scaled[x - 1])))
                }
            }
        }
        return TitleDetail(ink, differences, nativeEdge, scaledEdge)
    }

    private fun sharpness(base: Bitmap, detail: Bitmap, area: Area, fixture: Fixture,
        signal: CancellationSignal, report: JSONObject) {
        fun crop(bitmap: Bitmap): Bitmap {
            val p = area.bounds(bitmap)
            return Bitmap.createBitmap(bitmap, p[0], p[1], p[2] - p[0], p[3] - p[1])
        }
        val small = crop(base)
        try {
            val actual = crop(detail)
            try {
                val enlarged = Bitmap.createScaledBitmap(small, actual.width, actual.height, true)
                try {
                    // Require two thirds of the authored composite contrast, not opaque black ink.
                    // A 2x filtered edge spreads its contrast over multiple output pixels.
                    val contrast = abs(Color.red(titlePaper(fixture)) - Color.red(titleInk(fixture)))
                    val minimumEdge = (contrast * 2 + 2) / 3
                    val native = titleDetail(actual, enlarged, titleInk(fixture), signal)
                    // Feed the actual filtered title raster through the same metric and verdict.
                    val control = titleDetail(enlarged, enlarged, titleInk(fixture), signal)
                    report.put("detail", native.json().put("minimumNativeEdge", minimumEdge)
                        .put("expectedTitleInk", titleInk(fixture)).put("expectedTitlePaper", titlePaper(fixture))
                        .put("filteredControl", control.json().put("accepted", control.accepts(minimumEdge))
                            .put("belowNativeEdgeFloor", control.nativeEdge < minimumEdge)))
                    check(control.nativeEdge < minimumEdge && !control.accepts(minimumEdge)) {
                        "Filtered enlargement met the native edge floor: " + control.nativeEdge + ", required=" + minimumEdge
                    }
                    check(native.ink > 100 && native.differences > 100) { "Title detail was missing or merely enlarged" }
                    check(native.accepts(minimumEdge)) {
                        "Title edges did not sharpen: native=" + native.nativeEdge + ", enlarged=" + native.scaledEdge +
                            ", required=" + minimumEdge
                    }
                } finally { enlarged.recycle() }
            } finally { actual.recycle() }
        } finally { small.recycle() }
    }

    private fun photograph(source: Bitmap, output: Bitmap, regions: List<RasterRegion>?, fixture: Fixture,
        signal: CancellationSignal, counts: JSONObject) {
        // ReportLab fits the 1400x800 image within its 240x75 box; PPTX retains its aspect.
        val area = if (fixture.pdf) Area(.67, .90, .83, .96) else Area(.57, .53, .88, .82)
        counts.put("photoFootprintAvailable", regions != null)
        if (regions != null || !fixture.pdf) check(regions?.any { it.left <= area.left && it.top <= area.top &&
            it.right >= area.right && it.bottom >= area.bottom } == true) { "Source photo footprint is absent or misplaced" }
        var total = 0
        var colorful = 0
        var changed = 0
        val colors = HashSet<Int>()
        pixels(source, output, area, signal) { original, themed ->
            if (original != themed) changed++
            if (colors.size < 64) colors.add(original)
            if (maxOf(Color.red(original), Color.green(original), Color.blue(original)) -
                minOf(Color.red(original), Color.green(original), Color.blue(original)) > 40) colorful++
            total++
        }
        counts.put("photoPixels", total).put("changedPhotoPixels", changed)
            .put("photoColors", colors.size).put("colorfulPhotoPixels", colorful)
        check(total > 1000 && colorful > 100 && colors.size >= 12) { "Photo check did not exercise actual image content" }
        check(changed == 0) { "Source photograph was recolored" }
    }

    private inline fun pixels(source: Bitmap, output: Bitmap, area: Area, signal: CancellationSignal,
        inspect: (Int, Int) -> Unit) {
        val p = area.bounds(source)
        val width = p[2] - p[0]
        val before = IntArray(width)
        val after = IntArray(width)
        for (y in p[1] until p[3]) {
            signal.throwIfCanceled()
            source.getPixels(before, 0, width, p[0], y, width, 1)
            output.getPixels(after, 0, width, p[0], y, width, 1)
            for (x in before.indices) inspect(before[x], after[x])
        }
    }

    private fun near(a: Int, b: Int, tolerance: Int): Boolean = (0..2).all {
        abs((a ushr (it * 8) and 255) - (b ushr (it * 8) and 255)) <= tolerance
    }

    private fun png(bitmap: Bitmap, destination: File, signal: CancellationSignal): JSONObject {
        signal.throwIfCanceled()
        val temporary = File(destination.parentFile, destination.name + ".part")
        try {
            temporary.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            signal.throwIfCanceled()
            check(temporary.length() in 1..40L * 1024 * 1024)
            val result = JSONObject().put("file", destination.name).put("bytes", temporary.length())
                .put("sha256", hash(temporary, 40L * 1024 * 1024, signal))
            check(temporary.renameTo(destination))
            return result
        } finally { temporary.delete() }
    }

    private fun hash(file: File, limit: Long, signal: CancellationSignal): String {
        require(file.length() in 1..limit)
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        file.inputStream().use { input ->
            val bytes = ByteArray(32 * 1024)
            while (true) {
                signal.throwIfCanceled()
                val read = input.read(bytes)
                if (read < 0) break
                count += read
                check(count <= limit)
                digest.update(bytes, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
