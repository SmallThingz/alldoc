package app.smallthingz.alldoc.ui

import android.app.Application
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.PixelCopy
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.Animation
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.BuildConfig
import app.smallthingz.alldoc.MainActivity
import app.smallthingz.alldoc.sources.ExampleDocuments
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.animation.ColorTransition
import smallthingz.ui.components.NativeColorScheme
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeMaterialSwitchView
import smallthingz.ui.components.NativeSurface
import smallthingz.ui.components.NativeTabBar
import smallthingz.ui.components.NativeToggleRow
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.graphics.NoiseTexture
import smallthingz.ui.interaction.view.readCachedAnimatorDurationScale

/** Real MainActivity on the ordinary physical display; separate from every display-scoped selector. */
@RunWith(AndroidJUnit4::class)
class OrdinaryMainActivityFullscreenTest {
    @get:Rule val persistence = ReaderActivityPersistenceRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test(timeout = 90_000)
    @SdkSuppress(minSdkVersion = 30)
    fun ordinaryPresentZoomedArtworkReachesBothReclaimedSystemStrips() =
        recordPresentEdges(PresentEdgeScope.BOTH_SYSTEM_STRIPS)

    @Test(timeout = 90_000)
    @SdkSuppress(minSdkVersion = 30)
    fun ordinaryPresentZoomedArtworkRemainsVisibleBelowShownDock() =
        recordPresentEdges(PresentEdgeScope.SHOWN_DOCK_GAP)

    private enum class PresentEdgeScope(val method: String, val cachePrefix: String) {
        BOTH_SYSTEM_STRIPS("ordinaryPresentZoomedArtworkReachesBothReclaimedSystemStrips", "ordinary-present-edges"),
        SHOWN_DOCK_GAP("ordinaryPresentZoomedArtworkRemainsVisibleBelowShownDock", "ordinary-present-dock-gap"),
    }

    private fun recordPresentEdges(scope: PresentEdgeScope) {
        OrdinaryMainActivityScope.checkAdmission()
        val args = InstrumentationRegistry.getArguments()
        val nonce = requireNotNull(args.getString("alldocEvidenceNonce"))
        require(nonce.matches(Regex("[0-9a-f]{32}")))
        val attributeTiming = args.getString("alldocFullscreenTransitionTiming") == "true"
        if (attributeTiming) require(scope == PresentEdgeScope.SHOWN_DOCK_GAP &&
            BuildConfig.DEBUG && BuildConfig.READER_TIMING) { "Fullscreen attribution requires the debug timing gap case" }
        val directory = File(instrumentation.targetContext.cacheDir, "${scope.cachePrefix}-$nonce")
        check(directory.mkdir())
        val evidence = WindowEvidence(directory, nonce, scope.method)
        var failure: Throwable? = null
        try {
            persistence.runOrdinaryFullscreen { scenario -> runPresentEdgeEvidence(scenario, evidence, scope, attributeTiming) }
            check(evidence.captures.length() == 5)
            evidence.receipt.put("captureStatus", "captured")
        } catch (caught: Throwable) {
            failure = caught
            evidence.receipt.put("failure", caught.toString())
            throw caught
        } finally {
            try { File(directory, "receipt.json").also { check(it.createNewFile()) }.writeText(evidence.receipt.toString(2)) }
            catch (writeFailure: Throwable) { failure?.addSuppressed(writeFailure) ?: throw writeFailure }
        }
    }

    private data class EdgeHome(val decor: Rect, val bars: List<Pair<Boolean, Insets>>, val cutouts: List<Rect>,
        val orientation: Int, val requestedOrientation: Int, val cutoutMode: Int) {
        val statusTop get() = bars[0].second.top
        val navigationBottom get() = bars[1].second.bottom
        val hasStatusStrip get() = bars[0].first && statusTop >= 9
        val hasBothStrips get() = hasStatusStrip && bars[1].first && navigationBottom >= 9
    }

    private data class EdgeInk(val name: String, val source: RectF, val color: Int)
    private data class EdgePatch(val name: String, val screen: Rect, val color: Int)

    @android.annotation.TargetApi(30)
    private fun edgeHome(activity: MainActivity): EdgeHome? {
        OrdinaryMainActivityScope.verify(activity)
        val decor = activity.window.decorView
        if (!decor.hasWindowFocus() || ViewModelProvider(activity)[ReaderModel::class.java].readerVisible ||
            !safeControl(activity, "Open") || !safeControl(activity, "Settings")) return null
        val insets = ViewCompat.getRootWindowInsets(decor) ?: return null
        val screen = screenRect(decor)
        if (screen.left != 0 || screen.top != 0 || screen != activity.windowManager.currentWindowMetrics.bounds) return null
        return EdgeHome(screen, barTypes.map { insets.isVisible(it) to insets.getInsets(it) },
            insets.displayCutout?.boundingRects.orEmpty().map { Rect(it) },
            activity.resources.configuration.orientation, activity.requestedOrientation,
            activity.window.attributes.layoutInDisplayCutoutMode)
    }

