package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.TextBox
import org.junit.Assert.*
import org.junit.Test

class NativePageSelectionEndpointTest {
    private val start = NativeReaderSelectionHandle.Start
    private val end = NativeReaderSelectionHandle.End
    private fun box(a: Int, b: Int, x: Float = .1f, rtl: Boolean = false) =
        TextBox(a, b, x, .1f, x + .1f, .2f, resolvedRtl = rtl)
    private fun step(page: PageText, a: Int, b: Int, side: NativeReaderSelectionHandle, earlier: Boolean) =
        nativePageEndpointOffset(page, a, b, side, earlier)

    @Test fun coarseWordsMoveOnlyAtMeasuredEdgesAndNeverCrossTheOtherEndpoint() {
        val page = PageText("one two", listOf(box(0, 3), box(4, 7, .5f)))
        assertEquals(3, step(page, 4, 7, start, true))
        assertEquals(0, step(page, 3, 7, start, true))
        assertEquals(3, step(page, 0, 7, start, false))
        assertEquals(4, step(page, 0, 3, end, false))
        assertEquals(7, step(page, 0, 4, end, false))
        assertEquals(4, step(page, 0, 7, end, true))
        assertNull(step(page, 4, 7, start, false))
        assertNull(step(page, 0, 3, end, true))
        assertNull(step(page, 0, 7, start, true))
        assertNull(step(page, 0, 7, end, false))
        assertNull("Never invent offset 1 inside a coarse word", step(page, 1, 7, end, true))
    }

    @Test fun rtlAndVisualPaintOrderDoNotReverseLogicalEarlierLater() {
        val page = PageText("אבג", listOf(box(0, 3, .1f, true)), glyphs = listOf(
            box(2, 3, .1f, true), box(0, 1, .7f, true), box(1, 2, .4f, true)))
        assertEquals(1, step(page, 0, 3, start, false))
        assertEquals(2, step(page, 0, 3, end, true))
        assertEquals(0, step(page, 1, 3, start, true))
        assertEquals(3, step(page, 0, 2, end, false))
    }

    @Test fun combiningEmojiAndZwjGlyphFragmentsStepAcrossWholeGraphemes() {
        for (cluster in listOf("e\u0301", "👍🏽", "🇨🇦", "👨‍👩‍👧‍👦", "✈️", "1️⃣")) {
            val text = "A${cluster}Z"
            val edge = 1 + cluster.length
            // Producer fragments may bisect a grapheme. PageText normalizes them before stepping.
            val fragments = buildList {
                var offset = 0
                while (offset < text.length) {
                    val end = offset + Character.charCount(text.codePointAt(offset))
                    add(box(offset, end, .02f + offset * .02f))
                    offset = end
                }
            }
            val page = PageText(text, listOf(box(0, text.length)), glyphs = fragments)
            assertEquals(1, step(page, 0, text.length, start, false))
            assertEquals(edge, step(page, 1, text.length, start, false))
            assertEquals(1, step(page, 0, edge, end, true))
            assertEquals(edge, step(page, 0, 1, end, false))
            for (inside in 2 until edge) assertNull(step(page, inside, text.length, start, true))
        }
    }

    @Test fun sameRectangleLigatureSlotsDoNotInventMeasuredCaretPositions() {
        val page = PageText("ffi", listOf(box(0, 3)), glyphs = listOf(box(0, 1), box(1, 2), box(2, 3)))
        assertTrue(page.selectionBoxes.all { it.approximateCaret })
        assertNull(step(page, 0, 3, start, false))
        assertNull(step(page, 0, 3, end, true))
    }

    @Test fun ligatureOuterEdgesRemainMeasuredInBothDirections() {
        for ((text, rtl) in listOf("ffiZ" to false, "لاز" to true)) {
            val ligatureEnd = text.lastIndex
            val sharedX = if (rtl) .5f else .1f
            val nextX = if (rtl) .4f else .2f
            val glyphs = (0 until ligatureEnd).map { box(it, it + 1, sharedX, rtl) } +
                box(ligatureEnd, text.length, nextX, rtl)
            val page = PageText(text, listOf(box(0, text.length, rtl = rtl)), glyphs = glyphs)
            assertEquals(glyphs.first().copy(end = ligatureEnd), page.measuredSelectionBoxes.first())
            assertTrue(page.selectionBoxes.take(ligatureEnd).all { it.approximateCaret })
            assertEquals(ligatureEnd, step(page, 0, text.length, start, false))
            assertEquals(0, step(page, ligatureEnd, text.length, start, true))
            assertEquals(ligatureEnd, step(page, 0, text.length, end, true))
            assertEquals(text.length, step(page, 0, ligatureEnd, end, false))
            assertNull(step(page, 1, text.length, start, true))
        }
    }

    @Test fun pageEdgeWhitespaceDoesNotBlockMeasuredSteps() {
        val trailing = PageText("AB\r\n", listOf(box(0, 1), box(1, 2, .2f)))
        assertEquals(1, step(trailing, 0, 4, start, false))
        assertEquals(2, step(trailing, 0, 4, end, true))
        assertNull(step(trailing, 0, 3, start, false))
        val leading = PageText("\r\nAB", listOf(box(2, 3), box(3, 4, .2f)))
        assertEquals(2, step(leading, 0, 4, start, false))
        assertEquals(3, step(leading, 0, 4, end, true))
        assertNull(step(leading, 1, 4, end, true))
        val missingInk = PageText("AB?", trailing.boxes)
        assertNull(step(missingInk, 0, 3, start, false))
    }

    @Test fun partialMissingOrInvalidCoverageNeverAdvertisesMovement() {
        val page = PageText("A B", listOf(box(0, 1), box(2, 3, .5f)))
        assertNull(step(page.copy(complete = false), 0, 3, start, false))
        assertNull(step(PageText("A B", emptyList()), 0, 3, end, true))
        assertNull(step(page, -1, 3, start, false))
        assertNull(step(page, 0, 4, end, true))
        assertNull(step(page, 3, 0, start, false))
        assertNull(step(page, 1, 1, end, false))
        val missingInk = PageText("AB?CD", listOf(box(0, 2), box(3, 5, .5f)))
        assertNull("A complete text receipt cannot invent missing painted geometry",
            step(missingInk, 2, 5, start, false))
        assertNull(step(missingInk, 0, 3, end, true))
    }

    @Test fun newlineAndUnmeasuredInteriorDoNotCreateFractionalSteps() {
        val page = PageText("AB\nCD", listOf(box(0, 2), box(3, 5, .5f)))
        assertEquals(2, step(page, 0, 5, start, false))
        assertEquals(3, step(page, 2, 5, start, false))
        assertEquals(3, step(page, 0, 5, end, true))
        assertEquals(2, step(page, 0, 3, end, true))
    }
}
