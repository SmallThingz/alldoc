package app.smallthingz.alldoc.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.OverScroller
import app.smallthingz.alldoc.state.ViewportState
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

/** Mounted view/trajectory regression; not a physical-input, frame-time or speedup benchmark. */
class NativePageAxisFlingTest {
    private enum class Second { SETTLED, SAME, REVERSE_X, ORTHOGONAL, DEVICE, ZOOM, RELOCATED, CANCEL, X_EDGE }
    private data class Axes(val x: Float, val y: Float)
    private data class Sample(val travel: PointF, val release: PointF,
        val residual: Axes?, val launched: Axes?, val expected: PointF?, val cancelled: Boolean)

    @Test fun zoomedRepeatedFlickCarriesIndependentAxesAcrossOrdinaryBinds() {
        for (horizontal in listOf(false, true)) {
            val standalone = trial(horizontal, Second.SETTLED)
            val repeated = trial(horizontal, Second.SAME)
            assertEquals(standalone.release.x, repeated.release.x, .5f)
            assertEquals(standalone.release.y, repeated.release.y, .5f)
            // This is the preimage-discriminating oracle, before checking new implementation fields.
            // Old zoom>1 releases have exactly standalone distance on both axes.
            assertTrue("A live X catch must extend post-UP movement", abs(repeated.travel.x) > abs(standalone.travel.x) + 3f)
            assertTrue("A live Y catch must extend post-UP movement", abs(repeated.travel.y) > abs(standalone.travel.y) + 3f)
            checkAxes(standalone)
            checkAxes(repeated)
            for (control in listOf(Second.REVERSE_X, Second.ORTHOGONAL, Second.DEVICE, Second.ZOOM, Second.RELOCATED))
                checkAxes(trial(horizontal, control))
            assertTrue(trial(horizontal, Second.CANCEL).cancelled)
        }
        // Cross-axis clamping must not promote an invisible spline's residual to fresh momentum.
        checkAxes(trial(false, Second.X_EDGE))
    }

    private fun checkAxes(sample: Sample) {
        val actual = requireNotNull(sample.launched) { "No independently driven axis trajectories" }
        val expected = requireNotNull(sample.expected)
        assertEquals("Actual X launch uses only its signed residual", abs(expected.x.roundToInt()).toFloat(), actual.x, 1.5f)
        assertEquals("Actual Y launch uses only its signed residual", abs(expected.y.roundToInt()).toFloat(), actual.y, 1.5f)
    }

