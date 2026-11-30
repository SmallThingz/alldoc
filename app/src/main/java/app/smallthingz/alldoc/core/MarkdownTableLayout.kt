package app.smallthingz.alldoc.core

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Absolute canonical ranges, including empty cells, owned by one authored table. */
data class MarkdownTableCell(val row: Int, val column: Int, val start: Int, val end: Int, val header: Boolean)

/** Exact native placeholder width over generated padding or an inserted positioning marker. */
data class MarkdownTableGap(val start: Int, val end: Int, val width: Float,
    val anchorOffset: Float = 0f, val anchorWidth: Float = width)

/**
 * Display-only insertions never enter canonical Copy/search/persistence coordinates.
 * Boundary values are relative to canonicalText; authored controls consume a source unit.
 */
class MarkdownTextProjection(
    val canonicalStart: Int,
    val canonicalText: String,
    val displayText: String,
    sourceBoundaries: IntArray,
    gaps: List<MarkdownTableGap> = emptyList(),
) {
    val gaps: List<MarkdownTableGap> = gaps.toList()
    private val boundaries = sourceBoundaries.copyOf()
    private val glyphs = IntArray(canonicalText.length)
    init {
        require(canonicalStart >= 0 && boundaries.size == displayText.length + 1)
        require(boundaries.first() == 0 && boundaries.last() == canonicalText.length)
        for (index in displayText.indices) {
            val source = boundaries[index]
            when (boundaries[index + 1] - source) {
                0 -> {
                    require(displayText[index] in GENERATED)
                    require(source == 0 || source == canonicalText.length ||
                        !(canonicalText[source - 1].isHighSurrogate() && canonicalText[source].isLowSurrogate()))
                }
                1 -> {
                    require(source in canonicalText.indices && displayText[index] == canonicalText[source])
                    glyphs[source] = index
                }
                else -> throw IllegalArgumentException("Invalid Markdown display mapping")
            }
        }
        require(gaps.all { it.start >= 0 && it.end > it.start && it.end <= displayText.length &&
            it.width.isFinite() && it.width >= 0f && it.width <= 8192f &&
            it.anchorOffset.isFinite() && it.anchorOffset in 0f..8192f &&
            it.anchorWidth.isFinite() && it.anchorWidth in 0f..8192f &&
            it.anchorOffset + it.width <= it.anchorWidth + .01f })
        require(this.gaps.zipWithNext().all { (left, right) -> left.end <= right.start })
    }
    fun sourceBoundary(displayOffset: Int): Int = boundaries[displayOffset.coerceIn(0, displayText.length)]
    fun displayGlyph(sourceOffset: Int): Int =
        if (sourceOffset.coerceAtLeast(0) >= canonicalText.length) displayText.length else glyphs[sourceOffset.coerceAtLeast(0)]
    /** A range excludes inserted controls before its first and after its last authored unit. */
    fun displayRange(start: Int, end: Int): IntRange {
        require(start in 0..end && end <= canonicalText.length)
        val first = displayGlyph(start)
        return if (start == end) first until first else first..glyphs[end - 1]
    }
    companion object {
        const val FSI = '\u2068'
        const val PDI = '\u2069'
        const val POSITION = '\ufffc'
        private val GENERATED = setOf(FSI, PDI, POSITION, '\n')
    }
}

/** Round the cumulative gap advance on each visual line for Android's integer spans. */
internal inline fun MarkdownTextProjection.forEachRoundedGap(roundDown: Boolean = false,
    action: (MarkdownTableGap, Int) -> Unit) {
    var error = 0f
    var previous = 0
    for (gap in gaps) {
        if ((previous until gap.start).any { displayText[it] == '\n' }) error = 0f
        val adjusted = gap.width - error
        val width = (if (roundDown) floor(adjusted).toInt() else adjusted.roundToInt()).coerceAtLeast(0)
        error += width - gap.width
        action(gap, width)
        previous = gap.end
    }
}

