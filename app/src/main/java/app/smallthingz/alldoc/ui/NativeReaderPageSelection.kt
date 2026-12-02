package app.smallthingz.alldoc.ui

import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextScope
import app.smallthingz.alldoc.engine.PageTextSelection
import app.smallthingz.alldoc.engine.TextBox
import kotlin.math.max

private operator fun PointF.plus(other: PointF) = PointF(x + other.x, y + other.y)
private operator fun PointF.minus(other: PointF) = PointF(x - other.x, y - other.y)

internal enum class NativeReaderSelectionHandle { Start, End }

/** A bounded, page-local selection. Geometry always remains in original-page coordinates. */
internal data class NativeReaderPageSelection(
    val page: Int,
    val text: String,
    val boxes: List<TextBox>,
    val start: PointF,
    val end: PointF,
    val cachedPage: PageText? = null,
    val queried: Boolean = false,
    val startOffset: Int = -1,
    val endOffset: Int = -1,
    val queriedSelectAll: Boolean = true,
    val startRtl: Boolean = false,
    val endRtl: Boolean = false,
    val startQueryY: Float = start.y,
    val endQueryY: Float = end.y,
) {
    // A winding fill composites intersecting glyph bounds once, including after zoom or rotation.
    val highlightPath: Path by lazy(LazyThreadSafetyMode.NONE) {
        Path().apply {
            for (box in boxes) addRect(box.left, box.top, box.right, box.bottom, Path.Direction.CW)
        }
    }
    val canSelectAll: Boolean get() = queried && queriedSelectAll ||
        cachedPage?.let { it.complete && it.scope != PageTextScope.RENDERED_LABELS } == true
}

