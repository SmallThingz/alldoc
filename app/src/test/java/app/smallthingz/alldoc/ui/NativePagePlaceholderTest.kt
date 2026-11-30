package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.theme.DocumentColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NativePagePlaceholderTest {
    @Test fun loadingAndFailureInkClearsContrastAcrossActualDarkPapersAndAllNeutralTones() {
        val papers = listOf(0xff181818.toInt(), 0xff211e18.toInt(), -1, 0xff000000.toInt(),
            0xffe5dccb.toInt(), 0xff335577.toInt()) + (0..255).map { 0xff000000.toInt() or (it * 0x010101) }
        for (paper in papers) {
            val ink = nativePagePlaceholderInk(paper)
            assertTrue("Status ink on ${paper.toUInt().toString(16)}", DocumentColors.contrast(ink, paper) >= 4.5)
        }
        assertEquals(-1, nativePagePlaceholderInk(0xff181818.toInt()))
        assertEquals(-1, nativePagePlaceholderInk(0xff211e18.toInt()))
        assertEquals(0xff000000.toInt(), nativePagePlaceholderInk(-1))
    }

    @Test fun wrappingWidthStaysWithinNarrowAndLandscapePanesRegardlessOfTextScale() {
        for (density in listOf(1f, 1.5f, 2f, 3f, 4f)) {
            for (width in listOf(1, 2, 16, 48, 80, 160, 240, 360, 720, 1440)) {
                val bounded = nativePagePlaceholderWidth(width, density)
                assertTrue("Width $width at density $density", bounded in 1..width)
                assertTrue("Inset must leave at least half the pane", bounded >= width / 2)
            }
        }
        // Font scaling changes glyph layout, not the physical wrapping runway.
        assertEquals(128, nativePagePlaceholderWidth(160, 1f))
        assertEquals(96, nativePagePlaceholderWidth(160, 2f))
    }

    @Test fun geometryReservesTranslatedRetryAndCentersADeclaredTextHeight() {
        val top = nativePagePlaceholderTop(40, 220, 48f, 112f, 8)
        assertEquals(120, top)
        val remaining = 220 - top
        val lines = nativePagePlaceholderLineLimit(remaining, 40)
        assertEquals(2, lines)
        val measuredHeight = lines * 40
        val centeredTop = top + (remaining - measuredHeight) / 2
        assertEquals(130, centeredTop)
        assertTrue(centeredTop >= 112 + 8)
        assertTrue(centeredTop + measuredHeight <= 220)
    }

    @Test fun geometryBudgetsOneNominalLineBelowRetryInShortPane() {
        val top = nativePagePlaceholderTop(0, 120, 8f, 56f, 8)
        assertEquals(64, top)
        assertEquals(1, nativePagePlaceholderLineLimit(120 - top, 40))
        assertEquals(3, nativePagePlaceholderLineLimit(120, 40))
        assertEquals(0, nativePagePlaceholderLineLimit(39, 40))
    }

    @Test fun geometryIgnoresOffscreenOrInvalidRetryIntervals() {
        assertEquals(40, nativePagePlaceholderTop(40, 200, null, null, 8))
        assertEquals(40, nativePagePlaceholderTop(40, 200, -20f, 40f, 8))
        assertEquals(40, nativePagePlaceholderTop(40, 200, 200f, 248f, 8))
        assertEquals(40, nativePagePlaceholderTop(40, 200, Float.NaN, 80f, 8))
        assertEquals(40, nativePagePlaceholderTop(40, 200, 90f, 80f, 8))
    }

    @Test fun geometryRoundsPartlyVisibleRetryReservationOutward() {
        assertEquals(57, nativePagePlaceholderTop(20, 120, -10f, 48.25f, 8))
        assertEquals(120, nativePagePlaceholderTop(20, 120, 100f, 148f, 8))
        assertEquals(0, nativePagePlaceholderLineLimit(120 - 120, 40))
    }

    @Test fun arithmeticLineBudgetFitsEveryTestedNominalLineHeight() {
        for (height in 0..480) for (lineHeight in listOf(16, 20, 24, 32, 40, 48, 64)) {
            val lines = nativePagePlaceholderLineLimit(height, lineHeight)
            assertTrue(lines * lineHeight <= height)
            assertTrue((lines + 1) * lineHeight > height)
        }
    }
}