    private fun runPresentEdgeEvidence(scenario: ActivityScenario<MainActivity>, evidence: WindowEvidence,
        scope: PresentEdgeScope, attributeTiming: Boolean) {
        val requireBothStrips = scope == PresentEdgeScope.BOTH_SYSTEM_STRIPS
        lateinit var home: EdgeHome
        lateinit var reader: ReaderModel
        awaitActivity(scenario, "Ordinary Home did not expose a sampleable full-window baseline") { activity ->
            assertPrivateOwners(activity)
            reader = ViewModelProvider(activity)[ReaderModel::class.java]
            val baseline = edgeHome(activity) ?: return@awaitActivity false
            home = baseline
            true
        }
        fun captureHome(phase: String) {
            captureWindow(scenario, evidence, phase) { activity ->
                assertEquals("Home bar, orientation or cutout geometry changed", home, edgeHome(activity))
                windowInsetsEvidence(activity).put("orientation", home.orientation)
                    .put("requestedOrientation", home.requestedOrientation)
                    .put("cutouts", JSONArray(home.cutouts.map { it.toShortString() }))
            }
        }
        captureHome("home-before")
        evidence.receipt.put("visibleHomeStatusTop", home.statusTop).put("visibleHomeNavigationBottom", home.navigationBottom)
        if (requireBothStrips) {
            if (!home.hasBothStrips) evidence.receipt.put("captureStatus", "unsupported_system_strips")
            assumeTrue("Need actual visible top status and bottom navigation strips with room for pixel probes", home.hasBothStrips)
        } else {
            fun strip(visible: Boolean, pixels: Int, requirePixels: Boolean) = JSONObject()
                .put("visibleAtHome", visible).put("heightPx", pixels)
                .put("pixelOracle", if (requirePixels) "required" else "not_sampled")
                .put("availability", when {
                    !visible || pixels == 0 -> "inapplicable_no_visible_footprint"
                    pixels < 9 -> "inapplicable_too_thin"
                    else -> "available"
                })
            evidence.receipt.put("qualificationScope", "shown_dock_gap_and_available_status_top")
                .put("systemStrips", JSONObject()
                    .put("statusTop", strip(home.bars[0].first, home.statusTop, home.hasStatusStrip))
                    .put("navigationBottom", strip(home.bars[1].first, home.navigationBottom, requirePixels = false)))
        }

        val ink = listOf(
            EdgeInk("top-left", RectF(0f, 0f, 300f, 420f), 0xffb04723.toInt()),
            EdgeInk("top-right", RectF(300f, 0f, 600f, 420f), 0xff167c60.toInt()),
            EdgeInk("bottom-left", RectF(0f, 420f, 300f, 840f), 0xff72379a.toInt()),
            EdgeInk("bottom-right", RectF(300f, 420f, 600f, 840f), 0xff1857b6.toInt()),
        )
        val file = File(persistence.context.cacheDir, "ordinary-present-edge-witness.pdf")
        writePresentPdf(file, ink)
        val hash = sha256(file)
        evidence.receipt.put("sourceSha256", hash)
        scenario.onActivity { activity ->
            OrdinaryMainActivityScope.verify(activity)
            reader.open(Uri.fromFile(file))
        }
        settledReader(scenario, "edge fixture opened")
        val original = ThemeSettings(ReadingMode.ORIGINAL)
        scenario.onActivity { reader.setAppearance(original, reader.documentId) }
        settledReader(scenario, "authored colors")
        chooseReaderView(scenario, "Present")
        settledReader(scenario, "Present fit", present = true)
        scenario.onActivity { activity ->
            OrdinaryMainActivityScope.verify(activity)
            if (control(activity, "Home") == null) {
                val pages = requireNotNull(readingArea(activity))
                check(requireNotNull(nativeTestAction(pages, "Show reading controls"))())
            }
        }
        awaitActivity(scenario, "Present controls must be shown before zoom") { activity ->
            safeControl(activity, "Home") && safeControl(activity, "View and zoom")
        }
        repeat(2) { step ->
            scenario.onActivity { activity ->
                OrdinaryMainActivityScope.verify(activity)
                check(requireNotNull(nativeTestAction(requireNotNull(readingArea(activity)), "Zoom in"))())
            }
            awaitActivity(scenario, "Real zoom step ${step + 1} did not reach its displayed pose") { activity ->
                val current = frame(activity, present = true) {} ?: return@awaitActivity false
                val target = if (step == 0) 1.5f else 2.25f
                current.displayedPose.zoom == target && current.viewport.zoom == target
            }
        }
        val zoomed = settledReader(scenario, "Presented two-step zoom", present = true)
        assertEquals(hash, zoomed.document)
        assertEquals(2.25f, zoomed.displayedPose.zoom, 0f)
        assertEquals(0, zoomed.page)
        assertEquals(0, zoomed.geometry.rotation)
        assertEquals(RectF(0f, 0f, 1f, zoomed.geometry.fullHeight), zoomed.geometry.source)
        assertEquals(home.decor, zoomed.decor)

        lateinit var readerCutouts: List<Rect>
        lateinit var body: Rect
        lateinit var shownDock: Rect
        fun dockOnScreen(activity: MainActivity): Rect = Rect().also { bounds ->
            check(mountedChrome(activity).visibleDockBounds(bounds)) { "No visible dock for the lower-edge oracle" }
            val root = IntArray(2).also(activity.window.decorView::getLocationOnScreen)
            bounds.offset(root[0], root[1])
        }
        scenario.onActivity { activity ->
            shownDock = dockOnScreen(activity)
            val root = activity.window.decorView
            readerCutouts = checkNotNull(ViewCompat.getRootWindowInsets(root)).displayCutout
                ?.boundingRects.orEmpty().map { Rect(it) }
            body = Rect(home.decor).apply { top += home.statusTop; bottom -= home.navigationBottom }
            for (bar in chromeSurfaces(activity).filter { it.isShown }) {
                val bounds = screenRect(bar)
                if (bounds.centerY() < home.decor.centerY()) body.top = maxOf(body.top, bounds.bottom)
                else body.bottom = minOf(body.bottom, bounds.top)
            }
        }
        val statusStrip = Rect(home.decor).apply { bottom = top + home.statusTop }
        val navigationStrip = Rect(home.decor).apply { top = bottom - home.navigationBottom }
        val exclusions = home.cutouts + readerCutouts
        val status = if (home.hasStatusStrip) ink.take(2).map { projectEdgePatch(zoomed, it, statusStrip, exclusions) } else emptyList()
        val navigation = if (requireBothStrips) ink.drop(2).map { projectEdgePatch(zoomed, it, navigationStrip, exclusions) } else emptyList()
        val belowDock = Rect(home.decor).apply {
            top = shownDock.bottom
            // The gap-only witness stays outside a historical navigation strip when Home delivers one.
            if (!requireBothStrips && home.bars[1].first) bottom = navigationStrip.top
        }
        val dockGap = ink.drop(2).map {
            requireNotNull(findEdgePatch(zoomed, it, belowDock, exclusions, inset = 1)) {
                "No authored lower quadrant inside the actual gap below the shown dock"
            }.copy(name = "below-dock-" + it.name)
        }
        val edges = status + navigation + dockGap
        val bodyPatch = ink.firstNotNullOfOrNull { findEdgePatch(zoomed, it, body, exclusions) }
            ?: error("No unobscured authored body reference at the zoomed pose")
        evidence.receipt.put("edgeGeometry", JSONObject()
            .put("statusStripOnScreen", if (requireBothStrips || home.bars[0].first && !statusStrip.isEmpty)
                statusStrip.toShortString() else JSONObject.NULL)
            .put("navigationStripOnScreen", if (requireBothStrips || home.bars[1].first && !navigationStrip.isEmpty)
                navigationStrip.toShortString() else JSONObject.NULL)
            .put("shownDockBoundsOnScreen", shownDock.toShortString())
            .put("belowShownDockOnScreen", belowDock.toShortString())
            .put("probes", JSONArray((edges + bodyPatch.copy(name = "body")).map {
                JSONObject().put("name", it.name).put("boundsOnScreen", it.screen.toShortString())
                    .put("authoredArgb", Integer.toHexString(it.color))
            })))
        val frameMetrics = JSONObject()
        evidence.receipt.put("transitionMetrics", frameMetrics)
        val observedPixels = JSONObject()
        evidence.receipt.put("authoredPixels", observedPixels)
        var reference: IntArray? = null
        fun capture(phase: String, shown: Boolean, probes: List<FadeProbe>) {
            val expected = settledReader(scenario, phase, probes, shown, present = true)
            assertFramePreserved(phase, zoomed, expected)
            captureWindow(scenario, evidence, phase) { activity ->
                assertEquals(expected, frame(activity, present = true) { error(it) })
                assertTrue(probes.all { it.sample(shown).settled })
                assertTrue(chromeSurfaces(activity).size == 3 && chromeSurfaces(activity).all {
                    it.visibility == (if (shown) View.VISIBLE else View.GONE)
                })
                assertEquals(ReadingMode.ORIGINAL, reader.effectiveSettings.mode)
                val decor = activity.window.decorView
                val insets = checkNotNull(ViewCompat.getRootWindowInsets(decor))
                assertEquals(home.orientation, activity.resources.configuration.orientation)
                assertEquals(home.requestedOrientation, activity.requestedOrientation)
                assertEquals(readerCutouts, insets.displayCutout?.boundingRects.orEmpty())
                for (index in barTypes.indices) {
                    val type = barTypes[index]
                    assertFalse(insets.isVisible(type))
                    assertEquals(Insets.NONE, insets.getInsets(type))
                    if (index < 2 && (requireBothStrips || home.bars[index].let { it.first && it.second != Insets.NONE })) {
                        val stable = insets.getInsetsIgnoringVisibility(type)
                        assertTrue("Hidden bar footprint conflicts with the visible Home baseline",
                            stable == Insets.NONE || stable == home.bars[index].second)
                    }
                }
                if (shown) {
                    assertEquals("The gap must use the same measured dock in both shown phases", shownDock, dockOnScreen(activity))
                    for (label in listOf("Home", "View and zoom")) {
                        assertTrue("Exposed controls must clear the currently delivered safe insets", safeControl(activity, label))
                    }
                }
                windowInsetsEvidence(activity).put("controlsShown", shown).put("pose", expected.displayedPose.toString())
                    .put("pageGeometry", expected.geometry.toString()).put("pageBounds", expected.pageBounds.toShortString())
                    .put("readingBounds", expected.reading.toShortString()).put("checkpoint", expected.checkpoint.toString())
                    .put("cutouts", JSONArray(readerCutouts.map { it.toShortString() }))
            }
            // Preserve the original PNG before asserting pixel content, including on an oracle failure.
            val bitmap = requireNotNull(android.graphics.BitmapFactory.decodeFile(File(evidence.directory, "$phase.png").path))
            try {
                assertEquals(home.decor.width(), bitmap.width)
                assertEquals(home.decor.height(), bitmap.height)
                fun pixels(patch: EdgePatch) = IntArray(25).also {
                    bitmap.getPixels(it, 0, 5, patch.screen.left - home.decor.left, patch.screen.top - home.decor.top, 5, 5)
                }
                val samples = JSONObject()
                observedPixels.put(phase, samples)
                val bodyPixels = pixels(bodyPatch)
                samples.put("body", bodyPixels.count { authoredPixel(it, bodyPatch.color) })
                for (patch in edges) samples.put(patch.name, pixels(patch).count { authoredPixel(it, patch.color) })
                assertEquals("$phase authored body", 25, samples.getInt("body"))
                reference?.let { assertArrayEquals("$phase authored body moved or changed", it, bodyPixels) }
                if (reference == null) reference = bodyPixels
                for (patch in status) {
                    assertEquals("$phase ${patch.name} in the delivered status strip",
                        if (shown) 0 else 25, samples.getInt(patch.name))
                }
                // Keep the exact source81 probes for hidden navigation. When shown,
                // assert the unoccluded samples, including two specifically below the dock.
                for (patch in dockGap + navigation.filter { !shown || !Rect.intersects(shownDock, it.screen) }) {
                    assertEquals("$phase ${patch.name} must retain authored artwork", 25, samples.getInt(patch.name))
                }
            } finally { bitmap.recycle() }
        }
        capture("present-zoom-shown", true, emptyList())
        val hide = observeEdgeTransition(scenario, frameMetrics, "hide", shown = false, attributeTiming = attributeTiming)
        capture("present-zoom-hidden", false, hide)
        val reveal = observeEdgeTransition(scenario, frameMetrics, "reveal", shown = true, attributeTiming = attributeTiming)
        capture("present-zoom-restored", true, reveal)
        assertEquals(hash, sha256(file))
        evidence.receipt.put("sourceAfterSha256", hash)
        scenario.onActivity { activity ->
            OrdinaryMainActivityScope.verify(activity)
            check(safeControl(activity, "Home"))
            check(requireNotNull(control(activity, "Home")).performClick())
        }
        awaitActivity(scenario, "Home did not restore its actual system strips", onTimeout = {
            lateinit var observed: String
            scenario.onActivity { observed = edgeHomeTimeoutGeometry(it) }
            evidence.receipt.put("homeRestoreFailure", JSONObject().put("expected", home.toString())
                .put("observedAtTimeout", observed))
            "expected=$home observedAtTimeout=$observed"
        }) { edgeHome(it) == home }
        captureHome("home-restored")
    }