internal class NativeReaderSelectionDrag(
    val page: Int,
    anchor: PointF,
    val moving: NativeReaderSelectionHandle,
    val queried: Boolean,
    private val initialSelection: NativeReaderPageSelection? = null,
    private val initialPoint: PointF? = null,
    private val wordTolerance: PointF? = null,
    private val distanceScale: PointF = PointF(1f, 1f),
) {
    var anchor: PointF = anchor
        private set
    private val queriedOrigin = anchor
    private var queriedWord: NativeReaderPageSelection? = null
    private var rangeInitial: NativeReaderPageSelection? = null
    private var rangeStartBox: TextBox? = null
    private var rangeEndBox: TextBox? = null
    private var rangeSource: PageText? = null
    private var anchorBox: TextBox? = null
    private var rangeFrom = -1
    private var rangeUntil = -1
    private var rangeSelection: NativeReaderPageSelection? = null

    internal val isHandleDrag: Boolean get() = initialSelection != null && wordTolerance == null
    // The selected page outlives the three-layout cache; its accepted handles own this layout.
    internal val retainedPage: PageText? get() = initialSelection?.cachedPage?.takeIf { isHandleDrag }

    internal fun initialSelectionAt(point: PointF): NativeReaderPageSelection? =
        initialSelection?.takeIf { point == initialPoint }
            // A stationary release (or return) keeps the accepted word, including
            // platform selections whose logical boundary indices are unavailable.
            ?: queriedWord?.takeIf { point == queriedOrigin }

    internal fun retainQueriedWord(selected: NativeReaderPageSelection): Boolean {
        if (!queried || initialSelection != null || queriedWord != null || selected.page != page) return false
        queriedWord = selected
        anchor = PointF(selected.start.x, selected.startQueryY)
        return true
    }

    /** A long-press range extends its initial word; a grabbed handle can shrink it freely. */
    internal fun extendQueriedWord(selected: PageTextSelection): Pair<PointF, PointF>? {
        val word = queriedWord ?: return null
        if (word.startOffset < 0 || word.endOffset < 0 || selected.start.index < 0 || selected.end.index < 0) return null
        val extendStart = selected.start.index > word.startOffset
        val extendEnd = selected.end.index < word.endOffset
        if (!extendStart && !extendEnd) return null
        return (if (extendStart) anchor else PointF(selected.start.x, selected.start.queryY)) to
            (if (extendEnd) PointF(word.end.x, word.endQueryY) else PointF(selected.end.x, selected.end.queryY))
    }

    internal fun expandedWordSide(range: NativeReaderPageSelection): NativeReaderSelectionHandle? {
        val word = queriedWord ?: rangeInitial ?: return null
        if (word.startOffset < 0 || range.startOffset < 0 || word.endOffset < 0 || range.endOffset < 0) return null
        return when {
            range.startOffset < word.startOffset && range.endOffset == word.endOffset -> NativeReaderSelectionHandle.Start
            range.startOffset == word.startOffset && range.endOffset > word.endOffset -> NativeReaderSelectionHandle.End
            else -> null
        }
    }

    internal fun movingEndpoint(point: PointF): PointF =
        if (initialSelection != null && initialPoint != null) {
            (if (moving == NativeReaderSelectionHandle.Start) initialSelection.start else initialSelection.end) + (point - initialPoint)
        } else point

    internal fun cachedRangeSelection(source: PageText, point: PointF): NativeReaderPageSelection? {
        if (rangeSource !== source) {
            rangeSource = source
            rangeInitial = initialSelection?.takeIf { it.cachedPage === source }
                ?: wordTolerance?.let { nativePageWordSelection(page, source, anchor, it, distanceScale) }
            rangeStartBox = rangeInitial?.boxes?.minWithOrNull(compareBy<TextBox>({ it.start }, { it.top }, { it.left }))
            rangeEndBox = rangeInitial?.boxes?.maxWithOrNull(compareBy<TextBox>({ it.end }, { it.bottom }, { it.right }))
            // A rendered edge or overlap can belong to several tokens; retain the chosen logical word.
            anchorBox = rangeInitial?.let {
                if (moving == NativeReaderSelectionHandle.Start) rangeEndBox else rangeStartBox
            } ?: if (wordTolerance == null) nativeNearestBox(source.boxes, anchor, distanceScale) else null
            rangeFrom = -1
            rangeUntil = -1
            rangeSelection = null
        }
        val first = anchorBox ?: return null
        val initial = rangeInitial
        if (initial != null && point == initialPoint) return initial
        val movingBox = initial?.let {
            if (moving == NativeReaderSelectionHandle.Start) rangeStartBox else rangeEndBox
        }
        // Fine metadata is prepared by the renderer; handle frames only choose measured boundaries.
        if (source.glyphs.isNotEmpty()) {
            val endpoint = if (initial != null && wordTolerance == null) movingEndpoint(point) else point
            val preferred = if (moving == NativeReaderSelectionHandle.Start) initial?.startOffset else initial?.endOffset
            val boundary = nativeNearestBoundary(source, endpoint, distanceScale, preferred) ?: return null
            val start = initial?.startOffset?.takeIf { it >= 0 } ?: first.start
            val end = initial?.endOffset?.takeIf { it >= 0 } ?: first.end
            val fixed = if (moving == NativeReaderSelectionHandle.Start) end else start
            val from = if (isHandleDrag) minOf(fixed, boundary) else minOf(start, boundary)
            val until = if (isHandleDrag) maxOf(fixed, boundary) else maxOf(end, boundary)
            if (from == until) return rangeSelection ?: initial
            if (from == rangeFrom && until == rangeUntil) return rangeSelection
            return nativeCachedSelection(page, source, from, until).also {
                rangeFrom = from; rangeUntil = until; rangeSelection = it
            }
        }
        // Handles retain the grab offset; a long-press word drag targets the finger itself.
        val endpoint = if (initial != null && wordTolerance == null) movingEndpoint(point) else point
        val second = nativeNearestBox(source.boxes, endpoint, distanceScale, movingBox) ?: return null
        val from = minOf(first.start, second.start)
        val until = maxOf(first.end, second.end)
        if (from == rangeFrom && until == rangeUntil) return rangeSelection
        return nativeCachedSelection(page, source, from, until).also {
            rangeFrom = from
            rangeUntil = until
            rangeSelection = it
        }
    }
}

