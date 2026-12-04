package app.smallthingz.alldoc.engine

import java.text.Bidi

/** Logical UTF-16 text and visual ranges on the unrotated, uncropped page. */
data class TextBox(val start: Int, val end: Int, val left: Float, val top: Float, val right: Float, val bottom: Float,
    /** Optional direction from the renderer's complete paragraph, before page-local clipping. */
    val resolvedRtl: Boolean? = null,
    /** Selection-only fallback inside a measured ligature; raw renderer bounds remain unmodified. */
    val approximateCaret: Boolean = false,
)

/** A native selection endpoint. Index -1 is the platform's point-only sentinel. */
data class TextBoundary(val index: Int, val x: Float, val y: Float, val isRtl: Boolean = false,
    /** Y for re-querying this boundary when the displayed caret lies on a shared line edge. */
    internal val queryY: Float = y,
    /** Unmodified platform PDF direction, retained when a conservative semantic repair applies. */
    val platformIsRtl: Boolean? = null,
)

data class PageTextSelection(val text: String, val boxes: List<TextBox>, val start: TextBoundary, val end: TextBoundary,
    val canSelectAll: Boolean = true,
) {
    init {
        validatePageText(text, boxes)
        require(listOf(start, end).all { it.index >= -1 && it.x.isFinite() && it.y.isFinite() &&
            it.x in 0f..1f && it.y in 0f..1f && it.queryY in 0f..1f }) { "Invalid text selection boundary" }
    }
}

enum class PageTextScope { MEASURED, WHOLE_PAGE,
    /** Emitted diagram labels in renderer-established order. Their bounds follow the owning coordinate space. */
    RENDERED_LABELS,
}

