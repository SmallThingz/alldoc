package app.smallthingz.alldoc.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.state.ViewportState
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import android.graphics.PointF
import android.graphics.RectF
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextScope
import app.smallthingz.alldoc.engine.TextBox
import org.junit.Assert.*
import org.junit.Test

@RunWith(AndroidJUnit4::class)
class NativeReaderPageAccessibilityTest {
    private val full = RectF(0f, 0f, 1f, 1f)
    private val page = PageText("Title\nHidden\nVisible", listOf(
        TextBox(0, 5, .1f, .1f, .9f, .2f),
        TextBox(6, 12, .1f, .4f, .9f, .5f),
        TextBox(13, 20, .1f, .8f, .9f, .9f)))

    @Test fun onlyMeasuredVisibleRunsAreExposedAndIncompletePagesStayUnavailable() {
        assertEquals("Title\nHidden\nVisible", nativeAccessiblePageExcerpt(page, full))
        assertEquals("Title", nativeAccessiblePageExcerpt(page, RectF(0f, 0f, 1f, .3f)))
        assertEquals("Visible", nativeAccessiblePageExcerpt(page, RectF(0f, .7f, 1f, 1f)))
        assertNull(nativeAccessiblePageExcerpt(page, RectF(0f, .5f, 1f, .7f)))
        assertNull(nativeAccessiblePageExcerpt(page.copy(complete = false), full))
        assertNull(nativeAccessiblePageExcerpt(PageText("Unmeasured", emptyList()), full))
    }

    @Test fun wholePageFallbackRequiresExplicitScopeAndDoesNotInventSelectionGeometry() {
        val source = PageText("Title and text outside this crop", emptyList(), scope = PageTextScope.WHOLE_PAGE)
        assertEquals(source.text, nativeAccessiblePageExcerpt(source, RectF(.1f, .7f, .5f, .9f)))
        assertNull(nativeAccessiblePageExcerpt(source.copy(scope = PageTextScope.MEASURED), full))
        assertNull(nativeAccessiblePageExcerpt(source.copy(complete = false), full))
        assertNull(nativeAccessiblePageExcerpt(source, RectF()))
        assertNull(nativePageWordSelection(0, source, PointF(.2f, .2f)))
        assertNull(nativePageAllSelection(0, source))
        val native = requireNotNull(nativeQueriedPageSelection(0, app.smallthingz.alldoc.engine.PageTextSelection(
            "Title", listOf(TextBox(0, 5, .1f, .1f, .9f, .2f)),
            app.smallthingz.alldoc.engine.TextBoundary(0, .1f, .2f),
            app.smallthingz.alldoc.engine.TextBoundary(5, .9f, .2f), canSelectAll = false)))
        assertNull(native.cachedPage)
        assertFalse(native.canSelectAll)
        assertThrows(IllegalArgumentException::class.java) {
            source.copy(boxes = listOf(TextBox(0, 5, .1f, .1f, .9f, .2f)))
        }
        val limit = ACCESSIBLE_PAGE_CHARACTERS - ACCESSIBLE_PAGE_OMISSION.length
        val long = source.copy(text = "A".repeat(limit - 1) + "e\u0301" + "trailing")
        assertEquals("A".repeat(limit - 1) + ACCESSIBLE_PAGE_OMISSION, nativeAccessiblePageExcerpt(long, full))
    }

    @Test fun clippingUsesPaintedSourceCoordinatesIncludingRotationAndCropAtFitScale() {
        val source = RectF(0f, 0f, 100f, 100f)
        val fit = NativePageGeometry(source, 50f, 50f, 1f, 0)
        assertEquals(full, nativeAccessiblePageRegion(100, 100, fit.source, source) { fit.sourceAt(it.x, it.y) })
        assertEquals(RectF(0f, 0f, 1f, .3f), nativeAccessiblePageRegion(100, 100, fit.source, RectF(0f, 0f, 100f, 30f)) { fit.sourceAt(it.x, it.y) })
        assertEquals(RectF(0f, 0f, .3f, 1f), nativeAccessiblePageRegion(100, 100, fit.source, RectF(0f, 0f, 100f, 30f)) { fit.copy(rotation = 1).sourceAt(it.x, it.y) })
        val cropped = fit.copy(source = RectF(10f, 20f, 90f, 80f))
        assertEquals(RectF(.1f, .2f, .9f, .8f), nativeAccessiblePageRegion(100, 100, cropped.source, source) { cropped.sourceAt(it.x, it.y) })
        assertNull(nativeAccessiblePageRegion(100, 100, fit.source, RectF(110f, 0f, 120f, 100f)) { fit.sourceAt(it.x, it.y) })
        assertNull(nativeAccessiblePageRegion(100, 100, fit.source, source) { fit.copy(scale = Float.NaN).sourceAt(it.x, it.y) })
    }