internal fun nativePageWordSelection(
    page: Int,
    source: PageText,
    point: PointF,
    tolerance: PointF = PointF(0f, 0f),
    distanceScale: PointF = PointF(1f, 1f),
): NativeReaderPageSelection? {
    val renderedGlyph = if (source.scope == PageTextScope.RENDERED_LABELS)
        source.glyphs.lastOrNull { it.contains(point) } ?: return null else null
    val word = source.boxes.asSequence().filter { box ->
        if (renderedGlyph != null) box.start <= renderedGlyph.start && box.end >= renderedGlyph.end
        else point.x >= box.left - tolerance.x && point.x <= box.right + tolerance.x &&
            point.y >= box.top - tolerance.y && point.y <= box.bottom + tolerance.y
    }.minWithOrNull(compareBy<TextBox>(
        { if (point.x in it.left..it.right && point.y in it.top..it.bottom) 0 else 1 },
        { nativeBoxDistanceSquared(it, point, distanceScale) },
        { (it.right - it.left) * (it.bottom - it.top) },
        { it.start },
    ))
        ?: return null
    return nativeCachedSelection(page, source, word.start, word.end)
}

internal fun nativePageRangeSelection(page: Int, source: PageText, first: PointF, second: PointF,
    distanceScale: PointF = PointF(1f, 1f),
): NativeReaderPageSelection? {
    if (source.glyphs.isNotEmpty()) {
        val a = nativeNearestBoundary(source, first, distanceScale, null) ?: return null
        val b = nativeNearestBoundary(source, second, distanceScale, null) ?: return null
        return nativeCachedSelection(page, source, minOf(a, b), maxOf(a, b))
    }
    val a = nativeNearestBox(source.boxes, first, distanceScale) ?: return null
    val b = nativeNearestBox(source.boxes, second, distanceScale) ?: return null
    return nativeCachedSelection(page, source, minOf(a.start, b.start), maxOf(a.end, b.end))
}

/** Null endpoints include the logical beginning or end even on RTL and multicolumn pages. */
internal fun nativeSelectionPageSlice(page: Int, source: PageText, first: PointF?, last: PointF?,
    scale: PointF, firstOffset: Int? = null, lastOffset: Int? = null): NativeReaderPageSelection? {
    fun boundary(point: PointF?, offset: Int?, start: Boolean): Int? {
        if (point == null) return if (start) 0 else source.text.length
        if (offset != null && offset in 0..source.text.length) return offset
        if (source.glyphs.isNotEmpty()) return nativeNearestBoundary(source, point, scale, null)
        val word = nativeNearestBox(source.boxes, point, scale) ?: return null
        return if (start) word.start else word.end
    }
    val a = boundary(first, firstOffset, true) ?: return null
    val b = boundary(last, lastOffset, false) ?: return null
    return nativeCachedSelection(page, source, minOf(a, b), maxOf(a, b))
}

internal fun nativePageAllSelection(page: Int, source: PageText): NativeReaderPageSelection? {
    if (!source.complete || source.scope == PageTextScope.RENDERED_LABELS || source.text.isEmpty() ||
        source.boxes.isEmpty()) return null
    return nativeCachedSelection(page, source, 0, source.text.length)
}

internal fun nativeQueriedPageSelection(page: Int, source: PageTextSelection): NativeReaderPageSelection? {
    if (source.text.isEmpty() || source.boxes.isEmpty()) return null
    return NativeReaderPageSelection(page, source.text, source.boxes, PointF(source.start.x, source.start.y),
        PointF(source.end.x, source.end.y), queried = true, startOffset = source.start.index,
        endOffset = source.end.index, queriedSelectAll = source.canSelectAll,
        startRtl = source.start.isRtl, endRtl = source.end.isRtl,
        startQueryY = source.start.queryY, endQueryY = source.end.queryY)
}

/** Clamp only the displayed affordance; copy and drag keep the original logical endpoints. */
internal fun nativePageSelectionDisplayAnchor(
    selection: NativeReaderPageSelection, point: PointF, crop: RectF, imageWidth: Int, imageHeight: Int,
): PointF? {
    if (imageWidth <= 0 || imageHeight <= 0 || crop.width() <= 0f || crop.height() <= 0f) return null
    // A fully cropped-away selection must not create misleading handles on the crop edge.
    if (selection.boxes.none { box ->
        box.right * imageWidth > crop.left && box.left * imageWidth < crop.right &&
            box.bottom * imageHeight > crop.top && box.top * imageHeight < crop.bottom
    }) return null
    return PointF((point.x * imageWidth).coerceIn(crop.left, crop.right),
        (point.y * imageHeight).coerceIn(crop.top, crop.bottom))
}