    @android.annotation.TargetApi(30)
    private fun edgeHomeTimeoutGeometry(activity: MainActivity): String {
        OrdinaryMainActivityScope.verify(activity)
        val decor = activity.window.decorView
        val cutouts = ViewCompat.getRootWindowInsets(decor)?.displayCutout?.boundingRects
        val openSafe = runCatching { safeControl(activity, "Open") }.getOrNull()
        val settingsSafe = runCatching { safeControl(activity, "Settings") }.getOrNull()
        return "${fullscreenGeometry(activity)} windowBounds=${activity.windowManager.currentWindowMetrics.bounds} " +
            "cutouts=$cutouts orientation=${activity.resources.configuration.orientation} " +
            "requestedOrientation=${activity.requestedOrientation} openSafe=$openSafe settingsSafe=$settingsSafe"
    }

    private fun observeEdgeTransition(scenario: ActivityScenario<MainActivity>, metrics: JSONObject, phase: String,
        shown: Boolean, attributeTiming: Boolean): List<FadeProbe> {
        val timing = if (attributeTiming) FullscreenTransitionTiming() else null
        lateinit var owner: MainActivity
        lateinit var window: android.view.Window
        lateinit var decor: View
        lateinit var token: IBinder
        lateinit var probes: List<FadeProbe>
        var observer: OwnedWindowFrameMetrics? = null
        var metricsProblem: JSONObject? = null
        var report: JSONObject? = null
        var fadeEndpoints: JSONArray? = null
        var failure: Throwable? = null
        fun verifyOwner(activity: MainActivity) {
            OrdinaryMainActivityScope.verify(activity)
            check(activity === owner && activity.window === window && window.decorView === decor &&
                decor.isAttachedToWindow && decor.windowToken === token)
        }
        fun unavailable(stage: String, problem: Exception) {
            if (metricsProblem == null) metricsProblem = JSONObject().put("status", "unavailable")
                .put("stage", stage).put("errorType", problem.javaClass.name)
        }
        fun detachMetrics() {
            timing?.seal()
            try { observer?.detach() }
            catch (problem: RuntimeException) { unavailable("detach", problem) }
        }
        try {
            scenario.onActivity { activity ->
                owner = activity
                window = activity.window
                decor = window.decorView
                token = checkNotNull(decor.windowToken)
                verifyOwner(activity)
                check(decor.hasWindowFocus() && decor.isHardwareAccelerated)
                try { observer = OwnedWindowFrameMetrics.attachOrdinaryTransition(activity, retainRawRows = attributeTiming) }
                catch (problem: RuntimeException) { unavailable("attach", problem) }
                probes = startChromeTransition(activity, if (shown) "Show reading controls" else "Hide reading controls",
                    timing = timing?.takeIf { observer != null }) {
                    verifyOwner(activity)
                    try { observer?.mark(phase) }
                    catch (problem: RuntimeException) { unavailable("mark", problem) }
                }
            }
            // No forced redraws, PixelCopy, or PNG work in this interval.
            awaitActivity(scenario, "$phase fade did not reach its actual endpoint") { activity ->
                verifyOwner(activity)
                val samples = probes.map { it.sample(shown) }
                val ready = decor.hasWindowFocus() && samples.all(FadeSample::settled)
                if (ready) {
                    timing?.seal()
                    if (attributeTiming && observer != null) observer?.sealOrdinaryTransition() else detachMetrics()
                    fadeEndpoints = JSONArray(samples.map {
                        JSONObject().put("bar", it.bar).put("animated", it.animated)
                            .put("lastDrawUptimeMs", it.lastDraw?.timeMillis ?: JSONObject.NULL)
                            .put("alpha", it.lastDraw?.alpha?.toDouble() ?: JSONObject.NULL)
                            .put("animationTiming", probes[it.bar].timingReport())
                    })
                }
                ready
            }
        } catch (caught: Throwable) {
            failure = caught
            throw caught
        } finally {
            try {
                observer?.let { attached ->
                    // The collector owns the original Window even if fade admission lost it.
                    finishFullscreenObservation(
                        drain = {
                            if (attributeTiming) try { attached.awaitOrdinaryTransitionDrain() }
                            catch (interrupted: InterruptedException) { throw interrupted }
                            catch (problem: Exception) { unavailable("endpointQueueDrain", problem) }
                        },
                        detach = {
                            var retired: Result<Unit>? = null
                            instrumentation.runOnMainSync { retired = runCatching(::detachMetrics) }
                            checkNotNull(retired).getOrThrow()
                        },
                        report = {
                            try { report = attached.awaitReport() }
                            catch (problem: RuntimeException) { unavailable("report", problem) }
                        },
                    )
                }
            } catch (cleanup: Throwable) {
                failure?.addSuppressed(cleanup) ?: throw cleanup
            } finally {
                val observation = JSONObject().put("fadeEndpoints", fadeEndpoints ?: JSONObject.NULL)
                    .put("windowMetrics", metricsProblem ?: report ?: JSONObject.NULL)
                if (timing != null) {
                    val attribution = try { timing.report(report.takeIf { metricsProblem == null }) }
                    catch (problem: RuntimeException) { JSONObject().put("status", "unavailable")
                        .put("errorType", problem.javaClass.simpleName) }
                    observation.put("workAttribution", attribution)
                }
                metrics.put(phase, observation)
            }
        }
        return probes
    }

    private fun projectEdgePatch(frame: Frame, ink: EdgeInk, strip: Rect, cutouts: List<Rect>): EdgePatch =
        checkNotNull(findEdgePatch(frame, ink, strip, cutouts)) {
            "No authored ${ink.name} projection inside delivered strip $strip at ${frame.geometry}"
        }

    private fun findEdgePatch(frame: Frame, ink: EdgeInk, strip: Rect, cutouts: List<Rect>, inset: Int = 2): EdgePatch? {
        val geometry = frame.geometry
        val a = geometry.itemAt(ink.source.left / 600f, ink.source.top * geometry.fullHeight / 840f)
        val b = geometry.itemAt(ink.source.right / 600f, ink.source.bottom * geometry.fullHeight / 840f)
        val usable = Rect(ceil(a.x + 2).toInt(), ceil(a.y + 2).toInt(),
            kotlin.math.floor(b.x - 2).toInt(), kotlin.math.floor(b.y - 2).toInt())
        usable.offset(frame.pageBounds.left, frame.pageBounds.top)
        if (!usable.intersect(strip) || !usable.intersect(frame.area)) return null
        usable.inset(inset, inset)
        if (usable.width() < 5 || usable.height() < 5) return null
        for (y in listOf(4, 2, 6, 1, 7)) for (x in listOf(4, 2, 6, 1, 7)) {
            val left = usable.left + (usable.width() - 5) * x / 8
            val top = usable.top + (usable.height() - 5) * y / 8
            val patch = Rect(left, top, left + 5, top + 5)
            if (cutouts.none { Rect.intersects(patch, it) }) return EdgePatch(ink.name, patch, ink.color)
        }
        return null
    }

