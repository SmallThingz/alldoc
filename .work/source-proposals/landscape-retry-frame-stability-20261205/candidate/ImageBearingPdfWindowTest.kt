package app.smallthingz.alldoc.ui

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.InputDevice
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.core.view.descendants
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.OwnedReaderActivityInvoker
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.internal.platform.ServiceLoaderWrapper
import androidx.test.internal.platform.app.ActivityInvoker
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.DocumentEngine
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppAppearanceStore
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class ImageBearingPdfWindowTest {
    private val original = ThemeSettings(ReadingMode.ORIGINAL, paper = false, tint = false)
    private val adaptive = original.copy(mode = ReadingMode.ADAPTIVE)
    private val appearance = AppAppearance(AppTheme.DARK, paper = false, tint = false)
    private val fit = ViewportState()
    private val zoom = ViewportState(zoom = 2f, centerX = 88f / 128, centerY = 40f / 128)

    // The fixture strokes x=8..110 at PDF y=32 with width 2. In top-origin coordinates
    // the stroke is centered at y=96, separate from the raster and the text glyphs.
    private val authoredStroke = Probe("authored-stroke", 88, 96, null)

    // mixed.pdf embeds these four RGB texels (in PDF image row order) at x=64..112,
    // y=16..64 from the top of its 128-point page. Sample well inside each quadrant.
    private val probes = listOf(
        Probe("image-top-left", 75, 26, Color.WHITE), Probe("image-top-right", 101, 26, Color.rgb(1, 2, 3)),
        Probe("image-bottom-left", 75, 54, Color.rgb(240, 0, 128)), Probe("image-bottom-right", 101, 54, Color.rgb(0, 136, 32)),
        Probe("paper", 60, 40, null), authoredStroke,
    )

    @Test(timeout = 55_000)
    fun mixedPdfPreservesAuthoredImageThroughAdaptiveZoomAndFit() = runPdf(false)

    @Test(timeout = 55_000)
    fun mixedAdaptivePdfRetainsAuthoredPixelsAcrossLivePinchAndPan() = runPdf(true)

    @Test(timeout = 55_000)
    fun scanKeepsAuthoredPixelsInAdaptiveDarkAtFitHeldAndSettledZoom() = runPdf(gesture = true, scan = true)

    private fun runPdf(gesture: Boolean, scan: Boolean = false) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        if (scan) require(listOf("listener", "alldocDisplayId", "alldocHeadless").none(args::containsKey))
        val nonce = args.getString("alldocEvidenceNonce")
        val prefix = when {
            scan -> "pdf-scan-adaptive-dark"
            gesture -> "pdf-image-gesture"
            else -> "pdf-image-window"
        }
        val name = if (scan) "scan.pdf" else "mixed.pdf"
        val asset = "pdf-reader/$name"
        val expectedSha = if (scan) SCAN_SHA else SOURCE_SHA
        val initialSettings = if (scan) adaptive else original
        val directory = nonce?.let {
            require(it.matches(Regex("[0-9a-fA-F]{8,64}"))) { "Expected a hexadecimal evidence nonce" }
            File(instrumentation.targetContext.cacheDir, "$prefix-$it").also { path ->
                check(path.mkdir()) { "Evidence nonce must be fresh" }
            }
        }
        val phases = JSONArray()
        val report = JSONObject().put("schema", 1).put("nonce", nonce ?: JSONObject.NULL)
            .put("asset", asset).put("status", "failed").put("phases", phases)
            .put("scope", when {
                scan -> "owned scan window; stable Adaptive Dark; authored scan patches at fit, held pinch, release and required detail"
                gesture -> "owned PDF window; two-pointer pinch and centroid pan; committed source-color patches"
                else -> "owned PDF reader window; model viewport requests; image, paper and authored stroke patches per capture"
            })
        var primaryFailure: Throwable? = null
        try {
            val bytes = instrumentation.context.assets.open(asset).use { it.readBytes() }
            assertEquals(expectedSha, sha(bytes))
            ReaderPersistenceTest().Fixture().use { fixture ->
                val source = File(fixture.context.filesDir, name).apply { writeBytes(bytes) }
                val before = sha(source.readBytes())
                assertEquals(expectedSha, before)
                report.put("sourceSha256Before", before).put("sourceBytes", bytes.size)
                var failure: Throwable? = null
                try {
                    fixture.store.saveCopySettings(CopySettings(enabled = false))
                    val scanWitness = if (scan) scanReference(fixture.context, source, bytes, report) else null
                    AppAppearanceStore(fixture.context).writeAppearance(appearance)
                    fixture.launch(width = 0)
                    fixture.act { it.setAppearance(initialSettings) }
                    fixture.stateBarrier()
                    val reader = fixture.reader
                    checkOwnedPdfWindowFixtureAdmission()
                    launchReaderTestActivity().use { scenario ->
                        var route: NativeReaderDocumentRoute? = null
                        var binding: Job? = null
                        var mountedFailure: Throwable? = null
                        try {
                            scenario.onActivity { activity ->
                                activity.verifyTestDisplay()
                                val mounted = NativeReaderDocumentRoute(activity, reader, {}, {}, {})
                                route = mounted
                                activity.setContentView(mounted.view)
                                binding = activity.lifecycleScope.launch { reader.changes.collect { mounted.bind(true) } }
                                mounted.bind(true)
                                reader.open(Uri.fromFile(source), mimeHint = "application/pdf")
                            }
                            val root = requireNotNull(route).view as ViewGroup
                            await(scenario, "PDF admission") {
                                assertNull(reader.error)
                                reader.readerVisible && !reader.loading && reader.documentHash == before
                            }
                            var epoch = 0L
                            scenario.onActivity {
                                assertEquals(1, reader.info?.pageCount)
                                epoch = reader.documentId
                                reader.setTextMode(false, epoch)
                                reader.setHorizontalPages(false, epoch)
                                if (scan) {
                                    assertEquals("Open the scan directly in Adaptive Dark", adaptive, reader.effectiveSettings)
                                    reader.setHideMargins(false)
                                } else reader.setAppearance(original, epoch)
                            }
                            if (scanWitness != null) {
                                val fitted = capturePhase(scenario, root, reader, epoch, "adaptive-fit",
                                    adaptive, fit, phases, directory, scan = scanWitness)
                                val motion = JSONObject().also { report.put("motion", it) }
                                lateinit var heldPose: ViewportState
                                performPageGesture(scenario, fitted, reader, epoch, motion, scanPinch = true) { label ->
                                    scenario.onActivity { heldPose = requireNotNull(fitted.pages.displayedPagePose(0)).copy() }
                                    assertTrue("The held pinch must actually enlarge the scan", heldPose.zoom >= SCAN_MIN_ZOOM)
                                    val captured = capturePhase(scenario, root, reader, epoch, label, adaptive, heldPose,
                                        phases, directory, held = true, scan = scanWitness)
                                    assertTrue("Held scan capture must show the enlarged raster",
                                        captured.geometry.scale >= fitted.geometry.scale * SCAN_MIN_ZOOM)
                                }
                                lateinit var released: ViewportState
                                await(scenario, "released and settled Adaptive Dark scan") {
                                    val ready = fitted.pages.displayedPagePose(0)
                                    val demand = readerRenderDemandSnapshot(reader)
                                    if (ready == null || ready != reader.viewport || ready.zoom < SCAN_MIN_ZOOM ||
                                        !scanMotionMatches(demand, held = false)) return@await false
                                    released = ready.copy()
                                    true
                                }
                                val settled = capturePhase(scenario, root, reader, epoch, "adaptive-settled", adaptive, released,
                                    phases, directory, scan = scanWitness)
                                assertTrue("Settled scan capture must show the enlarged raster",
                                    settled.geometry.scale >= fitted.geometry.scale * SCAN_MIN_ZOOM)
                                val detailPose = placeScanDetail(scenario, fitted, reader, epoch, report)
                                capturePhase(scenario, root, reader, epoch, "adaptive-settled-detail", adaptive, detailPose,
                                    phases, directory, scan = scanWitness, requireScanDetail = true)
                            } else if (gesture) {
                                scenario.onActivity { reader.setAppearance(adaptive, epoch) }
                                val initial = capturePhase(scenario, root, reader, epoch, "gesture-start", adaptive, fit, phases, directory)
                                val motion = JSONObject().also { report.put("motion", it) }
                                performPageGesture(scenario, initial, reader, epoch, motion) { label ->
                                    lateinit var drawnPose: ViewportState
                                    scenario.onActivity { drawnPose = requireNotNull(initial.pages.displayedPagePose(0)).copy() }
                                    capturePhase(scenario, root, reader, epoch, label, adaptive, drawnPose,
                                        phases, directory, held = true)
                                }
                                lateinit var observed: ViewportState
                                await(scenario, "released gesture pose") {
                                    observed = reader.viewport.copy()
                                    observed.zoom > 1.1f && initial.pages.displayedPagePose(0) == observed
                                }
                                capturePhase(scenario, root, reader, epoch, "gesture-end", adaptive, observed, phases, directory)
                            } else {
                                val originalFit = capturePhase(scenario, root, reader, epoch, "original-fit", original, fit, phases, directory)
                                scenario.onActivity { reader.setAppearance(adaptive, epoch) }
                                val adaptiveFit = capturePhase(scenario, root, reader, epoch, "adaptive-fit", adaptive, fit, phases, directory)
                                assertNotSame("Adaptive fit must replace the original raster", originalFit.base.bitmap, adaptiveFit.base.bitmap)
                                scenario.onActivity { reader.updateViewport(zoom, epoch) }
                                val adaptiveZoom = capturePhase(scenario, root, reader, epoch, "adaptive-zoom", adaptive, zoom, phases, directory)
                                assertTrue("2x must magnify the drawn page", adaptiveZoom.geometry.scale > 1.9f * adaptiveFit.geometry.scale)
                                scenario.onActivity { reader.updateViewport(fit, epoch) }
                                val back = capturePhase(scenario, root, reader, epoch, "adaptive-fit-return", adaptive, fit, phases, directory)
                                assertEquals("Fit must restore the original adaptive page scale", adaptiveFit.geometry.scale, back.geometry.scale, .5f)
                            }
                        } catch (error: Throwable) {
                            mountedFailure = error
                            throw error
                        } finally {
                            try {
                                scenario.onActivity { binding?.cancel(); route?.dispose() }
                            } catch (cleanup: Throwable) {
                                mountedFailure?.addSuppressed(cleanup) ?: throw cleanup
                            }
                        }
                    }
                } catch (error: Throwable) {
                    failure = error
                    throw error
                } finally {
                    try {
                        val after = source.readBytes()
                        report.put("sourceSha256After", sha(after))
                        assertArrayEquals("Opened fixture bytes changed", bytes, after)
                        assertFalse("Fixture copy setting changed", fixture.store.copySettings().enabled)
                    } catch (verification: Throwable) {
                        failure?.addSuppressed(verification) ?: throw verification
                    }
                }
            }
            report.put("status", "passed")
        } catch (failure: Throwable) {
            primaryFailure = failure
            report.put("error", failure.javaClass.simpleName).put("message", failure.message ?: "")
            throw failure
        } finally {
            try {
                if (directory != null) File(directory, "report.json").writeText(report.toString(2))
            } catch (writeFailure: Throwable) {
                primaryFailure?.addSuppressed(writeFailure) ?: throw writeFailure
            }
        }
    }

    private fun performPageGesture(scenario: ActivityScenario<ReaderTestActivity>, initial: Frame, reader: ReaderModel,
        epoch: Long, motion: JSONObject, scanPinch: Boolean = false, captureHeld: (String) -> Unit) {
        val pages = initial.pages
        val down = SystemClock.uptimeMillis()
        var radius = 0f
        var focusX = 0f
        var focusY = 0f
        var drift = 0f
        var active = 0
        lateinit var token: android.os.IBinder
        lateinit var owner: ReaderTestActivity
        val anchorTolerancePx = 3f // item placement + child/window integer rounding
        val anchorX = if (scanPinch) .5f else 85f / 128
        val anchorY = if (scanPinch) .5f else 40f / 128
        val growBy = if (scanPinch) SCAN_MIN_ZOOM else 1.1f
        val leftTravel = if (scanPinch) 2f else 2.4f
        val exposed = Rect()
        scenario.onActivity { activity ->
            val config = android.view.ViewConfiguration.get(activity)
            val minSpan = config.scaledMinimumScalingSpan
            val spanSlop = 2 * config.scaledTouchSlop
            motion.put("minimumScalingSpanPx", minSpan).put("spanSlopPx", spanSlop)
                .put("anchorTolerancePx", anchorTolerancePx.toDouble())
            activity.verifyTestDisplay()
            owner = activity
            token = requireNotNull(pages.windowToken)
            check(pages.rootView === activity.window.decorView && reader.documentId == epoch)
            val target = initial.geometry.itemAt(anchorX, anchorY * initial.geometry.fullHeight)
            focusX = initial.child.left + target.x
            focusY = initial.child.top + target.y

            val childClip = Rect()
            val visibleWindow = Rect()
            pages.getWindowVisibleDisplayFrame(visibleWindow)
            val location = IntArray(2).also(pages::getLocationOnScreen)
            visibleWindow.offset(-location[0], -location[1])
            val pageVisible = initial.child.getLocalVisibleRect(childClip)
            childClip.offset(initial.child.left - initial.child.scrollX, initial.child.top - initial.child.scrollY)
            if (!pageVisible || !pages.getLocalVisibleRect(exposed) ||
                !exposed.intersect(childClip) || !exposed.intersect(visibleWindow)) exposed.setEmpty()

            val preferred = minOf(pages.width * .12f, (pages.width - focusX) / 2.4f, focusX / 2.4f)
            // From the final-span and optional pan-distance gates below (strict lower bound).
            val minimum = maxOf(5f * minSpan / 16f, 30f * spanSlop / 31f,
                if (scanPinch) 0f else 5f * anchorTolerancePx)
            // The right finger reaches x + 2r. The mixed-page case also pans left by .4r.
            val right = exposed.right - 1f
            val maximum = minOf((right - focusX) / 2f, (focusX - exposed.left) / leftTravel)
            fun fits(r: Float) = r > 0f && 4 * r > 1.25f * maxOf(minSpan.toFloat(), 2 * r + spanSlop + r / 6) &&
                (scanPinch || r * .4f > 2 * anchorTolerancePx) && focusX + 2 * r <= right &&
                (focusX - if (scanPinch) 0f else r * .4f) - 2 * r >= exposed.left
            val middle = minimum + (maximum - minimum) / 2f
            radius = when {
                fits(preferred) -> preferred
                fits(middle) -> middle
                else -> maximum
            }
            motion.put("focusX", focusX.toDouble()).put("focusY", focusY.toDouble())
                .put("pagesWidthPx", pages.width).put("exposedInPages", exposed.toShortString())
                .put("preferredRadiusPx", preferred.toDouble()).put("minimumRadiusExclusivePx", minimum.toDouble())
                .put("maximumRadiusPx", maximum.toDouble()).put("candidateRadiusPx", radius.toDouble())
                .put("initialSpanPx", (2 * radius).toDouble()).put("finalSpanPx", (4 * radius).toDouble())
                .put("activationWithSlopPx", (2 * radius + spanSlop + radius / 6).toDouble())
            check(!exposed.isEmpty && focusY in maxOf(1f, exposed.top.toFloat())..(exposed.bottom - 1f) &&
                fits(radius)) { "No admitted exposed pinch path: $motion" }
        }
        val startRadius = radius
        fun send(action: Int, count: Int) = scenario.onActivity { activity ->
            activity.verifyTestDisplay()
            check(activity === owner && pages.windowToken === token && pages.isAttachedToWindow &&
                pages.rootView === activity.window.decorView && reader.documentId == epoch)
            if (action != MotionEvent.ACTION_CANCEL) check(pages.isShown && pages.hasWindowFocus())
            val props = Array(count) { i -> MotionEvent.PointerProperties().apply {
                id = i; toolType = MotionEvent.TOOL_TYPE_FINGER
            } }
            val coords = Array(count) { i -> MotionEvent.PointerCoords().apply {
                x = focusX + drift + if (i == 0) -radius else radius
                y = focusY; pressure = 1f; size = 1f
                if (action != MotionEvent.ACTION_CANCEL) {
                    check(x in 0f..(pages.width - 1f) && x in exposed.left.toFloat()..(exposed.right - 1f) &&
                        y in exposed.top.toFloat()..(exposed.bottom - 1f) && y in 1f..(pages.height - 1f))
                }
            } }
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, count, props, coords,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            try { check(pages.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        // Read completed draw geometry while both fingers remain down. A pending model pose
        // or a previous page publication cannot satisfy either movement observation.
        fun drawn(label: String, accepts: (Float, Float) -> Boolean): Pair<Float, Float> {
            var result = 0f to 0f
            await(scenario, label) {
                val dump = StringWriter().also { pages.dumpPageFrame("", PrintWriter(it)) }.toString()
                val frame = JSONObject(dump.substringAfter('='))
                if (!readerVisibleDrawsCompleted(frame, epoch, listOf(0))) return@await false
                val draw = frame.getJSONArray("pages").getJSONObject(0).getJSONObject("draw")
                    .getJSONObject("lastCompletedImageDraw")
                val geometry = pages.pageGeometry(0) ?: return@await false
                val placed = draw.getJSONObject("geometry")
                if (listOf("scale" to geometry.scale, "centerX" to geometry.centerX,
                        "sourceLeft" to geometry.source.left, "sourceRight" to geometry.source.right)
                    .any { (key, value) -> placed.getJSONObject(key).getInt("rawBits") != value.toRawBits() })
                    return@await false
                val item = geometry.itemAt(anchorX, anchorY * geometry.fullHeight)
                val child = pages.layoutManager?.findViewByPosition(0) ?: return@await false
                result = geometry.scale to (child.left + item.x)
                accepts(result.first, result.second).also { ok -> if (ok) motion.put(label, JSONObject()
                    .put("scale", result.first.toDouble()).put("landmarkX", result.second.toDouble())
                    .put("publicationEpoch", frame.getLong("publicationEpoch"))) }
            }
            return result
        }
        var failure: Throwable? = null
        try {
            active = 1; send(MotionEvent.ACTION_DOWN, 1)
            active = 2; send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2)
            // Event cadence only. Acceptance waits for the actual held draw and its owned capture.
            repeat(12) { i ->
                radius = startRadius * (1 + (i + 1) / 12f)
                SystemClock.sleep(16); send(MotionEvent.ACTION_MOVE, 2)
            }
            val pinch = drawn("pinch-held") { scale, x ->
                scale > initial.geometry.scale * growBy && abs(x - focusX) <= anchorTolerancePx
            }
            captureHeld("pinch-held")
            if (!scanPinch) {
                repeat(8) { i ->
                    drift = -startRadius * .4f * (i + 1) / 8
                    SystemClock.sleep(16); send(MotionEvent.ACTION_MOVE, 2)
                }
                drawn("pan-held") { scale, x -> abs(scale - pinch.first) < pinch.first * .02f &&
                    abs(x - (focusX + drift)) <= anchorTolerancePx &&
                    abs((x - pinch.second) - drift) <= anchorTolerancePx }
                captureHeld("pan-held")
            }
            send(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2)
            active = 1; send(MotionEvent.ACTION_UP, 1); active = 0
        } catch (caught: Throwable) { failure = caught; throw caught }
        finally {
            if (active != 0) try { send(MotionEvent.ACTION_CANCEL, active) }
            catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
        }
    }

    private fun placeScanDetail(scenario: ActivityScenario<ReaderTestActivity>, fitted: Frame,
        reader: ReaderModel, epoch: Long, report: JSONObject): ViewportState {
        // PageRasterSizing caps the full raster's requested width at 4096.
        // Demand more drawn pixels than that cap plus nativePageVisibleRegion's 1% threshold.
        val pose = ViewportState(zoom = maxOf(2f, SCAN_DETAIL_DRAW_WIDTH / fitted.geometry.scale))
        val placement = JSONObject().put("pose", pose.toString()).put("fitScale", fitted.geometry.scale)
            .put("targetDrawnWidth", SCAN_DETAIL_DRAW_WIDTH)
        report.put("scanDetailPlacement", placement)
        assertTrue("The measured fit cannot reach scan detail within the supported zoom: $placement",
            pose.zoom <= ViewportState.MAX_ZOOM)
        val pages = fitted.pages
        scenario.onActivity {
            assertEquals(epoch, reader.documentId)
            reader.updateViewport(pose, epoch)
        }
        // Normal mode places page Y through the list, separately from the model's zoom center.
        await(scenario, "place the four scan anchors at the settled detail pose", placement) { activity ->
            assertEquals(epoch, reader.documentId)
            if (!pages.isAttachedToWindow || !pages.isShown || !pages.hasWindowFocus() ||
                pages.rootView !== activity.window.decorView || reader.viewport != pose ||
                pages.displayedPagePose(0) != pose || pages.isComputingLayout ||
                pages.hasPendingAdapterUpdates() || pages.isLayoutRequested ||
                pages.scrollState != RecyclerView.SCROLL_STATE_IDLE) return@await false
            val child = pages.layoutManager?.findViewByPosition(0) ?: return@await false
            if (!child.isAttachedToWindow || !child.isShown || child.isLayoutRequested) return@await false
            val geometry = pages.pageGeometry(0) ?: return@await false
            if (geometry.scale <= SCAN_FULL_RASTER_CAP * 1.01f) return@await false
            val visible = Rect()
            if (!pages.getLocalVisibleRect(visible)) return@await false
            val top = maxOf(visible.top, pages.paddingTop)
            val bottom = minOf(visible.bottom, pages.height - pages.paddingBottom)
            val center = geometry.itemAt(.5f, .5f * geometry.fullHeight)
            val y = child.top - child.scrollY + center.y
            val dy = (y - (top + bottom) / 2f).roundToInt()
            placement.put("drawnWidth", geometry.scale).put("clearTop", top)
                .put("clearBottom", bottom).put("centerOffsetPx", dy)
            if (top >= bottom) return@await false
            if (abs(dy) <= 1) return@await true
            pages.scrollBy(0, dy)
            false
        }
        return pose
    }

    private data class Probe(val name: String, val x: Int, val y: Int, val color: Int?)
    private data class Patch(val probe: Probe, val bounds: Rect)
    private data class ScanWitness(val uri: Uri, val probes: List<Probe>)
    private data class ScanPaint(val motion: String?, val refinement: String)
    private data class Frame(val pages: NativeReaderPages, val child: View, val bounds: Rect,
        val geometry: NativePageGeometry, val base: ReaderPageImage, val baseGeneration: Int, val baseWidth: Int,
        val detail: ReaderPageDetail?, val detailGeneration: Int?, val publicationEpoch: Long, val patches: List<Patch>,
        val scanPaint: ScanPaint?)

    private fun scanReference(context: Context, source: File, bytes: ByteArray, report: JSONObject): ScanWitness {
        val snapshot = File.createTempFile("scan-authored-", ".pdf", source.parentFile)
        val signal = CancellationSignal()
        // scan.pdf object 5: raw row-major 2x2 DeviceRGB, drawn across the whole page by object 6.
        // These ordered anchors come from the authored image stream, independent of either render.
        val authored = listOf(
            Probe("white-top-left", 59, 59, Color.WHITE),
            Probe("near-black-top-right", 69, 59, Color.rgb(1, 2, 3)),
            Probe("magenta-bottom-left", 59, 69, Color.rgb(240, 0, 128)),
            Probe("green-bottom-right", 69, 69, Color.rgb(0, 136, 32)),
        )
        val anchors = JSONArray()
        report.put("authoredScanAnchors", anchors)
        val regions = try {
            snapshot.writeBytes(bytes)
            assertEquals("Original scan reference uses the exact pinned bytes", SCAN_SHA, sha(snapshot.readBytes()))
            DocumentEngine.openSnapshot(context, snapshot, "scan.pdf", "application/pdf", signal).use { document ->
                assertEquals(1, document.info.pageCount)
                val bitmap = document.renderPage(0, 512, original, signal)
                try {
                    assertFalse(bitmap.isRecycled)
                    // Interior points on both sides of the scan's central quadrant boundaries.
                    // Keeping the four probes near page center leaves all four exposed during zoom.
                    authored.map { probe ->
                        val expected = requireNotNull(probe.color)
                        val centerX = probe.x * bitmap.width / 128
                        val centerY = probe.y * bitmap.height / 128
                        val color = bitmap.getPixel(centerX, centerY)
                        val samples = IntArray(25)
                        bitmap.getPixels(samples, 0, 5, centerX - 2, centerY - 2, 5, 5)
                        anchors.put(JSONObject().put("name", probe.name).put("x128", probe.x).put("y128", probe.y)
                            .put("authoredArgb", Integer.toHexString(expected)).put("originalArgb", Integer.toHexString(color)))
                        assertTrue("Original scan reference changed the authored quadrant ${probe.name}: $anchors",
                            samples.all { matches(it, expected) && matches(it, color) })
                        probe.copy(color = color)
                    }
                } finally { bitmap.recycle() }
            }
        } finally { snapshot.delete() }
        return ScanWitness(Uri.fromFile(source), regions)
    }

    private fun scanMotionMatches(demand: JSONObject, held: Boolean): Boolean {
        assertTrue("Scan motion witness is unavailable: $demand", demand.has("zoomAnimationStart") &&
            !demand.getJSONObject("fieldErrors").has("zoomAnimationStart"))
        val active = !demand.isNull("zoomAnimationStart")
        return active == held
    }

    private fun capturePhase(scenario: ActivityScenario<ReaderTestActivity>, root: ViewGroup, reader: ReaderModel,
        epoch: Long, phase: String, settings: ThemeSettings, pose: ViewportState, phases: JSONArray, directory: File?,
        held: Boolean = false, scan: ScanWitness? = null, requireScanDetail: Boolean = false): Frame {
        check(!requireScanDetail || scan != null && !held)
        val observation = JSONObject().put("phase", phase).put("mode", settings.mode.name).put("zoom", pose.zoom)
        if (scan != null) observation.put("detailRequired", requireScanDetail)
        phases.put(observation)
        val palette = DocumentColors.palette(settings)
        fun frame(activity: ReaderTestActivity): Frame? {
            fun pending(reason: String): Frame? { observation.put("lastPending", reason); return null }
            assertEquals("Reader generation changed", epoch, reader.documentId)
            assertEquals("Admitted PDF changed", if (scan == null) SOURCE_SHA else SCAN_SHA, reader.documentHash)
            assertNull(reader.error)
            val decor = activity.window.decorView
            if (root.rootView !== decor || !root.isAttachedToWindow || !root.isShown ||
                !root.hasWindowFocus() || !root.isHardwareAccelerated || decor.isLayoutRequested || root.isLayoutRequested)
                return pending("owned window not ready")
            if (reader.appAppearance != appearance || reader.effectiveSettings != settings || (!held && reader.viewport != pose) ||
                reader.pageLoading || reader.textMode || reader.horizontalPages || reader.hideMargins)
                return pending("reader has not reached requested Normal pose and palette")
            val motion = if (scan != null) {
                assertEquals(scan.uri, reader.source)
                assertEquals(adaptive, settings)
                assertEquals("pdf", reader.info?.format)
                assertEquals(0, reader.page)
                assertFalse("The visible scan has a failed raster request", 0 in reader.failedPages)
                val demand = readerRenderDemandSnapshot(reader)
                if (!scanMotionMatches(demand, held)) return pending("scan pinch/settlement ownership not ready")
                if (held) demand.getString("zoomAnimationStart") else null
            } else null
            val pages = root.descendants.filterIsInstance<NativeReaderPages>().singleOrNull { it.isShown }
                ?: return pending("shown page surface missing")
            val child = pages.layoutManager?.findViewByPosition(0) ?: return pending("page zero missing")
            if (!child.isAttachedToWindow || !child.isShown || child.isLayoutRequested || pages.isLayoutRequested)
                return pending("page layout not settled")
            val base = reader.pageImages[0] ?: return pending("base missing")
            if (base.bitmap.isRecycled) return pending("base retired")
            if (settings == original && base.pdfSource != null) return pending("authored base missing")
            if (settings == adaptive && base.pdfSource?.let {
                    it.applied == (scan == null) && it.paper == (palette.background and 0xffffff) &&
                        it.ink == (palette.foreground and 0xffffff)
                } != true) return pending(if (scan == null) "positive adaptive PDF derivative missing"
                    else "Adaptive Dark scan requires the authored PDF raster")
            val geometry = pages.pageGeometry(0) ?: return pending("page geometry missing")
            if (scan != null && !held && (pages.scrollState != RecyclerView.SCROLL_STATE_IDLE ||
                    pages.isComputingLayout || pages.hasPendingAdapterUpdates()))
                return pending("released scan is still moving or laying out")
            if (pages.displayedPageBitmap(0) !== base.bitmap || pages.displayedPagePose(0) != pose)
                return pending("requested base and pose not drawn")
            val diagnostics = StringWriter().also { pages.dumpPageFrame("", PrintWriter(it)) }.toString()
            if (!diagnostics.startsWith("alldocPageFrame=")) return pending("draw diagnostics missing")
            val drawn = JSONObject(diagnostics.substringAfter('='))
            if (!readerVisibleDrawsCompleted(drawn, epoch, listOf(0))) return pending("current page draw pending")
            val rows = drawn.getJSONArray("pages")
            if (rows.length() != 1) return pending("unexpected mounted pages")
            val completed = rows.getJSONObject(0).getJSONObject("draw").getJSONObject("lastCompletedImageDraw")
            if (completed.getJSONObject("base").getInt("wrapperTag") != System.identityHashCode(base))
                return pending("completed draw is not the reader's current base")
            if (scan != null) {
                val drawnBase = completed.getJSONObject("base").getJSONObject("bitmap")
                if (drawnBase.getInt("identityTag") != System.identityHashCode(base.bitmap) ||
                    drawnBase.getInt("generationId") != base.bitmap.generationId)
                    return pending("completed scan is not the current base generation")
            }
            val placed = completed.getJSONObject("geometry")
            if (placed.getInt("rotation") != geometry.rotation || listOf(
                    "sourceLeft" to geometry.source.left, "sourceTop" to geometry.source.top,
                    "sourceRight" to geometry.source.right, "sourceBottom" to geometry.source.bottom,
                    "centerX" to geometry.centerX, "centerY" to geometry.centerY,
                    "scale" to geometry.scale, "fullHeight" to geometry.fullHeight,
                ).any { (field, value) -> placed.getJSONObject(field).getInt("rawBits") != value.toRawBits() })
                return pending("completed draw geometry no longer matches the mounted page")
            val detail = reader.pageDetails[0]
            val wanted = pages.pageVisibleRegion(0)
            val drawnDetail = completed.optJSONObject("detail")
            if (requireScanDetail && (geometry.scale <= SCAN_FULL_RASTER_CAP * 1.01f || wanted == null ||
                    maxOf(geometry.scale / base.bitmap.width,
                        geometry.scale * geometry.fullHeight / base.bitmap.height) <= 1.01f))
                return pending("required detail phase lacks real visible detail demand")
            // During manipulation a completed base-only draw is valid. If a tile was drawn,
            // bind its identity below; the window patches also inspect the composed result.
            if (held && drawnDetail == null) {
                // Refinement can be deferred until both fingers lift.
            } else if (wanted != null) {
                if (detail == null || detail.bitmap.isRecycled || drawnDetail == null ||
                    !pageDetailCovers(detail.region, wanted, 1) ||
                    drawnDetail.getInt("wrapperTag") != System.identityHashCode(detail) ||
                    drawnDetail.getJSONObject("bitmap").getInt("identityTag") != System.identityHashCode(detail.bitmap) ||
                    drawnDetail.getJSONObject("bitmap").getInt("generationId") != detail.bitmap.generationId)
                    return pending("current visible detail not drawn")
                if (requireScanDetail) {
                    val region = drawnDetail.getJSONObject("region")
                    if (drawnDetail.getInt("regionOutputWidth") != detail.region.width ||
                        drawnDetail.getInt("regionOutputHeight") != detail.region.height ||
                        listOf("left" to detail.region.left, "top" to detail.region.top,
                            "right" to detail.region.right, "bottom" to detail.region.bottom).any { (key, value) ->
                            region.getJSONObject(key).getInt("rawBits") != value.toRawBits()
                        }) return pending("drawn scan detail has a different source crop")
                }
            } else if (detail != null || drawnDetail != null) return pending("obsolete detail still present")
            val scanPaint = if (scan != null) {
                val refinement = when {
                    drawnDetail != null -> "visible-detail"
                    held -> "held-base"
                    pose.zoom == 1f -> "fit-base"
                    geometry.scale > base.bitmap.width * 1.01f ||
                        geometry.scale * geometry.fullHeight > base.bitmap.height * 1.01f ->
                        return pending("zoomed scan has neither current detail nor a resolved base")
                    else -> "resolved-base"
                }
                ScanPaint(motion, refinement)
            } else null
            val at = IntArray(2).also(child::getLocationInWindow)
            val exposed = Rect()
            if (!child.getLocalVisibleRect(exposed)) return pending("page not visible")
            exposed.offset(at[0] - child.scrollX, at[1] - child.scrollY)
            val screen = IntArray(2).also(decor::getLocationOnScreen)
            val window = IntArray(2).also(decor::getLocationInWindow)
            val bounds = Rect(window[0], window[1], window[0] + decor.width, window[1] + decor.height)
            val patches = (scan?.probes ?: probes).map { probe ->
                val center = geometry.itemAt(probe.x / 128f, probe.y * geometry.fullHeight / 128f)
                val x = at[0] + center.x.roundToInt()
                val y = at[1] + center.y.roundToInt()
                Patch(probe, Rect(x - 2, y - 2, x + 3, y + 3))
            }
            val safe = Rect().also(decor::getWindowVisibleDisplayFrame).apply {
                offset(window[0] - screen[0], window[1] - screen[1])
            }
            if (patches.any { !bounds.contains(it.bounds) || !safe.contains(it.bounds) || !exposed.contains(it.bounds) })
                return pending("authored sample patches are clipped")
            if (geometry.rotation != 0) return pending("authored sample patches require an unrotated page")
            val unobscured = if (scan == null) {
                val stroke = patches.single { it.probe === authoredStroke }.bounds
                // Leave a quarter-point at either long edge and a full point at either end.
                val topLeft = geometry.itemAt(9f / 128, 95.25f * geometry.fullHeight / 128)
                val bottomRight = geometry.itemAt(109f / 128, 96.75f * geometry.fullHeight / 128)
                val strokeInterior = RectF(at[0] + topLeft.x, at[1] + topLeft.y,
                    at[0] + bottomRight.x, at[1] + bottomRight.y)
                if (!strokeInterior.contains(RectF(stroke))) return pending("stroke patch would sample an antialiased edge")
                listOf(stroke)
            } else {
                if (!held && drawnDetail != null) {
                    val region = requireNotNull(detail).region
                    if (patches.any { patch ->
                            val first = geometry.sourceAt((patch.bounds.left - at[0]).toFloat(), (patch.bounds.top - at[1]).toFloat())
                            val last = geometry.sourceAt((patch.bounds.right - at[0]).toFloat(), (patch.bounds.bottom - at[1]).toFloat())
                            first.x < region.left || first.y / geometry.fullHeight < region.top ||
                                last.x > region.right || last.y / geometry.fullHeight > region.bottom
                        }) return pending("settled scan detail does not actually cover the probes")
                }
                patches.map(Patch::bounds)
            }
            val chrome = root.descendants.filterIsInstance<NativeDocumentChrome>().singleOrNull { it.isShown }
                ?: return pending("reader chrome owner unavailable")
            if (chrome.currentDialog != null) return pending("reader dialog may obscure authored pixels")
            val overlays = (0 until chrome.childCount).map(chrome::getChildAt) + pages.selectionNoticeView
            if (overlays.any { overlay ->
                    if (!overlay.isAttachedToWindow || !overlay.isShown) return@any false
                    val clip = Rect()
                    if (!overlay.getLocalVisibleRect(clip)) return@any false
                    val origin = IntArray(2).also(overlay::getLocationInWindow)
                    clip.offset(origin[0] - overlay.scrollX, origin[1] - overlay.scrollY)
                    unobscured.any { Rect.intersects(it, clip) }
                }) return pending("reader chrome or selection notice obscures authored pixels")
            observation.put("lastPending", JSONObject.NULL)
            val stampedDetail = if (scan != null && drawnDetail == null) null else detail
            return Frame(pages, child, bounds, geometry, base, base.bitmap.generationId, base.bitmap.width,
                stampedDetail, stampedDetail?.bitmap?.generationId, drawn.getLong("publicationEpoch"), patches, scanPaint)
        }
        await(scenario, phase, observation) { frame(it) != null }
        val (ready, bitmap) = copyOwnedSettledReaderWindow(scenario, root, phase, Frame::bounds, stamp = ::frame)
        try {
            observation.put("publicationEpoch", ready.publicationEpoch).put("window", ready.bounds.toShortString())
                .put("drawnScale", ready.geometry.scale).put("adaptiveApplied", ready.base.pdfSource?.applied == true)
                .put("baseWidth", ready.baseWidth).put("detailRegion", ready.detail?.region?.toString() ?: JSONObject.NULL)
            ready.scanPaint?.let {
                observation.put("appTheme", appearance.theme.name).put("pose", pose.toString())
                    .put("motionStart", it.motion ?: JSONObject.NULL).put("refinement", it.refinement)
                    .put("baseGeneration", ready.baseGeneration).put("detailGeneration", ready.detailGeneration ?: JSONObject.NULL)
            }
            if (directory != null) {
                val png = File(directory, "$phase.png")
                check(png.createNewFile())
                png.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                observation.put("png", JSONObject().put("path", "cache/${directory.name}/${png.name}")
                    .put("bytes", png.length()).put("sha256", sha(png.readBytes())))
            }
            val samples = JSONArray()
            observation.put("samples", samples)
            for ((probe, windowBounds) in ready.patches) {
                val patch = Rect(windowBounds).apply { offset(-ready.bounds.left, -ready.bounds.top) }
                val pixels = IntArray(patch.width() * patch.height())
                bitmap.getPixels(pixels, 0, patch.width(), patch.left, patch.top, patch.width(), patch.height())
                val expected = when {
                    probe !== authoredStroke -> probe.color ?: palette.background
                    settings.mode == ReadingMode.ORIGINAL -> Color.BLACK
                    else -> palette.foreground
                }
                samples.put(JSONObject().put("name", probe.name).put("boundsInPng", patch.toShortString())
                    .put("expectedArgb", Integer.toHexString(expected))
                    .put("actualArgb", JSONArray(pixels.distinct().map(Integer::toHexString))))
                // Interior solid texels allow one sRGB rounding code per channel in the window copy.
                assertTrue("$phase ${probe.name} did not preserve source pixels: $samples", pixels.all { matches(it, expected) })
            }
        } finally { bitmap.recycle() }
        return ready
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, phase: String, observation: JSONObject? = null,
        ready: (ReaderTestActivity) -> Boolean) {
        val until = SystemClock.uptimeMillis() + 7_000
        while (SystemClock.uptimeMillis() < until) {
            var settled = false
            scenario.onActivity { it.verifyTestDisplay(); settled = ready(it) }
            if (settled) return
            SystemClock.sleep(25)
        }
        throw AssertionError("$phase did not settle: $observation")
    }

    private fun matches(actual: Int, expected: Int): Boolean = Color.alpha(actual) == 255 &&
        abs(Color.red(actual) - Color.red(expected)) <= 1 && abs(Color.green(actual) - Color.green(expected)) <= 1 &&
        abs(Color.blue(actual) - Color.blue(expected)) <= 1

    private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private companion object {
        const val SOURCE_SHA = "15f4faf3ae859672ad85d598d9a745a9ff8e06f123cd412f4305d8be172e9c95"
        const val SCAN_SHA = "20a59fa2a34458cce43d01a961690a133363a9cd88bd8003121e33c9f0505ba1"
        const val SCAN_MIN_ZOOM = 1.25f
        const val SCAN_FULL_RASTER_CAP = 4096
        const val SCAN_DETAIL_DRAW_WIDTH = 4352f
    }
}

internal fun checkOwnedPdfWindowFixtureAdmission() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    check(ServiceLoaderWrapper.loadSingleServiceOrNull(ActivityInvoker::class.java) is OwnedReaderActivityInvoker) {
        "Exact fixture teardown invoker is missing"
    }
    if (InstrumentationRegistry.getArguments().getString("alldocDisplayId") != null) return
    // AndroidX ordinary launch adds CLEAR_TASK. Do not admit it over an existing target task.
    check(instrumentation.targetContext.getSystemService(ActivityManager::class.java).appTasks.isEmpty()) {
        "Existing target app task: fixture launch refused"
    }
    var idle = false
    instrumentation.runOnMainSync {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        idle = Stage.values().filter { it != Stage.DESTROYED }.all { monitor.getActivitiesInStage(it).isEmpty() }
    }
    check(idle) { "Existing target or test Activity: fixture launch refused" }
}

