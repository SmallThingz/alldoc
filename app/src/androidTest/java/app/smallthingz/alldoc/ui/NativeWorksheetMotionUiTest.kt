package app.smallthingz.alldoc.ui

import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.OverScroller
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.SheetCellRange
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.state.SheetPosition
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.animation.SplineBasedFloatDecayAnimationSpec
import smallthingz.ui.unit.Density

@RunWith(AndroidJUnit4::class)
class NativeWorksheetMotionUiTest {
    @Test fun worksheetCoastsAtPlatformFlingSpeedBelowFormerFixedThreshold() {
        val sheet = SheetInfo(0, "Flick", 1000, 1000, 1000, 1000, 100000.0, 100000.0, showHeadings = false)
        launchReaderTestActivity().use { scenario ->
            lateinit var fixture: Fixture
            scenario.onActivity { activity ->
                fixture = Fixture(NativeWorksheetView(activity), SheetGeometry(sheet))
                fixture.position.set(SheetPosition(0, 1000.0, 1000.0))
                activity.setContentView(fixture.view)
                fixture.bind()
            }
            await { fixture.view.isShown && fixture.view.width > 0 }
            var releaseY = 0.0
            scenario.onActivity {
                val view = fixture.view
                val minimum = ViewConfiguration.get(view.context).scaledMinimumFlingVelocity
                assumeTrue("Requires a platform fling minimum below the former cutoff", minimum < 180)
                val targetSpeed = (minimum + 180f) / 2f
                val tracker = VelocityTracker.obtain()
                try {
                    val down = SystemClock.uptimeMillis() - 308L
                    val x = view.width / 2f
                    val y = view.height / 2f
                    fun send(action: Int, elapsed: Long) {
                        val distance = targetSpeed * elapsed / 1000f
                        val event = MotionEvent.obtain(down, down + elapsed, action, x, y - distance, 0).apply {
                            source = InputDevice.SOURCE_TOUCHSCREEN
                        }
                        try {
                            tracker.addMovement(event)
                            assertTrue(view.dispatchTouchEvent(event))
                        } finally { event.recycle() }
                    }
                    send(MotionEvent.ACTION_DOWN, 0)
                    for (step in 1..10) send(MotionEvent.ACTION_MOVE, step * 30L)
                    releaseY = fixture.position.get().y
                    assertTrue("The drag must move the sheet before release", releaseY > 1000.0)
                    send(MotionEvent.ACTION_UP, 308)
                    tracker.computeCurrentVelocity(1000)
                    val speed = -tracker.yVelocity
                    assertTrue("Fixture release speed was ${speed}px/s", speed >= minimum && speed < 180f)
                } finally { tracker.recycle() }
            }
            await { fixture.position.get().y > releaseY + 1.0 }
        }
    }

