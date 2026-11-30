package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.AppAppearance
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.components.NativeSurface
import smallthingz.ui.components.NativeSurfaceStyle
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReaderBackgroundTest {
    private data class Expected(val appearance: AppAppearance, val surface: Int, val raised: Int)

    @Test fun foregroundGrainIsStationaryAndIndependentOfAppPaper() {
        val bounds = ConcurrentHashMap<String, Rect>()
        val palette = AtomicReference<Expected>()
        launchReaderTestActivity().use { scenario ->
            for (mode in listOf(AppTheme.DARK, AppTheme.LIGHT)) for (paper in listOf(false, true)) {
                val appearance = AppAppearance(mode, paper = paper)
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    palette.set(null)
                    bounds.clear()
                    activity.lifecycleScope.launch {
                        val colors = NativeReaderTheme.palette(activity, appearance)
                        val background = NativeReaderTheme.background(activity, colors)
                        val raised = NativeReaderTheme.background(activity, colors, raised = true)
                        val column = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                        fun add(name: String, view: View, height: Int, width: Int = -1) {
                            column.addView(view, LinearLayout.LayoutParams(width, activity.readerDp(height)))
                            view.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                                val position = IntArray(2)
                                v.getLocationInWindow(position)
                                bounds[name] = Rect(position[0], position[1], position[0] + v.width, position[1] + v.height)
                            }
                        }
                        add("background", FrameLayout(activity).apply { this.background = background }, 128)
                        add("raised", FrameLayout(activity).apply { this.background = raised }, 48)
                        add("control", NativeSurface(activity, NativeSurfaceStyle(colors.raised, cornerRadiusDp = 20f)).apply {
                            AllDocAppearance.bindSurface(this, NativeControlStyle(colors).palette,
                                NativeSurfaceStyle(colors.raised, cornerRadiusDp = 20f))
                        }, 48, activity.readerDp(48))
                        add("header", nativeReaderHeader(activity, "", colors), 56)
                        activity.setContentView(column)
                        palette.set(Expected(appearance, colors.surface, colors.raised))
                    }
                }
                val deadline = SystemClock.uptimeMillis() + 5_000
                var settled: Bitmap? = null
                while (SystemClock.uptimeMillis() < deadline && settled == null) {
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    val expected = palette.get()?.takeIf { it.appearance == appearance }
                    if (expected == null) { SystemClock.sleep(30); continue }
                    val surface = expected.surface
                    val raised = expected.raised
                    val frame = capture(scenario)
                    if (frame == null) { SystemClock.sleep(30); continue }
                    val bg = bounds["background"]?.let { sample(frame, it) }
                    val ready = bg != null && (if (paper) texturedNear(bg, surface) else bg.all { it == surface }) &&
                        listOf("raised", "control").all { name ->
                            bounds[name]?.let { texturedNear(sample(frame, it), raised) } == true
                        } && bounds["header"]?.let { texturedNear(sample(frame, it), surface) } == true
                    if (ready) settled = frame else { frame.recycle(); SystemClock.sleep(30) }
                }
                val first = checkNotNull(settled) { "Background/control rendering did not settle for $appearance" }
                try {
                    val rect = checkNotNull(bounds["header"])
                    if (rect.width() > 224) {
                        // The old 96px tile repeated exactly at this displacement.
                        val y = rect.centerY()
                        assertTrue("Visible 96px tile repetition", (0 until 64).count { x ->
                            first.getPixel(rect.left + 16 + x, y) != first.getPixel(rect.left + 112 + x, y)
                        } > 16)
                    }
                    SystemClock.sleep(100)
                    val second = checkNotNull(capture(scenario)) { "Settled background lost its surface" }
                    try {
                        for (name in listOf("background", "raised", "control", "header")) {
                            val region = checkNotNull(bounds[name])
                            assertArrayEquals("Idle $name grain moved", sample(first, region), sample(second, region))
                        }
                    }
                    finally { second.recycle() }
                } finally { first.recycle() }
            }
        }
    }

    private fun texturedNear(pixels: IntArray, base: Int): Boolean =
        pixels.all { closeTo(it, base) } && pixels.toSet().size > 3

    private fun sample(bitmap: Bitmap, rect: Rect): IntArray {
        val side = 16
        val x = (rect.centerX() - side / 2).coerceIn(0, bitmap.width - side)
        val y = (rect.centerY() - side / 2).coerceIn(0, bitmap.height - side)
        return IntArray(side * side).also { bitmap.getPixels(it, 0, side, x, y, side, side) }
    }

    private fun closeTo(pixel: Int, base: Int) = Color.alpha(pixel) == 255 &&
        abs(Color.red(pixel) - Color.red(base)) <= 18 &&
        abs(Color.green(pixel) - Color.green(base)) <= 18 &&
        abs(Color.blue(pixel) - Color.blue(base)) <= 18

    private fun capture(scenario: ActivityScenario<ReaderTestActivity>): Bitmap? {
        var bitmap: Bitmap? = null
        val done = CountDownLatch(1)
        val status = AtomicInteger(PixelCopy.ERROR_UNKNOWN)
        scenario.onActivity { activity ->
            activity.verifyTestDisplay()
            val view = activity.window.decorView
            if (view.width > 0 && view.height > 0) {
                bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                PixelCopy.request(activity.window, bitmap!!, { status.set(it); done.countDown() }, Handler(Looper.getMainLooper()))
            } else done.countDown()
        }
        val result = bitmap ?: return null
        try {
            assertTrue("Background capture timed out", done.await(2, TimeUnit.SECONDS))
            if (status.get() == PixelCopy.ERROR_SOURCE_NO_DATA) { result.recycle(); return null }
            assertEquals(PixelCopy.SUCCESS, status.get())
            return result
        } catch (failure: Throwable) {
            result.recycle()
            throw failure
        }
    }
}
