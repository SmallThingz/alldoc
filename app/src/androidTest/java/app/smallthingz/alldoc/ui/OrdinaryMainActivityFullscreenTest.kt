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

    @Test fun privateMainActivityEntryControlsRecreationAndHomeRestoreWindowGeometry() {
        val nonce = InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce")
        if (nonce == null) {
            runGeometry(null)
            return
        }
        require(nonce.matches(Regex("[0-9a-f]{32}"))) { "Expected a fresh fullscreen evidence nonce" }
        OrdinaryMainActivityScope.checkAdmission()
        val directory = File(instrumentation.targetContext.cacheDir, "ordinary-fullscreen-$nonce")
        check(directory.mkdir()) { "Fullscreen evidence directory already exists or cannot be created" }
        val evidence = WindowEvidence(directory, nonce)
        var failure: Throwable? = null
        try {
            runGeometry(evidence)
            check(evidence.captures.length() == 4)
            evidence.receipt.put("captureStatus", "captured")
        } catch (caught: Throwable) {
            failure = caught
            evidence.receipt.put("failureAt", caught.stackTrace.firstOrNull()?.toString() ?: "unknown")
                .put("failure", "${caught.javaClass.name}: ${caught.message}")
            throw caught
        } finally {
            try {
                val receipt = File(directory, "receipt.json")
                check(receipt.createNewFile())
                receipt.writeText(evidence.receipt.toString(2))
            } catch (writeFailure: Throwable) {
                failure?.addSuppressed(writeFailure) ?: throw writeFailure
            }
        }
    }

    /** Retained Home-card entry and keyboard Home return; no repeated chrome hide/show or gestures. */
    @Test fun ordinaryRetainedHomeReaderHomePreservesReadyPixelsAndInputGeometry() {
        OrdinaryMainActivityScope.checkAdmission()
        val nonce = requireNotNull(InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce"))
        require(nonce.matches(Regex("[0-9a-f]{32}")))
        val directory = File(instrumentation.targetContext.cacheDir, "ordinary-fullscreen-$nonce")
        check(directory.mkdir())
        val evidence = WindowEvidence(directory, nonce,
            "ordinaryRetainedHomeReaderHomePreservesReadyPixelsAndInputGeometry")
        evidence.receipt.put("scope", "owned retained Home-card entry, ready Normal pixels, keyboard Home return and exit-draw geometry")
            .put("systemUiAnimationQualified", false).put("interiorRoutePixelsAsserted", false)
            .put("navigationStripRequired", false)
        var failure: Throwable? = null
        try {
            persistence.runOrdinaryFullscreen { scenario ->
                val file = File(persistence.context.cacheDir, "ordinary-retained-route.pdf")
                val ink = listOf(
                    EdgeInk("left", RectF(0f, 0f, 300f, 840f), 0xffb04723.toInt()),
                    EdgeInk("right", RectF(300f, 0f, 600f, 840f), 0xff167c60.toInt()),
                )
                writePresentPdf(file, ink)
                val sourceHash = sha256(file)
                lateinit var model: ReaderModel
                lateinit var homeInsets: List<Pair<Boolean, Insets>>
                var homeCutout = 0
                scenario.onActivity { activity ->
                    assertPrivateOwners(activity)
                    model = ViewModelProvider(activity)[ReaderModel::class.java]
                    assertFalse(model.readerVisible)
                }
                awaitActivity(scenario, "Initial Home controls/insets unavailable") { activity ->
                    val insets = ViewCompat.getRootWindowInsets(activity.window.decorView)
                    val ready = insets != null && safeControl(activity, "Open") && safeControl(activity, "Settings")
                    if (ready) {
                        val delivered = requireNotNull(insets)
                        homeInsets = barTypes.map { delivered.isVisible(it) to delivered.getInsets(it) }
                        homeCutout = activity.window.attributes.layoutInDisplayCutoutMode
                    }
                    ready
                }
                fun homeReady(activity: MainActivity): Boolean {
                    assertPrivateOwners(activity)
                    assertSame(model, ViewModelProvider(activity)[ReaderModel::class.java])
                    assertNull(model.error)
                    val insets = ViewCompat.getRootWindowInsets(activity.window.decorView) ?: return false
                    return !model.readerVisible && !model.loading && activity.window.decorView.hasWindowFocus() &&
                        barTypes.map { insets.isVisible(it) to insets.getInsets(it) } == homeInsets &&
                        activity.window.attributes.layoutInDisplayCutoutMode == homeCutout &&
                        !insets.isVisible(WindowInsetsCompat.Type.ime()) &&
                        safeControl(activity, "Open") && safeControl(activity, "Settings")
                }
                fun routeRoot(activity: MainActivity, descendant: View): View {
                    val host = nativeTestViews(activity.window.decorView).filterIsInstance<NativeReaderHost>().single()
                    var view = descendant
                    while (view.parent !== host) view = view.parent as? View ?: error("Reader left its owned host")
                    return view
                }
                fun settledRoute(activity: MainActivity): Boolean {
                    val pages = readingArea(activity) ?: return false
                    val route = routeRoot(activity, pages)
                    return model.readerVisible && route.isShown && route.clipBounds == null && route.alpha == 1f &&
                        route.scaleX == 1f && route.scaleY == 1f && !route.isLayoutRequested
                }
                fun assertAction(view: View, expectedName: String) {
                    assertTrue(view.isShown && view.isEnabled && view.isClickable && view.isAttachedToWindow)
                    val visible = Rect()
                    assertTrue(view.getLocalVisibleRect(visible))
                    assertEquals(Rect(0, 0, view.width, view.height), visible)
                    val node = requireNotNull(view.createAccessibilityNodeInfo())
                    try {
                        assertTrue(node.isVisibleToUser && node.isEnabled && node.isClickable)
                        assertTrue(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                        assertTrue("Accessible action lost its identity: $expectedName",
                            listOfNotNull(node.contentDescription?.toString(), node.text?.toString())
                                .any { it.contains(expectedName) })
                    } finally { node.recycle() }
                }
                fun retainedCard(activity: MainActivity): View? {
                    val grids = nativeTestViews(activity.window.decorView).filterIsInstance<NativeHomeCollectionView>()
                        .filter { it.isShown && it.committedItems.any { row -> row.key == sourceHash } }
                    val grid = grids.singleOrNull() ?: return null
                    if (grid.isComputingLayout || grid.hasPendingAdapterUpdates() || grid.isLayoutRequested) return null
                    val position = grid.committedItems.indexOfFirst { it.key == sourceHash }
                    return grid.findViewHolderForAdapterPosition(position)?.itemView
                }
                fun captureHome(phase: String) {
                    captureWindow(scenario, evidence, phase) { activity ->
                        check(homeReady(activity))
                        assertAction(requireNotNull(control(activity, "Open")), "Open")
                        assertAction(requireNotNull(control(activity, "Settings")), "Settings")
                        assertAction(requireNotNull(retainedCard(activity)), file.name)
                        windowInsetsEvidence(activity).put("documentHash", sourceHash)
                            .put("cardBounds", screenRect(requireNotNull(retainedCard(activity))).toShortString())
                            .put("imeVisible", false)
                    }
                }

                // Only fixture setup uses the model opener. The measured entry below uses the retained Home card.
                scenario.onActivity {
                    model.setAppearance(ThemeSettings(ReadingMode.ORIGINAL))
                    model.open(Uri.fromFile(file))
                }
                awaitActivity(scenario, "Seed reader route did not finish entry", predicate = ::settledRoute)
                val seeded = settledReader(scenario, "private document seed", normalControlsShown = true)
                scenario.onActivity { activity ->
                    val home = requireNotNull(control(activity, "Home"))
                    assertAction(home, "Home")
                    assertTrue(home.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                }
                awaitActivity(scenario, "Retained document card did not return at Home") {
                    homeReady(it) && retainedCard(it) != null
                }
                captureHome("home-retained-before")
                scenario.onActivity { activity ->
                    check(homeReady(activity))
                    val card = requireNotNull(retainedCard(activity))
                    assertAction(card, file.name)
                    assertTrue(card.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                }
                // Loading is a legitimate entry state; require actual committed content before the pixel oracle.
                awaitActivity(scenario, "Retained reader route did not finish entry", predicate = ::settledRoute)
                val entered = settledReader(scenario, "retained Home-card entry", normalControlsShown = true)
                assertEquals(sourceHash, entered.document)
                assertControlTransition(seeded, entered)
                lateinit var patches: List<EdgePatch>
                captureWindow(scenario, evidence, "reader-retained-ready", inspect = { image, _ ->
                    patches.forEach { patch ->
                        val pixels = IntArray(25)
                        image.getPixels(pixels, 0, 5, patch.screen.left - entered.decor.left,
                            patch.screen.top - entered.decor.top, 5, 5)
                        assertEquals("Ready retained document is blank/stale at ${patch.name}",
                            25, pixels.count { authoredPixel(it, patch.color) })
                    }
                }) { activity ->
                    check(settledRoute(activity))
                    assertEquals(entered, checkNotNull(frame(activity, normalControlsShown = true) { error(it) }))
                    val cutouts = ViewCompat.getRootWindowInsets(activity.window.decorView)?.displayCutout?.boundingRects.orEmpty()
                    patches = ink.map { projectEdgePatch(entered, it, entered.reading, cutouts) }
                    assertTrue("Independent authored witnesses must be spatially distinct", patches[0].screen != patches[1].screen)
                    windowInsetsEvidence(activity).put("documentHash", sourceHash)
                        .put("pageGeometry", entered.geometry.toString()).put("viewport", entered.viewport.toString())
                        .put("patches", JSONArray(patches.map { JSONObject().put("name", it.name)
                            .put("bounds", it.screen.toShortString()).put("argb", Integer.toHexString(it.color)) }))
                }

                var observer: ViewTreeObserver? = null
                var listener: ViewTreeObserver.OnPreDrawListener? = null
                var motionFailure: Throwable? = null
                var interiorDraws = 0
                val drawEvidence = JSONArray()
                try {
                    scenario.onActivity { activity ->
                        val pages = requireNotNull(readingArea(activity))
                        val route = routeRoot(activity, pages)
                        val child = requireNotNull(pages.layoutManager?.findViewByPosition(entered.page))
                        val published = requireNotNull(pages.displayedPageBitmap(entered.page))
                        val width = child.width
                        val height = child.height
                        val routeWidth = route.width
                        val routeHeight = route.height
                        observer = activity.window.decorView.viewTreeObserver
                        listener = ViewTreeObserver.OnPreDrawListener {
                            try {
                                val clip = route.clipBounds
                                if (model.readerVisible && route.isShown && clip != null &&
                                    !clip.isEmpty && clip.height() < route.height) {
                                    assertSame(published, pages.displayedPageBitmap(entered.page))
                                    assertFalse(published.isRecycled)
                                    assertEquals(width, child.width); assertEquals(height, child.height)
                                    assertEquals(routeWidth, route.width); assertEquals(routeHeight, route.height)
                                    assertEquals(1f, route.alpha, 0f)
                                    assertEquals(1f, route.scaleX, 0f); assertEquals(1f, route.scaleY, 0f)
                                    assertEquals(entered.geometry, pages.pageGeometry(entered.page))
                                    assertEquals(entered.displayedPose, pages.displayedPagePose(entered.page))
                                    assertEquals(entered.viewport, model.viewport)
                                    assertEquals(sourceHash, model.documentHash)
                                    assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                                        route.importantForAccessibility)
                                    // Deliberate route reveal clipping is allowed; it cannot resize the child raster.
                                    assertEquals(0, clip.left); assertEquals(route.width, clip.right)
                                    assertEquals(route.height, clip.bottom)
                                    interiorDraws++
                                    drawEvidence.put(JSONObject().put("clip", clip.toShortString())
                                        .put("childWidth", width).put("childHeight", height)
                                        .put("routeTranslationX", route.translationX.toDouble())
                                        .put("routeTranslationY", route.translationY.toDouble()))
                                }
                            } catch (caught: Throwable) { motionFailure = motionFailure ?: caught }
                            true
                        }.also { observer!!.addOnPreDrawListener(it) }
                        val home = requireNotNull(control(activity, "Home"))
                        assertTrue(safeControl(activity, "Home"))
                        assertAction(home, "Home")
                        assertTrue(home.performAccessibilityAction(AccessibilityNodeInfo.ACTION_FOCUS, null))
                        assertSame(home, activity.window.decorView.findFocus())
                        val down = SystemClock.uptimeMillis()
                        val keyDown = activity.dispatchKeyEvent(android.view.KeyEvent(down, down,
                            android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_CENTER, 0))
                        val keyUp = activity.dispatchKeyEvent(android.view.KeyEvent(down, SystemClock.uptimeMillis(),
                            android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_DPAD_CENTER, 0))
                        assertTrue("Owned focused Home did not consume keyboard activation", keyDown && keyUp)
                    }
                    awaitActivity(scenario, "Keyboard Home did not restore the retained Home geometry") {
                        motionFailure?.let { throw it }
                        homeReady(it) && retainedCard(it) != null
                    }
                    scenario.onActivity {
                        motionFailure?.let { throw it }
                        assertTrue("No actual interior exit-reveal draw was observed", interiorDraws > 0)
                        evidence.receipt.put("exitInteriorDraws", interiorDraws).put("exitDrawGeometry", drawEvidence)
                    }
                } finally {
                    instrumentation.runOnMainSync {
                        listener?.let { if (observer?.isAlive == true) observer!!.removeOnPreDrawListener(it) }
                    }
                }
                captureHome("home-restored")
                assertEquals(sourceHash, sha256(file))
                evidence.receipt.put("sourceSha256", sourceHash).put("sourceAfterSha256", sha256(file))
                    .put("readyDocumentPixelsAsserted", true).put("exitGeometryAsserted", true)
                    .put("keyboardScope", "owned Activity dispatch to focused Home, not physical/pre-IME delivery")
                    .put("accessibilityScope", "real card/control node names and actions, not service focus")
                check(evidence.captures.length() == 3)
            }
            evidence.receipt.put("captureStatus", "captured")
        } catch (caught: Throwable) {
            failure = caught
            evidence.receipt.put("failure", "${caught.javaClass.name}: ${caught.message}")
            throw caught
        } finally {
            try {
                val receipt = File(directory, "receipt.json")
                check(receipt.createNewFile())
                receipt.writeText(evidence.receipt.toString(2))
            } catch (writeFailure: Throwable) { failure?.addSuppressed(writeFailure) ?: throw writeFailure }
        }
    }

    @Test fun ordinaryPresentControlsCycleAtFixedPose() {
        OrdinaryMainActivityScope.checkAdmission()
        val nonce = requireNotNull(InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce"))
        require(nonce.matches(Regex("[0-9a-f]{32}")))
        val directory = File(instrumentation.targetContext.cacheDir, "ordinary-present-$nonce")
        check(directory.mkdir())
        val evidence = WindowEvidence(directory, nonce, "ordinaryPresentControlsCycleAtFixedPose")
        var failure: Throwable? = null
        try {
            persistence.runOrdinaryFullscreen { scenario ->
                val file = File(persistence.context.cacheDir, "ordinary-present.pdf")
                writePresentPdf(file)
                val hash = sha256(file)
                evidence.receipt.put("sourceSha256", hash)
                scenario.onActivity {
                    assertPrivateOwners(it)
                    ViewModelProvider(it)[ReaderModel::class.java].open(Uri.fromFile(file))
                }
                fun chrome(a: MainActivity) = nativeTestViews(a.window.decorView)
                    .filterIsInstance<NativeDocumentChrome>().single { it.isShown }
                fun tapDocument(f: Frame) = scenario.onActivity { a ->
                    OrdinaryMainActivityScope.verify(a)
                    val root = a.window.decorView
                    check(root.hasWindowFocus() && chrome(a).currentDialog == null)
                    val visible = Rect(f.pageBounds)
                    check(visible.intersect(f.reading) && visible.intersect(f.decor))
                    val x = visible.exactCenterX() - f.decor.left
                    val y = visible.exactCenterY() - f.decor.top
                    val down = SystemClock.uptimeMillis()
                    for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                        val event = android.view.MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                        try { check(root.dispatchTouchEvent(event)) } finally { event.recycle() }
                    }
                }
                fun shown(a: MainActivity) = control(a, "Home") != null
                fun settledChrome(a: MainActivity, controls: Boolean): Boolean {
                    val bars = chrome(a).let { c -> (0 until c.childCount).map(c::getChildAt)
                        .filterIsInstance<NativeSurface>().map { bar -> bar to c.lastVisibilityTransition(bar) } }
                    return a.hasWindowFocus() && chrome(a).currentDialog == null && shown(a) == controls &&
                        bars.size == 3 && bars.all { (bar, transition) ->
                            bar.visibility == (if (controls) View.VISIBLE else View.GONE) &&
                                (transition?.let { it.shown == controls && it.matchesFadeEndpoint(bar.animation) }
                                    ?: (controls && bar.animation == null))
                        }
                }
                fun capture(label: String, present: Boolean, controls: Boolean): Frame {
                    awaitActivity(scenario, "$label controls did not settle") { settledChrome(it, controls) }
                    val expected = settledReader(scenario, label, present = present)
                    assertEquals(hash, expected.document)
                    captureWindow(scenario, evidence, label) { a ->
                        assertEquals(expected, frame(a, present) { error(it) })
                        check(settledChrome(a, controls)) { "$label chrome changed during committed capture" }
                        windowInsetsEvidence(a).put("present", present).put("controlsShown", controls)
                            .put("page", expected.page).put("pose", expected.displayedPose.toString())
                            .put("pageBounds", expected.pageBounds.toShortString())
                            .put("readingBounds", expected.reading.toShortString())
                    }
                    return expected
                }
                settledReader(scenario, "private PDF opened")
                val normal = capture("normal-entry", false, true)
                chooseReaderView(scenario, "Present")
                val entry = settledReader(scenario, "Present entry", present = true)
                var visible = false
                scenario.onActivity { visible = shown(it) }
                if (!visible) tapDocument(entry)
                val first = capture("present-shown", true, true)
                assertEquals(normal.page, first.page)
                assertEquals(normal.displayedPose, first.displayedPose)
                tapDocument(first)
                val hidden = capture("present-hidden", true, false)
                assertFramePreserved("Present hide", first, hidden)
                tapDocument(hidden)
                val restored = capture("present-restored", true, true)
                assertFramePreserved("Present reveal", first, restored)
                chooseReaderView(scenario, "Normal")
                assertFramePreserved("Return to Normal", normal, capture("normal-return", false, true))
                val crop = Rect(first.pageBounds)
                check(crop.intersect(first.reading) && crop.intersect(first.decor))
                val half = minOf(64, crop.width() / 6, crop.height() / 6)
                check(half >= 16)
                val side = 2 * half
                fun pixels(label: String): IntArray {
                    val bitmap = checkNotNull(android.graphics.BitmapFactory.decodeFile(File(directory, "$label.png").path))
                    return try {
                        IntArray(side * side).also {
                            bitmap.getPixels(it, 0, side, crop.centerX() - first.decor.left - half,
                                crop.centerY() - first.decor.top - half, side, side)
                        }
                    } finally { bitmap.recycle() }
                }
                val reference = pixels("present-shown")
                fun level(x: Int, y: Int) = android.graphics.Color.red(reference[y * side + x])
                // Find an actual elbow: ink extends right and down, paper on the two
                // outer sides and in the notch. The right arm extends beyond the leg.
                fun hasElbow(): Boolean {
                    for (step in 2..side / 5) for (y in step until side - 2 * step)
                        for (x in step until side - 2 * step) {
                            val ink = level(x, y)
                            fun near(dx: Int, dy: Int) = abs(level(x + dx, y + dy) - ink) <= 16
                            fun edge(dx: Int, dy: Int) = abs(level(x + dx, y + dy) - ink) >= 64
                            if (near(step, 0) && near(2 * step, 0) && near(0, step) &&
                                edge(-step, 0) && edge(0, -step) && edge(step, step) &&
                                edge(0, 2 * step)) return true
                        }
                    return false
                }
                check(hasElbow()) { "Reference crop lacks the authored two-axis elbow" }
                evidence.receipt.put("presentPixelCropInWindow", Rect(crop.centerX() - first.decor.left - half,
                    crop.centerY() - first.decor.top - half, crop.centerX() - first.decor.left + half,
                    crop.centerY() - first.decor.top + half).toShortString())
                for (label in listOf("present-hidden", "present-restored")) {
                    assertArrayEquals("Authored elbow pixels changed at $label", reference, pixels(label))
                }
                assertEquals(hash, sha256(file))
                scenario.onActivity { check(checkNotNull(control(it, "Home")).performClick()) }
                awaitActivity(scenario, "Private Home did not return") { safeControl(it, "Open") && safeControl(it, "Settings") }
            }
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

    @Test
    @SdkSuppress(minSdkVersion = 30)
    fun ordinaryPresentChromeMotionRetainsCommittedArtworkAndTerminalReachability() {
        OrdinaryMainActivityScope.checkAdmission()
        val nonce = requireNotNull(InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce"))
        require(nonce.matches(Regex("[0-9a-f]{32}")))
        val directory = File(instrumentation.targetContext.cacheDir, "ordinary-present-midpixels-$nonce")
        check(directory.mkdir())
        val evidence = WindowEvidence(directory, nonce,
            "ordinaryPresentChromeMotionRetainsCommittedArtworkAndTerminalReachability")
        evidence.receipt.put("motionScope", "Present chrome hide/show only; not Home navigation or SystemUI animation")
            .put("motionSmoothnessQualified", false).put("terminalScope", "complete final marker visible at fit; no scroll claim")
        var failure: Throwable? = null
        try {
            persistence.runOrdinaryFullscreen { scenario ->
                val deadline = SystemClock.uptimeMillis() + 55_000
                lateinit var home: EdgeHome
                lateinit var environment: String
                awaitActivity(scenario, "Ordinary Home did not expose its actual baseline") { activity ->
                    check(SystemClock.uptimeMillis() < deadline)
                    assertPrivateOwners(activity)
                    home = edgeHome(activity) ?: return@awaitActivity false
                    environment = motionEnvironment(activity)
                    check(android.animation.ValueAnimator.areAnimatorsEnabled() &&
                        readCachedAnimatorDurationScale(activity).let { it.isFinite() && it > 0f }) {
                        "Actual enabled animations required; no setting override or skip qualification"
                    }
                    true
                }
                val ink = listOf(
                    EdgeInk("top-left", RectF(0f, 0f, 300f, 420f), 0xffb04723.toInt()),
                    EdgeInk("top-right", RectF(300f, 0f, 600f, 420f), 0xff167c60.toInt()),
                    EdgeInk("bottom-left", RectF(0f, 420f, 300f, 840f), 0xff72379a.toInt()),
                    EdgeInk("bottom-right", RectF(300f, 420f, 600f, 840f), 0xff1857b6.toInt()),
                    EdgeInk("terminal", RectF(180f, 810f, 420f, 834f), 0xffd020a0.toInt()),
                )
                val file = File(persistence.context.cacheDir, "ordinary-present-midpixels.pdf")
                writePresentPdf(file, ink)
                val hash = sha256(file)
                evidence.receipt.put("sourceSha256", hash).put("fixturePageCount", 1)
                    .put("authoredRects", JSONArray(ink.map {
                        JSONObject().put("name", it.name).put("source", it.source.toString())
                            .put("argb", Integer.toHexString(it.color))
                    }))
                scenario.onActivity { activity -> ViewModelProvider(activity)[ReaderModel::class.java].open(Uri.fromFile(file)) }
                motionReady(scenario, deadline, present = false)
                scenario.onActivity { activity ->
                    val reader = ViewModelProvider(activity)[ReaderModel::class.java]
                    reader.setAppearance(ThemeSettings(ReadingMode.ORIGINAL), reader.documentId)
                }
                motionReady(scenario, deadline, present = false)
                chooseReaderView(scenario, "Present")
                motionReady(scenario, deadline)
                var entry = emptyList<FadeProbe>()
                scenario.onActivity { activity ->
                    if (control(activity, "Home") == null) entry = startChromeTransition(activity, "Show reading controls")
                }
                val baseline = motionReady(scenario, deadline, probes = entry, shown = true)
                // The setup sheet can leave keyboard focus in chrome. Establish the same
                // owned reading-focus precondition that Hide uses, before sampling either endpoint.
                val interactionPaint = JSONObject()
                evidence.receipt.put("interactionPaint", interactionPaint)
                lateinit var paintButtons: List<NativeMaterialButtonView>
                fun paintState(activity: MainActivity): JSONArray {
                    val current = nativeTestViews(mountedChrome(activity))
                        .filterIsInstance<NativeMaterialButtonView>().filter { it.isShown }.toList()
                    check(current == paintButtons) { "Shown chrome button ownership changed" }
                    return JSONArray(paintButtons.map(::fullscreenButtonPaint))
                }
                scenario.onActivity { activity ->
                    val chrome = mountedChrome(activity)
                    paintButtons = nativeTestViews(chrome).filterIsInstance<NativeMaterialButtonView>()
                        .filter { it.isShown }.toList()
                    for (label in listOf("Home", "Reading appearance", "View and zoom")) {
                        check(control(activity, label) in paintButtons) { "Missing actual chrome button: $label" }
                    }
                    interactionPaint.put("beforeReadingFocus", paintState(activity))
                    val transfer = chrome.hasFocus()
                    interactionPaint.put("readingFocusTransferred", transfer)
                    if (transfer) {
                        check(!chrome.isInTouchMode) { "Unexpected chrome focus in touch mode; no mode override" }
                        val pages = checkNotNull(readingArea(activity))
                        check(pages.requestReadingFocus(ViewModelProvider(activity)[ReaderModel::class.java].documentId))
                        check(pages.isFocused && !chrome.hasFocus()) { "Owned reading focus did not transfer" }
                    }
                    interactionPaint.put("afterReadingFocus", paintState(activity))
                }
                assertEquals(hash, baseline.document)
                assertEquals(0, baseline.page)
                assertEquals(1f, baseline.displayedPose.zoom, 0f)
                assertEquals(0, baseline.geometry.rotation)
                lateinit var header: Rect
                lateinit var dock: Rect
                lateinit var cutouts: List<Rect>
                lateinit var invariantInsets: String
                scenario.onActivity { activity ->
                    assertEquals(environment, motionEnvironment(activity))
                    val bars = chromeSurfaces(activity).map(::screenRect)
                    dock = checkNotNull(bars.singleOrNull { it.centerY() > baseline.decor.centerY() })
                    header = checkNotNull(bars.filter { it.bottom <= baseline.decor.centerY() }.maxByOrNull { it.bottom })
                    cutouts = checkNotNull(ViewCompat.getRootWindowInsets(activity.window.decorView))
                        .displayCutout?.boundingRects.orEmpty().map { Rect(it) }
                    invariantInsets = windowInsetsEvidence(activity).toString()
                    assertTrue(safeControl(activity, "Home") && safeControl(activity, "View and zoom"))
                }
                val body = Rect(baseline.decor).apply { top = header.bottom; bottom = dock.top }
                val terminal = motionInkBounds(baseline, ink.last())
                check(body.contains(terminal) && baseline.area.contains(terminal) && terminal.width() >= 20 && terminal.height() >= 8) {
                    "The entire final 810..834/840 artwork must be reachable above the shown dock: $terminal / $body"
                }
                check(cutouts.none { Rect.intersects(it, terminal) })
                val authored = ink.take(4).map { projectEdgePatch(baseline, it, body, cutouts) } +
                    EdgePatch("terminal", Rect(terminal).apply { inset(3, 3) }, ink.last().color)
                evidence.receipt.put("frame", baseline.toString()).put("environment", JSONObject(environment))
                    .put("deliveredInsets", JSONObject(invariantInsets)).put("header", header.toShortString())
                    .put("dock", dock.toShortString()).put("terminalBounds", terminal.toShortString())
                    .put("probes", JSONArray(authored.map {
                        JSONObject().put("name", it.name).put("bounds", it.screen.toShortString())
                            .put("argb", Integer.toHexString(it.color))
                    }))
                fun state(activity: MainActivity): JSONObject {
                    check(SystemClock.uptimeMillis() < deadline) { "Owned motion work deadline elapsed" }
                    OrdinaryMainActivityScope.verify(activity)
                    assertEquals(environment, motionEnvironment(activity))
                    assertEquals(invariantInsets, windowInsetsEvidence(activity).toString())
                    val current = checkNotNull(frame(activity, present = true) { error(it) })
                    assertFramePreserved("Chrome motion", baseline, current)
                    assertEquals(ReadingMode.ORIGINAL, ViewModelProvider(activity)[ReaderModel::class.java].effectiveSettings.mode)
                    return JSONObject().put("frame", current.toString()).put("insets", JSONObject(invariantInsets))
                        .put("environment", JSONObject(environment))
                }
                fun endpoint(phase: String, shown: Boolean, probes: List<FadeProbe>) {
                    assertFramePreserved(phase, baseline, motionReady(scenario, deadline, probes = probes, shown = shown))
                    if (shown) awaitActivity(scenario, "$phase button paint did not reach actual inactive rest",
                        onTimeout = { interactionPaint.toString() }) { activity ->
                        state(activity)
                        val paint = paintState(activity)
                        interactionPaint.put("$phase-lastObserved", paint)
                        (0 until paint.length()).all { paint.getJSONObject(it).getBoolean("resting") }
                    }
                    captureWindow(scenario, evidence, phase) { activity ->
                        val stamp = state(activity)
                        if (shown) {
                            val paint = paintState(activity)
                            interactionPaint.put("$phase-lastObserved", paint)
                            check((0 until paint.length()).all { paint.getJSONObject(it).getBoolean("resting") }) {
                                "$phase button interaction changed during committed capture: $paint"
                            }
                            stamp.put("buttonPaint", paint)
                        }
                        check(probes.all { it.sample(shown).settled })
                        check(chromeSurfaces(activity).all { it.visibility == if (shown) View.VISIBLE else View.GONE })
                        if (shown) check(safeControl(activity, "Home") && safeControl(activity, "View and zoom"))
                        stamp.put("controlsShown", shown)
                    }
                }
                endpoint("shown-before", true, entry)
                val hide = captureChromeMotion(scenario, evidence, "mid-hide", false, deadline, ::state)
                endpoint("hidden", false, hide)
                val show = captureChromeMotion(scenario, evidence, "mid-show", true, deadline, ::state)
                endpoint("shown-restored", true, show)
                check(evidence.captures.length() == 5)
                // Originals are saved before any pixel oracle. Decode one at a time into finite probe arrays.
                val phases = listOf("shown-before", "mid-hide", "hidden", "mid-show", "shown-restored")
                val regions = listOf(header, dock) + authored.map { it.screen }
                val samples = phases.associateWith { phase ->
                    val image = checkNotNull(android.graphics.BitmapFactory.decodeFile(File(directory, "$phase.png").path))
                    try {
                        check(image.width == baseline.decor.width() && image.height == baseline.decor.height())
                        regions.map { rect -> motionPixels(image, rect, baseline.decor) }
                    } finally { image.recycle() }
                }
                val before = checkNotNull(samples["shown-before"])
                val hidden = checkNotNull(samples["hidden"])
                val restored = checkNotNull(samples["shown-restored"])
                val checks = JSONObject()
                evidence.receipt.put("pixelChecks", checks)
                for ((i, patch) in authored.withIndex()) {
                    val reference = before[i + 2]
                    check(reference.isNotEmpty() && reference.all { authoredPixel(it, patch.color) }) {
                        "Actual baseline lacks authored ${patch.name}"
                    }
                    for (phase in phases) assertArrayEquals("$phase changed authored ${patch.name}", reference,
                        checkNotNull(samples[phase])[i + 2])
                    checks.put(patch.name, reference.size)
                }
                for ((i, name) in listOf("header", "dock").withIndex()) {
                    assertArrayEquals("Shown $name did not restore its pixels", before[i], restored[i])
                    for (phase in listOf("mid-hide", "mid-show")) {
                        val blend = qualifyMotionBlend(before[i], hidden[i], checkNotNull(samples[phase])[i], regions[i].width())
                        checks.put("$phase-$name", JSONObject().put("samples", blend.samples)
                            .put("fittedShownAlpha", blend.alpha).put("rmsError", blend.rms))
                    }
                }
                assertEquals(hash, sha256(file))
                evidence.receipt.put("sourceAfterSha256", hash)
                scenario.onActivity { activity ->
                    state(activity)
                    check(checkNotNull(control(activity, "Home")).performClick())
                }
                awaitActivity(scenario, "Home insets/rotation did not restore after chrome-only qualification") {
                    check(SystemClock.uptimeMillis() < deadline)
                    motionEnvironment(it) == environment && edgeHome(it) == home
                }
                evidence.receipt.put("homeRestored", true)
            }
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

    /** One live authored range across actual chrome animation; not SystemUI-bar animation. */
    @Test(timeout = 90_000)
    @SdkSuppress(minSdkVersion = 30)
    fun ordinaryPresentChromeMotionKeepsLiveSelectionPixelsAndVisibleCopy() {
        OrdinaryMainActivityScope.checkAdmission()
        val nonce = requireNotNull(InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce"))
        require(nonce.matches(Regex("[0-9a-f]{32}")))
        val directory = File(instrumentation.targetContext.cacheDir, "ordinary-selection-midpixels-$nonce")
        check(directory.mkdir())
        val evidence = WindowEvidence(directory, nonce,
            "ordinaryPresentChromeMotionKeepsLiveSelectionPixelsAndVisibleCopy")
        val observations = JSONObject().also { evidence.receipt.put("selectionObservations", it) }
        val copies = JSONArray().also { evidence.receipt.put("copies", it) }
        evidence.receipt.put("motionScope", "live selection across Present chrome/selection-clearance hide/show; not SystemUI animation")
            .put("motionSmoothnessQualified", false).put("selectionPixelsAsserted", false)
        var failure: Throwable? = null
        try {
            persistence.runOrdinaryFullscreen { scenario ->
                val deadline = SystemClock.uptimeMillis() + 55_000
                lateinit var home: EdgeHome
                lateinit var environment: String
                awaitActivity(scenario, "Actual Home/animation admission") { activity ->
                    assertPrivateOwners(activity)
                    home = edgeHome(activity) ?: return@awaitActivity false
                    environment = motionEnvironment(activity)
                    check(android.animation.ValueAnimator.areAnimatorsEnabled() &&
                        readCachedAnimatorDurationScale(activity).let { it.isFinite() && it > 0f })
                    true
                }
                // Reuse the existing real ODP asset and its authored text; no new document writer.
                val bytes = instrumentation.targetContext.assets.open("examples/office/office-guide.odp").use { it.readBytes() }
                val hash = "4557a10437cf64b95991351d72e89478b65ebffd96e8c423ab12012bbb85edc1"
                val file = File(persistence.context.cacheDir, "selection-motion-$nonce.odp")
                check(file.createNewFile()); file.writeBytes(bytes)
                val keeper = File(directory, "fixture.odp")
                check(keeper.createNewFile()); keeper.writeBytes(bytes)
                assertEquals(hash, sha256(file)); assertEquals(1953, bytes.size)
                evidence.receipt.put("sourceSha256", hash).put("sourceBytes", bytes.size).put("page", 1)
                var bodyFailure: Throwable? = null
                try {
                    fun model(a: MainActivity) = ViewModelProvider(a)[ReaderModel::class.java]
                    scenario.onActivity { model(it).open(Uri.fromFile(file), mimeHint = "application/vnd.oasis.opendocument.presentation") }
                    motionReady(scenario, deadline, present = false)
                    scenario.onActivity { model(it).setAppearance(ThemeSettings(ReadingMode.ORIGINAL, paper = false, tint = false)) }
                    scenario.onActivity { a ->
                        OrdinaryMainActivityScope.verify(a); check(safeControl(a, "View and zoom"))
                        check(requireNotNull(control(a, "View and zoom")).performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    }
                    awaitActivity(scenario, "Owned visible Present choice") { a ->
                        check(SystemClock.uptimeMillis() < deadline); OrdinaryMainActivityScope.verify(a)
                        val sheet = mountedChrome(a).currentDialog as? smallthingz.ui.components.NativeActionSheet
                        val choice = sheet?.takeIf { it.isShowing && it.contentView.hasWindowFocus() }?.let {
                            nativeTestViews(it.contentView).singleOrNull { v -> v.contentDescription == "Present view" &&
                                v.isShown && v.isEnabled && v.isClickable && nativeTestBounds(v) != null }
                        } ?: return@awaitActivity false
                        check(choice.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)); true
                    }
                    scenario.onActivity { model(it).apply { goToPage(1, fromPageControl = true); requestPageText(1, documentId) } }
                    lateinit var text: app.smallthingz.alldoc.engine.PageText
                    var fitWidth = 0
                    awaitActivity(scenario, "Authored page-one fit text") { a ->
                        check(SystemClock.uptimeMillis() < deadline)
                        val m = model(a)
                        if (m.page != 1 || m.loading || m.pageLoading || frame(a, present = true) {} == null) return@awaitActivity false
                        text = m.pageText[1] ?: return@awaitActivity false
                        fitWidth = m.pageImages[1]?.bitmap?.width ?: return@awaitActivity false
                        assertEquals("Read without interruption\nNormal view scrolls from top to bottom.\nAllDoc / 2 of 5", text.text)
                        assertEquals("POSITIONED_TEXT", m.info?.fidelity)
                        assertEquals(5, m.info?.pageCount)
                        true
                    }
                    val zoom = ViewportState(zoom = 2f, centerX = .25f, centerY = .35f)
                    scenario.onActivity { model(it).updateViewport(zoom) }
                    var entry = emptyList<FadeProbe>()
                    scenario.onActivity { if (control(it, "Home") == null) entry = startChromeTransition(it, "Show reading controls") }
                    motionReady(scenario, deadline, probes = entry, shown = true)
                    fun completed(a: MainActivity): Frame? {
                        val m = model(a); val p = readingArea(a) ?: return null
                        val f = frame(a, present = true) {} ?: return null
                        if (m.page != 1 || m.viewport != zoom || m.pageText[1] !== text ||
                            m.documentHash != hash || m.source != Uri.fromFile(file)) return null
                        val base = m.pageImages[1] ?: return null
                        if (p.displayedPageBitmap(1) !== base.bitmap) return null
                        val dump = java.io.StringWriter().also { p.dumpPageFrame("", java.io.PrintWriter(it)) }.toString()
                        val raw = JSONObject(dump.substringAfter("alldocPageFrame="))
                        if (!readerVisibleDrawsCompleted(raw, m.documentId, listOf(1))) return null
                        val rows = raw.getJSONArray("pages")
                        val draw = (0 until rows.length()).map(rows::getJSONObject).single { it.getInt("page") == 1 }
                            .getJSONObject("draw").getJSONObject("lastCompletedImageDraw")
                        if (draw.getJSONObject("base").getInt("wrapperTag") != System.identityHashCode(base)) return null
                        val g = f.geometry
                        val keys = listOf("sourceLeft", "sourceTop", "sourceRight", "sourceBottom", "fullHeight", "centerX", "centerY", "scale")
                        val values = listOf(g.source.left, g.source.top, g.source.right, g.source.bottom, g.fullHeight, g.centerX, g.centerY, g.scale)
                        if (keys.indices.any { draw.getJSONObject("geometry").getJSONObject(keys[it]).getInt("rawBits") != values[it].toRawBits() }) return null
                        val detail = m.pageDetails[1]; val wanted = p.pageVisibleRegion(1); val drawn = draw.optJSONObject("detail")
                        if (wanted != null) {
                            if (detail == null || drawn == null || !pageDetailCovers(detail.region, wanted, 1) ||
                                drawn.getInt("wrapperTag") != System.identityHashCode(detail) ||
                                drawn.getJSONObject("bitmap").getInt("identityTag") != System.identityHashCode(detail.bitmap) ||
                                drawn.getJSONObject("bitmap").getInt("generationId") != detail.bitmap.generationId) return null
                        } else if (detail != null || drawn != null || base.bitmap.width <= fitWidth) return null
                        return f
                    }
                    lateinit var baseline: Frame
                    lateinit var base: ReaderPageImage
                    var baseGeneration = 0
                    var detail: ReaderPageDetail? = null
                    var detailGeneration: Int? = null
                    var epoch = 0L
                    awaitActivity(scenario, "Completed refined page-one publication") { a ->
                        check(SystemClock.uptimeMillis() < deadline)
                        baseline = completed(a) ?: return@awaitActivity false
                        base = requireNotNull(model(a).pageImages[1]); baseGeneration = base.bitmap.generationId
                        detail = model(a).pageDetails[1]; detailGeneration = detail?.bitmap?.generationId
                        epoch = model(a).documentId
                        true
                    }
                    fun word(value: String): RectF {
                        val start = text.text.indexOf(value); check(start >= 0 && text.text.indexOf(value, start + 1) < 0)
                        val boxes = text.boxes.filter { it.start < start + value.length && it.end > start }
                        check(boxes.isNotEmpty() && boxes.all { it.left >= .053f && it.right <= .912f })
                        return RectF(boxes.minOf { it.left }, boxes.minOf { it.top }, boxes.maxOf { it.right }, boxes.maxOf { it.bottom })
                    }
                    val sourceWords = listOf(word("Read"), word("bottom."))
                    check(sourceWords[0].top >= .126f && sourceWords[0].bottom < .318f)
                    check(sourceWords[1].top >= .380f && sourceWords[1].bottom < .700f)
                    val normal = word("Normal")
                    fun project(r: RectF): Rect {
                        val g = baseline.geometry
                        val a = g.itemAt(r.left, r.top * g.fullHeight); val b = g.itemAt(r.right, r.bottom * g.fullHeight)
                        return Rect(kotlin.math.floor(a.x).toInt(), kotlin.math.floor(a.y).toInt(), ceil(b.x).toInt(), ceil(b.y).toInt())
                            .apply { offset(baseline.pageBounds.left, baseline.pageBounds.top) }
                    }
                    val glyphs = sourceWords.map(::project)
                    check(glyphs.all { baseline.decor.contains(it) && baseline.area.contains(it) && baseline.pageBounds.contains(it) && it.width() >= 5 && it.height() >= 5 })
                    val point = baseline.geometry.itemAt(normal.centerX(), normal.centerY() * baseline.geometry.fullHeight)
                    val sourcePoint = baseline.geometry.sourceAt(point.x, point.y)
                    val screenPoint = android.graphics.PointF(point.x + baseline.pageBounds.left, point.y + baseline.pageBounds.top)
                    // Read-only probes of the existing controller/state; never install a range or change insets.
                    val selectionField = NativeReaderPages::class.java.getDeclaredField("selection").apply { isAccessible = true }
                    val stateField = NativeReaderPages::class.java.getDeclaredField("state").apply { isAccessible = true }
                    fun controller(p: NativeReaderPages) = selectionField.get(p) as NativePageSelectionController
                    fun range(p: NativeReaderPages): String {
                        val c = controller(p); val s = requireNotNull(c.selection)
                        check(c.canCopy && c.copyText == "Normal" && s.page == 1 && s.text == "Normal")
                        assertEquals(text.text.indexOf("Normal"), s.startOffset)
                        assertEquals(s.startOffset + "Normal".length, s.endOffset)
                        return JSONObject().put("page", s.page).put("from", s.startOffset).put("until", s.endOffset)
                            .put("text", s.text).put("startX", s.start.x).put("startY", s.start.y)
                            .put("endX", s.end.x).put("endY", s.end.y).put("generation", c.selectionGeneration).toString()
                    }
                    lateinit var selected: String
                    lateinit var header: Rect
                    lateinit var dock: Rect
                    scenario.onActivity { a ->
                        val bars = chromeSurfaces(a).map(::screenRect)
                        header = bars.filter { it.bottom <= baseline.decor.centerY() }.maxBy { it.bottom }
                        dock = bars.single { it.centerY() > baseline.decor.centerY() }
                    }
                    fun stable(a: MainActivity): JSONObject {
                        OrdinaryMainActivityScope.verify(a); check(SystemClock.uptimeMillis() < deadline)
                        assertEquals(environment, motionEnvironment(a))
                        val f = requireNotNull(completed(a)); assertFramePreserved("Live range chrome transition", baseline, f)
                        assertEquals(epoch, model(a).documentId); assertSame(base, model(a).pageImages[1])
                        assertEquals(baseGeneration, base.bitmap.generationId)
                        assertSame(detail, model(a).pageDetails[1]); assertEquals(detailGeneration, detail?.bitmap?.generationId)
                        assertEquals(ReadingMode.ORIGINAL, model(a).effectiveSettings.mode)
                        val now = f.geometry.sourceAt(screenPoint.x - f.pageBounds.left, screenPoint.y - f.pageBounds.top)
                        assertEquals(sourcePoint.x, now.x, 0f); assertEquals(sourcePoint.y, now.y, 0f)
                        return JSONObject().put("frame", f.toString()).put("sourcePoint", JSONArray(listOf(now.x, now.y)))
                            .put("baseGeneration", baseGeneration).put("detailGeneration", detailGeneration ?: JSONObject.NULL)
                    }
                    fun unselectedState(a: MainActivity): JSONObject {
                        val proof = stable(a); val p = requireNotNull(readingArea(a))
                        check(!p.hasActiveSelection(epoch))
                        assertNull("An existing logical range cannot qualify the held touch", controller(p).selection)
                        assertNull(nativeTestAction(p, "Copy selected text"))
                        assertNull(nativeTestTextAction(a.window.decorView, "Copy"))
                        check(nativeTestViews(a.window.decorView).none {
                            it.isShown && it.accessibilityPaneTitle?.toString() == "Text selection actions"
                        }) { "Unselected baseline still exposes a selection toolbar" }
                        return proof.put("selected", false).put("copyToolbarShown", false)
                    }
                    fun selectedState(a: MainActivity, label: String): JSONObject {
                        val proof = stable(a); val p = requireNotNull(readingArea(a))
                        assertEquals(selected, range(p)); check(p.hasActiveSelection(epoch))
                        val toolbar = nativeTestViews(a.window.decorView).single { it.isShown && it.accessibilityPaneTitle?.toString() == "Text selection actions" }
                        val copy = requireNotNull(nativeTestTextAction(a.window.decorView, "Copy"))
                        check(copy.isEnabled && copy.isClickable && !copy.isLayoutRequested && !toolbar.isLayoutRequested)
                        val hit = screenRect(copy)
                        val visible = Rect().also { check(copy.getLocalVisibleRect(it)) }.apply {
                            val at = IntArray(2).also(copy::getLocationOnScreen); offset(at[0], at[1])
                        }
                        assertEquals("Copy hit target must be wholly visible", hit, visible)
                        val state = stateField.get(p) as NativeReaderPagesState
                        check(state.identity == epoch && state.active)
                        val clear = Rect(screenRect(p)).apply {
                            left += state.selectionInsets.left; top += state.selectionInsets.top
                            right -= state.selectionInsets.right; bottom -= state.selectionInsets.bottom
                        }
                        check(clear.contains(hit) && hit.width() > 0 && hit.height() > 0)
                        check(a.window.decorView.windowToken === copy.windowToken && copy.hasWindowFocus())
                        check(chromeSurfaces(a).filter { it.visibility == View.VISIBLE }.none { Rect.intersects(screenRect(it), hit) })
                        val row = requireNotNull(p.layoutManager?.findViewByPosition(1))
                        val provider = requireNotNull(nativeTestSelectionHandleProvider(row))
                        val handles = (1..2).map { id ->
                            val node = requireNotNull(provider.createAccessibilityNodeInfo(id))
                            try {
                                check(node.isVisibleToUser && node.contentDescription?.toString() == "Selection ${if (id == 1) "start" else "end"} handle")
                                Rect().also(node::getBoundsInScreen).apply { inset(-2, -2) }
                            } finally { @Suppress("DEPRECATION") node.recycle() }
                        }
                        val halo = ceil(toolbar.elevation * 2f + 2f * toolbar.resources.displayMetrics.density).toInt()
                        val occlusions = listOf(screenRect(toolbar).apply { inset(-halo, -halo) }, project(normal).apply { inset(-2, -2) }) + handles
                        check(glyphs.all { roi -> occlusions.none { Rect.intersects(roi, it) } })
                        // Keep the independent chrome blend regions free of selection artwork too.
                        check(occlusions.none { Rect.intersects(it, header) || Rect.intersects(it, dock) })
                        observations.put(label, JSONObject().put("observedUptimeMillis", SystemClock.uptimeMillis())
                            .put("headerOccupiedPx", mountedChrome(a).visibleOccupiedHeaderHeight)
                            .put("dockOccupiedPx", mountedChrome(a).visibleOccupiedDockHeight)
                            .put("range", JSONObject(selected)).put("copyHitOnScreen", hit.toShortString())
                            .put("clearanceOnScreen", clear.toShortString()).put("selectionInsets", state.selectionInsets.toString())
                            .put("occlusionsOnScreen", JSONArray(occlusions.map { it.toShortString() })))
                        return proof.put("range", JSONObject(selected)) // Dynamic chrome clearances are checked separately, not frozen.
                    }
                    fun touch(a: MainActivity, down: Long, action: Int, at: android.graphics.PointF): Boolean {
                        val decor = a.window.decorView; val bounds = screenRect(decor)
                        val e = android.view.MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, at.x - bounds.left, at.y - bounds.top, 0)
                        e.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                        return try { decor.dispatchTouchEvent(e) } finally { e.recycle() }
                    }
                    captureWindow(scenario, evidence, "unselected", state = ::unselectedState)
                    var held = false; val down = SystemClock.uptimeMillis()
                    var selectionFailure: Throwable? = null
                    try {
                        scenario.onActivity { a -> unselectedState(a); check(touch(a, down, android.view.MotionEvent.ACTION_DOWN, screenPoint)); held = true }
                        awaitActivity(scenario, "Actual held-word selection") { a ->
                            check(SystemClock.uptimeMillis() < deadline)
                            requireNotNull(readingArea(a)).hasActiveSelection(epoch)
                        }
                        scenario.onActivity { check(touch(it, down, android.view.MotionEvent.ACTION_UP, screenPoint)); held = false }
                    } catch (caught: Throwable) { selectionFailure = caught; throw caught }
                    finally {
                        if (held) try { scenario.onActivity { touch(it, down, android.view.MotionEvent.ACTION_CANCEL, screenPoint) } }
                        catch (cleanup: Throwable) { selectionFailure?.addSuppressed(cleanup) ?: throw cleanup }
                    }
                    awaitActivity(scenario, "Visible settled selection toolbar") { a ->
                        check(SystemClock.uptimeMillis() < deadline)
                        if (completed(a) == null || nativeTestTextAction(a.window.decorView, "Copy") == null) return@awaitActivity false
                        selected = range(requireNotNull(readingArea(a))); true
                    }
                    fun copyAt(label: String) = scenario.onActivity { a ->
                        selectedState(a, "$label-before-copy")
                        val p = requireNotNull(readingArea(a)); val button = requireNotNull(nativeTestTextAction(a.window.decorView, "Copy"))
                        val bounds = screenRect(button); val at = android.graphics.PointF(bounds.exactCenterX(), bounds.exactCenterY())
                        val copyRow = JSONObject().put("phase", label).put("expected", "Normal").put("clipboardRestored", false)
                        copies.put(copyRow)
                        val clipboardDecor = a.window.decorView
                        val clipboardWindow = requireNotNull(clipboardDecor.windowToken)
                        // Cleanup must survive a failed render/range/deadline assertion. Only
                        // current Activity/window ownership gates restoration; the existing
                        // helper separately requires our exact clipboard marker/timestamp.
                        fun clipboardOwner() {
                            OrdinaryMainActivityScope.verify(a)
                            assertSame(clipboardDecor, a.window.decorView)
                            assertSame(clipboardWindow, clipboardDecor.windowToken)
                            check(clipboardDecor.isAttachedToWindow && clipboardDecor.hasWindowFocus())
                        }
                        nativeTestCopyCrossElement(p, "Normal", onRestored = { copyRow.put("clipboardRestored", true) },
                            onExactCopy = { copyRow.put("exactCopy", true) },
                            afterCopyAction = { selectedState(a, "$label-after-action") }, copyAction = {
                                selectedState(a, "$label-before-action")
                                assertSame(button, nativeTestTextAction(a.window.decorView, "Copy"))
                                assertEquals(bounds, screenRect(button))
                                val start = SystemClock.uptimeMillis()
                                val accepted = touch(a, start, android.view.MotionEvent.ACTION_DOWN, at)
                                try { touch(a, start, android.view.MotionEvent.ACTION_UP, at) && accepted }
                                finally { if (!accepted) touch(a, start, android.view.MotionEvent.ACTION_CANCEL, at) }
                            }, assertOwner = ::clipboardOwner)
                        selectedState(a, "$label-after-copy")
                    }
                    fun endpoint(label: String, shown: Boolean, probes: List<FadeProbe>) {
                        motionReady(scenario, deadline, probes = probes, shown = shown)
                        captureWindow(scenario, evidence, label) { a -> selectedState(a, label) }
                    }
                    copyAt("selected-shown")
                    endpoint("selected-shown", true, entry)
                    var observed = 0
                    val hide = captureChromeMotion(scenario, evidence, "selected-mid-hide", false, deadline) {
                        selectedState(it, "hide-observation-${observed++}")
                    }
                    endpoint("selected-hidden", false, hide); copyAt("selected-hidden")
                    observed = 0
                    val show = captureChromeMotion(scenario, evidence, "selected-mid-show", true, deadline) {
                        selectedState(it, "show-observation-${observed++}")
                    }
                    endpoint("selected-restored", true, show); copyAt("selected-restored")
                    val shownInsets = observations.getJSONObject("selected-shown").getString("selectionInsets")
                    assertNotEquals("The live selection clearance must actually change", shownInsets,
                        observations.getJSONObject("selected-hidden").getString("selectionInsets"))
                    assertEquals(shownInsets, observations.getJSONObject("selected-restored").getString("selectionInsets"))
                    scenario.onActivity { a -> check(requireNotNull(nativeTestAction(requireNotNull(readingArea(a)), "Clear text selection"))()) }
                    captureWindow(scenario, evidence, "after-clear") { a ->
                        check(!requireNotNull(readingArea(a)).hasActiveSelection(epoch)); stable(a)
                    }
                    val phases = listOf("unselected", "selected-shown", "selected-mid-hide", "selected-hidden", "selected-mid-show", "selected-restored", "after-clear")
                    assertEquals(phases.size, evidence.captures.length())
                    val regions = listOf(header, dock) + glyphs
                    val pixels = phases.associateWith { phase ->
                        val image = requireNotNull(android.graphics.BitmapFactory.decodeFile(File(directory, "$phase.png").path))
                        try {
                            check(image.width == baseline.decor.width() && image.height == baseline.decor.height())
                            regions.map { motionPixels(image, it, baseline.decor) }
                        } finally { image.recycle() }
                    }
                    val checks = JSONArray().also { evidence.receipt.put("unoccludedGlyphChecks", it) }
                    for ((i, name) in listOf("Read", "bottom.").withIndex()) {
                        val reference = pixels.getValue("unselected")[i + 2]
                        val ink = if (i == 0) 0xff235d75.toInt() else 0xff202124.toInt()
                        check(reference.all { it ushr 24 == 255 })
                        check(reference.count { authoredPixel(it, ink) } >= maxOf(12, reference.size / 100))
                        check(reference.count { authoredPixel(it, 0xffFFFFFF.toInt()) } >= reference.size / 5)
                        for (phase in phases.drop(1)) {
                            val actual = pixels.getValue(phase)[i + 2]
                            checks.put(JSONObject().put("phase", phase).put("word", name).put("sourceRect", sourceWords[i].toString())
                                .put("roiOnScreen", glyphs[i].toShortString()).put("pixels", reference.size)
                                .put("changedPixels", reference.indices.count { reference[it] != actual[it] }))
                            assertArrayEquals("$phase changed unoccluded $name", reference, actual)
                        }
                    }
                    val blends = JSONArray().also { evidence.receipt.put("chromePixelChecks", it) }
                    for (i in 0..1) {
                        val shown = pixels.getValue("selected-shown")[i]; val hidden = pixels.getValue("selected-hidden")[i]
                        assertArrayEquals(shown, pixels.getValue("selected-restored")[i])
                        for (phase in listOf("selected-mid-hide", "selected-mid-show")) {
                            val blend = qualifyMotionBlend(shown, hidden, pixels.getValue(phase)[i], regions[i].width())
                            blends.put(JSONObject().put("phase", phase).put("region", if (i == 0) "header" else "dock")
                                .put("samples", blend.samples).put("fittedShownAlpha", blend.alpha).put("rmsError", blend.rms))
                        }
                    }
                    assertEquals(3, copies.length())
                    check((0 until copies.length()).all { copies.getJSONObject(it).getBoolean("exactCopy") && copies.getJSONObject(it).getBoolean("clipboardRestored") })
                    evidence.receipt.put("selectionPixelsAsserted", true).put("logicalRange", JSONObject(selected))
                        .put("sourcePoint", JSONArray(listOf(sourcePoint.x, sourcePoint.y)))
                    scenario.onActivity { a ->
                        OrdinaryMainActivityScope.verify(a); check(safeControl(a, "Home"))
                        check(requireNotNull(control(a, "Home")).performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    }
                    awaitActivity(scenario, "Home geometry restored") { a ->
                        check(SystemClock.uptimeMillis() < deadline); motionEnvironment(a) == environment && edgeHome(a) == home
                    }
                    evidence.receipt.put("homeRestored", true)
                } catch (caught: Throwable) { bodyFailure = caught; throw caught }
                finally {
                    try {
                        assertArrayEquals(bytes, file.readBytes()); assertArrayEquals(bytes, keeper.readBytes())
                        evidence.receipt.put("sourceAfterSha256", sha256(file)).put("sourceBytesPreserved", true)
                    } catch (cleanup: Throwable) { bodyFailure?.addSuppressed(cleanup) ?: throw cleanup }
                }
            }
            evidence.receipt.put("captureStatus", "captured")
        } catch (caught: Throwable) { failure = caught; evidence.receipt.put("failure", caught.toString()); throw caught }
        finally {
            try { File(directory, "receipt.json").also { check(it.createNewFile()) }.writeText(evidence.receipt.toString(2)) }
            catch (writeFailure: Throwable) { failure?.addSuppressed(writeFailure) ?: throw writeFailure }
        }
    }

    private fun motionEnvironment(activity: MainActivity): String {
        val accessibility = checkNotNull(activity.getSystemService(android.view.accessibility.AccessibilityManager::class.java))
        return JSONObject().put("orientation", activity.resources.configuration.orientation)
            .put("rotation", checkNotNull(activity.window.decorView.display).rotation)
            .put("requestedOrientation", activity.requestedOrientation)
            .put("fontScale", activity.resources.configuration.fontScale.toDouble())
            .put("animatorScale", readCachedAnimatorDurationScale(activity).toDouble())
            .put("accessibilityEnabled", accessibility.isEnabled)
            .put("touchExploration", accessibility.isTouchExplorationEnabled).toString()
    }

    private fun motionReady(scenario: ActivityScenario<MainActivity>, deadline: Long, present: Boolean = true,
        probes: List<FadeProbe> = emptyList(), shown: Boolean? = null): Frame {
        var result: Frame? = null
        awaitActivity(scenario, "Mounted page or actual fade endpoint did not become ready") { activity ->
            check(SystemClock.uptimeMillis() < deadline) { "Owned motion work deadline elapsed" }
            val endpoint = shown == null || chromeSurfaces(activity).all { bar ->
                val transition = mountedChrome(activity).lastVisibilityTransition(bar)
                bar.visibility == (if (shown) View.VISIBLE else View.GONE) &&
                    (transition?.let { it.shown == shown && it.matchesFadeEndpoint(bar.animation) }
                        ?: (shown && bar.animation == null))
            }
            result = frame(activity, present) {}?.takeIf { endpoint && probes.all { it.sample(checkNotNull(shown)).settled } }
            result != null
        }
        return checkNotNull(result)
    }

    private fun motionInkBounds(frame: Frame, ink: EdgeInk): Rect {
        val a = frame.geometry.itemAt(ink.source.left / 600f, ink.source.top * frame.geometry.fullHeight / 840f)
        val b = frame.geometry.itemAt(ink.source.right / 600f, ink.source.bottom * frame.geometry.fullHeight / 840f)
        return Rect(ceil(a.x).toInt(), ceil(a.y).toInt(), kotlin.math.floor(b.x).toInt(), kotlin.math.floor(b.y).toInt())
            .apply { offset(frame.pageBounds.left, frame.pageBounds.top) }
    }

    private fun motionPixels(bitmap: Bitmap, onScreen: Rect, decor: Rect): IntArray {
        check(!onScreen.isEmpty && decor.contains(onScreen))
        return IntArray(onScreen.width() * onScreen.height()).also {
            bitmap.getPixels(it, 0, onScreen.width(), onScreen.left - decor.left, onScreen.top - decor.top,
                onScreen.width(), onScreen.height())
        }
    }

    private fun captureChromeMotion(scenario: ActivityScenario<MainActivity>, evidence: WindowEvidence,
        phase: String, shown: Boolean, workDeadline: Long, state: (MainActivity) -> JSONObject): List<FadeProbe> {
        val deadline = minOf(workDeadline, SystemClock.uptimeMillis() + 2_500)
        val result = CompletableFuture<Pair<Bitmap, JSONObject>>()
        val handler = Handler(Looper.getMainLooper())
        var probes = emptyList<FadeProbe>()
        var cleanup: (() -> Unit)? = null
        var acquired = false
        var failure: Throwable? = null
        try {
            scenario.onActivity { activity ->
                val decor = activity.window.decorView
                val token = checkNotNull(decor.windowToken)
                check(decor.isHardwareAccelerated && decor.hasWindowFocus() && decor.isAttachedToWindow)
                val where = IntArray(2).also(decor::getLocationInWindow)
                val bounds = Rect(where[0], where[1], where[0] + decor.width, where[1] + decor.height)
                check(!bounds.isEmpty && bounds.width().toLong() * bounds.height() <= 16_777_216)
                val screen = screenRect(decor)
                val baseline = state(activity).toString()
                val image = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
                val observer = decor.viewTreeObserver
                var copyIssued = false
                var observing = true
                val attempt = JSONObject().put("commitsObserved", 0).put("copyRequests", 0)
                evidence.receipt.put("$phase-attempt", attempt)
                fun invariant(checkState: Boolean = true) {
                    check(Looper.myLooper() === Looper.getMainLooper())
                    check(observing && SystemClock.uptimeMillis() < deadline)
                    check(activity.window.decorView === decor && decor.windowToken === token &&
                        decor.hasWindowFocus() && decor.isAttachedToWindow && screenRect(decor) == screen)
                    if (checkState) assertEquals("$phase changed document/pose/insets around a committed frame",
                        baseline, state(activity).toString())
                }
                fun draws(): List<FadeSample> = probes.map { it.sample(shown) }.also { samples ->
                    check(samples.size == 3 && samples.all {
                        it.attached && it.retainedTransition && it.targetShown == shown && it.animated
                    })
                }
                fun interior(samples: List<FadeSample>) = samples.all {
                    it.animationAttached && it.lastDraw?.let { draw -> draw.running && draw.alpha > .1f && draw.alpha < .9f } == true
                }
                fun report(samples: List<FadeSample>) = JSONArray(samples.map {
                    JSONObject().put("bar", it.bar).put("alpha", checkNotNull(it.lastDraw).alpha.toDouble())
                        .put("drawTimeMillis", checkNotNull(it.lastDraw).timeMillis)
                        .put("running", checkNotNull(it.lastDraw).running)
                })
                var commitUptime = 0L
                val sampler = FullscreenCommitSampler<List<FadeSample>>(
                    register = { observer.registerFrameCommitCallback(it) },
                    unregister = { if (observer.isAlive) observer.unregisterFrameCommitCallback(it); Unit },
                    sample = {
                        if (result.isDone || !observing) null else {
                            invariant(checkState = false)
                            commitUptime = SystemClock.uptimeMillis()
                            val current = draws()
                            attempt.put("commitsObserved", attempt.getInt("commitsObserved") + 1)
                                .put("lastCommitUptimeMillis", commitUptime)
                            if (current.all { it.lastDraw != null }) attempt.put("lastObservedAtCommit", report(current))
                            current.takeIf(::interior)
                        }
                    },
                    request = { committed ->
                        // Stay in the actual commit callback: neither wait for another traversal
                        // nor post behind the next animation frame. PixelCopy still has no frame ID.
                        invariant(checkState = false)
                        val current = draws()
                        check(interior(current)) { "$phase lost its interior observation before copy request" }
                        val metadata = JSONObject(baseline).put("controlsTargetShown", shown)
                            .put("observedAtCommit", report(committed)).put("observedAtCopyRequest", report(current))
                            .put("commitCallbackUptimeMillis", commitUptime)
                            .put("copyRequestUptimeMillis", SystemClock.uptimeMillis())
                            .put("frameIdentity", "commit precedes request; PixelCopy has no exact frame ID")
                        copyIssued = true
                        attempt.put("copyRequests", 1)
                        try {
                            PixelCopy.request(activity.window, bounds, image, { status ->
                                if (status != PixelCopy.SUCCESS) {
                                    image.recycle()
                                    result.completeExceptionally(AssertionError("$phase PixelCopy=$status"))
                                } else if (result.isDone) image.recycle()
                                else try {
                                    invariant()
                                    metadata.put("observedAtCopyCompletion", report(draws()))
                                        .put("copyCompletedUptimeMillis", SystemClock.uptimeMillis())
                                    if (!result.complete(image to metadata)) image.recycle()
                                } catch (caught: Throwable) {
                                    image.recycle(); result.completeExceptionally(caught)
                                }
                            }, handler)
                        } catch (caught: Throwable) {
                            image.recycle(); throw caught
                        }
                        // Full ownership/pose/inset/environment validation still runs in this
                        // callback, after submission, and again on completion. Failure rejects
                        // the capture; an already-requested bitmap stays owned by its callback.
                        invariant()
                    },
                    failed = { result.completeExceptionally(it); Unit },
                )
                val expire = Runnable { result.completeExceptionally(AssertionError("$phase no genuine committed interior image within deadline")) }
                val preDraw = ViewTreeObserver.OnPreDrawListener {
                    if (!result.isDone && observing) try {
                        invariant(checkState = false)
                        sampler.beforeDraw()
                    } catch (caught: Throwable) { result.completeExceptionally(caught) }
                    true
                }
                cleanup = {
                    observing = false
                    sampler.close()
                    if (observer.isAlive) observer.removeOnPreDrawListener(preDraw)
                    handler.removeCallbacks(expire)
                    if (!copyIssued) image.recycle() // Once requested, the PixelCopy callback owns late completion.
                }
                observer.addOnPreDrawListener(preDraw)
                handler.postDelayed(expire, (deadline - SystemClock.uptimeMillis()).coerceAtLeast(1))
                // No invalidation, forced frame, getTransformation, sleep or progress/time override.
                probes = startChromeTransition(activity, if (shown) "Show reading controls" else "Hide reading controls")
            }
            val (image, metadata) = result.get((deadline - SystemClock.uptimeMillis()).coerceAtLeast(1), TimeUnit.MILLISECONDS)
            acquired = true
            try {
                val file = File(evidence.directory, "$phase.png")
                check(file.createNewFile())
                file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                evidence.captures.put(metadata.put("phase", phase).put("png", file.name).put("sha256", sha256(file))
                    .put("bytes", file.length()).put("width", image.width).put("height", image.height)
                    .put("method", "Window PixelCopy requested after a natural frame commit; intermediate pixels independently required"))
            } finally { image.recycle() }
            return probes
        } catch (caught: Throwable) { failure = caught; throw caught }
        finally {
            if (!acquired) {
                result.whenComplete { captured, _ -> captured?.first?.recycle() }
                result.cancel(false)
            }
            try { scenario.onActivity { cleanup?.invoke() } }
            catch (cleanupFailure: Throwable) { failure?.addSuppressed(cleanupFailure) ?: throw cleanupFailure }
        }
    }

    @Test(timeout = 90_000)
    @SdkSuppress(minSdkVersion = 30)
    fun ordinaryPresentHideReversedDuringDrawRetainsCommittedPageAndWorkingControls() {
        OrdinaryMainActivityScope.checkAdmission()
        val nonce = requireNotNull(InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce"))
        require(nonce.matches(Regex("[0-9a-f]{32}")))
        val directory = File(instrumentation.targetContext.cacheDir, "ordinary-present-reversal-$nonce")
        check(directory.mkdir())
        val evidence = WindowEvidence(directory, nonce,
            "ordinaryPresentHideReversedDuringDrawRetainsCommittedPageAndWorkingControls")
        evidence.receipt.put("motionSmoothnessQualified", false)
        var failure: Throwable? = null
        try {
            persistence.runOrdinaryFullscreen { scenario ->
                val file = File(persistence.context.cacheDir, "ordinary-present-reversal.pdf")
                writePresentPdf(file) // Existing asymmetric artwork, opened by the real PDF session.
                val hash = sha256(file)
                evidence.receipt.put("sourceSha256", hash)
                scenario.onActivity { activity ->
                    assertPrivateOwners(activity)
                    val scale = readCachedAnimatorDurationScale(activity)
                    evidence.receipt.put("animatorScale", scale.toDouble())
                    assumeTrue("A mid-fade case requires existing enabled animations; never change device scale",
                        android.animation.ValueAnimator.areAnimatorsEnabled() && scale.isFinite() && scale > 0f)
                    ViewModelProvider(activity)[ReaderModel::class.java].open(Uri.fromFile(file))
                }
                settledReader(scenario, "Reversal PDF entry")
                chooseReaderView(scenario, "Present")
                settledReader(scenario, "Reversal Present entry", present = true)
                var entryProbes = emptyList<FadeProbe>()
                scenario.onActivity { activity ->
                    if (control(activity, "Home") == null)
                        entryProbes = startChromeTransition(activity, "Show reading controls")
                }
                val baseline = settledReader(scenario, "Reversal shown baseline", entryProbes, present = true)
                assertEquals(hash, baseline.document)
                val crop = Rect(baseline.pageBounds)
                check(crop.intersect(baseline.reading) && crop.intersect(baseline.decor))
                val half = minOf(48, crop.width() / 6, crop.height() / 6)
                check(half >= 16) { "Insufficient exposed document area for the two-axis ink witness" }
                crop.set(crop.centerX() - half, crop.centerY() - half,
                    crop.centerX() + half, crop.centerY() + half)
                var reference: IntArray? = null
                fun capturePage(label: String, expected: Frame, probes: List<FadeProbe>) {
                    captureWindow(scenario, evidence, label, inspect = { image, _ ->
                        val side = crop.width()
                        val pixels = IntArray(side * side)
                        image.getPixels(pixels, 0, side, crop.left - expected.decor.left,
                            crop.top - expected.decor.top, side, side)
                        val before = reference
                        if (before == null) {
                            fun level(x: Int, y: Int) = android.graphics.Color.red(pixels[y * side + x])
                            check(pixels.any { android.graphics.Color.red(it) < 80 } &&
                                pixels.any { android.graphics.Color.red(it) > 175 }) {
                                "Committed baseline must contain PDF ink and paper, not a blank/loading surface"
                            }
                            check((0 until side).any { y -> (1 until side).any { x ->
                                abs(level(x, y) - level(x - 1, y)) >= 64 } } &&
                                (1 until side).any { y -> (0 until side).any { x ->
                                    abs(level(x, y) - level(x, y - 1)) >= 64 } }) {
                                "Committed artwork must have both horizontal and vertical edges"
                            }
                            reference = pixels
                        } else assertArrayEquals("Committed document pixels changed at $label", before, pixels)
                    }) { activity ->
                        val current = checkNotNull(frame(activity, present = true) { error("$label: $it") })
                        assertFramePreserved(label, expected, current)
                        check(probes.all { it.sample(true).settled }) { "$label lost its settled show transition" }
                        check(safeControl(activity, "Home") && safeControl(activity, "Reading appearance"))
                        val chrome = mountedChrome(activity)
                        check(chrome.currentDialog == null)
                        val bars = (0 until chrome.childCount).map(chrome::getChildAt).filterIsInstance<NativeSurface>()
                        check(bars.none { it.isShown && Rect.intersects(crop, screenRect(it)) }) {
                            "Document pixel witness is covered by chrome"
                        }
                        windowInsetsEvidence(activity).put("sourceSha256", hash).put("frame", current.toString())
                            .put("documentCropOnScreen", crop.toShortString())
                    }
                }
                capturePage("before", baseline, entryProbes)

                // Sample only transformations delivered by the framework's natural draw loop.
                // No sleep chooses the reversal point, and no getTransformation/clock/scale override
                // manufactures an intermediate alpha. A missing intermediate draw cannot pass.
                val reversed = CompletableFuture<List<FadeProbe>>()
                lateinit var decor: View
                lateinit var observe: Runnable
                var removeObserver: (() -> Unit)? = null
                var blockedFrame: String? = null
                var reversalFailure: Throwable? = null
                try {
                    scenario.onActivity { activity ->
                        OrdinaryMainActivityScope.verify(activity)
                        decor = activity.window.decorView
                        val token = checkNotNull(decor.windowToken)
                        val outgoing = startChromeTransition(activity, "Hide reading controls")
                        val deadline = SystemClock.uptimeMillis() + 2_500
                        observe = object : Runnable {
                            override fun run() {
                                if (reversed.isDone) return
                                try {
                                    OrdinaryMainActivityScope.verify(activity)
                                    check(decor === activity.window.decorView && decor.windowToken === token &&
                                        decor.isAttachedToWindow && decor.hasWindowFocus())
                                    check(SystemClock.uptimeMillis() < deadline) {
                                        "No current intermediate hide draw observed; frame=$blockedFrame"
                                    }
                                    val samples = outgoing.map { it.sample(false) }
                                    check(samples.all { it.attached && it.retainedTransition && !it.targetShown && it.animated })
                                    val chrome = mountedChrome(activity)
                                    val bars = (0 until chrome.childCount).map(chrome::getChildAt)
                                        .filterIsInstance<NativeSurface>()
                                    check(bars.size == 3 && bars.all {
                                        it.animation != null && it.animation === chrome.lastVisibilityTransition(it)?.animation
                                    }) { "The current hide animation lost its actual bar attachment" }
                                    val draws = samples.map { it.lastDraw }
                                    check(draws.none { it != null && !it.running }) {
                                        "Hide ended before reversal could be witnessed: $samples; frame=$blockedFrame"
                                    }
                                    if (draws.any { it == null || it.alpha <= .05f || it.alpha >= .95f }) {
                                        decor.postOnAnimation(this)
                                        return
                                    }
                                    // Before the opposite input, independently enforce the visible document contract.
                                    val during = frame(activity, present = true) { blockedFrame = it }
                                    if (during == null) {
                                        decor.postOnAnimation(this)
                                        return
                                    }
                                    assertFramePreserved("Mid-hide document", baseline, during)
                                    evidence.receipt.put("reversalWitness", JSONArray(draws.map {
                                        checkNotNull(it)
                                        JSONObject().put("drawTimeMillis", it.timeMillis)
                                            .put("alpha", it.alpha.toDouble()).put("running", it.running)
                                    })).put("reversalUptimeMillis", SystemClock.uptimeMillis())
                                    val incoming = startChromeTransition(activity, "Show reading controls")
                                    check(outgoing.all { !it.sample(false).retainedTransition }) {
                                        "Opposite input retained the old hide transition"
                                    }
                                    reversed.complete(incoming)
                                } catch (caught: Throwable) { reversed.completeExceptionally(caught) }
                            }
                        }
                        removeObserver = { decor.removeCallbacks(observe) }
                        decor.postOnAnimation(observe)
                    }
                    val incoming = reversed.get(3_000, TimeUnit.MILLISECONDS)
                    val restored = settledReader(scenario, "Mid-hide reversed to shown", incoming, present = true)
                    assertFramePreserved("Reversed settled document", baseline, restored)
                    capturePage("reversed-shown", baseline, incoming)
                    // A visible node alone is not reachability: activate the real control and close its panel.
                    scenario.onActivity { activity ->
                        check(safeControl(activity, "Reading appearance"))
                        check(checkNotNull(control(activity, "Reading appearance")).performClick())
                    }
                    awaitActivity(scenario, "Restored Appearance control did not open its owned panel") {
                        mountedChrome(it).currentDialog?.isShowing == true
                    }
                    scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                    awaitActivity(scenario, "Appearance panel did not close") { mountedChrome(it).currentDialog == null }
                    val afterPanel = settledReader(scenario, "After reachable Appearance", present = true)
                    assertFramePreserved("After reachable Appearance", baseline, afterPanel)
                    capturePage("after-panel", baseline, incoming)
                    assertEquals("Fixture source bytes changed", hash, sha256(file))
                    evidence.receipt.put("sourceAfterSha256", hash)
                    scenario.onActivity { check(checkNotNull(control(it, "Home")).performClick()) }
                    awaitActivity(scenario, "Home control did not return to the private Home") {
                        safeControl(it, "Open") && safeControl(it, "Settings")
                    }
                } catch (caught: Throwable) { reversalFailure = caught; throw caught }
                finally {
                    reversed.cancel(false)
                    try { scenario.onActivity { removeObserver?.invoke() } }
                    catch (cleanup: Throwable) { reversalFailure?.addSuppressed(cleanup) ?: throw cleanup }
                }
            }
            check(evidence.captures.length() == 3)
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

    @Test
    @SdkSuppress(minSdkVersion = 31)
    fun renderedMaterialTintUsesCurrentSystemRolesAcrossHomeReaderAndSettings() {
        OrdinaryMainActivityScope.checkAdmission()
        val method = "renderedMaterialTintUsesCurrentSystemRolesAcrossHomeReaderAndSettings"
        val nonce = requireNotNull(InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce"))
        require(nonce.matches(Regex("[0-9a-f]{32}")))
        val directory = File(instrumentation.targetContext.cacheDir, "ordinary-material-tint-$nonce")
        check(directory.mkdir()) { "Material Tint evidence directory already exists or cannot be created" }
        val evidence = WindowEvidence(directory, nonce, method)
        val observations = JSONArray().also { evidence.receipt.put("samples", it) }
        evidence.receipt.put("materialStatus", "incomplete_or_failed")
        var failure: Throwable? = null
        try {
            persistence.runOrdinaryFullscreen { scenario -> runMaterialTint(scenario, evidence, observations) }
            check(evidence.captures.length() == 12)
            evidence.receipt.put("captureStatus", "captured")
        } catch (caught: Throwable) {
            failure = caught
            evidence.receipt.put("failure", "${caught.javaClass.name}: ${caught.message}")
            throw caught
        } finally {
            try {
                File(directory, "receipt.json").also { check(it.createNewFile()) }
                    .writeText(evidence.receipt.toString(2))
            } catch (writeFailure: Throwable) {
                failure?.addSuppressed(writeFailure) ?: throw writeFailure
            }
        }
    }

    @android.annotation.TargetApi(31)
    private fun runMaterialTint(scenario: ActivityScenario<MainActivity>, evidence: WindowEvidence,
        observations: JSONArray) {
        val example = ExampleDocuments.list(instrumentation.targetContext).single { it.name == "office-guide.odt" }
        val fixtureHash = "4f8182e98a4fbf49b87fc9b8db1026bb2bd901bd8a309634ffaffb3dde5c617c"
        assertEquals(fixtureHash, example.sha256)
        val file = File(persistence.context.cacheDir, example.name)
        check(file.createNewFile())
        instrumentation.targetContext.assets.open(example.asset).use { source ->
            file.outputStream().use { source.copyTo(it) }
        }
        assertEquals(fixtureHash, sha256(file))
        evidence.receipt.put("sourceSha256", fixtureHash)
        val role = if (Build.VERSION.SDK_INT >= 34) android.R.color.system_primary_light else android.R.color.system_accent1_600
        val static = NativeColorScheme.fallback(false).primary
        val paper = ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, ImageTreatment.KEEP, 100, paper = false, tint = false)
        val untinted = AppAppearance(AppTheme.LIGHT, paper = true, tint = false)
        var deadline = SystemClock.uptimeMillis() + 40_000
        lateinit var model: ReaderModel
        var platform: Int? = null
        var platformAfter: Int? = null
        val sampledPlatformRoles = mutableListOf<Int?>()
        var settleColorMs = 0L
        var readerEpoch = Long.MIN_VALUE
        var readerPose: Frame? = null
        val crops = mutableMapOf<String, Rect>()
        val staticMismatches = mutableListOf<String>()
        val platformMismatches = mutableListOf<String>()
        val aliased = mutableSetOf<String>()

        fun observeRole(activity: MainActivity): Int? = try {
            activity.resources.getColor(role, activity.theme)
        } catch (_: Resources.NotFoundException) { null }

        fun waitFor(label: String, lastBlocked: (() -> String)? = null, ready: (MainActivity) -> Boolean) {
            while (SystemClock.uptimeMillis() < deadline) {
                var done = false
                scenario.onActivity { activity ->
                    OrdinaryMainActivityScope.verify(activity)
                    assertSame(model, ViewModelProvider(activity)[ReaderModel::class.java])
                    assertNull(model.error)
                    done = ready(activity)
                }
                if (done) return
                SystemClock.sleep(30)
            }
            val reason = lastBlocked?.invoke()?.let { " ($it)" }.orEmpty()
            fail("Material Tint deadline waiting for $label$reason")
        }

        fun click(label: String) {
            waitFor(label) { materialTintControl(it, label) != null }
            scenario.onActivity {
                val button = requireNotNull(materialTintControl(it, label)) { "Owned $label is no longer reachable" }
                assertTrue(button.performClick())
            }
        }

        fun row(activity: MainActivity, label: String): NativeToggleRow? {
            if (materialTintControl(activity, "Back") == null) return null
            return nativeTestViews(activity.window.decorView).filterIsInstance<NativeToggleRow>().singleOrNull { row ->
                row.isShown && row.isEnabled && nativeTestViews(row).any { it.contentDescription == label }
            }
        }

        fun checked(row: NativeToggleRow): Boolean {
            val node = requireNotNull(row.createAccessibilityNodeInfo()) {
                "The revealed Settings switch must expose its accessibility node"
            }
            return try { assertTrue(node.isCheckable); node.isChecked }
            finally { @Suppress("DEPRECATION") node.recycle() }
        }

        fun reveal(label: String, expected: Boolean): NativeToggleRow {
            var result: NativeToggleRow? = null
            waitFor(label) { activity ->
                val candidate = row(activity, label) ?: return@waitFor false
                if (nativeTestBounds(candidate)?.let { it.width() == candidate.width.toFloat() &&
                        it.height() == candidate.height.toFloat() } != true) {
                    candidate.requestRectangleOnScreen(Rect(0, 0, candidate.width, candidate.height), true)
                    return@waitFor false
                }
                (checked(candidate) == expected).also { if (it) result = candidate }
            }
            return requireNotNull(result)
        }

        fun toggleTint(tint: Boolean) {
            val previous = reveal("App tint", !tint)
            scenario.onActivity { activity ->
                assertSame(previous, row(activity, "App tint"))
                assertEquals(!tint, checked(previous))
                assertTrue(previous.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            }
            waitFor("App Tint=$tint") { model.appAppearance == untinted.copy(tint = tint) }
        }

        fun capture(surface: String, tint: Boolean) {
            val expectedAppearance = untinted.copy(tint = tint)
            val phase = "$surface-tint-${if (tint) "on" else "off"}"
            val phasePaperRow = if (surface == "settings") reveal("App paper", true) else null
            var lastBlocked = "No capture admission observation"
            fun sample(activity: MainActivity, blocked: (String) -> Unit = {}): MaterialTintSample? {
                fun reject(reason: String): MaterialTintSample? { blocked(reason); return null }
                if (model.appAppearance != expectedAppearance) return reject("App appearance differs")
                if (model.appearanceForControls != paper) return reject("Document control appearance differs")
                if (!activity.window.decorView.hasWindowFocus()) return reject("Capture window lacks focus")
                if (activity.window.decorView.isLayoutRequested) return reject("Capture window is requesting layout")
                val owner = if (surface == "settings") {
                    row(activity, "App paper")?.takeIf { it === phasePaperRow && checked(it) }
                } else null
                return materialTintSample(activity, surface, owner, blocked)
            }
            var bounds: Rect? = null
            var sampleOwner: View? = null
            var settingsBack: MaterialTintSample? = null
            var platformAtSample: Int? = null
            fun recordBlock(reason: String) { lastBlocked = reason }
            waitFor(phase, { lastBlocked }) { activity ->
                val found = sample(activity, ::recordBlock) ?: return@waitFor false
                if (surface == "settings") {
                    settingsBack = materialTintSample(activity, "settingsBack", null, ::recordBlock)
                    if (settingsBack == null || NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND) == null)
                        return@waitFor false
                }
                if (surface == "reader") {
                    if (NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND) == null) {
                        recordBlock("App foreground grain shader is pending")
                        return@waitFor false
                    }
                    if (model.documentId != readerEpoch) {
                        recordBlock("Reader epoch changed")
                        return@waitFor false
                    }
                    val current = frame(activity, present = true, blocked = ::recordBlock) ?: return@waitFor false
                    if (current != readerPose) {
                        val expected = requireNotNull(readerPose)
                        recordBlock("Admitted reader frame changed " + listOfNotNull(
                            "page".takeIf { current.page != expected.page || current.fraction != expected.fraction },
                            "viewport".takeIf { current.viewport != expected.viewport || current.displayedPose != expected.displayedPose },
                            "geometry".takeIf { current.geometry != expected.geometry || current.pageBounds != expected.pageBounds },
                            "checkpoint".takeIf { current.checkpoint != expected.checkpoint },
                            "window".takeIf { current.area != expected.area || current.reading != expected.reading ||
                                current.decor != expected.decor || current.bars != expected.bars },
                            "document".takeIf { current.document != expected.document },
                        ).joinToString())
                        return@waitFor false
                    }
                }
                bounds = found.bounds
                sampleOwner = found.owner
                platformAtSample = observeRole(activity)
                true
            }
            // Allow the pinned color transition at the actual, read-only animation scale.
            // PixelCopy below still has to prove the endpoint in the committing window.
            check(SystemClock.uptimeMillis() + settleColorMs + 2_500 < deadline)
            SystemClock.sleep(settleColorMs)
            val region = requireNotNull(bounds)
            crops.putIfAbsent(surface, Rect(region))?.let {
                assertEquals("$surface paired crop changed", it, region)
            }
            captureWindow(scenario, evidence, phase, inspect = { bitmap, window ->
                val crop = Rect(region).apply { offset(-window.left, -window.top) }
                check(Rect(0, 0, bitmap.width, bitmap.height).contains(crop))
                val pixels = IntArray(crop.width() * crop.height())
                bitmap.getPixels(pixels, 0, crop.width(), crop.left, crop.top, crop.width(), crop.height())
                val expectedStatic = materialTintColorRange(static)
                val expectedPlatform = platform?.let(::materialTintColorRange)
                settingsBack?.let { back ->
                    val shaft = Rect(back.bounds).apply { offset(-window.left, -window.top) }
                    check(Rect(0, 0, bitmap.width, bitmap.height).contains(shaft))
                    val glyph = IntArray(shaft.width() * shaft.height())
                    bitmap.getPixels(glyph, 0, shaft.width(), shaft.left, shaft.top, shaft.width(), shaft.height())
                    if (!hasGlyphGrain(glyph)) staticMismatches += "$phase:flat-back-glyph"
                    if (!tint && !glyph.all(expectedStatic::contains)) staticMismatches += "$phase:back-ink"
                    if (tint && expectedPlatform != null && !glyph.all(expectedPlatform::contains))
                        platformMismatches += "$phase:back-ink"
                    evidence.receipt.put("$phase-back-glyph", JSONObject()
                        .put("sampleInWindow", back.bounds.toShortString()).put("pixels", glyph.size)
                        .put("distinctGlyphColors", glyph.toSet().size))
                }
                if (surface == "reader" && !hasGlyphGrain(pixels)) staticMismatches += "$phase:flat-glyph"
                val staticMatches = pixels.count(expectedStatic::contains)
                val platformMatches = expectedPlatform?.let { range -> pixels.count(range::contains) }
                val isAlias = expectedPlatform != null && expectedPlatform.overlaps(expectedStatic)
                if (isAlias) aliased += surface
                if (!tint && staticMatches != pixels.size) staticMismatches += phase
                if (tint && platformMatches != null && platformMatches != pixels.size) platformMismatches += phase
                observations.put(JSONObject().put("phase", phase).put("sampleInWindow", region.toShortString())
                    .put("pixels", pixels.size).put("staticMatches", staticMatches)
                    .put("platformMatches", platformMatches ?: JSONObject.NULL).put("roleAlias", isAlias)
                    .put("observedColors", JSONArray(pixels.distinct().take(24).map { it.toUInt().toString(16) })))
            }) { activity ->
                val current = checkNotNull(sample(activity)) { "$phase sample owner became unavailable" }
                assertSame("$phase sample view changed", sampleOwner, current.owner)
                assertEquals("$phase sample geometry changed", region, current.bounds)
                settingsBack?.let { before ->
                    val now = requireNotNull(materialTintSample(activity, "settingsBack", null) {})
                    assertSame("$phase Back owner changed", before.owner, now.owner)
                    assertEquals("$phase Back glyph moved", before.bounds, now.bounds)
                }
                if (surface == "reader") {
                    assertEquals(readerEpoch, model.documentId)
                    assertEquals(readerPose, frame(activity, present = true) {})
                }
                JSONObject().put("appTint", tint).put("sampleInWindow", region.toShortString())
                    .put("documentGeneration", if (surface == "reader") readerEpoch else JSONObject.NULL)
            }
            sampledPlatformRoles += platformAtSample
            scenario.onActivity { sampledPlatformRoles += observeRole(it) }
        }

        fun openReader() {
            var previous = Long.MIN_VALUE
            scenario.onActivity {
                previous = model.documentId
                model.open(Uri.fromFile(file), mimeHint = example.mime)
            }
            waitFor("current ODT ready") { model.documentId != previous && !model.loading &&
                model.readerVisible && model.documentHash == fixtureHash && model.canPresent }
            var oldestAllowedDraw = Long.MIN_VALUE
            scenario.onActivity { activity ->
                readerEpoch = model.documentId
                oldestAllowedDraw = activity.window.decorView.drawingTime
                model.setHorizontalPages(true, readerEpoch)
            }
            var current: Frame? = null
            var lastDraw = oldestAllowedDraw
            var lastBlocked = "No reader frame observation"
            waitFor("current ODT Present frame", { lastBlocked }) { activity ->
                val decor = activity.window.decorView
                val next = frame(activity, present = true) { lastBlocked = it }
                val draw = decor.drawingTime
                decor.postInvalidateOnAnimation()
                if (next == null) {
                    current = null
                    return@waitFor false
                }
                if (draw <= lastDraw) {
                    lastBlocked = "Waiting for a distinct reader draw"
                    return@waitFor false
                }
                lastDraw = draw
                val stable = current == next
                current = next
                if (!stable) lastBlocked = "Waiting for two equal Present frames"
                stable
            }
            val pose = requireNotNull(current)
            assertEquals(readerEpoch, pose.checkpoint.identity)
            readerPose?.let { before ->
                // An intentional fresh admission changes the checkpoint owner and revision.
                val comparable = pose.copy(checkpoint = pose.checkpoint.copy(
                    identity = before.checkpoint.identity, revision = before.checkpoint.revision))
                assertFramePreserved("App Tint switched", before, comparable)
            }
            readerPose = pose
        }

        var primaryFailure: Throwable? = null
        try {
            scenario.onActivity { activity ->
                assertPrivateOwners(activity)
                model = ViewModelProvider(activity)[ReaderModel::class.java]
                platform = observeRole(activity)
                val scale = readCachedAnimatorDurationScale(activity)
                check(scale.isFinite() && scale >= 0f)
                val duration = ceil(ColorTransition.DURATION_NANOS / 1_000_000.0 * scale)
                check(duration + 50 < deadline - SystemClock.uptimeMillis()) {
                    "The current animator scale cannot settle within the Material Tint deadline"
                }
                settleColorMs = duration.toLong() + 50L
            }
            evidence.receipt.put("sdk", Build.VERSION.SDK_INT).put("platformRoleId", role)
                .put("platformArgb", platform ?: JSONObject.NULL).put("staticArgb", static)
                .put("colorSettleMs", settleColorMs)
            waitFor("private appearance hydration") { model.compoundSettingsReady && !model.readerVisible && !model.loading }
            scenario.onActivity {
                model.updateAppAppearance(untinted)
                model.setAppearance(paper)
            }
            capture("home", false)
            click("Settings")
            capture("settings", false)
            toggleTint(true)
            capture("settings", true)
            click("Back")
            capture("home", true)
            openReader()
            capture("reader", true)
            click("Home")
            click("Settings")
            toggleTint(false)
            click("Back")
            waitFor("Home after Settings") { !model.readerVisible && materialTintControl(it, "Settings") != null }
            openReader()
            capture("reader", false)

            // Keep the original Material sequence and give the added paper transitions their own bound.
            deadline = SystemClock.uptimeMillis() + 30_000
            val glyphPhases = JSONArray().also { evidence.receipt.put("readerGlyphPaper", it) }
            val fixedPose = requireNotNull(readerPose)
            var glyphOwner: View? = null
            var fixedRegions: Triple<Rect, Rect, Rect>? = null
            for (theme in listOf(AppTheme.LIGHT, AppTheme.DARK)) {
                val expectedApp = untinted.copy(theme = theme)
                val dark = theme == AppTheme.DARK
                val roleRange = materialTintColorRange(NativeColorScheme.fallback(dark).primary,
                    grainAlpha = if (dark) 9 else 4)
                var reference: ReaderGlyphPixels? = null
                scenario.onActivity { model.updateAppAppearance(expectedApp) }
                for ((name, enabled) in listOf("off" to false, "on" to true, "off-again" to false)) {
                    val phase = "reader-${theme.name.lowercase()}-paper-$name"
                    val settings = paper.copy(paper = enabled)
                    val base = DocumentColors.palette(settings).background
                    scenario.onActivity { model.setAppearance(settings, readerEpoch) }
                    var sample: ReaderGlyphWindow? = null
                    fun ready(activity: MainActivity): ReaderGlyphWindow? {
                        if (model.documentId != readerEpoch || model.appAppearance != expectedApp ||
                            model.effectiveSettings != settings ||
                            NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND) == null) return null
                        if (frame(activity, present = true) {} != fixedPose) return null
                        return readerGlyphWindow(activity, model, fixedPose, expectedApp)
                    }
                    waitFor(phase) { activity ->
                        sample = ready(activity)
                        sample != null
                    }
                    val measured = requireNotNull(sample)
                    val regions = Triple(measured.icon.bounds, measured.dock, measured.paper)
                    if (glyphOwner == null) {
                        glyphOwner = measured.icon.owner
                        fixedRegions = regions
                    } else {
                        assertSame("$phase changed the retained icon owner", glyphOwner, measured.icon.owner)
                        assertEquals("$phase moved the fixed-pose crops", fixedRegions, regions)
                    }
                    // Settle the app-role transition once per theme. Paper never retargets the glyph tint.
                    if (reference == null) {
                        check(SystemClock.uptimeMillis() + settleColorMs + 2_500 < deadline)
                        SystemClock.sleep(settleColorMs)
                    }
                    lateinit var result: ReaderGlyphPixels
                    captureWindow(scenario, evidence, phase, inspect = { bitmap, window ->
                        fun read(rect: Rect): IntArray {
                            val crop = Rect(rect).apply { offset(-window.left, -window.top) }
                            check(Rect(0, 0, bitmap.width, bitmap.height).contains(crop))
                            return IntArray(crop.width() * crop.height()).also {
                                bitmap.getPixels(it, 0, crop.width(), crop.left, crop.top, crop.width(), crop.height())
                            }
                        }
                        result = ReaderGlyphPixels(read(measured.icon.bounds), read(measured.dock), read(measured.paper))
                    }) { activity ->
                        val current = requireNotNull(ready(activity)) { "$phase changed at committed capture" }
                        assertEquals("$phase changed icon, page bitmap or crop ownership", measured, current)
                        JSONObject().put("appTheme", theme.name).put("documentPaper", enabled)
                            .put("documentGeneration", readerEpoch).put("glyphInWindow", measured.icon.bounds.toShortString())
                            .put("dockInWindow", measured.dock.toShortString()).put("paperInWindow", measured.paper.toShortString())
                    }
                    val ink = result.glyph.toSet()
                    val backing = result.dock.toSet()
                    val contrast = ink.minOf { glyph -> backing.minOf { DocumentColors.contrast(glyph, it) } }
                    val paperLevels = result.paper.map { it ushr 16 and 255 }.toSet()
                    glyphPhases.put(JSONObject().put("phase", phase).put("glyphPixels", result.glyph.size)
                        .put("distinctGlyphColors", ink.size).put("minimumContrast", contrast)
                        .put("paperBase", base).put("distinctPaperLevels", paperLevels.size))
                    assertTrue("$phase lacks opaque Material-role glyph grain",
                        hasGlyphGrain(result.glyph) && result.glyph.all(roleRange::contains))
                    assertTrue("$phase glyph contrast is below 3:1 over the opaque dock",
                        backing.all { it ushr 24 == 255 } && contrast >= 3.0)
                    if (enabled) {
                        val center = base ushr 16 and 255
                        // PaperTexture adds signed offsets up to roughness/10 before clipping.
                        // Allow two channel levels for window-copy filtering, as with the existing paper oracle.
                        val tolerance = settings.paperRoughness / 10 + 2
                        assertTrue("$phase must show the actual textured document paper",
                            result.paper.all { nearPaper(it, base, tolerance) } &&
                                paperLevels.size >= 4 && paperLevels.min() < center - 1 && paperLevels.max() > center + 1)
                    } else assertTrue("$phase must show flat document paper", result.paper.all { nearPaper(it, base, 1) })
                    val before = reference
                    if (before == null) reference = result else {
                        assertArrayEquals("$phase changed dock backing", before.dock, result.dock)
                        assertArrayEquals("$phase changed the app-owned glyph texture", before.glyph, result.glyph)
                        if (!enabled) assertArrayEquals("$phase failed to restore prior page paper", before.paper, result.paper)
                    }
                }
            }
            scenario.onActivity { model.updateAppAppearance(untinted) }
            click("Home")
            waitFor("restored Home") { !model.readerVisible && materialTintControl(it, "Settings") != null }
            scenario.onActivity { platformAfter = observeRole(it) }
            val verdict = when {
                staticMismatches.isNotEmpty() -> "failed_role_pixels"
                platform == null || platformAfter == null || sampledPlatformRoles.any { it == null } ->
                    "inconclusive_system_roles_unavailable"
                platform != platformAfter || sampledPlatformRoles.any { it != platform } ->
                    "inconclusive_system_roles_changed"
                platformMismatches.isNotEmpty() -> "failed_role_pixels"
                aliased.isNotEmpty() -> "inconclusive_role_alias"
                else -> "qualified_current_system_palette"
            }
            evidence.receipt.put("platformArgbAfter", platformAfter ?: JSONObject.NULL)
                .put("sampledPlatformArgb", JSONArray(sampledPlatformRoles.map { it ?: JSONObject.NULL }))
                .put("materialStatus", verdict).put("aliasedSurfaces", JSONArray(aliased.toList()))
                .put("staticMismatchedPhases", JSONArray(staticMismatches))
                .put("platformMismatchedPhases", JSONArray(platformMismatches))
            assertNotEquals("Wrong rendered role pixels, static=$staticMismatches platform=$platformMismatches",
                "failed_role_pixels", verdict)
        } catch (caught: Throwable) {
            primaryFailure = caught
            throw caught
        } finally {
            try {
                val preserved = sha256(file) == fixtureHash
                evidence.receipt.put("fixtureBytesPreserved", preserved)
                assertTrue("Private ODT source bytes changed", preserved)
            } catch (cleanup: Throwable) {
                primaryFailure?.addSuppressed(cleanup) ?: throw cleanup
            }
        }
    }

    @android.annotation.TargetApi(30)
    private fun materialTintControl(activity: MainActivity, label: String, state: String? = null,
        blocked: (String) -> Unit = {}): NativeMaterialButtonView? {
        fun reject(reason: String): NativeMaterialButtonView? { blocked(reason); return null }
        val decor = activity.window.decorView
        if (!decor.hasWindowFocus()) return reject("Control window lacks focus")
        val windowToken = decor.windowToken ?: return reject("Control window token unavailable")
        val insets = ViewCompat.getRootWindowInsets(decor)?.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            ?: return reject("Control window insets unavailable")
        val safe = screenRect(decor).apply {
            left += insets.left
            top += insets.top
            right -= insets.right
            bottom -= insets.bottom
        }
        val minimumTarget = 48f * activity.resources.displayMetrics.density - 1f
        val candidates = nativeTestViews(decor).filterIsInstance<NativeMaterialButtonView>()
            .filter { it.contentDescription == label }.toList()
        var lastRejection = "No matching $label control"
        val matches = candidates.filter { button ->
            fun skip(reason: String): Boolean { lastRejection = reason; return false }
            if (!button.isAttachedToWindow || button.windowToken !== windowToken || !button.isShown)
                return@filter skip("Control hidden or outside the owned window")
            if (!button.isEnabled || !button.isClickable || button.isLayoutRequested)
                return@filter skip("Control disabled, nonclickable or requesting layout")
            if (button.width < minimumTarget || button.height < minimumTarget || !safe.contains(screenRect(button)))
                return@filter skip("Control target too small or outside safe insets")
            val visible = Rect()
            if (!button.getLocalVisibleRect(visible)) return@filter skip("Control has no visible rectangle")
            visible.offset(-button.scrollX, -button.scrollY)
            if (visible != Rect(0, 0, button.width, button.height))
                return@filter skip("Control clipped by an ancestor")
            val node = button.createAccessibilityNodeInfo() ?: return@filter skip("Control has no accessibility node")
            try {
                if (!node.isVisibleToUser || !node.isEnabled || !node.isClickable ||
                    node.contentDescription?.toString() != label) return@filter skip("Control accessibility role is not actionable")
                if (state != null && (!node.isSelected || node.stateDescription?.toString() != state))
                    return@filter skip("Control accessibility selected state differs")
                true
            } finally {
                @Suppress("DEPRECATION") node.recycle()
            }
        }
        return when (matches.size) {
            1 -> matches.single()
            0 -> reject(lastRejection)
            else -> reject("More than one admitted $label control")
        }
    }

    private data class MaterialTintSample(val owner: View, val bounds: Rect)

    private data class ReaderGlyphPixels(val glyph: IntArray, val dock: IntArray, val paper: IntArray)
    private data class ReaderGlyphWindow(val icon: MaterialTintSample, val dockOwner: NativeSurface, val dock: Rect,
        val row: View, val bitmap: Bitmap, val paper: Rect)

    private fun readerGlyphWindow(activity: MainActivity, model: ReaderModel, pose: Frame,
        appearance: AppAppearance): ReaderGlyphWindow? {
        val sample = materialTintSample(activity, "reader", null) {} ?: return null
        val dock = readerChromeBar(mountedChrome(activity), Gravity.BOTTOM) as NativeSurface
        if (dock.paintedFillColor != NativeReaderTheme.palette(activity, appearance).raised) return null
        val icon = sample.owner
        val dp = icon.context::readerDp
        val at = IntArray(2).also(icon::getLocationInWindow)
        val center = at[0] + icon.width / 2
        // This strip is above the centered 24dp icon and clear of the rounded dock edge.
        val backing = Rect(center - dp(6), at[1] + dp(5), center + dp(6), at[1] + dp(9))
        val exposedDock = nativeTestBounds(dock)?.apply { inset(dp(16).toFloat(), 0f) } ?: return null
        if (!nativeTestBounds(icon).containsRect(backing) || !exposedDock.containsRect(backing)) return null

        val pages = readingArea(activity) ?: return null
        val row = pages.layoutManager?.findViewByPosition(pose.page) ?: return null
        val bitmap = pages.displayedPageBitmap(pose.page) ?: return null
        if (bitmap !== model.bitmap || bitmap.isRecycled || pose.page != 0 || pose.geometry.rotation != 0) return null
        row.getLocationInWindow(at)
        val geometry = pose.geometry
        // The pinned ODT TextSession has a 32/640 left text inset. Sample inside its blank margin.
        val a = geometry.itemAt(10f / 640, geometry.fullHeight * .35f)
        val b = geometry.itemAt(25f / 640, geometry.fullHeight * .65f)
        val paper = Rect(at[0] + ceil(a.x).toInt(), at[1] + ceil(a.y).toInt(),
            at[0] + b.x.toInt(), at[1] + b.y.toInt())
        val visible = nativeTestBounds(row) ?: return null
        if (!paper.intersect(ceil(visible.left).toInt(), ceil(visible.top).toInt(),
                visible.right.toInt(), visible.bottom.toInt()) || paper.width() < 4 || paper.height() < 24) return null
        paper.set(paper.left, paper.centerY() - 12, paper.right, paper.centerY() + 12)
        val header = readerChromeBar(mountedChrome(activity), Gravity.TOP)
        if (!nativeTestBounds(pages).containsRect(paper) ||
            nativeTestBounds(header)?.let { RectF.intersects(it, RectF(paper)) } != false ||
            RectF.intersects(requireNotNull(nativeTestBounds(dock)), RectF(paper))) return null
        return ReaderGlyphWindow(sample, dock, backing, row, bitmap, paper)
    }

    private fun RectF?.containsRect(rect: Rect): Boolean =
        this != null && !rect.isEmpty && contains(rect.left.toFloat(), rect.top.toFloat(), rect.right.toFloat(), rect.bottom.toFloat())

    private fun materialTintSample(activity: MainActivity, surface: String, paperRow: NativeToggleRow?,
        blocked: (String) -> Unit): MaterialTintSample? {
        fun reject(reason: String): MaterialTintSample? { blocked(reason); return null }
        val root = activity.window.decorView
        val density = activity.resources.displayMetrics.density
        val dp: (Int) -> Int = { (it * density).roundToInt() }
        val owner: View
        val local: Rect
        when (surface) {
            "home" -> {
                if (materialTintControl(activity, "Settings", blocked = blocked) == null) return null
                owner = nativeTestViews(root).filterIsInstance<NativeTabBar>().singleOrNull {
                    it.isShown && it.selectedId == "recents"
                }?.choiceView("recents")?.takeIf { it.isSelected } ?: return reject("Selected Recents tab unavailable")
                val halfSpan = dp(8)
                local = Rect(owner.width / 2 - halfSpan, owner.height - dp(2) + 1,
                    owner.width / 2 + halfSpan, owner.height)
            }
            "settings" -> {
                owner = paperRow?.let { row -> nativeTestViews(row).filterIsInstance<NativeMaterialSwitchView>()
                    .singleOrNull { it.isShown && it.isEnabled } } ?: return reject("App paper switch unavailable")
                if (owner.width < dp(52) || owner.height < dp(32)) return reject("App paper switch crop too small")
                val rtl = owner.layoutDirection == View.LAYOUT_DIRECTION_RTL
                val x = ((owner.width - dp(52)) / 2f).roundToInt()
                val y = ((owner.height - dp(32)) / 2f).roundToInt()
                local = Rect(x + dp(if (rtl) 34 else 12), y + dp(14),
                    x + dp(if (rtl) 40 else 18), y + dp(18))
            }
            "settingsBack" -> {
                owner = materialTintControl(activity, "Back", blocked = blocked) ?: return null
                val side = dp(23)
                val x = ((owner.width - side) / 2f).roundToInt()
                val y = ((owner.height - side) / 2f).roundToInt()
                // ic_reader_back's opaque shaft spans y=11..13 in its 24-unit viewport.
                // x=9..15 stays on the shaft in either layout direction.
                local = Rect(x + ceil(side * 9 / 24.0).toInt(), y + ceil(side * 11 / 24.0).toInt(),
                    x + side * 15 / 24, y + side * 13 / 24)
            }
            "reader" -> {
                owner = materialTintControl(activity, "View and zoom", state = "Present", blocked = blocked) ?: return null
                if (!owner.isSelected) return reject("View and zoom host is not selected")
                val side = dp(24)
                if (owner.width < side || owner.height < side) return reject("View and zoom icon crop too small")
                val x = ((owner.width - side) / 2f).roundToInt()
                val y = ((owner.height - side) / 2f).roundToInt()
                local = Rect(x + ceil(side * 3 / 24.0).toInt(), y + ceil(side * 8 / 24.0).toInt(),
                    x + side * 5 / 24, y + side * 16 / 24)
            }
            else -> error("Unknown Material sample surface $surface")
        }
        val visible = Rect()
        if (!owner.isAttachedToWindow || !owner.isShown || !owner.isEnabled || owner.isPressed ||
            (owner.animation?.hasEnded() == false) || owner.isLayoutRequested ||
            local.isEmpty || !owner.getLocalVisibleRect(visible)) return reject("Sample owner or crop is not ready")
        visible.offset(-owner.scrollX, -owner.scrollY)
        if (!visible.contains(local)) return reject("Sample crop is not fully exposed")
        val location = IntArray(2).also(owner::getLocationInWindow)
        return MaterialTintSample(owner, local.apply { offset(location[0], location[1]) })
    }

    private data class MaterialTintColorRange(val channels: List<IntRange>) {
        fun contains(color: Int): Boolean = color ushr 24 == 255 &&
            channels.indices.all { channel -> ((color ushr (channel * 8)) and 255) in channels[channel] }

        fun overlaps(other: MaterialTintColorRange): Boolean = channels.indices.all {
            channels[it].first <= other.channels[it].last && other.channels[it].first <= channels[it].last
        }
    }

    private fun nearPaper(pixel: Int, base: Int, tolerance: Int): Boolean =
        pixel ushr 24 == 255 && (0..16 step 8).all { shift ->
            abs((pixel ushr shift and 255) - (base ushr shift and 255)) <= tolerance
        }

    private fun hasGlyphGrain(pixels: IntArray): Boolean {
        if (pixels.toSet().size < 3) return false
        // A single channel rounding level on its own cannot serve as a texture witness.
        return (0..16 step 8).any { shift ->
            val levels = pixels.map { it ushr shift and 255 }
            levels.max() - levels.min() >= 2
        }
    }

    private fun materialTintColorRange(color: Int, grainAlpha: Int = 4): MaterialTintColorRange {
        check(color ushr 24 == 255)
        // Pinned Light/Dark foreground settings have paint alpha 51/128. The shader peaks at 17.
        return MaterialTintColorRange(List(3) { index ->
            val channel = (color ushr (index * 8)) and 255
            val base = channel * (255 - grainAlpha)
            (base / 255)..((base + 255 * grainAlpha + 254) / 255)
        })
    }

    private fun runGeometry(evidence: WindowEvidence?) {
        persistence.runOrdinaryFullscreen { scenario ->
            val file = File(persistence.context.cacheDir, "ordinary-fullscreen.pdf")
            val topInk = listOf(
                EdgeInk("top-left", RectF(0f, 0f, 300f, 120f), 0xffb04723.toInt()),
                EdgeInk("top-right", RectF(300f, 0f, 600f, 120f), 0xff167c60.toInt()),
            )
            writePresentPdf(file, topInk)
            val sourceHash = sha256(file)
            evidence?.receipt?.put("sourceSha256", sourceHash)
            lateinit var readerOwner: ReaderModel
            lateinit var editorOwner: MarkdownEditModel
            scenario.onActivity {
                readerOwner = ViewModelProvider(it)[ReaderModel::class.java]
                editorOwner = ViewModelProvider(it)[MarkdownEditModel::class.java]
                assertPrivateOwners(it)
            }
            lateinit var baseline: Pair<WindowInsetsCompat, Int>
            awaitActivity(scenario, "Home must expose an actual status bar and safe Open/Settings controls") { activity ->
                val insets = ViewCompat.getRootWindowInsets(activity.window.decorView)
                val status = WindowInsetsCompat.Type.statusBars()
                val ready = !readerOwner.readerVisible && insets != null && insets.isVisible(status) &&
                    insets.getInsets(status) != Insets.NONE && safeControl(activity, "Open") && safeControl(activity, "Settings")
                if (ready) baseline = requireNotNull(insets) to activity.window.attributes.layoutInDisplayCutoutMode
                ready
            }
            val (baselineInsets, baselineCutoutMode) = baseline
            val homeStatusTop = baselineInsets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            scenario.onActivity {
                readerOwner.setAppearance(ThemeSettings(ReadingMode.ORIGINAL))
                readerOwner.open(Uri.fromFile(file))
            }
            assertFullscreen(scenario, "entry")
            val entered = settledReader(scenario, "entry", normalControlsShown = true)
            evidence?.let { captureReader(scenario, it, "reader-shown", entered, emptyList(), true, sourceHash) }

            // Owned semantic actions exercise the actual Chrome route; no global accessibility or pointer injection.
            for ((label, shown) in listOf("Hide reading controls" to false, "Show reading controls" to true)) {
                lateinit var probes: List<FadeProbe>
                scenario.onActivity { activity ->
                    probes = startChromeTransition(activity, label)
                }
                val changed = settledReader(scenario, label, probes, shown, normalControlsShown = shown)
                assertControlTransition(entered, changed)
                if (shown) {
                    assertFramePreserved("Shown/hidden/shown round trip", entered, changed)
                } else if (checkNotNull(entered.normalObstructions) == changed.normalObstructions && changed.reading.height() > 1) {
                    assertTrue("Hiding chrome must expand the Normal reading interval at unchanged obstructions",
                        changed.reading.height() > entered.reading.height())
                }
                assertFullscreen(scenario, label)
                if (shown) {
                    scenario.onActivity { activity ->
                        assertTrue("The restored Home control stays fully visible", safeControl(activity, "Home"))
                        val home = screenRect(requireNotNull(control(activity, "Home")))
                        assertTrue("The restored Home control clears the cutout",
                            home.top >= changed.decor.top + requireNotNull(changed.normalObstructions).cutoutTop)
                    }
                    evidence?.let { captureReader(scenario, it, "reader-shown-again", changed, probes, true, sourceHash) }
                } else {
                    captureReader(scenario, evidence, "reader-hidden", changed, probes, false, sourceHash, homeStatusTop, topInk)
                }
            }

            scenario.recreate()
            scenario.onActivity {
                assertPrivateOwners(it)
                assertSame(readerOwner, ViewModelProvider(it)[ReaderModel::class.java])
                assertSame(editorOwner, ViewModelProvider(it)[MarkdownEditModel::class.java])
            }
            assertFullscreen(scenario, "recreation before settled frame")
            val recreated = settledReader(scenario, "recreation", normalControlsShown = true)
            assertFramePreserved("Recreation", entered, recreated)
            assertFullscreen(scenario, "recreation after settled frame")

            awaitActivity(scenario, "Home control is not reachable") { safeControl(it, "Home") }
            scenario.onActivity { assertTrue(checkNotNull(control(it, "Home")).performClick()) }
            fun homeRestored(activity: MainActivity): Boolean {
                val insets = ViewCompat.getRootWindowInsets(activity.window.decorView)
                return !readerOwner.readerVisible && insets != null && barTypes.all { type ->
                    insets.isVisible(type) == baselineInsets.isVisible(type) && insets.getInsets(type) == baselineInsets.getInsets(type)
                } && activity.window.attributes.layoutInDisplayCutoutMode == baselineCutoutMode &&
                    safeControl(activity, "Open") && safeControl(activity, "Settings")
            }
            awaitActivity(scenario, "Home did not restore delivered bar insets/visibility and safe controls", predicate = ::homeRestored)
            evidence?.let {
                captureWindow(scenario, it, "home-restored") { activity ->
                    check(homeRestored(activity)) { "Home state changed around PixelCopy" }
                    windowInsetsEvidence(activity)
                        .put("openBoundsOnScreen", screenRect(checkNotNull(control(activity, "Open"))).toShortString())
                        .put("settingsBoundsOnScreen", screenRect(checkNotNull(control(activity, "Settings"))).toShortString())
                }
            }
            assertEquals("Fixture source bytes changed", sourceHash, sha256(file))
            evidence?.receipt?.put("sourceAfterSha256", sourceHash)
            instrumentation.sendStatus(0, Bundle().apply {
                putString("ordinaryFullscreen.geometry", "entry/controls/recreation/home PASS; delivered window state, not SystemUI pixels")
                putString("ordinaryFullscreen.sourceSha256", sourceHash)
                putString("ordinaryFullscreen.frame", entered.toString())
            })
            // Leave the admitted Activity alive at Home for history bookkeeping and exact-task cleanup.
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

/** Pure pixel oracle; the two captured endpoints supply colors, never animation metadata. */
internal data class MotionPixelBlend(val samples: Int, val alpha: Double, val rms: Double)

internal fun qualifyMotionBlend(shown: IntArray, hidden: IntArray, middle: IntArray, width: Int): MotionPixelBlend {
    require(width > 0 && shown.isNotEmpty() && shown.size % width == 0 &&
        shown.size == hidden.size && shown.size == middle.size)
    val eligible = shown.indices.filter { i ->
        shown[i] ushr 24 == 255 && hidden[i] ushr 24 == 255 &&
            (0..16 step 8).any { shift -> abs((shown[i] ushr shift and 255) - (hidden[i] ushr shift and 255)) >= 64 }
    }
    check(eligible.size >= 64 && eligible.map { (it % width) * 4 / width }.distinct().size >= 2) {
        "Insufficient spatially separated endpoint contrast for an actual fade image"
    }
    var numerator = 0.0
    var denominator = 0.0
    for (i in eligible) {
        check(middle[i] ushr 24 == 255)
        for (shift in 0..16 step 8) {
            val low = (hidden[i] ushr shift and 255).toDouble()
            val delta = (shown[i] ushr shift and 255) - low
            numerator += ((middle[i] ushr shift and 255) - low) * delta
            denominator += delta * delta
        }
    }
    val alpha = numerator / denominator
    check(alpha.isFinite() && alpha >= 0.12 && alpha <= 0.88) { "Captured image is an endpoint, not a genuine interior fade: $alpha" }
    var residual = 0.0
    var fromShown = 0.0
    var fromHidden = 0.0
    var close = 0
    for (i in eligible) {
        var allChannelsClose = true
        for (shift in 0..16 step 8) {
            val a = (shown[i] ushr shift and 255).toDouble()
            val b = (hidden[i] ushr shift and 255).toDouble()
            val actual = (middle[i] ushr shift and 255).toDouble()
            val error = actual - (b + alpha * (a - b))
            residual += error * error
            fromShown += (actual - a) * (actual - a)
            fromHidden += (actual - b) * (actual - b)
            if (abs(error) > 12.0) allChannelsClose = false
        }
        if (allChannelsClose) close++
    }
    val channels = eligible.size * 3.0
    val rms = kotlin.math.sqrt(residual / channels)
    check(rms <= 8.0 && close * 10 >= eligible.size * 9 &&
        kotlin.math.sqrt(fromShown / channels) >= 12.0 && kotlin.math.sqrt(fromHidden / channels) >= 12.0) {
        "Captured pixels are not a coherent non-endpoint blend: alpha=$alpha rms=$rms close=$close/${eligible.size}"
    }
    return MotionPixelBlend(eligible.size, alpha, rms)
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