    /** One phase on the owned Activity thread. Serialize only after its observer is retired. */
    internal class FullscreenTransitionTiming(
        private val wallClock: () -> Long = System::nanoTime,
        private val cpuClock: () -> Long = Debug::threadCpuTimeNanos,
    ) : FullscreenTransitionSpanObserver {
        private val visibilityBind = "AllDoc.chrome.visibilityBind"
        private val occupiedRender = "AllDoc.route.occupiedRender"
        private val names = arrayOfNulls<String>(32)
        private val values = LongArray(names.size * 4)
        private val parents = IntArray(names.size) { -1 }
        private var currentSpan = -1
        private var count = 0
        private var dropped = 0
        private var failed = false
        private var sealed = false
        override val isActive: Boolean get() = !sealed && !failed

        fun seal() { sealed = true }

        override fun begin(section: String): Int {
            val outer = section == visibilityBind || section == occupiedRender
            val inner = when (section) {
                "AllDoc.route.palette", "AllDoc.route.pages", "AllDoc.route.text",
                "AllDoc.route.worksheet", "AllDoc.route.notes", "AllDoc.route.paint", "AllDoc.route.chrome",
                "AllDoc.route.selectionInsets", "AllDoc.route.selectionProjection" -> true
                "AllDoc.chrome.palette", "AllDoc.chrome.actions", "AllDoc.chrome.fonts",
                "AllDoc.chrome.tabs", "AllDoc.chrome.find", "AllDoc.chrome.visibility",
                "AllDoc.chrome.occupied" -> true
                else -> false
            }
            // The original outer scopes admit measurement. Inner spans cannot start a new scope
            // or propagate ownership into another posted callback.
            if (!isActive || !outer && !(inner && currentSpan >= 0)) return -1
            if (count == names.size) { dropped++; return -1 }
            return try {
                val slot = count++
                val offset = slot * 4
                names[slot] = section
                values[offset] = wallClock()
                values[offset + 2] = cpuClock()
                parents[slot] = currentSpan
                currentSpan = slot
                slot
            } catch (_: RuntimeException) { failed = true; -1 }
        }

        override fun end(token: Int) {
            try {
                if (token !in 0 until count || token != currentSpan) { failed = true; return }
                val offset = token * 4
                values[offset + 3] = cpuClock()
                values[offset + 1] = wallClock()
                currentSpan = parents[token]
            } catch (_: RuntimeException) { failed = true }
        }

        fun report(frames: JSONObject?): JSONObject {
            val spans = JSONArray()
            val recorded = (0 until count).filter { id ->
                val offset = id * 4
                values[offset] > 0 && values[offset + 1] >= values[offset] &&
                    values[offset + 2] >= 0 && values[offset + 3] >= values[offset + 2]
            }
            for (id in recorded) {
                val offset = id * 4
                val children = (0 until count).filter { parents[it] == id }
                val completeChildren = dropped == 0 && !failed && children.all { child ->
                    child in recorded && values[child * 4] >= values[offset] &&
                        values[child * 4 + 1] <= values[offset + 1]
                }
                val remainderWall = values[offset + 1] - values[offset] - children.sumOf { values[it * 4 + 1] - values[it * 4] }
                val remainderCpu = values[offset + 3] - values[offset + 2] - children.sumOf { values[it * 4 + 3] - values[it * 4 + 2] }
                spans.put(JSONObject().put("id", id).put("name", names[id])
                    .put("parentSpanId", if (parents[id] >= 0) parents[id] else JSONObject.NULL)
                    .put("startNs", values[offset]).put("endNs", values[offset + 1])
                    .put("cpuStartNs", values[offset + 2]).put("cpuEndNs", values[offset + 3])
                    .put("wallNs", values[offset + 1] - values[offset]).put("mainCpuNs", values[offset + 3] - values[offset + 2])
                    .put("wallOutsideMeasuredChildrenNs", if (completeChildren && remainderWall >= 0) remainderWall else JSONObject.NULL)
                    .put("cpuOutsideMeasuredChildrenNs", if (completeChildren && remainderCpu >= 0) remainderCpu else JSONObject.NULL))
            }
            val links = JSONArray()
            val linked = mutableSetOf<Int>()
            var missingBrackets = 0
            val raw = frames?.optJSONArray("rawRows")
            val phase = frames?.optJSONArray("phases")?.optJSONObject(0)
            val columns = frames?.optJSONArray("rawColumns")
            if (raw != null && phase != null && columns != null) {
                val from = phase.getLong("fromMonotonicNs")
                val end = phase.getLong("untilMonotonicNs")
                fun column(name: String) = (0 until columns.length()).single { columns.getString(it) == name }
                val intendedColumn = column("intendedVsyncNs")
                val actualColumn = column("vsyncNs")
                val dropsColumn = column("dropped")
                var highWater = 0L
                var previousVsync = from
                for (row in 0 until raw.length()) {
                    val sample = raw.getJSONArray(row)
                    val actual = sample.getLong(actualColumn)
                    val left = maxOf(from, previousVsync)
                    val right = minOf(end, actual)
                    val increasing = actual > highWater
                    val valid = increasing && previousVsync > 0L && left < right && sample.getLong(dropsColumn) == 0L
                    // Retire the left edge across invalid samples. The first subsequent
                    // increasing sample establishes a new edge without linking across the gap.
                    if (increasing) highWater = actual
                    previousVsync = if (increasing) actual else 0L
                    if (sample.getLong(intendedColumn) !in from until end) continue
                    val result = JSONObject().put("rawFrameRow", row)
                    if (valid) {
                        val matches = recorded.filter { id ->
                            val offset = id * 4
                            values[offset] < right && left < values[offset + 1] && values[offset] < values[offset + 1]
                        }
                        linked.addAll(matches)
                        result.put("fromNs", left).put("untilNs", right).put("overlappingSpanIds", JSONArray(matches))
                    } else {
                        missingBrackets++
                        result.put("overlappingSpanIds", JSONObject.NULL)
                    }
                    links.put(result)
                }
            }
            val unlinked = recorded.filterNot { it in linked }
            val status = when {
                recorded.isEmpty() || links.length() == 0 -> "unavailable"
                failed || currentSpan != -1 || dropped != 0 || recorded.size != count || missingBrackets != 0 || unlinked.isNotEmpty() ||
                    listOf("capacityDrops", "frameworkReportDrops", "invalidDropCounts", "foreignWindowReports",
                        "reportsAfterDeadline").any { (frames?.optLong(it, 0L) ?: 0L) != 0L } ||
                    recorded.none { names[it] == visibilityBind } || recorded.none { names[it] == occupiedRender } -> "partial"
                else -> "observed"
            }
            return JSONObject().put("status", status).put("wallClock", "System.nanoTime")
                .put("cpuClock", "Debug.threadCpuTimeNanos on the Activity thread")
                .put("scope", "Owned visibility bind, posted occupied render and allowlisted synchronous inner route work")
                .put("durationSemantics", "Inclusive wall/CPU; children are not additive. OutsideMeasuredChildren subtracts only direct recorded children and includes uninstrumented work/observer cost.")
                .put("unmeasuredWork", "Other nested calls, layout/draw passes and separately posted work; no frame-exclusive CPU attribution")
                .put("openSpanAtReport", if (currentSpan >= 0) currentSpan else JSONObject.NULL)
                .put("join", "Action mark or consecutive increasing actual vsync bounds, clipped to the phase; wall overlap only")
                .put("observerCostCalibrated", false).put("capacity", names.size).put("dropped", dropped)
                .put("invalidSpans", count - recorded.size).put("observerFailed", failed).put("missingFrameBrackets", missingBrackets)
                .put("spans", spans).put("frameLinks", links).put("unlinkedSpanIds", JSONArray(unlinked))
        }
    }

    private fun authoredPixel(pixel: Int, expected: Int): Boolean =
        pixel ushr 24 == 255 && (0..16 step 8).all {
            abs((pixel ushr it and 255) - (expected ushr it and 255)) <= 2
        }

    private fun mountedChrome(activity: MainActivity): NativeDocumentChrome = nativeTestViews(activity.window.decorView)
        .filterIsInstance<NativeDocumentChrome>().single { it.isShown }

    private fun chromeSurfaces(activity: MainActivity): List<NativeSurface> = mountedChrome(activity).let {
        (0 until it.childCount).map(it::getChildAt).filterIsInstance<NativeSurface>()
    }

