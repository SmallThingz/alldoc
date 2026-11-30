package app.smallthingz.alldoc.ui

import android.graphics.PointF
import android.graphics.RectF
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextSelection
import app.smallthingz.alldoc.engine.TextBoundary
import app.smallthingz.alldoc.engine.TextBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

private operator fun PointF.plus(other: PointF) = PointF(x + other.x, y + other.y)
private operator fun PointF.minus(other: PointF) = PointF(x - other.x, y - other.y)
private operator fun PointF.div(value: Float) = PointF(x / value, y / value)
private fun NativePageGeometry.itemAt(point: PointF) = itemAt(point.x, point.y)
private fun NativePageGeometry.sourceAt(point: PointF) = sourceAt(point.x, point.y)

class NativeReaderPageSelectionParityTest {
    @Test fun paddedWordHitUsesPagePixelDistanceAcrossAspectAndDisplayTransforms() {
        for (transpose in listOf(false, true)) {
            fun axes(point: PointF) = if (transpose) PointF(point.y, point.x) else point
            fun box(start: Int, left: Float, top: Float, right: Float, bottom: Float): TextBox =
                if (transpose) TextBox(start, start + 1, top, left, bottom, right)
                else TextBox(start, start + 1, left, top, right, bottom)
            val source = PageText("A B", listOf(
                box(0, .10f, .19f, .20f, .21f), box(2, .21f, .16f, .25f, .185f)))
            val scale = axes(PointF(600f, 1200f))
            val point = axes(PointF(.22f, .20f))
            val tolerance = PointF(24f / scale.x, 24f / scale.y)
            // A is 12 page pixels away; B is 18, despite its smaller normalized distance.
            for (rotation in 0..3) {
                val transform = NativePageGeometry(RectF(scale.x * .05f, scale.y * .05f,
                    scale.x * .9f, scale.y * .9f), 300f, 600f, 2.5f, rotation)
                val pixels = PointF(point.x * scale.x, point.y * scale.y)
                val roundTrip = transform.sourceAt(transform.itemAt(pixels))
                val hit = PointF(roundTrip.x / scale.x, roundTrip.y / scale.y)
                assertEquals("A", nativePageWordSelection(0, source, hit, tolerance, scale)?.text)
            }
            // The delayed-metadata path must apply the same metric to its initial word.
            val delayed = NativeReaderSelectionDrag(0, point, NativeReaderSelectionHandle.End, queried = false,
                initialPoint = point, wordTolerance = tolerance, distanceScale = scale)
            assertEquals("A", delayed.cachedRangeSelection(source, point)?.text)
        }
    }

    @Test fun cachedRangeAndOffCenterHandlesUsePagePixelDistance() {
        val source = PageText("A B", listOf(
            TextBox(0, 1, .10f, .19f, .20f, .21f), TextBox(2, 3, .21f, .16f, .25f, .185f)))
        val scale = PointF(600f, 1200f)
        val target = PointF(.22f, .20f)
        val press = PointF(.23f, .17f)
        val selected = requireNotNull(nativePageWordSelection(0, source, press, distanceScale = scale))
        assertEquals("B", selected.text)
        assertEquals("A B", nativePageRangeSelection(0, source, press, target, scale)?.text)
        val wordDrag = NativeReaderSelectionDrag(0, press, NativeReaderSelectionHandle.End, queried = false,
            initialSelection = selected, initialPoint = press, wordTolerance = PointF(0f, 0f), distanceScale = scale)
        assertEquals("A B", wordDrag.cachedRangeSelection(source, target)?.text)
        for (moving in NativeReaderSelectionHandle.entries) {
            val endpoint = if (moving == NativeReaderSelectionHandle.Start) selected.start else selected.end
            val fixed = if (moving == NativeReaderSelectionHandle.Start) selected.end else selected.start
            val down = endpoint + PointF(.01f, .01f)
            val drag = NativeReaderSelectionDrag(0, fixed, moving, queried = false,
                initialSelection = selected, initialPoint = down, distanceScale = scale)
            assertSame(selected, drag.cachedRangeSelection(source, down))
            assertEquals("A B", drag.cachedRangeSelection(source, down + (target - endpoint))?.text)
            assertSame(selected, drag.cachedRangeSelection(source, down))
        }
    }

