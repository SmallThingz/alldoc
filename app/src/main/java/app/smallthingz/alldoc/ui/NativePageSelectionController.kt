package app.smallthingz.alldoc.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PointF
import androidx.core.graphics.withScale
import app.smallthingz.alldoc.engine.PageSelectionLimitException
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextSelection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private typealias AcceptedRange = (NativeReaderPageSelection) -> Unit

internal class RenderedLabelRequest(val current: () -> Boolean, val unavailable: () -> Unit) {
    private var stop: (() -> Unit)? = null

    fun attachCancellation(action: () -> Unit) {
        if (current()) stop = action else action()
    }

    fun detachCancellation() { stop = null }

    fun cancel() {
        val action = stop
        stop = null
        action?.invoke()
    }
}

/** Page-local selection owner. All public calls and callbacks run on the view's UI thread. */
internal class NativePageSelectionController(
    private val scope: CoroutineScope,
    private val identity: Long,
    private val allowed: (Long) -> Boolean,
    private val pageText: (Int) -> PageText?,
    private val requestPageText: (Long, Int) -> Unit,
    private val selectText: (suspend (Long, Int, PointF, PointF) -> PageTextSelection?)?,
    private val invalidate: () -> Unit,
    private val notice: (String?) -> Unit,
    private val onInteraction: (Any, Boolean, Long) -> Unit = { _, _, _ -> },
    private val readPage: (suspend (Long, Int) -> PageText?)? = null,
) : AutoCloseable {
    var selection: NativeReaderPageSelection? = null
        private set
    private var pageRanges: Map<Int, NativeReaderPageSelection> = emptyMap()
    private var pageRangesText: String? = null
    private var dragRanges: Map<Int, NativeReaderPageSelection> = emptyMap()
    private var fixedPage = 0
    private var fixedPoint = PointF()
    private data class PageSlice(val page: Int, val start: PointF?, val end: PointF?)
    private val completedSlices = mutableMapOf<PageSlice, NativeReaderPageSelection>()
    private data class PointerSample(val page: Int, val point: PointF, val scale: PointF, val release: Boolean,
        val accepted: ((NativeReaderSelectionHandle) -> Unit)?)
    private var nextCrossSample: PointerSample? = null
    private var pendingCrossPages: IntRange? = null
    private val crossPending get() = pendingCrossPages != null
    private var originalWord: NativeReaderPageSelection? = null
    fun rangeOn(page: Int) = pageRanges[page] ?: selection?.takeIf { it.page == page }
    fun showsHandle(page: Int, start: Boolean): Boolean = pageRanges.isEmpty() ||
        page == if (start) pageRanges.keys.first() else pageRanges.keys.last()
    val canCopy get() = selection != null && valid() && drag?.isHandleDrag != true && request == null && !crossPending
    val copyText: String? get() = when {
        !canCopy -> null
        else -> pageRangesText ?: selection?.text
    }
    val multiplePages get() = pageRanges.size > 1
    private var active = true
    private var closed = false
    private var generation = 0L
    val selectionGeneration get() = generation
    private var job: Job? = null
    private var request: Request? = null
    private var pending: Pending? = null
    private var drag: NativeReaderSelectionDrag? = null
    private val interactionOwner = Any()
    private var reportedCopyReady = false
    private var reportedInteraction = false

    private data class Request(val page: Int, val start: PointF, val end: PointF,
        val reportFailure: Boolean, val drag: NativeReaderSelectionDrag?, var accepted: AcceptedRange? = null)
    private data class Pending(val page: Int, val start: PointF, var end: PointF,
        val tolerance: PointF, val scale: PointF, val originDrag: NativeReaderSelectionDrag, var rendered: RenderedLabelRequest? = null,
        var accepted: AcceptedRange? = null)

    private fun valid(): Boolean = !closed && active && allowed(identity)
    private fun copy(point: PointF) = PointF(point.x, point.y)

    fun setActive(value: Boolean) {
        if (closed || active == value) return
        active = value
        if (!active) { cancelQuery(); drag = null; retirePending() }
        publishInteraction()
    }

    fun beginWord(page: Int, point: PointF, tolerance: PointF, distanceScale: PointF): Boolean {
        if (!valid()) return false
        val owner = generation + 1
        try {
            // Replacing one selection must not briefly release its font-layout owner.
            clearSelection(publish = false)
            if (!valid() || generation != owner) return false
            fixedPage = page
            fixedPoint = copy(point)
            val origin = copy(point)
            val source = pageText(page)
            // Partial receipts cannot establish coverage for overlapping text or a later handle drag.
            // Keep complete measured hits synchronous; otherwise use the supported point query.
            val cached = source?.takeIf { it.complete || selectText == null }?.let {
                nativePageWordSelection(page, it, origin, tolerance, distanceScale)
            }
            val queried = cached == null && selectText != null
            val currentDrag = NativeReaderSelectionDrag(page, origin, NativeReaderSelectionHandle.End,
                queried = queried, initialPoint = origin,
                wordTolerance = copy(tolerance), distanceScale = copy(distanceScale))
            drag = currentDrag
            if (cached != null) {
                accept(cached, true)
            } else if (queried) {
                enqueue(page, origin, origin, true, currentDrag)
            } else if (source != null) {
                accept(null, true)
            } else {
                val waiting = Pending(page, origin, copy(origin), copy(tolerance), copy(distanceScale), currentDrag)
                pending = waiting
                publishInteraction()
                if (!valid() || generation != owner || pending !== waiting) return false
                requestPageText(identity, page)
            }
            return valid() && generation == owner && drag === currentDrag
        } finally {
            publishInteraction()
        }
    }

    internal val endpointActionsReady: Boolean get() = valid() && selection != null &&
        drag == null && pending == null && request == null && !crossPending &&
        nextCrossSample == null && job?.isActive != true

    /** One range-bound semantic action. No point query, touch synthesis or new copy engine. */
    fun endpointAdjustment(page: Int, handle: NativeReaderSelectionHandle, earlier: Boolean): (() -> Boolean)? {
        if (!endpointActionsReady || !showsHandle(page, handle == NativeReaderSelectionHandle.Start)) return null
        val selected = rangeOn(page) ?: return null
        if (selected.queried) return null
        val source = selected.cachedPage ?: return null
        nativePageEndpointOffset(source, selected.startOffset, selected.endOffset, handle, earlier) ?: return null
        val owner = generation
        val primary = selection
        val ranges = pageRanges
        val copied = pageRangesText
        fun current() = endpointActionsReady && generation == owner && selection === primary &&
            pageRanges === ranges && rangeOn(page) === selected && pageRangesText === copied &&
            showsHandle(page, handle == NativeReaderSelectionHandle.Start)
        return action@{
            if (!current()) return@action false
            // Only invocation allocates the new highlight/math copy and accepted multi-page text.
            val replacement = nativePageEndpointSelection(selected, handle, earlier) ?: return@action false
            if (replacement.text.length > PageText.MAX_CHARACTERS) return@action false
            val replacedText = if (ranges.isEmpty()) null else {
                val text = copied ?: return@action false
                val length = text.length.toLong() - selected.text.length + replacement.text.length
                if (length > PageText.MAX_CHARACTERS ||
                    ranges.values.sumOf { it.boxes.size } - selected.boxes.size + replacement.boxes.size > PageText.MAX_BOXES)
                    return@action false
                // Keep accepted separators/blank-page whitespace and all other slices exactly.
                if (handle == NativeReaderSelectionHandle.Start) {
                    if (!text.startsWith(selected.text)) return@action false
                    replacement.text + text.substring(selected.text.length)
                } else {
                    if (!text.endsWith(selected.text)) return@action false
                    text.substring(0, text.length - selected.text.length) + replacement.text
                }
            }
            if (!current()) return@action false
            // Retire every advertised command even when both handles have identical bounds.
            generation++
            if (ranges.isNotEmpty()) {
                pageRanges = ranges.mapValues { (index, range) -> if (index == page) replacement else range }
                pageRangesText = replacedText
            }
            if (primary === selected) selection = replacement
            completedSlices.clear()
            dragRanges = emptyMap()
            originalWord = selection
            // State is committed before callbacks, which may rebind or close this owner.
            notice(null)
            invalidate()
            publishInteraction()
            true
        }
    }

    private fun NativeReaderPageSelection.fixedBoundary(atStart: Boolean): PointF {
        val tip = if (atStart) start else end
        return if (queried) PointF(tip.x, if (atStart) startQueryY else endQueryY) else tip
    }

    fun beginHandle(handle: NativeReaderSelectionHandle, point: PointF, distanceScale: PointF): Boolean {
        if (!valid()) return false
        val endpointPage = if (handle == NativeReaderSelectionHandle.Start) pageRanges.keys.firstOrNull() else pageRanges.keys.lastOrNull()
        val selected = endpointPage?.let(::rangeOn) ?: selection ?: return false
        completedSlices.clear()
        dragRanges = pageRanges
        fixedPage = (if (handle == NativeReaderSelectionHandle.Start) pageRanges.keys.lastOrNull() else pageRanges.keys.firstOrNull()) ?: selected.page
        val fixedRange = rangeOn(fixedPage) ?: return false
        originalWord = fixedRange
        val fixedAtStart = handle == NativeReaderSelectionHandle.End
        fixedPoint = fixedRange.fixedBoundary(fixedAtStart)
        cancelQuery()
        retirePending()
        val fixed = selected.fixedBoundary(fixedAtStart)
        val current = NativeReaderSelectionDrag(selected.page, copy(fixed), handle, selected.queried,
            initialSelection = selected, initialPoint = copy(point), distanceScale = copy(distanceScale))
        drag = current
        publishInteraction()
        return valid() && drag === current
    }

    fun moveTo(page: Int, point: PointF, scale: PointF, release: Boolean,
        accepted: ((NativeReaderSelectionHandle) -> Unit)? = null) {
        val current = drag ?: return
        if (!valid()) return
        if (page == current.page && fixedPage == current.page && dragRanges.isEmpty()) {
            if (crossPending) cancelQuery() else nextCrossSample = null
            if (release) {
                val notify: AcceptedRange? = if (accepted == null) null else { range ->
                    val side = if (current.isHandleDrag) releasedSide(range, current) else current.expandedWordSide(range)
                    if (side != null) accepted(side)
                }
                move(point, notify)
                endStationaryWord()
            } else move(point)
            return
        }
        // A range can only extend from an accepted word or grip.
        if (originalWord == null || crossPending) {
            nextCrossSample = PointerSample(page, copy(point), copy(scale), release, accepted)
            return
        }
        val anchorPage = fixedPage
        val forward = page > anchorPage || page == anchorPage && current.moving == NativeReaderSelectionHandle.End
        val original = dragRanges[anchorPage] ?: originalWord ?: rangeOn(anchorPage)
        val fixedAtStart = if (current.isHandleDrag) current.moving == NativeReaderSelectionHandle.End else forward
        val anchor = if (current.isHandleDrag) fixedPoint else
            original?.fixedBoundary(fixedAtStart) ?: current.anchor
        val anchorOffset = if (fixedAtStart) original?.startOffset else original?.endOffset
        val tip = if (page == current.page) current.movingEndpoint(point) else point
        val endpoint = PointF(tip.x.coerceIn(0f, 1f), tip.y.coerceIn(0f, 1f))
        cancelQuery()
        val owner = generation
        val retained = dragRanges + pageRanges
        val span = minOf(page, anchorPage)..maxOf(page, anchorPage)
        completedSlices.keys.removeAll { it.page !in span || it.page == page }
        pendingCrossPages = span
        publishInteraction()
        val launched = scope.launch {
            val ranges = linkedMapOf<Int, NativeReaderPageSelection>()
            val text = StringBuilder()
            var characters = 0L
            var previousEnd: Long? = null
            var confirmedLength = 0
            var boxes = 0
            fun append(value: String, sourceStart: Long?): Boolean {
                if (sourceStart != null && previousEnd != null && sourceStart != previousEnd) return false
                if (value.isEmpty()) return true
                val separate = characters > 0 && (sourceStart == null || previousEnd != sourceStart)
                characters += value.length + if (separate) 1 else 0
                if (characters <= PageText.MAX_CHARACTERS) {
                    if (separate) text.append('\n')
                    text.append(value)
                }
                previousEnd = sourceStart?.plus(value.length)
                return true
            }
            try {
                for (index in span) {
                    if (!valid() || generation != owner) return@launch
                    val start = when {
                        index == anchorPage && forward -> anchor
                        index == page && !forward -> endpoint
                        else -> null
                    }
                    val end = when {
                        index == page && forward -> endpoint
                        index == anchorPage && !forward -> anchor
                        else -> null
                    }
                    val key = PageSlice(index, start, end)
                    // Only fixed and complete page slices are reusable. Pointer positions must never accumulate.
                    val published = pageText(index)
                    val reusable = index != page
                    val source = retained[index]?.cachedPage ?: published
                        ?: if (selectText == null) readPage?.invoke(identity, index) else null
                    val part = if (reusable && key in completedSlices) completedSlices[key]
                    else if (source != null && source.boxes.isNotEmpty() && (source.complete || selectText == null)) {
                        nativeSelectionPageSlice(index, source, start, end, scale,
                            firstOffset = anchorOffset.takeIf { index == anchorPage && forward },
                            lastOffset = anchorOffset.takeIf { index == anchorPage && !forward })
                    } else selectText?.invoke(identity, index, start ?: PointF(0f, 0f), end ?: PointF(1f, 1f))?.let { nativeQueriedPageSelection(index, it) }
                    if (!valid() || generation != owner) return@launch
                    if (part == null) {
                        if (index == anchorPage) return@launch
                        val metadata = source ?: readPage?.invoke(identity, index)
                        if (metadata?.complete != true || metadata.text.isNotBlank()) return@launch
                        // Keep the source gap without inventing highlight geometry. The text is
                        // committed only if the drag reaches another measured slice.
                        val whitespaceStart = metadata.sourceStart
                        if (whitespaceStart != null && previousEnd != null && !append(metadata.text, whitespaceStart))
                            return@launch
                        continue
                    }
                    val sourceStart = part.cachedPage?.sourceStart?.plus(part.startOffset)
                    if (!append(part.text, sourceStart)) return@launch
                    boxes += part.boxes.size
                    if (characters > PageText.MAX_CHARACTERS || boxes > PageText.MAX_BOXES) throw PageSelectionLimitException()
                    confirmedLength = text.length
                    ranges[index] = part
                    if (reusable) completedSlices[key] = part
                }
                if (valid() && generation == owner && ranges.isNotEmpty()) {
                    pageRanges = ranges
                    pageRangesText = text.substring(0, confirmedLength)
                    selection = if (forward) ranges.values.last() else ranges.values.first()
                    notice(null)
                    val published = selection
                    invalidate()
                    if (release && accepted != null && valid() && generation == owner &&
                        published != null && selection === published && published.page == page) {
                        val side = if (page == anchorPage) releasedSide(published, current) else
                            if (forward) NativeReaderSelectionHandle.End else NativeReaderSelectionHandle.Start
                        if (side != null) accepted(side)
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (valid() && generation == owner) notice(if (failure is PageSelectionLimitException) "Select a smaller text range" else "Could not select text")
            } finally {
                if (generation == owner) {
                    pendingCrossPages = null
                    if (release) completedSlices.clear()
                    val next = nextCrossSample
                    nextCrossSample = null
                    if (next != null && drag === current) moveTo(next.page, next.point, next.scale, next.release, next.accepted)
                    publishInteraction()
                }
            }
        }
        if (generation == owner) job = launched else launched.cancel()
        if (release) { drag = null; publishInteraction() }
    }

    // A query can reorder the endpoints when the moving grip crosses the fixed one.
    private fun releasedSide(range: NativeReaderPageSelection, current: NativeReaderSelectionDrag): NativeReaderSelectionHandle? {
        val fixed = originalWord ?: return null
        val movingStart = current.moving == NativeReaderSelectionHandle.Start
        val offset = if (movingStart) fixed.endOffset else fixed.startOffset
        val point = if (movingStart) fixed.end else fixed.start
        return when {
            offset >= 0 && offset == range.startOffset -> NativeReaderSelectionHandle.End
            offset >= 0 && offset == range.endOffset -> NativeReaderSelectionHandle.Start
            point == range.start -> NativeReaderSelectionHandle.End
            point == range.end -> NativeReaderSelectionHandle.Start
            else -> null
        }
    }

    fun move(point: PointF) = move(point, null)

    private fun move(point: PointF, accepted: AcceptedRange?) {
        if (!valid()) return
        val current = drag ?: return
        pending?.let { it.end = copy(point); it.accepted = accepted; return }
        current.initialSelectionAt(point)?.let {
            // Returning to the grabbed endpoint restores its exact selection. A range query
            // launched by an earlier move must not publish after that restoration.
            cancelQuery()
            accept(it, false, accepted)
            return
        }
        // A cached word can survive optional layout eviction during the same press.
        // A slide geometry replacement clears its selection and drag instead.
        val source = current.retainedPage ?: pageText(current.page)
            ?: originalWord?.takeIf { it.page == current.page }?.cachedPage?.takeIf { it.complete }
        if (source != null && !current.queried) {
            accept(current.cachedRangeSelection(source, point), false, accepted)
        } else if (current.queried) {
            val moving = current.movingEndpoint(point)
            if (!moving.x.isFinite() || !moving.y.isFinite()) return
            // A grip can move beyond the page, but point queries require page coordinates.
            val endpoint = if (moving.x in 0f..1f && moving.y in 0f..1f) moving
                else PointF(moving.x.coerceIn(0f, 1f), moving.y.coerceIn(0f, 1f))
            if (current.moving == NativeReaderSelectionHandle.Start)
                enqueue(current.page, endpoint, current.anchor, false, current, accepted)
            else enqueue(current.page, current.anchor, endpoint, false, current, accepted)
        }
    }

    fun end(point: PointF) { move(point); endStationaryWord() }

    /** Release the original press without resampling a word whose geometry may still be pending. */
    fun endStationaryWord() { drag = null; publishInteraction() }

    fun cancelDrag() { cancelQuery(); retirePending(); drag = null; publishInteraction() }

    /** A failed metadata read may complete after another word has taken ownership. */
    fun pendingPageTextFailure(page: Int): (() -> Unit)? {
        val waiting = pending?.takeIf { it.page == page } ?: return null
        val requestGeneration = generation
        return {
            if (valid() && generation == requestGeneration && pending === waiting) {
                retirePending(cancel = false)
                if (drag === waiting.originDrag) drag = null
                nextCrossSample = null
                publishInteraction()
            }
        }
    }

    fun pendingRenderedLabelRequest(page: Int): RenderedLabelRequest? {
        val waiting = pending?.takeIf { it.page == page } ?: return null
        val requestGeneration = generation
        fun current() = valid() && generation == requestGeneration && pending === waiting
        return waiting.rendered ?: RenderedLabelRequest(::current) {
            if (current()) {
                retirePending(cancel = false)
                accept(null, true)
            }
        }.also { waiting.rendered = it }
    }

    private fun retirePending(cancel: Boolean = true) {
        val retired = pending?.rendered
        pending = null
        if (cancel) retired?.cancel() else retired?.detachCancellation()
    }

    /** Call after the host receives a requested page layout. */
    fun pageTextChanged(page: Int) {
        val source = pageText(page)
        val waiting = pending ?: return
        if (!valid() || waiting.page != page || source == null) return
        val selected = if (waiting.start == waiting.end)
            nativePageWordSelection(page, source, waiting.start, waiting.tolerance, waiting.scale)
        else waiting.originDrag.cachedRangeSelection(source, waiting.end)
        retirePending(cancel = false)
        accept(selected, true, waiting.accepted)
    }

    fun selectAll(): Boolean {
        if (!valid() || multiplePages) return false
        val selected = selection ?: return false
        selected.cachedPage?.let { source ->
            val all = nativePageAllSelection(selected.page, source) ?: return false
            cancelQuery(); retirePending(); accept(all, false)
            return true
        }
        if (!selected.queried || !selected.canSelectAll) return false
        enqueue(selected.page, PointF(0f, 0f), PointF(1f, 1f), true, null)
        return true
    }

    fun usesChangedGeometry(changed: (Int) -> Boolean): Boolean =
        selection?.page?.let(changed) == true || request?.page?.let(changed) == true ||
            pending?.page?.let(changed) == true || drag?.page?.let(changed) == true ||
            nextCrossSample?.page?.let(changed) == true || pendingCrossPages?.any(changed) == true ||
            pageRanges.keys.any(changed) || dragRanges.keys.any(changed) || completedSlices.keys.any { changed(it.page) } ||
            originalWord?.page?.let(changed) == true

    fun clearIfGeometryChanged(changed: (Int) -> Boolean) {
        if (usesChangedGeometry(changed)) clear()
    }

    fun clear() = clearSelection(publish = true)

    private fun clearSelection(publish: Boolean) {
        cancelQuery()
        retirePending()
        drag = null
        selection = null
        pageRanges = emptyMap()
        pageRangesText = null
        dragRanges = emptyMap()
        originalWord = null
        completedSlices.clear()
        if (publish) publishInteraction()
        notice(null)
        invalidate()
    }

    private fun accept(value: NativeReaderPageSelection?, reportFailure: Boolean, accepted: AcceptedRange? = null) {
        val owner = generation
        if (value != null) {
            if (originalWord == null) originalWord = value
            pageRanges = emptyMap()
            pageRangesText = null
            selection = value
        }
        publishInteraction()
        if (value != null) { notice(null); invalidate() }
        else if (reportFailure) notice(null)
        if (value != null && accepted != null && valid() && generation == owner && selection === value) accepted(value)
        val deferred = nextCrossSample
        if (!crossPending && deferred != null) {
            nextCrossSample = null
            if (value != null && valid()) moveTo(deferred.page, deferred.point, deferred.scale, deferred.release, deferred.accepted)
            else if (deferred.release) { drag = null; publishInteraction() }
        }
    }

    private fun enqueue(page: Int, start: PointF, end: PointF, reportFailure: Boolean,
        ownerDrag: NativeReaderSelectionDrag?, accepted: AcceptedRange? = null) {
        val callback = selectText ?: return
        request?.takeIf { it.page == page && it.start == start && it.end == end && it.drag === ownerDrag }?.let {
            if (accepted != null) it.accepted = accepted
            return
        }
        val owner = generation
        val queued = Request(page, copy(start), copy(end), reportFailure, ownerDrag, accepted)
        request = queued
        publishInteraction()
        if (!valid() || generation != owner || request !== queued || job?.isActive == true) return
        val launched = scope.launch {
            try {
                while (valid() && generation == owner) {
                    val next = request ?: break
                    try {
                        var result = callback(identity, next.page, next.start, next.end)
                        val original = result
                        if (valid() && generation == owner && original != null) {
                            val selecting = next.drag
                            if (next.start == next.end && selecting != null && selecting.anchor == next.start) {
                                val word = nativeQueriedPageSelection(next.page, original)
                                if (word != null && selecting.retainQueriedWord(word)) {
                                    val newer = request
                                    if (newer != null && newer !== next && newer.page == next.page &&
                                        newer.start == next.start && newer.start != newer.end)
                                        request = newer.copy(start = copy(selecting.anchor))
                                }
                            }
                            if (request === next) selecting?.extendQueriedWord(original)?.let {
                                result = callback(identity, next.page, it.first, it.second)
                            }
                        }
                        if (valid() && generation == owner && request === next)
                            accept(result?.let { nativeQueriedPageSelection(next.page, it) }, next.reportFailure, next.accepted)
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) {
                        if (valid() && generation == owner && request === next) {
                            if (failure is PageSelectionLimitException) notice("Select a smaller text range")
                            else if (next.reportFailure) notice("Could not select text")
                        }
                    }
                    if (request === next) request = null
                }
            } finally {
                if (generation == owner) {
                    job = null
                    request = null
                    publishInteraction()
                }
            }
        }
        if (generation == owner) job = launched else launched.cancel()
    }

    private fun cancelQuery() { generation++; pendingCrossPages = null; nextCrossSample = null; request = null; job?.cancel(); job = null }

    fun draw(canvas: Canvas, page: Int, fullHeight: Float, paint: Paint, renderedLabels: Boolean) {
        val selected = rangeOn(page) ?: return
        if (!fullHeight.isFinite() || fullHeight <= 0f) return
        paint.color = if (renderedLabels) 0x553f51b5 else 0x333f74d8
        canvas.withScale(1f, fullHeight) { drawPath(selected.highlightPath, paint) }
    }

    override fun close() {
        if (closed) return
        closed = true
        clear()
    }

    private fun publishInteraction() {
        // An accepted highlight can outlive a grip or an in-flight replacement range.
        val ready = canCopy
        if (ready != reportedCopyReady) {
            reportedCopyReady = ready
            invalidate()
        }
        val next = !closed && (selection != null || pending != null || request != null || drag != null)
        if (next == reportedInteraction) return
        reportedInteraction = next
        onInteraction(interactionOwner, next, identity)
    }
}
