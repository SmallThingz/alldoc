package app.smallthingz.alldoc.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextSelection
import app.smallthingz.alldoc.engine.TextBoundary
import app.smallthingz.alldoc.engine.TextBox
import app.smallthingz.alldoc.state.ViewportState
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.hypot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.*
import org.junit.Test

/** Real native pointer dispatch, geometry publication, accessibility actions, and Android clipboard.
 * Format/ink/word-to-phrase-to-character/pinch/pan coverage lives in the eight exact counterparts in
 * NativePageSelectionDocumentTest: word/slides/pdf/semantic, each in Normal and Presentation.
 */
class PageTextSelectionTest {
    @Test fun rootZoomActionsRejectRetainedEndpointsWithoutCameraOrCallbackChanges() {
        for (horizontal in listOf(false, true)) {
            Fixture(780L, 400, horizontal = horizontal, initialViewport = ViewportState(zoom = 2f)).use { fixture ->
                // These are actions on the actual RecyclerView root, not virtual selection handles.
                val zoomIn = fixture.captureAction("Zoom in")
                val zoomOut = fixture.captureAction("Zoom out")
                for (inward in listOf(false, true)) {
                    val endpoint = if (inward) ViewportState.MAX_ZOOM else ViewportState.MIN_ZOOM
                    fixture.bind { copy(viewport = viewport.copy(zoom = endpoint), positionRevision = positionRevision + 1) }
                    fixture.await("The mounted page must display the endpoint") {
                        var ready = false
                        fixture.ui { ready = !fixture.pages.isLayoutRequested && fixture.pages.displayedPagePose(0)?.zoom == endpoint }
                        ready
                    }
                    fixture.frames()
                    assertEquals(!inward, fixture.hasAction("Zoom in"))
                    assertEquals(inward, fixture.hasAction("Zoom out"))
                    fixture.ui {
                        val before = fixture.pages.displayedPagePose(0)
                        val child = requireNotNull(fixture.pages.layoutManager?.findViewByPosition(0))
                        val bounds = Rect(child.left, child.top, child.right, child.bottom)
                        val callbacks = fixture.zoomCallbackCounts()
                        val retained = if (inward) zoomIn else zoomOut
                        assertFalse("A root action retained from midzoom must reject the endpoint", retained())
                        assertFalse("Direct page zoom admission must agree", fixture.pages.zoomByStep(780L, inward))
                        assertEquals("No viewport, gestureEnd or animation callback on rejection", callbacks, fixture.zoomCallbackCounts())
                        assertEquals(before, fixture.pages.displayedPagePose(0))
                        assertEquals(bounds, Rect(child.left, child.top, child.right, child.bottom))
                    }
                }
            }
        }
    }

    @Test fun rootZoomActionsWorkAtMidzoomAndRejectInactiveOrRetiredOwnership() {
        for (horizontal in listOf(false, true)) {
            Fixture(781L, 400, horizontal = horizontal, initialViewport = ViewportState(zoom = 2f)).use { fixture ->
                for ((label, expected) in listOf("Zoom in" to 3f, "Zoom out" to 2f)) {
                    assertTrue(fixture.hasAction("Zoom in"))
                    assertTrue(fixture.hasAction("Zoom out"))
                    val gestures = fixture.gestureEnds.get()
                    val changes = fixture.viewportChanges.get()
                    assertTrue("A supported root action is handled", fixture.action(label))
                    fixture.await("Accepted zoom must settle at its actual displayed target") {
                        var settled = false
                        fixture.ui { settled = !fixture.zoomActive && !fixture.pages.isLayoutRequested &&
                            fixture.pages.displayedPagePose(0)?.zoom == expected && fixture.gestureEnds.get() > gestures }
                        settled
                    }
                    assertTrue("The accepted action must publish a real camera change", fixture.viewportChanges.get() > changes)
                }
                val retained = listOf("Zoom in", "Zoom out").map(fixture::captureAction)
                fixture.bind { copy(active = false) }
                fixture.frames()
                assertFalse(fixture.hasAction("Zoom in"))
                assertFalse(fixture.hasAction("Zoom out"))
                fixture.ui {
                    val before = fixture.pages.displayedPagePose(0)
                    val callbacks = fixture.zoomCallbackCounts()
                    retained.forEach { assertFalse("Inactive root rejects a retained action", it()) }
                    assertEquals(callbacks, fixture.zoomCallbackCounts())
                    assertEquals(before, fixture.pages.displayedPagePose(0))
                }
                fixture.bind { copy(active = true) }
                fixture.frames()
                fixture.ui {
                    val before = fixture.pages.displayedPagePose(0)
                    val callbacks = fixture.zoomCallbackCounts()
                    assertFalse("An obsolete owner cannot zoom this root", fixture.pages.zoomByStep(780L, true))
                    assertEquals(callbacks, fixture.zoomCallbackCounts())
                    assertEquals(before, fixture.pages.displayedPagePose(0))
                    fixture.pages.dispose()
                    val retired = fixture.zoomCallbackCounts()
                    retained.forEach { assertFalse("Disposed root rejects retained actions", it()) }
                    assertEquals(retired, fixture.zoomCallbackCounts())
                }
            }
        }
    }

