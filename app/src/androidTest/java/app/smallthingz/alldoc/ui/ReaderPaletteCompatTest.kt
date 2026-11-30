package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.ColorDrawable
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.reverb.ReverbDesign

/** App adapter compatibility with public Reverb paint recipes; no Activity or fixture mutation. */
@RunWith(AndroidJUnit4::class)
class ReaderPaletteCompatTest {
    @Test fun customPageFillSurvivesPaperToggleWithoutUsingStaleSchemeBackdrop() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            for (theme in listOf(AppTheme.LIGHT, AppTheme.DARK)) {
                val resolved = NativeReaderTheme.resolvePalette(
                    AppAppearance(theme, tint = false), false, 30) { 0xffeeeeee.toInt() }
                val pageFill = 0xff467384.toInt()
                // All four inputs deliberately differ: default themes conceal this regression.
                val scheme = resolved.colorScheme.copy(
                    background = 0xff123456.toInt(), surface = 0xff654321.toInt())
                val custom = resolved.copy(background = 0xff234567.toInt(), surface = pageFill,
                    colorScheme = scheme, paper = true)
                val controlsBefore = NativeControlStyle(custom).palette
                val expected = ReverbDesign.appearance.backdrops.pageBackground(
                    scheme.copy(background = pageFill))
                val actual = NativeReaderTheme.background(instrumentation.targetContext, custom)
                assertTrue(actual is NoiseDrawable)
                actual as NoiseDrawable
                // Public paint bounds include the theme's page-grain intensity, not just fill.
                assertEquals(expected.paintedTextSurface, actual.paintedTextSurface)
                val stale = ReverbDesign.appearance.backdrops.pageBackground(scheme)
                assertNotEquals(stale.paintedTextSurface, actual.paintedTextSurface)
                // Check exact supplied fill independently of asynchronous texture readiness.
                actual.setGrainSeed(null)
                assertSolidFill(pageFill, actual)
                val plain = NativeReaderTheme.background(instrumentation.targetContext,
                    custom.copy(paper = false))
                assertTrue(plain is ColorDrawable)
                assertEquals(pageFill, (plain as ColorDrawable).color)
                assertEquals(controlsBefore, NativeControlStyle(custom.copy(paper = false)).palette)
                assertEquals(0xff123456.toInt(), scheme.background)
                assertEquals(0xff654321.toInt(), scheme.surface)
            }
        }
    }

    @Test fun raisedChromeRetainsForegroundRecipeWithEitherPagePaperPreference() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            for (theme in listOf(AppTheme.LIGHT, AppTheme.DARK)) {
                val resolved = NativeReaderTheme.resolvePalette(
                    AppAppearance(theme, tint = false), false, 30) { 0xffeeeeee.toInt() }
                val custom = resolved.copy(surface = 0xff467384.toInt(), raised = 0xff826346.toInt())
                val expected = AllDocAppearance.foregroundBackground(
                    NativeControlStyle(custom).palette, custom.raised)
                for (paper in listOf(false, true)) {
                    val actual = NativeReaderTheme.background(instrumentation.targetContext,
                        custom.copy(paper = paper), raised = true)
                    assertTrue(actual is NoiseDrawable)
                    actual as NoiseDrawable
                    assertEquals(expected.paintedTextSurface, actual.paintedTextSurface)
                    actual.setGrainSeed(null)
                    assertSolidFill(custom.raised, actual)
                }
            }
        }
    }

    private fun assertSolidFill(expected: Int, drawable: NoiseDrawable) {
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        try {
            drawable.setBounds(0, 0, 4, 4)
            drawable.draw(Canvas(bitmap))
            for (y in 0 until 4) for (x in 0 until 4) assertEquals(expected, bitmap.getPixel(x, y))
        } finally {
            bitmap.recycle()
        }
    }
}
