package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextSelection
import app.smallthingz.alldoc.engine.TextBoundary
import app.smallthingz.alldoc.engine.PageSearchBounds
import app.smallthingz.alldoc.engine.PageTextScope
import app.smallthingz.alldoc.engine.TextBox
import app.smallthingz.alldoc.state.ViewportState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class NativeSelectionEdgeAnchorTest {
    @Test fun selectionEdgeScrollPublishesAndSavesItsPlacedAnchor() {
        for (restored in listOf(false, true)) Fixture().use { f ->
            if (restored) f.restoreBookmark()
            val intent = f.intent()
            f.selectStart()
            f.ui {
                assertEquals("Stationary selection retains placement intent", intent, f.intentOnMain())
                assertEquals(0, f.positionWrites)
                assertEquals(0 to 0f, f.saved)
            }
            f.grabEnd()
            f.send(MotionEvent.ACTION_MOVE, PointF(f.width / 2f, f.height - 2f))
            f.await("The held edge scroll must expose page two") {
                val row = f.pages.layoutManager?.findViewByPosition(2)
                if (row == null || row.top > -f.pages.height / 10 || f.pages.pageGeometry(2) == null) false else {
                    val tip = f.pointOnMain(2, .5f, .225f)
                    val finger = PointF(tip.x + f.grabDelta.x, tip.y + f.grabDelta.y)
                    if (finger.y !in f.pages.height * .2f..f.pages.height * .8f) false else {
                        f.sendOnMain(MotionEvent.ACTION_MOVE, finger)
                        f.sendOnMain(MotionEvent.ACTION_UP, finger)
                        true
                    }
                }
            }
            f.await("Release must publish and save the first visible row") {
                f.anchor.first == 2 && f.saved == f.anchor && f.reading == 2 &&
                    nativeTestAction(f.pages, "Copy selected text") != null &&
                    !f.pages.isLayoutRequested && !f.pages.hasPendingAdapterUpdates()
            }
            f.ui {
                val layout = f.pages.layoutManager as LinearLayoutManager
                val index = layout.findFirstVisibleItemPosition()
                val row = requireNotNull(layout.findViewByPosition(index))
                val expected = (f.pages.paddingTop - row.top).toFloat() /
                    (row.height + (row.layoutParams as RecyclerView.LayoutParams).bottomMargin)
                assertEquals(2, index)
                assertEquals(index, f.anchor.first)
                assertEquals(expected.coerceIn(0f, 1f), f.anchor.second, .0001f)
                assertTrue("Actual selection scrolling must exercise the idle listener path", f.idleMoves > 0)
                assertEquals(0, f.nonIdleMoves)
                assertFalse(f.intentOnMain().first)
                assertNull(f.intentOnMain().second)
                assertEquals(0, f.stalePositionWrites)
            }
            val moved = f.anchor
            f.rebind()
            f.frames()
            f.ui {
                assertEquals("A late same-owner image bind retains the new bookmark", moved, f.anchor)
                assertEquals(moved, f.saved)
                assertEquals(2, (f.pages.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition())
            }
            f.navigate(0, .15f)
            f.await("Later explicit navigation must own its requested placement") { f.atRequestedPlacement(0, .15f) }
            f.frames()
            f.ui {
                assertEquals(0 to .15f, f.anchor)
                assertTrue(f.intentOnMain().first)
            }
        }
    }

    @Test fun blockedAndRetiredSelectionEdgesPreserveTheCurrentIntent() {
        for (ending in listOf("blocked", "inactive", "replacement")) Fixture().use { f ->
            f.restoreBookmark()
            f.selectStart()
            val intent = f.intent()
            var stopped = 0
            f.ui { stopped = requireNotNull(f.pages.layoutManager?.findViewByPosition(0)).top }
            f.grabEnd()
            f.ui {
                val edge = if (ending == "blocked") 2f else f.pages.height - 2f
                if (ending == "blocked") assertFalse(f.pages.canScrollVertically(-1))
                f.sendOnMain(MotionEvent.ACTION_MOVE, PointF(f.pages.width / 2f, edge))
                when (ending) {
                    "inactive" -> f.deactivateOnMain()
                    "replacement" -> f.replaceOnMain(1, .2f)
                }
            }
            f.frames()
            if (ending == "replacement") {
                f.await("A queued old edge must leave the replacement placement intact") { f.atRequestedPlacement(1, .2f) }
                f.frames()
                f.ui {
                    assertEquals(1 to .2f, f.anchor)
                    assertTrue(f.intentOnMain().first)
                    assertEquals(0, f.stalePositionWrites)
                }
            } else {
                if (ending == "blocked") f.send(MotionEvent.ACTION_CANCEL, PointF(f.width / 2f, 2f))
                f.frames()
                f.ui {
                    assertEquals(stopped, requireNotNull(f.pages.layoutManager?.findViewByPosition(0)).top)
                    assertEquals(intent, f.intentOnMain())
                    assertEquals(0, f.positionWrites)
                    assertEquals(0 to 0f, f.anchor)
                }
            }
        }
    }

    @Test fun searchPublishedDuringSelectionYieldsOnlyToAnAdmittedEdge() {
        for (admitted in listOf(false, true)) Fixture().use { f ->
            f.selectStart()
            f.grabEnd()
            f.ui {
                if (!admitted) assertFalse(f.pages.canScrollVertically(-1))
                f.sendOnMain(MotionEvent.ACTION_MOVE,
                    PointF(f.pages.width / 2f, if (admitted) f.pages.height - 2f else 2f))
                f.publishColdSearchOnMain()
                assertNotNull("Search must be pending before the next edge frame", f.searchOnMain())
            }
            if (admitted) {
                f.await("Admitted edge movement must cancel the search publication") {
                    f.idleMoves > 0 && f.searchOnMain() == null
                }
            } else {
                f.frames()
                f.ui {
                    assertNotNull("A blocked edge preserves the pending search", f.searchOnMain())
                    assertEquals(0, f.positionWrites)
                }
            }
            f.send(MotionEvent.ACTION_CANCEL, PointF(f.width / 2f, if (admitted) f.height - 2f else 2f))
            f.completeSearchBitmap()
            if (admitted) {
                f.frames()
                f.ui {
                    assertNull(f.searchOnMain())
                    assertTrue("Late pixels must not revive the cancelled reveal", f.hasSelection())
                }
            } else {
                f.await("The preserved search must reveal when its real bitmap arrives") {
                    f.searchOnMain() == null && !f.hasSelection()
                }
            }
        }
    }

    @Test fun lateSelectionQueryCannotOverwriteNewerNavigationOrMovement() {
        for (ending in listOf("revision", "replacement", "move")) Fixture(delayQueries = true).use { f ->
            f.selectStart()
            f.grabEnd()
            f.send(MotionEvent.ACTION_MOVE, PointF(f.width / 2f, f.height - 2f))
            f.await("A real page-two selection query must be suspended") {
                val row = f.pages.layoutManager?.findViewByPosition(2)
                if (row == null || row.top > -f.pages.height / 10 || f.pages.pageGeometry(2) == null) false else {
                    val tip = f.pointOnMain(2, .5f, .225f)
                    val finger = PointF(tip.x + f.grabDelta.x, tip.y + f.grabDelta.y)
                    if (finger.y !in f.pages.height * .2f..f.pages.height * .8f || f.queryEntered == 0) false else {
                        f.sendOnMain(MotionEvent.ACTION_MOVE, finger)
                        f.sendOnMain(MotionEvent.ACTION_UP, finger)
                        true
                    }
                }
            }
            f.await("Release must save its viewport while the selection query is still pending") {
                f.queryReturned == 0 && f.anchor.first == 2 && f.saved == f.anchor
            }
            when (ending) {
                "revision" -> f.navigate(0, .15f)
                "replacement" -> f.ui { f.replaceOnMain(1, .2f) }
                "move" -> {
                    val start = PointF(f.width * .1f, f.height * .6f)
                    f.send(MotionEvent.ACTION_DOWN, start)
                    for (step in 1..8) {
                        f.send(MotionEvent.ACTION_MOVE, PointF(start.x, start.y - f.height * .2f * step / 8))
                        f.frames()
                    }
                    SystemClock.sleep(160)
                    f.send(MotionEvent.ACTION_MOVE, PointF(start.x, start.y - f.height * .2f))
                    f.send(MotionEvent.ACTION_UP, PointF(start.x, start.y - f.height * .2f))
                }
            }
            if (ending == "revision") f.await("New revision must place its row") { f.atRequestedPlacement(0, .15f) }
            if (ending == "replacement") f.await("Replacement must place its row") { f.atRequestedPlacement(1, .2f) }
            f.frames()
            val newer = f.anchor
            val saved = f.saved
            var writes = 0
            var ignoredOldWrites = 0
            var first = -1
            var top = 0
            f.ui {
                writes = f.positionWrites
                ignoredOldWrites = f.stalePositionWrites
                first = (f.pages.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition()
                top = requireNotNull(f.pages.layoutManager?.findViewByPosition(first)).top
                f.completeQuery()
            }
            f.await("The cancelled or superseded backend work must actually return") { f.queryReturned > 0 }
            f.frames()
            f.ui {
                assertEquals("Late selection must not republish a bookmark", writes, f.positionWrites)
                assertEquals(newer, f.anchor)
                assertEquals(saved, f.saved)
                assertEquals(first, (f.pages.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition())
                assertEquals(top, requireNotNull(f.pages.layoutManager?.findViewByPosition(first)).top)
                assertEquals(ignoredOldWrites, f.stalePositionWrites)
            }
        }
    }

    private class Fixture(private val delayQueries: Boolean = false) : AutoCloseable {
        private val scenario = launchReaderTestActivity()
        private val bitmap = Bitmap.createBitmap(40, 80, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        lateinit var pages: NativeReaderPages
        private lateinit var root: View
        private var down = 0L
        private var held: PointF? = null
        var grabDelta = PointF()
        var anchor = 0 to 0f
        var saved = anchor
        var reading = -1
        var positionWrites = 0
        var stalePositionWrites = 0
        var idleMoves = 0
        var nonIdleMoves = 0
        var width = 0
        var height = 0
        private val queryGate = CompletableDeferred<Unit>()
        var queryEntered = 0
        var queryReturned = 0
        private val authored = mapOf(
            0 to PageText("Start tail", listOf(TextBox(0, 5, .25f, .3f, .55f, .35f),
                TextBox(6, 10, .65f, .3f, .85f, .35f))),
            1 to PageText("", emptyList(), scope = PageTextScope.WHOLE_PAGE),
            2 to PageText("Finish extra", listOf(TextBox(0, 6, .25f, .2f, .55f, .25f),
                TextBox(7, 12, .65f, .2f, .85f, .25f))))
        private var state = NativeReaderPagesState(
            identity = 91604L, count = 3, page = 0, fraction = 0f, viewport = ViewportState(), positionRevision = 0L,
            images = (0..2).associateWith { ReaderPageImage(bitmap) },
            aspects = mapOf(0 to 2f, 1 to 2f, 2 to 4f), details = emptyMap(),
            text = if (delayQueries) authored.mapValues { (_, page) ->
                PageText(page.text, emptyList(), scope = PageTextScope.WHOLE_PAGE)
            } else authored,
            failedPages = emptySet(), searchHighlight = null, horizontal = false, active = true,
            accessiblePageText = !delayQueries, retainInactiveRegions = false, paper = Color.WHITE,
            leadingInset = 0, trailingInset = 0, selectionInsets = ReaderSelectionToolbarInsets(),
            supportsPointSelection = delayQueries)

        init {
            try {
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    root = activity.window.decorView
                    pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                        allowed = { it == state.identity && state.active }, visiblePages = { _, _ -> },
                        measuredPageDemand = { id, _, page, displayed ->
                            if (id == state.identity && displayed) reading = page
                        },
                        position = { id, page, fraction ->
                            if (id == state.identity) {
                                anchor = page to fraction
                                state = state.copy(page = page, fraction = fraction)
                                positionWrites++
                            } else stalePositionWrites++
                        },
                        viewport = { _, _ -> }, gestureEnd = { id -> if (id == state.identity) saved = anchor },
                        zoomAnimation = { _, _ -> }, currentPage = { _, _ -> }, navigationSettled = {},
                        scrollDirection = { _, _ -> }, tap = {}, revealControls = { false },
                        retryPage = { _, _ -> }, readText = null, requestPageText = { _, _ -> },
                        selectPageText = if (!delayQueries) null else { _, index, from, to ->
                            if (index == 2) {
                                queryEntered++
                                withContext(NonCancellable) { queryGate.await() }
                            }
                            val source = requireNotNull(authored[index])
                            val selected = if (from == to) nativePageWordSelection(index, source, from)
                                else nativeSelectionPageSlice(index, source,
                                    from.takeUnless { it == PointF() },
                                    to.takeUnless { it == PointF(1f, 1f) }, PointF(1f, 1f))
                            val result = selected?.let {
                                PageTextSelection(it.text, it.boxes.map { box ->
                                    box.copy(start = box.start - it.startOffset, end = box.end - it.startOffset)
                                }, TextBoundary(it.startOffset, it.start.x, it.start.y, it.startRtl),
                                    TextBoundary(it.endOffset, it.end.x, it.end.y, it.endRtl))
                            }
                            if (index == 2) queryReturned++
                            result
                        }, visibleRegions = { _, _ -> }))
                    activity.setContentView(FrameLayout(activity).apply {
                        addView(pages, FrameLayout.LayoutParams(activity.readerDp(240), activity.readerDp(360)))
                    })
                    pages.bind(state)
                    pages.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                        override fun onScrolled(view: RecyclerView, dx: Int, dy: Int) {
                            if (dy != 0) {
                                if (view.scrollState == RecyclerView.SCROLL_STATE_IDLE) idleMoves++ else nonIdleMoves++
                            }
                        }
                    })
                }
                await("Owned measured pages must settle") {
                    width = pages.width; height = pages.height
                    root.hasWindowFocus() && pages.pageGeometry(0) != null && !pages.isLayoutRequested &&
                        !pages.hasPendingAdapterUpdates() && pages.layoutManager?.findViewByPosition(0)?.top == 0
                }
                frames()
                ui { assertTrue("Initial placement must preserve its requested anchor", intentOnMain().first) }
            } catch (failure: Throwable) { close(); throw failure }
        }

        fun ui(action: () -> Unit) = scenario.onActivity { activity ->
            activity.verifyTestDisplay()
            check(activity.lifecycle.currentState == Lifecycle.State.RESUMED && !activity.isDestroyed && !activity.isFinishing)
            check(activity.window.decorView === root && pages.rootView === root && root.hasWindowFocus())
            action()
        }

        fun await(message: String, predicate: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 10_000
            do {
                var ready = false
                ui { ready = predicate() }
                if (ready) return
                SystemClock.sleep(16)
            } while (SystemClock.uptimeMillis() < deadline)
            throw AssertionError(message)
        }

        fun frames() {
            val done = CountDownLatch(1)
            ui { root.postOnAnimation { root.postOnAnimation { root.postOnAnimation { done.countDown() } } } }
            assertTrue("Owned view must traverse three frames", done.await(5, TimeUnit.SECONDS))
        }

        fun restoreBookmark() {
            ui { pages.restoreCheckpoint(requireNotNull(pages.saveCheckpoint())); pages.requestLayout() }
            frames()
            ui { assertNotNull(intentOnMain().second) }
        }

        fun intent(): Pair<Boolean, Any?> {
            var value: Pair<Boolean, Any?>? = null
            ui { value = intentOnMain() }
            return requireNotNull(value)
        }

        fun intentOnMain() = (field("preservePlacedAnchor").get(pages) as Boolean) to field("sourceCheckpoint").get(pages)
        private fun field(name: String) = NativeReaderPages::class.java.getDeclaredField(name).apply { isAccessible = true }

        fun pointOnMain(page: Int, x: Float, y: Float): PointF {
            val row = requireNotNull(pages.layoutManager?.findViewByPosition(page))
            val geometry = requireNotNull(pages.pageGeometry(page))
            return geometry.itemAt(x, y * geometry.fullHeight).apply { offset(row.left.toFloat(), row.top.toFloat()) }
        }

        fun selectStart() {
            var point = PointF()
            ui { point = pointOnMain(0, .4f, .325f) }
            send(MotionEvent.ACTION_DOWN, point)
            SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 80)
            send(MotionEvent.ACTION_UP, point)
            await("Real long press must select the cached word") {
                pages.hasActiveSelection(state.identity) && nativeTestAction(pages, "Copy selected text") != null
            }
            frames()
        }

        fun grabEnd() = ui {
            val row = requireNotNull(pages.layoutManager?.findViewByPosition(0))
            val node = requireNotNull(nativeTestSelectionHandleProvider(row)?.createAccessibilityNodeInfo(2))
            val location = IntArray(2).also(pages::getLocationOnScreen)
            val bounds = try { Rect().also(node::getBoundsInScreen).apply { offset(-location[0], -location[1]) } }
                finally { node.recycle() }
            val point = PointF(bounds.exactCenterX(), bounds.exactCenterY())
            val tip = pointOnMain(0, .55f, .35f)
            grabDelta = PointF(point.x - tip.x, point.y - tip.y)
            sendOnMain(MotionEvent.ACTION_DOWN, point)
        }

        fun send(action: Int, point: PointF) = ui { sendOnMain(action, point) }
        fun sendOnMain(action: Int, point: PointF) {
            if (action == MotionEvent.ACTION_DOWN) down = SystemClock.uptimeMillis()
            val pageOrigin = IntArray(2).also(pages::getLocationInWindow)
            val rootOrigin = IntArray(2).also(root::getLocationInWindow)
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                point.x + pageOrigin[0] - rootOrigin[0], point.y + pageOrigin[1] - rootOrigin[1], 0)
                .apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            try {
                val handled = root.dispatchTouchEvent(event)
                held = if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) null else PointF(point.x, point.y)
                if (action != MotionEvent.ACTION_CANCEL) assertTrue("The owned root must handle the real selection event", handled)
            } finally { event.recycle() }
        }

        fun completeQuery() { queryGate.complete(Unit) }
        fun searchOnMain(): Any? = field("pendingSearchPlacement").get(pages)
        fun hasSelection() = pages.hasActiveSelection(state.identity)
        fun publishColdSearchOnMain() {
            state = state.copy(images = state.images - 0,
                searchHighlight = ReaderPageSearchHighlight(0,
                    listOf(PageSearchBounds(.3f, .5f, .4f, .55f)), revision = "held-search"))
            pages.bind(state)
        }
        fun completeSearchBitmap() = ui {
            state = state.copy(images = state.images + (0 to ReaderPageImage(bitmap)))
            pages.bind(state)
        }
        fun rebind() = ui { state = state.copy(images = state.images.toMap()); pages.bind(state) }
        fun navigate(page: Int, fraction: Float) = ui {
            anchor = page to fraction
            state = state.copy(page = page, fraction = fraction, positionRevision = state.positionRevision + 1)
            pages.bind(state)
        }
        fun deactivateOnMain() { state = state.copy(active = false); pages.bind(state) }
        fun replaceOnMain(page: Int, fraction: Float) {
            anchor = page to fraction
            state = state.copy(identity = state.identity + 1, page = page, fraction = fraction, positionRevision = 0)
            pages.bind(state)
        }
        fun atRequestedPlacement(page: Int, fraction: Float): Boolean {
            val row = pages.layoutManager?.findViewByPosition(page) ?: return false
            return !pages.isLayoutRequested && !pages.hasPendingAdapterUpdates() &&
                abs(-row.top - fraction * (row.height + (row.layoutParams as RecyclerView.LayoutParams).bottomMargin)) <= 2f
        }

        override fun close() {
            try {
                queryGate.complete(Unit)
                if (::pages.isInitialized) scenario.onActivity {
                    try { held?.let { sendOnMain(MotionEvent.ACTION_CANCEL, it) } } finally { pages.dispose() }
                }
            } finally { try { scenario.close() } finally { bitmap.recycle() } }
        }
    }
}
