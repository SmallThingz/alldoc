package app.smallthingz.alldoc.engine

import android.os.CancellationSignal
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.SpannedString
import android.text.TextDirectionHeuristic
import android.text.TextDirectionHeuristics
import android.text.style.CharacterStyle
import android.text.style.ReplacementSpan
import app.smallthingz.alldoc.core.BlockDirection
import app.smallthingz.alldoc.core.InlineDirection
import app.smallthingz.alldoc.core.ParagraphDirection

internal data class EpubParagraphDirection(val start: Int, val end: Int, val direction: BlockDirection)

/** Extra direction controls live only in the layout string and carry zero source width. */
internal class EpubDirectionLayout private constructor(
    val text: CharSequence,
    val canonical: CharSequence,
    private val boundaries: IntArray,
) {
    private val boundaryCount = text.length + 1

    fun sourceOffset(display: Int): Int {
        if (display >= boundaryCount) throw ArrayIndexOutOfBoundsException(display)
        return boundaries[display]
    }

    fun displayStart(source: Int): Int = boundary(boundaries, boundaryCount, source, after = true)
    fun displayEnd(source: Int): Int = boundary(boundaries, boundaryCount, source, after = false)

    fun isSynthetic(display: Int): Boolean {
        if (display >= boundaryCount - 1) throw ArrayIndexOutOfBoundsException(display)
        return boundaries[display] == boundaries[display + 1]
    }

    companion object {
        private const val DEFAULT = '\u2061'
        private const val LTR = '\u2062'
        private const val RTL = '\u2063'
        private const val AUTO = '\u2064'
        private const val EXTRA_LIMIT = 128 * 1024
        private const val PDI = '\u2069'
        private const val PDF = '\u202c'
        private const val FSI = '\u2068'
        internal const val LIMIT_WARNING = "Some EPUB text direction could not be applied."

        // StaticLayout's MeasuredParagraph copies each LF-delimited paragraph to offset zero.
        // These neutral default-ignorable prefixes select the base without adding strong context.
        val heuristic: TextDirectionHeuristic = object : TextDirectionHeuristic {
            override fun isRtl(text: CharSequence, start: Int, count: Int): Boolean =
                direction(if (count > 0) text[start] else null, count) { skip ->
                    TextDirectionHeuristics.FIRSTSTRONG_LTR.isRtl(text, start + skip, count - skip)
                }
            override fun isRtl(text: CharArray, start: Int, count: Int): Boolean =
                direction(if (count > 0) text[start] else null, count) { skip ->
                    TextDirectionHeuristics.FIRSTSTRONG_LTR.isRtl(text, start + skip, count - skip)
                }
        }

        private inline fun direction(marker: Char?, count: Int, firstStrong: (Int) -> Boolean): Boolean = when (marker) {
            LTR -> false
            RTL -> true
            DEFAULT, AUTO -> if (count > 1) firstStrong(1) else false
            else -> if (count > 0) firstStrong(0) else false
        }

        private data class Event(val offset: Int, val index: Int, val opening: Boolean, val kind: InlineDirection)

        fun build(canonical: CharSequence, paragraphs: List<EpubParagraphDirection>, signal: CancellationSignal): EpubDirectionLayout? {
            if (paragraphs.isEmpty()) return null
            val events = ArrayList<Event>()
            var order = 0
            for (p in paragraphs) {
                signal.throwIfCanceled()
                for (run in p.direction.runs) {
                    events += Event(p.start + run.start, order, true, run.kind)
                    events += Event(p.start + run.end, order, false, run.kind)
                    order++
                }
            }
            events.sortWith(compareBy<Event> { it.offset }.thenBy { it.opening }
                .thenBy { if (it.opening) it.index else -it.index })
            val text = StringBuilder(canonical.length)
            val maxOffsets = canonical.length + EXTRA_LIMIT + 1
            var boundaries = IntArray(canonical.length + minOf(EXTRA_LIMIT, 64 + events.size) + 1)
            fun record(source: Int) {
                if (text.length == boundaries.size) {
                    boundaries = boundaries.copyOf(minOf(maxOffsets, boundaries.size + maxOf(64, boundaries.size / 2)))
                }
                boundaries[text.length] = source
            }
            var synthetic = 0
            fun control(ch: Char, offset: Int): Boolean {
                if (synthetic == EXTRA_LIMIT) return false
                synthetic++
                text.append(ch)
                record(offset)
                return true
            }
            fun append(start: Int, end: Int) {
                for (at in start until end) {
                    if (at % 2048 == 0) signal.throwIfCanceled()
                    text.append(canonical[at])
                    record(at + 1)
                }
            }
            fun open(kind: InlineDirection, at: Int): Boolean = when (kind) {
                InlineDirection.LTR -> control('\u2066', at)
                InlineDirection.RTL -> control('\u2067', at)
                InlineDirection.OVERRIDE_LTR -> control(FSI, at) && control('\u202d', at)
                InlineDirection.OVERRIDE_RTL -> control(FSI, at) && control('\u202e', at)
            }
            fun close(kind: InlineDirection, at: Int): Boolean = when (kind) {
                InlineDirection.LTR, InlineDirection.RTL -> control(PDI, at)
                InlineDirection.OVERRIDE_LTR, InlineDirection.OVERRIDE_RTL -> control(PDF, at) && control(PDI, at)
            }
            val active = ArrayList<InlineDirection>()
            fun advance(event: Event) {
                if (event.opening) active.add(event.kind) else check(active.removeAt(active.lastIndex) == event.kind)
            }
            var start = 0
            var paragraphIndex = 0
            var eventIndex = 0
            while (start < canonical.length) {
                signal.throwIfCanceled()
                val breakAt = canonical.indexOf('\n', start)
                val end = if (breakAt < 0) canonical.length else breakAt
                while (eventIndex < events.size && events[eventIndex].offset <= start) advance(events[eventIndex++])
                while (paragraphIndex < paragraphs.size && paragraphs[paragraphIndex].end <= start) paragraphIndex++
                if (start < end) {
                    val base = paragraphs.getOrNull(paragraphIndex)?.takeIf { start >= it.start }?.direction?.base
                    val marker = when (base) {
                        ParagraphDirection.LTR -> LTR
                        ParagraphDirection.RTL -> RTL
                        ParagraphDirection.AUTO_PER_LINE -> AUTO
                        // First-strong is the default. Escape an authored prefix that looks like a marker.
                        else -> if (canonical[start] in DEFAULT..AUTO) DEFAULT else null
                    }
                    if (marker != null && !control(marker, start)) return null
                    if (active.any { !open(it, start) }) return null
                    var cursor = start
                    while (eventIndex < events.size && events[eventIndex].offset < end) {
                        val event = events[eventIndex++]
                        append(cursor, event.offset)
                        val applied = if (event.opening) open(event.kind, event.offset) else close(event.kind, event.offset)
                        if (!applied) return null
                        advance(event)
                        cursor = event.offset
                    }
                    append(cursor, end)
                    for (index in active.indices.reversed()) if (!close(active[index], end)) return null
                }
                // HTML forced line breaks close/reopen markup scopes. Keep the authored LF.
                if (breakAt >= 0) append(end, end + 1)
                start = if (breakAt >= 0) end + 1 else end
            }
            val boundaryCount = text.length + 1
            val offsets = if (boundaries.size == boundaryCount) boundaries else boundaries.copyOf(boundaryCount)
            val styled = SpannableString(text)
            if (canonical is Spanned) canonical.getSpans(0, canonical.length, Any::class.java).forEach { span ->
                signal.throwIfCanceled()
                val left = boundary(offsets, boundaryCount, canonical.getSpanStart(span), after = true)
                val right = boundary(offsets, boundaryCount, canonical.getSpanEnd(span), after = false)
                if (left < right) styled.setSpan(span, left, right, canonical.getSpanFlags(span))
            }
            return EpubDirectionLayout(SpannedString(styled), canonical, offsets)
        }

        /** Insert only display characters. The same boundary map serves selection, search and direction. */
        fun withPictures(canonical: CharSequence, directed: EpubDirectionLayout?,
            pictures: List<Pair<Int, PageBitmapSpan>>, signal: CancellationSignal): EpubDirectionLayout? {
            if (pictures.isEmpty()) return directed
            val original = directed?.text ?: canonical
            val styled = SpannableStringBuilder()
            val offsets = IntArray(original.length + pictures.size * 3 + 1)
            var copied = 0
            fun copy(end: Int) {
                val start = styled.length
                styled.append(original, copied, end)
                for (offset in copied until end) {
                    if (offset % 2048 == 0) signal.throwIfCanceled()
                    offsets[start + offset - copied + 1] = directed?.sourceOffset(offset + 1) ?: (offset + 1)
                }
                copied = end
            }
            fun insert(char: Char, anchor: Int) {
                styled.append(char)
                offsets[styled.length] = anchor
            }
            for ((anchor, span) in pictures) {
                signal.throwIfCanceled()
                // Insert before a paragraph's direction marker, leaving its original prefix on its own line.
                copy(directed?.displayEnd(anchor) ?: anchor)
                if (styled.isNotEmpty() && styled.last() != '\n') insert('\n', anchor)
                val start = styled.length
                insert('\ufffc', anchor)
                styled.setSpan(span, start, start + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (anchor < canonical.length && canonical[anchor] != '\n') insert('\n', anchor)
            }
            copy(original.length)
            if (original is Spanned) {
                var sliceEnd = original.length
                var displayEnd = styled.length
                for (index in pictures.indices.reversed()) {
                    signal.throwIfCanceled()
                    val anchor = pictures[index].first
                    if (index < pictures.lastIndex && anchor == pictures[index + 1].first) continue
                    val cut = directed?.displayEnd(anchor) ?: anchor
                    val afterPictures = displayEnd - (sliceEnd - cut)
                    val beforePictures = boundary(offsets, styled.length + 1, anchor, after = false)
                    // append clips a span on its first slice and skips its identity on later slices.
                    // Set the final ranges after insertion so even inclusive ends stop at the gap.
                    for (style in original.getSpans(cut, cut, CharacterStyle::class.java)) {
                        signal.throwIfCanceled()
                        val from = original.getSpanStart(style)
                        val to = original.getSpanEnd(style)
                        val flags = original.getSpanFlags(style)
                        if (from == to || style is ReplacementSpan ||
                            (flags and Spanned.SPAN_PARAGRAPH) == Spanned.SPAN_PARAGRAPH) continue
                        if (from < cut && styled.getSpanEnd(style) > beforePictures) {
                            styled.setSpan(style, styled.getSpanStart(style), beforePictures, flags)
                        }
                        val length = minOf(to, sliceEnd) - cut
                        if (length <= 0) continue
                        if (from < cut) {
                            styled.setSpan(CharacterStyle.wrap(style), afterPictures, afterPictures + length, flags)
                        } else if (styled.getSpanStart(style) != afterPictures ||
                            styled.getSpanEnd(style) != afterPictures + length) {
                            styled.setSpan(style, afterPictures, afterPictures + length, flags)
                        }
                    }
                    sliceEnd = cut
                    displayEnd = beforePictures
                }
            }
            return EpubDirectionLayout(SpannedString(styled), canonical, offsets)
        }

        private fun boundary(offsets: IntArray, count: Int, source: Int, after: Boolean): Int {
            var left = 0
            var right = count
            while (left < right) {
                val middle = (left + right) ushr 1
                if (offsets[middle] < source || after && offsets[middle] == source) left = middle + 1
                else right = middle
            }
            return if (after) left - 1 else left
        }
    }
}