    @Test fun doubleTapZoomRetainsSelectionUntilASeparateConfirmedSingleTap() {
        val word = TextBox(5, 10, .40f, .30f, .55f, .42f)
        val text = PageText("skip Title tail", listOf(TextBox(0, 4, .12f, .30f, .27f, .42f),
            word, TextBox(11, 15, .58f, .30f, .72f, .42f)))
        Fixture(782L, 320, text = mapOf(0 to text)).use { fixture ->
            val pages = fixture.pages
            lateinit var originalDecor: View
            fixture.ui { originalDecor = it.window.decorView }
            fun checkCopy() = fixture.ui { activity ->
                check(pages.hasActiveSelection(782L))
                nativeTestCopyCrossElement(pages, "Title", onRestored = {}) {
                    activity.verifyTestDisplay()
                    check(pages.context === activity && !activity.isFinishing && !activity.isDestroyed &&
                        activity.lifecycle.currentState == Lifecycle.State.RESUMED)
                    check(activity.window.decorView === originalDecor && pages.rootView === originalDecor &&
                        pages.isAttachedToWindow && originalDecor.hasWindowFocus())
                }
            }
            fun artwork(): PointF {
                var toolbar: RectF? = null
                fixture.ui { activity ->
                    toolbar = nativeTestViews(activity.window.decorView)
                        .firstOrNull { it.isShown && it.accessibilityPaneTitle?.toString() == "Text selection actions" }
                        ?.let(::nativeTestBounds)
                }
                val grips = listOf(fixture.handle(0, true), fixture.handle(0, false))
                return listOf(.62f to .68f, .62f to .18f, .24f to .68f, .24f to .18f)
                    .map { (x, y) -> fixture.point(0, x, y) }.first { point ->
                        fixture.contains(point) && toolbar?.contains(point.x, point.y) != true &&
                            grips.all { hypot(it.x - point.x, it.y - point.y) > 48f * fixture.density }
                    }
            }
            fun tap(point: PointF) {
                fixture.touch.send(MotionEvent.ACTION_DOWN, point)
                fixture.touch.send(MotionEvent.ACTION_UP, point)
            }

            fixture.ui { assertEquals(1f, requireNotNull(fixture.pages.displayedPagePose(0)).zoom, 0f) }
            val pressPoint = fixture.point(0, .47f, .36f)
            val startupStates = mutableListOf<String>()
            val startupDispatches = mutableListOf<String>()
            var startupPhase = "capabilities off"
            fun startupState(): String {
                var report = ""
                fixture.ui { activity ->
                    val state = fixture.state
                    val root = activity.window.decorView
                    val origin = IntArray(2).also(root::getLocationInWindow)
                    val bounds = Rect().also { pages.getGlobalVisibleRect(it) }
                    val actions = pages.createAccessibilityNodeInfo()
                    val row = pages.layoutManager?.findViewByPosition(0)?.createAccessibilityNodeInfo()
                    try {
                        report = "$startupPhase active=${state.active} accessible=${state.accessiblePageText} " +
                            "point=${state.supportsPointSelection} labels=${state.supportsRenderedLabels} " +
                            "cached=${state.selectionText(0)} rootOrigin=${origin.toList()} " +
                            "rootSize=${root.width}x${root.height} pagesVisible=$bounds " +
                            "focus=${root.hasWindowFocus()} originalRoot=${root === originalDecor} " +
                            "lifecycle=${activity.lifecycle.currentState} selected=${pages.hasActiveSelection(782L)} " +
                            "rowState=${row?.let { AccessibilityNodeInfoCompat.wrap(it).stateDescription }} " +
                            "actions=${actions.actionList.map { it.label?.toString() }}"
                    } finally { row?.recycle(); actions.recycle() }
                }
                return report
            }
            fun recordDispatch(handled: Boolean, detail: String) {
                startupDispatches.add("$startupPhase $detail")
                assertTrue("The original root must handle $detail", handled)
            }
            fun assertCapabilities(accessible: Boolean) = fixture.ui {
                assertTrue(fixture.state.active)
                assertEquals(accessible, fixture.state.accessiblePageText)
                assertFalse(fixture.state.supportsPointSelection)
                assertFalse(fixture.state.supportsRenderedLabels)
                assertSame(text, fixture.state.selectionText(0))
            }
            try {
                assertCapabilities(false)
                fixture.touch.longPress(pressPoint, whileHeld = {
                    fixture.frames()
                    startupPhase = "capabilities off held"
                    startupStates.add(startupState())
                    fixture.ui {
                        assertFalse("No highlight without admission", pages.hasActiveSelection(782L))
                        val row = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                        assertNull("No held grips without admission", nativeTestSelectionHandleProvider(row))
                    }
                    assertFalse(fixture.selected(0))
                    assertFalse(fixture.hasAction("Copy selected text"))
                }, onDispatched = ::recordDispatch)
                startupPhase = "capabilities off released"
                startupStates.add(startupState())
                assertFalse(fixture.selected(0))
                assertFalse(fixture.hasAction("Copy selected text"))
                fixture.ui {
                    assertFalse(pages.hasActiveSelection(782L))
                    val row = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                    assertNull("No released grips without admission", nativeTestSelectionHandleProvider(row))
                }

                fixture.bind { copy(accessiblePageText = true) }
                fixture.frames()
                assertCapabilities(true)
                assertEquals("Capability publication must retain the same measured point", pressPoint,
                    fixture.point(0, .47f, .36f))
                startupPhase = "cached text admitted"
                fixture.touch.longPress(pressPoint, whileHeld = {
                    startupPhase = "cached text held"
                    fixture.await("The admitted held word must be selected") { fixture.selected(0) }
                    fixture.ui { assertTrue(pages.hasActiveSelection(782L)) }
                    startupStates.add(startupState())
                }, onDispatched = ::recordDispatch)
                startupPhase = "cached text released"
                fixture.await("The released word must offer Copy") {
                    fixture.selected(0) && fixture.hasAction("Copy selected text")
                }
                startupStates.add(startupState())
            } catch (failure: Throwable) {
                val currentState = runCatching { startupState() }.getOrElse { "Snapshot unavailable: $it" }
                throw AssertionError("Selection startup failed: $currentState " +
                    "states=$startupStates dispatches=$startupDispatches", failure)
            }
            fixture.frames()
            // Node bounds center on the platform grip artwork, whose hotspot is at the caret.
            val grips = listOf(true to word.left, false to word.right).map { (start, x) ->
                Triple(start, fixture.point(0, x, word.bottom), fixture.handle(0, start))
            }
            checkCopy()

            val pivot = artwork()
            val gestures = fixture.gestureEnds.get()
            tap(pivot)
            SystemClock.sleep(80)
            tap(pivot)
            fixture.await("Double-tapping the page must settle at displayed 2× zoom") {
                var settled = false
                fixture.ui { settled = !fixture.zoomActive && !fixture.pages.isLayoutRequested &&
                    fixture.pages.displayedPagePose(0)?.zoom == 2f && fixture.gestureEnds.get() > gestures }
                settled
            }
            fixture.frames()
            for ((start, oldTip, oldGrip) in grips) {
                val tip = fixture.point(0, if (start) word.left else word.right, word.bottom)
                val dx = tip.x - oldTip.x
                val dy = tip.y - oldTip.y
                assertTrue("Zoom must move the measured endpoint", hypot(dx, dy) > 2f)
                assertTrue("Grip must follow the same source endpoint at displayed 2×",
                    fixture.handleNear(0, start, oldGrip.plus(dx, dy)))
            }
            checkCopy()

            SystemClock.sleep(ViewConfiguration.getDoubleTapTimeout().toLong() + 50)
            val taps = fixture.taps.get()
            tap(artwork())
            fixture.await("A confirmed single tap dismisses the retained range") {
                !fixture.selected(0) && !fixture.hasAction("Copy selected text")
            }
            fixture.ui {
                val page = requireNotNull(fixture.pages.layoutManager?.findViewByPosition(0))
                assertNull(nativeTestSelectionHandleProvider(page))
                assertEquals(2f, requireNotNull(fixture.pages.displayedPagePose(0)).zoom, 0f)
            }
            assertEquals("Dismissing a selection consumes the single tap", taps, fixture.taps.get())
        }
    }