    private fun writePresentPdf(file: File, edgeInk: List<EdgeInk> = emptyList()) {
        // Repeated asymmetric elbows have a long right arm, a shorter leg and a clear lower-right corner.
        val pdf = android.graphics.pdf.PdfDocument()
        var fixtureFailure: Throwable? = null
        try {
            val page = pdf.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(600, 840, 1).create())
            page.canvas.drawColor(android.graphics.Color.WHITE)
            val ink = android.graphics.Paint()
            if (edgeInk.isEmpty()) {
                for (y in 120 until 720 step 28) for (x in 60 until 540 step 34) {
                    page.canvas.drawRect(x.toFloat(), y.toFloat(), x + 22f, y + 4f, ink)
                    page.canvas.drawRect(x.toFloat(), y.toFloat(), x + 4f, y + 14f, ink)
                }
            } else {
                for (landmark in edgeInk) {
                    ink.color = landmark.color
                    page.canvas.drawRect(landmark.source, ink)
                }
            }
            pdf.finishPage(page)
            file.outputStream().use(pdf::writeTo)
        } catch (caught: Throwable) {
            fixtureFailure = caught
            throw caught
        } finally {
            try { pdf.close() } catch (closeFailure: Throwable) {
                if (fixtureFailure == null) throw closeFailure
                if (fixtureFailure !== closeFailure) fixtureFailure.addSuppressed(closeFailure)
            }
        }
    }

    private fun chooseReaderView(scenario: ActivityScenario<MainActivity>, label: String) {
        scenario.onActivity { a ->
            OrdinaryMainActivityScope.verify(a)
            check(a.hasWindowFocus() && safeControl(a, "View and zoom"))
            check(checkNotNull(control(a, "View and zoom")).performClick())
        }
        awaitActivity(scenario, "Missing owned $label choice") { a ->
            OrdinaryMainActivityScope.verify(a)
            val sheet = mountedChrome(a).currentDialog as? smallthingz.ui.components.NativeActionSheet
            val choice = sheet?.takeIf { it.isShowing && it.contentView.hasWindowFocus() }
                ?.let { nativeTestViews(it.contentView).singleOrNull { v ->
                    v.contentDescription == "$label view" && v.isShown && v.isEnabled && v.isClickable &&
                        nativeTestBounds(v) != null
                } } ?: return@awaitActivity false
            check(choice.performClick())
            true
        }
    }

    private fun startChromeTransition(activity: MainActivity, label: String, timing: FullscreenTransitionSpanObserver? = null,
        beforeAction: () -> Unit = {}): List<FadeProbe> {
        val area = readingArea(activity) ?: error("No owned reading area")
        val chrome = mountedChrome(activity)
        val bars = (0 until chrome.childCount).map(chrome::getChildAt).filterIsInstance<NativeSurface>()
        assertEquals("Safe backing/header/dock must all participate", 3, bars.size)
        val before = bars.map(chrome::lastVisibilityTransition)
        val action = checkNotNull(nativeTestAction(area, label)) { "Missing owned action $label" }
        beforeAction()
        val accepted = if (timing == null) action() else withReaderUiObservation(timing, action)
        assertTrue("Owned action was rejected: $label", accepted)
        return bars.mapIndexed { index, bar ->
            val transition = checkNotNull(chrome.lastVisibilityTransition(bar)) { "$label missing bar[$index] transition" }
            assertNotSame("$label reused bar[$index] transition", before[index], transition)
            FadeProbe(index, chrome, bar, transition)
        }
    }

    private class WindowEvidence(val directory: File, nonce: String, method: String = "privateMainActivityEntryControlsRecreationAndHomeRestoreWindowGeometry") {
        val captures = JSONArray()
        val receipt = JSONObject().put("schema", 1)
            .put("selector", "app.smallthingz.alldoc.ui.OrdinaryMainActivityFullscreenTest#" +
                method)
            .put("nonce", nonce).put("scope", "owned MainActivity window pixels and delivered insets")
            .put("captureStatus", "incomplete_or_failed").put("captures", captures)
    }

    private fun captureReader(scenario: ActivityScenario<MainActivity>, evidence: WindowEvidence?, phase: String,
        expected: Frame, probes: List<FadeProbe>, shown: Boolean, sourceHash: String,
        homeStatusTop: Int = 0, topInk: List<EdgeInk> = emptyList()) {
        var topProbe: EdgePatch? = null
        var matchingPixels = 0
        val inspectTop: ((Bitmap, Rect) -> Unit)? = if (shown) null else { bitmap, _ ->
            val probe = requireNotNull(topProbe)
            val pixels = IntArray(25)
            bitmap.getPixels(pixels, 0, 5, probe.screen.left - expected.decor.left, probe.screen.top - expected.decor.top, 5, 5)
            matchingPixels = pixels.count { authoredPixel(it, probe.color) }
            evidence?.receipt?.put("normalAuthoredTopStrip", JSONObject()
                .put("boundsOnScreen", probe.screen.toShortString())
                .put("authoredArgb", Integer.toHexString(probe.color)).put("matchingPixels", matchingPixels)
                .put("homeStatusTop", homeStatusTop)
                .put("cutoutTop", requireNotNull(expected.normalObstructions).cutoutTop))
        }
        captureWindow(scenario, evidence, phase, inspect = inspectTop) { activity ->
            val current = checkNotNull(frame(activity, normalControlsShown = shown) { error("$phase cannot capture: $it") })
            assertEquals("$phase changed after the settled geometry check", expected, current)
            assertEquals("$phase changed the admitted fixture source", sourceHash, current.document)
            assertEquals(ReadingMode.ORIGINAL, ViewModelProvider(activity)[ReaderModel::class.java].effectiveSettings.mode)
            assertTrue("$phase no longer has the settled chrome transition", probes.all { it.sample(shown).settled })
            assertEquals("$phase actual Home control visibility", shown, control(activity, "Home") != null)
            val obstructions = checkNotNull(current.normalObstructions)
            if (!shown) {
                val insets = checkNotNull(ViewCompat.getRootWindowInsets(activity.window.decorView))
                val cutouts = insets.displayCutout?.boundingRects.orEmpty()
                // Prefer pixels inside the former cutout-height padding, away from the physical
                // cutout itself. A probe restricted to the last pixels of the old status strip
                // could pass even with the old full-width cutout clearance still present.
                val upperBottom = if (obstructions.cutoutTop > obstructions.captionTop)
                    minOf(homeStatusTop, obstructions.cutoutTop) else homeStatusTop
                val strip = Rect(current.area.left, current.area.top + obstructions.captionTop,
                    current.area.right, current.area.top + upperBottom)
                topProbe = checkNotNull(topInk.firstNotNullOfOrNull { findEdgePatch(current, it, strip, cutouts) }) {
                    "No authored Normal page bounds inside the former status strip outside the cutouts: $strip $cutouts"
                }
            }
            val configuration = activity.resources.configuration
            windowInsetsEvidence(activity).put("chromeShown", shown)
                .put("orientation", configuration.orientation).put("fontScale", configuration.fontScale.toDouble())
                .put("cutoutTop", obstructions.cutoutTop).put("cutoutBottom", obstructions.cutoutBottom)
                .put("captionTop", obstructions.captionTop)
                .put("normalAuthoredProbeBounds", topProbe?.screen?.toShortString() ?: JSONObject.NULL)
                .put("imeBottom", obstructions.imeBottom)
                .put("areaBoundsOnScreen", current.area.toShortString())
                .put("readingBoundsOnScreen", current.reading.toShortString())
                .put("pageBoundsOnScreen", current.pageBounds.toShortString())
                .put("pageGeometry", current.geometry.toString())
                .put("displayedPose", current.displayedPose.toString())
                .put("page", current.page).put("fraction", current.fraction.toDouble())
        }
        if (!shown) assertEquals("The reclaimed strip must contain committed authored PDF color", 25, matchingPixels)
    }

    private fun windowInsetsEvidence(activity: MainActivity): JSONObject {
        val decor = activity.window.decorView
        val insets = checkNotNull(ViewCompat.getRootWindowInsets(decor))
        return JSONObject().put("decorBoundsOnScreen", screenRect(decor).toShortString())
            .put("cutoutMode", activity.window.attributes.layoutInDisplayCutoutMode)
            .put("status", insetEvidence(insets, barTypes[0]))
            .put("navigation", insetEvidence(insets, barTypes[1]))
            .put("caption", insetEvidence(insets, barTypes[2]))
    }

    private fun insetEvidence(insets: WindowInsetsCompat, type: Int): JSONObject {
        fun edges(value: Insets) = JSONArray(listOf(value.left, value.top, value.right, value.bottom))
        return JSONObject().put("visible", insets.isVisible(type))
            .put("insets", edges(insets.getInsets(type)))
            .put("ignoringVisibility", edges(insets.getInsetsIgnoringVisibility(type)))
    }

    private data class CaptureStamp(val boundsInWindow: Rect, val boundsOnScreen: Rect, val phaseJson: String)

    @android.annotation.TargetApi(30) // OrdinaryMainActivityScope admits API 30+.
    private fun captureWindow(scenario: ActivityScenario<MainActivity>, evidence: WindowEvidence?, phase: String,
        inspect: ((Bitmap, Rect) -> Unit)? = null, state: (MainActivity) -> JSONObject) {
        val deadline = SystemClock.uptimeMillis() + 2_500
        fun remaining() = (deadline - SystemClock.uptimeMillis()).coerceAtLeast(1)
        fun boundsInWindow(view: View): Rect {
            val at = IntArray(2).also(view::getLocationInWindow)
            return Rect(at[0], at[1], at[0] + view.width, at[1] + view.height)
        }
        lateinit var owner: MainActivity
        lateinit var decor: View
        lateinit var token: IBinder
        lateinit var observer: ViewTreeObserver
        lateinit var onPreDraw: ViewTreeObserver.OnPreDrawListener
        var onCommit: Runnable? = null
        val committed = CompletableFuture<CaptureStamp>()
        fun verifyWindow(activity: MainActivity) {
            OrdinaryMainActivityScope.verify(activity)
            assertSame("$phase Activity changed during capture", owner, activity)
            assertSame(decor, activity.window.decorView)
            assertSame(token, decor.windowToken)
            assertTrue(decor.isAttachedToWindow && decor.hasWindowFocus() && !decor.isLayoutRequested)
        }
        fun stamp(activity: MainActivity): CaptureStamp {
            verifyWindow(activity)
            val bounds = boundsInWindow(decor)
            check(!bounds.isEmpty && bounds.width().toLong() * bounds.height() <= 16_777_216)
            return CaptureStamp(bounds, screenRect(decor), state(activity).toString())
        }
        scenario.onActivity { activity ->
            OrdinaryMainActivityScope.verify(activity)
            owner = activity
            decor = activity.window.decorView
            check(decor.isAttachedToWindow && decor.hasWindowFocus() && decor.isHardwareAccelerated)
            token = checkNotNull(decor.windowToken)
            observer = decor.viewTreeObserver
            onPreDraw = ViewTreeObserver.OnPreDrawListener {
                val pending = onCommit
                // If another listener canceled the preceding draw, replace its unpublished
                // sample. If RenderThread already took the callback, wait for that commit.
                if (!committed.isDone && (pending == null || observer.unregisterFrameCommitCallback(pending))) {
                    try {
                        val sampled = stamp(activity)
                        onCommit = Runnable { committed.complete(sampled) }.also(observer::registerFrameCommitCallback)
                    } catch (failure: Throwable) {
                        committed.completeExceptionally(failure)
                    }
                }
                true
            }
            observer.addOnPreDrawListener(onPreDraw)
            decor.postInvalidateOnAnimation()
        }
        val observed = try { committed.get(remaining(), TimeUnit.MILLISECONDS) }
        catch (timeout: TimeoutException) { throw AssertionError("$phase frame commit timed out", timeout) }
        finally {
            scenario.onActivity {
                if (observer.isAlive) {
                    observer.removeOnPreDrawListener(onPreDraw)
                    onCommit?.let(observer::unregisterFrameCommitCallback)
                }
            }
        }
        val bounds = observed.boundsInWindow
        val result = CompletableFuture<Bitmap>()
        val bitmap = try {
            scenario.onActivity { activity ->
                assertEquals("$phase changed between the committing pre-draw and PixelCopy request",
                    observed, stamp(activity))
                val image = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
                try {
                    PixelCopy.request(activity.window, Rect(bounds), image, { status ->
                        if (status == PixelCopy.SUCCESS) {
                            if (!result.complete(image)) image.recycle()
                        } else {
                            image.recycle()
                            result.completeExceptionally(AssertionError("$phase PixelCopy status $status"))
                        }
                    }, Handler(Looper.getMainLooper()))
                } catch (failure: Throwable) {
                    image.recycle()
                    throw failure
                }
            }
            result.get(remaining(), TimeUnit.MILLISECONDS)
        } catch (failure: Throwable) {
            result.whenComplete { image, _ -> image?.recycle() }
            result.cancel(false)
            throw failure
        }
        try {
            scenario.onActivity { activity ->
                assertEquals("$phase state changed during capture", observed, stamp(activity))
            }
            inspect?.invoke(bitmap, bounds)
            if (evidence == null) return
            val file = File(evidence.directory, "$phase.png")
            check(file.createNewFile())
            val hash = MessageDigest.getInstance("SHA-256")
            try {
                DigestOutputStream(file.outputStream(), hash).use {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
                evidence.captures.put(JSONObject(observed.phaseJson).put("phase", phase).put("png", file.name)
                    .put("sha256", hash.digest().toHexString()).put("bytes", file.length())
                    .put("width", bitmap.width).put("height", bitmap.height)
                    .put("sourceRectInWindow", bounds.toShortString()).put("method", "Window PixelCopy after frame commit"))
            } catch (writeFailure: Throwable) {
                if (!file.delete()) writeFailure.addSuppressed(IllegalStateException("Could not remove incomplete owned PNG"))
                throw writeFailure
            }
        } finally { bitmap.recycle() }
    }

    private fun assertPrivateOwners(activity: MainActivity) {
        val models = ViewModelProvider(activity)
        val readerApp = models[ReaderModel::class.java].getApplication<Application>()
        val accessApp = models[ReaderAccessModel::class.java].getApplication<Application>()
        val editor = models[MarkdownEditModel::class.java]
        assertSame(readerApp, accessApp)
        assertSame(readerApp, editor.getApplication<Application>())
        assertEquals(persistence.context.filesDir, readerApp.filesDir)
        assertNotEquals(instrumentation.targetContext.filesDir, readerApp.filesDir)
        assertFalse(editor.externalResultOnly)
    }

    private data class NormalObstructions(val cutoutTop: Int, val cutoutBottom: Int, val imeBottom: Int, val captionTop: Int)

    private data class Frame(val document: String, val page: Int, val fraction: Float, val viewport: ViewportState,
        val decor: Rect, val area: Rect, val reading: Rect, val pageBounds: Rect, val geometry: NativePageGeometry,
        val displayedPose: ViewportState, val checkpoint: NativeReaderPageCheckpoint, val bars: List<Pair<Boolean, Insets>>,
        val normalObstructions: NormalObstructions?)

    private fun assertFramePreserved(phase: String, before: Frame, after: Frame) {
        assertEquals("$phase changed reading fraction", before.fraction, after.fraction, .001f)
        // Obstructions participate in same-phase settling and capture. Across phases compare the actual geometry.
        assertEquals("$phase changed source/viewport geometry or reading position", before,
            after.copy(fraction = before.fraction, normalObstructions = before.normalObstructions))
    }

    private fun assertControlTransition(before: Frame, after: Frame) {
        assertEquals(before.document, after.document)
        assertEquals(before.page, after.page)
        assertEquals(before.fraction, after.fraction, .001f)
        assertEquals(before.viewport, after.viewport)
        assertEquals(before.decor, after.decor)
        assertEquals(before.area, after.area)
        assertEquals(before.bars, after.bars)
        assertEquals("Chrome must not rescale/rotate/crop the source raster", before.geometry, after.geometry)
        assertEquals(before.displayedPose, after.displayedPose)
        assertEquals("Chrome must retain the reading checkpoint", before.checkpoint, after.checkpoint)
        assertEquals(before.reading.left, after.reading.left)
        assertEquals(before.reading.right, after.reading.right)
        assertEquals(before.pageBounds.left, after.pageBounds.left)
        assertEquals(before.pageBounds.right, after.pageBounds.right)
        assertEquals(before.pageBounds.height(), after.pageBounds.height())
        // Normal mode may translate a page as its top/bottom runway changes or an edge clamps.
        val shift = after.pageBounds.top - before.pageBounds.top
        val top = after.reading.top - before.reading.top
        val bottom = after.reading.bottom - before.reading.bottom
        assertTrue("Page moved outside the changed reading runway", shift in (minOf(0, top, bottom) - 1)..(maxOf(0, top, bottom) + 1))
    }

    private fun frame(activity: MainActivity, present: Boolean = false, normalControlsShown: Boolean? = null,
        blocked: (String) -> Unit): Frame? {
        fun reject(reason: String): Frame? {
            blocked(reason)
            return null
        }
        val model = ViewModelProvider(activity)[ReaderModel::class.java]
        assertNull(model.error)
        if (!model.readerVisible) return reject("reader invisible")
        if (model.loading || model.pageLoading || model.bitmap == null)
            return reject("loading=${model.loading}, pageLoading=${model.pageLoading}, bitmapReady=${model.bitmap != null}")
        if (!fullscreen(activity)) return reject("fullscreen bounds or delivered insets")
        if (model.horizontalPages != present) return reject("expected Present=$present")
        val decor = activity.window.decorView
        if (!decor.hasWindowFocus()) return reject("decor lost window focus")
        val pendingLayout = nativeTestViews(decor).firstOrNull { it.isShown && it.isLayoutRequested }
        if (pendingLayout != null)
            return reject("layout pending for ${pendingLayout.javaClass.simpleName} within ${pendingLayout.parent?.javaClass?.simpleName}")
        val pages = readingArea(activity) ?: return reject("owned reader pages missing or ambiguous")
        if (pages.isComputingLayout) return reject("reader computing layout")
        if (pages.hasPendingAdapterUpdates()) return reject("reader pending adapter updates")
        if (pages.scrollState != RecyclerView.SCROLL_STATE_IDLE) return reject("reader scrollState=${pages.scrollState}")
        if (pages.layoutManager?.isSmoothScrolling == true) return reject("reader smooth scrolling")
        val page = model.anchorPage
        val child = pages.layoutManager?.findViewByPosition(page) ?: return reject("anchor child missing (page=$page)")
        val geometry = pages.pageGeometry(page) ?: return reject("page geometry missing (page=$page)")
        val pose = pages.displayedPagePose(page) ?: return reject("displayed pose missing (page=$page)")
        val checkpoint = pages.saveCheckpoint() ?: return reject("checkpoint unavailable (page=$page)")
        if (pages.displayedPageBitmap(page)?.let { it.isRecycled || it.width <= 0 } != false)
            return reject("displayed bitmap missing or invalid (page=$page)")
        val insets = ViewCompat.getRootWindowInsets(decor) ?: return reject("root insets unavailable")
        val area = screenRect(pages)
        val reading = Rect(area).apply {
            left += pages.paddingLeft; top += pages.paddingTop; right -= pages.paddingRight; bottom -= pages.paddingBottom
        }
        val obstructions = normalControlsShown?.let { shown ->
            val cutout = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.displayCutout())
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val captionTop = insets.getInsets(WindowInsetsCompat.Type.captionBar()).top
            if (!shown) {
                // Insets can arrive before the route's posted layout. Wait for matching padding on two draws.
                val available = area.height() - 1
                val top = minOf(captionTop, available)
                val bottom = minOf(maxOf(cutout.bottom, imeBottom), available - top)
                if (reading.top != area.top + top || reading.bottom != area.bottom - bottom)
                    return reject("Hidden Normal reading=$reading area=$area captionTop=$captionTop cutout=$cutout imeBottom=$imeBottom")
            }
            NormalObstructions(cutout.top, cutout.bottom, imeBottom, captionTop)
        }
        return Frame(requireNotNull(model.documentHash), page, model.pageFraction, model.viewport.copy(), screenRect(decor),
            area, reading, screenRect(child), geometry.copy(source = RectF(geometry.source)), pose.copy(), checkpoint.copy(),
            barTypes.map { insets.isVisible(it) to insets.getInsets(it) }, obstructions)
    }

    private fun settledReader(scenario: ActivityScenario<MainActivity>, phase: String,
        probes: List<FadeProbe> = emptyList(), shown: Boolean = true, present: Boolean = false,
        normalControlsShown: Boolean? = null): Frame {
        var previous: Frame? = null
        var lastDraw = Long.MIN_VALUE
        var stable = 0
        var result: Frame? = null
        var firstDraw: Long? = null
        var observedDraw = Long.MIN_VALUE
        var drawAdvances = 0
        var frameBlock: String? = null
        var geometryAtBlock: String? = null
        var lastFrame: Frame? = null
        var lastMismatch: Pair<Frame, Frame>? = null
        var fadeSamples = emptyList<FadeSample>()
        awaitActivity(scenario, "Reader geometry/fade did not settle: $phase", onTimeout = {
            "lastFrameBlock=$frameBlock stable=$stable " +
                "draws(first=$firstDraw,last=$observedDraw,advances=$drawAdvances,lastEligible=$lastDraw) " +
                "fade=$fadeSamples lastDifferentFrames=$lastMismatch lastCompleteFrame=$lastFrame " +
                "geometryWhenBlockStarted=$geometryAtBlock"
        }) { activity ->
            val decor = activity.window.decorView
            val draw = decor.drawingTime
            if (firstDraw == null) firstDraw = draw else if (draw > observedDraw) drawAdvances++
            observedDraw = draw
            val sampled = frame(activity, present, normalControlsShown) { reason ->
                if (frameBlock != reason) {
                    geometryAtBlock = runCatching { fullscreenGeometry(activity) }
                        .getOrElse { "unavailable (${it.javaClass.simpleName})" }
                    frameBlock = reason
                }
            }
            if (sampled != null) {
                frameBlock = null
                geometryAtBlock = null
                lastFrame = sampled
            }
            fadeSamples = probes.map { it.sample(shown) }
            val current = sampled?.takeIf { fadeSamples.all(FadeSample::settled) }
            if (current == null) { previous = null; stable = 0 }
            else if (draw > lastDraw) {
                stable = if (current == previous) stable + 1 else 1
                previous?.takeIf { it != current }?.let { lastMismatch = it to current }
                previous = current
                lastDraw = draw
            }
            decor.postInvalidateOnAnimation() // Two distinct real draws; never alter time/animation scale.
            (current != null && stable >= 2).also { if (it) result = current }
        }
        return requireNotNull(result)
    }

    private data class FadeSample(val bar: Int, val settled: Boolean, val visibility: Int, val attached: Boolean,
        val retainedTransition: Boolean, val targetShown: Boolean, val animated: Boolean, val animationAttached: Boolean,
        val lastDraw: ReaderChromeFadeAnimation.DrawFrame?)

    private class FadeProbe(private val index: Int, private val chrome: NativeDocumentChrome,
        private val view: View, private val transition: ReaderChromeVisibilityTransition) {
        fun timingReport(): JSONObject = fullscreenFadeTimingReport(transition.animation != null, transition.animation?.timing)
        fun sample(shown: Boolean): FadeSample {
            val attached = view.isAttachedToWindow
            val retained = chrome.lastVisibilityTransition(view) === transition
            val visibility = view.visibility
            val current = view.animation
            val settled = attached && retained && transition.shown == shown &&
                visibility == (if (shown) View.VISIBLE else View.GONE) && transition.matchesFadeEndpoint(current)
            return FadeSample(index, settled, visibility, attached, retained, transition.shown,
                transition.animation != null, current != null, transition.animation?.lastDraw)
        }
    }

    private fun assertFullscreen(scenario: ActivityScenario<MainActivity>, phase: String) =
        awaitActivity(scenario, "Actual bars/reading-area geometry did not enter fullscreen ($phase)",
            onTimeout = { fullscreenFailureEvidence(scenario) }, predicate = ::fullscreen)

    private fun fullscreen(activity: MainActivity): Boolean {
        val decor = activity.window.decorView
        val insets = ViewCompat.getRootWindowInsets(decor) ?: return false
        val area = readingArea(activity) ?: return false
        val full = screenRect(decor)
        val reading = screenRect(area)
        return barTypes.none(insets::isVisible) && abs(full.left - reading.left) <= 1 && abs(full.top - reading.top) <= 1 &&
            abs(full.right - reading.right) <= 1 && abs(full.bottom - reading.bottom) <= 1 &&
            activity.window.attributes.layoutInDisplayCutoutMode in listOf(
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES,
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS)
    }

    // The real PDF route hosts its bounds and the chrome actions on this RecyclerView.
    private fun readingArea(activity: MainActivity): NativeReaderPages? = nativeTestViews(activity.window.decorView)
        .filterIsInstance<NativeReaderPages>().singleOrNull { it.isShown }

    private fun fullscreenFailureEvidence(scenario: ActivityScenario<MainActivity>): String {
        var geometry = "unavailable"
        val pixels = CompletableFuture<String>()
        scenario.onActivity { activity ->
            geometry = runCatching { fullscreenGeometry(activity) }
                .getOrElse { "unavailable (${it.javaClass.simpleName})" }
            try { copyWindowPixelSamples(activity, pixels) }
            catch (failure: Exception) { pixels.complete("request failed (${failure.javaClass.simpleName})") }
        }
        val samples = try { pixels.get(750, TimeUnit.MILLISECONDS) }
        catch (_: TimeoutException) { "callback timed out" }
        return "$geometry; appWindowPixels=$samples"
    }

    private fun fullscreenGeometry(activity: MainActivity): String {
        val decor = activity.window.decorView
        val full = screenRect(decor)
        val insets = ViewCompat.getRootWindowInsets(decor)
        val model = ViewModelProvider(activity)[ReaderModel::class.java]
        val nextInsets = listOf("status", "navigation", "caption").zip(barTypes).joinToString { (name, type) ->
            "$name=${insets?.isVisible(type)}/${insets?.getInsets(type)}/${insets?.getInsetsIgnoringVisibility(type)}"
        }
        val surfaces = nativeTestViews(decor).filterIsInstance<NativeReaderPages>().map { pages ->
            val area = screenRect(pages)
            val local = Rect().takeIf(pages::getLocalVisibleRect)
            val delta = listOf(area.left - full.left, area.top - full.top, area.right - full.right, area.bottom - full.bottom)
            "shown=${pages.isShown} bounds=$area localVisible=$local edgeDelta=$delta alpha=${pages.alpha}"
        }.toList()
        return "decor=$full focus=${decor.hasWindowFocus()} windowVisibility=${decor.windowVisibility} " +
            "cutoutMode=${activity.window.attributes.layoutInDisplayCutoutMode} " +
            "cutoutInsets=${insets?.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.displayCutout())} " +
            "bars(visible/current/stable)=[$nextInsets] pages=${surfaces.size}:$surfaces " +
            "readerVisible=${model.readerVisible} loading=${model.loading} infoReady=${model.info != null} " +
            "openError=${model.error != null} pageLoading=${model.pageLoading} bitmapReady=${model.bitmap != null}"
    }

    private fun copyWindowPixelSamples(activity: MainActivity, result: CompletableFuture<String>) {
        val decor = activity.window.decorView
        if (!decor.isAttachedToWindow || decor.width <= 0 || decor.height <= 0) {
            result.complete("no laid-out decor")
            return
        }
        val ratio = minOf(1f, 128f / maxOf(decor.width, decor.height))
        val image = Bitmap.createBitmap((decor.width * ratio).toInt().coerceAtLeast(1),
            (decor.height * ratio).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        try {
            // The callback owns the buffer even if the test thread has stopped waiting.
            PixelCopy.request(activity.window, image, { status ->
                try {
                    result.complete(if (status == PixelCopy.SUCCESS) windowPixelSamples(image) else "copy status=$status")
                } catch (failure: Exception) {
                    result.complete("sample failed (${failure.javaClass.simpleName})")
                } finally { image.recycle() }
            }, Handler(Looper.getMainLooper()))
        } catch (failure: Exception) {
            image.recycle()
            throw failure
        }
    }

    private fun windowPixelSamples(image: Bitmap): String {
        fun color(x: Int, y: Int) = "%08x".format(image.getPixel(x, y))
        val xs = (0..4).map { it * (image.width - 1) / 4 }
        val ys = (0..4).map { it * (image.height - 1) / 4 }
        val top = xs.map { color(it, 0) }
        val bottom = xs.map { color(it, image.height - 1) }
        val left = ys.map { color(0, it) }
        val right = ys.map { color(image.width - 1, it) }
        return "PixelCopy ${image.width}x${image.height} ARGB top=$top bottom=$bottom left=$left right=$right " +
            "center=${color(xs[2], ys[2])}"
    }

    private fun control(activity: MainActivity, label: String): View? {
        val root = activity.window.decorView
        return nativeTestViews(root).firstOrNull {
            it.isShown && it.isEnabled && it.isClickable && nativeTestDescription(it) == label
        } ?: nativeTestTextAction(root, label)?.takeIf { it.isEnabled && it.isClickable }
    }

    private fun safeControl(activity: MainActivity, label: String): Boolean {
        val view = control(activity, label) ?: return false
        val decor = activity.window.decorView
        val insets = ViewCompat.getRootWindowInsets(decor)?.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()) ?: return false
        val safe = screenRect(decor).apply { left += insets.left; top += insets.top; right -= insets.right; bottom -= insets.bottom }
        val bounds = screenRect(view)
        val visible = Rect()
        if (!view.getLocalVisibleRect(visible) || visible != Rect(0, 0, view.width, view.height)) return false
        val min = 48f * activity.resources.displayMetrics.density - 1f
        return bounds.width() >= min && bounds.height() >= min && safe.contains(bounds)
    }

    private fun screenRect(view: View): Rect {
        val at = IntArray(2).also(view::getLocationOnScreen)
        return Rect(at[0], at[1], at[0] + view.width, at[1] + view.height)
    }
    private fun awaitActivity(scenario: ActivityScenario<MainActivity>, message: String,
        onTimeout: (() -> String)? = null, predicate: (MainActivity) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 12000
        while (SystemClock.uptimeMillis() < deadline) {
            var ready = false
            scenario.onActivity { ready = predicate(it) }
            if (ready) return
            SystemClock.sleep(30)
        }
        val evidence = onTimeout?.let { collect ->
            runCatching(collect).getOrElse { "diagnostics unavailable (${it.javaClass.simpleName})" }
        }
        fail(if (evidence == null) message else "$message. $evidence")
    }
    private fun sha256(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
    private val barTypes get() = listOf(WindowInsetsCompat.Type.statusBars(), WindowInsetsCompat.Type.navigationBars(),
        WindowInsetsCompat.Type.captionBar())
}
internal fun ReaderChromeVisibilityTransition.matchesFadeEndpoint(current: Animation?): Boolean {
    if (current != null && current !== animation) return false
    val expected = animation ?: return true // This transition explicitly took the immediate path.
    val drawn = expected.lastDraw ?: return false
    return !drawn.running && abs(drawn.alpha - (if (shown) 1f else 0f)) <= .0001f
}

