package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.PageSearchBounds
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.TextBox
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class PageSearchTest {
    private fun box(start: Int, end: Int, left: Float = .1f, right: Float = .9f) =
        TextBox(start, end, left, .1f, right, .2f, resolvedRtl = false)

    @Test fun laterScanPublicationAndNavigationKeepIndependentFindFailures() {
        val bounds = listOf(PageSearchBounds(.1f, .2f, .4f, .3f))
        val failedHit = NativePageFindState().scanResult("1 / 2+", true, false).locationFailed()
        val finished = failedHit.scanResult("1 / 2", true, false)
        assertTrue(finished.unavailable)
        assertEquals("Unavailable", finished.count)
        val recovered = finished.copy(matchCount = "2 / 2").located(1, bounds, reveal = true)
        assertFalse(recovered.unavailable)
        assertEquals("2 / 2", recovered.count)
        assertEquals(bounds, recovered.boxes)
        assertEquals(1, recovered.page)
        assertEquals(1L, recovered.revision)

        val partial = failedHit.scanResult("1 / 2", true, true)
            .copy(matchCount = "2 / 2").located(1, bounds, reveal = false)
        assertTrue(partial.enabled)
        assertTrue(partial.unavailable)
        assertEquals("Unavailable", partial.count)
        assertEquals(bounds, partial.boxes)
        assertFalse(partial.reveal)
    }

    @Test fun matchesUseExistingCaseInsensitiveNonOverlappingUtf16Offsets() {
        val text = PageText("Caf\u00e9 CAF\u00c9", listOf(box(0, 4), box(5, 9)))
        val result = pageSearchHits(3, text, "caf\u00e9")
        assertEquals(listOf(PageSearchHit(3, 0, 4), PageSearchHit(3, 5, 9)), result.hits)
        assertFalse(result.geometryUnavailable)
        assertEquals(listOf(PageSearchHit(0, 0, 2), PageSearchHit(0, 2, 4)),
            pageSearchHits(0, PageText("aaaaa", listOf(box(0, 5))), "aa").hits)
    }

    @Test fun supplementaryCharactersRetainUtf16Boundaries() {
        val text = PageText("\ud83d\ude00x \ud83d\ude00", listOf(box(0, 3), box(4, 6)))
        assertEquals(listOf(PageSearchHit(2, 0, 2), PageSearchHit(2, 4, 6)),
            pageSearchHits(2, text, "\ud83d\ude00").hits)
    }

    @Test fun remainingBudgetCapsResultsAcrossPages() {
        val text = PageText("a ".repeat(12000), listOf(box(0, 24000)))
        assertEquals(10000, pageSearchHits(0, text, "a", Int.MAX_VALUE).hits.size)
        assertEquals(3, pageSearchHits(5, text, "a", 3).hits.size)
        assertTrue(pageSearchHits(6, text, "a", 0).hits.isEmpty())
    }

    @Test fun blankAndMissingQueriesDoNotRequireGeometry() {
        val text = PageText("visible", emptyList())
        for (query in listOf("", " \n", "missing")) {
            val result = pageSearchHits(0, text, query)
            assertTrue(result.hits.isEmpty())
            assertFalse(result.geometryUnavailable)
        }
    }

    @Test fun absentOrIncompletePageRequestsExplicitFallback() {
        assertTrue(pageSearchHits(0, null, "word").geometryUnavailable)
        val partial = PageText("word", listOf(box(0, 4)), complete = false)
        val result = pageSearchHits(0, partial, "word")
        assertTrue(result.geometryUnavailable)
        assertTrue(result.hits.isEmpty())
        assertTrue(pageSearchHighlight(partial, PageSearchHit(0, 0, 4)).isEmpty())
    }

    @Test fun highlightsKeepMeasuredGlyphClusterWithoutInterpolatingIt() {
        val word = box(0, 6)
        val cluster = box(1, 4, .25f, .7f)
        val text = PageText("office", listOf(word), glyphs = listOf(cluster))
        val hit = PageSearchHit(0, 2, 3)
        assertEquals(listOf(cluster), pageSearchHighlight(text, hit))
        assertFalse(pageSearchHits(0, text, "f").geometryUnavailable)
    }

    @Test fun partialGlyphCoverageUsesActualWholeWordBoxes() {
        val word = box(0, 4)
        val text = PageText("word", listOf(word), glyphs = listOf(box(0, 2, .1f, .4f)))
        assertEquals(listOf(word), pageSearchHighlight(text, PageSearchHit(0, 1, 4)))
        assertFalse(pageSearchHits(0, text, "ord").geometryUnavailable)
    }

    @Test fun spacesBetweenMeasuredWordsDoNotInventConnectorRectangles() {
        val first = box(0, 3, .1f, .3f)
        val second = box(4, 7, .5f, .7f)
        val text = PageText("one two", listOf(second, first))
        val result = pageSearchHits(0, text, "one two")
        assertFalse(result.geometryUnavailable)
        assertEquals(setOf(first, second), pageSearchHighlight(text, result.hits.single()).toSet())
    }

    @Test fun missingVisibleGeometryNeverProducesPartialHighlight() {
        val text = PageText("one two", listOf(box(0, 3)), glyphs = listOf(box(4, 7)))
        val result = pageSearchHits(0, text, "one two")
        assertTrue(result.geometryUnavailable)
        assertEquals(listOf(PageSearchHit(0, 0, 7)), result.hits)
        assertTrue(pageSearchHighlight(text, result.hits.single()).isEmpty())
        val approximate = PageText("word", listOf(box(0, 4).copy(approximateCaret = true)))
        assertTrue(pageSearchHits(0, approximate, "word").geometryUnavailable)
        assertTrue(pageSearchHighlight(approximate, PageSearchHit(0, 0, 4)).isEmpty())
    }

    @Test fun cancellationInterruptsGeometryPreparationAndNoPartialResultEscapes() {
        val text = PageText("needle", List(8192) { box(0, 6) })
        var checks = 0
        try {
            pageSearchHits(0, text, "needle") {
                if (++checks == 20) throw CancellationException("superseded")
            }
            fail("Cancellation must escape")
        } catch (expected: CancellationException) { assertEquals("superseded", expected.message) }
        checks = 0
        try {
            pageSearchHighlight(text, PageSearchHit(0, 0, 6)) {
                if (++checks == 20) throw CancellationException("closed")
            }
            fail("Cancellation must escape")
        } catch (expected: CancellationException) { assertEquals("closed", expected.message) }
    }
}
