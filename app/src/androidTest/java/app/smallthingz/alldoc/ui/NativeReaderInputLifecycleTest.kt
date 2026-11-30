package app.smallthingz.alldoc.ui

import android.os.SystemClock
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Color
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentNote
import app.smallthingz.alldoc.engine.DocumentNotes
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.state.TextPosition
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeReaderInputLifecycleTest {
    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5000
        while (!condition()) {
            check(SystemClock.uptimeMillis() < deadline) { message }
            SystemClock.sleep(16)
        }
    }

    @Test fun modalInterruptsPageZoomAndRejectsRetainedAction() {
        assumeTrue("Reduced motion has no in-flight zoom to interrupt", ValueAnimator.areAnimatorsEnabled())
        val bitmap = Bitmap.createBitmap(32, 48, Bitmap.Config.ARGB_8888)
        val position = AtomicReference(0 to 0f)
        val pose = AtomicReference(ViewportState())
        val active = AtomicBoolean(true)
        val animating = AtomicBoolean()
        val holdNextZoomLayout = AtomicBoolean()
        val heldZoomLayout = AtomicBoolean()
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                val state = NativeReaderPagesState(900L, 4, 0, 0f, ViewportState(), 0L,
                    (0..3).associateWith { ReaderPageImage(bitmap) }, (0..3).associateWith { 1.5f },
                    emptyMap(), emptyMap(), emptySet(), null, false, true, false, false,
                    Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())
                scenario.onActivity { activity ->
                    pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                        allowed = { true }, visiblePages = { _, _ -> },
                        position = { _, page, fraction -> position.set(page to fraction) },
                        viewport = { _, value ->
                            pose.set(value)
                            if (value.zoom > 1f && active.compareAndSet(true, false)) pages.bind(state.copy(active = false))
                            if (value.zoom > 1f && holdNextZoomLayout.compareAndSet(true, false)) {
                                assertTrue("Hold a real intermediate sample", value.zoom < 1.5f)
                                assertTrue("A zoom update invalidates adapter positions until layout", pages.hasPendingAdapterUpdates())
                                pages.suppressLayout(true)
                                heldZoomLayout.set(true)
                            }
                        },
                        gestureEnd = {}, zoomAnimation = { _, value -> animating.set(value) }, currentPage = { _, _ -> },
                        navigationSettled = {}, scrollDirection = { _, _ -> }, tap = {},
                        revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                        requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> }))
                    activity.setContentView(pages, ViewGroup.LayoutParams(dp(activity, 240), dp(activity, 320)))
                    pages.bind(state)
                }
                await("Pages did not lay out") { var ready = false; scenario.onActivity { ready = pages.width > 0 }; ready }
                lateinit var zoom: () -> Boolean
                scenario.onActivity { zoom = requireNotNull(nativeTestAction(pages, "Zoom in")); assertTrue(zoom()) }
                await("Modal did not cancel zoom ownership") { !active.get() && !animating.get() }
                SystemClock.sleep(80)
                val stopped = pose.get()
                val anchor = position.get()
                assertTrue("The modal must interrupt, not wait for the target", stopped.zoom in 1.00001f..<1.5f)
                scenario.onActivity { assertFalse(zoom()) }
                SystemClock.sleep(300)
                assertEquals(stopped, pose.get())
                assertEquals(anchor, position.get())
                assertFalse(bitmap.isRecycled)
                scenario.onActivity {
                    pages.bind(state.copy(active = true))
                    holdNextZoomLayout.set(true)
                    assertTrue(zoom())
                }
                await("Resumed zoom did not finish with its first layout still pending") {
                    heldZoomLayout.get() && !animating.get()
                }
                scenario.onActivity {
                    assertEquals("The final sample must reach the exact target despite pending layout", 1.5f, pose.get().zoom, 0f)
                    pages.suppressLayout(false)
                    pages.dispose()
                }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun singlePresentationFitsAfterZoomOutWithNoValidAdapterPosition() {
        val bitmap = Bitmap.createBitmap(800, 124, Bitmap.Config.ARGB_8888)
        val start = ViewportState(zoom = 1.5f)
        val reported = AtomicReference(start)
        val animating = AtomicBoolean()
        val state = NativeReaderPagesState(908L, 1, 0, 0f, start, 0L,
            mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to 124f / 800f), emptyMap(), emptyMap(),
            emptySet(), null, true, true, false, false, Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                scenario.onActivity { activity ->
                    pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                        allowed = { true }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                        viewport = { _, value -> reported.set(value); pages.bind(state.copy(viewport = value)) },
                        gestureEnd = {}, zoomAnimation = { _, value -> animating.set(value) }, currentPage = { _, _ -> },
                        navigationSettled = {}, scrollDirection = { _, _ -> }, tap = {}, revealControls = { false },
                        retryPage = { _, _ -> }, readText = null, requestPageText = { _, _ -> }, selectPageText = null,
                        visibleRegions = { _, _ -> }))
                    activity.setContentView(pages, ViewGroup.LayoutParams(dp(activity, 240), dp(activity, 320)))
                    pages.bind(state)
                }
                await("Initial zoomed page was not drawn") {
                    var drawn = false
                    scenario.onActivity { drawn = pages.displayedPagePose(0) == start }
                    drawn
                }
                scenario.onActivity {
                    val child = pages.getChildAt(0)
                    assertTrue(child.width > pages.width)
                    pages.suppressLayout(true)
                    requireNotNull(pages.adapter).notifyDataSetChanged()
                    assertEquals(RecyclerView.NO_POSITION, pages.getChildAdapterPosition(child))
                    if (ValueAnimator.areAnimatorsEnabled()) {
                        assertTrue(pages.zoomByStep(state.identity, inward = false))
                        pages.bind(state.copy(active = false))
                        assertFalse(animating.get())
                        assertEquals("Losing input ownership must not commit the fit", start, reported.get())
                        pages.bind(state)
                    }
                    assertTrue(pages.zoomByStep(state.identity, inward = false))
                }
                await("Zoom out did not finish") { !animating.get() }
                scenario.onActivity {
                    assertEquals("Natural completion must publish the single fit", 1f, reported.get().zoom, 0f)
                    pages.suppressLayout(false)
                }
                await("Returned fit was not placed and drawn") {
                    var fitted = false
                    scenario.onActivity {
                        val child = pages.layoutManager?.findViewByPosition(0)
                        fitted = child != null && child.width == pages.width && child.left == 0 &&
                            pages.displayedPagePose(0)?.zoom == 1f && pages.pageGeometry(0)?.scale == pages.width.toFloat()
                    }
                    fitted
                }
                scenario.onActivity { pages.dispose() }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun pageKeyboardZoomRejectsInactiveAndRevokedInput() {
        val bitmap = Bitmap.createBitmap(32, 48, Bitmap.Config.ARGB_8888)
        val allowed = AtomicBoolean(true)
        val pose = AtomicReference(ViewportState())
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                val state = NativeReaderPagesState(904L, 4, 0, 0f, ViewportState(), 0L,
                    (0..3).associateWith { ReaderPageImage(bitmap) }, (0..3).associateWith { 1.5f },
                    emptyMap(), emptyMap(), emptySet(), null, false, true, false, false,
                    Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())
                scenario.onActivity { activity ->
                    pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                        allowed = { allowed.get() }, visiblePages = { _, _ -> },
                        position = { _, _, _ -> }, viewport = { _, value -> pose.set(value) },
                        gestureEnd = {}, zoomAnimation = { _, _ -> }, currentPage = { _, _ -> },
                        navigationSettled = {}, scrollDirection = { _, _ -> }, tap = {},
                        revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                        requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> }))
                    activity.setContentView(pages, ViewGroup.LayoutParams(dp(activity, 240), dp(activity, 320)))
                    pages.bind(state)
                }
                await("Pages did not lay out") { var ready = false; scenario.onActivity { ready = pages.width > 0 }; ready }
                fun key(code: Int, modifiers: Int = 0): Boolean {
                    var accepted = false
                    scenario.onActivity {
                        val now = SystemClock.uptimeMillis()
                        accepted = pages.onKeyDown(code, KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, modifiers))
                    }
                    return accepted
                }
                assertTrue(key(KeyEvent.KEYCODE_EQUALS, KeyEvent.META_CTRL_ON))
                await("Ctrl zoom in did not settle") { kotlin.math.abs(pose.get().zoom - 1.25f) < .001f }
                assertTrue(key(KeyEvent.KEYCODE_MINUS, KeyEvent.META_CTRL_ON))
                await("Ctrl zoom out did not settle") { kotlin.math.abs(pose.get().zoom - 1f) < .001f }
                assertTrue(key(KeyEvent.KEYCODE_PLUS, KeyEvent.META_CTRL_ON))
                await("Ctrl plus did not settle") { kotlin.math.abs(pose.get().zoom - 1.25f) < .001f }
                assertTrue(key(KeyEvent.KEYCODE_0, KeyEvent.META_CTRL_ON))
                await("Ctrl reset did not settle") { kotlin.math.abs(pose.get().zoom - 1f) < .001f }
                val unchanged = pose.get()
                assertFalse("Plain + must not steal typing input", key(KeyEvent.KEYCODE_PLUS))
                assertFalse("Alt combinations must not zoom", key(KeyEvent.KEYCODE_EQUALS, KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON))
                assertFalse("Meta combinations retain their existing routing", key(KeyEvent.KEYCODE_EQUALS, KeyEvent.META_META_ON))
                allowed.set(false)
                assertFalse("Revoked input must reject Ctrl zoom", key(KeyEvent.KEYCODE_EQUALS, KeyEvent.META_CTRL_ON))
                assertEquals(unchanged, pose.get())
                allowed.set(true)
                scenario.onActivity { pages.bind(state.copy(active = false)) }
                assertFalse("A modal owns keys while document input is inactive", key(KeyEvent.KEYCODE_EQUALS, KeyEvent.META_CTRL_ON))
                assertEquals(unchanged, pose.get())
                scenario.onActivity { pages.bind(state.copy(active = true)); pages.dispose() }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun pendingSearchWaitsForInputAndDoesNotUndoManualScroll() {
        val text = (0..300).joinToString("\n\n") { "Paragraph $it. " + "Ordinary document text. ".repeat(12) } + "\n\nunique-match"
        val position = AtomicReference(TextPosition())
        val flushes = AtomicInteger()
        val scope = MainScope()
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var view: NativeReaderTextView
                var state = NativeReaderTextState(902L, text, null, false, TextPosition(), Color.BLACK,
                    Color.WHITE, "", true)
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                        onPosition = { _, value -> position.set(value) }, onScrollEnd = { flushes.incrementAndGet() },
                        onLink = { _, _ -> }, onSearchResult = { _, _, _ -> }))
                    activity.setContentView(view, ViewGroup.LayoutParams(dp(activity, 320), dp(activity, 440)))
                    view.bind(state)
                }
                await("Text did not lay out") { var ready = false; scenario.onActivity { ready = view.childCount > 0 }; ready }
                scenario.onActivity { state = state.copy(active = false, query = "unique-match"); view.bind(state) }
                SystemClock.sleep(300)
                assertEquals("Search must not move an inactive reader", TextPosition(), position.get())
                scenario.onActivity { state = state.copy(active = true); view.bind(state) }
                await("Pending search did not resume") { position.get().offset > text.length / 2 }
                val found = position.get()
                val before = flushes.get()
                scenario.onActivity { view.smoothScrollBy(0, -dp(view.context, 240)) }
                await("Manual text scroll did not finish") { flushes.get() > before && position.get() != found }
                val manual = position.get()
                scenario.onActivity { state = state.copy(active = false, position = manual); view.bind(state) }
                SystemClock.sleep(80)
                scenario.onActivity { state = state.copy(active = true); view.bind(state) }
                SystemClock.sleep(300)
                assertEquals("Completed search must not run again after a modal", manual, position.get())
                scenario.onActivity { view.dispose() }
            }
        } finally { scope.cancel() }
    }

    @Test fun modalStopsNativeTextFlingAndPreservesItsAnchor() {
        val text = (0..1800).joinToString("\n") { "Line $it: retained text at a stable reading position." }
        val scope = MainScope()
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var view: NativeReaderTextView
                val position = AtomicReference(TextPosition())
                val state = NativeReaderTextState(901L, text, null, false, TextPosition(), Color.BLACK,
                    Color.WHITE, "", true)
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                        onPosition = { _, value -> position.set(value) }, onScrollEnd = {},
                        onLink = { _, _ -> }, onSearchResult = { _, _, _ -> }))
                    activity.setContentView(view, ViewGroup.LayoutParams(dp(activity, 240), dp(activity, 320)))
                    view.bind(state)
                }
                await("Text did not lay out") { var ready = false; scenario.onActivity { ready = view.childCount > 0 }; ready }
                scenario.onActivity { assertTrue("Reader must start a real fling", view.fling(0, 6000)) }
                await("Text did not move") { var offset = 0; scenario.onActivity { offset = view.computeVerticalScrollOffset() }; offset > 0 }
                var stopped = 0
                scenario.onActivity { view.bind(state.copy(active = false, position = position.get())); stopped = view.computeVerticalScrollOffset() }
                SystemClock.sleep(300)
                scenario.onActivity {
                    assertEquals("Inactive fling moved behind its modal", stopped, view.computeVerticalScrollOffset())
                    view.bind(state.copy(active = true, position = position.get()))
                }
                SystemClock.sleep(300)
                scenario.onActivity {
                    assertEquals("Closing a modal reset the reading anchor", stopped, view.computeVerticalScrollOffset())
                    view.dispose()
                }
            }
        } finally { scope.cancel() }
    }

    @Test fun modalStopsNativePageFlingAndKeepsItsAnchor() {
        val bitmap = Bitmap.createBitmap(32, 48, Bitmap.Config.ARGB_8888)
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                val position = AtomicReference(0 to 0f)
                val state = NativeReaderPagesState(901L, 30, 0, 0f, ViewportState(), 0L,
                    (0..29).associateWith { ReaderPageImage(bitmap) }, (0..29).associateWith { 1.5f },
                    emptyMap(), emptyMap(), emptySet(), null, false, true, false, false,
                    Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())
                scenario.onActivity { activity ->
                    pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                        allowed = { true }, visiblePages = { _, _ -> },
                        position = { _, page, fraction -> position.set(page to fraction) }, viewport = { _, _ -> },
                        gestureEnd = {}, zoomAnimation = { _, _ -> }, currentPage = { _, _ -> },
                        navigationSettled = {}, scrollDirection = { _, _ -> }, tap = {},
                        revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                        requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> }))
                    activity.setContentView(pages, ViewGroup.LayoutParams(dp(activity, 240), dp(activity, 320)))
                    pages.bind(state)
                }
                await("Pages did not lay out") { var ready = false; scenario.onActivity { ready = pages.childCount > 0 }; ready }
                scenario.onActivity { assertTrue("Reader must start a real fling", pages.fling(0, 6000)) }
                await("Pages did not move") { var offset = 0; scenario.onActivity { offset = pages.computeVerticalScrollOffset() }; offset > 0 }
                var stopped = 0
                scenario.onActivity { pages.bind(state.copy(active = false)); stopped = pages.computeVerticalScrollOffset() }
                SystemClock.sleep(300)
                val anchor = position.get()
                scenario.onActivity {
                    assertEquals("Inactive fling moved behind its modal", stopped, pages.computeVerticalScrollOffset())
                    pages.bind(state.copy(active = true))
                }
                SystemClock.sleep(300)
                scenario.onActivity {
                    assertEquals("Closing a modal reset the page anchor", stopped, pages.computeVerticalScrollOffset())
                    assertEquals(anchor, position.get())
                    assertFalse("Retained page pixels must survive modal ownership", bitmap.isRecycled)
                    pages.dispose()
                }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun renderedPagesAcceptPageKeysAndRestoreFocusAfterModal() {
        val bitmap = Bitmap.createBitmap(32, 48, Bitmap.Config.ARGB_8888)
        try {
            for ((horizontal, withInsets) in listOf(false to false, false to true, true to true)) launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                val allowed = AtomicBoolean(true)
                val position = AtomicReference(0 to 0f)
                val finishes = AtomicInteger()
                val scrollDistance = AtomicInteger()
                var state = NativeReaderPagesState(904L, 4, 0, 0f, ViewportState(), 0L,
                    (0..3).associateWith { ReaderPageImage(bitmap) }, (0..3).associateWith { 1.5f },
                    emptyMap(), emptyMap(), emptySet(), null, horizontal, true, false, false,
                    Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())
                scenario.onActivity { activity ->
                    pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                        allowed = { allowed.get() }, visiblePages = { _, _ -> },
                        position = { _, page, fraction -> position.set(page to fraction) }, viewport = { _, _ -> },
                        gestureEnd = { finishes.incrementAndGet() }, zoomAnimation = { _, _ -> }, currentPage = { _, _ -> },
                        navigationSettled = {}, scrollDirection = { _, _ -> }, tap = {},
                        revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                        requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> }))
                    activity.setContentView(pages, ViewGroup.LayoutParams(dp(activity, 240), dp(activity, 320)))
                    if (withInsets) state = state.copy(leadingInset = dp(activity, 56), trailingInset = dp(activity, 72))
                    pages.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) { scrollDistance.addAndGet(dy) }
                    })
                    pages.bind(state)
                }
                await("Pages did not lay out") { var ready = false; scenario.onActivity { ready = pages.width > 0 }; ready }
                fun key(code: Int): Boolean {
                    var handled = false
                    scenario.onActivity { activity ->
                        activity.verifyTestDisplay()
                        val decor = activity.window.decorView
                        val now = SystemClock.uptimeMillis()
                        handled = decor.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
                        if (!handled && code == KeyEvent.KEYCODE_TAB && decor.findFocus() == null)
                            handled = pages.requestFocus(View.FOCUS_FORWARD)
                        decor.dispatchKeyEvent(KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0))
                    }
                    return handled
                }
                assertTrue(key(KeyEvent.KEYCODE_TAB))
                await("Tab did not focus the rendered document") { var focused = false; scenario.onActivity { focused = pages.hasFocus() }; focused }
                var readingHeight = 0
                scenario.onActivity {
                    readingHeight = (pages.height - pages.paddingTop - pages.paddingBottom).coerceAtLeast(1)
                    if (horizontal) {
                        assertEquals(0, pages.paddingTop); assertEquals(0, pages.paddingBottom)
                    } else if (withInsets) assertTrue("Fixture must reserve visible toolbar space", readingHeight < pages.height)
                    scrollDistance.set(0)
                }
                val beforeDown = finishes.get()
                assertTrue("Document must consume Page Down (horizontal=$horizontal, insets=$withInsets)", key(KeyEvent.KEYCODE_PAGE_DOWN))
                await("Page Down did not scroll a rendered document") {
                    finishes.get() > beforeDown && if (horizontal) position.get().first == 1 && position.get().second < .01f
                    else position.get().first > 0 || position.get().second > .1f
                }
                if (!horizontal) assertEquals("Page Down must cover exactly the unobscured reading interval",
                    readingHeight, scrollDistance.get())
                val ended = finishes.get()
                assertTrue(key(KeyEvent.KEYCODE_PAGE_UP))
                await("Page Up did not restore the first page") {
                    finishes.get() > ended && position.get().first == 0 && position.get().second < .01f
                }
                if (!horizontal) assertEquals("Page Up must reverse the complete Page Down distance", 0, scrollDistance.get())
                scenario.onActivity { pages.bind(state.copy(active = false)) }
                val stopped = position.get()
                key(KeyEvent.KEYCODE_PAGE_DOWN)
                SystemClock.sleep(300)
                assertEquals("A modal owns keys while document input is inactive", stopped, position.get())
                scenario.onActivity { activity ->
                    pages.bind(state.copy(active = true))
                    val location = IntArray(2)
                    pages.getLocationInWindow(location)
                    val now = SystemClock.uptimeMillis()
                    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                        val event = MotionEvent.obtain(now, now, action,
                            location[0] + pages.width / 2f, location[1] + pages.height / 2f, 0)
                        try { activity.dispatchTouchEvent(event) } finally { event.recycle() }
                    }
                }
                assertTrue("Touch must restore document key ownership", key(KeyEvent.KEYCODE_PAGE_DOWN))
                await("Restored document focus did not scroll") { position.get() != stopped }
                scenario.onActivity { pages.dispose() }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun retainedNotesActionRespectsModalAndLiveInputOwnership() {
        val allowed = AtomicBoolean(true)
        val count = AtomicInteger()
        val destination = AtomicInteger(-1)
        val info = DocumentInfo("Slides", "application/test", "PPTX", 3, true, "FULL", supportsNotes = true)
        val notes = DocumentNotes(listOf(DocumentNote("Second page note", page = 1)))
        launchReaderTestActivity().use { scenario ->
            lateinit var pane: NativeReaderNotesPane
            fun bind(active: Boolean, identity: Long = 90328L) = pane.bind(info, notes, false, 0, identity, active, allowed::get,
                { destination.set(it); count.incrementAndGet() }, null, {}, 0)
            scenario.onActivity { activity ->
                pane = NativeReaderNotesPane(activity)
                activity.setContentView(pane, ViewGroup.LayoutParams(dp(activity, 240), dp(activity, 320)))
                bind(true)
            }
            await("Notes filter did not appear") {
                var ready = false
                scenario.onActivity { ready = nativeTestViews(pane).singleOrNull {
                    it.contentDescription == "Show all notes" && nativeTestBounds(it) != null
                } != null }
                ready
            }
            scenario.onActivity { assertTrue(requireNotNull(nativeTestViews(pane).singleOrNull {
                it.contentDescription == "Show all notes" && nativeTestBounds(it) != null
            }).performClick()) }
            lateinit var page: View
            await("Other-page note action did not appear") {
                var ready = false
                scenario.onActivity { nativeTestTextAction(pane, "Page 2")?.let { page = it; ready = true } }
                ready
            }
            scenario.onActivity { assertTrue(page.performClick()) }
            assertEquals(1, count.get())
            assertEquals(1, destination.get())
            scenario.onActivity { bind(false); page.performClick() }
            assertEquals("Retained Notes action navigated behind a modal", 1, count.get())
            scenario.onActivity { bind(true); allowed.set(false); page.performClick() }
            assertEquals("Notes action ignored the live route input gate", 1, count.get())
            scenario.onActivity { allowed.set(true); page.performClick() }
            assertEquals("Returning input ownership did not restore page navigation", 2, count.get())
            assertEquals(1, destination.get())
            scenario.onActivity { bind(true, 90329L); page.performClick() }
            assertEquals("A displaced document must reject its retained notes action", 2, count.get())
            scenario.onActivity { pane.release() }
        }
    }

    @Test fun notesScrollStopsBehindModalAndClosingItPreservesPosition() {
        val info = DocumentInfo("Slides", "application/test", "PPTX", 3, true, "FULL", supportsNotes = true)
        val notes = DocumentNotes((0..100).map { DocumentNote("Comment $it: " + "Long speaker notes. ".repeat(20)) })
        launchReaderTestActivity().use { scenario ->
            lateinit var pane: NativeReaderNotesPane
            lateinit var list: RecyclerView
            fun bind(active: Boolean) = pane.bind(info, notes, false, 0, 903L, active, { true }, {}, null, {}, 0)
            scenario.onActivity { activity ->
                pane = NativeReaderNotesPane(activity)
                activity.setContentView(pane, ViewGroup.LayoutParams(dp(activity, 240), dp(activity, 320)))
                bind(true)
                list = nativeTestViews(pane).filterIsInstance<RecyclerView>().single()
                list.smoothScrollBy(0, dp(activity, 4000))
            }
            await("Notes never started scrolling") {
                var offset = 0
                scenario.onActivity { offset = list.computeVerticalScrollOffset() }
                offset > 0
            }
            var stopped = 0
            scenario.onActivity { bind(false); stopped = list.computeVerticalScrollOffset() }
            SystemClock.sleep(300)
            scenario.onActivity { assertEquals(stopped, list.computeVerticalScrollOffset()); bind(true) }
            SystemClock.sleep(300)
            scenario.onActivity {
                assertEquals("Modal close must preserve notes position", stopped, list.computeVerticalScrollOffset())
                pane.release()
            }
        }
    }

    private fun dp(view: android.content.Context, value: Int): Int =
        (view.resources.displayMetrics.density * value + .5f).toInt()
}
