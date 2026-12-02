package app.smallthingz.alldoc.ui

import android.graphics.PointF
import android.graphics.RectF
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.TextBox
import org.junit.Assert.*
import org.junit.Test

/** Synthetic geometry tests isolate offsets/gesture math; actual layouts have device witnesses. */
private operator fun PointF.plus(other: PointF) = PointF(x + other.x, y + other.y)
private operator fun PointF.minus(other: PointF) = PointF(x - other.x, y - other.y)
private fun NativePageGeometry.itemAt(point: PointF) = itemAt(point.x, point.y)
private fun NativePageGeometry.sourceAt(point: PointF) = sourceAt(point.x, point.y)

class NativeReaderPageGraphemeSelectionTest {
    private fun latin(): PageText = PageText("ab  cd", listOf(
        TextBox(0, 2, .1f, .1f, .3f, .2f, false),
        TextBox(4, 6, .5f, .1f, .7f, .2f, false),
    ), glyphs = listOf(
        TextBox(0, 1, .1f, .1f, .2f, .2f, false),
        TextBox(1, 2, .2f, .1f, .3f, .2f, false),
        TextBox(2, 3, .3f, .1f, .4f, .2f, false),
        TextBox(3, 4, .4f, .1f, .5f, .2f, false),
        TextBox(4, 5, .5f, .1f, .6f, .2f, false),
        TextBox(5, 6, .6f, .1f, .7f, .2f, false),
    ))

    private fun drag(selection: NativeReaderPageSelection, moving: NativeReaderSelectionHandle, target: PointF,
        down: PointF = (if (moving == NativeReaderSelectionHandle.Start) selection.start else selection.end) + PointF(.013f, .009f),
    ): NativeReaderPageSelection {
        val endpoint = if (moving == NativeReaderSelectionHandle.Start) selection.start else selection.end
        val fixed = if (moving == NativeReaderSelectionHandle.Start) selection.end else selection.start
        val drag = NativeReaderSelectionDrag(0, fixed, moving, false, selection, down,
            distanceScale = PointF(600f, 900f))
        assertSame(selection, drag.cachedRangeSelection(requireNotNull(selection.cachedPage), down))
        return requireNotNull(drag.cachedRangeSelection(requireNotNull(selection.cachedPage), down + target - endpoint))
    }

    @Test fun wordPressCanShrinkEitherHandleToOneCharacterAndExtendThroughAuthoredSpaces() {
        val source = latin()
        val word = requireNotNull(nativePageWordSelection(0, source, PointF(.15f, .15f)))
        assertEquals("ab", word.text)
        val first = drag(word, NativeReaderSelectionHandle.End, PointF(.2f, .2f))
        assertEquals("a", first.text)
        assertEquals(0, first.startOffset)
        assertEquals(1, first.endOffset)
        assertEquals(listOf(0 to 1), first.boxes.map { it.start to it.end })
        assertEquals("b", drag(word, NativeReaderSelectionHandle.Start, PointF(.2f, .2f)).text)
        val extended = drag(first, NativeReaderSelectionHandle.End, PointF(.6f, .2f))
        assertEquals("ab  c", extended.text)
        assertEquals(5, extended.endOffset)
        assertEquals("  ", nativePageRangeSelection(0, source, PointF(.3f, .2f), PointF(.5f, .2f))?.text)
        assertEquals("ab  cd", nativePageAllSelection(0, source)?.text)
    }

    @Test fun offCenterHandleMovementKeepsOneCharacterThroughEveryQuarterTurnCropAndZoom() {
        val source = latin()
        val word = requireNotNull(nativePageWordSelection(0, source, PointF(.15f, .15f)))
        val pixels = PointF(600f, 900f)
        for (rotation in 0..3) {
            val transform = NativePageGeometry(RectF(30f, 45f, 540f, 810f), 300f, 500f, 2.75f, rotation)
            fun roundTrip(value: PointF): PointF {
                val point = transform.sourceAt(transform.itemAt(PointF(value.x * pixels.x, value.y * pixels.y)))
                return PointF(point.x / pixels.x, point.y / pixels.y)
            }
            val target = roundTrip(PointF(.2f, .2f))
            assertEquals("a", drag(word, NativeReaderSelectionHandle.End, target, roundTrip(word.end + PointF(.02f, .01f))).text)
        }
    }