    @Test fun worksheetSlowAndFastFlicksTravelThePlatformCoastDistance() {
        val sheet = SheetInfo(0, "Runway", 1000, 1000, 1000, 1000, 100000.0, 100000.0, showHeadings = false)
        data class Stroke(val distancePx: Float, val fastMs: Long, val steps: Int,
            val minMeasured: Float, val maxMeasured: Float)
        data class Coast(val speed: Float, val expectedPx: Int, val actualPx: Double)
        launchReaderTestActivity().use { scenario ->
            lateinit var fixture: Fixture
            scenario.onActivity { activity ->
                fixture = Fixture(NativeWorksheetView(activity), SheetGeometry(sheet))
                fixture.position.set(SheetPosition(0, 1000.0, 1000.0, zoom = 2f))
                activity.setContentView(fixture.view)
                fixture.bind()
            }
            try {
                await { fixture.request.get() != null }
                lateinit var stroke: Stroke
                scenario.onActivity {
                    val view = fixture.view
                    val config = ViewConfiguration.get(view.context)
                    val min = config.scaledMinimumFlingVelocity.toFloat()
                    val max = config.scaledMaximumFlingVelocity.toFloat()
                    val slop = config.scaledTouchSlop
                    val available = minOf(view.height * .6f, maxOf(128f * view.resources.displayMetrics.density, 4f * slop))
                    val minDistance = 2f * slop + 1f
                    val room = max / 4f - min
                    assertTrue("Need a fourfold interval and drag runway: min=$min max=$max height=${view.height} slop=$slop",
                        min > 0f && room > 0f && available >= minDistance)
                    // Leave headroom at both limits, including on devices with a narrow interval.
                    val lowMargin = minOf(.25f * min, room / 4f)
                    val highMargin = minOf(.2f * max, room)
                    val fastLimit = max - highMargin
                    val shortest = maxOf(8L, ceil(minDistance * 1000.0 / fastLimit).toLong())
                    val longest = floor(available * 1000.0 / (4f * (min + lowMargin))).toLong()
                    assertTrue("No qualifying integer-ms stroke: min=$min max=$max available=$available durations=$shortest..$longest",
                        shortest <= longest)
                    val preferredMs = maxOf(48L, ceil(available * 1000.0 / fastLimit).toLong())
                    val fastMs = preferredMs.coerceIn(shortest, longest)
                    val distance = minOf(available, fastLimit * fastMs / 1000f)
                    val steps = maxOf(8, ((fastMs + 3) / 4).toInt())
                    stroke = Stroke(distance, fastMs, steps, min + lowMargin / 2f, max - highMargin / 2f)
                }
                fun flick(timeFactor: Long): Coast {
                    var speed = 0f
                    var expectedPx = 0
                    var releaseY = 0.0
                    var scale = 0.0
                    val beforeSettles = fixture.finishes.get()
                    scenario.onActivity {
                        it.verifyTestDisplay()
                        val view = fixture.view
                        val density = view.resources.displayMetrics.density
                        val start = fixture.position.get()
                        assertEquals(2f, start.zoom, 0f)
                        scale = 2.0 * density
                        val durationMs = stroke.fastMs * timeFactor
                        val down = SystemClock.uptimeMillis() - durationMs
                        val tracker = VelocityTracker.obtain()
                        try {
                            // Identical spatial samples with independent event clocks.
                            for (step in 0..stroke.steps) {
                                val action = when (step) {
                                    0 -> MotionEvent.ACTION_DOWN
                                    stroke.steps -> MotionEvent.ACTION_UP
                                    else -> MotionEvent.ACTION_MOVE
                                }
                                val tick = stroke.fastMs * step / stroke.steps
                                val y = view.height * .8f - stroke.distancePx * tick / stroke.fastMs
                                val event = MotionEvent.obtain(down, down + tick * timeFactor, action, view.width / 2f, y, 0)
                                try {
                                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                                    tracker.addMovement(event)
                                    if (step == stroke.steps) releaseY = fixture.position.get().y
                                    assertTrue(view.dispatchTouchEvent(event))
                                } finally { event.recycle() }
                            }
                            tracker.computeCurrentVelocity(1000)
                            speed = -tracker.yVelocity
                            val target = stroke.distancePx * 1000f / durationMs
                            assertTrue("Independent release ${speed}px/s, target=$target, plan=$stroke",
                                speed in stroke.minMeasured..stroke.maxMeasured)
                            assertEquals("Qualify the measured slope", target, speed, target * .05f)
                            val reference = OverScroller(view.context)
                            reference.fling(0, 0, 0, speed.roundToInt(), 0, 0, 0, Int.MAX_VALUE)
                            expectedPx = reference.finalY
                            assertTrue("The drag moved before UP", releaseY > start.y)
                            assertTrue("The sheet has coast runway",
                                releaseY + (expectedPx + view.height) / scale < sheet.height)
                        } finally { tracker.recycle() }
                    }
                    await { fixture.finishes.get() > beforeSettles }
                    val end = fixture.position.get()
                    val twoFrames = AtomicBoolean()
                    scenario.onActivity {
                        fixture.view.postOnAnimation { fixture.view.postOnAnimation { twoFrames.set(true) } }
                    }
                    await(twoFrames::get)
                    assertEquals("Completed coast remains settled", end, fixture.position.get())
                    assertEquals("Exactly one settlement per release", beforeSettles + 1, fixture.finishes.get())
                    assertEquals(2f, end.zoom, 0f)
                    assertEquals(1000.0, end.x, 0.001)
                    return Coast(speed, expectedPx, (end.y - releaseY) * scale)
                }
                val slow = flick(4L)
                val fast = flick(1L)
                assertTrue("The measured velocities must distinguish the two strokes: $slow, $fast",
                    fast.speed / slow.speed in 3.8f..4.2f)
                for (coast in listOf(slow, fast)) {
                    assertEquals("Coast after UP at ${coast.speed}px/s", coast.expectedPx.toDouble(), coast.actualPx, 2.0)
                }
            } finally { scenario.onActivity { fixture.view.release() } }
        }
    }

