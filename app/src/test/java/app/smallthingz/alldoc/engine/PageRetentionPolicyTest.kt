package app.smallthingz.alldoc.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PageRetentionPolicyTest {
    private data class Image(val rasterMiB: Int, val contextMiB: Int = 0) {
        val bytes = (rasterMiB.toLong() + contextMiB) * 1024 * 1024
    }

    @Test fun repeatedBacktrackingReusesMoreThanTwoHistoryPages() {
        var cached = emptyMap<Int, Image>()
        val rendered = mutableListOf<Int>()
        val originals = mutableMapOf<Int, Image>()
        val route = (0..8).toList() + (8 downTo 0) + (0..8) + (8 downTo 0)
        for (current in route) {
            val wanted = listOf(current, current + 1, current - 1).filter { it in 0..9 }
            // Match the reader's prune-before-render and publish-after-each-render boundaries.
            cached = retainRecentPageImages(wanted, listOf(current), cached,
                cached.keys.toList(), 48L * 1024 * 1024, Image::bytes)
            for (index in wanted) {
                if (index !in cached) {
                    val image = Image(3)
                    rendered += index
                    originals.putIfAbsent(index, image)
                    cached = retainRecentPageImages(wanted, listOf(current), cached + (index to image),
                        cached.keys.toList(), 48L * 1024 * 1024, Image::bytes)
                }
            }
            assertSame(originals[current], cached[current])
            assertTrue(cached.values.sumOf { it.bytes } <= 48L * 1024 * 1024)
            assertTrue(cached.keys.count { it !in wanted } <= 12)
            if (current == 8) assertTrue((0..6).all { it in cached })
        }
        assertEquals((0..9).toList(), rendered)
    }

    @Test fun historyHasATwelvePageCeilingEvenWhenSmallImagesLeaveSpareBytes() {
        val candidates = (0..32).associateWith { Image(1) }
        val wanted = listOf(0, 31, 32)
        val retained = retainRecentPageImages(wanted, listOf(0), candidates,
            (30 downTo 1).toList(), 48L * 1024 * 1024, Image::bytes)
        assertEquals((wanted + (30 downTo 19)).toSet(), retained.keys)
        assertEquals(15, retained.size)
        // Missing wanted images do not donate extra history slots.
        val historyOnly = retainRecentPageImages(wanted, listOf(0), candidates - wanted.toSet(),
            (30 downTo 1).toList(), 48L * 1024 * 1024, Image::bytes)
        assertEquals((30 downTo 19).toList(), historyOnly.keys.toList())
    }

    @Test fun wantedBytesAndContextsWinBeforeHistoryAndOversizedHistoryIsSkipped() {
        val candidates = linkedMapOf(
            9 to Image(8, 1), 8 to Image(5, 1), 7 to Image(1, 1),
            0 to Image(12, 4), 1 to Image(14, 2), 2 to Image(8),
        )
        val retained = retainRecentPageImages(listOf(0, 1, 2), listOf(0, 1), candidates,
            listOf(9, 8, 7), 48L * 1024 * 1024, Image::bytes)
        assertEquals(setOf(0, 1, 2, 8, 7), retained.keys)
        assertEquals(48L * 1024 * 1024, retained.values.sumOf { it.bytes })
        retained.forEach { (index, image) -> assertSame(candidates[index], image) }
    }

    @Test fun publicationAndPrefetchDoNotOverwriteViewingRecency() {
        val candidates = (1..5).associateWith { Image(1) }
        val first = retainRecentPageImages(listOf(3, 4), listOf(3), candidates,
            listOf(1, 2), 48L * 1024 * 1024, Image::bytes)
        assertEquals(listOf(3, 1, 2, 4), first.keys.toList())
        val publishedAgain = retainRecentPageImages(listOf(3, 4), listOf(3), first,
            first.keys.toList(), 48L * 1024 * 1024, Image::bytes)
        assertEquals(first.keys.toList(), publishedAgain.keys.toList())
        val revisited = retainRecentPageImages(listOf(2, 4), listOf(2), first,
            first.keys.toList(), 48L * 1024 * 1024, Image::bytes)
        assertEquals(listOf(2, 3, 1, 4), revisited.keys.toList())
        // Under pressure, page 3 is more useful history than the older viewed page 1.
        val pressured = retainRecentPageImages(listOf(5, 4), listOf(5), revisited + (5 to candidates.getValue(5)),
            revisited.keys.toList(), 4L * 1024 * 1024, Image::bytes)
        assertEquals(listOf(5, 2, 3, 4), pressured.keys.toList())
    }

    @Test fun prunedOrInvalidatedImagesCannotReturnThroughStaleRecency() {
        val oldRecency = listOf(3, 2, 1)
        val current = Image(8)
        val pruned = retainRecentPageImages(listOf(3, 4), listOf(3), mapOf(3 to current),
            oldRecency, 48L * 1024 * 1024, Image::bytes)
        assertEquals(mapOf(3 to current), pruned)
        assertEquals(emptyMap<Int, Image>(), retainRecentPageImages(listOf(3, 4), listOf(3),
            emptyMap<Int, Image>(), oldRecency, 48L * 1024 * 1024, Image::bytes))
    }

    @Test fun historyDoesNotChangeTheExistingOversizedFirstImageException() {
        val candidates = linkedMapOf(9 to 1L, 2 to Long.MAX_VALUE, 3 to 2L)
        assertEquals(mapOf(2 to Long.MAX_VALUE), retainRecentPageImages(listOf(0, 2, 3), listOf(0),
            candidates, listOf(9), 48L * 1024 * 1024, retainedBytes = { it }))
    }

    @Test fun onlyConsideredCandidatesArePreparedOnceAndWeighedAfterPreparation() {
        val candidates = (0..15).associateWith { Image(1, 1) }
        val preparedPages = mutableListOf<Int>()
        val preparedImages = mutableListOf<Image>()
        val weighedImages = mutableListOf<Image>()
        val retained = retainRecentPageImages(listOf(0, 0, 1), listOf(0), candidates,
            listOf(99, 1, 2, 2) + (3..15), 3L * 1024 * 1024,
            retainedBytes = { image -> weighedImages.add(image); image.bytes },
            prepare = { index, image ->
                preparedPages.add(index)
                (if (index == 0) image else image.copy(contextMiB = 0)).also { preparedImages.add(it) }
            })
        // Wanted duplicates, stale IDs and entries beyond twelve history slots do no work.
        assertEquals((0..13).toList(), preparedPages)
        assertEquals(preparedImages.size, weighedImages.size)
        preparedImages.indices.forEach { assertSame(preparedImages[it], weighedImages[it]) }
        assertEquals(listOf(0, 1), retained.keys.toList())
        assertEquals(3L * 1024 * 1024, retained.values.sumOf { it.bytes })
        assertSame(candidates[0], retained[0])
        assertSame(preparedImages[1], retained[1])
        assertEquals(0, retained.getValue(1).contextMiB)
        assertTrue(candidates.values.all { it.contextMiB == 1 })
    }

    @Test fun wantedOrderWinsThenRecencyWithinBothLimits() {
        val candidates = linkedMapOf(
            9 to Image(12, 4),
            8 to Image(10, 1),
            7 to Image(3),
            2 to Image(12),
            1 to Image(12),
        )
        val wanted = listOf(0, 1, 1, 2)
        val retained = retainPageImages(wanted, candidates, 39L * 1024 * 1024, 4, Image::bytes)
        assertEquals(listOf(1, 2, 8, 7), retained.keys.toList())
        assertSame(candidates[8], retained[8])
        val limited = retainPageImages(wanted, candidates, 48L * 1024 * 1024, 3, Image::bytes)
        assertEquals(listOf(1, 2, 9), limited.keys.toList())
    }

    @Test fun firstAvailableImageCanExceedTheByteLimit() {
        val candidates = linkedMapOf(5 to 1L, 2 to Long.MAX_VALUE, 3 to 2L)
        val wanted = listOf(0, 2, 3)
        assertEquals(mapOf(2 to Long.MAX_VALUE), retainPageImages(wanted, candidates, 2, 3) { it })
        assertEquals(emptyMap<Int, Long>(), retainPageImages(wanted, candidates, 2, 0) { it })
    }
}
