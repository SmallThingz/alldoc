package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import app.smallthingz.alldoc.state.ViewportState
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

class NativePageAnchorClampTest {
    @Test fun presentationResizeAndCoverPreserveRequestedPartialPage() {
        val bitmap = Bitmap.createBitmap(16, 24, Bitmap.Config.ARGB_8888)
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                val requested = AtomicReference(1 to .45f)
                val saved = AtomicReference(requested.get())
                val writes = AtomicInteger()
                var active = true
                val images = (0..2).associateWith { ReaderPageImage(bitmap) }
                val aspects = (0..2).associateWith { 1.5f }
                fun state() = NativeReaderPagesState(1, 3, 1, .45f, ViewportState(zoom = 2f), 0,
                    images, aspects, emptyMap(), emptyMap(), emptySet(), null, true, active, false, false,
                    Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())
                scenario.onActivity { activity ->
                    pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                        allowed = { true }, visiblePages = { _, _ -> },
                        position = { _, page, fraction -> requested.set(page to fraction); writes.incrementAndGet() },
                        viewport = { _, _ -> }, gestureEnd = { saved.set(requested.get()) },
                        zoomAnimation = { _, _ -> }, currentPage = { _, _ -> }, navigationSettled = {},
                        scrollDirection = { _, _ -> }, tap = {}, revealControls = { false }, retryPage = { _, _ -> },
                        readText = null, requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> }))
                    activity.setContentView(FrameLayout(activity).apply { addView(pages, FrameLayout.LayoutParams(180, 360)) })
                    pages.bind(state())
                }
                fun left(): Int? {
                    var result: Int? = null
                    scenario.onActivity { result = pages.findViewHolderForAdapterPosition(1)?.itemView?.left }
                    return result
                }
                await { left()?.let { it < -20 } == true }
                val initial = requireNotNull(left())
                assertEquals(1 to .45f, requested.get())
                assertEquals(0, writes.get())
                scenario.onActivity { pages.layoutParams = pages.layoutParams.apply { width = 360; height = 180 } }
                await { left()?.let { abs(it) <= 1 } == true }
                assertEquals("Layout clamp cannot replace the requested anchor", 1 to .45f, requested.get())
                scenario.onActivity { active = false; pages.bind(state()) }
                assertEquals("Idle cover cannot save the temporary clamp", 1 to .45f, saved.get())
                assertEquals(0, writes.get())
                scenario.onActivity {
                    pages.layoutParams = pages.layoutParams.apply { width = 180; height = 360 }
                    active = true; pages.bind(state())
                }
                await { left()?.let { abs(it - initial) <= 1 } == true }
                assertEquals(1 to .45f, requested.get())
                scenario.onActivity { pages.dispose() }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun shortSlideJumpKeepsItsPlacedPoseAndFocusAtTheEndClamp() {
        val bitmap = Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888)
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                lateinit var host: FrameLayout
                val anchor = AtomicReference(0 to 0f)
                val current = AtomicInteger(-1)
                val committed = AtomicReference(0 to 0f)
                val images = (0..4).associateWith { ReaderPageImage(bitmap) }
                fun state(id: Long, page: Int, fraction: Float, rev: Long, jump: Boolean = false, seen: Int? = null) =
                    NativeReaderPagesState(id, 5, page, fraction, ViewportState(), rev, images,
                        (0..4).associateWith { .5625f }, emptyMap(), emptyMap(), emptySet(), null,
                        false, true, false, false, Color.WHITE, 0, 0, ReaderSelectionToolbarInsets(),
                        explicitJump = jump, restoredReadingPage = seen)
                fun attach(snapshot: NativeReaderPagesState) {
                    current.set(-1)
                    pages = NativeReaderPages(host.context, NativeReaderPagesCallbacks(
                        allowed = { true }, visiblePages = { _, _ -> }, position = { _, p, f -> anchor.set(p to f) },
                        viewport = { _, _ -> }, gestureEnd = { committed.set(anchor.get()) }, zoomAnimation = { _, _ -> },
                        currentPage = { _, p -> current.set(p) }, pendingCurrentPage = { _, _ -> },
                        navigationSettled = {}, scrollDirection = { _, _ -> }, tap = {}, revealControls = { false },
                        retryPage = { _, _ -> }, readText = null, requestPageText = { _, _ -> },
                        selectPageText = null, visibleRegions = { _, _ -> }))
                    // Match the physical frame's 1080:1865 reading interval and 629-pixel pitch.
                    val width = (8f * host.resources.displayMetrics.density * 1080f / 21f).toInt()
                    host.addView(pages, FrameLayout.LayoutParams(width, width * 1865 / 1080))
                    pages.bind(snapshot)
                }
                scenario.onActivity { activity ->
                    host = FrameLayout(activity); activity.setContentView(host); attach(state(1, 0, 0f, 0))
                }
                await { current.get() >= 0 }
                fun resizeReadingInterval(pixelsAt1080: Int) {
                    var expectedHeight = 0
                    scenario.onActivity {
                        expectedHeight = pages.width * pixelsAt1080 / 1080
                        pages.layoutParams = pages.layoutParams.apply { height = expectedHeight }
                    }
                    await {
                        var placed = false
                        scenario.onActivity { placed = pages.height == expectedHeight && !pages.isLayoutRequested }
                        placed
                    }
                }
                fun awaitCommittedPose(target: Int, atEnd: Boolean) = await {
                    var matches = false
                    scenario.onActivity {
                        val (first, fraction) = committed.get()
                        val row = pages.findViewHolderForAdapterPosition(first)?.itemView
                        val next = pages.findViewHolderForAdapterPosition(first + 1)?.itemView
                        val selected = pages.findViewHolderForAdapterPosition(target)?.itemView
                        if (first in 0 until target && row != null && next != null && selected != null) {
                            val pitch = next.top - row.top
                            matches = pitch > 0 && next.top > pages.paddingTop && row.top <= pages.paddingTop + (pitch - row.height) &&
                                abs((pages.paddingTop - row.top).coerceAtLeast(0) - pitch * fraction) <= 1f &&
                                selected.top >= pages.paddingTop && selected.bottom <= pages.height - pages.paddingBottom &&
                                !pages.isLayoutRequested && current.get() == target && atEnd == !pages.canScrollVertically(1)
                        }
                    }
                    matches
                }
                var id = 1L
                for (target in listOf(2, 3)) {
                    // Reproduce the two measured reading intervals at view level, without an IME dependency.
                    if (target == 3) resizeReadingInterval(1060)
                    scenario.onActivity {
                        anchor.set(target to 0f); committed.set(-1 to 0f)
                        pages.bind(state(id, target, 0f, 1, jump = true))
                    }
                    awaitCommittedPose(target, atEnd = false)
                    if (target == 3) {
                        val shortPose = committed.get()
                        resizeReadingInterval(1865)
                        awaitCommittedPose(target, atEnd = true)
                        assertNotEquals("Expanded layout must commit its own measured pose", shortPose, committed.get())
                    }
                    val saved = committed.get()
                    var top = 0
                    scenario.onActivity {
                        val child = requireNotNull(pages.findViewHolderForAdapterPosition(target)).itemView
                        top = child.top
                        if (target == 3) assertFalse("Fourth slide shares the final viewport", pages.canScrollVertically(1))
                        pages.dispose(); host.removeView(pages)
                        id++
                        attach(state(id, saved.first, saved.second, 0, seen = target))
                    }
                    await {
                        var same = false
                        scenario.onActivity {
                            val child = pages.findViewHolderForAdapterPosition(target)?.itemView
                            same = current.get() == target && child != null && abs(child.top - top) <= 1
                        }
                        same
                    }
                }
                // Reopening an unrelated stored observation cannot force its label onto this pose.
                val tail = anchor.get()
                scenario.onActivity {
                    pages.dispose(); host.removeView(pages)
                    attach(state(id + 1, tail.first, tail.second, 0, seen = 0))
                }
                await { current.get() == 4 }
                scenario.onActivity { pages.dispose() }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun externalNormalZoomKeepsReadingProbeAndRequestedPoseUntilNewNavigation() {
        val bitmap = Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888)
        val replacement = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888)
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                val anchor = AtomicReference(0 to 0f)
                val current = AtomicInteger(-1)
                val viewportWrites = AtomicInteger()
                var viewport = ViewportState()
                var revision = 0L
                var images = (0..4).associateWith { ReaderPageImage(bitmap) }
                fun state() = NativeReaderPagesState(1, 5, anchor.get().first, anchor.get().second,
                    viewport, revision, images, (0..4).associateWith { .5625f }, emptyMap(), emptyMap(),
                    emptySet(), null, false, true, false, false, Color.WHITE, 0, 0,
                    ReaderSelectionToolbarInsets(), explicitJump = revision > 0)
                scenario.onActivity { activity ->
                    pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                        allowed = { true }, visiblePages = { _, _ -> },
                        position = { _, p, f -> anchor.set(p to f) },
                        viewport = { _, pose -> viewportWrites.incrementAndGet(); viewport = pose },
                        gestureEnd = {}, zoomAnimation = { _, _ -> }, currentPage = { _, p -> current.set(p) },
                        navigationSettled = {}, scrollDirection = { _, _ -> }, tap = {}, revealControls = { false },
                        retryPage = { _, _ -> }, readText = null, requestPageText = { _, _ -> },
                        selectPageText = null, visibleRegions = { _, _ -> }))
                    activity.setContentView(FrameLayout(activity).apply {
                        addView(pages, FrameLayout.LayoutParams(320, 600))
                    })
                    pages.bind(state())
                }
                try {
                    await { current.get() >= 0 }
                    // Same contract as model.goToPage followed by route binding: only this
                    // explicit navigation increments the revision. Position callbacks persist
                    // the first visible row, which is allowed to differ from the reading page.
                    scenario.onActivity {
                        anchor.set(1 to 0f); revision++
                        pages.bind(state())
                    }
                    await {
                        var ready = false
                        scenario.onActivity {
                            val first = pages.findViewHolderForAdapterPosition(0)?.itemView
                            val row = pages.findViewHolderForAdapterPosition(1)?.itemView
                            ready = first != null && row != null && first.top < pages.paddingTop &&
                                first.bottom > pages.paddingTop && row.top > pages.paddingTop &&
                                row.bottom < pages.height - pages.paddingBottom && anchor.get().first == 0 &&
                                current.get() == 1 && !pages.isLayoutRequested && !pages.hasPendingAdapterUpdates() &&
                                pages.displayedPagePose(1) == viewport
                        }
                        ready
                    }
                    var probe = 0f
                    var sourceFraction = 0f
                    var fitTop = 0
                    var fitHeight = 0
                    var writesBefore = 0
                    scenario.onActivity {
                        val row = requireNotNull(pages.findViewHolderForAdapterPosition(1)).itemView
                        probe = pages.paddingTop + (pages.height - pages.paddingTop - pages.paddingBottom) / 3f
                        // Independent oracle for uncropped, unrotated rows: normalized vertical
                        // position within the measured row, not the production anchor helper.
                        sourceFraction = (probe - row.top) / row.height
                        assertTrue(sourceFraction > .4f && sourceFraction < .6f)
                        fitTop = row.top; fitHeight = row.height
                        writesBefore = viewportWrites.get()
                    }
                    val zoom = ViewportState(zoom = 2f, centerX = .25f, centerY = .35f)
                    scenario.onActivity {
                        viewport = zoom
                        pages.bind(state()) // External viewport only: no touch, Go, or revision change.
                    }
                    fun awaitPaintedPose(target: Int, pose: ViewportState, expectedHeight: Int) = await {
                        var ready = false
                        scenario.onActivity {
                            val row = pages.findViewHolderForAdapterPosition(target)?.itemView
                            ready = row != null && abs(row.height - expectedHeight) <= 1 &&
                                !pages.isLayoutRequested && !pages.hasPendingAdapterUpdates() &&
                                pages.displayedPagePose(target) == pose
                        }
                        ready
                    }
                    awaitPaintedPose(1, zoom, fitHeight * 2)
                    var zoomTop = 0
                    scenario.onActivity {
                        val row = requireNotNull(pages.findViewHolderForAdapterPosition(1)).itemView
                        assertEquals("The original source point stays at the reading probe",
                            probe, row.top + sourceFraction * row.height, 1.5f)
                        assertEquals("Zoom cannot substitute the preceding reading page", 1, current.get())
                        assertEquals("External cross-axis intent must not be rewritten", zoom, viewport)
                        assertEquals(zoom, pages.displayedPagePose(1))
                        assertEquals("No viewport echo for a model-originated pose", writesBefore, viewportWrites.get())
                        assertEquals(1L, revision)
                        zoomTop = row.top
                        // Ordinary image publication at the same aspect/pose must not apply
                        // another zoom placement or change the external viewport intent.
                        images = (0..4).associateWith { ReaderPageImage(replacement) }
                        pages.bind(state())
                    }
                    await {
                        var drawn = false
                        scenario.onActivity { drawn = pages.displayedPageBitmap(1) === replacement }
                        drawn
                    }
                    scenario.onActivity {
                        assertEquals(zoomTop, requireNotNull(pages.findViewHolderForAdapterPosition(1)).itemView.top)
                        assertEquals(zoom, viewport)
                        assertEquals(writesBefore, viewportWrites.get())
                        viewport = ViewportState() // The production Reset view API uses this pose.
                        pages.bind(state())
                    }
                    awaitPaintedPose(1, ViewportState(), fitHeight)
                    scenario.onActivity {
                        val row = requireNotNull(pages.findViewHolderForAdapterPosition(1)).itemView
                        assertEquals("Reset view restores the same source position", fitTop.toFloat(), row.top.toFloat(), 1.5f)
                        assertEquals(probe, row.top + sourceFraction * row.height, 1.5f)
                        assertEquals(1, current.get())
                        assertEquals(ViewportState(), viewport)
                        assertEquals(writesBefore, viewportWrites.get())
                        // A newer explicit navigation owns placement even if it also changes zoom.
                        anchor.set(3 to 0f); revision++
                        viewport = zoom
                        pages.bind(state())
                    }
                    awaitPaintedPose(3, zoom, fitHeight * 2)
                    await { current.get() == 3 }
                    scenario.onActivity {
                        val row = requireNotNull(pages.findViewHolderForAdapterPosition(3)).itemView
                        assertTrue("The newer target must actually be visible", row.top >= pages.paddingTop &&
                            row.bottom <= pages.height - pages.paddingBottom)
                        assertEquals("Navigation keeps its requested pose", zoom, viewport)
                        assertEquals(writesBefore, viewportWrites.get())
                    }
                } finally { scenario.onActivity { pages.dispose() } }
            }
        } finally { replacement.recycle(); bitmap.recycle() }
    }

    @Test fun shortFinalPageReportsCompletionWithoutReplacingViewportAnchor() {
        val bitmap = Bitmap.createBitmap(16, 48, Bitmap.Config.ARGB_8888)
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                val requested = AtomicReference(0 to 0f)
                val saved = AtomicReference(requested.get())
                val current = AtomicInteger(-1)
                val images = (0..2).associateWith { ReaderPageImage(bitmap) }
                val aspects = mapOf(0 to 3f, 1 to 3f, 2 to .25f)
                fun state(id: Long) = NativeReaderPagesState(id, 3, saved.get().first, saved.get().second,
                    ViewportState(), 0, images, aspects, emptyMap(), emptyMap(), emptySet(), null,
                    false, true, false, false, Color.WHITE, 32, 32, ReaderSelectionToolbarInsets())
                fun callbacks() = NativeReaderPagesCallbacks(
                    allowed = { true }, visiblePages = { _, _ -> },
                    position = { _, page, fraction -> requested.set(page to fraction) }, viewport = { _, _ -> },
                    gestureEnd = { saved.set(requested.get()) }, zoomAnimation = { _, _ -> },
                    currentPage = { _, page -> current.set(page) }, navigationSettled = {}, scrollDirection = { _, _ -> },
                    tap = {}, revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                    requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> })
                lateinit var host: FrameLayout
                scenario.onActivity { activity ->
                    pages = NativeReaderPages(activity, callbacks())
                    host = FrameLayout(activity).apply { addView(pages, FrameLayout.LayoutParams(200, 400)) }
                    activity.setContentView(host)
                    pages.bind(state(1))
                }
                await { current.get() == 0 }
                repeat(8) {
                    var canScroll = false
                    scenario.onActivity {
                        canScroll = pages.canScrollVertically(1)
                        if (canScroll) assertTrue(pages.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                    }
                    if (canScroll) {
                        SystemClock.sleep(500)
                        await { var idle = false; scenario.onActivity { idle = pages.scrollState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE }; idle }
                    }
                }
                await {
                    var endpoint = false
                    scenario.onActivity {
                        val last = pages.findViewHolderForAdapterPosition(2)?.itemView
                        endpoint = !pages.canScrollVertically(1) && last != null &&
                            abs(last.bottom - (pages.height - pages.paddingBottom)) <= 1
                    }
                    endpoint
                }
                await { current.get() == 2 && requested.get().first == 1 && saved.get() == requested.get() }
                val endpointAnchor = saved.get()
                assertTrue(endpointAnchor.second > 0f)
                var predecessorTop = 0
                scenario.onActivity {
                    predecessorTop = requireNotNull(pages.findViewHolderForAdapterPosition(1)).itemView.top
                    pages.dispose(); host.removeView(pages)
                    pages = NativeReaderPages(host.context, callbacks())
                    host.addView(pages, FrameLayout.LayoutParams(200, 400))
                    pages.bind(state(2))
                }
                await {
                    var restored = false
                    scenario.onActivity {
                        restored = pages.findViewHolderForAdapterPosition(1)?.itemView?.top?.let { abs(it - predecessorTop) <= 1 } == true
                    }
                    restored
                }
                assertEquals(endpointAnchor, requested.get())
                assertEquals(endpointAnchor, saved.get())
                assertEquals(2, current.get())
                scenario.onActivity { assertTrue(pages.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null)) }
                await { current.get() == 1 && requested.get().first == 1 && requested.get().second < endpointAnchor.second }
                scenario.onActivity { pages.dispose() }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun endClampAndCoverDoNotOverwriteRequestedAnchor() {
        val bitmap = Bitmap.createBitmap(16, 24, Bitmap.Config.ARGB_8888)
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                val requested = AtomicReference(2 to .25f)
                val writes = AtomicInteger()
                val finishes = AtomicInteger()
                var active = true
                fun state() = NativeReaderPagesState(1, 3, 2, .25f, ViewportState(), 0,
                    (0..2).associateWith { ReaderPageImage(bitmap) }, (0..2).associateWith { 1.5f },
                    emptyMap(), emptyMap(), emptySet(), null, false, active, false, false, Color.WHITE,
                    0, 0, ReaderSelectionToolbarInsets())
                scenario.onActivity { activity ->
                    pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                        allowed = { true }, visiblePages = { _, _ -> },
                        position = { _, page, fraction -> requested.set(page to fraction); writes.incrementAndGet() },
                        viewport = { _, _ -> }, gestureEnd = { finishes.incrementAndGet() },
                        zoomAnimation = { _, _ -> }, currentPage = { _, _ -> }, navigationSettled = {},
                        scrollDirection = { _, _ -> }, tap = {}, revealControls = { false }, retryPage = { _, _ -> },
                        readText = null, requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> }))
                    activity.setContentView(FrameLayout(activity).apply { addView(pages, FrameLayout.LayoutParams(180, 180)) })
                    pages.bind(state())
                }
                fun top(): Int? {
                    var result: Int? = null
                    scenario.onActivity { result = pages.findViewHolderForAdapterPosition(2)?.itemView?.top }
                    return result
                }
                await { top()?.let { it < -20 } == true }
                val initialTop = requireNotNull(top())
                assertEquals(2 to .25f, requested.get())
                assertEquals("Initial layout must not publish a position", 0, writes.get())
                scenario.onActivity { pages.layoutParams = pages.layoutParams.apply { height = 360 } }
                await { top()?.let { it > 0 } == true }
                assertEquals("End clamp must not replace the requested anchor", 2 to .25f, requested.get())
                assertEquals(0, writes.get())
                val before = finishes.get()
                scenario.onActivity { active = false; pages.bind(state()) }
                await { finishes.get() > before }
                assertEquals("Idle cover must preserve the requested anchor", 2 to .25f, requested.get())
                assertEquals(0, writes.get())
                scenario.onActivity {
                    pages.layoutParams = pages.layoutParams.apply { height = 180 }
                    active = true
                    pages.bind(state())
                }
                await { top()?.let { abs(it - initialTop) <= 1 } == true }
                assertEquals(2 to .25f, requested.get())
                val down = SystemClock.uptimeMillis()
                fun send(action: Int, fraction: Float) = scenario.onActivity {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 90f, 36f + 45f * fraction, 0)
                    try { pages.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                val beforeDrag = finishes.get()
                var pressed = false
                try {
                    send(MotionEvent.ACTION_DOWN, 0f); pressed = true
                    repeat(8) { SystemClock.sleep(20); send(MotionEvent.ACTION_MOVE, (it + 1) / 8f) }
                    scenario.onActivity { active = false; pages.bind(state()) }
                    await { finishes.get() > beforeDrag && writes.get() > 0 }
                    assertNotEquals("Interrupted real input must replace the original anchor", 2 to .25f, requested.get())
                } finally { if (pressed) send(MotionEvent.ACTION_CANCEL, 1f) }
                scenario.onActivity { pages.dispose() }
            }
        } finally { bitmap.recycle() }
    }

    private fun await(condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 5000
        while (!condition()) { assertTrue("Timed out waiting for page placement", SystemClock.uptimeMillis() < end); SystemClock.sleep(16) }
    }
}