    private fun trial(horizontal: Boolean, control: Second): Sample {
        val bitmap = Bitmap.createBitmap(24, if (horizontal) 24 else 192, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.BLUE)
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                lateinit var state: NativeReaderPagesState
                lateinit var reading: OverScroller
                lateinit var config: ViewConfiguration
                var onStop: () -> Unit = {}
                val pagesClass = NativeReaderPages::class.java
                val scrollerField = pagesClass.getDeclaredField("scroller").apply { isAccessible = true }
                val coastingField = pagesClass.getDeclaredField("coasting").apply { isAccessible = true }
                // Optional so the old source reaches the public displacement failure above.
                val axesField = pagesClass.declaredFields.firstOrNull { it.name == "coastAxes" }?.apply { isAccessible = true }
                fun coasting() = coastingField.getBoolean(pages)
                fun point(): PointF {
                    val row = requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView
                    val geometry = requireNotNull(pages.pageGeometry(0))
                    val center = geometry.itemAt(.5f, geometry.fullHeight / 2f)
                    return PointF(center.x + row.left, center.y + row.top)
                }
                fun axes(residual: Boolean): Axes? {
                    val owner = axesField?.get(pages) ?: return null
                    val cross = owner.javaClass.getDeclaredField("cross").apply { isAccessible = true }.get(owner) as? OverScroller
                    fun speed(axis: OverScroller?, x: Boolean): Float {
                        if (axis == null) return 0f
                        assertEquals("Each scroller must really be one-axis", 0, if (x) axis.finalY else axis.finalX)
                        if (!residual) return axis.currVelocity
                        if (axis.isFinished) return 0f
                        val remaining = if (x) axis.finalX - axis.currX else axis.finalY - axis.currY
                        return if (remaining == 0) 0f else (if (remaining > 0) 1 else -1) * axis.currVelocity
                    }
                    return if (horizontal) Axes(speed(reading, true), speed(cross, false))
                        else Axes(speed(cross, true), speed(reading, false))
                }
                fun reference(vx: Float, vy: Float): PointF = OverScroller(pages.context).run {
                    fling(0, 0, vx.roundToInt(), vy.roundToInt(), -1000000, 1000000, -1000000, 1000000)
                    PointF(finalX.toFloat(), finalY.toFloat())
                }
                val interval = 5L
                val steps = 6
                val duration = (steps + 1) * interval
                fun stroke(up: Long, reverseX: Boolean = false, device: Int = 7,
                    cancel: Boolean = false, zeroX: Boolean = false, afterDown: () -> Unit = {}): PointF {
                    val tracker = VelocityTracker.obtain()
                    val down = up - duration
                    val properties = arrayOf(MotionEvent.PointerProperties().apply {
                        id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER
                    })
                    val coordinates = arrayOf(MotionEvent.PointerCoords().apply { pressure = 1f; size = 1f })
                    var result = PointF()
                    try {
                        for (sample in 0..steps + 1) {
                            val action = when (sample) {
                                0 -> MotionEvent.ACTION_DOWN
                                steps + 1 -> if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP
                                else -> MotionEvent.ACTION_MOVE
                            }
                            val time = down + sample * interval
                            assertTrue("Timestamped fixture input must not be in the future", time <= SystemClock.uptimeMillis())
                            val moved = sample.coerceAtMost(steps)
                            coordinates[0].x = 120f + (if (zeroX) 0 else if (reverseX) 1 else -1) * moved * (if (horizontal) 4f else 2f)
                            coordinates[0].y = 160f - moved * (if (horizontal) 2f else 4f)
                            val event = MotionEvent.obtain(down, time, action, 1, properties, coordinates,
                                0, 0, 1f, 1f, device, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                            try {
                                tracker.addMovement(event)
                                if (sample == steps + 1) {
                                    tracker.computeCurrentVelocity(1000, config.scaledMaximumFlingVelocity.toFloat())
                                    result = PointF(tracker.xVelocity, tracker.yVelocity)
                                }
                                assertTrue("$control rejected ${MotionEvent.actionToString(action)}", pages.dispatchTouchEvent(event))
                                if (sample == 0) afterDown()
                            } finally { event.recycle() }
                        }
                    } finally { tracker.recycle() }
                    return result
                }
                scenario.onActivity { activity ->
                    val context = activity.createConfigurationContext(
                        Configuration(activity.resources.configuration).apply { densityDpi = 160 })
                    state = NativeReaderPagesState(1, 1, 0, if (horizontal) .1f else .5f,
                        ViewportState(zoom = 12f, centerX = if (control == Second.X_EDGE) 1f else .5f), 0,
                        mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to if (horizontal) 1f else 8f),
                        emptyMap(), emptyMap(), emptySet(), null, horizontal, true, false, false,
                        Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())
                    pages = NativeReaderPages(context, NativeReaderPagesCallbacks(
                        allowed = { true }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                        viewport = { _, value ->
                            // Exercise normal same-owner production-style pose rebinds during each MOVE and coast.
                            state = state.copy(viewport = value)
                            pages.bind(state)
                        }, gestureEnd = {}, zoomAnimation = { _, active -> if (!active) onStop() },
                        currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                        tap = {}, revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                        requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> }))
                    pages.layoutDirection = View.LAYOUT_DIRECTION_LTR
                    reading = scrollerField.get(pages) as OverScroller
                    config = ViewConfiguration.get(context)
                    activity.setContentView(FrameLayout(activity).apply { addView(pages, FrameLayout.LayoutParams(240, 320)) })
                    pages.bind(state)
                }
                try {
                    await {
                        var ready = false
                        scenario.onActivity { ready = !pages.isLayoutRequested && !pages.hasPendingAdapterUpdates() && pages.pageGeometry(0) != null }
                        ready
                    }
                    var firstUp = 0L
                    var firstPoint = PointF()
                    var firstVelocity = PointF()
                    scenario.onActivity {
                        firstUp = SystemClock.uptimeMillis()
                        firstVelocity = stroke(firstUp)
                        assertTrue(coasting())
                        firstPoint = point()
                        assertTrue(abs(firstVelocity.x) > config.scaledMinimumFlingVelocity)
                        assertTrue(abs(firstVelocity.y) > config.scaledMinimumFlingVelocity)
                        assertTrue("Both axes need uncapped carry headroom", 2 * maxOf(abs(firstVelocity.x), abs(firstVelocity.y)) < config.scaledMaximumFlingVelocity)
                    }
                    var sample: Sample? = null
                    var releasePoint = PointF()
                    var expectedTravel = PointF()
                    var zoomAtRelease = 0f
                    await {
                        var released = false
                        scenario.onActivity {
                            val now = SystemClock.uptimeMillis()
                            if (now - firstUp <= duration || pages.isLayoutRequested || pages.hasPendingAdapterUpdates()) return@onActivity
                            if (control == Second.SETTLED && coasting()) return@onActivity
                            if (control != Second.SETTLED) assertTrue("The second DOWN must catch a live coast", coasting())
                            val advanced = point()
                            assertTrue("The first trajectory must move its actual reading row", if (horizontal) advanced.x < firstPoint.x else advanced.y < firstPoint.y)
                            val residual = axes(residual = true)
                            if (control != Second.SETTLED && residual != null) {
                                assertTrue("Unequal axes must both have discriminating live residuals", residual.x < -30f && residual.y < -30f && abs(residual.x - residual.y) > 30f)
                            }
                            if (control == Second.RELOCATED) onStop = {
                                onStop = {}
                                state = state.copy(viewport = state.viewport.copy(centerX = state.viewport.centerX - .02f))
                                pages.bind(state)
                            }
                            val velocity = stroke(now, reverseX = control == Second.REVERSE_X,
                                device = if (control == Second.DEVICE) 8 else 7, cancel = control == Second.CANCEL,
                                zeroX = control == Second.ORTHOGONAL,
                                afterDown = {
                                    if (control == Second.ZOOM) {
                                        val oldScale = requireNotNull(pages.pageGeometry(0)).scale
                                        val width = pages.width
                                        val height = pages.height
                                        assertEquals(240, width); assertEquals(320, height)
                                        state = state.copy(viewport = state.viewport.copy(zoom = 11f))
                                        pages.bind(state)
                                        // notifyDataSetChanged invalidates adapter positions. Complete the
                                        // mounted fixture's real layout while DOWN remains held; keep the
                                        // same measured MOVE/UP timestamps and independent velocity tracker.
                                        pages.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                                            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                                        pages.layout(pages.left, pages.top, pages.left + width, pages.top + height)
                                        assertFalse("ZOOM layout must consume adapter updates", pages.hasPendingAdapterUpdates())
                                        val row = requireNotNull(pages.findViewHolderForAdapterPosition(0))
                                        assertEquals(0, row.bindingAdapterPosition)
                                        assertTrue(row.itemView.isAttachedToWindow)
                                        assertEquals(width, pages.width); assertEquals(height, pages.height)
                                        assertEquals("Current mounted geometry must use the changed zoom",
                                            oldScale * 11f / 12f, requireNotNull(pages.pageGeometry(0)).scale, 1f)
                                        assertFalse("Held DOWN must keep the old coast stopped", coasting())
                                    }
                                })
                            onStop = {}
                            if (control != Second.CANCEL) {
                                if (control != Second.ORTHOGONAL) assertEquals(abs(firstVelocity.x), abs(velocity.x), .5f)
                                else assertEquals(0f, velocity.x, 0f)
                                assertEquals(firstVelocity.y, velocity.y, .5f)
                            }
                            releasePoint = point()
                            zoomAtRelease = state.viewport.zoom
                            val eligible = control in listOf(Second.SAME, Second.REVERSE_X, Second.ORTHOGONAL, Second.X_EDGE)
                            fun expected(v: Float, r: Float, x: Boolean): Float =
                                if (eligible && v * r > 0f && !(x && control == Second.X_EDGE)) v + r else v
                            val expected = residual?.let { PointF(expected(velocity.x, it.x, true), expected(velocity.y, it.y, false)) }
                                ?: if (axesField != null) PointF(velocity.x, velocity.y) else null
                            val launched = axes(residual = false)
                            sample = Sample(PointF(), velocity, residual, launched, expected, control == Second.CANCEL)
                            if (control == Second.CANCEL) {
                                assertFalse("CANCEL must retire both actual axes", coasting())
                                assertNull(axesField?.get(pages))
                            } else {
                                assertTrue(coasting())
                                // For the old source, derive its standalone destination without depending on new fields.
                                expectedTravel = reference(expected?.x ?: velocity.x, expected?.y ?: velocity.y)
                            }
                            released = true
                        }
                        released
                    }
                    await {
                        var settled = false
                        scenario.onActivity { settled = !coasting() && !pages.isLayoutRequested && !pages.hasPendingAdapterUpdates() }
                        settled
                    }
                    var answer: Sample? = null
                    scenario.onActivity {
                        val end = point()
                        val travel = PointF(end.x - releasePoint.x, end.y - releasePoint.y)
                        assertEquals("Coast must preserve zoom", zoomAtRelease, state.viewport.zoom, 0f)
                        if (control == Second.CANCEL) {
                            assertEquals(0f, travel.x, .5f); assertEquals(0f, travel.y, .5f)
                        } else {
                            assertEquals("Actual X displacement follows its own trajectory", if (control == Second.X_EDGE) 0f else expectedTravel.x, travel.x, 3f)
                            assertEquals("Actual Y displacement follows its own trajectory", expectedTravel.y, travel.y, 3f)
                        }
                        answer = requireNotNull(sample).copy(travel = travel)
                    }
                    return requireNotNull(answer)
                } finally { scenario.onActivity { onStop = {}; pages.dispose() } }
            }
        } finally { bitmap.recycle() }
    }

    private fun await(condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 5000
        while (!condition()) {
            assertTrue("Timed out waiting for owned page motion/layout", SystemClock.uptimeMillis() < end)
            SystemClock.sleep(16)
        }
    }
}