internal data class OwnedSettledReaderWindow<T : Any>(val frame: T, val bitmap: Bitmap)

// Readiness may lapse before the committing pre-draw. The strict helper still requires
// its committed candidate to equal both PixelCopy boundary samples; it never retries them.
internal fun <T : Any> copyOwnedSettledReaderWindow(
    scenario: ActivityScenario<ReaderTestActivity>, root: View, phase: String,
    bounds: (T) -> Rect, deadline: Long = SystemClock.uptimeMillis() + 3_000,
    stamp: (ReaderTestActivity) -> T?,
): OwnedSettledReaderWindow<T> {
    lateinit var accepted: T
    val bitmap = copyOwnedCommittedReaderWindow(scenario, root, phase, bounds, deadline) { activity ->
        stamp(activity)?.also { accepted = it }
    }
    // On successful return the final sample equals the committed candidate.
    return OwnedSettledReaderWindow(accepted, bitmap)
}

/** A rejected copy, never an accepted image with relabelled frame metadata. */
internal class CaptureCandidateSuperseded : AssertionError("Post-copy candidate superseded")

/** One opt-in recapture; ordinary callers and all strict-boundary tests retain their defaults. */
internal fun <T : Any> copyOwnedReplacingReaderWindow(
    scenario: ActivityScenario<ReaderTestActivity>, root: View, phase: String,
    bounds: (T) -> Rect, deadline: Long,
    acceptsReplacement: (T, T) -> Boolean,
    onAttempt: (Int) -> Unit, onDiscard: (T, T) -> Unit,
    // Deterministic Android regression barrier after real PixelCopy, never used by document callers.
    afterCopyForTest: ((Int, Bitmap) -> Unit)? = null,
    stamp: (ReaderTestActivity) -> T?,
): OwnedSettledReaderWindow<T> {
    lateinit var owner: ReaderTestActivity
    lateinit var window: android.view.Window
    lateinit var decor: View
    lateinit var token: android.os.IBinder
    scenario.onActivity { activity ->
        activity.verifyTestDisplay()
        owner = activity; window = activity.window; decor = window.decorView
        token = checkNotNull(root.windowToken)
    }
    fun verifyPinned(activity: ReaderTestActivity) {
        activity.verifyTestDisplay()
        assertSame(owner, activity)
        assertSame(window, activity.window)
        assertSame(decor, activity.window.decorView)
        assertSame(decor, root.rootView)
        assertSame(token, root.windowToken)
        assertTrue(root.isAttachedToWindow && root.isShown && root.hasWindowFocus())
        if (SystemClock.uptimeMillis() >= deadline) throw java.util.concurrent.TimeoutException("$phase capture deadline")
    }
    for (attempt in 1..2) {
        if (SystemClock.uptimeMillis() >= deadline) throw java.util.concurrent.TimeoutException("$phase capture deadline")
        scenario.onActivity(::verifyPinned)
        onAttempt(attempt)
        lateinit var accepted: T
        var rejected: Pair<T, T>? = null
        try {
            val bitmap = copyOwnedCommittedWindow(scenario, root, phase, bounds, deadline, ::verifyPinned,
                postCopyReplacement = { before, after ->
                    acceptsReplacement(before, after).also { if (it) rejected = before to after }
                },
                afterCopyForTest = afterCopyForTest?.let { barrier -> { image: Bitmap -> barrier(attempt, image) } },
                stamp = { activity -> stamp(activity)?.also { accepted = it } })
            return OwnedSettledReaderWindow(accepted, bitmap)
        } catch (failure: CaptureCandidateSuperseded) {
            // The inner helper has already recycled this copy. Preserve every rejected attempt.
            val (before, after) = checkNotNull(rejected)
            onDiscard(before, after)
            if (attempt == 2) throw failure
            if (SystemClock.uptimeMillis() >= deadline) {
                throw java.util.concurrent.TimeoutException("$phase recapture deadline").apply { initCause(failure) }
            }
        }
    }
    error("Unreachable capture attempt")
}

