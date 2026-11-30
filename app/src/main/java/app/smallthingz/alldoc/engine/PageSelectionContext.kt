package app.smallthingz.alldoc.engine

import java.io.IOException
import kotlin.math.max

internal class PageSelectionLimitException : IOException("Selection range exceeds limit")

/** A single worker-owned measured window. It never replaces the canonical page text. */
internal class PageSelectionContext(
    val source: PageText,
    val origin: Int,
    val total: Int,
    private val startFrom: Int,
    private val startUntil: Int,
    private val endFrom: Int,
    private val endUntil: Int,
    private val width: Float,
    private val height: Float,
    private val outsideInk: ByteArray,
) {
    init {
        require(origin >= 0 && total >= origin && source.text.length <= total - origin)
        require(startFrom in 0..startUntil && startUntil <= source.text.length &&
            endFrom in 0..endUntil && endUntil <= source.text.length)
        require(width.isFinite() && height.isFinite() && width > 0f && height > 0f)
        require(outsideInk.size == 512)
    }
    // Normalize at extended grapheme boundaries, retaining real shared ligature bounds.
    // Coarse words must never replace the fine endpoint window just because they extend beyond it.
    private val finePage = PageText(source.text, emptyList(), false, source.glyphs)
    private val fine = finePage.selectionBoxes.filter { box ->
        covered(box.start, box.end)
    }
    val complete: Boolean = source.complete && origin == 0 && source.text.length == total

    private fun covered(from: Int, until: Int): Boolean =
        from >= startFrom && until <= startUntil || from >= endFrom && until <= endUntil

    private fun contains(box: TextBox, x: Float, y: Float): Boolean =
        x in box.left..box.right && y in box.top..box.bottom

    /** Unknown overlapping text disqualifies reuse, even when a cached rectangle contains the point. */
    private fun reusable(x: Float, y: Float): Boolean {
        if (!x.isFinite() || !y.isFinite() || x !in 0f..1f || y !in 0f..1f) return false
        val cell = (y * 64).toInt().coerceAtMost(63) * 64 + (x * 64).toInt().coerceAtMost(63)
        return outsideInk[cell ushr 3].toInt() and (1 shl (cell and 7)) == 0 && fine.any { contains(it, x, y) }
    }
    fun reusable(startX: Float, startY: Float, endX: Float, endY: Float): Boolean =
        reusable(startX, startY) && reusable(endX, endY)

    fun selection(startX: Float, startY: Float, endX: Float, endY: Float): PageTextSelection? {
        require(startX.isFinite() && startY.isFinite() && endX.isFinite() && endY.isFinite() &&
            startX in 0f..1f && startY in 0f..1f && endX in 0f..1f && endY in 0f..1f)
        if (fine.isEmpty()) return null
        if (startX == 0f && startY == 0f && endX == 1f && endY == 1f) {
            if (!complete) throw PageSelectionLimitException()
            return selected(0, source.text.length)
        }
        if (startX == endX && startY == endY) {
            val hit = nearestGlyph(startX, startY) ?: return null
            if (hasWhitespace(hit.start, hit.end)) return selected(hit.start, hit.end)
            var from = hit.start
            var until = hit.end
            while (from > 0) {
                val previous = finePage.graphemes.floor(from - 1)
                if (hasWhitespace(previous, from)) break
                from = previous
            }
            while (until < source.text.length) {
                val next = finePage.graphemes.ceiling(until + 1)
                if (hasWhitespace(until, next)) break
                until = next
            }
            val wordBounded = (from > 0 || origin == 0) &&
                (until < source.text.length || origin + source.text.length == total)
            var next = from
            if (wordBounded) for (box in fine) {
                if (box.end <= next) continue
                if (box.start > next || next >= until) break
                next = maxOf(next, box.end)
            }
            return if (wordBounded && next >= until) selected(from, until) else selected(hit.start, hit.end)
        }
        val first = nearestBoundary(startX, startY) ?: return null
        val last = nearestBoundary(endX, endY) ?: return null
        return selected(minOf(first, last), maxOf(first, last))
    }

    private fun hasWhitespace(from: Int, until: Int): Boolean {
        for (index in from until until) if (source.text[index].isWhitespace()) return true
        return false
    }

    private fun distance(box: TextBox, x: Float, y: Float): Float {
        val dx = max(box.left - x, max(x - box.right, 0f)) * width
        val dy = max(box.top - y, max(y - box.bottom, 0f)) * height
        return dx * dx + dy * dy
    }

    private fun nearestGlyph(x: Float, y: Float): TextBox? {
        var closest = Float.POSITIVE_INFINITY
        var center = Float.POSITIVE_INFINITY
        var result: TextBox? = null
        for (box in fine) {
            val next = distance(box, x, y)
            val dx = ((box.left + box.right) * .5f - x) * width
            val dy = ((box.top + box.bottom) * .5f - y) * height
            val middle = dx * dx + dy * dy
            if (next < closest || next == closest && middle < center) {
                closest = next; center = middle; result = box
            }
        }
        return result
    }

    private fun nearestBoundary(x: Float, y: Float): Int? {
        val box = nearestGlyph(x, y) ?: return null
        val rtl = finePage.isRtl(box)
        val start = if (rtl) box.right else box.left
        val end = if (rtl) box.left else box.right
        return if (kotlin.math.abs(start - x) <= kotlin.math.abs(end - x)) box.start else box.end
    }

    private fun queryY(box: TextBox, x: Float, offset: Int): Float {
        val bottom = box.bottom
        if (nearestBoundary(x, bottom) == offset) return bottom
        val interior = (box.top + bottom) * .5f
        // An interior can overlap nearer text too. Use it only with trusted measured
        // coverage that resolves the same local UTF-16 boundary.
        return if (interior > box.top && interior < bottom && reusable(x, interior) &&
            nearestBoundary(x, interior) == offset) interior else bottom
    }

    private fun selected(from: Int, until: Int): PageTextSelection? {
        if (from >= until) return null
        val measured = fine.filter { it.end > from && it.start < until }
        val boxes = ArrayList<TextBox>(measured.size + source.boxes.size)
        boxes.addAll(measured)
        var fineIndex = 0
        for (box in source.boxes) {
            if (box.start < from || box.end > until) continue
            while (fineIndex < measured.size && measured[fineIndex].end <= box.start) fineIndex++
            var covered = box.start
            var cursor = fineIndex
            while (cursor < measured.size && measured[cursor].start <= covered && covered < box.end)
                covered = maxOf(covered, measured[cursor++].end)
            if (covered < box.end) boxes.add(box)
        }
        if (boxes.isEmpty()) return null
        val first = measured.firstOrNull { it.start == from } ?: boxes.minBy { it.start }
        val last = measured.lastOrNull { it.end == until } ?: boxes.maxBy { it.end }
        val startRtl = first.resolvedRtl ?: source.isRtl(first)
        val endRtl = last.resolvedRtl ?: source.isRtl(last)
        val startX = if (startRtl) first.right else first.left
        val endX = if (endRtl) last.left else last.right
        val start = TextBoundary(origin + from, startX, first.bottom, startRtl, queryY(first, startX, from))
        val end = TextBoundary(origin + until, endX, last.bottom, endRtl, queryY(last, endX, until))
        return PageTextSelection(source.text.substring(from, until), boxes.map {
            it.copy(start = it.start - from, end = it.end - from)
        }, start, end, complete)
    }

    companion object {
        /** Reuse an existing complete base receipt; a missing optional glyph range disqualifies it. */
        fun fromPage(source: PageText, width: Float, height: Float): PageSelectionContext? {
            if (!source.complete || source.boxes.isEmpty() || source.glyphs.isEmpty()) return null
            var glyph = 0
            for (word in source.boxes) {
                while (glyph < source.glyphs.size && source.glyphs[glyph].end <= word.start) glyph++
                var covered = word.start
                var cursor = glyph
                while (cursor < source.glyphs.size && source.glyphs[cursor].start <= covered && covered < word.end)
                    covered = maxOf(covered, source.glyphs[cursor++].end)
                if (covered < word.end) return null
            }
            return PageSelectionContext(source, 0, source.text.length, 0, source.text.length,
                0, source.text.length, width, height, ByteArray(512))
        }
    }

}