    @Test fun nativeBoxDirectionOverridesPageSliceFallbackWithoutChangingCopy() {
        for ((text, nativeRtl) in listOf("ABC" to true, "אבג" to false,
            "abcאבג" to false, "אבגabc" to true)) {
            val box = TextBox(0, text.length, .2f, .1f, .8f, .2f, resolvedRtl = nativeRtl)
            val source = PageText(text, listOf(box))
            val selected = requireNotNull(nativePageWordSelection(0, source, PointF(.5f, .15f)))
            assertEquals(text, selected.text)
            assertEquals(PointF(if (nativeRtl) .8f else .2f, .2f), selected.start)
            assertEquals(PointF(if (nativeRtl) .2f else .8f, .2f), selected.end)
            assertEquals(text, nativePageAllSelection(0, source)?.text)
        }
        val native = TextBox(0, 3, .1f, .1f, .3f, .2f, resolvedRtl = true)
        val unknown = TextBox(5, 8, .5f, .1f, .8f, .2f)
        val mixed = PageText("ABC \u202eDEF\u202c", listOf(native, unknown))
        assertEquals(PointF(.3f, .2f), requireNotNull(nativePageWordSelection(0, mixed, PointF(.2f, .15f))).start)
        assertEquals(PointF(.8f, .2f), requireNotNull(nativePageWordSelection(0, mixed, PointF(.6f, .15f))).start)
    }


    @Test fun directWordHitWinsOverASmallerNeighborInsideTouchPadding() {
        val text = PageText("Heading x", listOf(
            TextBox(0, 7, .1f, .1f, .8f, .2f),
            TextBox(8, 9, .81f, .19f, .84f, .22f),
        ))

        val selected = nativePageWordSelection(3, text, PointF(.79f, .15f), PointF(.08f, .08f))

        assertEquals("Heading", selected?.text)
        assertEquals(3, selected?.page)
    }

    @Test fun rangeUsesLogicalOffsetsAndPreservesInterveningWhitespace() {
        val text = words()

        val selected = nativePageRangeSelection(0, text, PointF(.15f, .15f), PointF(.85f, .15f))

        assertEquals("one two three", selected?.text)
        assertEquals(PointF(.1f, .2f), selected?.start)
        assertEquals(PointF(.9f, .2f), selected?.end)
        val actual = requireNotNull(selected)
        assertTrue(nativeSelectionContains(actual, PointF(.5f, .15f)))
        assertFalse(nativeSelectionContains(actual, PointF(.5f, .5f)))
    }

    @Test fun cachedRtlWordUsesItsVisualRightAndLeftEdgesForLogicalBoundaries() {
        val text = PageText("\u05d0\u05d1", listOf(TextBox(0, 2, .2f, .1f, .4f, .2f)))

        val selected = nativePageWordSelection(0, text, PointF(.3f, .15f))

        assertEquals(PointF(.4f, .2f), selected?.start)
        assertEquals(PointF(.2f, .2f), selected?.end)
    }

    @Test fun cachedWordEdgesResolveOverridesOutsideTheirInkBoxes() {
        for ((word, control, rtl) in listOf(
            Triple("ABC", '\u202e', true), Triple("אבג", '\u202d', false),
        )) {
            val canonical = "prefix $control$word\u202c tail"
            val source = PageText(canonical, listOf(TextBox(8, 8 + word.length, .2f, .1f, .4f, .2f)))
            val selected = requireNotNull(nativePageWordSelection(0, source, PointF(.3f, .15f)))
            assertEquals(word, selected.text)
            assertEquals(PointF(if (rtl) .4f else .2f, .2f), selected.start)
            assertEquals(PointF(if (rtl) .2f else .4f, .2f), selected.end)
            val down = selected.end + PointF(.01f, .01f)
            val drag = handleDrag(selected, NativeReaderSelectionHandle.End, down)
            assertSame(selected, drag.cachedRangeSelection(source, down))
            val moved = drag.movingEndpoint(down + PointF(.02f, 0f))
            assertEquals(selected.end.x + .02f, moved.x, .000001f)
            assertEquals(selected.end.y, moved.y, .000001f)
            assertSame(selected, drag.cachedRangeSelection(source, down))
        }
    }

