package app.smallthingz.alldoc.editing

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.ui.NativeControlStyle
import app.smallthingz.alldoc.ui.NativeReaderTheme
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeForeground
import smallthingz.ui.components.NativeGrainPreset
import smallthingz.ui.components.NativeIndeterminateLinearProgress
import smallthingz.ui.controls.textSurfaceForeground
import smallthingz.ui.controls.textSurfaceRange
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.graphics.NoiseTexture
import smallthingz.ui.reverb.ReverbDesign
import smallthingz.ui.scroll.NativeScrollIndicatorScrollView

@RunWith(AndroidJUnit4::class)
class MarkdownEditStatusMaterialTest {
    @Test fun statusPageAndOverflowFollowPaperWhilePendingProgressFollowsWindowPreset() {
        NoiseTexture.prepare()
        val deadline = SystemClock.uptimeMillis() + 5000
        while (NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND) == null && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(10)
        }
        assertNotNull(NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND))
        withDisposableMarkdownMaterialActivity { scenario ->
            scenario.onActivity { activity ->
                // A cold launch without a caller never reaches the owner's stored-appearance read.
                val owner = ViewModelProvider(activity)[MarkdownEditResultOwner::class.java]
                assertEquals(AppAppearance(), owner.appAppearance)
                val content = activity.findViewById<ViewGroup>(android.R.id.content)
                val initial = NativeReaderTheme.palette(activity, owner.appAppearance)
                assertArrayEquals("Admission or early failure uses the available default page",
                    paint(NativeReaderTheme.background(activity, initial)), paint(requireNotNull(content.getChildAt(0).background)))

                val base = NativeReaderTheme.palette(activity, AppAppearance(AppTheme.LIGHT, paper = false, tint = false))
                // A supplied post-read snapshot exercises ready-status paint only.
                activity.paintStatus(base, "Edits ready", "Prepared for return", emptyArray(), null, pending = false)
                val ready = content.getChildAt(0)
                assertArrayEquals("Paper-off status snapshot", paint(ColorDrawable(base.surface)),
                    paint(requireNotNull(ready.background)))
                val fill = Color.rgb(136, 136, 136)
                val flat = textSurfaceRange(fill)
                val appearance = ReverbDesign.appearance
                val scheme = base.colorScheme.copy(background = fill, surfacePreset = NativeGrainPreset(1f, 0f))
                val textured = appearance.backdrops.pageBackground(scheme)
                assertFalse("The textured page oracle must differ from flat", paint(textured).contentEquals(paint(ColorDrawable(fill))))
                val paperRange = textured.paintedTextSurface
                val muted = (0..255).map { Color.rgb(it, it, it) }.first {
                    textSurfaceForeground(flat, it) != textSurfaceForeground(paperRange, it)
                }
                for (paper in listOf(false, true)) {
                    for (intensity in listOf(0f, 1f)) {
                        val preset = NativeGrainPreset(1f, intensity)
                        val colors = base.copy(surface = fill, muted = muted, paper = paper,
                            colorScheme = scheme.copy(surfacePreset = preset))
                        val controls = NativeControlStyle(colors).palette
                        activity.paintStatus(colors, "Opening", "Long status detail\n".repeat(40), emptyArray(), null, pending = true)
                        val host = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
                        val expectedPage = if (paper) textured else ColorDrawable(fill)
                        assertArrayEquals("Status backdrop, paper=$paper", paint(expectedPage), paint(requireNotNull(host.background)))

                        val scroll = host.getChildAt(0) as NativeScrollIndicatorScrollView
                        assertTrue(scroll.isFillViewport)
                        layout(scroll, 320, scroll.paddingTop + scroll.paddingBottom + 96)
                        scroll.scrollTo(0, 0)
                        assertTrue("Status detail must overflow", scroll.canScrollVertically(1))
                        val gutter = appearance.scrollIndicator.contentGutterPx(scroll.resources.displayMetrics.density)
                        val actualThumb = snapshot(scroll, gutter)
                        scroll.bindIndicator(controls, appearance.scrollIndicator)
                        scroll.bindIndicatorUnderlay(if (paper) paperRange else flat)
                        assertArrayEquals("Initial thumb uses this page and control palette", snapshot(scroll, gutter), actualThumb)
                        scroll.bindIndicatorUnderlay(if (paper) flat else paperRange)
                        assertFalse("Changing only the underlay must change thumb ink", actualThumb.contentEquals(snapshot(scroll, gutter)))

                        val heading = (scroll.getChildAt(0) as ViewGroup).getChildAt(0)
                        val progress = requireNotNull(host.findViewById<NativeIndeterminateLinearProgress>(heading.labelFor))
                        layout(progress, 192, 12)
                        val actualProgress = snapshot(progress)
                        NativeForeground.bindProgress(progress, controls)
                        assertArrayEquals("Initial pending grain, intensity=$intensity", snapshot(progress), actualProgress)
                        NativeForeground.bindProgress(progress, controls.copy(surfacePreset = NativeGrainPreset(1f, 1f - intensity)))
                        assertFalse("Changing only foreground grain must change pending paint",
                            actualProgress.contentEquals(snapshot(progress)))
                    }
                }
            }
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 30) // Synthetic per-type IME visibility survives platform inset dispatch.
    fun overflowThumbStaysInsideSystemAndImeInsetsAtBothScrollEnds() {
        withDisposableMarkdownMaterialActivity { scenario ->
            scenario.onActivity { activity ->
                val base = NativeReaderTheme.palette(activity, AppAppearance(AppTheme.LIGHT, paper = false, tint = false))
                val fill = Color.rgb(205, 205, 205)
                val colors = base.copy(surface = fill, muted = Color.BLACK,
                    colorScheme = base.colorScheme.copy(surfacePreset = NativeGrainPreset(0f, 0f)))
                activity.paintStatus(colors, "Status", "Overflow line\n".repeat(80), emptyArray(), null, pending = false)
                val host = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
                assertTrue(host.isAttachedToWindow)
                val scroll = host.getChildAt(0) as NativeScrollIndicatorScrollView
                val density = host.resources.displayMetrics.density
                fun dp(value: Int) = (density * value).roundToInt()
                val width = dp(320)
                val height = dp(200)
                val bars = Insets.of(dp(8), dp(24), dp(32), dp(16))
                val system = WindowInsetsCompat.Type.systemBars()
                val ime = WindowInsetsCompat.Type.ime()
                val style = ReverbDesign.appearance.scrollIndicator
                for (imeBottom in listOf(0, dp(64), 0)) {
                    val insets = WindowInsetsCompat.Builder()
                        .setInsets(system, bars).setInsetsIgnoringVisibility(system, bars).setVisible(system, true)
                        .setInsets(ime, Insets.of(0, 0, 0, imeBottom)).setVisible(ime, imeBottom > 0).build()
                    ViewCompat.dispatchApplyWindowInsets(host, insets)
                    layout(host, width, height)
                    val safe = Rect(bars.left, bars.top, width - bars.right, height - maxOf(bars.bottom, imeBottom))
                    assertEquals("Actual viewport, ime=$imeBottom", safe, Rect(scroll.left, scroll.top, scroll.right, scroll.bottom))
                    scroll.scrollTo(0, 0)
                    assertTrue(scroll.canScrollVertically(1))
                    for (atEnd in listOf(false, true)) {
                        if (atEnd) {
                            scroll.scrollTo(0, scroll.getChildAt(0).height)
                            assertTrue(scroll.canScrollVertically(-1))
                            assertFalse(scroll.canScrollVertically(1))
                        }
                        val image = snapshot(host)
                        assertTrue("Inset bands retain the full-window page fill", image.indices.all { i ->
                            safe.contains(i % width, i / width) || image[i] == fill
                        })
                        val gutter = style.contentGutterPx(density)
                        fun hasThumb(y: Int) = (safe.right - gutter until safe.right).any { x -> image[y * width + x] != fill }
                        assertEquals("Top thumb endpoint, ime=$imeBottom", !atEnd, hasThumb(safe.top + dp(6)))
                        assertEquals("Bottom thumb endpoint, ime=$imeBottom", atEnd, hasThumb(safe.bottom - dp(6) - 1))
                    }
                }
            }
        }
    }

    private fun layout(view: View, width: Int, height: Int) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, width, height)
    }

    private fun paint(drawable: Drawable): IntArray {
        val old = Rect(drawable.bounds)
        return try {
            drawable.setBounds(0, 0, 64, 64)
            pixels(64, 64, drawable::draw)
        } finally { drawable.bounds = old }
    }

    private fun snapshot(view: View, width: Int = view.width) = pixels(width, view.height) { canvas ->
        canvas.translate((width - view.width).toFloat(), 0f)
        view.draw(canvas)
    }

    private fun pixels(width: Int, height: Int, draw: (Canvas) -> Unit): IntArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            draw(Canvas(bitmap))
            IntArray(width * height).also { bitmap.getPixels(it, 0, width, 0, 0, width, height) }
        } finally { bitmap.recycle() }
    }
}
