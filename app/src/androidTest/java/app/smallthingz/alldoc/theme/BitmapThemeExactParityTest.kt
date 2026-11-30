package app.smallthingz.alldoc.theme

import android.graphics.Bitmap
import android.os.CancellationSignal
import android.os.OperationCanceledException
import app.smallthingz.alldoc.theme.exactbaseline.BitmapTheme as BeforeBitmapTheme
import app.smallthingz.alldoc.theme.exactbaseline.ImageTreatment as BeforeImageTreatment
import app.smallthingz.alldoc.theme.exactbaseline.PixelTheme as BeforePixelTheme
import app.smallthingz.alldoc.theme.exactbaseline.ReadingMode as BeforeReadingMode
import app.smallthingz.alldoc.theme.exactbaseline.ThemeSettings as BeforeThemeSettings
import org.junit.Assert.*
import org.junit.Test

/** The oracle is a separately packaged copy of the saved, unchanged theme implementation. */
class BitmapThemeExactParityTest {
    private fun before(settings: ThemeSettings) = BeforeThemeSettings(
        BeforeReadingMode.valueOf(settings.mode.name), BeforeImageTreatment.valueOf(settings.imageTreatment.name), settings.paperRoughness)

    @Test fun unchangedNeutralKernelsMatchFrozenOracleForEveryAlphaGrayAndFlag() {
        // ORIGINAL and INVERT bypass the palette. HIGH_CONTRAST retains both kernel endpoints.
        val unchangedModes = listOf(ReadingMode.ORIGINAL, ReadingMode.INVERT, ReadingMode.HIGH_CONTRAST)
        for (mode in unchangedModes) {
            val settings = ThemeSettings(mode)
            val original = BeforePixelTheme(before(settings))
            val candidate = PixelTheme(settings)
            for (alpha in 0..255) for (gray in 0..255) for (flags in 0..3) {
                val color = (alpha shl 24) or (gray * 0x010101)
                val dark = flags and 1 != 0
                val preserve = flags and 2 != 0
                val expected = original.color(color, dark, preserve)
                val actual = candidate.color(color, dark, preserve)
                if (expected != actual) fail("Neutral mismatch mode=$mode alpha=$alpha gray=$gray flags=$flags")
            }
            // Include negative weights and the clamped/partial shadow paths beside the shortcut.
            for (alpha in intArrayOf(0, 1, 2, 127, 229, 230, 254, 255)) for (gray in 0..255) {
                val color = (alpha shl 24) or (gray * 0x010101)
                for (shadow in intArrayOf(-7, 0, 1, alpha, 300)) for (flags in 0..3) {
                    assertEquals("Shadow mode=$mode alpha=$alpha gray=$gray shadow=$shadow flags=$flags",
                        original.color(color, flags and 1 != 0, flags and 2 != 0, shadow),
                        candidate.color(color, flags and 1 != 0, flags and 2 != 0, shadow))
                }
            }
        }
    }

    @Test fun priorThemeCanChangePixelsWhileBitmapEntryPointKeepsTheInput() {
        val source = Bitmap.createBitmap(129, 131, Bitmap.Config.ARGB_8888)
        try {
            source.eraseColor(0xfffafafa.toInt())
            val settings = ThemeSettings(ReadingMode.ADAPTIVE)
            val signal = CancellationSignal()
            val baseline = BeforeBitmapTheme.apply(source, before(settings), signal, emptyList())
            try {
                assertNotEquals(source.getPixel(0, 0), baseline.getPixel(0, 0))
                assertSame(source, BitmapTheme.apply(source, settings, signal, emptyList()))
            } finally { if (baseline !== source) baseline.recycle() }
        } finally { source.recycle() }
    }

    @Test fun canceledBaselineAndCandidatePreserveSourceOwnership() {
        val source = fixture(129, 129)
        val generation = source.generationId
        val expected = pixels(source)
        try {
            for (mode in ReadingMode.entries) {
                val settings = ThemeSettings(mode)
                for (baseline in listOf(true, false)) {
                    val signal = CancellationSignal().apply { cancel() }
                    try {
                        val result = if (baseline) BeforeBitmapTheme.apply(source, before(settings), signal, emptyList())
                            else BitmapTheme.apply(source, settings, signal, emptyList())
                        if (result !== source) result.recycle()
                        fail("Canceled apply returned: baseline=$baseline mode=$mode")
                    } catch (_: OperationCanceledException) { }
                    assertFalse(source.isRecycled)
                    assertEquals(generation, source.generationId)
                    assertArrayEquals(expected, pixels(source))
                }
            }
        } finally { source.recycle() }
    }

    private fun pixels(source: Bitmap) = IntArray(source.width * source.height).also {
        source.getPixels(it, 0, source.width, 0, 0, source.width, source.height)
    }

    private fun fixture(width: Int, height: Int, mutable: Boolean = false): Bitmap {
        val values = IntArray(width * height) { index ->
            val x = index % width
            val y = index / width
            val gray = 224 + (x * 31 / width)
            var value = -0x1000000 or (gray * 0x010101)
            // Repeated separated panels admit the same paper/ink pair. Glyphs cross band edges.
            if (x < width * 2 / 3 && y % 48 in 5..39) {
                val paper = if (y / 48 % 3 == 2) 0xff204070.toInt() else 0xff60a0d0.toInt()
                value = paper
                val glyph = x % 160
                val length = when (y / 48 % 9) { 0 -> 1; 1 -> 2; 2 -> 3; 3 -> 7; 4 -> 32; 5 -> 126; 6 -> 127; 7 -> 128; else -> 129 }
                if (y % 48 in 13..30 && glyph in 8 until 8 + length) {
                    val amount = if (y % 48 in 18..20) 128 else when (glyph % 19) { 0 -> 32; 1 -> 128; 2 -> 224; else -> 255 }
                    value = DocumentColors.blend(paper, -1, amount)
                }
                // Short exposed anchors plus an opaque edge exercise both span directions.
                if (y % 48 in 32..34 && glyph in 3..14) value = 0xff202020.toInt()
            }
            if (x in width * 7 / 10 until width * 95 / 100 && y in height * 6 / 10 until height * 9 / 10) {
                value = -0x1000000 or (((x * 13 + y * 5) and 255) shl 16) or
                    (((x * 7 + y * 17) and 255) shl 8) or ((x * 3 + y * 11) and 255)
            }
            value
        }
        return if (mutable) Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            setPixels(values, 0, width, 0, 0, width, height)
        } else Bitmap.createBitmap(values, width, height, Bitmap.Config.ARGB_8888)
    }
}