    @Test fun cachedDirectionResolvesIsolatesAndResetsAtEveryParagraphBoundary() {
        for (separator in listOf('\n', '\r', '\u0085', '\u2029')) {
            val value = "\u2066\u202eABC\u202c\u2069$separator" + "DEF"
            val source = PageText(value, listOf(
                TextBox(2, 5, .5f, .1f, .8f, .2f),
                TextBox(value.length - 3, value.length, .1f, .3f, .4f, .4f),
            ))
            val overridden = requireNotNull(nativePageWordSelection(0, source, PointF(.6f, .15f)))
            val next = requireNotNull(nativePageWordSelection(0, source, PointF(.2f, .35f)))
            assertEquals(PointF(.8f, .2f), overridden.start)
            assertEquals(PointF(.5f, .2f), overridden.end)
            assertEquals(PointF(.1f, .4f), next.start)
            assertEquals(PointF(.4f, .4f), next.end)
            assertEquals("ABC", overridden.text)
            assertEquals("DEF", next.text)
            val openOverride = PageText("\u202eABC$separator" + "DEF", listOf(
                TextBox(1, 4, .5f, .1f, .8f, .2f), TextBox(5, 8, .1f, .3f, .4f, .4f)))
            val reset = requireNotNull(nativePageWordSelection(0, openOverride, PointF(.2f, .35f)))
            assertEquals(PointF(.1f, .4f), reset.start)
            assertEquals(PointF(.4f, .4f), reset.end)
        }
    }

    @Test fun mixedRunWordBoxesKeepTheirCoarseNoncollapsedEdges() {
        for ((word, rtl) in listOf("abcאבג" to false, "אבגabc" to true,
            "😀אבגabc" to true, "😀abcאבג" to false)) {
            val source = PageText(word, listOf(TextBox(0, word.length, .2f, .1f, .8f, .2f)))
            val selected = requireNotNull(nativePageWordSelection(0, source, PointF(.5f, .15f)))
            assertEquals(word, selected.text)
            assertEquals(PointF(if (rtl) .8f else .2f, .2f), selected.start)
            assertEquals(PointF(if (rtl) .2f else .8f, .2f), selected.end)
            assertTrue(selected.start != selected.end)
        }
    }

    @Test fun cachedAndQueriedPageTextKeepTheSameGeometryAndUtf16Validation() {
        val value = "A😀B"
        val valid = TextBox(1, 3, .1f, .2f, .4f, .5f)
        val boundary = TextBoundary(-1, .1f, .5f)
        for (queried in listOf(false, true)) {
            fun construct(text: String, boxes: List<TextBox>) {
                if (queried) PageTextSelection(text, boxes, boundary, boundary)
                else PageText(text, boxes)
            }
            construct(value, listOf(valid))
            construct("", emptyList())
            for (invalid in listOf(
                valid.copy(start = 2), valid.copy(end = 2), // Either edge inside the supplementary scalar.
                valid.copy(start = -1), valid.copy(end = value.length + 1),
                valid.copy(end = valid.start),
                valid.copy(left = -.01f), valid.copy(right = 1.01f),
                valid.copy(top = Float.NaN), valid.copy(bottom = Float.POSITIVE_INFINITY),
                valid.copy(right = valid.left), valid.copy(bottom = valid.top),
            )) assertThrows(IllegalArgumentException::class.java) { construct(value, listOf(invalid)) }
            // Empty geometry and plain LTR text must still enforce both public budgets.
            assertThrows(IllegalArgumentException::class.java) {
                construct("a".repeat(PageText.MAX_CHARACTERS + 1), emptyList())
            }
            assertThrows(IllegalArgumentException::class.java) {
                construct(value, List(PageText.MAX_BOXES + 1) { valid })
            }
        }
        for (invalid in listOf(boundary.copy(index = -2), boundary.copy(x = Float.NaN),
            boundary.copy(y = 1.01f))) {
            assertThrows(IllegalArgumentException::class.java) {
                PageTextSelection(value, listOf(valid), invalid, boundary)
            }
            assertThrows(IllegalArgumentException::class.java) {
                PageTextSelection(value, listOf(valid), boundary, invalid)
            }
        }
    }

