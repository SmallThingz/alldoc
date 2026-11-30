package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.roundToInt

/** Opt-in ordinary RD/default-display fixture. No production hooks or process collectors. */
@RunWith(AndroidJUnit4::class)
class PhysicalPdfPerformanceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val args get() = InstrumentationRegistry.getArguments()

    @Test fun scopedPdfOpenAndWarmScrollObservedPixels() {
        val token = args.getString("physicalPerfToken")
        assumeTrue("No physical performance request", token != null)
        require(requireNotNull(token).matches(Regex("[a-z0-9][a-z0-9-]{0,47}")))
        require(args.keySet().none { it.startsWith("alldoc") || it.contains("headless", true) })
        require(!args.containsKey("listener")) { "Use ordinary instrumentation, no owned/watchdog listener" }
        val directory = File(instrumentation.targetContext.cacheDir.canonicalFile, "physical-performance/$token")
        require(directory.isDirectory && directory.canonicalFile == directory)
        val requestFile = File(directory, "request.json")
        require(requestFile.canonicalFile == requestFile && requestFile.length() in 1..16384)
        val requestBytes = requestFile.readBytes()
        val requestHash = requireNotNull(args.getString("physicalPerfRequestSha256"))
        require(digest(requestBytes) == requestHash)
        val request = JSONObject(String(requestBytes, Charsets.UTF_8))
        require(request.getInt("schema") == 2 && request.getString("deviceRole") == "RD")
        require(!request.has("viewportWidthPx") && !request.has("viewportHeightPx")) { "Content geometry is measured by this fixture, not staged" }
        require(request.getString("deviceKind") == "physical_android_non_cm")
        require(request.getBoolean("cleanDisplayAdmitted")) { "Parent must admit an unobscured fixture-only RD display" }
        require(request.getString("deviceId").isNotBlank()) // Host assertion; not a hardware attestation.
        require(request.getString("variant") == "debug" && request.getString("theme") == "ORIGINAL")
        require(request.getString("phase") in setOf("baseline", "candidate"))
        require(request.getString("pairId").isNotBlank() && request.getString("clockSessionId").isNotBlank())
        require(request.getString("pairOrder") in setOf("AB", "BA"))
        require(request.getString("fixtureSha256") == PDF_SHA)
        require(request.getString("observer") == "compositor-screenshot-v2-owned-geometry")
        require(request.getString("workload") == "office-guide-pdf-open-scroll-v1")
        for (key in listOf("appSha256", "sourceInputsSha256", "nativeProducerReceiptSha256", "testSourceSha256"))
            require(request.getString(key).matches(SHA))
        require(request.getString("uiCommit").matches(Regex("[a-f0-9]{40}")))
        for (name in listOf("report.json", "report.json.part") + (0..4).flatMap {
            listOf("case-$it-pass.png", "case-$it-last-rejected.png")
        } + listOf("oracle-0.png", "oracle-1.png")) require(!File(directory, name).exists())
        val report = JSONObject().put("schema", 2).put("request", request).put("requestSha256", requestHash)
            .put("performanceClaim", false).put("qualification", "OBSERVATION_ONLY_NO_5X_CLAIM")
            .put("clock", "SystemClock.elapsedRealtimeNanos; ns; same boot required across compared turns")
            .put("presentationTimestampKnown", false)
            .put("endpoint", "first observed correct compositor screenshot; capture-return upper bound, not first display present")
            .put("cacheStart", "fresh scoped ReaderModel; input hashing and independent oracle render warm file/PDFium caches")
            .put("rows", JSONArray()).put("sdk", Build.VERSION.SDK_INT)
            .put("deviceFingerprint", Build.FINGERPRINT).put("model", Build.MODEL)
            .put("deviceIdProvenance", "host-declared; physical RD admission remains parent-owned")
        var failure: Throwable? = null
        try {
            val app = File(instrumentation.targetContext.applicationInfo.sourceDir)
            val appHash = hash(app)
            check(appHash == request.getString("appSha256")) { "Wrong installed target" }
            report.put("appSha256", appHash).put("testApkSha256", hash(File(instrumentation.context.applicationInfo.sourceDir)))
            val native = request.getJSONObject("nativeSha256")
            require(native.length() == 4)
            ZipFile(app).use { zip ->
                for (name in listOf("liballdoc.so", "liballpdf.so", "liballrender.so", "liballrun.so")) {
                    val entry = checkNotNull(zip.getEntry("lib/arm64-v8a/$name"))
                    require(entry.size in 1..64L * 1024 * 1024)
                    check(zip.getInputStream(entry).use { sha(it) } == native.getString(name))
                }
            }
            ReaderPersistenceTest().Fixture().use { fixture ->
                fixture.store.saveCopySettings(CopySettings(enabled = false))
                val input = File(fixture.context.root, "office-guide.pdf")
                instrumentation.targetContext.assets.open("examples/office/office-guide.pdf").use { stream ->
                    input.outputStream().use { stream.copyTo(it) }
                }
                check(input.length() == 2146L && hash(input) == PDF_SHA)
                fixture.launch(width = 0) // Production route supplies its measured pane width; no guessed viewport.
                fixture.act { it.setAppearance(ThemeSettings(ReadingMode.ORIGINAL)) }
                fixture.stateBarrier()
                launchReaderTestActivity().use { scenario ->
                    var route: NativeReaderDocumentRoute? = null
                    var binding: Job? = null
                    var references: List<Bitmap> = emptyList()
                    try {
                        scenario.onActivity { activity ->
                            val attached = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                            route = attached
                            activity.setContentView(attached.view)
                            binding = activity.lifecycleScope.launch { fixture.reader.changes.collect { attached.bind(true) } }
                            attached.bind(true)
                        }
                        val view = checkNotNull(route).view
                        val geometry = awaitLayout(scenario, view)
                        report.put("contentGeometry", geometry.json())
                            .put("contentGeometrySha256", digest(geometry.json().toString().toByteArray(Charsets.UTF_8)))
                            .put("geometrySource", "owned route content; three equal pre-dispatch main-thread observations")
                            .put("comparisonStatus", "not_paired; no prior baseline required for this observation")
                        report.put("environment", environment(scenario, view))
                        references = renderReferences(input, geometry.bounds.width())
                        val first = references[0]
                        val aspect = first.height.toFloat() / first.width
                        val bounds = Rect(0, 0, first.width, first.height)
                        val oraclePose = Pose(bounds, Rect(bounds), 0, 0,
                            NativePageGeometry(RectF(0f, 0f, 1f, aspect), first.width / 2f, first.height / 2f,
                                first.width.toFloat(), 0, aspect), first.width)
                        check(oracle(first, first, oraclePose).getBoolean("correct")) { "Oracle rejects its full-resolution reference" }
                        check(!oracle(references[1], first, oraclePose).getBoolean("correct")) { "Oracle accepts the wrong page" }
                        val blank = Bitmap.createBitmap(first.width, first.height, Bitmap.Config.ARGB_8888)
                        try {
                            blank.eraseColor(Color.WHITE)
                            check(!oracle(blank, first, oraclePose).getBoolean("correct")) { "Oracle accepts a blank page" }
                        } finally { blank.recycle() }
                        report.put("oracleSelfChecks", "reference accepted; wrong page and blank rejected; untimed setup only")
                        references.forEachIndexed { i, bitmap -> report.put("oracle$i", png(bitmap, File(directory, "oracle-$i.png"))) }
                        scenario.onActivity { checkGeometry(it, view, geometry) }
                        val rows = report.getJSONArray("rows")
                        fun observe(index: Int, label: String, page: Int, measured: Boolean) {
                            val row = JSONObject().put("case", label).put("measured", measured).put("page", page)
                                .put("phase", request.getString("phase")).put("samples", JSONArray())
                                .put("presentedNs", JSONObject.NULL)
                                .put("metric", if (index == 0) "open_correct_screenshot_upper_bound_ms" else "scroll_correct_screenshot_upper_bound_ms")
                            rows.put(row) // Keep failures and partial observations; never retry a row.
                            var start = 0L
                            var resident: Bitmap? = null
                            scenario.onActivity { activity ->
                                checkGeometry(activity, view, geometry)
                                if (label.startsWith("warm")) check(page in fixture.reader.pageImages) { "Warm target is not resident" }
                                row.put("residentBefore", page in fixture.reader.pageImages)
                                resident = fixture.reader.pageImages[page]?.bitmap
                                val action: () -> Unit = if (index == 0) {
                                    { fixture.reader.open(Uri.fromFile(input), mimeHint = "application/pdf") }
                                } else plannedScroll(view, page == 1, row)
                                start = SystemClock.elapsedRealtimeNanos()
                                row.put("inputNs", start)
                                action()
                            }
                            try {
                                observePixels(scenario, view, geometry, fixture, references[page], page, start, row, directory, index)
                                scenario.onActivity {
                                    row.put("sameResidentBitmapAtEndpoint", resident != null && fixture.reader.pageImages[page]?.bitmap === resident)
                                }
                            }
                            catch (error: Throwable) {
                                if (!row.has("status")) row.put("status", "error")
                                row.put("error", error.javaClass.name + ": " + error.message)
                                throw error
                            }
                        }
                        observe(0, "fresh-reader-open", 0, true)
                        // Two setup actions establish actual in-session residency before the warm measurements.
                        observe(1, "setup-page2", 1, false)
                        observe(2, "setup-page1", 0, false)
                        observe(3, "warm-page2", 1, true)
                        observe(4, "warm-page1", 0, true)
                        check(hash(input) == PDF_SHA) { "Fixture bytes changed" }
                        report.put("fixtureUnchanged", true)
                    } finally {
                        try { scenario.onActivity { binding?.cancel(); route?.dispose() } }
                        finally { references.forEach(Bitmap::recycle) }
                    }
                }
            }
            report.put("status", "observed_three_cases")
        } catch (error: Throwable) {
            failure = error
            report.put("status", "failed_or_incomplete").put("error", error.javaClass.name + ": " + error.message)
        } finally {
            report.put("finishedNs", SystemClock.elapsedRealtimeNanos())
            val part = File(directory, "report.json.part")
            check(part.createNewFile())
            part.writeText(report.toString(2))
            check(part.renameTo(File(directory, "report.json")))
            instrumentation.sendStatus(2, Bundle().apply {
                putString("stream", "[physical-pdf-performance] token=$token status=${report.optString("status")} reportSha256=${hash(File(directory, "report.json"))}\n")
            })
        }
        failure?.let { throw it }
    }

    private fun renderReferences(input: File, width: Int): List<Bitmap> {
        require(width in 360..1440)
        val result = ArrayList<Bitmap>()
        try {
            PdfRenderer(ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY)).use { pdf ->
                check(pdf.pageCount == 3)
                for (index in 0..1) pdf.openPage(index).use { page ->
                    val bitmap = Bitmap.createBitmap(width, (width * page.height.toFloat() / page.width).roundToInt(), Bitmap.Config.ARGB_8888)
                    result.add(bitmap)
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                }
            }
            return result
        } catch (error: Throwable) { result.forEach(Bitmap::recycle); throw error }
    }

    // Ordinary production RecyclerView scroll; this measures no touch dispatch, fling or inertia.
    private fun plannedScroll(root: View, forward: Boolean, row: JSONObject): () -> Unit {
        val pages = all(root).filterIsInstance<NativeReaderPages>().single { it.isShown }
        val index = if (forward) 0 else 1
        val item = checkNotNull(pages.findViewHolderForAdapterPosition(index)).itemView
        val margins = item.layoutParams as ViewGroup.MarginLayoutParams
        val delta = checkNotNull(pages.layoutManager).getDecoratedMeasuredHeight(item) + margins.topMargin + margins.bottomMargin
        check(delta > 0)
        val anchor = item.top
        row.put("scrollDeltaPx", if (forward) delta else -delta).put("sourceAnchorTopPx", anchor)
        return {
            pages.scrollBy(0, if (forward) delta else -delta)
            val target = pages.findViewHolderForAdapterPosition(if (forward) 1 else 0)?.itemView
            row.put("targetAnchorTopAfterDispatchPx", target?.top ?: JSONObject.NULL)
            if (target != null) check(abs(target.top - anchor) <= 1) { "Page scroll did not preserve its intended anchor" }
        }
    }

    private data class Pose(val root: Rect, val clip: Rect, val itemX: Int, val itemY: Int, val geometry: NativePageGeometry, val rasterWidth: Int)
    private fun pose(activity: ReaderTestActivity, root: View, expectedGeometry: ContentGeometry,
        fixture: ReaderPersistenceTest.Fixture, page: Int): Pose? {
        checkGeometry(activity, root, expectedGeometry)
        if (root.isLayoutRequested) return null
        check(fixture.reader.error == null) { "Reader failed: ${fixture.reader.error}" }
        val pages = all(root).filterIsInstance<NativeReaderPages>().singleOrNull { it.isShown } ?: return null
        if (pages.isComputingLayout || pages.scrollState != 0 || fixture.reader.loading) return null
        if (fixture.reader.info?.pageCount != 3 || fixture.reader.settings.mode != ReadingMode.ORIGINAL) return null
        val image = fixture.reader.pageImages[page] ?: return null
        if (image.bitmap.isRecycled || image.crop != null || image.renderWidth < pages.width) return null
        val item = pages.findViewHolderForAdapterPosition(page)?.itemView ?: return null
        val geometry = pages.pageGeometry(page) ?: return null
        if (geometry.rotation != 0) return null
        val location = IntArray(2); root.getLocationOnScreen(location)
        val rect = Rect(location[0], location[1], location[0] + root.width, location[1] + root.height)
        val clip = Rect()
        if (!item.getGlobalVisibleRect(clip)) return null
        // getGlobalVisibleRect uses root-view coordinates, whereas screenshots use screen coordinates.
        val origin = IntArray(2); item.rootView.getLocationOnScreen(origin)
        clip.offset(origin[0], origin[1])
        if (!clip.intersect(rect)) return null
        clip.offset(-rect.left, -rect.top)
        item.getLocationOnScreen(location)
        return Pose(rect, clip, location[0] - rect.left, location[1] - rect.top, geometry, image.renderWidth)
    }

    private fun observePixels(scenario: ActivityScenario<ReaderTestActivity>, root: View, expectedGeometry: ContentGeometry, fixture: ReaderPersistenceTest.Fixture,
        reference: Bitmap, page: Int, start: Long, row: JSONObject, directory: File, index: Int) {
        var lastRejected: Bitmap? = null
        var lastRejectedSample: Int? = null
        try {
            repeat(80) { attempt ->
                if (SystemClock.elapsedRealtimeNanos() - start >= 8_000_000_000L) {
                    row.put("status", "observation_budget_exhausted").put("observationBudgetMs", 8000)
                    error("No correct observed pixels within the bounded observation window")
                }
                var before: Pose? = null
                scenario.onActivity { before = pose(it, root, expectedGeometry, fixture, page) }
                val sample = JSONObject().put("attempt", attempt).put("captureStartNs", SystemClock.elapsedRealtimeNanos())
                row.getJSONArray("samples").put(sample)
                if (before == null) {
                    sample.put("status", "no_ready_owned_geometry_no_capture")
                    SystemClock.sleep(20)
                    return@repeat
                }
                val screen = instrumentation.uiAutomation.takeScreenshot()
                val end = SystemClock.elapsedRealtimeNanos()
                sample.put("captureReturnNs", end)
                var after: Pose? = null
                try {
                    scenario.onActivity { after = pose(it, root, expectedGeometry, fixture, page) }
                    val framePose = before
                    if (screen != null && framePose != null && framePose == after &&
                        Rect(0, 0, screen.width, screen.height).contains(framePose.root)) {
                        val rect = framePose.root
                        val crop = Bitmap.createBitmap(screen, rect.left, rect.top, rect.width(), rect.height())
                        try {
                            val oracle = oracle(crop, reference, framePose)
                            sample.put("oracle", oracle).put("rasterWidth", framePose.rasterWidth)
                            if (oracle.getBoolean("correct")) {
                                val inWindow = end - start < 8_000_000_000L
                                row.put("status", if (inWindow) "observed_correct" else "late_observed_correct").put("observedEndNs", end)
                                    .put("observedUpperBoundMs", (end - start) / 1_000_000.0)
                                    .put("presentedNs", JSONObject.NULL).put("firstObservedSample", attempt)
                                    .put("frame", png(crop, File(directory, "case-$index-pass.png")))
                                check(inWindow) { "Correct frame arrived after the observation limit; retain it without pass credit" }
                                return
                            }
                            lastRejected?.recycle()
                            lastRejected = crop.copy(Bitmap.Config.ARGB_8888, false)
                            lastRejectedSample = attempt
                        } finally { if (crop !== screen) crop.recycle() }
                    } else sample.put("status", "no_stable_ready_owned_geometry")
                } finally { screen?.recycle() }
                SystemClock.sleep(20)
            }
            row.put("status", "sample_limit"); error("No correct observed pixels in 80 samples")
        } finally {
            lastRejected?.let { bitmap ->
                try { row.put("lastRejectedFrame", png(bitmap, File(directory, "case-$index-last-rejected.png")))
                    .put("lastRejectedSample", lastRejectedSample) }
                finally { bitmap.recycle() }
            }
        }
    }

    // Exact authored PDF content, independently rendered before measurement. No self-golden reader bitmap.
    // White title, dark page marker/body and page-specific color must all survive compositor capture.
    private fun oracle(frame: Bitmap, expected: Bitmap, pose: Pose): JSONObject {
        val regions = listOf("title" to RectF(.06f, .06f, .90f, .12f), "marker" to RectF(.06f, .31f, .75f, .35f),
            "body" to RectF(.06f, .37f, .94f, .51f), "color" to RectF(.02f, .15f, .98f, .25f))
        val result = JSONObject(); var correct = true
        for ((name, region) in regions) {
            var total = 0; var matches = 0; var signal = 0; var signalMatches = 0; var invisible = 0
            for (y in (region.top * expected.height).toInt() until (region.bottom * expected.height).toInt() step 3)
                for (x in (region.left * expected.width).toInt() until (region.right * expected.width).toInt() step 3) {
                    val color = expected.getPixel(x, y)
                    val p = pose.geometry.itemAt((x + .5f) / expected.width, (y + .5f) / expected.height * pose.geometry.fullHeight)
                    val sx = (pose.itemX + p.x).roundToInt(); val sy = (pose.itemY + p.y).roundToInt()
                    val visible = sx in maxOf(1, pose.clip.left + 1) until minOf(frame.width - 1, pose.clip.right - 1) &&
                        sy in maxOf(1, pose.clip.top + 1) until minOf(frame.height - 1, pose.clip.bottom - 1)
                    if (!visible) invisible++
                    val match = visible && (-1..1).any { dy -> (-1..1).any { dx -> close(color, frame.getPixel(sx + dx, sy + dy)) } }
                    val ink = when (name) {
                        "title" -> Color.red(color) > 220 && Color.green(color) > 220 && Color.blue(color) > 220
                        "color" -> true
                        else -> Color.red(color) < 100 && Color.green(color) < 100 && Color.blue(color) < 100
                    }
                    total++; if (match) matches++
                    if (ink) { signal++; if (match) signalMatches++ }
                }
            val pass = invisible == 0 && total > 0 && signal >= 40 && matches.toDouble() / total >= .97 && signalMatches.toDouble() / signal >= .90
            result.put(name, JSONObject().put("total", total).put("matches", matches).put("signal", signal)
                .put("signalMatches", signalMatches).put("invisibleSamples", invisible)
                .put("status", if (invisible > 0) "oracle_roi_not_fully_visible" else "compared").put("pass", pass))
            correct = correct && pass
        }
        return result.put("correct", correct)
    }

    private fun checkWindow(activity: ReaderTestActivity) {
        activity.verifyTestDisplay()
        val decor = activity.window.decorView
        check(decor.display?.displayId == 0 && decor.isAttachedToWindow && decor.hasWindowFocus() && decor.isShown)
        check(!activity.isFinishing && !activity.isDestroyed)
    }
    private data class ContentGeometry(val bounds: Rect, val densityDpi: Int, val fontScale: Float, val orientation: Int) {
        fun json() = JSONObject().put("leftPx", bounds.left).put("topPx", bounds.top)
            .put("widthPx", bounds.width()).put("heightPx", bounds.height()).put("densityDpi", densityDpi)
            .put("fontScale", fontScale).put("orientation", orientation)
    }
    private fun contentGeometry(activity: ReaderTestActivity, root: View): ContentGeometry {
        checkWindow(activity)
        check(root.isLaidOut && root.isAttachedToWindow && root.hasWindowFocus())
        val position = IntArray(2); root.getLocationOnScreen(position)
        return ContentGeometry(Rect(position[0], position[1], position[0] + root.width, position[1] + root.height),
            root.resources.displayMetrics.densityDpi, root.resources.configuration.fontScale, root.resources.configuration.orientation)
    }
    private fun checkGeometry(activity: ReaderTestActivity, root: View, expected: ContentGeometry) {
        check(contentGeometry(activity, root) == expected) { "Owned content geometry changed after admission; no comparable timing credit" }
    }
    private fun awaitLayout(scenario: ActivityScenario<ReaderTestActivity>, root: View): ContentGeometry {
        var previous: ContentGeometry? = null
        var equalSamples = 0
        repeat(100) {
            var measured: ContentGeometry? = null
            scenario.onActivity { activity ->
                if (root.isLaidOut && !root.isLayoutRequested && root.width > 0 && root.height > 0 && root.hasWindowFocus()) {
                    measured = contentGeometry(activity, root)
                    check(root.width in 360..1440) { "Owned content width exceeds the bounded oracle" }
                    check(root.height > root.width * 1.4f) { "This bounded oracle admits tall portrait content only" }
                }
            }
            equalSamples = if (measured != null && measured == previous) equalSamples + 1 else if (measured != null) 1 else 0
            previous = measured
            if (equalSamples >= 3) return checkNotNull(measured)
            SystemClock.sleep(20)
        }
        error("Fixture layout did not become ready")
    }
    private fun environment(scenario: ActivityScenario<ReaderTestActivity>, root: View): JSONObject {
        var value = JSONObject()
        scenario.onActivity { activity -> value = JSONObject().put("displayId", 0).put("viewportWidthPx", root.width)
            .put("viewportHeightPx", root.height).put("densityDpi", root.resources.displayMetrics.densityDpi)
            .put("fontScale", root.resources.configuration.fontScale).put("refreshRate", root.display.refreshRate)
            .put("orientation", root.resources.configuration.orientation).put("activity", activity.javaClass.name)
            .put("animationScales", JSONObject().apply {
                for (key in listOf(Settings.Global.WINDOW_ANIMATION_SCALE, Settings.Global.TRANSITION_ANIMATION_SCALE,
                    Settings.Global.ANIMATOR_DURATION_SCALE)) put(key, Settings.Global.getString(activity.contentResolver, key) ?: JSONObject.NULL)
            }) }
        return value
    }
    private fun all(view: View): List<View> = buildList {
        add(view); if (view is ViewGroup) for (i in 0 until view.childCount) addAll(all(view.getChildAt(i)))
    }
    private fun close(a: Int, b: Int) = abs(Color.red(a) - Color.red(b)) <= 28 &&
        abs(Color.green(a) - Color.green(b)) <= 28 && abs(Color.blue(a) - Color.blue(b)) <= 28
    private fun png(bitmap: Bitmap, file: File): JSONObject {
        check(file.createNewFile())
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        return JSONObject().put("file", file.name).put("sha256", hash(file)).put("bytes", file.length())
    }
    private fun hash(file: File): String {
        require(file.isFile && file.length() in 1..256L * 1024 * 1024)
        return file.inputStream().use { sha(it) }
    }
    private fun sha(stream: java.io.InputStream): String {
        val hash = MessageDigest.getInstance("SHA-256"); val buffer = ByteArray(65536)
        while (true) { val read = stream.read(buffer); if (read < 0) break; hash.update(buffer, 0, read) }
        return hash.digest().joinToString("") { "%02x".format(it) }
    }
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    companion object {
        private val SHA = Regex("[a-f0-9]{64}")
        private const val PDF_SHA = "931a3bf2bbae2ff72fdc96f33b37897992e4bfd4317e25d8d6861264235d7c4f"
    }
}