    @Test(timeout = 35_000)
    fun repeatedWorksheetFlickCarriesOnlyLiveSameDirectionMomentum() {
        val sheet = SheetInfo(0, "Runway", 1000, 1000, 1000, 1000, 100000.0, 100000.0, showHeadings = false)
        val anchor = SheetPosition(0, 10000.0, 10000.0, zoom = 2f)
        data class Release(val velocity: Float, val y: Double, val settlements: Int, val upTime: Long)
        data class Travel(val speed: Float, val pixels: Double)
        launchReaderTestActivity().use { scenario ->
            lateinit var fixture: Fixture
            scenario.onActivity { activity ->
                fixture = Fixture(NativeWorksheetView(activity), SheetGeometry(sheet))
                fixture.position.set(anchor)
                activity.setContentView(fixture.view)
                fixture.bind()
            }
            try {
                await { fixture.request.get() != null }
                val view = fixture.view
                val stepMs = 12L
                val steps = 6
                val strokeDuration = (steps + 1) * stepMs
                lateinit var config: ViewConfiguration
                var scale = 0.0
                var strokePx = 0f
                scenario.onActivity {
                    config = ViewConfiguration.get(view.context)
                    scale = anchor.zoom * view.resources.displayMetrics.density.toDouble()
                    strokePx = minOf(120f, config.scaledMaximumFlingVelocity * (steps * stepMs / 3000f), view.height * .35f)
                    assertTrue("Need a drag beyond touch slop with a visible runway", strokePx > 2f * config.scaledTouchSlop)
                }

                val initialDevice = 7
                val main = Handler(Looper.getMainLooper())
                // Both strokes use the same sampled path. Only the first is sent as a batch,
                // since there is no settling deadline before its DOWN.
                class Stroke(private val direction: Int, private val device: Int, val downTime: Long) :
                    java.io.Closeable {
                    private val tracker = VelocityTracker.obtain()
                    private val pointer = arrayOf(MotionEvent.PointerProperties().apply {
                        id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER
                    })
                    private val coordinates = arrayOf(MotionEvent.PointerCoords().apply {
                        x = view.width / 2f; pressure = 1f; size = 1f
                    })
                    fun eventTime(sample: Int) = downTime + sample * stepMs
                    fun send(sample: Int): Release? {
                        val action = when (sample) {
                            0 -> MotionEvent.ACTION_DOWN
                            steps + 1 -> MotionEvent.ACTION_UP
                            else -> MotionEvent.ACTION_MOVE
                        }
                        coordinates[0].y = view.height / 2f + direction * sample.coerceAtMost(steps) * strokePx / steps
                        val time = eventTime(sample)
                        assertTrue("Touch timestamps must not be in the future", time <= SystemClock.uptimeMillis())
                        val event = MotionEvent.obtain(downTime, time, action, 1, pointer, coordinates,
                            0, 0, 1f, 1f, device, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                        val release = try {
                            assertEquals(device, event.deviceId)
                            tracker.addMovement(event)
                            val beforeUp = if (action == MotionEvent.ACTION_UP) {
                                tracker.computeCurrentVelocity(1000)
                                val velocity = tracker.yVelocity
                                assertTrue("Equal strokes must leave room below the cap: $velocity",
                                    direction * velocity > config.scaledMinimumFlingVelocity &&
                                        kotlin.math.abs(velocity) * 2 < config.scaledMaximumFlingVelocity)
                                Release(velocity, fixture.position.get().y, fixture.finishes.get(), time)
                            } else null
                            assertTrue(view.dispatchTouchEvent(event))
                            beforeUp
                        } finally { event.recycle() }
                        return release
                    }
                    override fun close() = tracker.recycle()
                }

                fun referenceDistance(speed: Float): Int = OverScroller(view.context).run {
                    fling(0, 0, 0, speed.roundToInt(), 0, 0, 0, Int.MAX_VALUE)
                    finalY
                }

                fun requireDiscriminatingCatch(label: String, first: Release, traveled: Double) {
                    // Bound the residual from observed travel on an unclamped, monotonic first coast.
                    // This uses the shared physics only as a fixture admission check.
                    val decay = SplineBasedFloatDecayAnimationSpec(Density(view.context))
                    val midpoint = decay.getDurationNanos(0f, first.velocity) / 2
                    val cutoff = kotlin.math.abs(decay.getValueFromNanos(midpoint, 0f, first.velocity))
                    val lowerSpeed = kotlin.math.abs(decay.getVelocityFromNanos(midpoint, 0f, first.velocity))
                    val speed = kotlin.math.abs(first.velocity)
                    assertTrue("$label: second DOWN must catch the first half of an advancing coast: $traveled / $cutoff " +
                        "at ${SystemClock.uptimeMillis() - first.upTime} ms after release",
                        traveled + .5 < cutoff)
                    val standalone = referenceDistance(speed)
                    assertTrue("A residual must make erroneous carry distinguishable in either direction: $lowerSpeed",
                        referenceDistance(speed + lowerSpeed) - standalone > 4 &&
                            standalone - referenceDistance((speed - lowerSpeed).coerceAtLeast(0f)) > 4)
                }

                fun trial(label: String, afterSettlement: Boolean, direction: Int,
                    device: Int = initialDevice, rebind: Boolean = false): Travel {
                    lateinit var first: Release
                    val result = AtomicReference<Result<Release>?>()
                    val cancelled = AtomicBoolean()
                    var stroke: Stroke? = null
                    val deliver = object : Runnable {
                        private var sample = 0

                        override fun run() {
                            if (cancelled.get()) return
                            try {
                                assertTrue("$label keeps the mounted worksheet", view.isAttachedToWindow && view.isShown)
                                if (sample == 0) {
                                    val traveled = (fixture.position.get().y - first.y) * scale
                                    val settled = fixture.finishes.get() > first.settlements
                                    if (!afterSettlement) assertFalse("$label missed the live first coast", settled)
                                    if (traveled <= 4.0 || settled != afterSettlement) {
                                        view.postOnAnimation(this)
                                        return
                                    }
                                    if (!afterSettlement) requireDiscriminatingCatch(label, first, traveled)
                                    val downTime = SystemClock.uptimeMillis()
                                    assertTrue("$label sends the second DOWN after the first UP", downTime > first.upTime)
                                    stroke = Stroke(direction, device, downTime)
                                }

                                var rebound = false
                                if (sample == 0 && rebind) fixture.onSettled = {
                                    fixture.onSettled = {}
                                    val redirected = view.currentPosition.let { it.copy(y = it.y + 180.0) }
                                    fixture.position.set(redirected)
                                    fixture.bind()
                                    assertEquals("The takeover callback installed a different pose", redirected, view.currentPosition)
                                    rebound = true
                                }
                                val current = requireNotNull(stroke)
                                val release = try { current.send(sample) } finally { fixture.onSettled = {} }
                                if (sample == 0 && rebind) assertTrue("DOWN must invoke the settlement rebind", rebound)
                                if (release != null) {
                                    result.set(Result.success(release))
                                } else {
                                    sample++
                                    assertTrue(main.postAtTime(this, current.eventTime(sample)))
                                }
                            } catch (failure: Throwable) {
                                result.set(Result.failure(failure))
                            }
                        }
                    }
                    val release = try {
                        scenario.onActivity {
                            it.verifyTestDisplay()
                            fixture.position.set(anchor)
                            fixture.bind()
                            val upTime = SystemClock.uptimeMillis()
                            first = Stroke(-1, initialDevice, upTime - strokeDuration).use { initial ->
                                for (sample in 0..steps) initial.send(sample)
                                requireNotNull(initial.send(steps + 1))
                            }
                            assertTrue("The first stroke must drag forward", first.y > anchor.y)
                            // Observe a published moving pose and send DOWN on the same main
                            // turn. MOVE and UP then use future dispatch slots, rather than
                            // backdating DOWN by a full stroke and delaying the catch.
                            view.postOnAnimation(deliver)
                        }
                        await { result.get() != null }
                        requireNotNull(result.get()).getOrThrow()
                    } finally {
                        cancelled.set(true)
                        scenario.onActivity {
                            view.removeCallbacks(deliver)
                            main.removeCallbacks(deliver)
                            stroke?.close()
                            fixture.onSettled = {}
                        }
                    }
                    assertEquals("Both strokes must have the same measured speed",
                        kotlin.math.abs(first.velocity), kotlin.math.abs(release.velocity), .5f)
                    await { fixture.finishes.get() > release.settlements }
                    assertEquals("The second release settles once", release.settlements + 1, fixture.finishes.get())
                    val end = fixture.position.get()
                    assertEquals(anchor.x, end.x, .001)
                    assertEquals(anchor.zoom, end.zoom, 0f)
                    return Travel(kotlin.math.abs(release.velocity), -direction * (end.y - release.y) * scale)
                }

                val settled = trial("A settled restart", afterSettlement = true, direction = -1)
                val reverse = trial("A reversal", afterSettlement = false, direction = 1)
                val crossDevice = trial("A different device", afterSettlement = false, direction = -1, device = initialDevice + 1)
                val rebound = trial("A synchronous pose rebind", afterSettlement = false, direction = -1, rebind = true)
                val repeated = trial("A live same-direction restart", afterSettlement = false, direction = -1)
                assertEquals("A settled restart has standalone coast distance",
                    referenceDistance(settled.speed).toDouble(), settled.pixels, 2.0)
                for ((label, isolated) in listOf("A reversal" to reverse, "A different device" to crossDevice,
                    "A synchronous pose rebind" to rebound)) {
                    assertEquals(settled.speed, isolated.speed, .5f)
                    assertEquals("$label keeps standalone coast distance", settled.pixels, isolated.pixels, 2.0)
                }
                assertEquals(settled.speed, repeated.speed, .5f)
                assertTrue("A live same-direction catch must extend only the coast after the second UP: $repeated vs $settled",
                    repeated.pixels > settled.pixels + 4.0)
            } finally { scenario.onActivity { fixture.view.release() } }
        }
    }

    @Test fun resizingBackRestoresTheSheetAnchorUntilTheNextRealGesture() {
        val sheet = SheetInfo(0, "Resize", 100, 100, 100, 100, 10000.0, 10000.0, showHeadings = false)
        launchReaderTestActivity().use { scenario ->
            lateinit var fixture: Fixture
            var ownedView: NativeWorksheetView? = null
            AutoCloseable { scenario.onActivity { ownedView?.release() } }.use {
                scenario.onActivity { activity ->
                    val view = NativeWorksheetView(activity).also { ownedView = it }
                    fixture = Fixture(view, SheetGeometry(sheet))
                    activity.setContentView(FrameLayout(activity).apply { addView(fixture.view, FrameLayout.LayoutParams(360, 220)) })
                    fixture.bind()
                }
                await { fixture.viewport.get().first.width > 0 && fixture.request.get() != null }
                val narrow = fixture.viewport.get()
                val anchor = SheetPosition(0, sheet.width - narrow.first.width.toDouble() / narrow.second,
                    sheet.height - narrow.first.height.toDouble() / narrow.second)
                scenario.onActivity { fixture.position.set(anchor); fixture.saved.set(anchor); fixture.bind() }
                await { fixture.request.get() == worksheetRequest(anchor, narrow.first.width.toDouble(),
                    narrow.first.height.toDouble(), narrow.second.toDouble()) }
                val originalRequest = requireNotNull(fixture.request.get())
                scenario.onActivity { fixture.resize(720, 220) }
                await { fixture.viewport.get().first.width > narrow.first.width && fixture.request.get() != originalRequest }
                scenario.onActivity {
                    assertEquals("Relayout must not publish a transient clamp", anchor, fixture.position.get())
                    fixture.active = false; fixture.bind()
                }
                assertEquals(anchor, fixture.saved.get())
                scenario.onActivity { fixture.active = true; fixture.bind(); fixture.resize(360, 220) }
                await { fixture.viewport.get().first == narrow.first && fixture.request.get() == originalRequest }
                assertEquals(anchor, fixture.position.get())

                scenario.onActivity { fixture.resize(720, 220) }
                await { fixture.viewport.get().first.width > narrow.first.width && fixture.request.get() != originalRequest }
                val expanded = fixture.viewport.get()
                scenario.onActivity {
                    assertTrue(fixture.view.requestFocus())
                    assertTrue(fixture.view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)))
                    fixture.view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_LEFT))
                }
                val expectedX = sheet.width - expanded.first.width.toDouble() / expanded.second - 64.0
                await { kotlin.math.abs(fixture.saved.get().x - expectedX) < .01 }
                val moved = fixture.saved.get()
                scenario.onActivity { fixture.identity++; fixture.position.set(moved); fixture.bind(); fixture.resize(360, 220) }
                await { fixture.viewport.get().first == narrow.first && fixture.request.get() == worksheetRequest(moved,
                    narrow.first.width.toDouble(), narrow.first.height.toDouble(), narrow.second.toDouble()) }
                assertEquals("A fresh owner restores the genuine gesture", moved, fixture.position.get())
                scenario.onActivity {
                    fixture.geometry = SheetGeometry(sheet.copy(rowCount = 1, columnCount = 1,
                        usedRows = 1, usedColumns = 1, width = 120.0, height = 28.0))
                    fixture.bind()
                }
                await { fixture.saved.get() == moved.copy(x = 120.0, y = 28.0) }
                assertEquals("Real document bounds normalize invalid coordinates", fixture.saved.get(), fixture.position.get())