    @Test fun scalarMetadataMergesCombiningEmojiJoinersAndFlagsIntoWholeGraphemes() {
        val clusters = listOf("e\u0301", "😀", "👩‍👩‍👧‍👦", "🇦🇺")
        val value = clusters.joinToString("")
        var offset = 0
        val glyphs = ArrayList<TextBox>()
        clusters.forEachIndexed { index, cluster ->
            var unit = 0
            while (unit < cluster.length) {
                val size = Character.charCount(cluster.codePointAt(unit))
                glyphs.add(TextBox(offset + unit, offset + unit + size,
                    .1f + index * .15f, .1f, .25f + index * .15f, .2f, false))
                unit += size
            }
            offset += cluster.length
        }
        val source = PageText(value, listOf(TextBox(0, value.length, .1f, .1f, .7f, .2f, false)), glyphs = glyphs)
        assertEquals(clusters, source.selectionBoxes.map { source.text.substring(it.start, it.end) })
        clusters.forEachIndexed { index, expected ->
            val selected = requireNotNull(nativePageRangeSelection(0, source,
                PointF(.1f + index * .15f, .15f), PointF(.25f + index * .15f, .15f)))
            assertEquals(expected, selected.text)
            assertFalse(selected.text.first().isLowSurrogate())
            assertFalse(selected.text.last().isHighSurrogate())
        }
        // An older word segmenter may expose the base and combining mark separately.
        val segmented = PageText("e\u0301", listOf(
            TextBox(0, 1, .1f, .1f, .2f, .2f, false),
            TextBox(1, 2, .1f, .1f, .2f, .2f, false),
        ), glyphs = listOf(TextBox(0, 2, .1f, .1f, .2f, .2f, false)))
        assertEquals("e\u0301", nativePageWordSelection(0, segmented, PointF(.15f, .15f))?.text)
        assertEquals(1, segmented.selectionBoxes.size)
    }

    @Test fun rtlHandlesFollowMeasuredLogicalEdgesWhileCopyRemainsLogical() {
        val source = PageText("אבג", listOf(TextBox(0, 3, .2f, .1f, .5f, .2f, true)), glyphs = listOf(
            TextBox(0, 1, .4f, .1f, .5f, .2f, true),
            TextBox(1, 2, .3f, .1f, .4f, .2f, true),
            TextBox(2, 3, .2f, .1f, .3f, .2f, true),
        ))
        val word = requireNotNull(nativePageWordSelection(0, source, PointF(.35f, .15f)))
        val one = drag(word, NativeReaderSelectionHandle.End, PointF(.4f, .2f))
        assertEquals("א", one.text)
        assertEquals(PointF(.5f, .2f), one.start)
        assertEquals(PointF(.4f, .2f), one.end)
        assertEquals("בג", drag(word, NativeReaderSelectionHandle.Start, PointF(.4f, .2f)).text)
    }

    @Test fun coincidentBidiCaretsFollowTheHitGraphemeInEitherRunDirection() {
        // Synthetic measured rectangles, not inferred from the phone's rendered pixels.
        for (rtlFirst in listOf(true, false)) {
            fun x(value: Float) = if (rtlFirst) value else 1f - value
            fun box(start: Int, end: Int, left: Float, right: Float, rtl: Boolean) = TextBox(
                start, end, minOf(x(left), x(right)), .125f, maxOf(x(left), x(right)), .1875f,
                if (rtlFirst) rtl else !rtl)
            val text = if (rtlFirst) "سلام 123" else "ABCD אבג"
            val source = PageText(text, listOf(
                box(0, 4, .6875f, .9375f, true), box(5, 8, .4375f, .625f, false),
            ), glyphs = listOf(
                box(0, 1, .875f, .9375f, true), box(1, 2, .8125f, .875f, true),
                box(2, 3, .75f, .8125f, true), box(3, 4, .6875f, .75f, true),
                box(4, 5, .625f, .6875f, true), box(5, 6, .4375f, .5f, false),
                box(6, 7, .5f, .5625f, false), box(7, 8, .5625f, .625f, false),
            ))
            val scale = PointF(600f, 900f)
            val insideLast = PointF(x(.609375f), .1875f)
            val insideSpace = PointF(x(.640625f), .1875f)
            // The space and last character have coincident carets with different offsets.
            // Containment wins even when the retained offset belongs to the other rectangle.
            assertEquals(8, nativeNearestBoundary(source, insideLast, scale, 5))
            assertEquals(5, nativeNearestBoundary(source, insideSpace, scale, 8))
            val shared = PointF(x(.625f), .1875f)
            assertEquals(5, nativeNearestBoundary(source, shared, scale, 5))
            assertEquals(8, nativeNearestBoundary(source, shared, scale, 8))

            val word = requireNotNull(nativePageWordSelection(0, source, PointF(x(.8125f), .15625f)))
            val extended = drag(word, NativeReaderSelectionHandle.End, insideLast)
            assertEquals(text, extended.text)
            assertEquals(0, extended.startOffset)
            assertEquals(8, extended.endOffset)
            assertEquals(word.start, extended.start)
            assertEquals((0 until 8).map { it to it + 1 }, extended.boxes.map { it.start to it.end })
        }
    }

    @Test fun nearerCaretStillWinsOverContainingGlyphWithFartherEdges() {
        val outer = TextBox(0, 1, .125f, .125f, .875f, .1875f, false)
        val inner = TextBox(2, 3, .5f, .125f, .5625f, .1875f, false)
        val source = PageText("A B", listOf(outer, inner), glyphs = listOf(outer, inner))
        assertEquals(3, nativeNearestBoundary(source, PointF(.625f, .1875f), PointF(600f, 900f), 0))
    }