    @Test fun cachedDragReusesSelectionUntilItsLogicalEndpointChanges() {
        val source = words()
        val drag = NativeReaderSelectionDrag(0, PointF(.15f, .15f), NativeReaderSelectionHandle.End, queried = false)

        val first = drag.cachedRangeSelection(source, PointF(.75f, .15f))
        val sameEndpoint = drag.cachedRangeSelection(source, PointF(.85f, .18f))
        val moved = drag.cachedRangeSelection(source, PointF(.5f, .15f))
        val replacement = source.copy()
        val rebuilt = drag.cachedRangeSelection(replacement, PointF(.5f, .15f))

        assertEquals("one two three", first?.text)
        assertSame(first, sameEndpoint)
        assertEquals("one two", moved?.text)
        assertNotSame(first, moved)
        assertNotSame(moved, rebuilt)
        assertSame(replacement, rebuilt?.cachedPage)
    }

    @Test fun selectAllRequiresCompleteCachedGeometry() {
        assertEquals("one two three", nativePageAllSelection(0, words())?.text)
        assertNull(nativePageAllSelection(0, words().copy(complete = false)))
    }

    @Test fun queriedSelectionKeepsCanonicalNormalizedBoundaries() {
        val result = PageTextSelection("two", listOf(TextBox(0, 3, .4f, .1f, .6f, .2f)),
            TextBoundary(200, .6f, .2f, isRtl = true), TextBoundary(203, .4f, .2f, isRtl = true))

        val selected = nativeQueriedPageSelection(7, result)

        assertEquals("two", selected?.text)
        assertEquals(PointF(.6f, .2f), selected?.start)
        assertEquals(PointF(.4f, .2f), selected?.end)
        assertTrue(selected?.queried == true)
        assertTrue(selected?.canSelectAll == true)
        val partial = nativeQueriedPageSelection(7, result.copy(canSelectAll = false))
        assertEquals(selected?.text, partial?.text)
        assertFalse(partial?.canSelectAll == true)
    }

    @Test fun touchingLtrTokenEndHandleKeepsItsLogicalAnchorAndGrabPointF() {
        val source = touchingLtrTokens()
        val selected = requireNotNull(nativePageWordSelection(0, source, PointF(.425f, .15f)))
        val down = selected.end + PointF(.02f, .01f)
        val drag = handleDrag(selected, NativeReaderSelectionHandle.End, down)

        assertEquals(",", selected.text)
        assertSame(selected, drag.cachedRangeSelection(source, down))
        assertEquals(",", drag.cachedRangeSelection(source, down + PointF(0f, .001f))?.text)
        assertEquals(",two", drag.cachedRangeSelection(source, down + PointF(.1f, -.02f))?.text)
    }

    @Test fun touchingLtrTokenStartHandleKeepsUnmovedEndpointButAllowsCrossing() {
        val source = touchingLtrTokens()
        val selected = requireNotNull(nativePageWordSelection(0, source, PointF(.425f, .15f)))
        val down = selected.start + PointF(-.02f, .01f)
        val drag = handleDrag(selected, NativeReaderSelectionHandle.Start, down)

        assertSame(selected, drag.cachedRangeSelection(source, down))
        assertEquals(",", drag.cachedRangeSelection(source, down + PointF(0f, .001f))?.text)
        assertEquals("one,", drag.cachedRangeSelection(source, down + PointF(-.002f, -.02f))?.text)
        assertSame(selected, drag.cachedRangeSelection(source, down))
    }

    @Test fun touchingRtlTokenEndHandleKeepsItsLogicalAnchorAndGrabPointF() {
        val source = touchingRtlTokens()
        val selected = requireNotNull(nativePageWordSelection(0, source, PointF(.5f, .15f)))
        val down = selected.end + PointF(-.02f, .01f)
        val drag = handleDrag(selected, NativeReaderSelectionHandle.End, down)

        assertEquals("גד", selected.text)
        assertSame(selected, drag.cachedRangeSelection(source, down))
        assertEquals("גד", drag.cachedRangeSelection(source, down + PointF(0f, .001f))?.text)
        assertEquals("גדוז", drag.cachedRangeSelection(source, down + PointF(-.1f, -.02f))?.text)
    }