internal fun nativeSelectionContains(selection: NativeReaderPageSelection, point: PointF): Boolean = selection.boxes.any {
    point.x in it.left..it.right && point.y in it.top..it.bottom
}

/** Logical movement stops at known measured edges; no interpolated word/glyph coordinates. */
internal fun nativePageEndpointOffset(source: PageText, from: Int, until: Int,
    handle: NativeReaderSelectionHandle, earlier: Boolean): Int? {
    if (!source.complete || from !in 0 until until || until > source.text.length) return null
    val current = if (handle == NativeReaderSelectionHandle.Start) from else until
    var fromKnown = false
    var untilKnown = false
    var next = if (earlier) -1 else Int.MAX_VALUE
    var covered = current
    var firstMeasured = source.text.length
    var lastMeasured = 0
    fun consider(edge: Int) {
        if (source.graphemes.floor(edge) != edge || source.graphemes.ceiling(edge) != edge) return
        if (edge == from) fromKnown = true
        if (edge == until) untilKnown = true
        if (earlier && edge < current && edge > next ||
            !earlier && edge > current && edge < next) next = edge
    }
    // Scan measured spans in logical offsets, independent of their visual/RTL order.
    for (box in source.measuredSelectionBoxes) {
        if (box.approximateCaret) continue
        firstMeasured = minOf(firstMeasured, box.start)
        lastMeasured = maxOf(lastMeasured, box.end)
        consider(box.start)
        consider(box.end)
        if (box.start <= current && box.end >= current) {
            covered = if (earlier) minOf(covered, box.start) else maxOf(covered, box.end)
        }
    }
    if (next == -1 || next == Int.MAX_VALUE) return null
    // Select All can retain unpainted whitespace at either exact page edge.
    if (!fromKnown && (from != 0 || (from until firstMeasured).any { !source.text[it].isWhitespace() })) return null
    if (!untilKnown && (until != source.text.length ||
            (lastMeasured until until).any { !source.text[it].isWhitespace() })) return null
    val nextFrom = if (handle == NativeReaderSelectionHandle.Start) next else from
    val nextUntil = if (handle == NativeReaderSelectionHandle.End) next else until
    if (nextFrom >= nextUntil || source.selectionBoxes.none { it.start < nextUntil && it.end > nextFrom }) return null
    // Consecutive measured edges can have unpainted whitespace between them. Never cross
    // unmeasured non-whitespace (including excluded approximate-only ligature geometry).
    val gapFrom = if (earlier) next else minOf(covered, next)
    val gapUntil = if (earlier) maxOf(covered, next) else next
    for (index in gapFrom until gapUntil) if (!source.text[index].isWhitespace()) return null
    return next
}

/** Reuse the existing text/math copy and highlight path, retaining the opposite endpoint exactly. */
internal fun nativePageEndpointSelection(selected: NativeReaderPageSelection,
    handle: NativeReaderSelectionHandle, earlier: Boolean): NativeReaderPageSelection? {
    if (selected.queried) return null
    val source = selected.cachedPage ?: return null
    val next = nativePageEndpointOffset(source, selected.startOffset, selected.endOffset, handle, earlier) ?: return null
    val movingStart = handle == NativeReaderSelectionHandle.Start
    val edge = source.measuredSelectionBoxes.firstOrNull { !it.approximateCaret &&
        (if (movingStart) it.start == next else it.end == next) }
        ?: source.measuredSelectionBoxes.firstOrNull { !it.approximateCaret && (it.start == next || it.end == next) }
        ?: return null
    val rtl = source.isRtl(edge)
    val anchor = PointF(if ((edge.start == next) != rtl) edge.left else edge.right, edge.bottom)
    // At unpainted whitespace the next measured edge need not belong to a selected glyph.
    // Retain that actual boundary anchor rather than borrowing the first highlighted box.
    return if (movingStart) {
        nativeCachedSelection(selected.page, source, next, selected.endOffset)?.copy(
            start = anchor, startRtl = rtl, startQueryY = anchor.y,
            end = selected.end, endRtl = selected.endRtl, endQueryY = selected.endQueryY)
    } else {
        nativeCachedSelection(selected.page, source, selected.startOffset, next)?.copy(
            start = selected.start, startRtl = selected.startRtl, startQueryY = selected.startQueryY,
            end = anchor, endRtl = rtl, endQueryY = anchor.y)
    }?.takeIf { it.text.isNotEmpty() }
}