    @Test fun sharedLigatureBoundsGetExplicitApproximateCaretsInBothLogicalDirections() {
        for ((value, rtl) in listOf("ffi" to false, "لا" to true)) {
            val measured = (value.indices).map { TextBox(it, it + 1, .2f, .1f, .8f, .2f, rtl) }
            val source = PageText(value, listOf(TextBox(0, value.length, .2f, .1f, .8f, .2f, rtl)), glyphs = measured)
            assertTrue(source.glyphs.all { !it.approximateCaret && it.left == .2f && it.right == .8f })
            assertTrue(source.selectionBoxes.all { it.approximateCaret })
            value.forEachIndexed { index, char ->
                val box = source.selectionBoxes[index]
                val start = PointF(if (rtl) box.right else box.left, .15f)
                val end = PointF(if (rtl) box.left else box.right, .15f)
                val selected = requireNotNull(nativePageRangeSelection(0, source, start, end))
                assertEquals(char.toString(), selected.text)
                assertEquals(index, selected.startOffset)
                assertEquals(index + 1, selected.endOffset)
            }
            val word = requireNotNull(nativePageWordSelection(0, source, PointF(.5f, .15f)))
            val first = source.selectionBoxes.first()
            assertEquals(value.take(1), drag(word, NativeReaderSelectionHandle.End,
                PointF(if (rtl) first.left else first.right, .2f)).text)
        }
        // Combining marks share their base's rectangle but remain one grapheme, not two slots.
        val combining = PageText("e\u0301", listOf(TextBox(0, 2, .2f, .1f, .8f, .2f, false)), glyphs = listOf(
            TextBox(0, 1, .2f, .1f, .8f, .2f, false), TextBox(1, 2, .2f, .1f, .8f, .2f, false)))
        assertEquals(1, combining.selectionBoxes.size)
        assertFalse(combining.selectionBoxes.single().approximateCaret)
    }

    @Test fun endpointStepsPreserveExactCopyAndStationaryPageEdge() {
        val source = PageText("e\u0301B\r\n", listOf(TextBox(0, 3, .1f, .1f, .3f, .2f, false)),
            glyphs = listOf(TextBox(0, 2, .1f, .1f, .2f, .2f, false),
                TextBox(2, 3, .2f, .1f, .3f, .2f, false)))
        val all = requireNotNull(nativePageAllSelection(0, source)).copy(endQueryY = .15f)
        assertEquals(source.text, all.text)
        val moved = requireNotNull(nativePageEndpointSelection(all, NativeReaderSelectionHandle.Start, earlier = false))
        assertEquals("B\r\n", moved.text)
        assertEquals(2, moved.startOffset)
        assertEquals(all.endOffset, moved.endOffset)
        assertEquals(all.end, moved.end)
        assertEquals(all.endQueryY, moved.endQueryY, 0f)
        val endMoved = requireNotNull(nativePageEndpointSelection(all, NativeReaderSelectionHandle.End, earlier = true))
        assertEquals("e\u0301B", endMoved.text)
        assertEquals(3, endMoved.endOffset)
    }

    @Test fun endpointStepsAcrossLigaturesUseMeasuredOuterAnchorsAndExactCopy() {
        for ((text, rtl) in listOf("ffiZ" to false, "لاز" to true)) {
            val ligatureEnd = text.lastIndex
            val common = TextBox(0, 1, .3f, .1f, .7f, .2f, rtl)
            val neighbor = common.copy(start = ligatureEnd, end = text.length,
                left = if (rtl) .1f else .7f, right = if (rtl) .3f else .9f)
            val source = PageText(text, listOf(common.copy(end = text.length)), glyphs =
                (0 until ligatureEnd).map { common.copy(start = it, end = it + 1) } + neighbor)
            val all = requireNotNull(nativePageAllSelection(0, source))
            val step = requireNotNull(nativePageEndpointSelection(all, NativeReaderSelectionHandle.Start, earlier = false))
            assertEquals(text.substring(ligatureEnd), step.text)
            assertEquals(ligatureEnd, step.startOffset)
            assertEquals(PointF(if (rtl) neighbor.right else neighbor.left, neighbor.bottom), step.start)
            val reversed = requireNotNull(
                nativePageEndpointSelection(step, NativeReaderSelectionHandle.Start, earlier = true))
            assertEquals(text, reversed.text)
            assertEquals(PointF(if (rtl) common.right else common.left, common.bottom), reversed.start)
            assertEquals(rtl, reversed.startRtl)
        }
    }

    @Test fun optionalDetailLimitDoesNotClaimAPartialWordOrTruncateCopy() {
        val full = latin()
        val bounded = full.copy(glyphs = full.glyphs.take(1))
        assertEquals(full.boxes, bounded.selectionBoxes)
        assertTrue(bounded.complete)
        assertEquals(full.text, nativePageAllSelection(0, bounded)?.text)
        val selected = requireNotNull(nativePageWordSelection(0, bounded, PointF(.15f, .15f)))
        assertEquals("ab", drag(selected, NativeReaderSelectionHandle.End, PointF(.2f, .2f)).text)
        val incomplete = bounded.copy(complete = false)
        assertNull(nativePageAllSelection(0, incomplete))
    }
}
