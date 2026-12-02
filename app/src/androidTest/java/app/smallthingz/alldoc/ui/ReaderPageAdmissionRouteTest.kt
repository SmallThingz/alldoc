package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.os.CancellationSignal
import android.os.SystemClock
import android.text.StaticLayout
import android.text.TextPaint
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.sources.PreparedDocument
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeMaterialButtonView
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/** Real route, layout demand and touch dispatch; only the session and instance budget are fixtures. */
@RunWith(AndroidJUnit4::class)
class ReaderPageAdmissionRouteTest {
    private var deadline = 0L

    @Test fun rejectedVisiblePageDrawsUnavailableAndTouchRetryRecoversWithoutAutomaticBaseChurn() =
        exerciseRejectedVisiblePage(hiddenChrome = false)

    @Test fun hiddenChromePdfRetryRecoversPixelsWithoutChangingTheSettledDocumentPose() =
        exerciseRejectedVisiblePage(hiddenChrome = true)

    @Test fun hiddenChromeFocusedAccessibilityRetryRecoversWithoutRevealingControlsOrChangingPose() =
        exerciseRejectedVisiblePage(hiddenChrome = true, focusedAccessibilityRetry = true)

    private fun exerciseRejectedVisiblePage(hiddenChrome: Boolean, focusedAccessibilityRetry: Boolean = false) {
        require(!focusedAccessibilityRetry || hiddenChrome)
        deadline = SystemClock.uptimeMillis() + 60_000
        val session = Session()
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            fixture.act { reader -> reader.openPreparedDocument(null) { _, signal ->
                signal.throwIfCanceled()
                PreparedDocument(SOURCE, 0, session.info.title, session.info.mimeType, session, null, null)
            } }
            fixture.await { !it.loading && it.info != null }
            fixture.act { reader ->
                val budget = ReaderModel::class.java.getDeclaredField("pageCacheBudget").apply { isAccessible = true }
                budget.setLong(reader, BUDGET)
                assertEquals("Fixture budget override must take effect", BUDGET, budget.getLong(reader))
                ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true }.setBoolean(reader, true)
                reader.setAppearance(ThemeSettings(ReadingMode.ORIGINAL))
                reader.updateViewport(reader.viewport.copy(zoom = 4f))
                reader.setRenderWidth(720)
            }
            fixture.await { it.pageImages[0] != null && renderJob(it)?.isActive != true }
            val first = session.calls.single().image
            val owner = fixture.reader.documentId
            fixture.act {
                assertEquals("Fixture must fail if optimization ignores its scaled budget", 256, first.width)
                assertEquals(BUDGET, first.allocationByteCount.toLong())
                assertEquals(SOURCE, it.documentHash)
            }