private fun nativeCachedSelection(page: Int, source: PageText, fromOffset: Int, untilOffset: Int): NativeReaderPageSelection? {
    if (fromOffset !in 0 until untilOffset || untilOffset > source.text.length) return null
    val from = source.graphemes.floor(fromOffset)
    val until = source.graphemes.ceiling(untilOffset)
    if (from >= until) return null
    val boxes = source.selectionBoxes.filter { it.end > from && it.start < until }
    if (boxes.isEmpty()) return null
    val first = boxes.minWith(compareBy<TextBox>({ it.start }, { it.top }, { it.left }))
    val last = boxes.maxWith(compareBy<TextBox>({ it.end }, { it.bottom }, { it.right }))
    return NativeReaderPageSelection(page, source.mathStructure?.copy(source.text, from, until) ?: source.text.substring(from, until), boxes,
        PointF(if (source.isRtl(first)) first.right else first.left, first.bottom),
        PointF(if (source.isRtl(last)) last.left else last.right, last.bottom), cachedPage = source,
        startOffset = from, endOffset = until, startRtl = source.isRtl(first), endRtl = source.isRtl(last))
}

private fun nativeNearestBox(boxes: List<TextBox>, point: PointF, distanceScale: PointF, preferred: TextBox? = null): TextBox? = boxes.minWithOrNull(
    compareBy<TextBox>({ nativeBoxDistanceSquared(it, point, distanceScale) }, { if (it === preferred) 0 else 1 }, { it.start }),
)

// Normalized axes have different physical lengths on non-square pages. Crop, zoom and
// quarter rotation preserve distances after converting both axes to original-page pixels.
private fun nativeBoxDistanceSquared(box: TextBox, point: PointF, distanceScale: PointF): Float {
    val dx = max(box.left - point.x, max(point.x - box.right, 0f)) * distanceScale.x
    val dy = max(box.top - point.y, max(point.y - box.bottom, 0f)) * distanceScale.y
    return dx * dx + dy * dy
}

internal fun nativeRenderedWordSelection(page: Int, source: PageText, word: TextBox): NativeReaderPageSelection? {
    if (source.scope != PageTextScope.RENDERED_LABELS || word !in source.boxes) return null
    return nativeCachedSelection(page, source, word.start, word.end)
}

/** Select measured grapheme edges, never a fractional estimate inside a word rectangle. */
internal fun nativeNearestBoundary(source: PageText, point: PointF, scale: PointF, preferred: Int?): Int? {
    var closest = Float.POSITIVE_INFINITY
    var closestBox = Float.POSITIVE_INFINITY
    var selected: Int? = null
    fun consider(index: Int, x: Float, box: TextBox) {
        val dx = (x - point.x) * scale.x
        val dy = max(box.top - point.y, max(point.y - box.bottom, 0f)) * scale.y
        val distance = dx * dx + dy * dy
        if (distance > closest) return
        // Different bidi offsets can share one visual caret. Prefer the nearer measured
        // grapheme before the retained offset; exactly shared edges keep that preference.
        // Rendered labels retain their independent paint-order hit policy.
        val boxDistance = if (source.scope == PageTextScope.RENDERED_LABELS) 0f
            else nativeBoxDistanceSquared(box, point, scale)
        if (distance < closest || distance == closest &&
            (boxDistance < closestBox || boxDistance == closestBox && index == preferred)) {
            closest = distance
            closestBox = boxDistance
            selected = index
        }
    }
    val candidates = if (source.scope == PageTextScope.RENDERED_LABELS)
        source.selectionBoxes.lastOrNull { it.contains(point) }?.let { listOf(it) } ?: source.selectionBoxes
    else source.selectionBoxes
    for (box in candidates) {
        val rtl = source.isRtl(box)
        consider(box.start, if (rtl) box.right else box.left, box)
        consider(box.end, if (rtl) box.left else box.right, box)
    }
    return selected
}

private fun TextBox.contains(point: PointF): Boolean = point.x in left..right && point.y in top..bottom