/** Shared policy; each renderer supplies advances measured with its actual resolved styles/fonts. */
class MarkdownTableColumns private constructor(val widths: List<Int>, val gap: Int) {
    val totalWidth: Int = widths.sum() + gap * (widths.size - 1).coerceAtLeast(0)
    fun left(column: Int): Int {
        require(column in widths.indices)
        var left = column * gap
        for (index in 0 until column) left += widths[index]
        return left
    }
    companion object {
        fun allocate(preferred: FloatArray, maxWidth: Int, gap: Int, minimumColumnWidth: Int): MarkdownTableColumns {
            require(preferred.size in 1..32 && maxWidth in preferred.size..8192)
            require(preferred.all { it.isFinite() && it >= 0f })
            val count = preferred.size
            val gutter = if (count == 1) 0 else gap.coerceIn(0, (maxWidth - count) / (count - 1))
            val room = maxWidth - gutter * (count - 1)
            val minimum = minimumColumnWidth.coerceIn(1, room / count)
            val wanted = DoubleArray(count) { maxOf(minimum.toDouble(), ceil(preferred[it].toDouble())) }
            val widths = if (wanted.sum() <= room) IntArray(count) { wanted[it].toInt() } else {
                val extra = wanted.sum() - minimum.toDouble() * count
                val remaining = room - minimum * count
                val scaled = DoubleArray(count) { minimum + (wanted[it] - minimum) * remaining / extra }
                val result = IntArray(count) { floor(scaled[it]).toInt() }
                var rest = room - result.sum()
                for (index in scaled.indices.sortedByDescending { scaled[it] - result[it] }) {
                    if (rest-- <= 0) break
                    result[index]++
                }
                result
            }
            return MarkdownTableColumns(widths.toList(), gutter)
        }
    }
}

/** Wrapped native cell-piece lines; offsets are absolute canonical coordinates. */
data class MarkdownTableLine(val start: Int, val end: Int, val width: Float)

/** Keep authored isolates inside the generated cell wrapper without deleting authored controls. */
fun isolateMarkdownCell(canonicalStart: Int, canonicalText: String): MarkdownTextProjection {
    val display = StringBuilder()
    val offsets = ArrayList<Int>()
    offsets += 0
    var source = 0
    var depth = 0
    fun generated(char: Char) { display.append(char); offsets += source }
    generated(MarkdownTextProjection.FSI)
    for (char in canonicalText) {
        if (char == '\n') {
            repeat(depth) { generated(MarkdownTextProjection.PDI) }
            generated(MarkdownTextProjection.PDI)
            display.append(char); offsets += ++source
            depth = 0
            generated(MarkdownTextProjection.FSI)
            continue
        }
        if (char == MarkdownTextProjection.PDI && depth == 0) generated(MarkdownTextProjection.FSI)
        display.append(char); offsets += ++source
        when (char) {
            '\u2066', '\u2067', MarkdownTextProjection.FSI -> depth++
            MarkdownTextProjection.PDI -> if (depth > 0) depth--
        }
    }
    repeat(depth) { generated(MarkdownTextProjection.PDI) }
    generated(MarkdownTextProjection.PDI)
    return MarkdownTextProjection(canonicalStart, canonicalText, display.toString(), offsets.toIntArray())
}


/**
 * Canonical-order flow. Native measurement decides cell wraps; only generated layout units are
 * inserted. A later cell follows the last continuation line, retaining its fixed column origin.
 */