internal fun <T : Any> copyOwnedCommittedReaderWindow(scenario: ActivityScenario<ReaderTestActivity>, root: View, phase: String,
    bounds: (T) -> Rect, deadline: Long = SystemClock.uptimeMillis() + 3_000,
    stamp: (ReaderTestActivity) -> T?): Bitmap =
    copyOwnedCommittedWindow(scenario, root, phase, bounds, deadline, { it.verifyTestDisplay() }, stamp = stamp)

internal fun <A : android.app.Activity, T : Any> copyOwnedCommittedWindow(
    scenario: ActivityScenario<A>, root: View, phase: String, bounds: (T) -> Rect, deadline: Long,
    verifyOwner: (A) -> Unit, captureWindow: ((A) -> android.view.Window)? = null,
    postCopyReplacement: ((T, T) -> Boolean)? = null,
    afterCopyForTest: ((Bitmap) -> Unit)? = null, stamp: (A) -> T?,
): Bitmap = copyOwnedCommittedWindow(scenario, root, phase, bounds, deadline, verifyOwner, captureWindow,
    requireMatchingCommits = false, postCopyReplacement = postCopyReplacement, afterCopyForTest = afterCopyForTest,
    stamp = stamp)

internal class MatchingWindowCommits<T : Any> {
    private var lastCommit: T? = null
    private var sampled: T? = null

