package app.smallthingz.alldoc.engine

import org.junit.Assert.*
import org.junit.Test

class PageSelectionContextTest {
    private fun context(text: String, glyphs: List<TextBox>, boxes: List<TextBox> = emptyList(),
        origin: Int = 40_000, total: Int = origin + text.length + 400, complete: Boolean = false,
        ranges: IntArray = intArrayOf(0, text.length, 0, text.length), mask: ByteArray = ByteArray(512),
    ) = PageSelectionContext(PageText(text, boxes, complete, glyphs), origin, total,
        ranges[0], ranges[1], ranges[2], ranges[3], 100f, 200f, mask)

    @Test fun densePageContextKeepsGlobalOffsetsAndCopiesIndividualCharactersAfterThePrefix() {
        val text = "xyzabcdefuvw"
        val glyphs = (3 until 9).map { TextBox(it, it + 1, .1f + (it - 3) * .1f, .1f,
            .2f + (it - 3) * .1f, .2f, false) }
        val measured = context(text, glyphs, listOf(TextBox(0, text.length, .05f, .1f, .95f, .2f)),
            ranges = intArrayOf(3, 9, 3, 9))
        val one = requireNotNull(measured.selection(.211f, .15f, .289f, .15f))
        assertEquals("b", one.text)
        assertEquals(40_004, one.start.index)
        assertEquals(40_005, one.end.index)
        assertEquals(listOf(0 to 1), one.boxes.map { it.start to it.end })
        assertFalse(one.canSelectAll)
        assertEquals("b", measured.selection(.25f, .15f, .25f, .15f)?.text)
        assertThrows(PageSelectionLimitException::class.java) { measured.selection(0f, 0f, 1f, 1f) }
        val longWord = " abcdefghi "
        val ends = listOf(1, 2, 8, 9).map { TextBox(it, it + 1, it * .08f, .1f, (it + 1) * .08f, .2f, false) }
        val whole = TextBox(1, 10, .08f, .1f, .8f, .2f, false)
        val partialFine = context(longWord, ends, listOf(whole), ranges = intArrayOf(1, 3, 8, 10))
        val allWord = requireNotNull(partialFine.selection(.081f, .15f, .799f, .15f))
        assertEquals("abcdefghi", allWord.text)
        assertTrue("Fine endpoints must not hide the selected middle of a coarse enclosure",
            allWord.boxes.any { it.start == 0 && it.end == 9 && it.left == whole.left && it.right == whole.right })
    }

    @Test fun completeMeasuredWordsAndExtendedGraphemesKeepOriginalCopyText() {
        val text = " office e\u0301 "
        val glyphs = listOf(
            TextBox(1, 2, .1f, .1f, .2f, .2f, false),
            TextBox(2, 3, .2f, .1f, .5f, .2f, false),
            TextBox(3, 4, .2f, .1f, .5f, .2f, false),
            TextBox(4, 5, .2f, .1f, .5f, .2f, false),
            TextBox(5, 6, .5f, .1f, .6f, .2f, false),
            TextBox(6, 7, .6f, .1f, .7f, .2f, false),
            TextBox(8, 9, .8f, .1f, .9f, .2f, false),
            TextBox(9, 10, .8f, .1f, .9f, .2f, false),
        )
        val measured = context(text, glyphs, origin = 0, total = text.length, complete = true)
        assertEquals("office", measured.selection(.25f, .15f, .25f, .15f)?.text)
        val one = requireNotNull(measured.selection(.201f, .15f, .299f, .15f))
        assertEquals("f", one.text)
        assertTrue(one.boxes.single().approximateCaret)
        assertEquals("e\u0301", measured.selection(.801f, .15f, .899f, .15f)?.text)
        assertEquals(text, measured.selection(0f, 0f, 1f, 1f)?.text)
        assertTrue(measured.selection(0f, 0f, 1f, 1f)?.canSelectAll == true)
        for (separator in listOf(" ", " \u0301")) {
            val words = "abc${separator}def"
            val edges = TextGraphemes(words).boundaries
            val spans = (0 until edges.lastIndex).map { index ->
                TextBox(edges[index], edges[index + 1], .1f + index * .1f, .1f,
                    .2f + index * .1f, .2f, false)
            }
            val spaced = context(words, spans, origin = 0, total = words.length, complete = true)
            assertEquals(separator, spaced.selection(.45f, .15f, .45f, .15f)?.text)
            assertEquals("def", spaced.selection(.55f, .15f, .55f, .15f)?.text)
            assertEquals("abc", spaced.selection(.15f, .15f, .15f, .15f)?.text)
        }
    }

