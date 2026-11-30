package app.smallthingz.alldoc.ui

import android.content.res.Configuration
import android.graphics.Color
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.ViewportState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeMaterialButtonView
import kotlin.math.hypot

/** Actual child dispatch at the page gesture owner; no model retry or synthetic click. */
@RunWith(AndroidJUnit4::class)
class ReaderPageRetryGestureTest {
    @Test fun pendingRetryKeepsJitterAndRebindButRetiresCancelAndReplacedOwner() = fixture { scenario, h ->
        scenario.onActivity {
            var p = h.begin()
            h.pages.bind(h.state.copy())
            h.send(MotionEvent.ACTION_MOVE, p.first + 1f to p.second + 1f)
            h.send(MotionEvent.ACTION_UP, p)
            assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP), h.actions)
            assertEquals(listOf(1L to 0), h.retries)
            assertTrue(h.leases.isEmpty())

            p = h.begin()
            h.send(MotionEvent.ACTION_CANCEL, p)
            assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), h.actions)
            assertEquals(1, h.retries.size)
            assertTrue(h.leases.isEmpty())

            p = h.begin()
            h.state = h.state.copy(identity = 2L)
            h.pages.bind(h.state)
            h.releaseRetiredRetry(p)
            assertEquals("Old UP must not activate a replacement document", listOf(1L to 0), h.retries)
            assertTrue("Abandoning pending Retry must not acquire page/font ownership", h.leases.isEmpty())
        }
        awaitLayout(scenario, h)
        var resizedDown = 0f to 0f
        scenario.onActivity {
            val p = h.begin()
            h.send(MotionEvent.ACTION_UP, p)
            assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), h.actions)
            assertEquals(listOf(1L to 0, 2L to 0), h.retries)
            h.assertNoPageTapOrSelection()
            resizedDown = h.begin()
            // Real layout, without a model identity/viewport change, moves the right-
            // anchored control. Its original contact must not survive that movement.
            h.pages.layoutParams = h.pages.layoutParams.apply { width = 280 }
        }
        awaitLayout(scenario, h)
        scenario.onActivity {
            h.releaseRetiredRetry(resizedDown)
            assertEquals(2, h.retries.size)
            assertTrue(h.leases.isEmpty())
            val p = h.begin()
            h.send(MotionEvent.ACTION_UP, p)
            assertEquals(listOf(1L to 0, 2L to 0, 2L to 0), h.retries)

            val pending = h.begin()
            val binds = h.viewportBinds
            h.onAcquire = {
                // Synchronous invalidation while the retained DOWN is entering the page
                // handler must cancel the in-flight handoff, not replay stale coordinates.
                h.state = h.state.copy(selectionInsets = ReaderSelectionToolbarInsets(right = 24))
                h.pages.bind(h.state)
            }
            h.send(MotionEvent.ACTION_MOVE, pending.first - 80f to pending.second - 80f)
            h.releaseRetiredRetry(pending.first - 80f to pending.second - 80f)
            assertEquals(3, h.retries.size)
            assertEquals("Invalidated handoff must not pan", binds, h.viewportBinds)
            assertTrue(h.motion.isEmpty())
            h.assertBalancedLease()
            h.assertNoPageTapOrSelection()
        }
        awaitLayout(scenario, h)
        scenario.onActivity {
            val p = h.begin()
            h.send(MotionEvent.ACTION_UP, p)
            assertEquals(listOf(1L to 0, 2L to 0, 2L to 0, 2L to 0), h.retries)
        }
    }

    @Test fun retryDragHandsFirstMoveToPanAndCancelBalancesOwnership() = fixture { scenario, h ->
        scenario.onActivity {
            val before = h.state.viewport
            val top = h.row().top
            val p = h.begin()
            // One takeover MOVE must already pan; a second MOVE must not be required.
            h.send(MotionEvent.ACTION_MOVE, p.first - 80f to p.second - 80f)
            assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), h.actions)
            assertTrue("The interception MOVE must reach the existing pan handler",
                h.state.viewport != before || h.row().top != top)
            assertEquals(listOf(true), h.motion)
            assertEquals(listOf(true), h.leases.map { it.active })
            h.send(MotionEvent.ACTION_CANCEL, p.first - 80f to p.second - 80f)
            assertEquals(listOf(true, false), h.motion)
            h.assertBalancedLease()
            assertTrue(h.retries.isEmpty())
            h.assertNoPageTapOrSelection()
        }
        awaitLayout(scenario, h)
        scenario.onActivity {
            val p = h.begin()
            h.send(MotionEvent.ACTION_UP, p)
            assertEquals("Cancellation must leave the next real tap usable", listOf(1L to 0), h.retries)
        }
    }

    @Test fun retrySecondPointerHandsOffToScaleWithoutClickAndUpReleasesOwnership() = fixture { scenario, h ->
        scenario.onActivity {
            // The detector's physical minimum span can exceed the default fixture height.
            h.pages.layoutParams = h.pages.layoutParams.apply { height = minOf(h.root.height, 720) }
        }
        awaitLayout(scenario, h)
        scenario.onActivity {
            val before = h.state.viewport.zoom
            var beginSpan: Float? = null
            var peakFactor = 1f
            // Feed a copy of the same stream to a standalone framework detector to verify
            // that the device accepts the input before diagnosing the page handoff.
            h.scaleProbe = ScaleGestureDetector(h.pages.context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    beginSpan = detector.currentSpan
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    peakFactor = maxOf(peakFactor, detector.scaleFactor)
                    return true
                }
            })
            val p = h.begin()
            val lastSecond = h.panePoint(8f, h.pages.height - 8f)
            val dx = lastSecond.first - p.first
            val dy = lastSecond.second - p.second
            fun secondAt(fraction: Float) = p.first + dx * fraction to p.second + dy * fraction
            h.send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                p, secondAt(.1f), elapsedMillis = 16L)
            assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), h.actions)
            assertEquals(listOf(true), h.leases.map { it.active })
            // Keep both contacts in the pane and keep expanding after scale begins.
            for (step in 2..10) {
                h.send(MotionEvent.ACTION_MOVE, p, secondAt(step / 10f), elapsedMillis = 16L)
            }
            val metrics = h.pages.resources.displayMetrics
            val evidence = "pane=${h.pages.width}x${h.pages.height}, densityDpi=${metrics.densityDpi}, " +
                "xdpi=${metrics.xdpi}, maxSpan=${hypot(dx, dy)}, beginSpan=$beginSpan, peakFactor=$peakFactor, " +
                "zoom=$before→${h.state.viewport.zoom}, viewportBinds=${h.viewportBinds}, motion=${h.motion}"
            assertTrue("Fixture must send a growth sample after native scale begins. $evidence", peakFactor > 1f)
            assertTrue("Retry takeover must retain two-pointer scaling. $evidence", h.state.viewport.zoom > before)
            assertTrue(h.viewportBinds > 0)
            assertEquals(listOf(true), h.motion)
            assertEquals(listOf(true), h.leases.map { it.active })
            h.send(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                p, lastSecond, elapsedMillis = 16L)
            h.send(MotionEvent.ACTION_UP, p, elapsedMillis = 16L)
            h.scaleProbe = null
            assertEquals(listOf(true, false), h.motion)
            h.assertBalancedLease()
            assertTrue(h.retries.isEmpty())
            h.assertNoPageTapOrSelection()
        }
        awaitLayout(scenario, h)
        // Allow a wrongly seeded page GestureDetector's delayed tap to become observable.
        SystemClock.sleep(ViewConfiguration.getDoubleTapTimeout().toLong() + 50L)
        scenario.onActivity {
            h.assertNoPageTapOrSelection()
            assertTrue(h.retries.isEmpty())
            val p = h.begin()
            h.send(MotionEvent.ACTION_UP, p)
            assertEquals(listOf(1L to 0), h.retries)
        }
    }

    private data class Lease(val owner: Any, val active: Boolean, val identity: Long)

    private class Harness(activity: ReaderTestActivity) {
        val retries = ArrayList<Pair<Long, Int>>()
        val actions = ArrayList<Int>()
        val leases = ArrayList<Lease>()
        val motion = ArrayList<Boolean>()
        var pageTaps = 0
        var selectionRequests = 0
        var viewportBinds = 0
        var onAcquire: (() -> Unit)? = null
        var scaleProbe: ScaleGestureDetector? = null
        private var downTime = 0L
        private var eventTime = 0L
        private var observedButton: View? = null
        var state = NativeReaderPagesState(1L, 1, 0, 0f, ViewportState(zoom = 2f), 0L,
            emptyMap(), mapOf(0 to 2f), emptyMap(), emptyMap(), setOf(0), null,
            false, true, false, false, Color.WHITE, 0, 0, ReaderSelectionToolbarInsets(), supportsPointSelection = true)
        lateinit var pages: NativeReaderPages
        val root = FrameLayout(activity)

        fun mount(activity: ReaderTestActivity) {
            val context = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
                densityDpi = 160
            })
            pages = NativeReaderPages(context, NativeReaderPagesCallbacks(
                allowed = { it == state.identity && state.active }, visiblePages = { _, _ -> },
                position = { _, _, _ -> }, viewport = { id, pose ->
                    assertEquals(state.identity, id)
                    viewportBinds++
                    state = state.copy(viewport = pose)
                    pages.bind(state)
                }, gestureEnd = {}, zoomAnimation = { _, active -> motion += active },
                currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                tap = { pageTaps++ }, revealControls = { pageTaps++; false },
                retryPage = { id, index -> retries += id to index }, readText = null,
                requestPageText = { _, _ -> },
                selectPageText = { _, _, _, _ -> selectionRequests++; null },
                visibleRegions = { _, _ -> },
                selectionInteraction = { owner, active, id ->
                    leases += Lease(owner, active, id)
                    if (active) onAcquire?.let { callback -> onAcquire = null; callback() }
                }))
            root.addView(pages, FrameLayout.LayoutParams(320, 480))
            activity.setContentView(root)
            pages.bind(state)
        }

        fun row(): View = requireNotNull(pages.layoutManager?.findViewByPosition(0))
        fun button() = nativeTestViews(row()).filterIsInstance<NativeMaterialButtonView>().single()
        fun panePoint(x: Float, y: Float) = pages.left - root.scrollX + x to pages.top - root.scrollY + y

        fun begin(): Pair<Float, Float> {
            val row = row()
            val button = button()
            assertTrue(button.isEnabled && button.isShown && button.isAttachedToWindow)
            assertTrue(button.width > 0 && button.height > 0)
            assertTrue(row.matrix.isIdentity && pages.matrix.isIdentity)
            val left = row.left + button.x
            val top = row.top + button.y
            assertTrue("Whole Retry target must fit the page viewport", left >= 0f && top >= 0f &&
                left + button.width <= pages.width && top + button.height <= pages.height)
            val (paneLeft, paneTop) = panePoint(0f, 0f)
            assertTrue("Page fixture must fit the mounted Activity", paneLeft >= 0f && paneTop >= 0f &&
                paneLeft + pages.width <= root.width && paneTop + pages.height <= root.height)
            observedButton?.setOnTouchListener(null)
            observedButton = button
            actions.clear()
            button.setOnTouchListener { _, event -> actions += event.actionMasked; false }
            val point = panePoint(left + button.width / 2f, top + button.height / 2f)
            downTime = maxOf(SystemClock.uptimeMillis(), eventTime + 1)
            eventTime = downTime
            send(MotionEvent.ACTION_DOWN, point)
            assertEquals(listOf(MotionEvent.ACTION_DOWN), actions)
            return point
        }

        fun releaseRetiredRetry(point: Pair<Float, Float>) {
            // Cancellation can leave this UP unhandled at the root.
            dispatch(MotionEvent.ACTION_UP, arrayOf(point), 1L)
            assertFalse("The retired button must not receive UP", MotionEvent.ACTION_UP in actions)
            assertNoPageTapOrSelection()
        }

        fun send(action: Int, vararg points: Pair<Float, Float>, elapsedMillis: Long = 1L) {
            assertTrue("Mounted page owner must handle ${MotionEvent.actionToString(action)}",
                dispatch(action, points, elapsedMillis))
        }

        private fun dispatch(action: Int, points: Array<out Pair<Float, Float>>, elapsedMillis: Long): Boolean {
            val properties = Array(points.size) { index -> MotionEvent.PointerProperties().apply {
                id = index; toolType = MotionEvent.TOOL_TYPE_FINGER
            } }
            val coordinates = Array(points.size) { index -> MotionEvent.PointerCoords().apply {
                x = points[index].first; y = points[index].second; pressure = 1f; size = 1f
            } }
            if (action != MotionEvent.ACTION_DOWN) eventTime += elapsedMillis
            val event = MotionEvent.obtain(downTime, eventTime, action, points.size, properties, coordinates,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            try {
                scaleProbe?.let { detector ->
                    val sample = MotionEvent.obtain(event)
                    try { detector.onTouchEvent(sample) } finally { sample.recycle() }
                }
                return root.dispatchTouchEvent(event)
            } finally { event.recycle() }
        }

        fun assertBalancedLease() {
            assertEquals(listOf(true, false), leases.map { it.active })
            assertSame(leases[0].owner, leases[1].owner)
            assertEquals(listOf(state.identity, state.identity), leases.map { it.identity })
        }
        fun assertNoPageTapOrSelection() {
            assertEquals("Retry navigation must not become a page tap", 0, pageTaps)
            assertEquals("Retry navigation must not start text selection", 0, selectionRequests)
        }
        fun dispose() {
            observedButton?.setOnTouchListener(null)
            if (::pages.isInitialized) pages.dispose()
        }
    }

    private fun fixture(test: (ActivityScenario<ReaderTestActivity>, Harness) -> Unit) {
        launchReaderTestActivity().use { scenario ->
            var created: Harness? = null
            try {
                scenario.onActivity {
                    val harness = Harness(it)
                    created = harness
                    harness.mount(it)
                }
                val harness = requireNotNull(created)
                awaitLayout(scenario, harness)
                scenario.onActivity {
                    assertEquals(2f, harness.state.viewport.zoom, 0f)
                    harness.motion.clear(); harness.leases.clear(); harness.viewportBinds = 0
                    harness.selectionRequests = 0; harness.pageTaps = 0
                }
                test(scenario, harness)
            } finally { scenario.onActivity { created?.dispose() } }
        }
    }

    private fun awaitLayout(scenario: ActivityScenario<ReaderTestActivity>, h: Harness) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (true) {
            var ready = false
            scenario.onActivity {
                ready = h.pages.isAttachedToWindow && h.pages.width == h.pages.layoutParams.width &&
                    h.pages.height == h.pages.layoutParams.height &&
                    !h.pages.isLayoutRequested && !h.pages.hasPendingAdapterUpdates() &&
                    h.pages.layoutManager?.findViewByPosition(0)?.let {
                        h.button().isShown && h.button().width > 0 && !it.isLayoutRequested
                    } == true
            }
            if (ready) return
            assertTrue("Bounded Retry gesture fixture must settle", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(10)
        }
    }
}
