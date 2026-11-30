package app.smallthingz.alldoc.ui

import android.graphics.RectF
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.graphics.Rect
import android.view.PixelCopy
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.ViewportState
import org.junit.Assert.*
import org.junit.Test
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class NativePageGeometryTest {
    @Test fun appearanceDiagramDrawRetainsPixelsWithoutPublishingAReadyPage() {
        val bitmap = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888).apply {
            Canvas(this).drawRect(0f, 0f, 120f, 60f, Paint().apply { color = Color.RED })
        }
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                val callbacks = NativeReaderPagesCallbacks(
                    allowed = { true }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                    viewport = { _, _ -> }, gestureEnd = {}, zoomAnimation = { _, _ -> },
                    currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                    tap = {}, revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                    requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> },
                )
                val ready = NativeReaderPagesState(
                    identity = 1, count = 1, page = 0, fraction = 0f, viewport = ViewportState(), positionRevision = 0,
                    images = mapOf(0 to ReaderPageImage(bitmap)), aspects = mapOf(0 to 1f),
                    details = emptyMap(), text = emptyMap(), failedPages = emptySet(), searchHighlight = null,
                    horizontal = true, active = false, accessiblePageText = false, retainInactiveRegions = false,
                    paper = Color.GREEN, leadingInset = 0, trailingInset = 0, selectionInsets = ReaderSelectionToolbarInsets(),
                    standaloneDiagram = true,
                )
                val pending = ready.copy(images = emptyMap(), paper = Color.BLUE, appearanceDiagram = WeakReference(bitmap))
                try {
                    scenario.onActivity { activity ->
                        pages = NativeReaderPages(activity, callbacks)
                        activity.setContentView(pages)
                        pages.bind(ready)
                    }
                    awaitColor(scenario, pages, Color.RED, yOffset = -30)
                    awaitColor(scenario, pages, Color.GREEN, yOffset = 30)
                    scenario.onActivity { pages.bind(pending) }
                    awaitColor(scenario, pages, Color.RED, yOffset = -30, displayedPage = false)
                    awaitColor(scenario, pages, Color.GREEN, yOffset = 30, displayedPage = false)
                    scenario.onActivity {
                        assertNull(pages.pageGeometry(0))
                        assertNull(pages.displayedPagePose(0))
                        pages.bind(pending.copy(failedPages = setOf(0)))
                    }
                    awaitColor(scenario, pages, Color.BLUE, yOffset = -30, displayedPage = false)
                    scenario.onActivity { pages.bind(pending) }
                    awaitColor(scenario, pages, Color.BLUE, yOffset = -30, displayedPage = false)
                } finally { scenario.onActivity { pages.dispose() } }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun rasterResolutionDoesNotMoveCroppedQuarterTurnViewportAtHighZoom() {
        val crop = RectF(.1f, .15f, .85f, .9f)
        val pose = ViewportState(zoom = 12f, centerX = .4f, centerY = .6f, rotation = 1)
        val lowBitmap = Bitmap.createBitmap(317, 448, Bitmap.Config.RGB_565)
        val highBitmap = Bitmap.createBitmap(2879, 4071, Bitmap.Config.RGB_565)
        lowBitmap.eraseColor(Color.RED)
        highBitmap.eraseColor(Color.BLUE)
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                val callbacks = NativeReaderPagesCallbacks(
                    allowed = { true }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                    viewport = { _, _ -> }, gestureEnd = {}, zoomAnimation = { _, _ -> },
                    currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                    tap = {}, revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                    requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> },
                )
                fun state(bitmap: Bitmap) = NativeReaderPagesState(
                    identity = 1, count = 1, page = 0, fraction = 0f, viewport = pose, positionRevision = 0,
                    images = mapOf(0 to ReaderPageImage(bitmap, crop)), aspects = mapOf(0 to 1.4f),
                    details = emptyMap(), text = emptyMap(), failedPages = emptySet(), searchHighlight = null,
                    horizontal = false, active = true, accessiblePageText = false, retainInactiveRegions = false,
                    paper = Color.WHITE, leadingInset = 0, trailingInset = 0, selectionInsets = ReaderSelectionToolbarInsets(),
                )
                try {
                    scenario.onActivity { activity ->
                        pages = NativeReaderPages(activity, callbacks)
                        activity.setContentView(pages)
                        pages.bind(state(lowBitmap))
                    }
                    var low: NativePageGeometry? = null
                    val deadline = SystemClock.uptimeMillis() + 10_000
                    while (low == null) {
                        scenario.onActivity { low = pages.pageGeometry(0) }
                        assertTrue("Page did not lay out", SystemClock.uptimeMillis() < deadline)
                        if (low == null) SystemClock.sleep(25)
                    }
                    awaitColor(scenario, pages, Color.RED)
                    scenario.onActivity { pages.bind(state(highBitmap)) }
                    awaitColor(scenario, pages, Color.BLUE)
                    scenario.onActivity {
                        assertSame("The captured frame must contain the replacement raster", highBitmap,
                            pages.displayedPageBitmap(0))
                        val accepted = requireNotNull(pages.displayedPagePose(0))
                        assertEquals("The mounted reader must retain the requested deep zoom", 12f, accepted.zoom, 0f)
                        assertEquals("The mounted reader must retain the requested quarter turn", 1, accepted.rotation)
                        val before = requireNotNull(low)
                        val after = requireNotNull(pages.pageGeometry(0))
                        val a = before.itemAt(.42f, .63f * before.fullHeight)
                        val b = after.itemAt(.42f, .63f * after.fullHeight)
                        assertEquals(a.x, b.x, .001f); assertEquals(a.y, b.y, .001f)
                        for ((x, y) in listOf(0f to 0f, pages.width.toFloat() to pages.height.toFloat())) {
                            val first = before.sourceAt(x, y); val second = after.sourceAt(x, y)
                            assertEquals(first.x, second.x, .00001f)
                            assertEquals(first.y / before.fullHeight, second.y / after.fullHeight, .00001f)
                        }
                    }
                } finally { scenario.onActivity { pages.dispose() } }
            }
        } finally {
            lowBitmap.recycle()
            highBitmap.recycle()
        }
    }

    private fun awaitColor(scenario: ActivityScenario<ReaderTestActivity>, pages: NativeReaderPages, color: Int,
        yOffset: Int = 0, displayedPage: Boolean = true) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (true) {
            val result = AtomicInteger(-1)
            val done = CountDownLatch(1)
            val pixel = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            try {
                scenario.onActivity { activity ->
                    val at = IntArray(2)
                    pages.getLocationInWindow(at)
                    val x = at[0] + pages.width / 2
                    val y = at[1] + pages.height / 2 + yOffset
                    if (displayedPage || pages.displayedPageBitmap(0) == null) {
                        PixelCopy.request(activity.window, Rect(x, y, x + 1, y + 1), pixel,
                            { value -> result.set(value); done.countDown() }, Handler(Looper.getMainLooper()))
                    } else done.countDown()
                }
                assertTrue("PixelCopy timed out", done.await(2, TimeUnit.SECONDS))
                if (result.get() == PixelCopy.SUCCESS && pixel.getPixel(0, 0) == color) return
            } finally { pixel.recycle() }
            assertTrue("Rendered raster did not reach the screen", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }

    @Test fun sourceAndDisplayCoordinatesRoundTripAcrossRotations() {
        for (rotation in 0..3) {
            val geometry = NativePageGeometry(RectF(40f, 80f, 540f, 980f), 320f, 460f, 2.5f, rotation)
            for ((x, y) in listOf(40f to 80f, 220f to 470f, 540f to 980f)) {
                val display = geometry.itemAt(x, y)
                val source = geometry.sourceAt(display.x, display.y)
                assertEquals(x, source.x, .0001f)
                assertEquals(y, source.y, .0001f)
            }
        }
    }

    @Test fun zoomKeepsTheCrossAxisPointBeneathTheFinger() {
        val pose = ViewportState(zoom = 2f, centerX = .5f, centerY = .5f)
        val next = nativePagePan(pose, axis = 600f, focus = 400f, pan = 0f,
            previousZoom = 1f, horizontal = false, baseCross = 600f)
        val oldPoint = .5f + (400f - 300f) / 600f
        val newPoint = next.centerX + (400f - 300f) / 1200f
        assertEquals(oldPoint, newPoint, .0001f)
        assertEquals(pose, nativePagePan(pose, 0f, 100f, 0f, 1f, false, 600f))
    }
}
