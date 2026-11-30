package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.RectF
import android.graphics.PointF
import android.graphics.Rect
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import android.os.SystemClock
import android.text.StaticLayout
import android.text.TextPaint
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.TextBox
import app.smallthingz.alldoc.state.ViewportState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

private operator fun PointF.plus(other: PointF) = PointF(x + other.x, y + other.y)

/** Actual native text pixels and mounted cached handles; no clipboard or Office-engine claim. */
@RunWith(AndroidJUnit4::class)
class ReaderPageSelectionBidiTest {
    @Test fun explicitBidiOverridesPlaceCachedHandlesInNormal() = checkHandles(horizontal = false)
    @Test fun explicitBidiOverridesPlaceCachedHandlesInPresent() = checkHandles(horizontal = true)

    private fun checkHandles(horizontal: Boolean) {
        for ((word, control, rtl) in listOf(
            Triple("ABC", '\u202e', true), Triple("אבג", '\u202d', false),
        )) {
            val canonical = "$control$word\u202c"
            val paint = TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.BLACK
                textSize = 42f
            }
            val layout = StaticLayout.Builder.obtain(canonical, 0, canonical.length, paint, 320)
                .setIncludePad(false).build()
            assertEquals("Native layout must apply the explicit override", rtl, layout.isRtlCharAt(1))
            val path = Path()
            layout.getSelectionPath(1, 1 + word.length, path)
            val measured = RectF().also { path.computeBounds(it, true) }
            assertTrue(measured.width() > 0f && measured.height() > 0f)
            val box = TextBox(1, 1 + word.length,
                (40f + measured.left) / 400f, (200f + measured.top) / 400f,
                (40f + measured.right) / 400f, (200f + measured.bottom) / 400f)
            val source = PageText(canonical, listOf(box))
            val bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888).apply {
                eraseColor(android.graphics.Color.WHITE)
                Canvas(this).apply { save(); translate(40f, 200f); layout.draw(this); restore() }
            }
            try { launchReaderTestActivity().use { scenario ->
                var density = 1f
                lateinit var pages: NativeReaderPages
                scenario.onActivity { activity ->
                    density = activity.resources.displayMetrics.density
                    pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                        allowed = { it == 907L }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                        viewport = { _, _ -> }, gestureEnd = {}, zoomAnimation = { _, _ -> }, currentPage = { _, _ -> },
                        navigationSettled = {}, scrollDirection = { _, _ -> }, tap = {}, revealControls = { false },
                        retryPage = { _, _ -> }, readText = null, requestPageText = { _, _ -> },
                        selectPageText = null, visibleRegions = { _, _ -> }))
                    val host = FrameLayout(activity)
                    host.addView(pages, FrameLayout.LayoutParams((280 * density).toInt(), (400 * density).toInt()))
                    activity.setContentView(host)
                    pages.bind(NativeReaderPagesState(907L, 1, 0, 0f, ViewportState(), 0L,
                        mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to 1f), emptyMap(), mapOf(0 to source),
                        emptySet(), null, horizontal, true, true, false, android.graphics.Color.WHITE, 0, 0,
                        ReaderSelectionToolbarInsets()))
                }
                await { var ready = false; scenario.onActivity { ready = pages.pageGeometry(0) != null }; ready }
                frames(scenario)
                fun display(x: Float, y: Float): PointF {
                    var result: PointF? = null
                    scenario.onActivity {
                        val page = requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView
                        val origin = IntArray(2).also(page::getLocationInWindow)
                        val transform = requireNotNull(pages.pageGeometry(0))
                        val point = transform.itemAt(x, y * transform.fullHeight)
                        result = PointF(origin[0] + point.x, origin[1] + point.y)
                    }
                    return requireNotNull(result)
                }
                val press = display((box.left + box.right) / 2f, (box.top + box.bottom) / 2f)
                pointer(scenario, press, longPress = true)
                val expectedStart = display(if (rtl) box.right else box.left, box.bottom)
                val expectedEnd = display(if (rtl) box.left else box.right, box.bottom)
                fun positioned(): Boolean {
                    val start = handleBounds(scenario, pages, 1) ?: return false
                    val end = handleBounds(scenario, pages, 2) ?: return false
                    return RectF(start).apply { inset(-2f, -2f) }.contains(expectedStart.x, expectedStart.y) &&
                        RectF(end).apply { inset(-2f, -2f) }.contains(expectedEnd.x, expectedEnd.y)
                }
                await { positioned() }
                // Real DOWN/MOVE/return/UP preserves the accepted endpoint's grab offset.
                for (id in listOf(1, 2)) {
                    val own = requireNotNull(handleBounds(scenario, pages, id))
                    val other = requireNotNull(handleBounds(scenario, pages, if (id == 1) 2 else 1))
                    val point = (1..9).flatMap { ix -> (1..9).map { iy ->
                        PointF(own.left + own.width() * ix / 10f, own.top + own.height() * iy / 10f)
                    } }.firstOrNull { !other.contains(it.x, it.y) }
                        ?: error("Both handles must have an independently grabbable point")
                    pointer(scenario, point, move = PointF(4f * density, 0f))
                    await { positioned() }
                }
                assertTrue("The current page must retain its selection", pageState(scenario, pages)?.contains("text selected") == true)
                // Canonical Copy still excludes the enclosing controls outside the chosen word box.
                assertEquals(word, nativePageWordSelection(0, source,
                    PointF((box.left + box.right) / 2f, (box.top + box.bottom) / 2f))?.text)
                scenario.onActivity { pages.dispose() }
            } } finally { bitmap.recycle() }
        }
    }

    private fun pointer(scenario: ActivityScenario<ReaderTestActivity>, point: PointF,
        longPress: Boolean = false, move: PointF? = null) {
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, at: PointF) = scenario.onActivity { activity ->
            activity.verifyTestDisplay()
            val root = activity.window.decorView
            assertTrue("Owned pointer target must be attached and focused", root.isAttachedToWindow && root.hasWindowFocus())
            val origin = IntArray(2).also(root::getLocationInWindow)
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                at.x - origin[0], at.y - origin[1], 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            try { assertTrue(root.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, point)
        try {
            if (longPress) SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 80)
            if (move != null) {
                send(MotionEvent.ACTION_MOVE, point + move)
                frames(scenario)
                send(MotionEvent.ACTION_MOVE, point)
                frames(scenario)
            }
            send(MotionEvent.ACTION_UP, point)
        } catch (failure: Throwable) {
            send(MotionEvent.ACTION_CANCEL, point)
            throw failure
        }
    }

    private fun handleBounds(scenario: ActivityScenario<ReaderTestActivity>, pages: NativeReaderPages, id: Int): RectF? {
        var value: RectF? = null
        scenario.onActivity {
            val page = pages.findViewHolderForAdapterPosition(0)?.itemView ?: return@onActivity
            val node = nativeTestSelectionHandleProvider(page)?.createAccessibilityNodeInfo(id) ?: return@onActivity
            try {
                val bounds = Rect().also(node::getBoundsInScreen)
                val screen = IntArray(2).also(page::getLocationOnScreen)
                val window = IntArray(2).also(page::getLocationInWindow)
                bounds.offset(window[0] - screen[0], window[1] - screen[1])
                value = RectF(bounds)
            } finally { @Suppress("DEPRECATION") node.recycle() }
        }
        return value
    }

    private fun pageState(scenario: ActivityScenario<ReaderTestActivity>, pages: NativeReaderPages): String? {
        var value: String? = null
        scenario.onActivity {
            pages.findViewHolderForAdapterPosition(0)?.itemView?.let { value = ViewCompat.getStateDescription(it)?.toString() }
        }
        return value
    }

    private fun close(a: PointF, b: PointF) = abs(a.x - b.x) <= 2f && abs(a.y - b.y) <= 2f

    private fun frames(scenario: ActivityScenario<ReaderTestActivity>) {
        val complete = CountDownLatch(1)
        scenario.onActivity { it.window.decorView.postOnAnimation {
            it.window.decorView.postOnAnimation { complete.countDown() }
        } }
        assertTrue("Owned composition did not advance", complete.await(3, TimeUnit.SECONDS))
    }

    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 7_000
        while (!condition()) {
            check(SystemClock.uptimeMillis() < deadline) { "Cached bidi handles did not reach their measured edges" }
            SystemClock.sleep(20)
        }
    }
}