fun projectMarkdownTable(
    canonicalStart: Int,
    canonicalText: String,
    cells: List<MarkdownTableCell>,
    columns: MarkdownTableColumns,
    check: () -> Unit = {},
    wrap: (start: Int, end: Int, width: Int) -> List<MarkdownTableLine>,
): MarkdownTextProjection {
    require(canonicalText.length <= MarkdownDocument.MAX_BLOCK_TEXT)
    val until = canonicalStart + canonicalText.length
    val output = StringBuilder()
    val boundaries = ArrayList<Int>()
    val gaps = ArrayList<MarkdownTableGap>()
    boundaries += 0
    var cursor = canonicalStart
    var x = 0f
    fun original(end: Int) {
        require(end in cursor..until)
        while (cursor < end) {
            output.append(canonicalText[cursor++ - canonicalStart])
            boundaries += cursor - canonicalStart
        }
    }
    fun insert(char: Char) {
        require(cursor == canonicalStart || cursor == until ||
            !(canonicalText[cursor - canonicalStart - 1].isHighSurrogate() &&
                canonicalText[cursor - canonicalStart].isLowSurrogate()))
        output.append(char); boundaries += cursor - canonicalStart
    }
    fun newline() { insert('\n'); x = 0f }
    fun position(target: Float) {
        if (x > target + .5f) newline()
        if (target > x) {
            val at = output.length
            insert(MarkdownTextProjection.POSITION)
            gaps += MarkdownTableGap(at, output.length, target - x)
            x = target
        }
    }
    data class Part(val start: Int, val end: Int, val cell: MarkdownTableCell?, val nextColumn: Int = -1,
        val fullStart: Int = start, val fullEnd: Int = end)
    val parts = ArrayList<Part>()
    cells.forEachIndexed { index, cell ->
        check()
        require(cell.column in columns.widths.indices && cell.start <= cell.end)
        if (cell.end > cell.start && cell.end > canonicalStart && cell.start < until)
            parts += Part(maxOf(cell.start, canonicalStart), minOf(cell.end, until), cell)
        val next = cells.getOrNull(index + 1)
        if (next != null && next.row == cell.row && next.start > cell.end &&
            next.start > canonicalStart && cell.end < until)
            parts += Part(maxOf(cell.end, canonicalStart), minOf(next.start, until), null, next.column, cell.end, next.start)
    }
    for (part in parts) {
        check()
        require(part.start >= cursor)
        while (cursor < part.start) {
            val character = canonicalText[cursor - canonicalStart]
            original(cursor + 1)
            if (character == '\n') x = 0f
        }
        val cell = part.cell
        if (cell == null) {
            require((part.start until part.end).all { canonicalText[it - canonicalStart] in " \t" })
            val target = columns.left(part.nextColumn).toFloat()
            // Canonical padding always occupies the same gutter, even when a frontend chunk
            // begins or ends inside it. Unused cell width is a generated positioning marker.
            val unit = columns.gap.toFloat() / (part.fullEnd - part.fullStart)
            val left = target - columns.gap + (part.start - part.fullStart) * unit
            position(left)
            val at = output.length
            original(part.end)
            val width = (part.end - part.start) * unit
            gaps += MarkdownTableGap(at, output.length, width,
                (part.start - part.fullStart) * unit, columns.gap.toFloat())
            x = left + width
        } else {
            val left = columns.left(cell.column).toFloat()
            val lines = wrap(part.start, part.end, columns.widths[cell.column])
            require(lines.isNotEmpty())
            for ((index, line) in lines.withIndex()) {
                check()
                require(line.start == cursor && line.end in (cursor + 1)..part.end &&
                    line.width.isFinite() && line.width >= 0f &&
                    line.width <= columns.widths[cell.column])
                position(left)
                val authoredBreak = canonicalText[line.end - canonicalStart - 1] == '\n'
                val contentEnd = line.end - if (authoredBreak) 1 else 0
                val isolated = isolateMarkdownCell(cursor, canonicalText.substring(cursor - canonicalStart, contentEnd - canonicalStart))
                for (display in isolated.displayText.indices) {
                    if (isolated.sourceBoundary(display + 1) > isolated.sourceBoundary(display)) original(cursor + 1)
                    else insert(isolated.displayText[display])
                }
                x = left + line.width
                if (authoredBreak) { original(line.end); x = 0f }
                else if (index < lines.lastIndex) newline()
            }
            require(cursor == part.end)
        }
    }
    while (cursor < until) {
        val character = canonicalText[cursor - canonicalStart]
        original(cursor + 1)
        if (character == '\n') x = 0f
    }
    check()
    return MarkdownTextProjection(canonicalStart, canonicalText, output.toString(), boundaries.toIntArray(), gaps)
}

