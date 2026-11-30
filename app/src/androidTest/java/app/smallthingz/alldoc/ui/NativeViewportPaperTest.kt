package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.BitmapTheme
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeViewportPaperTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private class Fixture(activity: ReaderTestActivity, initial: ViewportState, horizontal: Boolean = false,
        paper: Int = Color.WHITE, chrome: Int = Color.WHITE) {
        val changes = AtomicInteger()
        val positions = AtomicInteger()
        val finishes = AtomicInteger()
        var pose = initial
        var snapshot = NativeReaderPagesState(identity = 1L, count = 1, page = 0, fraction = .23f,
            viewport = initial, positionRevision = 0L, images = emptyMap(), aspects = emptyMap(),
            details = emptyMap(), text = emptyMap(), failedPages = emptySet(), searchHighlight = null,
            horizontal = horizontal, active = true, accessiblePageText = false, retainInactiveRegions = false,
            paper = paper, leadingInset = 0, trailingInset = 0, selectionInsets = ReaderSelectionToolbarInsets())
        val pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
            allowed = { true }, visiblePages = { _, _ -> }, position = { _, _, _ -> positions.incrementAndGet() },
            viewport = { _, value -> pose = value; changes.incrementAndGet(); pagesBind(value) },
            gestureEnd = { finishes.incrementAndGet() }, zoomAnimation = { _, _ -> }, currentPage = { _, _ -> },
            navigationSettled = {}, scrollDirection = { _, _ -> }, tap = {}, revealControls = { false },
            retryPage = { _, _ -> }, readText = null, requestPageText = { _, _ -> }, selectPageText = null,
            visibleRegions = { _, _ -> }))
        val root = FrameLayout(activity).apply {
            setBackgroundColor(chrome)
            if (android.os.Build.VERSION.SDK_INT >= 29) isForceDarkAllowed = false
        }
        fun mount(widthDp: Int, heightDp: Int) {
            val density = root.resources.displayMetrics.density
            root.addView(pages, FrameLayout.LayoutParams((widthDp * density + .5f).toInt(), (heightDp * density + .5f).toInt()))
            pages.bind(snapshot)
        }
        private fun pagesBind(value: ViewportState) {
            snapshot = snapshot.copy(viewport = value)
            pages.post { pages.bind(snapshot) }
        }
        fun image(bitmap: Bitmap?, crop: RectF? = null) {
            val rendered = bitmap?.let { ReaderPageImage(it, crop) }
            val aspect = bitmap?.let { it.height.toFloat() / it.width * (crop?.height() ?: 1f) / (crop?.width() ?: 1f) }
            snapshot = snapshot.copy(images = rendered?.let { mapOf(0 to it) }.orEmpty(),
                aspects = aspect?.let { mapOf(0 to it) }.orEmpty())
            pages.bind(snapshot)
        }
        fun dispose() = pages.dispose()
    }

    @Test fun initialLayoutResizeAndRenderReplacementNeverOverwriteRestoredPose() {
        val initial = ViewportState(zoom = 2f, centerX = .8f, centerY = .7f, rotation = 1)
        val first = Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888)
        val second = Bitmap.createBitmap(240, 160, Bitmap.Config.ARGB_8888)
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var fixture: Fixture
                scenario.onActivity { activity ->
                    fixture = Fixture(activity, initial)
                    fixture.mount(180, 260)
                    activity.setContentView(fixture.root)
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity { fixture.image(first) }
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    val density = it.resources.displayMetrics.density
                    fixture.pages.layoutParams = fixture.pages.layoutParams.apply {
                        width = (260 * density + .5f).toInt(); height = (180 * density + .5f).toInt()
                    }
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity { fixture.image(second) }
                instrumentation.waitForIdleSync()
                scenario.onActivity { fixture.image(second, RectF(.1f, .2f, .9f, .8f)) }
                instrumentation.waitForIdleSync()
                scenario.onActivity { fixture.image(second) }
                instrumentation.waitForIdleSync()
                assertEquals(0, fixture.changes.get())
                assertEquals("Relayout must not rewrite the saved page fraction", 0, fixture.positions.get())
                assertEquals(0, fixture.finishes.get())
                scenario.onActivity { fixture.dispose() }
            }
        } finally { first.recycle(); second.recycle() }
    }

    @Test fun transparentArtUsesDocumentPaperOverOppositeThemeWithoutPaintingLetterboxes() {
        val pixels = IntArray(120 * 80) { index -> if (index % 120 in 45..74 && index / 120 in 25..54) Color.BLACK else 0 }
        val source = Bitmap.createBitmap(pixels, 120, 80, Bitmap.Config.ARGB_8888)
        try {
            for (darkPaper in listOf(false, true)) {
                val settings = ThemeSettings(if (darkPaper) ReadingMode.ADAPTIVE else ReadingMode.ADAPTIVE_LIGHT, ImageTreatment.RECOLOR)
                val palette = DocumentColors.palette(settings)
                val image = BitmapTheme.apply(source, settings, CancellationSignal())
                try {
                    launchReaderTestActivity().use { scenario ->
                        lateinit var fixture: Fixture
                        var chrome = 0
                        scenario.onActivity { activity ->
                            chrome = NativeReaderTheme.palette(activity, if (darkPaper) AppTheme.LIGHT else AppTheme.DARK).surface
                            fixture = Fixture(activity, ViewportState(), true, palette.background, chrome)
                            fixture.mount(240, 240)
                            fixture.image(image)
                            activity.setContentView(fixture.root)
                        }
                        val deadline = SystemClock.uptimeMillis() + 8000
                        var correct = false
                        var samples = "No rendered viewport captured"
                        while (!correct && SystemClock.uptimeMillis() < deadline) {
                            val bounds = IntArray(4)
                            scenario.onActivity {
                                val location = IntArray(2)
                                fixture.pages.getLocationInWindow(location)
                                bounds[0] = location[0]; bounds[1] = location[1]
                                bounds[2] = location[0] + fixture.pages.width; bounds[3] = location[1] + fixture.pages.height
                            }
                            if (bounds[2] > bounds[0] && bounds[3] > bounds[1]) {
                                copyViewport(scenario, Rect(bounds[0], bounds[1], bounds[2], bounds[3]))?.let { rendered ->
                                    try {
                                        val paper = rendered.getPixel(rendered.width / 4, rendered.height / 2)
                                        val ink = rendered.getPixel(rendered.width / 2, rendered.height / 2)
                                        val letterbox = rendered.getPixel(rendered.width / 2, rendered.height / 16)
                                        val delta = listOf(0, 8, 16).maxOf { shift -> kotlin.math.abs((letterbox ushr shift and 255) - (chrome ushr shift and 255)) }
                                        correct = paper == palette.background && ink == palette.foreground && delta <= 22
                                        samples = "paper=$paper/${palette.background}, ink=$ink/${palette.foreground}, chrome=$letterbox/$chrome"
                                    } finally { rendered.recycle() }
                                }
                            }
                            if (!correct) SystemClock.sleep(30)
                        }
                        assertTrue("$settings must show ink on document paper and leave letterbox chrome unchanged: $samples", correct)
                        scenario.onActivity { fixture.dispose() }
                    }
                } finally { image.recycle() }
            }
            val remaining = IntArray(pixels.size)
            source.getPixels(remaining, 0, 120, 0, 0, 120, 80)
            assertArrayEquals("Viewport compositing must not alter image pixels", pixels, remaining)
        } finally { source.recycle() }
    }

    @Test fun draggingUpdatesDocumentAnchorAndFlushesOnceAtGestureEnd() {
        val bitmap = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var fixture: Fixture
                lateinit var target: ReaderTestActivity
                var task = 0
                var x = 0f
                var y = 0f
                scenario.onActivity { activity ->
                    fixture = Fixture(activity, ViewportState(zoom = 3f))
                    fixture.mount(240, 240)
                    fixture.image(bitmap)
                    activity.setContentView(fixture.root)
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    target = activity; task = activity.taskId
                    val point = IntArray(2); fixture.pages.getLocationInWindow(point)
                    x = point[0] + fixture.pages.width / 2f; y = point[1] + fixture.pages.height / 2f
                }
                val down = SystemClock.uptimeMillis()
                fun send(action: Int, atX: Float) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, atX, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                    try { instrumentation.runOnMainSync {
                        target.verifyTestDisplay()
                        check(!target.isFinishing && !target.isDestroyed && target.taskId == task && target.window.decorView.isShown)
                        assertTrue("Owned reader rejected touch", target.dispatchTouchEvent(event))
                    } } finally { event.recycle() }
                }
                send(MotionEvent.ACTION_DOWN, x)
                repeat(8) { step -> SystemClock.sleep(16); send(MotionEvent.ACTION_MOVE, x + (step + 1) * 10f) }
                send(MotionEvent.ACTION_UP, x + 80f)
                instrumentation.waitForIdleSync()
                val deadline = SystemClock.uptimeMillis() + 3000
                while (fixture.finishes.get() == 0 && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(16)
                assertTrue("A real drag must change the normalized content anchor", fixture.changes.get() > 0)
                assertTrue(fixture.pose.centerX < .5f)
                assertEquals(.5f, fixture.pose.centerY, .0001f)
                assertEquals(1, fixture.finishes.get())
                scenario.onActivity { fixture.dispose() }
            }
        } finally { bitmap.recycle() }
    }

    private fun copyViewport(scenario: ActivityScenario<ReaderTestActivity>, bounds: Rect): Bitmap? {
        val bitmap = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
        val latch = CountDownLatch(1)
        val result = AtomicInteger(PixelCopy.ERROR_UNKNOWN)
        try {
            scenario.onActivity { activity ->
                activity.verifyTestDisplay()
                PixelCopy.request(activity.window, bounds, bitmap, { result.set(it); latch.countDown() }, Handler(Looper.getMainLooper()))
            }
            assertTrue("Viewport capture timed out", latch.await(5, TimeUnit.SECONDS))
            if (result.get() == PixelCopy.ERROR_SOURCE_NO_DATA) { bitmap.recycle(); return null }
            assertEquals("Viewport capture failed", PixelCopy.SUCCESS, result.get())
            return bitmap
        } catch (failure: Throwable) { bitmap.recycle(); throw failure }
    }
}