data class PageText(val text: String, val boxes: List<TextBox>, val complete: Boolean = true,
    /** Optional measured shaping-cluster bounds. Never inferred by dividing a word rectangle. */
    val glyphs: List<TextBox> = emptyList(),
    /** WHOLE_PAGE is authored metadata without selection geometry, not visible-crop text. */
    val scope: PageTextScope = PageTextScope.MEASURED,
    val mathStructure: MathSelectionStructure? = null,
    /** UTF-16 start in the owning continuous text. Null for independently authored pages. */
    val sourceStart: Long? = null,
) {
    init {
        require(mathStructure == null || scope == PageTextScope.RENDERED_LABELS)
        require(scope != PageTextScope.WHOLE_PAGE || boxes.isEmpty() && glyphs.isEmpty()) {
            "Whole-page metadata cannot claim measured selection geometry"
        }
        validatePageText(text, boxes)
        require(glyphs.size <= MAX_GLYPHS) { "Page glyphs exceed their selection limit" }
        validatePageText(text, glyphs)
    }

    // PageText is created by selection workers. Resolve each paragraph once, including authored
    // controls outside word boxes; pointer frames only look up a cached box direction.
    private val boxDirections: Map<TextBox, Boolean> = run {
        val geometry = if (glyphs.isEmpty()) boxes else boxes + glyphs
        if (geometry.all { it.resolvedRtl != null } || !Bidi.requiresBidi(text.toCharArray(), 0, text.length))
            return@run emptyMap()
        val levels = ByteArray(text.length)
        var from = 0
        while (from < text.length) {
            var end = from
            while (end < text.length &&
                Character.getDirectionality(text[end].code) != Character.DIRECTIONALITY_PARAGRAPH_SEPARATOR) end++
            if (end > from) {
                val bidi = Bidi(text.substring(from, end), Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT)
                for (at in from until end) levels[at] = bidi.getLevelAt(at - from).toByte()
            }
            from = end + 1
        }
        // Prefix counts make even repeated/overlapping platform bounds linear to prepare.
        val ltr = IntArray(text.length + 1)
        val rtl = IntArray(text.length + 1)
        val nextStrong = IntArray(text.length + 1) { -1 }
        var at = 0
        while (at < text.length) {
            val codePoint = text.codePointAt(at)
            val control = codePoint == 0x061c || codePoint in 0x200e..0x200f ||
                codePoint in 0x202a..0x202e || codePoint in 0x2066..0x2069
            val rightToLeft = levels[at].toInt() and 1 != 0
            val end = at + Character.charCount(codePoint)
            for (unit in at until end) {
                ltr[unit + 1] = ltr[unit] + if (!control && !rightToLeft) 1 else 0
                rtl[unit + 1] = rtl[unit] + if (!control && rightToLeft) 1 else 0
            }
            at = end
        }
        var next = -1
        while (at > 0) {
            val codePoint = text.codePointBefore(at)
            val start = at - Character.charCount(codePoint)
            when (Character.getDirectionality(codePoint)) {
                Character.DIRECTIONALITY_LEFT_TO_RIGHT, Character.DIRECTIONALITY_RIGHT_TO_LEFT,
                Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> next = start
            }
            for (unit in start until at) nextStrong[unit] = next
            at = start
        }
        geometry.asSequence().filter { it.resolvedRtl == null }.associateWith { box ->
            val hasLtr = ltr[box.end] != ltr[box.start]
            val hasRtl = rtl[box.end] != rtl[box.start]
            // A mixed-run enclosing rectangle has no measured internal endpoint. Keep its coarse
            // edge convention rather than collapsing both handles or inventing glyph positions.
            if (hasRtl && !hasLtr) true
            else if (hasLtr && !hasRtl) false
            else {
                val strong = nextStrong[box.start]
                strong in box.start until box.end &&
                    Character.getDirectionality(text.codePointAt(strong)) != Character.DIRECTIONALITY_LEFT_TO_RIGHT
            }
        }
    }

    internal fun isRtl(box: TextBox): Boolean = box.resolvedRtl ?: boxDirections[box] ?: false

    internal val graphemes = TextGraphemes(text)

    /** Fine handles/highlights use whole extended graphemes; unsupported fine spans stay coarse. */
    internal val selectionBoxes: List<TextBox> get() = selectionGeometry.display

    /** Measured edges are available for endpoint actions, including a ligature's outer edges. */
    internal val measuredSelectionBoxes: List<TextBox> get() = selectionGeometry.measured

    private data class SelectionGeometry(val display: List<TextBox>, val measured: List<TextBox>)

    private val selectionGeometry = if (glyphs.isEmpty()) SelectionGeometry(boxes, boxes) else run {
        val merged = LinkedHashMap<Pair<Int, Int>, TextBox>()
        for (glyph in glyphs) {
            val start = graphemes.floor(glyph.start)
            val end = graphemes.ceiling(glyph.end)
            val key = start to end
            val previous = merged[key]
            merged[key] = if (previous == null) glyph.copy(start = start, end = end, resolvedRtl = isRtl(glyph))
            else previous.copy(left = minOf(previous.left, glyph.left), top = minOf(previous.top, glyph.top),
                right = maxOf(previous.right, glyph.right), bottom = maxOf(previous.bottom, glyph.bottom))
        }
        val logicalOrder = compareBy<TextBox>({ it.start }, { it.end })
        val measured = merged.values.sortedWith(logicalOrder)
        val fine = ArrayList<TextBox>(measured.size)
        val ligatures = ArrayList<TextBox>()
        var cluster = 0
        while (cluster < measured.size) {
            val first = measured[cluster]
            var end = cluster + 1
            while (end < measured.size) {
                val next = measured[end]
                if (measured[end - 1].end != next.start || first.left != next.left || first.right != next.right ||
                    first.top != next.top || first.bottom != next.bottom || first.resolvedRtl != next.resolvedRtl) break
                end++
            }
            val count = end - cluster
            if (count > 1 && (cluster until end).none { measured[it].approximateCaret }) {
                ligatures.add(first.copy(end = measured[end - 1].end))
            }
            for (index in cluster until end) {
                val part = measured[index]
                if (count == 1) fine.add(part) else {
                    // The layout exposes one ligature rectangle, with no independent internal carets.
                    // Equal grapheme slots are an explicit hit/highlight approximation confined to that
                    // measured cluster. This runs after combining/ZWJ normalization, never per UTF-16 unit.
                    val slot = if (isRtl(first)) end - 1 - index else index - cluster
                    val width = first.right - first.left
                    fine.add(part.copy(left = first.left + width * slot / count,
                        right = first.left + width * (slot + 1) / count, approximateCaret = true))
                }
            }
            cluster = end
        }
        val fallback = ArrayList<TextBox>()
        var first = 0
        for (word in boxes.sortedBy { it.start }) {
            val start = graphemes.floor(word.start)
            val end = graphemes.ceiling(word.end)
            while (first < fine.size && fine[first].end <= start) first++
            var until = first
            var covered = start
            while (until < fine.size && fine[until].start <= covered && covered < end) {
                covered = maxOf(covered, fine[until++].end)
            }
            if (covered < end) fallback.add(word.copy(start = start, end = end, resolvedRtl = isRtl(word)))
        }
        // A bounded producer may stop inside a word. Keep that whole word coarse, without
        // publishing a misleading partial fine range. Fine spaces retain their measured advances.
        fun outsideFallback(parts: List<TextBox>): List<TextBox> {
            if (fallback.isEmpty()) return parts
            var coarse = 0
            return parts.filter { part ->
                while (coarse < fallback.size && fallback[coarse].end <= part.start) coarse++
                coarse == fallback.size || fallback[coarse].start >= part.end
            }
        }
        val display = (outsideFallback(fine) + fallback).sortedWith(logicalOrder)
        val endpoints = if (ligatures.isEmpty()) display else
            (display.filterNot { it.approximateCaret } + outsideFallback(ligatures)).sortedWith(logicalOrder)
        SelectionGeometry(display, endpoints)
    }

    companion object {
        const val MAX_CHARACTERS = 131_072
        const val MAX_BOXES = 32_768
        const val MAX_GLYPHS = 8192
    }
}

/** Shared validation does not prepare cached-page bidi state for queried platform selections. */
private fun validatePageText(text: String, boxes: List<TextBox>) {
    require(text.length <= PageText.MAX_CHARACTERS && boxes.size <= PageText.MAX_BOXES) { "Page text exceeds its selection limit" }
    require(boxes.all {
        it.start >= 0 && it.end > it.start && it.end <= text.length &&
            it.left.isFinite() && it.top.isFinite() && it.right.isFinite() && it.bottom.isFinite() &&
            it.left >= 0f && it.top >= 0f && it.right <= 1f && it.bottom <= 1f &&
            it.right > it.left && it.bottom > it.top &&
            !splitsSurrogate(text, it.start) && !splitsSurrogate(text, it.end)
    }) { "Invalid page text bounds" }
}

private fun splitsSurrogate(text: String, at: Int) = at in 1 until text.length &&
    text[at - 1].isHighSurrogate() && text[at].isLowSurrogate()