    @Test fun excerptsRemainBoundedWithoutSplittingGraphemesOrDuplicatingOverlappingRuns() {
        val limit = ACCESSIBLE_PAGE_CHARACTERS - ACCESSIBLE_PAGE_OMISSION.length
        for (cluster in listOf("\uD83D\uDE00", "e\u0301", "\uD83D\uDC69\u200D\uD83D\uDCBB")) {
            val prefix = "A".repeat(limit - 1)
            val text = prefix + cluster + "end"
            val long = PageText(text, listOf(TextBox(0, text.length, .1f, .1f, .9f, .2f)))
            val excerpt = requireNotNull(nativeAccessiblePageExcerpt(long, full))
            assertEquals(prefix + ACCESSIBLE_PAGE_OMISSION, excerpt)
            assertTrue(excerpt.length <= ACCESSIBLE_PAGE_CHARACTERS)
        }
        val overlapping = PageText("Title", listOf(TextBox(0, 5, .1f, .1f, .9f, .2f), TextBox(0, 5, .1f, .1f, .9f, .2f)))
        assertEquals("Title", nativeAccessiblePageExcerpt(overlapping, full))
    }

    @Test fun delayedExcerptCannotReplaceSettledTextDuringARealDrag() {
        val source = "Settled top\nPending middle\nVisible after drag"
        val middle = source.indexOf("Pending middle")
        val bottom = source.indexOf("Visible after drag")
        val sourceBoxes = listOf(
            TextBox(0, "Settled top".length, .1f, .01f, .9f, .02f),
            TextBox(middle, middle + "Pending middle".length, .1f, .11f, .9f, .12f),
            TextBox(bottom, source.length, .1f, .22f, .9f, .23f))
        val armed = AtomicBoolean()
        val claimed = AtomicBoolean()
        val gateTimedOut = AtomicBoolean()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delayedBoxes = object : AbstractList<TextBox>() {
            override val size: Int get() = sourceBoxes.size
            override fun get(index: Int): TextBox {
                // PageText validates/retains these boxes before arming. Never block Main.
                if (armed.get() && Looper.myLooper() != Looper.getMainLooper() &&
                    claimed.compareAndSet(false, true)) {
                    entered.countDown()
                    if (!release.await(5, TimeUnit.SECONDS)) gateTimedOut.set(true)
                }
                return sourceBoxes[index]
            }
        }
        val text = PageText(source, delayedBoxes)
        val bitmap = Bitmap.createBitmap(24, 240, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val jobField = NativeReaderPages::class.java.getDeclaredField("accessibilityJob").apply { isAccessible = true }
        val moving = AtomicBoolean()
        try {
            launchReaderTestActivity().use { scenario ->
                var pages: NativeReaderPages? = null
                lateinit var pageState: NativeReaderPagesState
                val passive = mutableListOf<Pair<Long, Int>>()
                var delayedJob: Job? = null
                var pressed = false
                var downTime = 0L
                var pointerY = 200f
                fun send(action: Int) = scenario.onActivity {
                    val eventTime = SystemClock.uptimeMillis()
                    if (action == MotionEvent.ACTION_DOWN) downTime = eventTime
                    val event = MotionEvent.obtain(downTime, eventTime, action, 120f, pointerY, 0)
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    try { assertTrue(requireNotNull(pages).dispatchTouchEvent(event)) }
                    finally { event.recycle() }
                }
                fun description(): String? {
                    var value: String? = null
                    scenario.onActivity {
                        value = pages?.findViewHolderForAdapterPosition(0)?.itemView?.contentDescription?.toString()
                    }
                    return value
                }
                try {
                    scenario.onActivity { activity ->
                        val pixelContext = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
                            densityDpi = 160
                        })
                        val view = NativeReaderPages(pixelContext, NativeReaderPagesCallbacks(
                            allowed = { it == 904L }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                            viewport = { _, _ -> }, gestureEnd = {}, zoomAnimation = { _, active -> moving.set(active) },
                            currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> }, tap = {},
                            revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                            requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> },
                            requestVisiblePageText = { id, index -> passive.add(id to index) }))
                        pages = view
                        activity.setContentView(FrameLayout(activity).apply { addView(view, FrameLayout.LayoutParams(240, 240)) })
                        pageState = NativeReaderPagesState(904L, 1, 0, 0f, ViewportState(), 0L,
                            mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to 10f), emptyMap(), mapOf(0 to text),
                            emptySet(), null, false, true, true, false, Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())
                        view.bind(pageState)
                    }
                    val settled = "Page 1\nPage text excerpt\nSettled top"
                    awaitExcerpt {
                        var ready = false
                        scenario.onActivity {
                            val view = requireNotNull(pages)
                            ready = view.isAttachedToWindow && !view.isLayoutRequested &&
                                view.findViewHolderForAdapterPosition(0)?.itemView?.contentDescription?.toString() == settled &&
                                jobField.get(view) == null
                        }
                        ready
                    }
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    var retained: View? = null
                    scenario.onActivity {
                        val view = requireNotNull(pages)
                        assertTrue(view.isAttachedToWindow && !view.isLayoutRequested)
                        assertEquals(240, view.height)
                        retained = requireNotNull(view.findViewHolderForAdapterPosition(0)).itemView
                        assertTrue(requireNotNull(retained).height > view.height)
                        assertNull("The finished worker must release its captured inputs", jobField.get(view))
                        armed.set(true)
                        // This idle movement captures the middle-band projection, which the worker holds.
                        view.scrollBy(0, view.height)
                        delayedJob = jobField.get(view) as? Job
                        val region = requireNotNull(view.pageVisibleRegion(0))
                        assertTrue(region.top > .02f && region.top <= .11f && region.bottom >= .12f && region.bottom < .22f)
                    }
                    assertTrue("The excerpt worker did not reach the gate", entered.await(5, TimeUnit.SECONDS))
                    scenario.onActivity {
                        assertSame("The gated job must remain the captured projection", delayedJob,
                            jobField.get(requireNotNull(pages)))
                        assertTrue("Capture the still-pending projection before moving", requireNotNull(delayedJob).isActive)
                        assertEquals("Changed source regions must revoke stale speech immediately",
                            "Page 1, Ready", requireNotNull(retained).contentDescription?.toString())
                    }
                    pressed = true
                    send(MotionEvent.ACTION_DOWN)
                    repeat(8) {
                        SystemClock.sleep(16)
                        pointerY -= 20f
                        send(MotionEvent.ACTION_MOVE)
                    }
                    scenario.onActivity {
                        val view = requireNotNull(pages)
                        assertTrue("A real touchscreen gesture must be active", moving.get())
                        assertSame(retained, requireNotNull(view.findViewHolderForAdapterPosition(0)).itemView)
                        val region = requireNotNull(view.pageVisibleRegion(0))
                        assertTrue("The held gesture must expose only the new text band",
                            region.top > .12f && region.top < .23f && region.bottom > .22f)
                    }
                    release.countDown()
                    // Join the exact old job off Main; a main-loop idle alone would not wait for Default.
                    joinExcerpt(requireNotNull(delayedJob))
                    assertFalse("The test released the worker too late", gateTimedOut.get())
                    scenario.onActivity {
                        assertTrue(moving.get())
                        assertSame(retained, requireNotNull(pages).findViewHolderForAdapterPosition(0)?.itemView)
                        assertEquals("The delayed middle excerpt must not publish during motion",
                            "Page 1, Ready", requireNotNull(retained).contentDescription?.toString())
                    }
                    // A real CANCEL settles without fling; ordinary idle publication must still work.
                    send(MotionEvent.ACTION_CANCEL)
                    pressed = false
                    awaitExcerpt { !moving.get() && description() == "Page 1\nPage text excerpt\nVisible after drag" }
                    scenario.onActivity {
                        val view = requireNotNull(pages)
                        val row = requireNotNull(retained)
                        assertSame(row, view.findViewHolderForAdapterPosition(0)?.itemView)
                        assertFalse(view.isComputingLayout)
                        assertFalse(view.hasPendingAdapterUpdates())
                        val before = passive.size
                        val top = row.top
                        view.bind(pageState.copy(text = emptyMap()))
                        view.scrollBy(0, -view.height / 2)
                        assertSame(row, view.findViewHolderForAdapterPosition(0)?.itemView)
                        assertTrue("Idle scroll must trigger visible demand", row.top > top)
                        val requested = passive.drop(before)
                        assertTrue("Empty text must still request passive metadata for this row",
                            requested.isNotEmpty() && requested.all { it == (904L to 0) })
                        assertEquals("Page 1, Ready", row.contentDescription?.toString())
                        assertNull("Fallback must settle without an excerpt job", jobField.get(view))
                    }
                } finally {
                    release.countDown()
                    var finalJob: Job? = null
                    try {
                        if (pressed) send(MotionEvent.ACTION_CANCEL)
                    } finally {
                        scenario.onActivity {
                            pages?.let {
                                finalJob = jobField.get(it) as? Job
                                it.dispose()
                            }
                        }
                        listOfNotNull(delayedJob, finalJob).distinct().forEach(::joinExcerpt)
                    }
                }
            }
        } finally {
            release.countDown()
            bitmap.recycle()
        }
    }

    @Test(timeout = 20_000)
    fun shownPresentationDockLeavesLowerArtworkTextAndSelectionReachable() {
        val bitmap = Bitmap.createBitmap(320, 480, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                lateinit var host: FrameLayout
                lateinit var dock: View
                lateinit var state: NativeReaderPagesState
                var created = false
                var dockClicks = 0
                var pressedY: Float? = null
                var down = 0L
                val center = 160f
                val coveredY = 360f
                val blankY = 375f
                val freeY = 405f
                fun dispatch(target: View, action: Int, y: Float): Boolean {
                    val now = SystemClock.uptimeMillis()
                    if (action == MotionEvent.ACTION_DOWN) down = now
                    val event = MotionEvent.obtain(down, now, action, center, y, 0).apply {
                        source = InputDevice.SOURCE_TOUCHSCREEN
                    }
                    return try { target.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                try {
                    scenario.onActivity { activity ->
                        activity.verifyTestDisplay()
                        val pixelContext = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
                            densityDpi = 160
                        })
                        dock = View(activity).apply { setOnClickListener { dockClicks++ } }
                        pages = NativeReaderPages(pixelContext, NativeReaderPagesCallbacks(
                            allowed = { it == 905L }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                            viewport = { _, _ -> }, gestureEnd = {}, zoomAnimation = { _, _ -> },
                            currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                            tap = {}, revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                            requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> },
                            visibleDockBounds = { bounds -> dock.isShown && dock.getGlobalVisibleRect(bounds) }))
                        created = true
                        host = FrameLayout(activity).apply {
                            addView(pages, FrameLayout.LayoutParams(320, 420))
                            addView(dock, FrameLayout.LayoutParams(260, 60).apply { leftMargin = 30; topMargin = 310 })
                        }
                        activity.setContentView(host)
                        pages.setPresentationFitInsets(40, 120)
                        pages.setPresentationBandsExposed(false, behindDock = true)
                        state = NativeReaderPagesState(905L, 1, 0, 0f, ViewportState(zoom = 3f), 0L,
                            mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to 1.5f), emptyMap(), emptyMap(),
                            emptySet(), null, true, true, true, false, Color.WHITE, 40, 120,
                            ReaderSelectionToolbarInsets(bottom = 120))
                        pages.bind(state)
                    }
                    awaitExcerpt {
                        var ready = false
                        scenario.onActivity {
                            ready = pages.hasWindowFocus() && pages.isLaidOut && dock.isLaidOut &&
                                pages.displayedPagePose(0)?.zoom == 3f && pages.pageGeometry(0) != null
                        }
                        ready
                    }
                    lateinit var geometry: NativePageGeometry
                    scenario.onActivity {
                        val row = requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView
                        geometry = requireNotNull(pages.pageGeometry(0))
                        assertEquals("The free and covered points must both be past the unchanged fit boundary",
                            300, pages.height - pages.presentationFitBottom)
                        assertTrue(coveredY + 6 < dock.bottom && blankY > dock.bottom && freeY < pages.height)
                        assertTrue(blankY - (coveredY + 6) < 24f && freeY - 6 - blankY >= 24f)
                        val visible = Rect()
                        assertTrue(pages.getLocalVisibleRect(visible) && visible.contains(center.toInt(), freeY.toInt()))
                        fun box(start: Int, end: Int, y: Float): TextBox {
                            val a = geometry.sourceAt(center - 16 - row.left, y - 6 - row.top)
                            val b = geometry.sourceAt(center + 16 - row.left, y + 6 - row.top)
                            assertTrue(geometry.source.contains(a.x, a.y) && geometry.source.contains(b.x, b.y))
                            return TextBox(start, end, a.x, a.y / geometry.fullHeight, b.x, b.y / geometry.fullHeight)
                        }
                        val measured = PageText("Body Covered Free", listOf(box(0, 4, 230f),
                            box(5, 12, coveredY), box(13, 17, freeY)))
                        pages.bind(state.copy(text = mapOf(0 to measured)))
                    }
                    awaitExcerpt {
                        var description: String? = null
                        scenario.onActivity {
                            description = pages.findViewHolderForAdapterPosition(0)?.itemView?.contentDescription?.toString()
                        }
                        description == "Page 1\nPage text excerpt\nBody\nFree"
                    }
                    scenario.onActivity { activity ->
                        activity.verifyTestDisplay()
                        assertFalse("Even direct page dispatch must reject the actual dock", dispatch(pages, MotionEvent.ACTION_DOWN, coveredY))
                        assertTrue(dispatch(host, MotionEvent.ACTION_DOWN, coveredY))
                        assertTrue(dispatch(host, MotionEvent.ACTION_UP, coveredY))
                    }
                    awaitExcerpt {
                        var clicked = false
                        scenario.onActivity { clicked = dockClicks == 1 }
                        clicked
                    }
                    scenario.onActivity {
                        assertFalse(pages.hasActiveSelection(905L))
                        assertTrue(dispatch(host, MotionEvent.ACTION_DOWN, blankY))
                        pressedY = blankY
                    }
                    SystemClock.sleep((ViewConfiguration.getTapTimeout() + ViewConfiguration.getLongPressTimeout()).toLong())
                    scenario.onActivity {
                        assertFalse("A held blank point must not snap to words behind the dock", pages.hasActiveSelection(905L))
                        try { dispatch(host, MotionEvent.ACTION_CANCEL, blankY) } finally { pressedY = null }
                        assertTrue("The visibly exposed artwork must admit an ordinary press", dispatch(host, MotionEvent.ACTION_DOWN, freeY))
                        pressedY = freeY
                    }
                    awaitExcerpt {
                        var active = false
                        scenario.onActivity { active = pages.hasActiveSelection(905L) }
                        active
                    }
                    scenario.onActivity {
                        try { assertTrue(dispatch(host, MotionEvent.ACTION_UP, freeY)) } finally { pressedY = null }
                        assertNotNull(nativeTestAction(pages, "Copy selected text"))
                        val row = requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView
                        val provider = requireNotNull(nativeTestSelectionHandleProvider(row))
                        val visibleHandle = requireNotNull(provider.createAccessibilityNodeInfo(1))
                        @Suppress("DEPRECATION")
                        visibleHandle.recycle()
                        val origin = Point()
                        assertTrue(pages.getGlobalVisibleRect(Rect(), origin))
                        val clipAt = pages.height - pages.presentationFitBottom
                        val coveredBottom = pages.rootView.height - origin.y - clipAt
                        assertTrue(coveredBottom > 0)
                        // Cover the entire lower band without moving the dock or fit.
                        val obstruction = WindowInsetsCompat.Builder()
                            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, coveredBottom))
                            .setVisible(WindowInsetsCompat.Type.ime(), true).build()
                        assertEquals(coveredBottom, obstruction.getInsets(WindowInsetsCompat.Type.ime()).bottom)
                        pages.updatePresentationWindowInsets(obstruction)
                        assertNull("Selection handle behind the new inset must retire", provider.createAccessibilityNodeInfo(1))
                        assertNull(provider.createAccessibilityNodeInfo(2))
                        assertFalse("The formerly free point is now covered", dispatch(pages, MotionEvent.ACTION_DOWN, freeY))
                        assertEquals(370, dock.bottom)
                        assertEquals(120, pages.presentationFitBottom)
                        assertEquals(geometry, pages.pageGeometry(0))
                        assertEquals(state.viewport, pages.displayedPagePose(0))
                        assertEquals(1, dockClicks)
                    }
                    awaitExcerpt {
                        var description: String? = null
                        scenario.onActivity {
                            description = pages.findViewHolderForAdapterPosition(0)?.itemView?.contentDescription?.toString()
                        }
                        description == "Page 1\nPage text excerpt\nBody"
                    }
                } finally {
                    scenario.onActivity {
                        if (created) {
                            try { pressedY?.let { dispatch(host, MotionEvent.ACTION_CANCEL, it) } }
                            finally { pages.dispose() }
                        }
                    }
                }
            }
        } finally { bitmap.recycle() }
    }

    private fun joinExcerpt(job: Job) {
        check(Looper.myLooper() != Looper.getMainLooper())
        runBlocking { withTimeout(5_000) { job.join() } }
    }

    private fun awaitExcerpt(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(16)
        }
        assertTrue("Timed out waiting for the real page excerpt", condition())
    }

}