    @Test fun cacheRequiresActualFineHitAndRejectsUnknownOverlappingInk() {
        val text = " abc "
        val glyphs = (1..3).map { TextBox(it, it + 1, .1f * it, .1f, .1f * (it + 1), .2f, false) }
        val clear = context(text, glyphs)
        assertTrue(clear.reusable(.15f, .15f, .35f, .15f))
        assertFalse(clear.reusable(.05f, .15f, .35f, .15f))
        assertFalse(clear.reusable(Float.NaN, .15f, .35f, .15f))
        val mask = ByteArray(512)
        val cell = (.15f * 64).toInt() * 64 + (.15f * 64).toInt()
        mask[cell ushr 3] = (1 shl (cell and 7)).toByte()
        assertFalse(context(text, glyphs, mask = mask).reusable(.15f, .15f, .35f, .15f))
        val clipped = context("e\u0301x", listOf(TextBox(0, 1, .1f, .1f, .2f, .2f, false)),
            ranges = intArrayOf(0, 1, 0, 1))
        assertFalse(clipped.reusable(.15f, .15f, .15f, .15f))
        assertNull(clipped.selection(.15f, .15f, .15f, .15f))
        val longCluster = "a" + "\u0301".repeat(300)
        val boundedCluster = context(longCluster, listOf(TextBox(0, longCluster.length, .1f, .1f, .2f, .2f, false)))
        assertEquals("Whole measured graphemes may fill an expanded partial context",
            longCluster, boundedCluster.selection(.15f, .15f, .15f, .15f)?.text)
        assertTrue(boundedCluster.reusable(.15f, .15f, .15f, .15f))
    }

    @Test fun completeBaseReceiptReusesMeasuredGeometryButExhaustedWordsDoNot() {
        val glyphs = (0..2).map { TextBox(it, it + 1, .1f * (it + 1), .1f, .1f * (it + 2), .2f, false) }
        val page = PageText("abc", listOf(TextBox(0, 3, .1f, .1f, .4f, .2f, false)), true, glyphs)
        val cached = requireNotNull(PageSelectionContext.fromPage(page, 100f, 200f))
        assertEquals("b", cached.selection(.201f, .15f, .299f, .15f)?.text)
        assertNull(PageSelectionContext.fromPage(page.copy(glyphs = glyphs.take(2)), 100f, 200f))
        assertNull(PageSelectionContext.fromPage(page.copy(complete = false), 100f, 200f))
    }

    @Test fun nativeRtlDirectionSurvivesClippedParagraphAndReversedHandleQueries() {
        val text = " אבג "
        val glyphs = listOf(TextBox(1, 2, .5f, .1f, .6f, .2f, true),
            TextBox(2, 3, .4f, .1f, .5f, .2f, true), TextBox(3, 4, .3f, .1f, .4f, .2f, true))
        val measured = context(text, glyphs)
        val one = requireNotNull(measured.selection(.501f, .15f, .599f, .15f))
        assertEquals("א", one.text)
        assertEquals(.6f, one.start.x, 0f)
        assertEquals(.5f, one.end.x, 0f)
        assertTrue(one.start.isRtl)
        val reversed = measured.selection(.599f, .15f, .501f, .15f)
        assertEquals(one, reversed)
    }
}