/** Retirement for this observer only: interruption cannot skip detach or its bounded worker join. */
internal fun finishFullscreenObservation(drain: () -> Unit, detach: () -> Unit, report: () -> Unit) {
    var primary: Throwable? = null
    var interrupted = false
    fun attempt(step: () -> Unit) {
        try { step() } catch (caught: Throwable) {
            if (caught is InterruptedException) { interrupted = true; Thread.interrupted() }
            val previous = primary
            if (previous == null) primary = caught else if (previous !== caught) previous.addSuppressed(caught)
        }
    }
    try {
        attempt(drain)
        attempt(detach)
        attempt(report)
        primary?.let { throw it }
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}

internal fun fullscreenFadeTimingReport(animated: Boolean, timing: ReaderChromeFadeAnimation.Timing?): JSONObject {
    if (!animated) return JSONObject().put("status", "inapplicable").put("reason", "immediate-transition")
    if (timing == null) return JSONObject().put("status", "unavailable").put("reason", "animation-not-observed")
    val reasons = mutableListOf<String>()
    if (timing.draws == 0) reasons += "no-transformation-recorded"
    if (timing.endpointNs == 0L) reasons += "no-completed-transformation-recorded"
    val scales = listOf(timing.targetScale, timing.firstScale, timing.lastScale, timing.minScale, timing.maxScale)
    if (scales.any { !it.isFinite() || it < 0f }) reasons += "invalid-duration-scale"
    if (timing.targetNs <= 0L || timing.draws > 0 && (timing.firstNs < timing.targetNs || timing.lastNs < timing.firstNs) ||
        timing.endpointNs != 0L && timing.endpointNs !in timing.firstNs..timing.lastNs) reasons += "invalid-monotonic-order"
    fun scale(value: Float): Any = if (value.isFinite()) value.toDouble() else JSONObject.NULL
    fun drawn(value: Long): Any = if (timing.draws > 0) value else JSONObject.NULL
    fun completed(value: Long): Any = if (timing.endpointNs != 0L) value else JSONObject.NULL
    return JSONObject().put("status", when { reasons.isEmpty() -> "observed"; timing.draws == 0 -> "unavailable"; else -> "partial" })
        .put("reasons", JSONArray(reasons))
        .put("targetMonotonicNs", timing.targetNs.takeIf { it > 0L } ?: JSONObject.NULL)
        .put("targetScale", scale(timing.targetScale)).put("transformationCalls", timing.draws)
        .put("firstTransformationMonotonicNs", drawn(timing.firstNs)).put("lastTransformationMonotonicNs", drawn(timing.lastNs))
        .put("firstAnimationTimeMillis", drawn(timing.firstTimeMillis)).put("lastAnimationTimeMillis", drawn(timing.lastTimeMillis))
        .put("firstCompletedTransformationMonotonicNs", completed(timing.endpointNs))
        .put("firstCompletedAnimationTimeMillis", completed(timing.endpointTimeMillis))
        .put("firstScale", if (timing.draws > 0) scale(timing.firstScale) else JSONObject.NULL)
        .put("lastScale", if (timing.draws > 0) scale(timing.lastScale) else JSONObject.NULL)
        .put("minScale", scale(timing.minScale)).put("maxScale", scale(timing.maxScale)).put("scaleChanges", timing.scaleChanges)
        .put("scope", "Actual getTransformation calls; clocks kept separate. Not compositor presentation; alpha retarget probes excluded.")
}

/** Test-only single-copy gate. Observations come from commit delivery, never a previous pre-draw. */
internal class FullscreenCommitSampler<T : Any>(
    private val register: (Runnable) -> Unit,
    private val unregister: (Runnable) -> Unit,
    private val sample: () -> T?,
    private val request: (T) -> Unit,
    private val failed: (Throwable) -> Unit,
) {
    private var pending: Runnable? = null
    private var closed = false
    private var issued = false

    fun beforeDraw() {
        if (closed || issued || pending != null) return
        val callback = Runnable {
            pending = null
            if (!closed && !issued) try {
                sample()?.let {
                    issued = true // Any request failure is terminal; never retry PixelCopy.
                    request(it)
                }
            } catch (caught: Throwable) {
                closed = true
                failed(caught)
            }
        }
        pending = callback
        try { register(callback) }
        catch (caught: Throwable) { pending = null; closed = true; throw caught }
    }

    fun close() {
        closed = true
        val callback = pending
        pending = null
        if (callback != null) unregister(callback)
    }
}