    // A null sample also marks a traversal skipped while its predecessor's commit is in flight.
    // That predecessor's late callback must neither qualify a pair nor seed the next one.
    fun beforeDraw(frame: T?) {
        sampled = frame
        if (frame != lastCommit) lastCommit = null
    }

    fun acceptCommit(): Boolean {
        val frame = sampled ?: return false
        sampled = null
        val matches = frame == lastCommit
        lastCommit = frame
        return matches
    }
}

internal fun <A : android.app.Activity, T : Any> copyOwnedCommittedWindow(
    scenario: ActivityScenario<A>, root: View, phase: String, bounds: (T) -> Rect, deadline: Long,
    verifyOwner: (A) -> Unit, captureWindow: ((A) -> android.view.Window)?,
    requireMatchingCommits: Boolean, postCopyReplacement: ((T, T) -> Boolean)? = null,
    onFrameCommittedForTest: (() -> Unit)? = null,
    afterCopyForTest: ((Bitmap) -> Unit)? = null, stamp: (A) -> T?,
): Bitmap {
    fun remaining() = (deadline - SystemClock.uptimeMillis()).coerceAtLeast(1)
    lateinit var observer: ViewTreeObserver
    lateinit var preDraw: ViewTreeObserver.OnPreDrawListener
    lateinit var owner: A
    lateinit var ownedWindow: android.view.Window
    lateinit var token: android.os.IBinder
    var pending: Runnable? = null
    val committed = CompletableFuture<T>()
    val matching = if (requireMatchingCommits) MatchingWindowCommits<T>() else null
    fun ownedStamp(activity: A): T? {
        verifyOwner(activity)
        assertSame(owner, activity)
        assertSame(token, root.windowToken)
        if (captureWindow != null) {
            assertSame(ownedWindow, captureWindow(activity))
            assertSame(ownedWindow.decorView, root.rootView)
        }
        return stamp(activity)
    }
    scenario.onActivity { activity ->
        owner = activity
        ownedWindow = captureWindow?.invoke(activity) ?: activity.window
        token = checkNotNull(root.windowToken)
        observer = root.viewTreeObserver
        preDraw = ViewTreeObserver.OnPreDrawListener {
            val previous = pending
            // Replace the registration if the previous pre-draw did not submit a frame.
            if (!committed.isDone) try {
                if (previous != null && !observer.unregisterFrameCommitCallback(previous)) {
                    matching?.beforeDraw(null)
                } else {
                    val before = ownedStamp(activity)
                    matching?.beforeDraw(before)
                    pending = if (before == null) {
                        if (SystemClock.uptimeMillis() < deadline) root.postInvalidateOnAnimation()
                        null
                    } else Runnable {
                        pending = null
                        if (!committed.isDone) try {
                            onFrameCommittedForTest?.invoke()
                            if (matching == null || matching.acceptCommit()) committed.complete(before)
                            else if (SystemClock.uptimeMillis() < deadline) root.postInvalidateOnAnimation()
                        } catch (failure: Throwable) { committed.completeExceptionally(failure) }
                    }.also(observer::registerFrameCommitCallback)
                }
            } catch (failure: Throwable) { committed.completeExceptionally(failure) }
            true
        }
        observer.addOnPreDrawListener(preDraw)
        root.postInvalidateOnAnimation()
    }
    val frame = try { committed.get(remaining(), TimeUnit.MILLISECONDS) }
    finally {
        // A submitted callback can already be queued when the wait expires.
        committed.cancel(false)
        scenario.onActivity {
            if (observer.isAlive) {
                observer.removeOnPreDrawListener(preDraw)
                pending?.let(observer::unregisterFrameCommitCallback)
            }
        }
    }
    val result = CompletableFuture<Bitmap>()
    val bitmap = try {
        scenario.onActivity { activity ->
            assertEquals(frame, ownedStamp(activity))
            val captureBounds = bounds(frame)
            check(!captureBounds.isEmpty && captureBounds.width().toLong() * captureBounds.height() <= 16_777_216)
            val image = Bitmap.createBitmap(captureBounds.width(), captureBounds.height(), Bitmap.Config.ARGB_8888)
            try {
                PixelCopy.request(ownedWindow, Rect(captureBounds), image, { status ->
                    if (status == PixelCopy.SUCCESS) {
                        if (!result.complete(image)) image.recycle()
                    } else {
                        image.recycle()
                        result.completeExceptionally(AssertionError("$phase PixelCopy status $status"))
                    }
                }, Handler(Looper.getMainLooper()))
            } catch (failure: Throwable) { image.recycle(); throw failure }
        }
        result.get(remaining(), TimeUnit.MILLISECONDS)
    } catch (failure: Throwable) {
        result.whenComplete { image, _ -> image?.recycle() }
        result.cancel(false)
        throw failure
    }
    try {
        afterCopyForTest?.invoke(bitmap)
        var superseded = false
        scenario.onActivity {
            // Ownership failures and null stamps never become retryable frame replacement.
            val after = ownedStamp(it)
            if (after != null && frame != after && postCopyReplacement?.invoke(frame, after) == true)
                superseded = true
            else assertEquals(frame, after)
        }
        // Emit on the calling thread, avoiding ActivityScenario exception translation.
        if (superseded) throw CaptureCandidateSuperseded()
        return bitmap
    } catch (failure: Throwable) { bitmap.recycle(); throw failure }
}