                scenario.onActivity {
                    val viewportWidth = narrow.first.width / worksheetScale(1f, narrow.second.toDouble())
                    fixture.geometry = SheetGeometry(sheet)
                    fixture.position.set(SheetPosition(sheet.index, x = viewportWidth + 128.0))
                    fixture.bind()
                    var expectedX: Double? = null
                    fixture.onPosition = { published ->
                        fixture.onPosition = null
                        // Keep the published pose valid as a document anchor but outside the new camera bounds.
                        val smaller = sheet.copy(width = published.x + viewportWidth / 2.0)
                        fixture.geometry = SheetGeometry(smaller)
                        fixture.bind()
                        expectedX = smaller.width - viewportWidth
                    }
                    val view = fixture.view
                    assertTrue(view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
                    view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT))
                    val clampedX = requireNotNull(expectedX)
                    assertTrue("The rebind must preserve the published document anchor", fixture.position.get().x > clampedX)
                    assertEquals("The synchronous geometry rebind must reclamp the display pose", clampedX,
                        view.currentPosition.x, 0.0)
                    assertEquals("Visible raster demand must use the rebound camera bounds", clampedX,
                        requireNotNull(fixture.visibleRequest).x, 0.0)
                }
            }
        }
    }

    @Test fun panCoastsAndCancellationOrSheetReplacementCannotMoveTheNewOwner() {
        val sheets = (0..1).map { SheetInfo(it, "Motion ${it + 1}", 1000, 1000, 1000, 1000,
            100000.0, 100000.0, showHeadings = false) }
        launchReaderTestActivity().use { scenario ->
            lateinit var fixture: Fixture
            val stopping = AtomicBoolean()
            val stopSettlement = AtomicReference<Triple<SheetPosition, Lifecycle.State, Boolean>>()
            lateinit var observer: LifecycleEventObserver
            scenario.onActivity { activity ->
                fixture = Fixture(NativeWorksheetView(activity), SheetGeometry(sheets[0]))
                fixture.position.set(SheetPosition(0, 1000.0, 1000.0))
                fixture.onSettled = {
                    if (stopping.get()) stopSettlement.compareAndSet(null,
                        Triple(fixture.position.get(), activity.lifecycle.currentState, activity.window.decorView.hasWindowFocus()))
                }
                observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_STOP) { fixture.active = false; fixture.bind() }
                    if (event == Lifecycle.Event.ON_START) { fixture.active = true; fixture.bind() }
                }
                activity.lifecycle.addObserver(observer)
                activity.setContentView(fixture.view)
                fixture.bind()
            }
            await { fixture.view.isShown && fixture.view.width > 0 }
            drag(scenario, fixture.view)
            val atRelease = fixture.position.get()
            await { fixture.position.get().x > atRelease.x + 8.0 && fixture.position.get().y > atRelease.y + 8.0 }
            scenario.onActivity {
                fixture.active = false; fixture.bind()
                assertFalse("Inactive worksheet exposes no zoom action", hasAction(fixture.view, "Zoom in"))
            }
            val covered = fixture.position.get()
            SystemClock.sleep(250)
            assertEquals("A cover cancels both fling axes", covered, fixture.position.get())
            scenario.onActivity {
                fixture.active = true; fixture.bind()
                assertTrue("Resumed worksheet exposes zoom", hasAction(fixture.view, "Zoom in"))
            }

            val beforeStop = fixture.finishes.get()
            drag(scenario, fixture.view)
            val release = fixture.position.get()
            await { fixture.position.get().y > release.y + 8.0 }
            scenario.onActivity { activity ->
                assertEquals("Coast must still be running", beforeStop, fixture.finishes.get())
                assertTrue("Coast owner must still have window focus", activity.window.decorView.hasWindowFocus())
                stopping.set(true)
            }
            try { moveLifecycle(scenario, Lifecycle.State.CREATED) } finally { stopping.set(false) }
            val settlement = requireNotNull(stopSettlement.get()) { "Coast was not cancelled during stop" }
            assertTrue("Stop settlement requires lost focus or a paused owner", !settlement.third || settlement.second != Lifecycle.State.RESUMED)
            assertEquals("Stop settles the coast exactly once", beforeStop + 1, fixture.finishes.get())
            val stopped = settlement.first
            assertEquals(stopped, fixture.position.get())
            SystemClock.sleep(250)
            assertEquals("Stopped owner must not move", stopped, fixture.position.get())
            moveLifecycle(scenario, Lifecycle.State.RESUMED)
            SystemClock.sleep(250)
            assertEquals("Resuming must not restart momentum", stopped, fixture.position.get())
            val beforeCancel = fixture.finishes.get()
            drag(scenario, fixture.view, cancel = true)
            await { fixture.finishes.get() > beforeCancel }
            val cancelled = fixture.position.get()
            assertNotEquals("Fresh gesture works after resume", stopped, cancelled)
            SystemClock.sleep(250)
            assertEquals("ACTION_CANCEL must not start inertia", cancelled, fixture.position.get())
            pinchThenPan(scenario, fixture.view)
            val beforeReplacement = fixture.position.get()
            await { fixture.position.get().y > beforeReplacement.y + 8.0 }
            scenario.onActivity {
                fixture.position.set(SheetPosition(1)); fixture.geometry = SheetGeometry(sheets[1]); fixture.identity++; fixture.bind()
            }
            SystemClock.sleep(250)
            assertEquals("Previous sheet fling must not move replacement", SheetPosition(1), fixture.position.get())
            scenario.onActivity { activity -> activity.lifecycle.removeObserver(observer); fixture.view.release() }
        }
    }

    @Test fun asymmetricThreePointerSpanAndNonLastLiftPreservePanContinuity() {
        val sheet = SheetInfo(0, "Pointer handoff", 1000, 1000, 1000, 1000,
            100000.0, 100000.0, showHeadings = false)
        launchReaderTestActivity().use { scenario ->
            lateinit var fixture: Fixture
            scenario.onActivity { activity ->
                fixture = Fixture(NativeWorksheetView(activity), SheetGeometry(sheet))
                fixture.position.set(SheetPosition(0, 5000.0, 5000.0))
                activity.setContentView(fixture.view)
                fixture.bind()
            }
            try {
                await {
                    var ready = false
                    scenario.onActivity {
                        ready = fixture.view.isAttachedToWindow && fixture.view.width > 200 && fixture.view.height > 200
                    }
                    ready
                }
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    val view = fixture.view
                    val unit = minOf(view.width, view.height) / 6f
                    val cx = view.width * .4f; val cy = view.height * .4f
                    assertTrue(unit / 3f > ViewConfiguration.get(view.context).scaledTouchSlop)
                    data class Pointer(val id: Int, val x: Float, val y: Float)
                    var points = listOf(Pointer(7, cx - unit, cy - unit))
                    val down = SystemClock.uptimeMillis()
                    var time = down
                    var owned = false
                    fun send(action: Int) {
                        val properties = points.map { point -> MotionEvent.PointerProperties().apply {
                            id = point.id; toolType = MotionEvent.TOOL_TYPE_FINGER
                        } }.toTypedArray()
                        val coords = points.map { point -> MotionEvent.PointerCoords().apply {
                            x = point.x; y = point.y; pressure = 1f; size = 1f
                        } }.toTypedArray()
                        val event = MotionEvent.obtain(down, time++, action, points.size, properties, coords,
                            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                        try { assertTrue(view.dispatchTouchEvent(event)) } finally { event.recycle() }
                    }
                    fun assertPose(x: Double, y: Double, zoom: Double) {
                        val actual = fixture.position.get()
                        assertEquals(x, actual.x, .001)
                        assertEquals(y, actual.y, .001)
                        assertEquals(zoom, actual.zoom.toDouble(), .00001)
                    }
                    try {
                        owned = true
                        send(MotionEvent.ACTION_DOWN)
                        points = points + Pointer(19, cx + unit, cy - unit)
                        send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT))
                        points = points + Pointer(31, cx, cy + 2f * unit)
                        send(MotionEvent.ACTION_POINTER_DOWN or (2 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT))
                        val start = fixture.position.get()
                        val initialRasterScale = requireNotNull(fixture.visibleRequest).scale
                        // Move only the third pointer. Mean radial distance differs from
                        // a bounding-box span or a distance between just two pointers.
                        points = points.take(2) + Pointer(31, cx + unit, cy + 3f * unit)
                        send(MotionEvent.ACTION_MOVE)
                        val factor = (kotlin.math.sqrt(32.0) + kotlin.math.sqrt(20.0) + kotlin.math.sqrt(68.0)) /
                            (3.0 * (2.0 * kotlin.math.sqrt(2.0) + 2.0))
                        val density = view.resources.displayMetrics.density.toDouble()
                        assertPose(start.x + cx / density - (cx + unit / 3.0) / (density * factor),
                            start.y + cy / density - (cy + unit / 3.0) / (density * factor), factor)
                        val zoomedScale = worksheetScale(fixture.position.get().zoom, density)
                        assertEquals("The same paint size must use the new raster scale", initialRasterScale *
                            (zoomedScale / worksheetScale(start.zoom, density)), requireNotNull(fixture.visibleRequest).scale, 1e-12)

                        val beforeLift = fixture.position.get()
                        send(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT))
                        points = listOf(points[0], points[2])
                        send(MotionEvent.ACTION_MOVE)
                        assertPose(beforeLift.x, beforeLift.y, beforeLift.zoom.toDouble())
                        send(MotionEvent.ACTION_POINTER_UP) // index0; id31 survives as index0
                        points = listOf(points[1])
                        send(MotionEvent.ACTION_MOVE)
                        val beforePan = fixture.position.get()
                        assertPose(beforeLift.x, beforeLift.y, beforeLift.zoom.toDouble())
                        val dx = -unit / 2f; val dy = unit / 4f
                        points = listOf(points.single().let { it.copy(x = it.x + dx, y = it.y + dy) })
                        send(MotionEvent.ACTION_MOVE)
                        val scale = beforePan.zoom * density
                        assertPose(beforePan.x - dx / scale, beforePan.y - dy / scale, beforePan.zoom.toDouble())
                    } finally {
                        if (owned) send(MotionEvent.ACTION_CANCEL) // no fling in this oracle
                    }
                }
            } finally { scenario.onActivity { fixture.view.release() } }
        }
    }

    private class Fixture(val view: NativeWorksheetView, var geometry: SheetGeometry) {
        val position = AtomicReference(SheetPosition(geometry.sheet.index))
        val saved = AtomicReference(position.get())
        val viewport = AtomicReference(WorksheetPixelSize.Zero to 1f)
        val request = AtomicReference<SheetViewport?>()
        val finishes = AtomicInteger()
        var active = true
        var identity = 1L
        var onSettled: () -> Unit = {}
        var onPosition: ((SheetPosition) -> Unit)? = null
        var visibleRequest: SheetViewport? = null
        private val style = NativeWorksheetView.Style(Color.WHITE, Color.WHITE, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
        private val callbacks = NativeWorksheetView.Actions(
            allowed = { active }, position = { position.set(it); onPosition?.invoke(it) },
            request = { request, visible, _, _ -> this.request.set(request); visibleRequest = visible; null },
            viewport = { size, density -> viewport.set(size.pixelSize() to density) }, settled = {
                saved.set(position.get()); finishes.incrementAndGet(); onSettled()
            }, direction = {}, tap = {}, reveal = { true }, select = { _, _, _ -> }, selection = { null },
            selectionAnchor = { null }, selectionFocus = { null }, textOpen = { false }, copy = { false },
            focus = {}, layout = { _, _ -> })
        fun bind() = view.bind(identity, geometry, position.get(), null, null, null, null,
            active, false, null, false, style, callbacks)
        fun resize(width: Int, height: Int) { view.layoutParams = view.layoutParams.apply { this.width = width; this.height = height } }
    }

    private fun drag(scenario: ActivityScenario<ReaderTestActivity>, view: View, cancel: Boolean = false) {
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, fraction: Float) = scenario.onActivity {
            it.verifyTestDisplay()
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                view.width * fraction, view.height * fraction, 0)
            try { assertTrue(view.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, .7f)
        repeat(12) { index -> SystemClock.sleep(20); send(MotionEvent.ACTION_MOVE, .7f - .35f * (index + 1f) / 12f) }
        send(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, .35f)
    }
    private fun pinchThenPan(scenario: ActivityScenario<ReaderTestActivity>, view: View) {
        val down = SystemClock.uptimeMillis()
        val properties = Array(2) { index -> MotionEvent.PointerProperties().apply {
            id = index; toolType = MotionEvent.TOOL_TYPE_FINGER
        } }
        var progress = 0f
        var pan = 0f
        var pressed = 0
        fun send(action: Int, count: Int) = scenario.onActivity {
            it.verifyTestDisplay()
            val coordinates = Array(2) { index -> MotionEvent.PointerCoords().apply {
                val distance = view.width * (.08f + .16f * progress)
                x = view.width / 2f + (if (index == 0) -distance else distance) - view.width * .15f * pan
                y = view.height / 2f - view.height * .15f * pan
                pressure = 1f; size = 1f
            } }
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, count, properties, coordinates,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            try { assertTrue(view.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        try {
            pressed = 1; send(MotionEvent.ACTION_DOWN, 1)
            pressed = 2; send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2)
            repeat(18) { index -> SystemClock.sleep(16); progress = (index + 1f) / 18f; send(MotionEvent.ACTION_MOVE, 2) }
            send(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2); pressed = 1
            repeat(8) { index -> SystemClock.sleep(16); pan = (index + 1f) / 8f; send(MotionEvent.ACTION_MOVE, 1) }
            send(MotionEvent.ACTION_UP, 1); pressed = 0
        } finally { if (pressed > 0) send(MotionEvent.ACTION_CANCEL, pressed) }
    }
    private fun moveLifecycle(scenario: ActivityScenario<ReaderTestActivity>, state: Lifecycle.State) {
        if (ReaderFixtureActivityScope.requestedDisplay() == null && OwnedReaderObserver.isOwnedInvocation()) {
            scenario.onActivity { activity ->
                OwnedReaderObserver.moveRetainedOwnerLifecycle(activity, state)
                assertEquals(state, activity.lifecycle.currentState)
            }
        } else scenario.moveToState(state)
    }
    private fun hasAction(view: View, label: String): Boolean =
        view.createAccessibilityNodeInfo().actionList.any { it.label?.toString() == label }
    private fun await(ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 8000
        while (SystemClock.uptimeMillis() < deadline) { if (ready()) return; SystemClock.sleep(30) }
        fail("Worksheet did not reach the expected state")
    }
}
