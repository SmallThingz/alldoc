package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.TextGraphemes
import java.text.BreakIterator
import java.text.StringCharacterIterator
import java.util.Locale

/** Selection offsets are UTF-16 boundaries in the canonical document text. */
internal fun nativeSelectionBoundary(source: String, offset: Int): Int {
    val safe = offset.coerceIn(0, source.length)
    return if (safe > 0 && safe < source.length &&
        Character.isHighSurrogate(source[safe - 1]) && Character.isLowSurrogate(source[safe])) safe - 1 else safe
}

/** Prepare once on the text worker, retaining full Unicode context across projected/recycled rows. */
internal class NativeSelectionText(val text: String) {
    val graphemes = TextGraphemes(text)
}

/** Accessibility callbacks only search the worker-prepared map; no text scan or source-sized allocation. */
internal fun nativeSelectionGraphemeRange(source: NativeSelectionText, anchor: Int, focus: Int): Pair<Int, Int> {
    require(anchor in 0..source.text.length && focus in 0..source.text.length)
    val graphemes = source.graphemes
    val first = graphemes.floor(minOf(anchor, focus))
    if (anchor == focus) return first to first
    val last = graphemes.ceiling(maxOf(anchor, focus))
    return if (anchor < focus) first to last else last to first
}

/** Touch ranges snap outward in canonical order, including clusters split between displayed rows. */
internal fun nativeSelectionTouchRange(source: NativeSelectionText?, anchor: MarkdownRangePoint,
    focus: MarkdownRangePoint): Pair<MarkdownRangePoint, MarkdownRangePoint>? {
    if (source == null && (anchor.label < 0 || focus.label < 0)) return null
    fun snap(point: MarkdownRangePoint, other: MarkdownRangePoint): MarkdownRangePoint {
        if (point.label >= 0) return point // Diagram labels have their own prepared geometry.
        val prepared = requireNotNull(source)
        require(point.source in 0..prepared.text.length)
        // Equal endpoints both floor, retaining a caret instead of selecting a whole cluster.
        val offset = if (point <= other) prepared.graphemes.floor(point.source)
            else prepared.graphemes.ceiling(point.source)
        return if (offset == point.source) point else point.copy(source = offset)
    }
    return snap(anchor, focus) to snap(focus, anchor)
}

/** Keeps combining marks with word letters without normalizing the canonical text. */
internal fun nativeSelectionWordRange(source: String, offset: Int): IntRange? {
    if (source.isEmpty()) return null
    val point = nativeSelectionBoundary(source, offset.coerceIn(0, source.lastIndex))
    val clusters = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(StringCharacterIterator(source)) }
    fun word(start: Int, end: Int): Boolean {
        val base = Character.codePointAt(source, start)
        // The enclosing keycap turns a digit into a displayed symbol of its own.
        if (base in '0'.code..'9'.code && (start + 1 until end).any { source[it] == '\u20e3' }) return false
        return Character.isLetterOrDigit(base) || base == '_'.code || when (Character.getType(base)) {
            Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(),
            Character.ENCLOSING_MARK.toInt() -> true
            else -> false
        }
    }
    var first = if (clusters.isBoundary(point)) point else clusters.preceding(point)
    var last = clusters.following(first)
    if (word(first, last)) {
        var previous = clusters.preceding(first)
        while (previous in 0 until first && word(previous, first)) {
            first = previous
            previous = clusters.previous()
        }
        var next = clusters.following(last)
        while (next > last && next <= source.length && word(last, next)) {
            last = next
            next = clusters.next()
        }
    }
    return first until last
}

/** Returns null for an empty or oversized selection. */
internal fun nativeSelectionCopy(source: String, anchor: Int, focus: Int, limit: Int): String? {
    if (anchor !in 0..source.length || focus !in 0..source.length || anchor == focus || limit < 0) return null
    val first = minOf(anchor, focus)
    val last = maxOf(anchor, focus)
    if (last - first > limit) return null
    return source.substring(first, last)
}
