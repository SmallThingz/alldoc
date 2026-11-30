package app.smallthingz.alldoc.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.PixelCopy
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import app.smallthingz.alldoc.ReaderTestActivity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeColorScheme
import smallthingz.ui.components.NativeGrainPreset
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.graphics.NoiseTexture
import smallthingz.ui.scroll.NativeScrollIndicatorPainter

private const val TILE = 64
private const val WIDTH = TILE * 2
private const val HEIGHT = TILE * 4 + 2

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class ScrollThumbWindowTest {
    @Test fun bothAxesPreserveClippedCoverageAndBackdropTransmissionInWindow() {
        NoiseTexture.prepare()
        val deadline = SystemClock.uptimeMillis() + 5000
        while (NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND) == null && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(10)
        }
        assertNotNull("Shared background shader", NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND))
        launchReaderTestActivity().use { scenario ->
            lateinit var probe: ThumbProbe
            scenario.onActivity { activity ->
                activity.verifyTestDisplay()
                probe = ThumbProbe(activity)
                activity.setContentView(FrameLayout(activity).apply {
                    addView(probe, FrameLayout.LayoutParams(WIDTH, HEIGHT, Gravity.CENTER))
                })
            }
            val layoutDeadline = SystemClock.uptimeMillis() + 5000
            while (true) {
                var ready = false
                scenario.onActivity {
                    val visible = Rect()
                    ready = probe.hasWindowFocus() && probe.getLocalVisibleRect(visible) &&
                        visible == Rect(0, 0, WIDTH, HEIGHT) && !probe.isLayoutRequested
                }
                if (ready) break
                assertTrue("Probe did not obtain a visible owned window", SystemClock.uptimeMillis() < layoutDeadline)
                SystemClock.sleep(16)
            }
            for (grained in listOf(true, false)) {
                val frame = copyCommitted(scenario, probe, grained)
                for (axis in 0..1) checkAxis(frame, axis, grained)
            }
        }
    }

    private class ThumbProbe(context: Context) : View(context) {
        private val painter = NativeScrollIndicatorPainter()
        private val palette = NativeColorScheme.fallback(false).pageControls
        private val direct = Paint(Paint.ANTI_ALIAS_FLAG)
        private val swatch = Paint()
        private val shapes = arrayOf(RectF(2.25f, 12.375f, 57.75f, 17.875f),
            RectF(14.25f, 2.375f, 19.75f, 57.875f))
        private var phaseColor = Color.TRANSPARENT

        init { isForceDarkAllowed = false }

        fun bind(grained: Boolean) {
            phaseColor = if (grained) Color.MAGENTA else Color.CYAN
            painter.bind(palette.copy(surfacePreset = NativeGrainPreset(0f, if (grained) .5f else 0f)))
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            // Each pair shares a local origin and identical geometry. Only the underlay changes.
            for (axis in shapes.indices) for (row in 0..1) for (col in 0..1) {
                val saved = canvas.save()
                try {
                    canvas.translate((col * TILE).toFloat(), ((2 * axis + row) * TILE).toFloat())
                    swatch.color = if (col == 0) Color.BLACK else Color.WHITE
                    canvas.drawRect(0f, 0f, TILE.toFloat(), TILE.toFloat(), swatch)
                    canvas.translate(.375f, .625f)
                    canvas.clipRect(4.25f, 4.5f, 60.5f, 60.25f)
                    val bounds = shapes[axis]
                    val radius = minOf(bounds.width(), bounds.height()) / 2f
                    direct.color = if (axis == 0) 0x73000000 else 0x73ffffff
                    if (row == 0) canvas.drawRoundRect(bounds, radius, radius, direct)
                    else painter.draw(canvas, this, bounds, radius, direct.color)
                } finally { canvas.restoreToCount(saved) }
            }
            swatch.color = phaseColor
            canvas.drawRect(0f, (HEIGHT - 2).toFloat(), WIDTH.toFloat(), HEIGHT.toFloat(), swatch)
        }
    }

    private fun copyCommitted(scenario: ActivityScenario<ReaderTestActivity>, probe: ThumbProbe,
        grained: Boolean): IntArray {
        val committed = CountDownLatch(1)
        scenario.onActivity { activity ->
            activity.verifyTestDisplay()
            assertSame(activity.window.decorView, probe.rootView)
            assertTrue(probe.isHardwareAccelerated && probe.hasWindowFocus())
            probe.viewTreeObserver.registerFrameCommitCallback { committed.countDown() }
            probe.bind(grained)
        }
        assertTrue("Hardware frame commit timed out", committed.await(5, TimeUnit.SECONDS))
        val image = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        val copied = CountDownLatch(1)
        val status = AtomicInteger(PixelCopy.ERROR_UNKNOWN)
        scenario.onActivity { activity ->
            activity.verifyTestDisplay()
            assertSame(activity.window.decorView, probe.rootView)
            assertTrue(probe.isAttachedToWindow && probe.hasWindowFocus())
            val origin = IntArray(2).also(probe::getLocationInWindow)
            val crop = Rect(origin[0], origin[1], origin[0] + WIDTH, origin[1] + HEIGHT)
            PixelCopy.request(activity.window, crop, image, { status.set(it); copied.countDown() },
                Handler(Looper.getMainLooper()))
        }
        // A timed-out PixelCopy may still own its destination. Recycle only after its callback.
        assertTrue("PixelCopy timed out", copied.await(5, TimeUnit.SECONDS))
        try {
            assertEquals("Owned window capture", PixelCopy.SUCCESS, status.get())
            assertEquals("Committed phase marker", if (grained) Color.MAGENTA else Color.CYAN, image.getPixel(8, HEIGHT - 1))
            return IntArray(WIDTH * HEIGHT).also { image.getPixels(it, 0, WIDTH, 0, 0, WIDTH, HEIGHT) }
        } finally { image.recycle() }
    }

    private fun checkAxis(frame: IntArray, axis: Int, grained: Boolean) {
        fun sample(row: Int, col: Int, x: Int, y: Int) =
            frame[((2 * axis + row) * TILE + y) * WIDTH + col * TILE + x]
        // Device-space samples immediately before and after the intentional cutoff.
        val beforeX = if (axis == 0) 3 else 17
        val beforeY = if (axis == 0) 15 else 4
        val insideX = if (axis == 0) 7 else 17
        val insideY = if (axis == 0) 15 else 8
        for (row in 0..1) {
            assertEquals("Cutoff black, axis=$axis", Color.BLACK, sample(row, 0, beforeX, beforeY))
            assertEquals("Cutoff white, axis=$axis", Color.WHITE, sample(row, 1, beforeX, beforeY))
        }
        val directSpan = Color.red(sample(0, 1, insideX, insideY)) - Color.red(sample(0, 0, insideX, insideY))
        assertEquals("Clipped thumb retains its inside, axis=$axis", 140, directSpan)
        val interior = mutableSetOf<Int>()
        var capEdges = 0
        for (y in 0 until TILE) for (x in 0 until TILE) {
            val rb = sample(0, 0, x, y)
            val rw = sample(0, 1, x, y)
            val pb = sample(1, 0, x, y)
            val pw = sample(1, 1, x, y)
            val directTransmission = Color.red(rw) - Color.red(rb)
            if (!grained || (rb == Color.BLACK && rw == Color.WHITE)) {
                if (pb != rb || pw != rw) fail("Flat or exterior mismatch axis=$axis x=$x y=$y grained=$grained ref=$rb/$rw actual=$pb/$pw")
            } else {
                for (shift in intArrayOf(0, 8, 16)) {
                    val span = ((pw ushr shift) and 255) - ((pb ushr shift) and 255)
                    if (abs(span - directTransmission) > 1)
                        fail("Transmission mismatch axis=$axis x=$x y=$y shift=$shift direct=$directTransmission grain=$span")
                }
            }
            val along = if (axis == 0) x else y
            if (along >= 56 && directTransmission in 141..254) capEdges++
            if (directTransmission == 140) interior.add(pb)
        }
        assertTrue("Missing fractional samples at the free rounded end, axis=$axis", capEdges > 0)
        if (grained) assertTrue("No grain inside the thumb, axis=$axis", interior.size > 1)
    }
}
