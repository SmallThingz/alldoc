package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.TextBox

/** Compact logical UTF-16 locations; a result never retains page text or geometry. */
internal sealed interface PageSearchLocation { val page: Int }
internal data class PageSearchHit(override val page: Int, val start: Int, val end: Int) : PageSearchLocation
internal data class NativePageSearchHit(override val page: Int, val id: app.smallthingz.alldoc.engine.NativePageMatchId) : PageSearchLocation

internal fun TextBox.searchBounds() = app.smallthingz.alldoc.engine.PageSearchBounds(left, top, right, bottom)

internal data class PageSearchPageResult(
    val hits: List<PageSearchHit>,
    val geometryUnavailable: Boolean,
)

/** Run on the document worker, releasing this page before reading the next one. */
internal fun pageSearchHits(
    page: Int,
    text: PageText?,
    query: String,
    remaining: Int = 10000,
    checkCancellation: () -> Unit = {},
): PageSearchPageResult {
    require(page >= 0 && remaining >= 0)
    checkCancellation()
    if (text == null || !text.complete) return PageSearchPageResult(emptyList(), true)
    if (remaining == 0) return PageSearchPageResult(emptyList(), false)
    val offsets = searchOffsets(text.text, query, checkCancellation)
    val hits = ArrayList<PageSearchHit>(minOf(offsets.size, remaining, 10000))
    for (index in 0 until minOf(offsets.size, remaining, 10000)) {
        checkCancellation()
        hits.add(PageSearchHit(page, offsets[index], offsets[index] + query.length))
    }
    if (hits.isEmpty()) return PageSearchPageResult(hits, false)
    val glyphs = PageSearchCoverage(text.glyphs, checkCancellation)
    val words = PageSearchCoverage(text.boxes, checkCancellation)
    var unavailable = false
    for (hit in hits) {
        checkCancellation()
        if (!glyphs.covers(text.text, hit.start, hit.end, checkCancellation) &&
            !words.covers(text.text, hit.start, hit.end, checkCancellation)) unavailable = true
    }
    return PageSearchPageResult(hits, unavailable)
}

/** Whole measured clusters may cover a wider span than the match; no rectangle is subdivided. */
internal fun pageSearchHighlight(
    text: PageText?,
    hit: PageSearchHit,
    checkCancellation: () -> Unit = {},
): List<TextBox> {
    checkCancellation()
    if (text == null || !text.complete || hit.page < 0 || hit.start < 0 ||
        hit.end <= hit.start || hit.end > text.text.length) return emptyList()
    for (geometry in listOf(text.glyphs, text.boxes)) {
        val coverage = PageSearchCoverage(geometry, checkCancellation)
        if (!coverage.covers(text.text, hit.start, hit.end, checkCancellation)) continue
        val result = ArrayList<TextBox>()
        for ((index, box) in geometry.withIndex()) {
            if (index % 256 == 0) checkCancellation()
            if (!box.approximateCaret && box.start < hit.end && box.end > hit.start) result.add(box)
        }
        checkCancellation()
        return result
    }
    return emptyList()
}

/** Merge measured logical intervals once, rather than scanning all boxes for every match. */
private class PageSearchCoverage(boxes: List<TextBox>, checkCancellation: () -> Unit) {
    private val starts: IntArray
    private val ends: IntArray

    init {
        val measured = ArrayList<TextBox>(boxes.size)
        for ((index, box) in boxes.withIndex()) {
            if (index % 256 == 0) checkCancellation()
            if (!box.approximateCaret) measured.add(box)
        }
        var comparisons = 0
        measured.sortWith { a, b ->
            if (comparisons++ % 256 == 0) checkCancellation()
            val start = a.start.compareTo(b.start)
            if (start == 0) a.end.compareTo(b.end) else start
        }
        val mergedStarts = IntArray(measured.size)
        val mergedEnds = IntArray(measured.size)
        var count = 0
        for ((index, box) in measured.withIndex()) {
            if (index % 256 == 0) checkCancellation()
            if (count > 0 && box.start <= mergedEnds[count - 1]) {
                mergedEnds[count - 1] = maxOf(mergedEnds[count - 1], box.end)
            } else {
                mergedStarts[count] = box.start
                mergedEnds[count++] = box.end
            }
        }
        starts = mergedStarts.copyOf(count)
        ends = mergedEnds.copyOf(count)
        checkCancellation()
    }

    fun covers(text: String, start: Int, end: Int, checkCancellation: () -> Unit): Boolean {
        var low = 0
        var high = ends.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (ends[middle] <= start) low = middle + 1 else high = middle
        }
        var interval = low
        var cursor = start
        while (cursor < end) {
            checkCancellation()
            if (interval < starts.size && starts[interval] <= cursor) {
                cursor = minOf(end, ends[interval++])
            } else {
                val gapEnd = minOf(end, starts.getOrNull(interval) ?: end)
                while (cursor < gapEnd) {
                    if (cursor % 256 == 0) checkCancellation()
                    if (!text[cursor++].isWhitespace()) return false
                }
            }
        }
        return true
    }
}