    @Test fun stationaryBottomWordRevealsItsRealGripsOnlyOnRelease() {
        for (finish in listOf(MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP)) {
            Fixture(778L, 1600).use { fixture ->
                var bottom = 0f
                fixture.ui {
                    val page = requireNotNull(fixture.pages.layoutManager?.findViewByPosition(0))
                    val visible = Rect().also { assertTrue(page.getLocalVisibleRect(it)) }
                    val geometry = requireNotNull(fixture.pages.pageGeometry(0))
                    bottom = geometry.sourceAt(visible.exactCenterX(), visible.bottom.toFloat()).y / geometry.fullHeight
                }
                assertTrue(bottom in 0.1f..0.9f)
                val source = PageText("done", listOf(TextBox(0, 4, .3f, bottom - .04f, .6f, bottom + .03f)))
                fixture.bind { copy(text = mapOf(0 to source)) }
                val point = fixture.point(0, .45f, bottom - .02f)
                fixture.touch.send(MotionEvent.ACTION_DOWN, point)
                SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 80)
                fixture.await("The clipped word is selected") { fixture.selected(0) }
                assertFalse(fixture.contains(fixture.point(0, .6f, bottom + .03f)))
                fixture.touch.send(MotionEvent.ACTION_MOVE, point.plus(1f, 0f))
                fixture.frames()
                assertFalse(fixture.contains(fixture.point(0, .6f, bottom + .03f)))
                fixture.touch.send(finish, point)
                fixture.frames()
                if (finish == MotionEvent.ACTION_UP) {
                    assertTrue(fixture.contains(fixture.point(0, .6f, bottom + .03f)))
                    fixture.handle(0, true)
                    fixture.handle(0, false)
                } else assertFalse(fixture.contains(fixture.point(0, .6f, bottom + .03f)))
            }
        }
    }

    @Test fun stationaryBottomWordMayResolveAfterReleaseWithoutResampling() = checkDelayedBottomWord(false)

    @Test fun keyboardInputRetiresDelayedBottomWordReveal() = checkDelayedBottomWord(true)

    @Test fun presentStationaryBottomWordPansWithoutChangingZoomOrPage() = checkDelayedBottomWord(false, horizontal = true)

    private fun checkDelayedBottomWord(keyboardTakesOver: Boolean, horizontal: Boolean = false) {
        val deferred = CompletableDeferred<PageTextSelection>()
        val queries = AtomicInteger()
        val viewport = ViewportState(zoom = if (horizontal) 2f else 1f)
        Fixture(779L, 1600, horizontal = horizontal, initialViewport = viewport, query = { _, _, _, _ ->
            queries.incrementAndGet()
            deferred.await()
        }).use { fixture ->
            var bottom = 0f
            fixture.ui {
                val page = requireNotNull(fixture.pages.layoutManager?.findViewByPosition(0))
                val visible = Rect().also { assertTrue(page.getLocalVisibleRect(it)) }
                val geometry = requireNotNull(fixture.pages.pageGeometry(0))
                bottom = geometry.sourceAt(visible.exactCenterX(), visible.bottom.toFloat()).y / geometry.fullHeight
            }
            assertTrue(bottom in 0.1f..0.9f)
            val endpoint = bottom + .03f
            val before = fixture.point(0, .6f, endpoint)
            val point = fixture.point(0, .45f, bottom - .02f)
            fixture.touch.send(MotionEvent.ACTION_DOWN, point)
            fixture.await("The initial word query starts") { queries.get() == 1 }
            fixture.touch.send(MotionEvent.ACTION_MOVE, point.plus(1f, 0f))
            fixture.touch.send(MotionEvent.ACTION_UP, point)
            assertFalse(fixture.selected(0))
            assertFalse(fixture.contains(fixture.point(0, .6f, endpoint)))
            if (keyboardTakesOver) fixture.ui {
                val tab = android.view.KeyEvent.KEYCODE_TAB
                fixture.pages.onKeyDown(tab, android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, tab))
            }
            deferred.complete(PageTextSelection("done", listOf(TextBox(0, 4, .3f, bottom - .04f, .6f, endpoint)),
                TextBoundary(0, .3f, endpoint), TextBoundary(4, .6f, endpoint)))
            fixture.await("The delayed word becomes selected") { fixture.selected(0) }
            fixture.frames()
            assertEquals(1, queries.get())
            assertEquals(!keyboardTakesOver, fixture.contains(fixture.point(0, .6f, endpoint)))
            if (horizontal) {
                val after = fixture.point(0, .6f, endpoint)
                assertEquals(before.x, after.x, 1f)
                assertTrue(after.y < before.y)
                fixture.ui {
                    val shown = requireNotNull(fixture.pages.displayedPagePose(0))
                    assertEquals(viewport.zoom, shown.zoom, 0f)
                    assertEquals(viewport.rotation, shown.rotation)
                }
            }
            if (!keyboardTakesOver) {
                fixture.handle(0, true)
                fixture.handle(0, false)
            }
        }
    }

    @Test fun overlappingWordSelectionKeepsItsIdentityWithWarmAndDelayedGeometry() {
        val source = PageText("large small tail", listOf(
            TextBox(0, 5, .1f, .1f, .8f, .5f), TextBox(6, 11, .3f, .2f, .4f, .3f),
            TextBox(12, 16, .82f, .2f, .9f, .3f)))
        for (timing in 0..2) Fixture(754L + timing, 160,
            text = if (timing == 0) mapOf(0 to source) else emptyMap()).use { fixture ->
            val press = fixture.point(0, .35f, .25f)
            try {
                fixture.touch.send(MotionEvent.ACTION_DOWN, press)
                SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 80)
                if (timing != 0) fixture.await("Missing geometry must be requested") { fixture.requested.get() == 0 }
                if (timing == 1) {
                    fixture.bind { copy(text = mapOf(0 to source)) }
                    fixture.await("Metadata arriving while held must select the original smaller word") { fixture.selected(0) }
                    fixture.frames()
                }
                val end = if (timing == 2) fixture.point(0, .85f, .25f) else press
                if (timing == 2) fixture.touch.send(MotionEvent.ACTION_MOVE, end)
                fixture.touch.send(MotionEvent.ACTION_UP, end)
                if (timing == 2) fixture.bind { copy(text = mapOf(0 to source)) }
                fixture.await("Warm and delayed geometry must preserve the original word identity") { fixture.selected(0) }
                fixture.assertHandle(0, true, .3f, .3f)
                fixture.assertHandle(0, false, if (timing == 2) .9f else .4f, .3f)
            } finally { fixture.touch.cancel() }
        }
    }

    @Test fun retainedCachedHandlesKeepTheirRangeWhenMetadataIsEvictedAndReloaded() {
        val source = PageText("one,two", listOf(TextBox(0, 3, .1f, .1f, .4f, .2f),
            TextBox(3, 4, .4f, .1f, .45f, .2f), TextBox(4, 7, .45f, .1f, .75f, .2f)))
        Fixture(756L, 160, text = mapOf(0 to source)).use { fixture ->
            val clipboard = ClipboardOracle(fixture)
            try {
                for (delayed in listOf(false, true)) for (movingStart in listOf(false, true)) {
                    fixture.bind { copy(text = emptyMap()) }
                    fixture.bind { copy(text = mapOf(0 to source.copy())) }
                    fixture.touch.longPress(fixture.point(0, .425f, .15f))
                    fixture.await("The punctuation word must be selected") { fixture.selected(0) }
                    fixture.assertHandle(0, true, .4f, .2f)
                    fixture.assertHandle(0, false, .45f, .2f)
                    fixture.bind { copy(text = emptyMap()) }
                    if (!delayed) fixture.bind { copy(text = mapOf(0 to source.copy())) }
                    val grab = fixture.handle(0, movingStart).plus(if (movingStart) -2f * fixture.density else 2f * fixture.density,
                        2f * fixture.density)
                    try {
                        fixture.touch.send(MotionEvent.ACTION_DOWN, grab)
                        fixture.touch.send(MotionEvent.ACTION_MOVE, grab)
                        if (delayed) fixture.bind { copy(text = mapOf(0 to source.copy())) }
                        fixture.frames()
                        fixture.assertHandle(0, true, .4f, .2f)
                        fixture.assertHandle(0, false, .45f, .2f)
                        val geometry = fixture.geometry(0)
                        val excursion = grab.plus((if (movingStart) -.1f else .1f) * geometry.scale,
                            -.02f * geometry.fullHeight * geometry.scale)
                        fixture.touch.send(MotionEvent.ACTION_MOVE, excursion)
                        fixture.await("A retained cached handle must extend against its original geometry") {
                            fixture.handleNear(0, movingStart, fixture.point(0, if (movingStart) .1f else .75f, .2f))
                        }
                        clipboard.copyAndAwait(if (movingStart) "one," else ",two")
                        fixture.touch.send(MotionEvent.ACTION_MOVE, grab)
                        fixture.await("Returning a cached handle must restore the punctuation range") {
                            fixture.handleNear(0, true, fixture.point(0, .4f, .2f)) &&
                                fixture.handleNear(0, false, fixture.point(0, .45f, .2f))
                        }
                        fixture.touch.send(MotionEvent.ACTION_UP, grab)
                        clipboard.copyAndAwait(",")
                        assertTrue(fixture.action("Clear text selection"))
                        fixture.await("Clear must remove copied range actions") { !fixture.hasAction("Copy selected text") }
                    } finally { fixture.touch.cancel() }
                }
            } finally { clipboard.restore() }
        }
    }

    @Test fun queriedHandlesPreserveOffCenterGrabsInNormal() = checkQueriedHandleGrab(false)
    @Test fun queriedHandlesPreserveOffCenterGrabsInPresent() = checkQueriedHandleGrab(true)
    @Test fun queriedHandlesKeepOutsideCropGrabsInNormal() =
        checkQueriedHandleGrab(false, boundary = true, crop = RectF(.1f, .1f, .9f, .7f))
    @Test fun queriedHandlesKeepOutsideCropGrabsInPresent() =
        checkQueriedHandleGrab(true, boundary = true, crop = RectF(.1f, .1f, .9f, .7f))
    @Test fun queriedHandlesKeepOutsidePageEndGrabsInPresent() = checkQueriedHandleGrab(true, boundary = true)

    private fun checkQueriedHandleGrab(horizontal: Boolean, boundary: Boolean = false, crop: RectF? = null) {
        val endpointY = if (boundary) crop?.bottom ?: 1f else .55f
        val initial = PageTextSelection("initial", listOf(TextBox(0, 7, .25f, endpointY - .2f, .75f, endpointY)),
            TextBoundary(10, .25f, endpointY), TextBoundary(17, .75f, endpointY))
        val queries = AtomicInteger()
        val phase = AtomicInteger()
        val calls = AtomicInteger()
        val cancelled = AtomicInteger()
        val requested = AtomicReference<Pair<PointF, PointF>>()
        val releaseQuery = AtomicReference<CompletableDeferred<Unit>>()
        Fixture(753L, if (boundary) 80 else 400, horizontal = horizontal, crop = crop,
            query = { _, _, start, end ->
                queries.incrementAndGet()
                if (phase.get() == 0) initial else {
                    requested.set(PointF(start.x, start.y) to PointF(end.x, end.y))
                    val call = calls.incrementAndGet()
                    try {
                        if (phase.get() == 3 && call == 1) requireNotNull(releaseQuery.get()).await()
                        if (phase.get() == 2) awaitCancellation()
                    } catch (failure: CancellationException) {
                        cancelled.incrementAndGet()
                        throw failure
                    }
                    PageTextSelection("changed", initial.boxes,
                        TextBoundary(10, start.x, start.y), TextBoundary(17, end.x, end.y))
                }
            }).use { fixture ->
            if (boundary) {
                val outside = fixture.point(0, .25f, endpointY).plus(6f * fixture.density, 8f * fixture.density)
                assertTrue("Boundary press must remain inside the reader viewport", fixture.contains(outside))
                fixture.touch.longPress(outside)
                fixture.frames()
                assertEquals("Ordinary press beyond the page/crop must remain a word miss", 0, queries.get())
                assertFalse(fixture.selected(0))
            }
            fixture.touch.longPress(fixture.point(0, .5f, (crop?.top ?: 0f) + (crop?.height() ?: 1f) / 2f))
            fixture.await("The query must publish selection handles") { fixture.selected(0) }
            fixture.frames()
            val geometry = fixture.geometry(0)
            for (movingStart in listOf(true, false)) {
                val original = fixture.handle(0, movingStart)
                val grab = original.plus(6f * fixture.density, 8f * fixture.density)
                val displacement = PointF(32f * fixture.density, if (boundary) -12f * fixture.density else 0f)
                assertTrue("The accepted grab must stay in the reader viewport", fixture.contains(grab))
                if (boundary) assertTrue("The accepted grab must be outside the rendered source edge",
                    fixture.sourcePoint(0, grab).y > endpointY)
                phase.set(1)
                calls.set(0)
                try {
                    fixture.touch.send(MotionEvent.ACTION_DOWN, grab)
                    fixture.touch.send(MotionEvent.ACTION_UP, grab)
                    fixture.frames()
                    assertEquals("A stationary off-center handle grab must not query a different range", 0, calls.get())
                    assertTrue(fixture.handleNear(0, movingStart, original))
                    fixture.touch.send(MotionEvent.ACTION_DOWN, grab)
                    fixture.touch.send(MotionEvent.ACTION_MOVE, grab.plus(displacement))
                    fixture.await("A moved handle must query the displaced endpoint") { calls.get() == 1 }
                    assertRequest(requireNotNull(requested.get()), movingStart, endpointY, displacement, geometry, 1f)
                    fixture.await("The changed query must move the visible handle") {
                        fixture.handleNear(0, movingStart, original.plus(displacement))
                    }
                    fixture.touch.send(MotionEvent.ACTION_MOVE, grab)
                    fixture.await("Returning the held finger must restore the initial selection") {
                        fixture.handleNear(0, movingStart, original)
                    }
                    assertEquals("Exact original range must restore without another point query", 1, calls.get())
                    phase.set(2)
                    val cancellationsBefore = cancelled.get()
                    fixture.touch.send(MotionEvent.ACTION_MOVE, grab.plus(displacement))
                    fixture.await("The pending displacement query must start") { calls.get() == 2 }
                    fixture.touch.send(MotionEvent.ACTION_MOVE, grab)
                    fixture.await("Returning to the initial point must revoke a pending query") { cancelled.get() > cancellationsBefore }
                    fixture.touch.send(MotionEvent.ACTION_UP, grab)
                    fixture.frames()
                    assertEquals(2, calls.get())
                    assertTrue(fixture.handleNear(0, movingStart, original))

                    phase.set(3)
                    calls.set(0)
                    releaseQuery.set(CompletableDeferred())
                    val beforeCoalescing = cancelled.get()
                    fixture.touch.send(MotionEvent.ACTION_DOWN, grab)
                    fixture.touch.send(MotionEvent.ACTION_MOVE, grab.plus(displacement))
                    fixture.await("The first coalesced query must start") { calls.get() == 1 }
                    fixture.touch.send(MotionEvent.ACTION_MOVE, grab.plus(displacement, 1.25f))
                    fixture.touch.send(MotionEvent.ACTION_MOVE, grab.plus(displacement, 1.5f))
                    fixture.frames()
                    assertEquals("Pending pointer targets must not start parallel reads", 1, calls.get())
                    assertEquals("Replacing a pending target must not cancel the active read", beforeCoalescing, cancelled.get())
                    releaseQuery.get().complete(Unit)
                    fixture.await("Only the latest pending target must follow") { calls.get() == 2 }
                    assertRequest(requireNotNull(requested.get()), movingStart, endpointY, displacement, geometry, 1.5f)
                    fixture.touch.send(MotionEvent.ACTION_MOVE, grab)
                    fixture.touch.send(MotionEvent.ACTION_UP, grab)
                    fixture.frames()
                    assertEquals("Returning to the grab must keep the original range", 2, calls.get())
                    assertTrue(fixture.handleNear(0, movingStart, original))
                } finally { fixture.touch.cancel() }
            }
        }
    }

    private fun assertRequest(request: Pair<PointF, PointF>, movingStart: Boolean, endpointY: Float,
        displacement: PointF, geometry: NativePageGeometry, factor: Float) {
        val moving = if (movingStart) request.first else request.second
        val fixed = if (movingStart) request.second else request.first
        assertEquals((if (movingStart) .25f else .75f) + displacement.x * factor / geometry.scale, moving.x, .0001f)
        assertEquals(endpointY + displacement.y * factor / (geometry.scale * geometry.fullHeight), moving.y, .0001f)
        assertEquals(if (movingStart) .75f else .25f, fixed.x, .0001f)
        assertEquals(endpointY, fixed.y, .0001f)
    }

    @Test fun delayedMetadataForAnOlderPressCannotReplaceANewerCachedSelection() {
        val older = PageText("older", listOf(TextBox(0, 5, .25f, .2f, .75f, .8f)))
        val newer = PageText("newer", listOf(TextBox(0, 5, .25f, .2f, .75f, .8f)))
        Fixture(752L, 80, count = 2, text = mapOf(1 to newer), failedPages = setOf(1)).use { fixture ->
            val renderedPages = fixture.state.images
            fixture.touch.longPress(fixture.point(0, .5f, .5f))
            fixture.await("The missing first page must request its text") { fixture.requested.get() == 0 }
            fixture.touch.longPress(fixture.point(1, .5f, .5f))
            fixture.await("The newer cached press must select page 2") { fixture.selected(1) }
            assertFalse(fixture.selected(0))
            fixture.bind { copy(text = text + (0 to older)) }
            fixture.frames()
            assertTrue("Older metadata must not replace the newer selection", fixture.selected(1))
            assertFalse(fixture.selected(0))

            val retained = listOf("Zoom in", "Read document text", "Clear text selection").map(fixture::captureAction)
            val retiredClearClick = fixture.captureClick("Clear")
            fixture.bind { copy(images = images.filterKeys { it == 0 }) }
            val retainedRetryClick = fixture.captureClick("Retry page 2")
            fixture.bind { copy(active = false) }
            fixture.await("Inactive page actions must disappear") { !fixture.hasAction("Zoom in") }
            fixture.ui {
                retained.forEach { assertFalse("Retained accessibility action accepted inactive ownership", it()) }
                retiredClearClick()
                retainedRetryClick()
            }
            fixture.frames()
            assertEquals("A retained Read action ran behind an inactive surface", 0, fixture.reads.get())
            assertEquals("A retained Retry button ran behind an inactive surface", 0, fixture.retries.get())
            fixture.bind { copy(images = renderedPages, active = true) }
            fixture.await("Inactive actions must retain the selection") { fixture.selected(1) && fixture.hasAction("Select all text") }
            val retainedSelectAll = fixture.captureAction("Select all text")
            val retainedSelectAllClick = fixture.captureClick("Select all")
            val currentClearClick = fixture.captureClick("Clear")
            fixture.ui {
                currentClearClick()
                assertFalse("Clear must revoke Select all before another frame", retainedSelectAll())
                retainedSelectAllClick()
            }
            fixture.frames()
            assertFalse(fixture.selected(0))
            assertFalse("Retained Select all must not resurrect a cleared selection", fixture.selected(1))
            assertFalse(fixture.hasAction("Copy selected text"))
            fixture.touch.longPress(fixture.point(1, .5f, .5f))
            fixture.await("A fresh press must restore selection actions") { fixture.selected(1) && fixture.hasAction("Select all text") }
            assertTrue(fixture.action("Select all text"))
            fixture.frames()
            assertTrue(fixture.selected(1))
            assertTrue(fixture.hasAction("Copy selected text"))
            fixture.touch.longPress(fixture.point(1, .05f, .5f))
            fixture.await("A blank cached press must clear the old selection") {
                !fixture.selected(0) && !fixture.selected(1)
            }
            fixture.frames()
            assertFalse("A successful empty hit must remain quiet", fixture.hasSelectionNotice())
            assertFalse(fixture.hasAction("Copy selected text"))
            fixture.touch.longPress(fixture.point(1, .5f, .5f))
            fixture.await("Page 2 must select again before the pending-metadata check") { fixture.selected(1) }
            fixture.bind { copy(text = mapOf(1 to newer)) }
            fixture.requested.set(-1)
            fixture.touch.longPress(fixture.point(0, .5f, .5f))
            fixture.await("The missing-page press must request its text again") { fixture.requested.get() == 0 }
            assertFalse(fixture.selected(0))
            assertFalse("A new valid press must clear the older range before metadata arrives", fixture.selected(1))
            assertFalse(fixture.hasAction("Copy selected text"))
            val beforeTap = fixture.taps.get()
            val tapPoint = fixture.point(1, .5f, .5f)
            fixture.touch.send(MotionEvent.ACTION_DOWN, tapPoint)
            fixture.touch.send(MotionEvent.ACTION_UP, tapPoint)
            fixture.await("The newer ordinary tap must keep its chrome action") { fixture.taps.get() == beforeTap + 1 }
            fixture.bind { copy(text = text + (0 to older)) }
            fixture.frames()
            assertFalse("An older pending selection appeared after a newer tap", fixture.selected(0))
            assertFalse(fixture.selected(1))
            assertFalse(fixture.hasAction("Copy selected text"))
        }
    }

    @Test fun readTextActionRequiresAvailableRouteAndReturnsItsDispatchResult() {
        Fixture(758L, 160).use { fixture ->
            val label = "Read document text"
            val action = fixture.captureAction(label)
            assertTrue(fixture.action(label))
            assertEquals(1, fixture.reads.get())

            fixture.ui {
                fixture.readAccepted = false
                assertFalse("The current route declined to enter Text", action())
            }
            fixture.bind { copy(canReadDocumentText = false) }
            assertFalse(fixture.hasAction(label))
            fixture.ui {
                fixture.readAccepted = true
                assertFalse("A retained action must respect current availability", action())
            }
            assertEquals(1, fixture.reads.get())
        }
    }

    private class Fixture(identity: Long, bitmapHeight: Int, count: Int = 1, horizontal: Boolean = false,
        crop: RectF? = null, text: Map<Int, PageText> = emptyMap(), failedPages: Set<Int> = emptySet(),
        initialViewport: ViewportState = ViewportState(),
        query: (suspend (Long, Int, PointF, PointF) -> PageTextSelection?)? = null) : AutoCloseable {
        val scenario = launchReaderTestActivity()
        val image = Bitmap.createBitmap(400, bitmapHeight, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val requested = AtomicInteger(-1)
        val taps = AtomicInteger()
        val reads = AtomicInteger()
        val retries = AtomicInteger()
        val viewportChanges = AtomicInteger()
        val gestureEnds = AtomicInteger()
        val zoomNotifications = AtomicInteger()
        var zoomActive = false
        fun zoomCallbackCounts() = listOf(viewportChanges.get(), gestureEnds.get(), zoomNotifications.get())
        var readAccepted = true
        lateinit var pages: NativeReaderPages
        lateinit var touch: Touch
        var density = 1f
        var state = NativeReaderPagesState(identity, count, 0, 0f, initialViewport, 0L,
            (0 until count).associateWith { ReaderPageImage(image, crop) },
            (0 until count).associateWith { bitmapHeight / 400f * (crop?.height() ?: 1f) / (crop?.width() ?: 1f) },
            emptyMap(), text, failedPages, null, horizontal, true, false, false, Color.WHITE,
            0, 0, ReaderSelectionToolbarInsets(), query != null, canReadDocumentText = true)
        init {
            try {
                ui { activity ->
                    density = activity.resources.displayMetrics.density
                    pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                        allowed = { it == identity }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                        viewport = { _, _ -> viewportChanges.incrementAndGet() }, gestureEnd = { gestureEnds.incrementAndGet() },
                        zoomAnimation = { _, active -> zoomActive = active; zoomNotifications.incrementAndGet() }, currentPage = { _, _ -> },
                        navigationSettled = {}, scrollDirection = { _, _ -> }, tap = { taps.incrementAndGet() },
                        revealControls = { false }, retryPage = { _, _ -> retries.incrementAndGet() },
                        readText = {
                            if (!readAccepted) false else {
                                reads.incrementAndGet()
                                true
                            }
                        }, requestPageText = { _, page -> requested.set(page) },
                        selectPageText = query, visibleRegions = { _, _ -> }))
                    activity.setContentView(FrameLayout(activity).apply {
                        addView(pages, FrameLayout.LayoutParams(-1, -1))
                        addView(pages.selectionNoticeView, FrameLayout.LayoutParams(-1, -2, android.view.Gravity.BOTTOM))
                    })
                    pages.bind(state)
                }
                await("Owned native selection pages must be focused, laid out, and visible") {
                    var ready = false
                    ui { ready = it.window.decorView.hasWindowFocus() && (0 until count).all { page ->
                        pages.pageGeometry(page) != null && pages.layoutManager?.findViewByPosition(page)?.isShown == true } }
                    ready
                }
                touch = Touch(scenario)
                frames()
            } catch (failure: Throwable) {
                close()
                throw failure
            }
        }
        fun ui(action: (ReaderTestActivity) -> Unit) = scenario.onActivity { activity ->
            activity.verifyTestDisplay()
            action(activity)
        }
        fun bind(change: NativeReaderPagesState.() -> NativeReaderPagesState) = ui {
            state = state.change()
            pages.bind(state)
        }
        fun geometry(page: Int): NativePageGeometry {
            var result: NativePageGeometry? = null
            ui { result = pages.pageGeometry(page) }
            return requireNotNull(result)
        }
        fun point(page: Int, x: Float, y: Float): PointF {
            var result: PointF? = null
            ui {
                val child = requireNotNull(pages.layoutManager?.findViewByPosition(page))
                val geometry = requireNotNull(pages.pageGeometry(page))
                val location = IntArray(2).also(child::getLocationInWindow)
                result = geometry.itemAt(x, y * geometry.fullHeight).plus(location[0].toFloat(), location[1].toFloat())
            }
            return requireNotNull(result)
        }
        fun sourcePoint(page: Int, windowPoint: PointF): PointF {
            var result: PointF? = null
            ui {
                val child = requireNotNull(pages.layoutManager?.findViewByPosition(page))
                val geometry = requireNotNull(pages.pageGeometry(page))
                val location = IntArray(2).also(child::getLocationInWindow)
                val source = geometry.sourceAt(windowPoint.x - location[0], windowPoint.y - location[1])
                result = PointF(source.x, source.y / geometry.fullHeight)
            }
            return requireNotNull(result)
        }
        fun contains(point: PointF): Boolean {
            var result = false
            ui {
                val location = IntArray(2).also(pages::getLocationInWindow)
                result = point.x >= location[0] && point.x < location[0] + pages.width &&
                    point.y >= location[1] && point.y < location[1] + pages.height
            }
            return result
        }
        fun handle(page: Int, start: Boolean): PointF {
            var result: PointF? = null
            ui { activity ->
                val child = requireNotNull(pages.layoutManager?.findViewByPosition(page))
                val node = requireNotNull(nativeTestSelectionHandleProvider(child)?.createAccessibilityNodeInfo(if (start) 1 else 2))
                try {
                    assertEquals(if (start) "Selection start handle" else "Selection end handle", node.contentDescription.toString())
                    val bounds = Rect().also(node::getBoundsInScreen)
                    val screen = IntArray(2).also(activity.window.decorView::getLocationOnScreen)
                    val window = IntArray(2).also(activity.window.decorView::getLocationInWindow)
                    result = PointF(bounds.exactCenterX() - screen[0] + window[0], bounds.exactCenterY() - screen[1] + window[1])
                } finally { node.recycle() }
            }
            return requireNotNull(result)
        }
        fun handleNear(page: Int, start: Boolean, expected: PointF) =
            handle(page, start).let { hypot(it.x - expected.x, it.y - expected.y) < 2f }
        fun assertHandle(page: Int, start: Boolean, x: Float, y: Float) =
            assertTrue("${if (start) "Start" else "End"} handle must match the authored text boundary", handleNear(page, start, point(page, x, y)))
        fun selected(page: Int): Boolean {
            var selected = false
            ui { selected = pages.layoutManager?.findViewByPosition(page)?.let {
                val node = it.createAccessibilityNodeInfo()
                try { AccessibilityNodeInfoCompat.wrap(node).stateDescription?.contains("text selected") == true }
                finally { node.recycle() }
            } == true }
            return selected
        }
        fun captureAction(label: String): () -> Boolean {
            var action: (() -> Boolean)? = null
            ui { action = nativeTestAction(pages, label) }
            return requireNotNull(action) { "Native reader action missing: $label" }
        }
        fun hasAction(label: String): Boolean {
            var found = false
            ui { found = nativeTestAction(pages, label) != null }
            return found
        }
        fun action(label: String): Boolean {
            var result = false
            ui { result = nativeTestAction(pages, label)?.invoke() == true }
            return result
        }
        fun captureClick(label: String): () -> Boolean {
            var view: View? = null
            fun clickableAncestor(labelled: View, window: View): View? {
                var candidate: View? = labelled
                while (candidate != null) {
                    if (candidate.isClickable) return candidate
                    if (candidate === window) break
                    candidate = candidate.parent as? View
                }
                return null
            }
            await("Native selection button must be attached: $label") {
                ui { activity ->
                    val windows = activity.testViewWindows()
                    view = windows.asSequence().mapNotNull { window ->
                        nativeTestViews(window).filter {
                            it is TextView && it.text.toString().equals(label, ignoreCase = true) && it.isShown
                        }.mapNotNull { labelled ->
                            // A labelled native control may place its text inside a clickable parent.
                            clickableAncestor(labelled, window)
                        }.firstOrNull()
                    }.firstOrNull()
                }
                view != null
            }
            val retained = requireNotNull(view)
            return { retained.performClick() }
        }
        fun hasSelectionNotice(): Boolean {
            var shown = false
            ui { shown = pages.selectionNoticeView.isShown }
            return shown
        }
        fun frames() {
            val done = CountDownLatch(1)
            lateinit var decor: View
            var remaining = 3
            val callback = object : Runnable {
                override fun run() { if (--remaining == 0) done.countDown() else decor.postOnAnimation(this) }
            }
            ui { decor = it.window.decorView; decor.postOnAnimation(callback) }
            try { assertTrue("The owned native selection window did not deliver three frames", done.await(5, TimeUnit.SECONDS)) }
            finally { ui { decor.removeCallbacks(callback) } }
        }
        fun await(message: String, predicate: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 5_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (predicate()) return
                SystemClock.sleep(16)
            }
            fail(message)
        }
        override fun close() {
            try {
                if (::touch.isInitialized) touch.cancel()
                if (::pages.isInitialized) ui { pages.dispose() }
            } finally { try { scenario.close() } finally { image.recycle() } }
        }
    }

    private class ClipboardOracle(private val fixture: Fixture) {
        private val sentinel = "selection-test-" + UUID.randomUUID()
        private var previous: ClipData? = null
        private val ownedValues = mutableSetOf(sentinel)
        init {
            fixture.ui { activity ->
                check(activity.window.decorView.hasWindowFocus())
                val clipboard = activity.getSystemService(ClipboardManager::class.java)
                previous = clipboard.primaryClip
                check(previous?.let { clip -> (0 until clip.itemCount).all {
                    val item = clip.getItemAt(it); item.text != null && item.uri == null && item.intent == null
                } } != false) { "Selection clipboard test requires a restorable plain-text clipboard" }
                clipboard.setPrimaryClip(ClipData.newPlainText(sentinel, sentinel))
            }
        }
        fun copyAndAwait(expected: String) {
            ownedValues += expected
            assertTrue(fixture.action("Copy selected text"))
            fixture.await("Copy must place exactly the authored selection on the Android clipboard") {
                var matches = false
                fixture.ui { activity ->
                    check(activity.window.decorView.hasWindowFocus())
                    val clip = activity.getSystemService(ClipboardManager::class.java).primaryClip
                    matches = clip?.itemCount == 1 && clip.getItemAt(0).text?.toString() == expected
                }
                matches
            }
        }
        fun restore() = fixture.ui { activity ->
            val clipboard = activity.getSystemService(ClipboardManager::class.java)
            val current = clipboard.primaryClip
            if (current?.itemCount == 1 && current.getItemAt(0).text?.toString() in ownedValues) {
                previous?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip()
            }
        }
    }

    /** Dispatch only into the originally admitted, attached, focused activity window. */
    private class Touch(scenario: ActivityScenario<ReaderTestActivity>) {
        private lateinit var owner: ReaderTestActivity
        private lateinit var root: View
        private val origin = IntArray(2)
        private var downAt = 0L
        private var pressed: PointF? = null
        init {
            scenario.onActivity { activity ->
                activity.verifyTestDisplay()
                owner = activity
                root = activity.window.decorView
                check(root.isAttachedToWindow && root.hasWindowFocus())
                root.getLocationInWindow(origin)
            }
        }
        fun send(action: Int, point: PointF, onDispatched: ((Boolean, String) -> Unit)? = null) {
            if (action == MotionEvent.ACTION_DOWN) downAt = SystemClock.uptimeMillis()
            var handled = false
            var detail = ""
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                check(!owner.isFinishing && !owner.isDestroyed && owner.lifecycle.currentState == Lifecycle.State.RESUMED) {
                    "The originally admitted selection Activity is no longer resumed"
                }
                owner.verifyTestDisplay()
                check(owner.window.decorView === root && root.isAttachedToWindow && root.hasWindowFocus())
                val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action,
                    point.x - origin[0], point.y - origin[1], 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                try {
                    handled = root.dispatchTouchEvent(event)
                    detail = "action=${MotionEvent.actionToString(event.action)} " +
                        "time=${event.eventTime} downTime=${event.downTime} " +
                        "windowPoint=$point rootPoint=(${event.x},${event.y}) handled=$handled"
                } finally { event.recycle() }
            }
            pressed = if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) null else point
            onDispatched?.invoke(handled, detail)
        }
        fun cancel() { pressed?.let { send(MotionEvent.ACTION_CANCEL, it) } }
        fun longPress(point: PointF, whileHeld: () -> Unit = {},
            onDispatched: ((Boolean, String) -> Unit)? = null) {
            try {
                send(MotionEvent.ACTION_DOWN, point, onDispatched)
                SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 80)
                whileHeld()
                send(MotionEvent.ACTION_UP, point, onDispatched)
            } finally { cancel() }
        }
    }
}

private fun PointF.plus(x: Float, y: Float) = PointF(this.x + x, this.y + y)
private fun PointF.plus(other: PointF, factor: Float = 1f) = plus(other.x * factor, other.y * factor)