    @Test fun touchingRtlTokenStartHandleKeepsUnmovedEndpointButAllowsCrossing() {
        val source = touchingRtlTokens()
        val selected = requireNotNull(nativePageWordSelection(0, source, PointF(.5f, .15f)))
        val down = selected.start + PointF(.02f, .01f)
        val drag = handleDrag(selected, NativeReaderSelectionHandle.Start, down)

        assertSame(selected, drag.cachedRangeSelection(source, down))
        assertEquals("גד", drag.cachedRangeSelection(source, down + PointF(0f, .001f))?.text)
        assertEquals("אבגד", drag.cachedRangeSelection(source, down + PointF(.002f, -.02f))?.text)
        assertSame(selected, drag.cachedRangeSelection(source, down))
    }

    @Test fun cachedHandleKeepsItsAcceptedLayoutAcrossMetadataEvictionAndReload() {
        val source = touchingLtrTokens()
        val selected = requireNotNull(nativePageWordSelection(0, source, PointF(.425f, .15f)))
        val reloaded = source.copy()
        for (moving in NativeReaderSelectionHandle.entries) {
            val endpoint = if (moving == NativeReaderSelectionHandle.Start) selected.start else selected.end
            val down = endpoint + PointF(if (moving == NativeReaderSelectionHandle.Start) -.02f else .02f, .01f)
            val drag = handleDrag(selected, moving, down)
            assertSame(source, drag.retainedPage)
            for (currentCache in listOf(null, reloaded)) {
                val owned = requireNotNull(drag.retainedPage ?: currentCache)
                assertSame(selected, drag.cachedRangeSelection(owned, down))
                val delta = PointF(if (moving == NativeReaderSelectionHandle.Start) -.1f else .1f, -.02f)
                assertEquals(if (moving == NativeReaderSelectionHandle.Start) "one," else ",two",
                    drag.cachedRangeSelection(owned, down + delta)?.text)
                assertSame(selected, drag.cachedRangeSelection(owned, down))
            }
        }
        // A fresh word drag still resolves from the current metadata rather than the old selection.
        val fresh = NativeReaderSelectionDrag(0, PointF(.425f, .15f), NativeReaderSelectionHandle.End, queried = false,
            initialSelection = selected, initialPoint = PointF(.425f, .15f), wordTolerance = PointF(0f, 0f))
        assertNull(fresh.retainedPage)
        assertSame(reloaded, fresh.cachedRangeSelection(reloaded, PointF(.6f, .15f))?.cachedPage)
    }

    @Test fun handleEndpointIdentityDoesNotCarryIntoAReplacementCachedPage() {
        val source = touchingLtrTokens()
        val selected = requireNotNull(nativePageWordSelection(0, source, PointF(.425f, .15f)))
        val drag = handleDrag(selected, NativeReaderSelectionHandle.Start, selected.start)
        val replacement = source.copy(text = "NEW,TWO")

        val next = requireNotNull(drag.cachedRangeSelection(replacement, selected.start))

        assertSame(replacement, next.cachedPage)
        assertTrue(next.text.contains("NEW"))
        assertFalse(next.text.contains("one"))
    }