            launchReaderTestActivity().use { scenario ->
                lateinit var host: FrameLayout
                lateinit var route: NativeReaderDocumentRoute
                lateinit var pages: NativeReaderPages
                var collector: Job? = null
                var stopBinding: (() -> Unit)? = null
                var mounted = false
                try {
                    scenario.onActivity { activity ->
                        host = FrameLayout(activity)
                        activity.setContentView(host)
                    }
                    awaitUi(scenario, "Activity host must be measured") { host.width > 0 && host.height > 0 }
                    scenario.onActivity { activity ->
                        // Reserve chrome space without changing the device/display configuration.
                        val density = activity.resources.displayMetrics.density
                        val width = minOf(720, host.width, ((host.height - 200 * density) / 1.7f).toInt())
                        assertTrue("Fixture pane must have room for a complete Retry control", width >= 180 * density)
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        mounted = true
                        host.addView(route.view, FrameLayout.LayoutParams(width, (width * 1.7f).roundToInt()))
                        // Match the production host: model publications schedule a frame,
                        // never re-enter route/model work inside Task.start's undispatched body.
                        var bindPending = false
                        var bindingClosed = false
                        val bind = Runnable {
                            bindPending = false
                            if (!bindingClosed && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                                route.bind(true)
                            }
                        }
                        fun scheduleBind() {
                            if (bindingClosed || bindPending) return
                            bindPending = true
                            route.view.postOnAnimation(bind)
                        }
                        stopBinding = {
                            bindingClosed = true
                            route.view.removeCallbacks(bind)
                            bindPending = false
                        }
                        collector = activity.lifecycleScope.launch {
                            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                                try { fixture.reader.changes.collect { scheduleBind() } }
                                finally {
                                    route.view.removeCallbacks(bind)
                                    bindPending = false
                                }
                            }
                        }
                        route.bind(true)
                        pages = nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single()
                    }
                    awaitUi(scenario, "Reader page pane must be measured") { pages.width > 0 && pages.height > 0 && !pages.isLayoutRequested }
                    scenario.onActivity {
                        // At zoom 4 page 0 is 2*width high; at zoom 2 it is width high.
                        // The real layout therefore admits page 1 only after the zoom change.
                        val height = (pages.width * 1.7f).roundToInt() + pages.paddingTop + pages.paddingBottom +
                            route.view.height - pages.height
                        assertTrue("Fixture runway must fit inside the Activity", height <= host.height)
                        route.view.layoutParams = route.view.layoutParams.apply { this.height = height }
                    }
                    awaitUi(scenario, "Initial real viewport must contain only page 0") {
                        !pages.isLayoutRequested && visible(pages) == 0..0 && visible(fixture.reader) == 0..0 &&
                            renderJob(fixture.reader)?.isActive != true
                    }
                    assertStableBinds(scenario, route, pages, fixture.reader, session.calls, 1)
                    scenario.onActivity {
                        assertSame(first, fixture.reader.bitmap)
                        assertEquals(0, fixture.reader.page)
                        assertEquals(listOf(0), session.calls.map { it.page })
                        fixture.reader.updateViewport(fixture.reader.viewport.copy(zoom = 2f))
                        route.bind(true)
                    }
                    // This settlement predicate is deliberately independent of failedPages:
                    // the old model must reach the immediate semantic oracle below too.
                    awaitUi(scenario, "Layout-driven admission and current-page reduction must settle") {
                        session.calls.size >= 3 && fixture.reader.pageImages[0]?.bitmap !== first &&
                            fixture.reader.pageImages[0] != null && renderJob(fixture.reader)?.isActive != true &&
                            visible(pages) == 0..1 && visible(fixture.reader) == 0..1 && !pages.isLayoutRequested
                    }
                    scenario.onActivity {
                        assertEquals(listOf(0, 1, 0), session.calls.map { it.page })
                        assertEquals(listOf(256, 181, 181), session.calls.map { it.width })
                        assertTrue(session.calls[1].image.isRecycled)
                        assertSame(session.calls[2].image, fixture.reader.bitmap)
                        assertNull(fixture.reader.pageImages[1])
                        assertFalse(fixture.reader.pageLoading)
                        assertEquals("Real route must expose admission backoff instead of idle Loading", setOf(1), fixture.reader.failedPages)
                    }
                    awaitUi(scenario, "Unavailable page and Retry must reach the mounted route") {
                        row(pages, 1)?.let { ViewCompat.getStateDescription(it)?.toString() == "Unavailable" &&
                            retry(it)?.let { button -> button.isShown && button.width > 0 && button.height > 0 } == true } == true
                    }
                    assertStableBinds(scenario, route, pages, fixture.reader, session.calls, 3)
                    var focusedRetry: View? = null
                    var retryWindowToken: Any? = null
                    if (focusedAccessibilityRetry) {
                        scenario.onActivity { activity ->
                            activity.verifyTestDisplay()
                            val decor = activity.window.decorView
                            assertTrue(decor.isAttachedToWindow && decor.hasWindowFocus())
                            assertSame(decor, route.view.rootView)
                            val button = requireNotNull(retry(requireNotNull(row(pages, 1))))
                            fullyVisibleRetryCenter(decor, button)
                            val node = requireNotNull(button.createAccessibilityNodeInfo())
                            try {
                                assertTrue(node.isFocusable && node.isEnabled && node.isVisibleToUser)
                                assertTrue(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                                if (!button.isFocused) {
                                    assertTrue(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_FOCUS })
                                    assertTrue("Public input-focus action must focus Retry",
                                        button.performAccessibilityAction(AccessibilityNodeInfo.ACTION_FOCUS, null))
                                }
                            } finally { node.recycle() }
                            // Public ACTION_FOCUS performs the framework's normal focus admission;
                            // never force a global touch mode or call requestFocus directly.
                            assertSame(button, decor.findFocus())
                            assertTrue(button.isFocused)
                            assertFalse("Focused Retry must be in keyboard input mode", button.isInTouchMode)
                            focusedRetry = button
                            retryWindowToken = requireNotNull(decor.windowToken)
                        }
                        // Drain any reveal from the initial focus navigation while chrome is
                        // still shown. Only the later explicit Hide establishes the contract.
                        assertStableBinds(scenario, route, pages, fixture.reader, session.calls, 3)
                    }
                    var assertHiddenRecovery: (() -> Unit)? = null
                    if (hiddenChrome) {
                        lateinit var home: View
                        lateinit var appearance: View
                        lateinit var paneBounds: Rect
                        var sourceWidth = 0
                        var sourceHeight = 0
                        var zoom = 0f
                        scenario.onActivity {
                            val chrome = nativeTestViews(route.view).filterIsInstance<NativeDocumentChrome>().single()
                            home = nativeTestViews(chrome).single { it.contentDescription == "Home" }
                            appearance = nativeTestViews(chrome).single { it.contentDescription == "Reading appearance" }
                            assertTrue("The test must hide real initially shown controls", home.isShown && appearance.isShown)
                            paneBounds = Rect(pages.left, pages.top, pages.right, pages.bottom)
                            val firstRow = requireNotNull(row(pages, 0))
                            sourceWidth = firstRow.width
                            sourceHeight = firstRow.height
                            zoom = fixture.reader.viewport.zoom
                            if (focusedAccessibilityRetry) {
                                val button = requireNotNull(focusedRetry)
                                assertTrue(button.isShown && button.isEnabled && button.isFocused)
                                assertSame(button, route.view.rootView.findFocus())
                                assertFalse(button.isInTouchMode)
                                assertFalse("Retry is a reading-area control, not chrome focus", chrome.hasFocus())
                            }
                            val node = requireNotNull(pages.createAccessibilityNodeInfo())
                            val hide = try {
                                node.actionList.single { it.label?.toString() == "Hide reading controls" }.id
                            } finally { node.recycle() }
                            assertTrue("The real reading-area action must hide its controls",
                                pages.performAccessibilityAction(hide, null))
                        }
                        awaitUi(scenario, "Hidden chrome and failed page layout must settle") {
                            !home.isShown && !appearance.isShown && !pages.isLayoutRequested &&
                                !pages.isComputingLayout && !pages.hasPendingAdapterUpdates() &&
                                visible(pages) == 0..1 && renderJob(fixture.reader)?.isActive != true
                        }
                        assertStableBinds(scenario, route, pages, fixture.reader, session.calls, 3)
                        scenario.onActivity {
                            assertEquals("Hiding chrome cannot resize the page pane", paneBounds,
                                Rect(pages.left, pages.top, pages.right, pages.bottom))
                            val firstRow = requireNotNull(row(pages, 0))
                            assertEquals(sourceWidth, firstRow.width)
                            assertEquals(sourceHeight, firstRow.height)
                            assertEquals("Hiding chrome cannot change document scale", zoom, fixture.reader.viewport.zoom, 0f)
                            // Chrome changes the safe reading inset. Retry must preserve the
                            // resulting settled anchor, not resurrect the old inset's anchor.
                            val viewport = fixture.reader.viewport
                            val anchor = fixture.reader.anchorPage
                            val fraction = fixture.reader.pageFraction
                            val firstBounds = Rect(firstRow.left, firstRow.top, firstRow.right, firstRow.bottom)
                            val firstBitmap = requireNotNull(pages.displayedPageBitmap(0))
                            assertHiddenRecovery = {
                                assertFalse("Retry must not reveal the header; touchMode=${pages.isInTouchMode} " +
                                    "focus=${pages.rootView.findFocus()?.javaClass?.simpleName}", home.isShown)
                                assertFalse("Retry must not reveal the dock", appearance.isShown)
                                assertEquals(paneBounds, Rect(pages.left, pages.top, pages.right, pages.bottom))
                                assertEquals(viewport, fixture.reader.viewport)
                                assertEquals(anchor, fixture.reader.anchorPage)
                                assertEquals(fraction, fixture.reader.pageFraction, 0f)
                                val retained = requireNotNull(row(pages, 0))
                                assertEquals(firstBounds, Rect(retained.left, retained.top, retained.right, retained.bottom))
                                assertSame("Retry retains the already readable first page", firstBitmap, pages.displayedPageBitmap(0))
                            }
                            assertHiddenRecovery?.invoke()
                        }
                    }
                    var windowRetry: Pair<View, () -> String>? = null
                    scenario.onActivity {
                        val failed = requireNotNull(row(pages, 1))
                        val button = requireNotNull(retry(failed))
                        assertEquals("Page 2, Unavailable, tap to retry", nativeTestDescription(failed))
                        assertEquals("Unavailable", nativeTestStateDescription(failed))
                        val node = requireNotNull(button.createAccessibilityNodeInfo()) { "Retry accessibility node is missing" }
                        try {
                            assertTrue(node.isEnabled && node.isClickable && node.isVisibleToUser)
                            assertEquals("Retry page 2", node.contentDescription?.toString() ?: node.text?.toString())
                        } finally { node.recycle() }
                        assertUnavailableDraw(pages, failed, button)
                        assertEquals(owner, fixture.reader.documentId)
                        assertEquals(SOURCE, fixture.reader.documentHash)
                        assertEquals(session.info, fixture.reader.info)
                        assertEquals("No model call may substitute for a user Retry", 3, session.calls.size)
                        val diagnostic = {
                            "zoom=${fixture.reader.viewport.zoom} visible=${visible(pages)} " +
                                "owner=${fixture.reader.documentId} calls=${session.calls.map { it.page }} " +
                                "images=${fixture.reader.pageImages.keys} failed=${fixture.reader.failedPages} " +
                                "renderActive=${renderJob(fixture.reader)?.isActive} " +
                                "rowState=${ViewCompat.getStateDescription(failed)}"
                        }
                        if (focusedAccessibilityRetry) {
                            assertSame("Hide must retain the same focused Retry control", focusedRetry, button)
                            assertSame("Retry must remain in its original window", retryWindowToken, button.windowToken)
                            assertSame(route.view.rootView, button.rootView)
                            assertTrue(button.hasWindowFocus() && button.isFocused)
                            assertSame(button, button.rootView.findFocus())
                            assertFalse("Accessibility activation must not invent pointer admission", button.isInTouchMode)
                            assertHiddenRecovery?.invoke()
                            assertTrue("The focused public Retry action must be accepted",
                                button.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                        } else if (hiddenChrome) windowRetry = button to diagnostic
                        else touch(route.view, button, diagnostic)
                    }
                    windowRetry?.let { (button, diagnostic) ->
                        touchOwnedWindow(scenario, route.view, button, diagnostic)
                    }
                    awaitUi(scenario, "Retry activation must publish page 1 through the real route callback") {
                        fixture.reader.pageImages[1] != null && renderJob(fixture.reader)?.isActive != true &&
                            row(pages, 1)?.let { ViewCompat.getStateDescription(it)?.toString() == "Ready" } == true &&
                            !pages.isLayoutRequested
                    }
                    scenario.onActivity {
                        assertEquals(listOf(0, 1, 0, 1), session.calls.map { it.page })
                        assertEquals(owner, fixture.reader.documentId)
                        assertEquals(SOURCE, fixture.reader.documentHash)
                        assertEquals(session.info, fixture.reader.info)
                        assertNull(fixture.reader.error)
                        assertTrue(fixture.reader.failedPages.isEmpty())
                        assertSame(session.calls[2].image, fixture.reader.pageImages[0]?.bitmap)
                        assertSame(session.calls[3].image, fixture.reader.pageImages[1]?.bitmap)
                        assertTrue(fixture.reader.pageImages.values.sumOf { it.retainedBytes } <= BUDGET)
                        val recovered = requireNotNull(row(pages, 1))
                        assertEquals("Page 2, Ready", nativeTestDescription(recovered))
                        assertEquals("Ready", nativeTestStateDescription(recovered))
                        assertFalse(requireNotNull(retry(recovered)).isShown)
                        draw(pages) { raster ->
                            assertSame(session.calls[3].image, recovered.javaClass.getDeclaredField("displayedBitmap")
                                .apply { isAccessible = true }.get(recovered))
                            val y = (maxOf(recovered.top, pages.paddingTop) + minOf(recovered.bottom, pages.height - pages.paddingBottom)) / 2
                            assertEquals("The retried source pixels must actually reach the page draw", PAGE_ONE_COLOR,
                                raster.getPixel(pages.width / 2, y))
                        }
                    }
                    assertStableBinds(scenario, route, pages, fixture.reader, session.calls, 4)
                    scenario.onActivity { activity ->
                        assertHiddenRecovery?.invoke()
                        if (focusedAccessibilityRetry) {
                            assertSame("Retiring the focused Retry must return focus to the reading area",
                                pages, activity.window.decorView.findFocus())
                            assertFalse("Retry must preserve keyboard input mode", pages.isInTouchMode)
                        }
                    }
                } finally {
                    scenario.onActivity {
                        stopBinding?.invoke()
                        collector?.cancel()
                        if (mounted) route.dispose()
                    }
                }
            }
        }
        assertEquals(1, session.closes.get())
    }

    private fun assertUnavailableDraw(pages: NativeReaderPages, row: View, retry: View) = draw(pages) { raster ->
        val layout = row.javaClass.getDeclaredField("placeholderLayout").apply { isAccessible = true }.get(row) as StaticLayout
        val paint = row.javaClass.getDeclaredField("placeholderPaint").apply { isAccessible = true }.get(row) as TextPaint
        assertEquals("Page unavailable", layout.text.toString())
        assertTrue((0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 })
        val top = maxOf(0, pages.paddingTop - row.top)
        val bottom = minOf(row.height, pages.height - pages.paddingBottom - row.top)
        val textTop = nativePagePlaceholderTop(top, bottom, retry.y, retry.y + retry.height,
            (8 * pages.resources.displayMetrics.density).roundToInt())
        assertTrue("Visible unavailable text must fit below Retry", layout.height <= bottom - textTop)
        val y = row.top + textTop + (bottom - textTop - layout.height) / 2
        var ink = 0
        for (py in y until y + layout.height) for (x in 0 until raster.width) {
            if (raster.getPixel(x, py) == paint.color) ink++
        }
        assertTrue("The unavailable placeholder must paint visible ink, not only hold a layout", ink > 5 && ink < raster.width * layout.height / 2)
    }

    /** Let the owned ViewRoot admit pointer input and enter touch mode before dispatch. */
    private fun touchOwnedWindow(scenario: ActivityScenario<ReaderTestActivity>, root: View,
        button: View, diagnostic: () -> String) {
        val received = ArrayList<Int>()
        val trace = ArrayList<String>()
        var touchModeAtDown = false
        var owner: ReaderTestActivity? = null
        var windowToken: Any? = null
        var failure: Throwable? = null
        try {
            scenario.onActivity { activity ->
                activity.verifyTestDisplay()
                val decor = activity.window.decorView
                assertTrue("Retry input requires the attached, focused owned window",
                    decor.isAttachedToWindow && decor.hasWindowFocus())
                assertSame(decor, root.rootView)
                assertSame(decor, button.rootView)
                val point = fullyVisibleRetryCenter(decor, button)
                val origin = IntArray(2).also(decor::getLocationInWindow)
                val x = point[0] + origin[0]
                val y = point[1] + origin[1]
                owner = activity
                windowToken = requireNotNull(decor.windowToken)
                button.setOnTouchListener { view, event ->
                    received += event.actionMasked
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) touchModeAtDown = view.isInTouchMode
                    trace += "${MotionEvent.actionToString(event.actionMasked)}@(${event.x},${event.y}) " +
                        "touchMode=${view.isInTouchMode}"
                    false
                }
                val downTime = SystemClock.uptimeMillis()
                fun event(action: Int) = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(),
                    action, x, y, 0).apply { source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
                // Reuse the catalog test's fixed-coordinate owned-window path. ViewRoot owns
                // and recycles these queued events; do not force focus or change touch mode.
                var injectionFailure: Throwable? = null
                try { activity.window.injectInputEvent(event(MotionEvent.ACTION_DOWN)) }
                catch (caught: Throwable) { injectionFailure = caught; throw caught }
                finally {
                    try { activity.window.injectInputEvent(event(MotionEvent.ACTION_UP)) }
                    catch (releaseFailure: Throwable) {
                        injectionFailure?.addSuppressed(releaseFailure) ?: throw releaseFailure
                    }
                }
            }
            awaitUi(scenario, "Owned-window Retry must receive its pointer stream") { received.size >= 2 }
            scenario.onActivity { activity ->
                activity.verifyTestDisplay()
                assertSame("Retry cannot migrate to a replacement activity", owner, activity)
                assertSame("Retry cannot migrate to a replacement window", windowToken, activity.window.decorView.windowToken)
                assertTrue(activity.window.decorView.hasWindowFocus())
                assertEquals("Owned-window Retry must receive DOWN then UP without cancellation; " +
                    "button=$trace ${diagnostic()}",
                    listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), received)
                assertTrue("ViewRoot must admit touchscreen mode before Retry receives DOWN; button=$trace", touchModeAtDown)
            }
        } catch (caught: Throwable) { failure = caught; throw caught }
        finally {
            try { scenario.onActivity { button.setOnTouchListener(null) } }
            catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
        }
    }

    private fun touch(root: View, button: View, diagnostic: () -> String) {
        val point = fullyVisibleRetryCenter(root, button)
        val x = point[0]
        val y = point[1]
        val now = SystemClock.uptimeMillis()
        val received = ArrayList<Int>()
        val trace = ArrayList<String>()
        // Observe the actual child stream without consuming input, replacing the click
        // listener, suppressing parent interception, or invoking a model callback.
        button.setOnTouchListener { _, event ->
            received += event.actionMasked
            trace += "${MotionEvent.actionToString(event.actionMasked)}@(${event.x},${event.y})"
            false
        }
        try {
            for ((action, time) in listOf(MotionEvent.ACTION_DOWN to now, MotionEvent.ACTION_UP to now + 40)) {
                val event = MotionEvent.obtain(now, time, action, x, y, 0)
                event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                try {
                    val handled = root.dispatchTouchEvent(event)
                    assertTrue("Mounted route must handle ${MotionEvent.actionToString(action)}; " +
                        "button=$trace ${diagnostic()}", handled)
                } finally { event.recycle() }
            }
        } finally {
            button.setOnTouchListener(null)
        }
        assertEquals("Retry must receive DOWN then UP, without parent cancellation; " +
            "routePoint=($x,$y) button=$trace ${diagnostic()}",
            listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), received)
    }

    /** Keep fractional placement through every ancestor; integer global bounds round outward. */
    private fun fullyVisibleRetryCenter(root: View, button: View): FloatArray {
        assertTrue("Retry must be enabled, attached and shown", button.isEnabled && button.isAttachedToWindow && button.isShown)
        assertTrue("Retry must have a nonempty touch target", button.width > 0 && button.height > 0)
        val bounds = RectF(0f, 0f, button.width.toFloat(), button.height.toFloat())
        val center = floatArrayOf(button.width / 2f, button.height / 2f)
        var rootCenter: FloatArray? = null
        var view = button
        fun requireContained(clip: RectF, reason: String) {
            assertTrue("Retry must be fully visible ($reason): bounds=$bounds clip=$clip",
                bounds.left >= clip.left && bounds.top >= clip.top &&
                    bounds.right <= clip.right && bounds.bottom <= clip.bottom)
        }
        while (true) {
            assertTrue("Retry ancestor must remain visible", view.visibility == View.VISIBLE && view.alpha > 0f)
            view.clipBounds?.let { requireContained(RectF(it), "explicit clip") }
            // The button's own padding clips its content, not its outer touch target.
            if (view is ViewGroup && view !== button) {
                if (view.clipChildren) requireContained(RectF(0f, 0f, view.width.toFloat(), view.height.toFloat()), "ancestor bounds")
                if (view.clipToPadding && (view.paddingLeft != 0 || view.paddingTop != 0 || view.paddingRight != 0 || view.paddingBottom != 0))
                    requireContained(RectF(view.paddingLeft.toFloat(), view.paddingTop.toFloat(),
                    (view.width - view.paddingRight).toFloat(), (view.height - view.paddingBottom).toFloat()), "ancestor padding")
            }
            if (view === root) rootCenter = center.copyOf()
            val parent = view.parent as? View ?: break
            val matrix = view.matrix
            val values = FloatArray(9).also(matrix::getValues)
            // This fixture has axis-aligned placement. Reject other transforms instead of
            // treating their enclosing rectangle as an exact visible shape.
            assertTrue("Retry fixture requires finite, positive axis-aligned transforms", values.all { it.isFinite() } &&
                values[Matrix.MSCALE_X] > 0f && values[Matrix.MSCALE_Y] > 0f &&
                values[Matrix.MSKEW_X] == 0f && values[Matrix.MSKEW_Y] == 0f &&
                values[Matrix.MPERSP_0] == 0f && values[Matrix.MPERSP_1] == 0f && values[Matrix.MPERSP_2] == 1f)
            matrix.mapRect(bounds)
            matrix.mapPoints(center)
            val dx = (view.left - parent.scrollX).toFloat()
            val dy = (view.top - parent.scrollY).toFloat()
            bounds.offset(dx, dy)
            center[0] += dx; center[1] += dy
            view = parent
        }
        assertSame("Retry must belong to this route's window", root.rootView, view)
        assertTrue("Window-root transforms are outside this fixture", view.matrix.isIdentity)
        val windowVisible = Rect()
        assertTrue("Retry window must be visible", view.getLocalVisibleRect(windowVisible))
        // Only the top-level window viewport uses integer boundaries; descendant placement
        // and all clipping comparisons above retain their actual fractional coordinates.
        requireContained(RectF(windowVisible), "window viewport")
        return requireNotNull(rootCenter) { "Retry is not a descendant of the dispatched route" }.also {
            assertTrue("Retry center must lie inside the dispatched route",
                it[0] >= 0f && it[0] < root.width && it[1] >= 0f && it[1] < root.height)
        }
    }

    private fun assertStableBinds(scenario: ActivityScenario<ReaderTestActivity>, route: NativeReaderDocumentRoute,
        pages: NativeReaderPages, reader: ReaderModel, calls: List<Call>, expectedCalls: Int) {
        var settled: Job? = null
        scenario.onActivity { settled = renderJob(reader) }
        repeat(8) {
            val frame = CountDownLatch(1)
            scenario.onActivity { route.bind(true); pages.postOnAnimation { frame.countDown() } }
            val remaining = (deadline - SystemClock.uptimeMillis()).coerceIn(0, 5_000)
            assertTrue("Bounded route frame must run", frame.await(remaining, TimeUnit.MILLISECONDS))
            scenario.onActivity {
                assertSame("Rebinding must preserve the settled admission worker", settled, renderJob(reader))
                assertTrue(renderJob(reader)?.isActive != true)
                assertEquals(SOURCE, reader.documentHash)
                assertEquals(expectedCalls, calls.size)
                assertNull(reader.error)
            }
        }
    }

    private data class Call(val page: Int, val width: Int, val image: Bitmap)
    private class Session : DocumentSession {
        override val info = DocumentInfo("route-admission.pdf", "application/pdf", "pdf", 2, false, "ORIGINAL_LAYOUT")
        override val rendersPageAppearanceDirectly = true
        val calls = CopyOnWriteArrayList<Call>()
        val closes = AtomicInteger()
        override fun pageAspect(index: Int, signal: CancellationSignal) = .5f.also { signal.throwIfCanceled() }
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            signal.throwIfCanceled()
            return Bitmap.createBitmap(width, width / 2, Bitmap.Config.ARGB_8888).also {
                it.eraseColor(if (index == 1) PAGE_ONE_COLOR else Color.rgb(40, 160, 80))
                calls += Call(index, width, it)
            }
        }
        override fun text(signal: CancellationSignal) = ""
        override fun json(signal: CancellationSignal) = "{}"
        override fun close() { closes.incrementAndGet() }
    }

    companion object {
        private const val BUDGET = 128L * 1024
        private val SOURCE = "e".repeat(64)
        private val PAGE_ONE_COLOR = Color.rgb(176, 32, 144)
        private fun renderJob(reader: ReaderModel): Job? {
            val task = ReaderModel::class.java.getDeclaredField("rendering").apply { isAccessible = true }.get(reader)
            return task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as Job?
        }
        private fun visible(reader: ReaderModel) = ReaderModel::class.java.getDeclaredField("visiblePages")
            .apply { isAccessible = true }.get(reader) as IntRange
        private fun visible(pages: NativeReaderPages): IntRange = (pages.layoutManager as LinearLayoutManager).let {
            it.findFirstVisibleItemPosition()..it.findLastVisibleItemPosition()
        }
        private fun row(pages: NativeReaderPages, index: Int): View? = pages.layoutManager?.findViewByPosition(index)
        private fun retry(row: View) = nativeTestViews(row).filterIsInstance<NativeMaterialButtonView>().singleOrNull()
        private fun draw(pages: NativeReaderPages, check: (Bitmap) -> Unit) {
            val image = Bitmap.createBitmap(pages.width, pages.height, Bitmap.Config.ARGB_8888)
            try { pages.draw(Canvas(image)); check(image) } finally { image.recycle() }
        }
    }

    private fun awaitUi(scenario: ActivityScenario<ReaderTestActivity>, message: String, ready: () -> Boolean) {
        val end = minOf(deadline, SystemClock.uptimeMillis() + 20_000)
        while (true) {
            var complete = false
            scenario.onActivity { complete = ready() }
            if (complete) return
            assertTrue(message, SystemClock.uptimeMillis() < end)
            SystemClock.sleep(25)
        }
    }
}
