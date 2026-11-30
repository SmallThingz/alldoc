package app.smallthingz.alldoc.editing

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.core.view.descendants
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.ui.NativeControlStyle
import app.smallthingz.alldoc.ui.NativeReaderPalette
import app.smallthingz.alldoc.ui.NativeReaderTheme
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeFloatingDialog
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeSurface
import smallthingz.ui.components.NativeText
import smallthingz.ui.controls.textSurfaceRange
import smallthingz.ui.graphics.NoiseTexture
import smallthingz.ui.reverb.ReverbDesign
import smallthingz.ui.scroll.NativeScrollIndicatorScrollView

@RunWith(AndroidJUnit4::class)
class MarkdownReplacementDialogMaterialTest {
    @Test fun replacementIntentUsesWindowGrainAndPaintedOverflowWithPaperOffAndOn() {
        val shared = ReverbDesign.appearance
        val seed = requireNotNull(shared.backdrops.windowGrainSeed)
        NoiseTexture.prepare()
        val deadline = SystemClock.uptimeMillis() + 5000
        while (NoiseTexture.shader(seed) == null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(16)
        assertNotNull("Window grain must be ready for the pixel oracle", NoiseTexture.shader(seed))

        withDisposableMarkdownMaterialActivity { scenario ->
            var offPixels: IntArray? = null
            for (paper in listOf(false, true)) {
                val appearance = AppAppearance(AppTheme.LIGHT, paper = paper, tint = false)
                val notice = openNotice(scenario, appearance)
                scenario.onActivity { activity ->
                    assertTrue(notice.isShowing)
                    val root = requireNotNull(notice.window).decorView as ViewGroup
                    val scroll = root.descendants.filterIsInstance<NativeScrollIndicatorScrollView>().single()
                    val panel = scroll.parent as NativeSurface
                    assertTrue(panel.isAttachedToWindow)
                    val colors = NativeReaderTheme.palette(activity, appearance)
                    val palette = NativeControlStyle(colors).palette
                    val expected = shared.backdrops.windowBackground(colors.colorScheme.copy(background = palette.raised))
                    assertEquals(palette.raised, panel.paintedFillColor)
                    assertNotEquals(textSurfaceRange(palette.raised), expected.paintedTextSurface)
                    assertEquals(expected.paintedTextSurface, panel.paintedTextSurface)
                    val pixels = centerPixels(panel.background)
                    assertArrayEquals("Raised fill with the window grain seed and intensity", centerPixels(expected), pixels)
                    assertTrue("The sampled backdrop must contain grain", pixels.any { it != pixels.first() })
                    if (paper) assertArrayEquals(requireNotNull(offPixels), pixels) else offPixels = pixels

                    // Constrain the real dialog panel; keep its real content, metrics and density.
                    val density = panel.resources.displayMetrics.density
                    fun exact(dp: Int) = View.MeasureSpec.makeMeasureSpec((dp * density).roundToInt(), View.MeasureSpec.EXACTLY)
                    panel.measure(exact(320), exact(64))
                    panel.layout(0, 0, panel.measuredWidth, panel.measuredHeight)
                    scroll.scrollTo(0, 0)
                    assertTrue(scroll.canScrollVertically(1))
                    assertFalse(scroll.isVerticalScrollBarEnabled)
                    val style = shared.scrollIndicator
                    val x = (scroll.width - (style.rightInsetDp + style.widthDp / 2) * density).toInt()
                    val top = edgePixels(scroll, x)
                    scroll.scrollTo(0, scroll.getChildAt(0).height)
                    assertTrue(scroll.canScrollVertically(-1))
                    val bottom = edgePixels(scroll, x)
                    assertNotEquals("Producer-bound thumb vacates its top position", top[0], bottom[0])
                    assertNotEquals("Producer-bound thumb reaches its bottom position", top[1], bottom[1])

                    // Force underlay-sensitive ink. Keep the producer's binding for the first draw.
                    scroll.scrollTo(0, 0)
                    scroll.bindIndicator(palette.copy(muted = palette.raised, surfacePreset = null), style)
                    val actual = edgePixels(scroll, x)[0]
                    scroll.bindIndicatorUnderlay(0L)
                    assertNotEquals("Unknown underlay would preserve the unreadable raised ink",
                        actual, edgePixels(scroll, x)[0])
                    scroll.bindIndicatorUnderlay(panel.paintedTextSurface)
                    assertEquals("Producer supplied the painted modal range", actual, edgePixels(scroll, x)[0])

                    val button = root.descendants.filterIsInstance<NativeMaterialButtonView>().single()
                    assertEquals(activity.getString(R.string.markdown_edit_result_continue_editing), button.label.getText())
                    assertTrue(button.performClick())
                    assertFalse(notice.isShowing)
                    assertFalse(activity.isFinishing)
                }
            }
        }
    }

    @Test fun retainedReplacementRepaintsInPlaceFromLightToDark() {
        withDisposableMarkdownMaterialActivity { scenario ->
            val light = AppAppearance(AppTheme.LIGHT, paper = false, tint = false)
            val notice = openNotice(scenario, light)
            val laidOut = CountDownLatch(1)
            lateinit var scroll: NativeScrollIndicatorScrollView
            lateinit var panel: NativeSurface
            lateinit var button: NativeMaterialButtonView
            lateinit var labels: List<NativeText>
            lateinit var dark: NativeReaderPalette
            var offset = 0
            scenario.onActivity { activity ->
                val root = requireNotNull(notice.window).decorView as ViewGroup
                scroll = root.descendants.filterIsInstance<NativeScrollIndicatorScrollView>().single()
                panel = scroll.parent as NativeSurface
                button = scroll.descendants.filterIsInstance<NativeMaterialButtonView>().single()
                labels = scroll.descendants.filterIsInstance<NativeText>().toList()
                assertEquals(2, labels.size)
                dark = NativeReaderTheme.palette(activity, light.copy(theme = AppTheme.DARK))
                assertNotEquals(dark.raised, panel.paintedFillColor)
                scroll.doOnPreDraw { laidOut.countDown() }
                scroll.layoutParams = scroll.layoutParams.apply { height = (64 * scroll.resources.displayMetrics.density).roundToInt() }
            }
            assertTrue("Constrained retained notice must lay out", laidOut.await(5, TimeUnit.SECONDS))
            scenario.onActivity { activity ->
                scroll.scrollTo(0, scroll.getChildAt(0).height)
                offset = scroll.scrollY
                assertTrue(offset > 0)
                assertTrue(button.isFocused)
                // Exercise the exact retained paint callback invoked by admitted phase renders.
                @Suppress("UNCHECKED_CAST")
                val rebind = MarkdownEditResultActivity::class.java.getDeclaredField("rebindReplacementNotice").run {
                    isAccessible = true
                    get(activity) as (NativeReaderPalette) -> Unit
                }
                rebind(dark)
            }
            val ink = NativeMaterialButtonView::class.java.getDeclaredField("displayedInk").apply { isAccessible = true }
            val deadline = SystemClock.uptimeMillis() + 5000
            do {
                var settled = false
                scenario.onActivity {
                    settled = panel.paintedFillColor == dark.raised && labels.all { it.currentTextColor == dark.content } &&
                        ink.getInt(button) == dark.content
                }
                if (settled) break
                SystemClock.sleep(16)
            } while (SystemClock.uptimeMillis() < deadline)
            scenario.onActivity {
                assertTrue(notice.isShowing && panel.isAttachedToWindow)
                assertSame(panel, scroll.parent)
                assertTrue(button.isFocused)
                assertEquals(offset, scroll.scrollY)
                assertEquals(dark.raised, panel.paintedFillColor)
                for (label in labels) {
                    assertTrue(label.isAttachedToWindow)
                    assertEquals(dark.content, label.currentTextColor)
                }
                assertEquals(dark.content, ink.getInt(button))
                val expected = ReverbDesign.appearance.backdrops.windowBackground(
                    dark.colorScheme.copy(background = dark.raised)).paintedTextSurface
                assertEquals(expected, panel.paintedTextSurface)
                val style = ReverbDesign.appearance.scrollIndicator
                val x = (scroll.width - (style.rightInsetDp + style.widthDp / 2) * scroll.resources.displayMetrics.density).toInt()
                val actual = edgePixels(scroll, x)
                assertNotEquals("Retained thumb paints at the scrolled end", actual[0], actual[1])
                scroll.bindIndicator(NativeControlStyle(dark).palette, style)
                scroll.bindIndicatorUnderlay(expected)
                assertArrayEquals("Explicit resolved indicator paint matches retained paint", actual, edgePixels(scroll, x))
            }
        }
    }

    private fun openNotice(scenario: ActivityScenario<MarkdownEditResultActivity>, appearance: AppAppearance): NativeFloatingDialog {
        val laidOut = CountDownLatch(1)
        lateinit var notice: NativeFloatingDialog
        scenario.onActivity { activity ->
            // Set only the disposable owner's initial colors. The fixture has no result caller.
            val owner = ViewModelProvider(activity)[MarkdownEditResultOwner::class.java]
            MarkdownEditResultOwner::class.java.getDeclaredField("appAppearance").apply {
                isAccessible = true
                set(owner, appearance)
            }
            val original = activity.intent
            InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(activity, Intent(activity, activity.javaClass))
            assertSame(original, activity.intent)
            notice = MarkdownEditResultActivity::class.java.getDeclaredField("replacementNotice").run {
                isAccessible = true
                get(activity) as NativeFloatingDialog
            }
            requireNotNull(notice.window).decorView.doOnPreDraw { laidOut.countDown() }
        }
        assertTrue("The owned dialog must have an attached layout", laidOut.await(5, TimeUnit.SECONDS))
        return notice
    }

    private fun centerPixels(drawable: Drawable): IntArray {
        val original = Rect(drawable.bounds)
        val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        return try {
            drawable.setBounds(0, 0, 96, 96)
            drawable.draw(Canvas(bitmap))
            IntArray(32 * 32).also { bitmap.getPixels(it, 0, 32, 32, 32, 32, 32) }
        } finally {
            drawable.bounds = original
            bitmap.recycle()
        }
    }

    private fun edgePixels(scroll: NativeScrollIndicatorScrollView, x: Int): IntArray {
        val bitmap = Bitmap.createBitmap(scroll.width, scroll.height, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(bitmap)
            canvas.translate(-scroll.scrollX.toFloat(), -scroll.scrollY.toFloat())
            scroll.draw(canvas)
            val y = scroll.height / 6
            intArrayOf(bitmap.getPixel(x, y), bitmap.getPixel(x, scroll.height - 1 - y))
        } finally {
            bitmap.recycle()
        }
    }
}
