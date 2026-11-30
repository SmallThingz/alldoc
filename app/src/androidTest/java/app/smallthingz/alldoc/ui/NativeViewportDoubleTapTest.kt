package app.smallthingz.alldoc.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.PixelCopy
import android.widget.FrameLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.ViewportState
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeViewportDoubleTapTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun doubleTapKeepsLaterPagePixelsAtTheFocusWithLargeEdgePadding() = checkDoubleTapFocus(false)
    @Test fun doubleTapKeepsLaterPagePixelsWhenDetailGeometryRefreshes() = checkDoubleTapFocus(true)
    @Test fun coveringDuringZoomSavesTheMeasuredAnchorBeforeReactivation() = checkDoubleTapFocus(false, true)

    private fun checkDoubleTapFocus(refreshAspects: Boolean, coverDuringZoom: Boolean = false) {
        val bitmap = Bitmap.createBitmap(240, 360, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            setPixels(IntArray(240 * 4) { Color.MAGENTA }, 0, 240, 0, 38, 240, 4)
        }
        val images = (0..5).associateWith { ReaderPageImage(bitmap) }
        val refinements = AtomicInteger()
        val pose = AtomicReference(ViewportState())
        val covered = AtomicBoolean()
        val position = AtomicReference(1 to 218f / 368f)
        val saved = AtomicReference(position.get())
        val finishes = AtomicInteger()
        val current = AtomicInteger(-1)
        fun await(message: String, condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 5000
            while (!condition()) {
                check(SystemClock.uptimeMillis() < deadline) { "$message; zoom=${pose.get().zoom}, page=${current.get()}" }
                SystemClock.sleep(16)
            }
        }
        try { launchReaderTestActivity().use { scenario ->
            lateinit var pages: NativeReaderPages
            var active = true
            var aspects = (0..5).associateWith { 1.5f }
            var snapshot = NativeReaderPagesState(identity = 114L, count = 6, page = 1, fraction = 218f / 368f,
                viewport = pose.get(), positionRevision = 0L, images = images, aspects = aspects,
                details = emptyMap(), text = emptyMap(), failedPages = emptySet(), searchHighlight = null,
                horizontal = false, active = true, accessiblePageText = false, retainInactiveRegions = false,
                paper = Color.WHITE, leadingInset = 80, trailingInset = 80, selectionInsets = ReaderSelectionToolbarInsets())
            fun rebind() {
                pages.post {
                    snapshot = snapshot.copy(viewport = pose.get(), active = active, aspects = aspects)
                    pages.bind(snapshot)
                }
            }
            scenario.onActivity { activity ->
                val configuration = Configuration(activity.resources.configuration).apply { densityDpi = 160 }
                val context = activity.createConfigurationContext(configuration)
                pages = NativeReaderPages(context, NativeReaderPagesCallbacks(
                    allowed = { active }, visiblePages = { _, _ -> },
                    position = { _, page, fraction -> position.set(page to fraction) },
                    viewport = { _, value ->
                        pose.set(value)
                        if (coverDuringZoom && value.zoom >= 1.5f && covered.compareAndSet(false, true)) {
                            active = false
                            rebind()
                        }
                    },
                    gestureEnd = { saved.set(position.get()); finishes.incrementAndGet() },
                    zoomAnimation = { _, moving ->
                        if (refreshAspects && !moving) {
                            aspects = aspects + (2 to if (aspects[2] == 1.5f) 1441f / 960f else 1.5f)
                            refinements.incrementAndGet()
                            rebind()
                        }
                    },
                    currentPage = { _, page -> current.set(page) }, navigationSettled = {}, scrollDirection = { _, _ -> },
                    tap = {}, revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                    requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> },
                ))
                pages.bind(snapshot)
                activity.setContentView(FrameLayout(activity).apply {
                    addView(pages, FrameLayout.LayoutParams(240, 540))
                })
            }
            await("Later-page fixture did not settle") {
                var placed = false
                scenario.onActivity {
                    val layout = pages.layoutManager as LinearLayoutManager
                    val previous = layout.findViewByPosition(1)
                    val page = layout.findViewByPosition(2)
                    placed = previous != null && page != null &&
                        kotlin.math.abs(page.top - 230f) < 1f && kotlin.math.abs(previous.bottom - 222f) < 1f
                }
                current.get() == 1 && placed
            }
            val area = Rect()
            scenario.onActivity {
                val layout = pages.layoutManager as LinearLayoutManager
                val previous = requireNotNull(layout.findViewByPosition(1))
                val page = requireNotNull(layout.findViewByPosition(2))
                assertEquals(240, pages.width); assertEquals(540, pages.height)
                assertEquals("The zoom target must be a later visible page", 230f, page.top.toFloat(), 1f)
                assertEquals(222f, previous.bottom.toFloat(), 1f)
                val location = IntArray(2); pages.getLocationInWindow(location)
                area.set(location[0], location[1], location[0] + pages.width, location[1] + pages.height)
            }
            val focusX = area.left + 120f
            val focusY = area.top + 270f
            fun doubleTap() {
                fun tap() {
                    val down = SystemClock.uptimeMillis()
                    for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                        scenario.onActivity { activity ->
                            activity.verifyTestDisplay()
                            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, focusX, focusY, 0)
                                .apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                            try { assertTrue("Owned reader rejected touch", activity.dispatchTouchEvent(event)) }
                            finally { event.recycle() }
                        }
                        if (action == MotionEvent.ACTION_DOWN) SystemClock.sleep(24)
                    }
                }
                tap(); SystemClock.sleep(80); tap()
            }
            fun stripe(phase: String, expectedThickness: Int): Float {
                instrumentation.waitForIdleSync()
                var latest: Bitmap? = null
                var rows = emptyList<Int>()
                try {
                    await("The $phase frame did not draw its expected zoomed stripe") {
                        copyViewport(scenario, area)?.let { image ->
                            latest?.recycle(); latest = image
                            rows = (0 until image.height).filter { y ->
                                val pixel = image.getPixel(image.width / 2, y)
                                Color.red(pixel) > 220 && Color.blue(pixel) > 220 && Color.green(pixel) < 128
                            }
                        }
                        rows.size in (expectedThickness - 1)..(expectedThickness + 1)
                    }
                    assertEquals("The stripe must be one contiguous band", rows.size, rows.last() - rows.first() + 1)
                    return (rows.first() + rows.last()) / 2f
                } finally {
                    try { latest?.let { image ->
                        val target = File(instrumentation.targetContext.cacheDir, "viewport-pixels/zoom-anchor-$phase.png")
                        check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs())
                        target.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    } } finally { latest?.recycle() }
                }
            }
            assertEquals("No detail refresh precedes the first zoom", 0, refinements.get())
            val prefix = if (coverDuringZoom) "covered-" else if (refreshAspects) "detail-" else ""
            val original = stripe("${prefix}initial", 4)
            assertEquals("The authored stripe must start under the fixed touch focus", 270f, original, 1f)
            if (coverDuringZoom) {
                val before = finishes.get()
                doubleTap()
                await("Covered zoom did not save after stopping") {
                    covered.get() && finishes.get() >= before + if (pose.get().zoom < 2f) 2 else 1
                }
                val stopped = pose.get()
                val width = (4f * stopped.zoom).roundToInt()
                assertEquals(original, stripe("${prefix}stopped", width), 2f)
                val savedPosition = saved.get()
                val extent = 360f * stopped.zoom
                val offset = (savedPosition.second * (extent + 8f)).roundToInt()
                val pageTop = 80f - offset + (2 - savedPosition.first) * (extent.roundToInt() + 8)
                assertEquals("The saved anchor must restore the drawn document point", original,
                    pageTop + 39.5f * stopped.zoom, 2f)
                scenario.onActivity { active = true; rebind() }
                instrumentation.waitForIdleSync()
                assertEquals(stopped, pose.get()); assertEquals(savedPosition, saved.get())
                assertEquals(original, stripe("${prefix}reactivated", width), 2f)
            } else repeat(2) { cycle ->
                for ((target, width) in listOf(2f to 8, 1f to 4)) {
                    val before = finishes.get()
                    doubleTap()
                    await("Double tap did not finish at $target") {
                        kotlin.math.abs(pose.get().zoom - target) < 0.00001f && finishes.get() > before
                    }
                    if (refreshAspects) assertEquals("Every zoom completion must publish its detail metadata",
                        cycle * 2 + if (target == 2f) 1 else 2, refinements.get())
                    val phase = "${prefix}cycle-${cycle + 1}-zoom-${target.toInt()}"
                    assertEquals("Visible content drifted at $phase; captures are in viewport-pixels", original, stripe(phase, width), 2f)
                }
            }
            scenario.onActivity { pages.dispose() }
        } } finally { bitmap.recycle() }
    }

    private fun copyViewport(scenario: ActivityScenario<ReaderTestActivity>, bounds: Rect): Bitmap? {
        val image = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
        val done = CountDownLatch(1)
        val result = AtomicInteger(PixelCopy.ERROR_UNKNOWN)
        try {
            scenario.onActivity { activity ->
                PixelCopy.request(activity.window, bounds, image, { status -> result.set(status); done.countDown() }, Handler(Looper.getMainLooper()))
            }
            assertTrue("Viewport capture timed out", done.await(5, TimeUnit.SECONDS))
            if (result.get() == PixelCopy.ERROR_SOURCE_NO_DATA) { image.recycle(); return null }
            assertEquals("Viewport capture failed", PixelCopy.SUCCESS, result.get())
            return image
        } catch (failure: Throwable) { image.recycle(); throw failure }
    }
}
