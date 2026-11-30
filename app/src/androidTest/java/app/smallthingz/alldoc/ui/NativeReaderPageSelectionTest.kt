package app.smallthingz.alldoc.ui

import android.graphics.PointF
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.TextBox
import org.junit.Assert.*
import org.junit.Test

class NativeReaderPageSelectionTest {
    @Test fun partialRenderedRangesExtendAcrossMeasuredOccurrencesInBothDirections() {
        val a = TextBox(0, 1, .2f, .2f, .4f, .4f)
        val c = TextBox(2, 3, .6f, .2f, .8f, .4f)
        val page = PageText("A\nC", listOf(a, c), complete = false, glyphs = listOf(a, c),
            scope = app.smallthingz.alldoc.engine.PageTextScope.RENDERED_LABELS)
        assertNull(nativePageWordSelection(0, page, PointF(.5f, .3f), PointF(.2f, .2f)))
        val hit = PointF(.25f, .3f)
        val other = PointF(.75f, .3f)
        assertEquals("A\nC", nativePageRangeSelection(0, page, hit, other)?.text)
        assertEquals("A\nC", nativePageRangeSelection(0, page, other, hit)?.text)
        val initial = requireNotNull(nativePageWordSelection(0, page, hit))
        val drag = NativeReaderSelectionDrag(0, initial.start, NativeReaderSelectionHandle.End, false,
            initialSelection = initial, initialPoint = initial.end)
        assertEquals("A\nC", drag.cachedRangeSelection(page, PointF(.85f, .45f))?.text)
        val available = page.copy(complete = true)
        assertEquals("A\nC", nativePageRangeSelection(0, available, hit, other)?.text)
        assertNull(nativePageAllSelection(0, available))
    }

    @Test fun renderedLabelsRequireMeasuredGlyphHitAndPreferLastPaint() {
        val first = TextBox(0, 1, .2f, .2f, .4f, .4f)
        val last = TextBox(2, 3, .3f, .25f, .5f, .45f)
        val page = PageText("A\nB", listOf(first, last), glyphs = listOf(first, last),
            scope = app.smallthingz.alldoc.engine.PageTextScope.RENDERED_LABELS)
        assertNull(nativePageWordSelection(0, page, PointF(.55f, .35f), PointF(.2f, .2f)))
        assertEquals("A", nativePageWordSelection(0, page, PointF(.23f, .31f))?.text)
        val winner = requireNotNull(nativePageWordSelection(0, page, PointF(.35f, .35f)))
        assertEquals("B", winner.text)
        assertEquals(listOf(last), winner.boxes)
        assertFalse(winner.canSelectAll)
        assertNull(nativePageAllSelection(0, page))
    }

    @Test fun hitTestingUsesPagePixelDistanceAndRangePreservesText() {
        val source = PageText("A B", listOf(
            TextBox(0, 1, .10f, .19f, .20f, .21f),
            TextBox(2, 3, .21f, .16f, .25f, .185f),
        ))
        val scale = PointF(600f, 1200f)
        val point = PointF(.22f, .20f)
        val tolerance = PointF(24f / scale.x, 24f / scale.y)
        assertEquals("A", nativePageWordSelection(0, source, point, tolerance, scale)?.text)
        assertEquals("A B", nativePageRangeSelection(0, source, PointF(.23f, .17f), point, scale)?.text)
    }

    @Test fun resolvedDirectionControlsHandlesWithoutChangingCopiedText() {
        for ((text, rtl) in listOf("ABC" to true, "אבג" to false)) {
            val source = PageText(text, listOf(TextBox(0, text.length, .2f, .1f, .8f, .2f, resolvedRtl = rtl)))
            val selection = requireNotNull(nativePageWordSelection(0, source, PointF(.5f, .15f)))
            assertEquals(text, selection.text)
            assertEquals(if (rtl) .8f else .2f, selection.start.x, 0f)
            assertEquals(if (rtl) .2f else .8f, selection.end.x, 0f)
            assertEquals(text, nativePageAllSelection(0, source)?.text)
        }
    }
}