    @Test fun queriedHandlePreservesGrabOffsetAndRestoresItsExactInitialRange() {
        val selected = requireNotNull(nativeQueriedPageSelection(4, PageTextSelection("chosen",
            listOf(TextBox(0, 6, .3f, .3f, .7f, .6f)),
            TextBoundary(20, .3f, .6f), TextBoundary(26, .7f, .6f))))
        for (moving in NativeReaderSelectionHandle.entries) {
            val endpoint = if (moving == NativeReaderSelectionHandle.Start) selected.start else selected.end
            val fixed = if (moving == NativeReaderSelectionHandle.Start) selected.end else selected.start
            val down = endpoint + PointF(.015f, .02f)
            val drag = NativeReaderSelectionDrag(4, fixed, moving, queried = true,
                initialSelection = selected, initialPoint = down)
            assertSame(selected, drag.initialSelectionAt(down))
            assertEquals(endpoint, drag.movingEndpoint(down))
            val moved = down + PointF(-.12f, .08f)
            assertNull(drag.initialSelectionAt(moved))
            val actual = drag.movingEndpoint(moved)
            assertEquals(endpoint.x - .12f, actual.x, .000001f)
            assertEquals(endpoint.y + .08f, actual.y, .000001f)
            assertSame("An actual drag must still restore the original range on return", selected,
                drag.initialSelectionAt(down))
            assertEquals(fixed, drag.anchor)
            assertFalse("Handle drags must not be converted into word-range drags", drag.retainQueriedWord(selected))
        }
        val press = PointF(.5f, .45f)
        val word = NativeReaderSelectionDrag(4, press, NativeReaderSelectionHandle.End, queried = true)
        assertNull("A delayed word query has no range to restore yet", word.initialSelectionAt(press))
        assertTrue(word.retainQueriedWord(selected))
        assertEquals(selected.start, word.anchor)
        assertSame("Stationary pointer-up must retain the complete queried word", selected, word.initialSelectionAt(press))
        assertNull("A distinct endpoint must still extend the word", word.initialSelectionAt(press + PointF(.01f, 0f)))
        assertSame("Returning to the press restores the exact accepted word", selected, word.initialSelectionAt(press))
        val withoutIndices = selected.copy(startOffset = -1, endOffset = -1)
        val platformWord = NativeReaderSelectionDrag(4, press, NativeReaderSelectionHandle.End, queried = true)
        assertTrue(platformWord.retainQueriedWord(withoutIndices))
        assertSame("Restoration cannot depend on platform logical indices", withoutIndices, platformWord.initialSelectionAt(press))
        assertFalse(word.retainQueriedWord(selected))
        val inside = PageTextSelection("os", listOf(TextBox(0, 2, .4f, .3f, .5f, .6f)),
            TextBoundary(22, .4f, .6f), TextBoundary(24, .5f, .6f))
        assertEquals(selected.start to selected.end, word.extendQueriedWord(inside))
        val before = inside.copy(start = TextBoundary(18, .2f, .6f))
        assertEquals(PointF(.2f, .6f) to selected.end, word.extendQueriedWord(before))
    }

    @Test fun cachedHandleGrabBeyondPageEndMovesByDisplacementAndRestoresItsRange() {
        val source = PageText("first last", listOf(
            TextBox(0, 5, .2f, .4f, .6f, .5f), TextBox(6, 10, .2f, .9f, .6f, 1f)))
        val selected = requireNotNull(nativePageWordSelection(0, source, PointF(.4f, .95f)))
        val down = selected.start + PointF(.02f, .02f)
        val drag = handleDrag(selected, NativeReaderSelectionHandle.Start, down)

        assertTrue(down.y > 1f)
        assertSame(selected, drag.cachedRangeSelection(source, down))
        assertEquals("first last", drag.cachedRangeSelection(source, down + PointF(0f, -.55f))?.text)
        assertSame(selected, drag.cachedRangeSelection(source, down))
    }

    @Test fun overlappingWordDragRetainsTheChosenHitAndTargetsTheFinger() {
        val source = overlappingWords()
        val press = PointF(.35f, .25f)
        val initial = requireNotNull(nativePageWordSelection(0, source, press))
        assertEquals("small", initial.text)
        val drag = NativeReaderSelectionDrag(0, press, NativeReaderSelectionHandle.End, queried = false,
            initialSelection = initial, initialPoint = press, wordTolerance = PointF(0f, 0f))
        assertSame(initial, drag.cachedRangeSelection(source, press))
        assertEquals("small tail", drag.cachedRangeSelection(source, PointF(.85f, .25f))?.text)
        assertSame(initial, drag.cachedRangeSelection(source, press))
        // The finger has left the small box but remains in the overlapping large box.
        assertEquals("large small", drag.cachedRangeSelection(source, PointF(.41f, .25f))?.text)
    }

