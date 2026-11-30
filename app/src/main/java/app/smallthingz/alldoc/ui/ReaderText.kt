package app.smallthingz.alldoc.ui

import java.text.BreakIterator
import java.text.StringCharacterIterator
import java.util.Locale
import app.smallthingz.alldoc.core.MarkdownBlock
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.core.MarkdownKind
import app.smallthingz.alldoc.core.MarkdownText

internal const val MAX_TEXT_CHUNK = 8192

internal fun splitText(text: String, target: Int = 2400, checkCancellation: () -> Unit = {}): List<String> {
    require(target in 8..2400)
    checkCancellation()
    val chunks = ArrayList<String>()
    val boundaries = BreakIterator.getCharacterInstance(Locale.ROOT)
    var start = 0
    while (start < text.length) {
        checkCancellation()
        var end = minOf(start + target, text.length)
        if (end < text.length) {
            var limit = start + minOf(MAX_TEXT_CHUNK, text.length - start)
            if (limit < text.length && text[limit - 1].isHighSurrogate() && text[limit].isLowSurrogate()) limit--
            // Bound ICU as well as layout. Exceptional clusters may break here visually;
            // the backing text, scalar pairs and accumulated source offsets stay intact.
            boundaries.setText(StringCharacterIterator(text, start, limit, start))
            var newline = end
            while (newline >= start && text[newline] != '\n') newline--
            if (newline >= start) end = newline + 1
            if (!boundaries.isBoundary(end)) {
                val boundary = boundaries.preceding(end)
                end = if (boundary > start) boundary else boundaries.following(end).let {
                    if (it == BreakIterator.DONE) limit else it
                }
            }
            if (end > start && end < text.length && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
        }
        chunks.add(text.substring(start, end))
        start = end
    }
    return chunks
}


/** Coalesce frontend pieces using generated table padding's projected one-placeholder cost.
 * Authored glyphs retain the target budget; source chunks retain the 8192-unit ceiling. */
private fun tableTextParts(value: String, start: Int, block: MarkdownBlock?, target: Int,
    check: () -> Unit): List<String> {
    val split = splitText(value, target, check)
    if (block?.kind != MarkdownKind.TABLE || block.tableCells.isEmpty()) return split
    val padding = block.tableCells.zipWithNext().mapNotNull { (left, right) ->
        if (left.row == right.row && left.end < right.start) left.end until right.start else null
    }
    val ends = ArrayList<Int>(split.size)
    var offset = start
    var gap = 0
    var lastCost = 0
    for (part in split) {
        check()
        val end = offset + part.length
        while (gap < padding.size && padding[gap].last < offset) gap++
        val sharedGap = padding.getOrNull(gap)?.let { offset > it.first && offset <= it.last } == true
        var cost = part.length
        var index = gap
        while (index < padding.size && padding[index].first < end) {
            check()
            val overlap = minOf(end, padding[index].last + 1) - maxOf(offset, padding[index].first)
            if (overlap > 0) cost -= overlap - 1
            index++
        }
        val combined = lastCost + cost - if (sharedGap) 1 else 0
        val previousStart = if (ends.size < 2) 0 else ends[ends.lastIndex - 1]
        if (ends.isNotEmpty() && combined <= target && end - start - previousStart <= MAX_TEXT_CHUNK) {
            ends[ends.lastIndex] = end - start
            lastCost = combined
        } else {
            ends += end - start
            lastCost = cost
        }
        offset = end
    }
    var from = 0
    return ends.map { end -> value.substring(from, end).also { from = end } }
}

internal data class ReaderTextChunk(val text: String, val start: Int, val block: MarkdownBlock? = null,
    val generatedSeparatorLength: Int = 0, val endsMarkdownBlock: Boolean = false)

/** One transient source glyph at the left edge of the last panned Markdown block. */
internal data class ReaderHorizontalAnchor(val offset: Int, val fraction: Float)

/** Split large or enlarged text into bounded layout units. */
internal fun readerTextChunks(text: String, markdown: MarkdownDocument?, target: Int,
    checkCancellation: () -> Unit = {}): List<ReaderTextChunk> = buildList {
    fun append(value: String, start: Int, block: MarkdownBlock?, separatorStart: Int = value.length) {
        var offset = 0
        for (part in tableTextParts(value, start, block, target, checkCancellation)) {
            checkCancellation()
            val end = offset + part.length
            val styled = block?.copy(start = start + offset,
                content = MarkdownText(part, block.content.spans.mapNotNull { span ->
                    val from = maxOf(offset, span.start); val to = minOf(end, span.end)
                    if (from < to) span.copy(start = from - offset, end = to - offset) else null
                }), marker = if (offset == 0) block.marker else "", rows = emptyList(),
                level = if (offset > 0 && block.kind == MarkdownKind.TABLE) 0 else block.level)
            val separatorLength = (end - maxOf(offset, separatorStart)).coerceAtLeast(0)
            add(ReaderTextChunk(part, start + offset, styled, separatorLength,
                endsMarkdownBlock = separatorLength > 0 && end == value.length))
            offset = end
        }
    }
    val article = markdown?.texArticleBody
    if (markdown != null && article != null) {
        for (block in markdown.blocks) {
            checkCancellation()
            if (block.mathFenceClosed == true) {
                append(block.content.text, block.start, block)
                continue
            }
            var start = maxOf(block.start, article.first)
            var end = minOf(block.start + block.content.text.length, article.last + 1)
            while (start < end && text[start] in " \t\r\n") start++
            while (end > start && text[end - 1] in " \t\r\n") end--
            if (start < end) append(text.substring(start, end), start, block.copy(kind = MarkdownKind.PARAGRAPH))
        }
    } else if (markdown == null) append(text, 0, null)
    else markdown.blocks.forEachIndexed { index, block ->
        checkCancellation()
        val next = markdown.blocks.getOrNull(index + 1)
        val value = markdown.plainText.substring(block.start, next?.start ?: markdown.plainText.length)
        // Retain the parser's generated boundary before the styled chunk copies replace content.
        val separatorStart = block.content.text.length.takeIf { end ->
            next != null && value.length - end == 2 && value.regionMatches(end, "\n\n", 0, 2)
        } ?: value.length
        append(value, block.start, block, separatorStart)
    }
}

// The next LazyColumn item already starts a new visual line. Keep the source newline
// in chunk offsets, but do not render an additional empty line at that boundary.
internal fun visibleTextChunk(chunk: String, last: Boolean): String =
    if (!last && chunk.endsWith('\n')) chunk.dropLast(1).removeSuffix("\r") else chunk

internal val ReaderTextChunk.hasGeneratedProseSeparator: Boolean
    get() = generatedSeparatorLength > 0 &&
        (block?.kind == MarkdownKind.HEADING || block?.kind == MarkdownKind.PARAGRAPH)

internal fun visibleReaderTextChunk(chunk: ReaderTextChunk, last: Boolean): String =
    if (chunk.hasGeneratedProseSeparator) chunk.text.dropLast(chunk.generatedSeparatorLength)
    else visibleTextChunk(chunk.text, last)

internal fun readerMarkdownSpacingAfterSp(chunk: ReaderTextChunk): Float =
    if (!chunk.endsMarkdownBlock) 0f else when (chunk.block?.kind) {
        MarkdownKind.HEADING -> 16f
        MarkdownKind.PARAGRAPH -> 12f
        else -> 0f
    }

internal fun readerTextSearchOffsets(text: String, query: String, article: IntRange?,
    checkCancellation: () -> Unit = {}): IntArray {
    if (article == null) return searchOffsets(text, query, checkCancellation)
    val matches = searchOffsets(text.substring(article.first, article.last + 1), query, checkCancellation)
    for (index in matches.indices) matches[index] += article.first
    return matches
}

internal fun searchOffsets(text: String, query: String, checkCancellation: () -> Unit = {}): IntArray {
    checkCancellation()
    if (query.isEmpty() || query.length > text.length) return IntArray(0)
    var blank = true
    for (index in query.indices) {
        if (index % 1024 == 0) checkCancellation()
        if (!query[index].isWhitespace()) { blank = false; break }
    }
    if (blank) return IntArray(0)
    val result = IntArray(minOf(10000, text.length / query.length))
    var count = 0
    var start = 0
    var candidates = 0
    while (start <= text.length - query.length && count < result.size) {
        if (candidates++ % 1024 == 0) checkCancellation()
        var matched = 0
        while (matched < query.length) {
            if (matched > 0) checkCancellation()
            var length = minOf(1024, query.length - matched)
            val end = matched + length
            if (end < query.length && query[end - 1].isHighSurrogate() && query[end].isLowSurrogate()) length--
            if (!text.regionMatches(start + matched, query, matched, length, ignoreCase = true)) break
            matched += length
        }
        if (matched == query.length) {
            result[count++] = start
            start += query.length
        } else start++
    }
    checkCancellation()
    return result.copyOf(count)
}

internal fun chunkIndex(starts: IntArray, offset: Int): Int {
    val index = starts.binarySearch(offset)
    return if (index >= 0) index else (-index - 2).coerceAtLeast(0)
}

/** Canonical rows touched by a hit; an exclusive end at the next row does not touch it. */
internal fun searchMatchChunkRange(starts: IntArray, offset: Int, length: Int): IntRange? {
    if (starts.isEmpty() || offset < 0 || length <= 0) return null
    val lastCharacter = (offset.toLong() + length - 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    return chunkIndex(starts, offset)..chunkIndex(starts, lastCharacter)
}

internal val NoTextMatches = IntArray(0)

/** A request owns both its input and offsets; old work cannot navigate a newer query. */
internal class TextSearchRequest(val text: String, val query: String) {
    fun evaluate(checkCancellation: () -> Unit = {}) = TextSearchResult(this, searchOffsets(text, query, checkCancellation))
}

internal class TextSearchResult(private val request: TextSearchRequest, private val offsets: IntArray) {
    fun forRequest(current: TextSearchRequest): IntArray? = if (current === request) offsets else null
}
