package app.smallthingz.alldoc.theme

import app.smallthingz.alldoc.state.AppTheme
import org.junit.Assert.*
import org.junit.Test

class PaperTextureTest {
    @Test fun grainIsStaticBoundedAndLeavesInkAndTransparencyUntouched() {
        val paper = DocumentColors.palette(ThemeSettings(ReadingMode.SEPIA)).background
        val values = HashSet<Int>()
        for (y in 0 until 64) for (x in 0 until 64) {
            assertEquals(paper, PaperTexture.pixel(paper, x, y, 0))
            val grain = PaperTexture.pixel(paper, x, y, 100)
            values += grain
            assertEquals(grain, PaperTexture.pixel(paper, x + 64, y + 64, 100))
            assertEquals(grain, PaperTexture.pixel(paper, x, y, Int.MAX_VALUE))
            assertEquals(255, grain ushr 24)
            for (shift in intArrayOf(0, 8, 16))
                assertTrue(kotlin.math.abs((grain ushr shift and 255) - (paper ushr shift and 255)) <= 10)
            for (color in intArrayOf(0, 0x7ff4ecd8, 0xff332719.toInt(), 0xff157e9e.toInt()))
                assertEquals(color, PaperTexture.pixel(color, x, y, 100))
        }
        assertTrue("Rough paper has visible variation", values.size >= 16)
        assertEquals(0, ThemeSettings(paperRoughness = -1).normalized().paperRoughness)
        assertEquals(100, ThemeSettings(paperRoughness = 1000).normalized().paperRoughness)
        assertEquals(20, ThemeSettings(ReadingMode.SEPIA, ImageTreatment.KEEP).paperRoughness)
    }

    @Test fun darkAndNeutralPaperUseTheirOwnBoundedDeterministicGrain() {
        for (mode in listOf(ReadingMode.ADAPTIVE, ReadingMode.ADAPTIVE_LIGHT)) for (tint in listOf(false, true)) {
            val settings = ThemeSettings(mode, paperRoughness = 100, paper = true, tint = tint)
            val palette = DocumentColors.palette(settings)
            val colors = HashSet<Int>()
            for (y in 0 until 64) for (x in 0 until 64) {
                val pixel = PaperTexture.pixel(palette.background, x, y, 100, palette.background)
                colors += pixel
                assertEquals(pixel, PaperTexture.pixel(palette.background, x + 64, y + 64, 100, palette.background))
                for (shift in intArrayOf(0, 8, 16))
                    assertTrue(kotlin.math.abs((pixel ushr shift and 255) - (palette.background ushr shift and 255)) <= 10)
                assertEquals(palette.foreground, PaperTexture.pixel(palette.foreground, x, y, 100, palette.background))
                assertEquals(0x7fabcdef, PaperTexture.pixel(0x7fabcdef, x, y, 100, palette.background))
                assertTrue(DocumentColors.contrast(palette.foreground, pixel) >= 7.0)
            }
            assertTrue("Paper texture varies around each selected base", colors.size >= 16)
        }
    }

    @Test fun appBrightnessDoesNotOverrideDocumentTreatment() {
        for (systemDark in listOf(false, true)) {
            assertEquals(systemDark, AppTheme.SYSTEM.isDark(systemDark))
            assertFalse(AppTheme.LIGHT.isDark(systemDark))
            assertTrue(AppTheme.DARK.isDark(systemDark))
        }
        val paper = ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, paperRoughness = 37, paper = true, tint = true)
        assertSame(paper, paper.resolved(false))
        assertSame(paper, paper.resolved(true))
        assertEquals(37, paper.copy(mode = ReadingMode.SYSTEM).resolved(true).paperRoughness)
    }
}