    @Test fun delayedWordGeometryUsesTheSameChosenHitBeforeOrAfterPointerRelease() {
        val source = overlappingWords()
        val press = PointF(.35f, .25f)
        val liveDrag = NativeReaderSelectionDrag(0, press, NativeReaderSelectionHandle.End, queried = false,
            initialPoint = press, wordTolerance = PointF(0f, 0f))
        assertEquals("small", liveDrag.cachedRangeSelection(source, press)?.text)
        assertEquals("small tail", liveDrag.cachedRangeSelection(source, PointF(.85f, .25f))?.text)
        val releasedDrag = NativeReaderSelectionDrag(0, press, NativeReaderSelectionHandle.End, queried = false,
            initialPoint = press, wordTolerance = PointF(0f, 0f))
        assertEquals("small tail", releasedDrag.cachedRangeSelection(source, PointF(.85f, .25f))?.text)
        val replacement = source.copy(text = "LARGE SMALL TAIL")
        assertEquals("SMALL", liveDrag.cachedRangeSelection(replacement, press)?.text)
        val miss = NativeReaderSelectionDrag(0, PointF(.95f, .8f), NativeReaderSelectionHandle.End, queried = false,
            initialPoint = PointF(.95f, .8f), wordTolerance = PointF(0f, 0f))
        assertNull(miss.cachedRangeSelection(source, PointF(.85f, .25f)))
    }

    @Test fun croppedDisplayAnchorsKeepLogicalEndpointsAndHandleGrabDisplacement() {
        val source = PageText("visible", listOf(TextBox(0, 7, .2f, .72f, .8f, .82f)))
        val selected = requireNotNull(nativePageWordSelection(0, source, PointF(.5f, .74f)))
        val crop = RectF(100f, 100f, 900f, 770f)
        val displayStart = requireNotNull(nativePageSelectionDisplayAnchor(selected, selected.start, crop, 1000, 1000))
        assertEquals(PointF(200f, 770f), displayStart)
        assertEquals(PointF(800f, 770f), nativePageSelectionDisplayAnchor(selected, selected.end, crop, 1000, 1000))
        assertEquals(PointF(.2f, .82f), selected.start)
        assertEquals(PointF(.8f, .82f), selected.end)
        val down = displayStart / 1000f + PointF(.006f, .008f)
        val drag = handleDrag(selected, NativeReaderSelectionHandle.Start, down)
        assertSame(selected, drag.cachedRangeSelection(source, down))
        val moved = drag.movingEndpoint(down + PointF(.1f, -.1f))
        assertEquals(selected.start.x + .1f, moved.x, .000001f)
        assertEquals(selected.start.y - .1f, moved.y, .000001f)
        assertSame(selected, drag.initialSelectionAt(down))
    }

    @Test fun fullyCroppedAwaySelectionDoesNotAcquireEdgeHandles() {
        val source = PageText("hidden", listOf(TextBox(0, 6, .2f, .72f, .8f, .82f)))
        val selected = requireNotNull(nativePageWordSelection(0, source, PointF(.5f, .74f)))
        for (crop in listOf(RectF(100f, 100f, 900f, 600f), RectF(100f, 820f, 900f, 900f))) {
            assertNull(nativePageSelectionDisplayAnchor(selected, selected.start, crop, 1000, 1000))
            assertNull(nativePageSelectionDisplayAnchor(selected, selected.end, crop, 1000, 1000))
        }
    }

    private fun overlappingWords() = PageText("large small tail", listOf(
        TextBox(0, 5, .1f, .1f, .8f, .5f),
        TextBox(6, 11, .3f, .2f, .4f, .3f),
        TextBox(12, 16, .82f, .2f, .9f, .3f),
    ))

    private fun handleDrag(selected: NativeReaderPageSelection, moving: NativeReaderSelectionHandle, down: PointF) =
        NativeReaderSelectionDrag(selected.page,
            if (moving == NativeReaderSelectionHandle.Start) selected.end else selected.start,
            moving, queried = false, initialSelection = selected, initialPoint = down)

    private fun touchingLtrTokens() = PageText("one,two", listOf(
        TextBox(0, 3, .1f, .1f, .4f, .2f),
        TextBox(3, 4, .4f, .1f, .45f, .2f),
        TextBox(4, 7, .45f, .1f, .75f, .2f),
    ))

    private fun touchingRtlTokens() = PageText("אבגדוז", listOf(
        TextBox(0, 2, .6f, .1f, .8f, .2f),
        TextBox(2, 4, .4f, .1f, .6f, .2f),
        TextBox(4, 6, .2f, .1f, .4f, .2f),
    ))

    private fun words() = PageText("one two three", listOf(
        TextBox(0, 3, .1f, .1f, .3f, .2f),
        TextBox(4, 7, .4f, .1f, .6f, .2f),
        TextBox(8, 13, .7f, .1f, .9f, .2f),
    ))
}
