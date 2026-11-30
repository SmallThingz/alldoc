package app.smallthingz.alldoc.engine

import android.graphics.Path
import android.graphics.RectF
import android.os.CancellationSignal
import android.text.StaticLayout
import java.text.BreakIterator
import java.util.Locale

/** Reuse the renderer's layout and page clip; no second layout or page bitmap is allocated. */
internal fun staticLayoutPageText(layout: StaticLayout, pageWidth: Int, pageHeight: Int, margin: Int,
    top: Int, bottom: Int, signal: CancellationSignal, epubDirection: EpubDirectionLayout? = null,
    continuousSource: Boolean = false): PageText {
    signal.throwIfCanceled()
    require(pageWidth > margin * 2 && pageHeight > margin * 2 && margin >= 0)
    require(top in 0..layout.height && bottom in top..layout.height)
    val clippedBottom = minOf(bottom, top + pageHeight - 2 * margin)
    if (top == clippedBottom || layout.text.isEmpty()) return PageText("", emptyList())
    val firstLine = layout.getLineForVertical(top)
    val lastLine = layout.getLineForVertical(clippedBottom - 1)
    val canonical = epubDirection?.canonical ?: layout.text
    fun sourceOffset(offset: Int) = epubDirection?.sourceOffset(offset) ?: offset
    fun displayStart(offset: Int) = epubDirection?.displayStart(offset) ?: offset
    fun displayEnd(offset: Int) = epubDirection?.displayEnd(offset) ?: offset
    val from = sourceOffset(layout.getLineStart(firstLine))
    val until = sourceOffset(layout.getLineEnd(lastLine).coerceAtMost(layout.text.length))
    var end = minOf(until, from + PageText.MAX_CHARACTERS)
    if (end in 1 until canonical.length && canonical[end - 1].isHighSurrogate() && canonical[end].isLowSurrogate()) end--
    if (end < until) {
        // One complete following scalar lets the standard grapheme matcher decide this boundary,
        // without scanning or copying the rest of an unusually dense page.
        val lookAhead = minOf(until, end + Character.charCount(Character.codePointAt(canonical, end)))
        end = from + TextGraphemes(canonical.subSequence(from, lookAhead).toString()).floor(end - from)
    }
    val text = canonical.subSequence(from, end).toString()
    val words = BreakIterator.getWordInstance(Locale.ROOT).apply { setText(text) }
    val boxes = ArrayList<TextBox>()
    val path = Path()
    val bounds = RectF()
    var available = text.length
    var complete = end == until
    var start = words.first()
    var next = words.next()
    words@ while (next != BreakIterator.DONE) {
        signal.throwIfCanceled()
        // Spaces remain in the copied text but have no independent hit target.
        if ((start until next).any { !text[it].isWhitespace() && !Character.isSpaceChar(text[it]) }) {
            var piece = displayStart(from + start)
            val wordEnd = displayEnd(from + next)
            while (piece < wordEnd) {
                signal.throwIfCanceled()
                val line = layout.getLineForOffset(piece)
                val pieceEnd = minOf(wordEnd, layout.getLineVisibleEnd(line))
                val logicalStart = sourceOffset(piece) - from
                val logicalEnd = sourceOffset(pieceEnd) - from
                if (pieceEnd > piece && logicalEnd > logicalStart) {
                    path.rewind()
                    layout.getSelectionPath(piece, pieceEnd, path)
                    path.computeBounds(bounds, true)
                    val left = (margin + bounds.left).coerceAtLeast(margin.toFloat())
                    val right = (margin + bounds.right).coerceAtMost((pageWidth - margin).toFloat())
                    val boxTop = (margin + bounds.top - top).coerceAtLeast(margin.toFloat())
                    val boxBottom = (margin + bounds.bottom - top).coerceAtMost((margin + clippedBottom - top).toFloat())
                    if (right > left && boxBottom > boxTop) {
                        if (boxes.size == PageText.MAX_BOXES) {
                            available = logicalStart
                            complete = false
                            break@words
                        }
                        boxes.add(TextBox(logicalStart, logicalEnd,
                            left / pageWidth, boxTop / pageHeight, right / pageWidth, boxBottom / pageHeight,
                            resolvedRtl = nativeBoxDirection(layout, piece, pieceEnd, signal, epubDirection)))
                    }
                }
                piece = minOf(wordEnd, layout.getLineEnd(line))
            }
        }
        start = next
        next = words.next()
    }
    val retained = if (available == text.length) text else text.substring(0, available)
    val glyphs = ArrayList<TextBox>()
    val graphemes = TextGraphemes(retained).boundaries
    for (index in 0 until graphemes.lastIndex) {
        signal.throwIfCanceled()
        if (glyphs.size == PageText.MAX_GLYPHS) break // Optional detail never truncates the accepted text.
        val start = graphemes[index]
        val end = graphemes[index + 1]
        if ((start until end).any { retained[it] == '\n' || retained[it] == '\r' }) continue
        val shownStart = displayStart(from + start)
        val shownEnd = displayEnd(from + end)
        path.rewind()
        layout.getSelectionPath(shownStart, shownEnd, path)
        path.computeBounds(bounds, true)
        val left = (margin + bounds.left).coerceAtLeast(margin.toFloat())
        val right = (margin + bounds.right).coerceAtMost((pageWidth - margin).toFloat())
        val boxTop = (margin + bounds.top - top).coerceAtLeast(margin.toFloat())
        val boxBottom = (margin + bounds.bottom - top).coerceAtMost((margin + clippedBottom - top).toFloat())
        if (right > left && boxBottom > boxTop) glyphs.add(TextBox(start, end,
            left / pageWidth, boxTop / pageHeight, right / pageWidth, boxBottom / pageHeight,
            resolvedRtl = nativeBoxDirection(layout, shownStart, shownEnd, signal, epubDirection)))
    }
    signal.throwIfCanceled()
    return PageText(retained, boxes, complete, glyphs, sourceStart = if (continuousSource) from.toLong() else null)
}


// The page slice may begin inside an override/isolate whose opener is on an earlier page.
// Read already-resolved native runs; do not shape or resolve the whole document again.
private fun nativeBoxDirection(layout: StaticLayout, start: Int, end: Int, signal: CancellationSignal,
    epubDirection: EpubDirectionLayout?): Boolean {
    var firstStrong: Boolean? = null
    var resolved: Boolean? = null
    var mixed = false
    var at = start
    var steps = 0
    while (at < end) {
        if (steps++ % 128 == 0) signal.throwIfCanceled()
        if (epubDirection?.isSynthetic(at) == true) { at++; continue }
        val codePoint = Character.codePointAt(layout.text, at)
        if (firstStrong == null) when (Character.getDirectionality(codePoint)) {
            Character.DIRECTIONALITY_LEFT_TO_RIGHT -> firstStrong = false
            Character.DIRECTIONALITY_RIGHT_TO_LEFT, Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> firstStrong = true
        }
        val control = codePoint == 0x061c || codePoint in 0x200e..0x200f ||
            codePoint in 0x202a..0x202e || codePoint in 0x2066..0x2069
        if (!control && !mixed) {
            val rtl = layout.isRtlCharAt(at)
            if (resolved == null) resolved = rtl else if (resolved != rtl) mixed = true
        }
        // An enclosing mixed-run rectangle has no measured internal caret; retain its coarse edges.
        if (mixed && firstStrong != null) return firstStrong
        at += Character.charCount(codePoint)
    }
    return if (mixed) firstStrong ?: false else resolved ?: false
}
