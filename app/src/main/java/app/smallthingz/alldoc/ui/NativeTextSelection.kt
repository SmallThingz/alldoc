package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.DiagramReaderPaper
import app.smallthingz.alldoc.theme.ThemeSettings
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.Looper
import android.os.PersistableBundle
import android.text.Spannable
import android.text.Layout
import android.text.TextPaint
import android.text.style.BackgroundColorSpan
import android.view.ActionMode
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.recyclerview.widget.RecyclerView
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.BuildConfig
import app.smallthingz.alldoc.core.MarkdownDiagram
import app.smallthingz.alldoc.core.MarkdownTextProjection
import app.smallthingz.alldoc.engine.DiagramSelectionMode
import app.smallthingz.alldoc.engine.NativeDiagramRenderSession
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.MathSelectionStructure
import app.smallthingz.alldoc.engine.DiagramRect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.WeakHashMap
import smallthingz.ui.controls.ControlPalette
import smallthingz.ui.alldoc.allDocSelectionTextColor

internal const val NATIVE_READER_COPY_TEST_MARKER = "app.smallthingz.alldoc.test.selectionCopyWrite"

/** A prose offset or an offset in the displayed labels of one diagram occurrence. */
internal data class MarkdownRangePoint(val source: Int, val label: Int = -1, val boundText: String? = null,
    val boundMath: MathSelectionStructure? = null) : Comparable<MarkdownRangePoint> {
    fun samePosition(other: MarkdownRangePoint) = compareTo(other) == 0

    fun matches(text: String, math: MathSelectionStructure?) = boundText == null || boundText == text &&
        (boundMath === math || boundMath?.sameCopyRules(math) == true)
    override fun compareTo(other: MarkdownRangePoint): Int =
        if (source == other.source) label.compareTo(other.label) else source.compareTo(other.source)
}

internal data class MarkdownRangeLabels(val text: String, val complete: Boolean, val math: MathSelectionStructure? = null,
    val viewport: MarkdownDiagramViewport? = null) {
    val retainedUnits get() = text.length + (math?.retainedUnits ?: 0)
}

internal fun renderedMarkdownCopy(source: String, diagrams: List<MarkdownDiagram>, anchor: MarkdownRangePoint,
    focus: MarkdownRangePoint, labels: (MarkdownDiagram) -> MarkdownRangeLabels?, limit: Int): String? {
    val first = minOf(anchor, focus)
    val last = maxOf(anchor, focus)
    // Incomplete and empty fences have no rendered labels. Copy their canonical source as prose.
    val rendered = diagrams.filter { it.complete && it.renderSource.isNotEmpty() }
    for (point in listOf(first, last)) {
        if (point.label >= 0 && rendered.none { it.start == point.source }) return null
        if (rendered.any { point.source > it.start && point.source < it.end }) return null
    }
    if (first.samePosition(last) || first.source < 0 || last.source > source.length) return null
    val result = StringBuilder()
    fun append(text: String, start: Int, end: Int): Boolean {
        if (start !in 0..end || end > text.length || end - start > limit - result.length) return false
        result.append(text, start, end)
        return true
    }
    var cursor = first.source
    for (diagram in rendered) {
        if (diagram.start > last.source || diagram.start == last.source && last.label < 0) break
        if (diagram.end <= first.source && diagram.start != first.source) continue
        if (diagram.start > cursor && !append(source, cursor, diagram.start)) return null
        val receipt = labels(diagram) ?: return null
        val startsInLabels = first.source == diagram.start && first.label >= 0
        val endsInLabels = last.source == diagram.start && last.label >= 0
        if (!receipt.complete && !startsInLabels && !endsInLabels) return null
        val text = receipt.text
        if (startsInLabels && !first.matches(text, receipt.math) ||
            endsInLabels && !last.matches(text, receipt.math)) return null
        val start = if (startsInLabels) first.label else 0
        val end = if (endsInLabels) last.label else text.length
        if (start !in 0..end || end > text.length) return null
        val math = receipt.math
        if (math == null) {
            if (!append(text, start, end)) return null
        } else {
            val formatted = math.copy(text, start, end)
            if (!append(formatted, 0, formatted.length)) return null
        }
        cursor = diagram.end
    }
    if (cursor < last.source && !append(source, cursor, last.source)) return null
    return result.toString().takeUnless { it.isEmpty() }
}

/** Keeps selection endpoints in the canonical source even when rows are recycled. */
internal class NativeTextSelection(
    private val list: RecyclerView,
    private val onWordSelected: (Long) -> Unit = {},
    private val onInteraction: (Any, Boolean, Long) -> Unit = { _, _, _ -> },
) : AutoCloseable {
    var visibleDockBounds: (Rect) -> Boolean = { false }
    private data class Row(val start: Int, val length: Int, val projection: MarkdownTextProjection?) {
        val displayLength get() = projection?.displayText?.length ?: length
        fun sourceOffset(display: Int): Int = start + (projection?.sourceBoundary(display) ?: display.coerceIn(0, length))
        fun displayRange(first: Int, last: Int): IntRange = projection?.displayRange(first, last) ?: (first until last)
    }
    private class SelectionColor(fill: Int, private val ink: Int) : BackgroundColorSpan(fill) {
        override fun updateDrawState(paint: TextPaint) {
            super.updateDrawState(paint)
            paint.color = ink
        }
    }

    private val rows = WeakHashMap<TextView, Row>()
    private var documentKey: Long? = null
    private val interactionOwner = Any()
    private var reportedInteraction: Long? = null
    private var dispatchingDown = false
    private var actionGeneration = 0L
    private var source = ""
    private var preparedText: NativeSelectionText? = null
    private var articleBody: IntRange? = null
    private val unset = MarkdownRangePoint(-1)
    private var anchor = unset
    private var focus = unset
    private var diagrams = emptyList<MarkdownDiagram>()
    private val images = WeakHashMap<MarkdownLabelImage, Int>()
    private val labelText = linkedMapOf<Int, MarkdownRangeLabels>()
    private val imageViewports = WeakHashMap<MarkdownLabelImage, MarkdownDiagramViewport>()
    private var retainedLabelCharacters = 0

    private fun remember(start: Int, page: PageText, image: MarkdownLabelImage) {
        val viewport = imageViewports[image]
        val receipt = MarkdownRangeLabels(page.text, page.complete, page.mathStructure, viewport)
        if (labelText[start]?.let { it.text === page.text && it.complete == page.complete && it.math === page.mathStructure && it.viewport == viewport } == true) return
        remember(start, receipt)
    }
    private fun remember(start: Int, receipt: MarkdownRangeLabels) {
        retainedLabelCharacters -= labelText.remove(start)?.retainedUnits ?: 0
        if (receipt.retainedUnits > PageText.MAX_CHARACTERS) return
        while (retainedLabelCharacters + receipt.retainedUnits > PageText.MAX_CHARACTERS && labelText.isNotEmpty()) {
            retainedLabelCharacters -= labelText.remove(labelText.keys.first())!!.retainedUnits
        }
        labelText[start] = receipt
        retainedLabelCharacters += receipt.retainedUnits
    }
    private val waitingImages = mutableSetOf<MarkdownLabelImage>()
    private var copyScope: CoroutineScope? = null
    private var sessionForCopy: ((Long) -> NativeDiagramRenderSession?)? = null
    private var copyJob: Job? = null
    private var copySignal: CancellationSignal? = null
    private var deferredExtend: MarkdownLabelImage? = null
    private var deferredEndpoint: Pair<MarkdownLabelImage, PointF>? = null
    private var wordStart = unset
    private var wordEnd = unset

    private var readerZoom: () -> Float = { 1f }
    private var readerAppearance: () -> ThemeSettings? = { null }
    private fun viewport() = MarkdownDiagramViewport.forRow(list.context, list.width - list.paddingLeft - list.paddingRight, readerZoom(), DiagramReaderPaper.from(readerAppearance()))

    fun useDiagramSession(scope: CoroutineScope, zoom: () -> Float = { 1f },
        appearance: () -> ThemeSettings? = { null }, session: (Long) -> NativeDiagramRenderSession?) {
        readerZoom = zoom
        readerAppearance = appearance
        copyScope = scope
        sessionForCopy = session
    }

    private var dragging = false
    private var draggingHandle = false
    private var awaitingWordDrag = false
    private val heldWordOrigin = PointF()
    private val touchSlop = ViewConfiguration.get(list.context).scaledTouchSlop
    private var handleGrabX = 0f
    private var handleGrabY = 0f
    private var pairedGripPlacement = false
    private var displacedGripDrag: DisplacedGripDrag? = null
    private var gestureDownTime = Long.MIN_VALUE
    private var dragDownTime = Long.MIN_VALUE
    private var dragX = 0f
    private var dragY = 0f
    private var mode: ActionMode? = null
    private var closed = false
    private var active = true
    private var admission = 0L
    private val keys = NativeTextSelectionKeys()
    private var appControlPalette = nativeSystemControlPalette(list.context)
    private var handles = ReaderSelectionGrips(list.context).apply { bind(appControlPalette) }
    private val mathGripObservation = if (BuildConfig.MATH_GRIP_OBSERVATION)
        MathGripObservation { android.util.Log.i("AllDocMathGrip", it) } else null
    private var handleDensity = list.resources.displayMetrics.densityDpi
    private var handleUiMode = list.resources.configuration.uiMode
    private val handleClip = RectF()
    private val startHandle = PointF()
    private val endHandle = PointF()
    private var startHandleHitY = 0f
    private var endHandleHitY = 0f
    private var startHandleRtl = false
    private var endHandleRtl = false
    private val listLocation = IntArray(2)
    private val rowLocation = IntArray(2)
    private val visibleRow = Rect()
    private val visibleList = Rect()
    private val selectionPath = Path()
    private val selectionBounds = RectF()
    private val rowBounds = RectF()
    private val decoration = object : RecyclerView.ItemDecoration() {
        override fun onDrawOver(canvas: Canvas, parent: RecyclerView, state: RecyclerView.State) {
            updateHandles()
            handles.draw(canvas, parent)
        }
    }
    private val selectionScroll = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
            mode?.invalidateContentRect()
            list.invalidate()
        }
    }
    init {
        list.isFocusable = true
        list.addItemDecoration(decoration)
        list.addOnScrollListener(selectionScroll)
    }
    private val autoScroll = object : Runnable {
        override fun run() {
            if (!dragging || closed || !active || !list.isAttachedToWindow) return
            val edge = (48 * list.resources.displayMetrics.density).toInt()
            val amount = (12 * list.resources.displayMetrics.density).toInt().coerceAtLeast(1)
            val direction = when {
                dragY < edge -> -1
                dragY > list.height - edge -> 1
                else -> 0
            }
            if (direction == 0 || !list.canScrollVertically(direction)) return
            list.scrollBy(0, direction * amount)
            offsetAt(dragX, dragY.coerceIn(0f, (list.height - 1).coerceAtLeast(0).toFloat()))?.let(::moveFocus)
            list.postOnAnimation(this)
        }
    }
    private val detector = GestureDetector(list.context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent) = true
        override fun onLongPress(event: MotionEvent) {
            if (closed || !active || event.downTime != gestureDownTime) return
            val offset = offsetAt(event.x, event.y, initialWord = true) ?: return
            if (offset.label >= 0) return
            val range = nativeSelectionWordRange(source, offset.source) ?: return
            val owner = documentKey ?: return
            val ticket = admission
            if (!setTouchRange(MarkdownRangePoint(range.first), MarkdownRangePoint(range.last + 1))) return
            if (ticket != admission || event.downTime != gestureDownTime) return
            wordStart = anchor
            wordEnd = focus
            heldWordOrigin.set(event.rawX, event.rawY)
            awaitingWordDrag = true
            onWordSelected(owner)
            if (ticket != admission || event.downTime != gestureDownTime) return
            list.requestFocus()
            if (ticket != admission || event.downTime != gestureDownTime) return
            dragging = true
            dragDownTime = event.downTime
            dragX = event.x
            dragY = event.y
            list.parent?.requestDisallowInterceptTouchEvent(true)
            showActions()
        }
    })

    fun updateSource(key: Long, text: String, article: IntRange? = null) {
        if (documentKey == key && source == text && articleBody == article) return
        admission++
        keys.reset()
        clear()
        rows.keys.toList().forEach(::unbindRow)
        diagrams = emptyList()
        labelText.clear()
        retainedLabelCharacters = 0
        images.keys.toList().forEach(::unbindImage)
        documentKey = key
        source = text
        preparedText = null
        articleBody = article
    }

    fun preparedTextFor(key: Long, text: String): NativeSelectionText? =
        preparedText?.takeIf { !closed && documentKey == key && it.text == text }

    fun installPreparedText(key: Long, prepared: NativeSelectionText): Boolean {
        if (closed || documentKey != key || source != prepared.text) return false
        preparedText = prepared
        return true
    }

    fun setActive(value: Boolean) {
        if (closed || active == value) return
        active = value
        admission++
        if (!value) {
            keys.reset()
            dismissActions()
        }
        list.invalidate()
    }

    /** Call after assigning row text; offsets refer to the canonical source. */
    fun bindRow(view: TextView, start: Int, visibleLength: Int, projection: MarkdownTextProjection? = null,
        accessibilityMarker: String? = null) {
        require(start >= 0 && visibleLength >= 0 && start <= source.length - visibleLength)
        if (projection != null) {
            require(projection.canonicalStart == start && projection.canonicalText.length == visibleLength)
            require(source.regionMatches(start, projection.canonicalText, 0, visibleLength))
            require(view.text.toString() == projection.displayText)
        } else require(view.text.length == visibleLength && source.regionMatches(start, view.text.toString(), 0, visibleLength))
        val boundRow = Row(start, visibleLength, projection)
        rows[view] = boundRow
        if (view.text !is Spannable) view.setText(view.text, TextView.BufferType.SPANNABLE)
        view.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                if (closed || !active || rows[view] !== boundRow) return
                if (!accessibilityMarker.isNullOrBlank()) {
                    val node = AccessibilityNodeInfoCompat.wrap(info)
                    val previous = node.stateDescription
                    node.stateDescription = if (previous.isNullOrBlank()) accessibilityMarker else "$previous, $accessibilityMarker"
                }
                if (preparedText != null) {
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_SELECTION)
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction(START_HERE, "Start selection here"))
                    if (anchor.source >= 0) info.addAction(AccessibilityNodeInfo.AccessibilityAction(EXTEND_HERE, "Extend selection to end of this text"))
                }
                if (hasSelection()) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_COPY)
            }

            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                if (closed || !active || rows[view] !== boundRow) return false
                val row = boundRow
                if (action == AccessibilityNodeInfo.ACTION_SET_SELECTION) {
                    val prepared = preparedText ?: return false
                    val first = args?.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, -1) ?: -1
                    val last = args?.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, -1) ?: -1
                    if (first !in 0..row.displayLength || last !in 0..row.displayLength) return false
                    list.requestFocus()
                    val range = nativeSelectionGraphemeRange(prepared, row.sourceOffset(first), row.sourceOffset(last))
                    setSelection(range.first, range.second)
                    return true
                }
                if (action == START_HERE) {
                    if (preparedText == null) return false
                    list.requestFocus()
                    val point = MarkdownRangePoint(row.start)
                    return setTouchRange(point, point)
                }
                if (action == EXTEND_HERE && anchor.source >= 0) {
                    if (preparedText == null) return false
                    list.requestFocus()
                    return setTouchRange(anchor, MarkdownRangePoint(row.start + row.length))
                }
                if (action == AccessibilityNodeInfo.ACTION_COPY && hasSelection()) return copy()
                return super.performAccessibilityAction(host, action, args)
            }
        }
        (view as? ReaderSelectionText)?.bindSelectionPalette(appControlPalette)
        paint(view)
    }

    fun updateDiagrams(next: List<MarkdownDiagram>) {
        if (diagrams == next) return
        retireInteraction()
        diagrams = next
        labelText.clear()
        retainedLabelCharacters = 0
    }

    /** App chrome appearance is independent of the document's text and paper settings. */
    fun applyAppPalette(value: ControlPalette) {
        if (appControlPalette == value) return
        appControlPalette = value
        handles.bind(value)
        rows.keys.toList().forEach { view ->
            (view as? ReaderSelectionText)?.bindSelectionPalette(value)
            paint(view)
        }
        images.keys.toList().forEach { it.applyAppPalette(value) }
        list.invalidate()
    }

    fun bindImage(image: MarkdownLabelImage, start: Int) {
        if (images[image] != start) unbindImage(image)
        images[image] = start
        image.documentOwner = this
        image.applyAppPalette(appControlPalette)
        paintImage(image, start)
    }

    fun unbindImage(image: MarkdownLabelImage) {
        if (deferredEndpoint?.first === image) deferredEndpoint = null
        if (deferredExtend === image) deferredExtend = null
        images.remove(image)
        imageViewports.remove(image)
        waitingImages.remove(image)
        image.documentOwner = null
        image.documentRange = null
    }

    private fun requestImage(image: MarkdownLabelImage) {
        val request = image.requestRangeLabels ?: return
        if (image in waitingImages) return
        if (request()) waitingImages.add(image)
    }

    fun imageRequestFinished(image: MarkdownLabelImage) {
        waitingImages.remove(image)
    }

    fun imageRasterReady(image: MarkdownLabelImage) {
        images[image]?.let { start ->
            retainedLabelCharacters -= labelText.remove(start)?.retainedUnits ?: 0
            paintImage(image, start)
        }
    }

    fun imageReady(image: MarkdownLabelImage, page: PageText, viewport: MarkdownDiagramViewport = viewport()) {
        val start = images[image] ?: return
        waitingImages.remove(image)
        if (closed || !active || image.labelPage !== page) return
        imageViewports[image] = viewport
        if (deferredExtend === image) { deferredExtend = null; extendToImage(image) }
        val deferred = deferredEndpoint
        if (deferred?.first === image && anchor != unset) {
            deferredEndpoint = null
            labelPoint(image, start, page, deferred.second)?.let(::moveFocus)
        }
        paintImage(image, start)
        mode?.invalidateContentRect()
        list.invalidate()
    }

    fun startImageSelection(image: MarkdownLabelImage, word: NativeReaderPageSelection, held: Boolean): Boolean {
        val start = images[image] ?: return false
        if (closed || !active || !image.isAttachedToWindow || !list.hasWindowFocus()) return false
        val page = word.cachedPage ?: return false
        if (image.labelPage !== page) return false
        remember(start, page, image)
        setRange(MarkdownRangePoint(start, word.startOffset, page.text, page.mathStructure), MarkdownRangePoint(start, word.endOffset, page.text, page.mathStructure))
        list.requestFocus()
        if (held && gestureDownTime != Long.MIN_VALUE) {
            dragging = true
            wordStart = anchor
            wordEnd = focus
            awaitingWordDrag = true
            // The word was admitted from this exact down. Retain it until the pointer actually moves.
            dragDownTime = gestureDownTime
            list.parent?.requestDisallowInterceptTouchEvent(true)
        }
        showActions()
        return true
    }

    fun extendToImage(image: MarkdownLabelImage): Boolean {
        val start = images[image] ?: return false
        if (!active || anchor.source < 0) return false
        val page = image.labelPage ?: run {
            deferredExtend = image
            requestImage(image)
            if (image !in waitingImages) deferredExtend = null
            return deferredExtend != null
        }
        remember(start, page, image)
        setRange(anchor, MarkdownRangePoint(start, page.text.length, page.text, page.mathStructure))
        return true
    }

    internal fun copyRange() = copy()

    private fun paintImage(image: MarkdownLabelImage, start: Int) {
        val first = minOf(anchor, focus)
        val last = maxOf(anchor, focus)
        val included = hasSelection() && first.source <= start && (last.source > start || last.source == start && last.label >= 0)
        val page = image.labelPage
        // A fitted viewport can add or remove measured occurrences. Existing offsets belong
        // to the label stream on which the handles were placed, including after cache eviction.
        if (included && page != null && (anchor.source == start && !anchor.matches(page.text, page.mathStructure) ||
            focus.source == start && !focus.matches(page.text, page.mathStructure))) {
            retireInteraction()
            return
        }
        if (included && page == null && image.isShown) requestImage(image)
        image.documentRange = if (included && page != null) {
            remember(start, page, image)
            val from = if (first.source == start && first.label >= 0) first.label else 0
            val until = if (last.source == start && last.label >= 0) last.label else page.text.length
            val previous = image.documentRange
            if (previous != null && previous.cachedPage === page && previous.startOffset == from && previous.endOffset == until) return
            if (from >= until || until > page.text.length) null else
                nativeSelectionPageSlice(0, page, PointF(), PointF(), PointF(1f, 1f), from, until)
        } else null
    }

    /** Remove selection state before a recycled view is rebound to an unrelated row. */
    fun unbindRow(view: TextView) {
        if (rows.remove(view) == null) return
        (view as? ReaderSelectionText)?.setSelectionGrainRange(0, 0)
        (view.text as? Spannable)?.let { text ->
            text.getSpans(0, text.length, SelectionColor::class.java).forEach(text::removeSpan)
        }
        view.accessibilityDelegate = null
    }

    /** Feed the same events as the list; return true once a selection drag owns the gesture. */
    fun onTouchEvent(event: MotionEvent): Boolean {
        if (closed || !active) return false
        val owner = admission
        val previousDown = dispatchingDown
        if (event.actionMasked == MotionEvent.ACTION_DOWN) dispatchingDown = true
        try {
            publishInteraction()
            if (admission != owner) return false
            return handleTouchEvent(event)
        } finally {
            dispatchingDown = previousDown
            if ((event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) &&
                event.downTime == gestureDownTime) gestureDownTime = Long.MIN_VALUE
            publishInteraction()
        }
    }

    private fun handleTouchEvent(event: MotionEvent): Boolean {
        if (closed || !active) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            displacedGripDrag = null
            // A handle can take this DOWN before the detector sees it; retire its older timer first.
            gestureDownTime = Long.MIN_VALUE
            heldWordOrigin.set(event.rawX, event.rawY)
            deferredExtend = null
            deferredEndpoint = null
            if (dragging) {
                dragging = false
                draggingHandle = false
                displacedGripDrag = null
                dragDownTime = Long.MIN_VALUE
                list.removeCallbacks(autoScroll)
                list.parent?.requestDisallowInterceptTouchEvent(false)
            }
        } else if (dragging && event.downTime != dragDownTime) {
            // A retired stream cannot move or end a newer handle/long-press owner.
            return true
        }
        if (event.pointerCount != 1 || event.actionMasked == MotionEvent.ACTION_POINTER_DOWN ||
            event.actionMasked == MotionEvent.ACTION_POINTER_UP) {
            val owned = dragging
            clear()
            return owned
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN && !dragging) {
            updateHandles()
            val handle = handles.pick(event.x, event.y)
            if (handle != null) {
                cancelCopy()
                val first = minOf(anchor, focus)
                val last = maxOf(anchor, focus)
                val point = if (handle == NativeReaderSelectionHandle.Start) startHandle else endHandle
                anchor = if (handle == NativeReaderSelectionHandle.Start) last else first
                focus = if (handle == NativeReaderSelectionHandle.Start) first else last
                handleGrabX = point.x - event.x
                displacedGripDrag = if (pairedGripPlacement)
                    DisplacedGripDrag.atDown(handleClip.left, handleClip.right, event.x, point.x) else null
                // A drawable tip is at the exclusive line bottom; sample inside its text line.
                val textY = if (handle == NativeReaderSelectionHandle.Start) startHandleHitY else endHandleHitY
                handleGrabY = textY - event.y
                dragging = true
                wordStart = unset
                wordEnd = unset
                draggingHandle = true
                dragDownTime = event.downTime
                dragX = point.x
                dragY = textY
                list.requestFocus()
                list.parent?.requestDisallowInterceptTouchEvent(true)
                showActions()
                return true
            }
            if (mode != null || hasSelection()) clear()
        }
        if (!draggingHandle) {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) gestureDownTime = event.downTime
            detector.onTouchEvent(event)
        }
        if (!dragging) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (!updateDragEndpoint(event)) return true
                list.removeCallbacks(autoScroll)
                list.postOnAnimation(autoScroll)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                // UP can carry the last movement without a preceding MOVE. Keep a stationary
                // held word intact, and retain the last accepted endpoint when UP lands in a gap.
                if (event.actionMasked == MotionEvent.ACTION_UP) updateDragEndpoint(event)
                if (event.actionMasked == MotionEvent.ACTION_CANCEL) deferredEndpoint = null
                dragging = false
                draggingHandle = false
                displacedGripDrag = null
                dragDownTime = Long.MIN_VALUE
                list.removeCallbacks(autoScroll)
                list.parent?.requestDisallowInterceptTouchEvent(false)
                mode?.invalidateContentRect()
            }
        }
        return true
    }

    private fun updateDragEndpoint(event: MotionEvent): Boolean {
        if (!draggingHandle && awaitingWordDrag) {
            val dx = event.rawX - heldWordOrigin.x
            val dy = event.rawY - heldWordOrigin.y
            if (dx * dx + dy * dy <= touchSlop * touchSlop) return false
            awaitingWordDrag = false
        }
        dragX = if (draggingHandle) displacedGripDrag?.sample(event.x) ?: (event.x + handleGrabX) else event.x
        dragY = event.y + if (draggingHandle) handleGrabY else 0f
        offsetAt(dragX, dragY)?.let(::moveFocus)
        return true
    }

    fun onKeyEvent(event: KeyEvent): Boolean = keys.onKeyEvent(
        event, !closed && active && list.isAttachedToWindow && list.isShown, list.hasWindowFocus() && list.hasFocus(),
        if (hasSelection()) ({ copy(); Unit }) else null,
        if (source.isNotEmpty()) ({ selectAll(); showActions() }) else null,
    )

    fun resetKeyOwnership() {
        keys.reset()
        if (!list.hasWindowFocus() || !list.hasFocus()) {
            cancelCopy()
            deferredEndpoint = null
            deferredExtend = null
        }
    }

    fun retireInteraction() {
        keys.reset()
        if (anchor.source < 0 && mode == null && !dragging && gestureDownTime == Long.MIN_VALUE) return
        admission++
        clear()
    }

    fun dismissActions() {
        cancelCopy()
        deferredExtend = null
        deferredEndpoint = null
        gestureDownTime = Long.MIN_VALUE
        dragDownTime = Long.MIN_VALUE
        dragging = false
        draggingHandle = false
        displacedGripDrag = null
        list.removeCallbacks(autoScroll)
        list.parent?.requestDisallowInterceptTouchEvent(false)
        val finishing = mode
        finishing?.finish()
        if (mode === finishing) mode = null
        publishInteraction()
    }

    override fun close() {
        if (closed) return
        closed = true
        active = false
        admission++
        keys.reset()
        clear()
        rows.keys.toList().forEach(::unbindRow)
        images.keys.toList().forEach(::unbindImage)
        list.removeItemDecoration(decoration)
        list.removeOnScrollListener(selectionScroll)
        handles.clear()
        source = ""
        preparedText = null
        documentKey = null
    }

    private fun offsetAt(x: Float, y: Float, initialWord: Boolean = false): MarkdownRangePoint? {
        val listLocation = IntArray(2)
        list.getLocationOnScreen(listLocation)
        val screenX = listLocation[0] + x
        val screenY = listLocation[1] + y
        val visible = Rect()
        for ((image, start) in images) {
            if (!image.isShown || !image.getGlobalVisibleRect(visible) || !visible.contains(screenX.toInt(), screenY.toInt())) continue
            val pos = IntArray(2).also(image::getLocationOnScreen)
            val at = image.bitmapPoint(screenX - pos[0], screenY - pos[1]) ?: return null
            val page = image.labelPage
            if (page == null) {
                if (dragging) { deferredEndpoint = image to at; requestImage(image) }
                return null
            }
            deferredEndpoint = null
            return labelPoint(image, start, page, at)
        }
        deferredEndpoint = null
        val child = rows.keys.firstOrNull {
            it.isShown && it.getGlobalVisibleRect(visible) && visible.contains(screenX.toInt(), screenY.toInt())
        } ?: return null
        val row = rows[child] ?: return null
        val layout = child.layout ?: return null
        if (layout.lineCount == 0) return null
        val location = IntArray(2)
        child.getLocationOnScreen(location)
        val localY = (screenY - location[1] - child.totalPaddingTop + child.scrollY).toInt()
        val line = layout.getLineForVertical(localY.coerceAtLeast(0))
        val localX = screenX - location[0] - child.totalPaddingLeft + child.scrollX
        // Preserve the canonical hit until moveFocus chooses its lower/upper range edge.
        val caret = row.sourceOffset(layout.getOffsetForHorizontal(line, localX))
        return MarkdownRangePoint(if (initialWord) initialWordOffset(row, layout, line, localX, localY, caret) else caret)
    }

    /** A word starts at the touched cluster, whereas dragging still targets the nearest caret. */
    private fun initialWordOffset(row: Row, layout: Layout, line: Int, x: Float, y: Int, caret: Int): Int {
        val graphemes = preparedText?.graphemes ?: return caret
        if (!x.isFinite() || x < 0f || x >= layout.width ||
            y < layout.getLineTop(line) || y >= layout.getLineBottom(line)) return caret
        val clip = Region(0, layout.getLineTop(line), layout.width, layout.getLineBottom(line))
        val path = Path()
        val region = Region()
        var hit: Int? = null
        // At an exact caret boundary either adjacent cluster may contain the finger. Interior
        // UTF-16 hits share one canonical cluster, including clusters split across recycled rows.
        for (start in intArrayOf(graphemes.floor(caret), graphemes.floor((caret - 1).coerceAtLeast(0))).distinct()) {
            if (start >= source.length) continue
            val end = graphemes.ceiling(start + 1)
            val first = maxOf(start, row.start)
            val last = minOf(end, row.start + row.length)
            if (first >= last) continue
            val display = row.displayRange(first - row.start, last - row.start)
            val from = maxOf(display.first, layout.getLineStart(line))
            var until = minOf(display.last + 1, layout.getLineEnd(line))
            // A line terminator's selection path fills the blank remainder of the line.
            while (until > from && layout.text[until - 1] in "\r\n") until--
            if (from >= until) continue
            path.reset()
            layout.getSelectionPath(from, until, path)
            region.setPath(path, clip)
            if (!region.contains(x.toInt(), y)) continue
            if (hit != null) return caret // Ambiguous bidi/ligature geometry retains existing behavior.
            hit = start
        }
        return hit ?: caret
    }

    private fun labelPoint(image: MarkdownLabelImage, start: Int, page: PageText, at: PointF): MarkdownRangePoint? {
        val area = image.labelViewport()
        val scale = if (area == null) PointF(1f, 1f) else PointF(area.width(), area.height())
        return nativeNearestBoundary(page, at, scale, null)?.let { MarkdownRangePoint(start, it, page.text, page.mathStructure) }
    }

    private fun moveFocus(point: MarkdownRangePoint) {
        if (!draggingHandle && wordStart != unset) {
            if (point < wordStart) setTouchRange(wordEnd, point) else setTouchRange(wordStart, maxOf(wordEnd, point))
        } else setTouchRange(anchor, point)
    }

    private fun setTouchRange(start: MarkdownRangePoint, end: MarkdownRangePoint): Boolean {
        val range = nativeSelectionTouchRange(preparedText, start, end) ?: return false
        setRange(range.first, range.second)
        return true
    }

    private fun boundary(offset: Int): Int {
        return nativeSelectionBoundary(source, offset)
    }

    private fun setSelection(start: Int, end: Int) = setRange(MarkdownRangePoint(boundary(start)), MarkdownRangePoint(boundary(end)))

    private fun setRange(start: MarkdownRangePoint, end: MarkdownRangePoint) {
        // A new range must not inherit a delayed destruction from a retired action mode.
        if (mode == null) actionGeneration++
        if (anchor != start || focus != end) cancelCopy()
        deferredExtend = null
        anchor = start
        focus = end
        publishInteraction()
        repaint()
        mode?.invalidate()
        mode?.invalidateContentRect()
    }

    fun hasAnchor() = active && anchor.source >= 0

    fun hasSelection() = anchor.source >= 0 && focus.source >= 0 && !anchor.samePosition(focus)

    private fun repaint() {
        rows.keys.filter { it.isAttachedToWindow }.forEach(::paint)
        images.entries.toList().forEach { (image, start) -> paintImage(image, start) }
        list.invalidate()
    }

    private fun paint(view: TextView) {
        val drawing = view as? ReaderSelectionText
        val text = view.text as? Spannable
        if (text == null) { drawing?.setSelectionGrainRange(0, 0); return }
        text.getSpans(0, text.length, SelectionColor::class.java).forEach(text::removeSpan)
        val row = rows[view]
        if (row == null || !hasSelection()) { drawing?.setSelectionGrainRange(0, 0); return }
        val first = (minOf(anchor, focus).source - row.start).coerceIn(0, row.length)
        val last = (maxOf(anchor, focus).source - row.start).coerceIn(0, row.length)
        if (first < last) {
            val display = row.displayRange(first, last)
            text.setSpan(SelectionColor(appControlPalette.selection, allDocSelectionTextColor(appControlPalette)),
                display.first, display.last + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            drawing?.setSelectionGrainRange(display.first, display.last + 1)
        } else drawing?.setSelectionGrainRange(0, 0)
    }

    private fun cancelCopy() {
        val pending = copySignal ?: return
        pending.cancel()
        copySignal = null
        copyJob?.cancel()
        copyJob = null
        mode?.invalidate()
    }

    private fun copy(): Boolean {
        if (closed || !active || !hasSelection()) return false
        if (copySignal != null) return true
        val owner = documentKey ?: return false
        val limit = PageText.MAX_CHARACTERS
        val text = source
        val fences = diagrams
        val first = anchor
        val last = focus
        if (fences.isEmpty()) {
            val local = nativeSelectionCopy(text, first.source, last.source, limit)
            if (local == null) { Toast.makeText(list.context, "Select less text to copy.", Toast.LENGTH_SHORT).show(); return false }
            publishCopy(local)
            return true
        }
        val plannedViewport = viewport()
        val copyAppearance = readerAppearance()
        fun whole(diagram: MarkdownDiagram) = !(first.source == diagram.start && first.label >= 0 ||
            last.source == diagram.start && last.label >= 0)
        fun reusable(diagram: MarkdownDiagram, receipt: MarkdownRangeLabels?) = receipt?.takeIf {
            it.viewport?.readerPaper == plannedViewport.readerPaper && (!whole(diagram) || it.complete && it.viewport == plannedViewport)
        }
        var needsWorker = false
        val selected = renderedMarkdownCopy(text, fences, first, last, { diagram ->
            val cached = labelText[diagram.start]
            reusable(diagram, cached).also { accepted ->
                if (accepted == null && (cached == null || cached.viewport?.readerPaper != plannedViewport.readerPaper || cached.complete || diagram.engine == "mermaid" ||
                    diagram.engine == "dot" && whole(diagram) && cached.viewport != plannedViewport))
                    needsWorker = true
            }
        }, limit)
        if (selected != null) { publishCopy(selected); return true }
        val scope = copyScope
        val session = if (scope != null && needsWorker && plannedViewport.availableWidth > 0) sessionForCopy?.invoke(owner) else null
        if (scope == null || session == null) { copyUnavailable(); return false }
        val signal = CancellationSignal()
        copySignal = signal
        mode?.invalidate()
        if (mode == null) list.announceForAccessibility(list.context.getString(R.string.reader_copying))
        val known = labelText.toMap()
        copyJob = scope.launch {
            try {
                var partialDot: Pair<Int, MarkdownRangeLabels>? = null
                val payload = withContext(Dispatchers.IO) {
                    renderedMarkdownCopy(text, fences, first, last, { diagram ->
                        signal.throwIfCanceled()
                        val previous = known[diagram.start]
                        reusable(diagram, previous) ?: if (diagram.engine == "dot" && whole(diagram) &&
                            previous?.viewport == plannedViewport && !previous.complete) null else
                            session.render(diagram.renderSource, diagram.engine, signal, DiagramSelectionMode.SELECTION, plannedViewport.readerPaper).use { graphic ->
                                val width = plannedViewport.rasterWidth(graphic.width, graphic.height)
                                val labels = graphic.labelsForMarkdownCopy(width, whole(diagram), signal, copyAppearance)
                                labels?.let { MarkdownRangeLabels(it.text, it.complete, it.mathStructure, plannedViewport) }?.also {
                                    if (diagram.engine == "dot" && whole(diagram) && !it.complete) partialDot = diagram.start to it
                                }
                            }
                    }, limit)
                }
                if (copySignal === signal && documentKey == owner && !closed && active && list.hasWindowFocus() &&
                    list.isAttachedToWindow && anchor == first && focus == last && viewport() == plannedViewport &&
                    sessionForCopy?.invoke(owner) === session) {
                    partialDot?.let { (start, receipt) -> remember(start, receipt) }
                    if (payload == null) copyUnavailable() else publishCopy(payload)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: OperationCanceledException) { }
            catch (_: Exception) { if (copySignal === signal) copyUnavailable() }
            catch (_: OutOfMemoryError) { if (copySignal === signal) copyUnavailable() }
            finally {
                if (copySignal === signal) {
                    copySignal = null
                    copyJob = null
                    mode?.invalidate()
                }
            }
        }
        return true
    }

    private fun copyUnavailable() {
        Toast.makeText(list.context, "Could not copy the complete selected range.", Toast.LENGTH_SHORT).show()
    }

    private var nextSelectionCopyMarkerForTest: (() -> String?)? = null

    /** Marks one real write during a synchronous debug action; later worker copies are unmarked. */
    internal fun <T> withSelectionCopyMarkerForTest(marker: String, action: () -> T): T {
        check(BuildConfig.DEBUG && Looper.myLooper() == Looper.getMainLooper())
        check(nextSelectionCopyMarkerForTest == null)
        var pending: String? = marker
        nextSelectionCopyMarkerForTest = { pending.also { pending = null } }
        return try { action() } finally { nextSelectionCopyMarkerForTest = null }
    }

    private fun publishCopy(selected: String) {
        val clipboard = list.context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText("Document text", selected)
        if (BuildConfig.DEBUG) nextSelectionCopyMarkerForTest?.invoke()?.let { marker ->
            clip.description.extras = PersistableBundle().apply { putString(NATIVE_READER_COPY_TEST_MARKER, marker) }
        }
        clipboard.setPrimaryClip(clip)
        dismissActions()
    }

    private fun selectAll() {
        val body = articleBody
        setSelection(body?.first ?: 0, body?.let { it.last + 1 } ?: source.length)
    }

    private fun showActions() {
        if (closed || !active || mode != null || !list.isAttachedToWindow) return
        val ticket = admission
        val action = ++actionGeneration
        val created = list.startActionMode(object : ActionMode.Callback2() {
            override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
                if (ticket == admission && action == actionGeneration) visibleSelectionBounds(outRect)
                else outRect.setEmpty()
            }
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                if (closed || !active || ticket != admission || action != actionGeneration) return false
                menu.add(0, COPY, 0, android.R.string.copy).setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                menu.add(0, SELECT_ALL, 1, android.R.string.selectAll).setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
                return true
            }
            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
                if (closed || !active || ticket != admission || action != actionGeneration) return false
                menu.findItem(COPY)?.apply {
                    setTitle(if (copySignal == null) android.R.string.copy else R.string.reader_copying)
                    isEnabled = hasSelection() && copySignal == null
                }
                return true
            }
            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                if (closed || !active || ticket != admission || action != actionGeneration) return false
                return when (item.itemId) {
                    COPY -> copy()
                    SELECT_ALL -> { selectAll(); true }
                    else -> false
                }
            }
            override fun onDestroyActionMode(mode: ActionMode) {
                if (ticket != admission || action != actionGeneration) return
                actionGeneration++
                this@NativeTextSelection.mode = null
                cancelCopy()
                deferredExtend = null
                deferredEndpoint = null
                wordStart = unset
                wordEnd = unset
                waitingImages.toList().forEach { it.cancelRequest?.invoke() }
                waitingImages.clear()
                dragging = false
                draggingHandle = false
                displacedGripDrag = null
                dragDownTime = Long.MIN_VALUE
                list.removeCallbacks(autoScroll)
                list.parent?.requestDisallowInterceptTouchEvent(false)
                anchor = unset
                focus = unset
                repaint()
                publishInteraction()
            }
        }, ActionMode.TYPE_FLOATING)
        if (!closed && active && ticket == admission && action == actionGeneration) mode = created
        else created?.finish()
    }

    /** Native-styled handles decorate the canonical cross-row range; they never own its text. */
    private fun updateHandles() {
        pairedGripPlacement = false
        if (closed || !active || !hasSelection() || !list.isAttachedToWindow || !list.isShown ||
            !list.getLocalVisibleRect(visibleList)) {
            handles.clear()
            return
        }
        val density = list.resources.displayMetrics.densityDpi
        val uiMode = list.resources.configuration.uiMode
        if (density != handleDensity || uiMode != handleUiMode) {
            handles = ReaderSelectionGrips(list.context).apply { bind(appControlPalette) }
            handleDensity = density
            handleUiMode = uiMode
        }
        handleClip.set(visibleList)
        list.getLocationOnScreen(listLocation)
        val startVisible = endpoint(minOf(anchor, focus), true, startHandle)
        val endVisible = endpoint(maxOf(anchor, focus), false, endHandle)
        handles.setViewport(handleClip)
        handles.place(NativeReaderSelectionHandle.Start, startHandle.x, startHandle.y, startHandleRtl, startVisible)
        handles.place(NativeReaderSelectionHandle.End, endHandle.x, endHandle.y, endHandleRtl, endVisible)
        if (startVisible && endVisible) placeFractionGrip()
    }

    private fun placeFractionGrip() {
        val point = minOf(anchor, focus)
        val observation = mathGripObservation?.takeIf { it.hasCapacity }?.let { linkedMapOf<String, Any>(
            "source" to point.source, "label" to point.label,
            "anchorSource" to anchor.source, "anchorLabel" to anchor.label,
            "focusSource" to focus.source, "focusLabel" to focus.label) }
        fun note(key: String, value: Any) { observation?.set(key, value) }
        fun rect(key: String, value: RectF) {
            if (observation != null) note(key, listOf(value.left, value.top, value.right, value.bottom)
                .map { if (it.isFinite()) it else null })
        }
        fun finish(reason: String) {
            if (observation != null) { note("result", reason); mathGripObservation?.record(observation) }
        }
        if (point.label < 0) { finish("prose"); return }
        val image = images.entries.firstOrNull { it.value == point.source && it.key.isShown }?.key
            ?: run { finish("noImage"); return }
        val selected = image.documentRange ?: run { finish("noRange"); return }
        note("rangeStart", selected.startOffset); note("rangeEnd", selected.endOffset)
        val page = selected.cachedPage ?: run { finish("noPage"); return }
        note("pageIdentity", System.identityHashCode(page)); note("glyphs", page.glyphs.size)
        note("hasMath", page.mathStructure != null)
        val fraction = page.mathStructure?.leadingFractionBounds(selected.startOffset, page.glyphs)
            ?: run { finish("noLeadingFraction"); return }
        val area = image.labelViewport() ?: run { finish("noLabelViewport"); return }
        val item = list.findContainingItemView(image) ?: run { finish("noHolder"); return }
        val original = RectF()
        val other = RectF()
        if (!handles.copyCompleteArtworkBounds(NativeReaderSelectionHandle.Start, original) ||
            !handles.copyCompleteArtworkBounds(NativeReaderSelectionHandle.End, other)) {
            finish("incompleteArtwork"); return
        }
        rect("original", original); rect("other", other); rect("viewport", handleClip)
        note("rtl", startHandleRtl)
        val location = IntArray(2).also(image::getLocationOnScreen)
        val left = location[0] - listLocation[0] + area.left
        val top = location[1] - listLocation[1] + area.top
        val bodyRect = RectF(left + fraction.left * area.width(), top + fraction.top * area.height(),
            left + fraction.right * area.width(), top + fraction.bottom * area.height())
        if (bodyRect.isEmpty || !bodyRect.left.isFinite() || !bodyRect.top.isFinite() ||
            !bodyRect.right.isFinite() || !bodyRect.bottom.isFinite() ||
            !bodyRect.width().isFinite() || !bodyRect.height().isFinite()) { finish("invalidBody"); return }
        rect("body", bodyRect)
        fun bounds(value: RectF) = DiagramRect(value.left, value.top, value.right, value.bottom)
        val body = bounds(bodyRect)
        if (original.left >= body.right || original.right <= body.left ||
            original.top >= body.bottom || original.bottom <= body.top) { finish("alreadyClear"); return }
        val visible = Rect()
        val rootOrigin = android.graphics.Point()
        if (!list.getGlobalVisibleRect(visible, rootOrigin)) { finish("noVisibleList"); return }
        fun blocked(sweep: DiagramRect, attempt: String): Boolean {
            for (glyph in page.glyphs) {
                if ((glyph.end <= fraction.start || glyph.start >= fraction.end) && sweep.overlaps(
                    left + glyph.left * area.width(), top + glyph.top * area.height(),
                    left + glyph.right * area.width(), top + glyph.bottom * area.height())) {
                    note(attempt + "Reject", "glyph"); return true
                }
            }
            // Global visible bounds (including the dock) are root-relative, unlike image screen locations.
            fun intersectsVisible() = sweep.overlaps((visible.left - rootOrigin.x).toFloat(),
                (visible.top - rootOrigin.y).toFloat(), (visible.right - rootOrigin.x).toFloat(),
                (visible.bottom - rootOrigin.y).toFloat())
            fun obstacle(view: View, kind: String): Boolean {
                if (!view.isShown || !view.getGlobalVisibleRect(visible) || !intersectsVisible()) return false
                note(attempt + "Reject", kind)
                if (observation != null) note(attempt + "Obstacle", listOf(visible.left - rootOrigin.x,
                    visible.top - rootOrigin.y, visible.right - rootOrigin.x, visible.bottom - rootOrigin.y))
                return true
            }
            if (visibleDockBounds(visible) && !visible.isEmpty && intersectsVisible()) {
                note(attempt + "Reject", "dock"); return true
            }
            for (index in 0 until list.childCount) {
                val view = list.getChildAt(index)
                if (view !== item && obstacle(view, "neighborHolder")) return true
            }
            // Also preserve controls and text alongside this image inside its own holder.
            var child: View = image
            while (child !== item) {
                val parent = child.parent as? ViewGroup ?: run { note(attempt + "Reject", "missingParent"); return true }
                for (index in 0 until parent.childCount) {
                    val view = parent.getChildAt(index)
                    if (view !== child && obstacle(view, "holderSibling")) return true
                }
                child = parent
            }
            return false
        }
        val fitted = RectF()
        fun place(attempt: String, x: Float, y: Float, expectedLeft: Float? = null): Boolean {
            handles.place(NativeReaderSelectionHandle.Start, x, y, startHandleRtl, true)
            if (!handles.copyCompleteArtworkBounds(NativeReaderSelectionHandle.Start, fitted)) {
                note(attempt + "Reject", "incompleteArtwork"); return false
            }
            rect(attempt + "Fitted", fitted)
            if (expectedLeft != null && kotlin.math.abs(fitted.left - expectedLeft) > .01f) {
                note(attempt + "Reject", "horizontalFit"); return false
            }
            val sweep = fractionGripSweep(body, bounds(original), bounds(fitted), bounds(handleClip), bounds(other))
                ?: run { note(attempt + "Reject", "sweepAdmission"); return false }
            if (blocked(sweep, attempt)) return false
            val accepted = handles.pick(fitted.centerX(), fitted.centerY()) == NativeReaderSelectionHandle.Start &&
                handles.pick(other.centerX(), other.centerY()) == NativeReaderSelectionHandle.End
            if (!accepted) note(attempt + "Reject", "pickCenters")
            return accepted
        }
        // Single-grip placements retain the ordinary pointer translation and semantic anchors.
        if (place("stack", startHandle.x, fractionGripDisplayTop(body, bounds(original), bounds(other)))) {
            finish("stackPlaced"); return
        }
        val beside = fractionGripBeside(body, bounds(original), bounds(other), startHandleRtl)
        note("hasBeside", beside != null)
        if (beside != null && place("side", startHandle.x + beside.left - original.left, beside.top, beside.left)) {
            finish("sidePlaced"); return
        }
        val pair = fractionGripBesidePair(body, bounds(original), bounds(other), bounds(handleClip), startHandleRtl)
        if (pair != null) {
            handles.place(NativeReaderSelectionHandle.Start,
                startHandle.x + pair.leading.left - original.left, pair.leading.top, startHandleRtl, true)
            handles.place(NativeReaderSelectionHandle.End,
                endHandle.x + pair.trailing.left - other.left, endHandle.y, endHandleRtl, true)
            val trailing = RectF()
            fun matches(actual: RectF, expected: DiagramRect) =
                kotlin.math.abs(actual.left - expected.left) <= .01f &&
                    kotlin.math.abs(actual.top - expected.top) <= .01f &&
                    kotlin.math.abs(actual.right - expected.right) <= .01f &&
                    kotlin.math.abs(actual.bottom - expected.bottom) <= .01f
            if (handles.copyCompleteArtworkBounds(NativeReaderSelectionHandle.Start, fitted) &&
                handles.copyCompleteArtworkBounds(NativeReaderSelectionHandle.End, trailing) &&
                matches(fitted, pair.leading) && matches(trailing, pair.trailing)) {
                rect("pairStartFitted", fitted); rect("pairEndFitted", trailing)
                val firstSweep = fractionGripSweep(body, bounds(original), bounds(fitted), bounds(handleClip), bounds(trailing))
                val secondSweep = fractionGripTrailingSweep(body, bounds(other), bounds(trailing), bounds(handleClip), bounds(fitted))
                if (firstSweep != null && secondSweep != null &&
                    !blocked(firstSweep, "pairStart") && !blocked(secondSweep, "pairEnd") &&
                    handles.pick(fitted.centerX(), fitted.centerY()) == NativeReaderSelectionHandle.Start &&
                    handles.pick(trailing.centerX(), trailing.centerY()) == NativeReaderSelectionHandle.End) {
                    pairedGripPlacement = true
                    finish("pairPlaced"); return
                }
            }
            // Placement is transactional: a rejected pair restores both semantic endpoint decorations.
            handles.place(NativeReaderSelectionHandle.End, endHandle.x, endHandle.y, endHandleRtl, true)
        }
        handles.place(NativeReaderSelectionHandle.Start, startHandle.x, startHandle.y, startHandleRtl, true)
        finish("originalRetained")
    }

    private fun endpoint(point: MarkdownRangePoint, start: Boolean, out: PointF): Boolean {
        if (point.label >= 0) {
            val image = images.entries.firstOrNull { it.value == point.source && it.key.isShown }?.key ?: return false
            val selected = image.documentRange ?: return false
            val area = image.labelViewport() ?: return false
            if (!image.getGlobalVisibleRect(visibleRow)) return false
            image.getLocationOnScreen(rowLocation)
            val edge = if (start) selected.start else selected.end
            val x = rowLocation[0] + area.left + edge.x * area.width()
            val y = rowLocation[1] + area.top + edge.y * area.height()
            if (x !in visibleRow.left.toFloat()..visibleRow.right.toFloat() || y !in visibleRow.top.toFloat()..visibleRow.bottom.toFloat()) return false
            out.set(x - listLocation[0], y - listLocation[1])
            if (start) { startHandleRtl = selected.startRtl; startHandleHitY = out.y } else { endHandleRtl = selected.endRtl; endHandleHitY = out.y }
            return true
        }
        val offset = point.source
        for ((view, row) in rows) {
            val local = offset - row.start
            if (if (start) local !in 0 until row.length else local !in 1..row.length) continue
            if (!view.isAttachedToWindow || !view.isShown || !view.getGlobalVisibleRect(visibleRow)) continue
            val layout = view.layout ?: continue
            val display = if (start) row.projection?.displayGlyph(local) ?: local
                else row.projection?.displayRange(0, local)?.let { it.last + 1 } ?: local
            if (display !in 0..view.text.length || layout.lineCount == 0) continue
            val line = layout.getLineForOffset(display)
            view.getLocationOnScreen(rowLocation)
            val x = rowLocation[0] + view.totalPaddingLeft - view.scrollX + layout.getPrimaryHorizontal(display)
            val y = rowLocation[1] + view.totalPaddingTop - view.scrollY + layout.getLineBottom(line)
            if (x < visibleRow.left || x > visibleRow.right || y < visibleRow.top || y > visibleRow.bottom) continue
            out.set(x - listLocation[0], (y - listLocation[1]).toFloat())
            val textY = (rowLocation[1] + view.totalPaddingTop - view.scrollY +
                layout.getLineBaseline(line) - listLocation[1]).toFloat()
            if (start) startHandleHitY = textY else endHandleHitY = textY
            val probe = (if (start) display else display - 1).coerceIn(0, (view.text.length - 1).coerceAtLeast(0))
            val rtl = view.text.isNotEmpty() && layout.isRtlCharAt(probe)
            if (start) startHandleRtl = rtl else endHandleRtl = rtl
            return true
        }
        return false
    }

    private fun visibleSelectionBounds(out: Rect) {
        out.setEmpty()
        if (closed || !active || !hasSelection() || !list.getGlobalVisibleRect(visibleList)) return
        list.getLocationOnScreen(listLocation)
        selectionBounds.setEmpty()
        for ((view, row) in rows) {
            if (!view.isAttachedToWindow || !view.isShown || !view.getGlobalVisibleRect(visibleRow)) continue
            val first = (minOf(anchor, focus).source - row.start).coerceIn(0, row.length)
            val last = (maxOf(anchor, focus).source - row.start).coerceIn(0, row.length)
            if (first >= last) continue
            val layout = view.layout ?: continue
            val display = row.displayRange(first, last)
            selectionPath.reset()
            layout.getSelectionPath(display.first, display.last + 1, selectionPath)
            selectionPath.computeBounds(rowBounds, true)
            view.getLocationOnScreen(rowLocation)
            rowBounds.offset((rowLocation[0] + view.totalPaddingLeft - view.scrollX).toFloat(),
                (rowLocation[1] + view.totalPaddingTop - view.scrollY).toFloat())
            if (!rowBounds.intersect(visibleRow.left.toFloat(), visibleRow.top.toFloat(),
                    visibleRow.right.toFloat(), visibleRow.bottom.toFloat()) ||
                !rowBounds.intersect(visibleList.left.toFloat(), visibleList.top.toFloat(),
                    visibleList.right.toFloat(), visibleList.bottom.toFloat())) continue
            rowBounds.offset(-listLocation[0].toFloat(), -listLocation[1].toFloat())
            selectionBounds.union(rowBounds)
        }
        for (image in images.keys) {
            if (image.documentRange == null || !image.isAttachedToWindow) continue
            image.selectionBounds(out)
            if (out.isEmpty) continue
            image.getLocationOnScreen(rowLocation)
            out.offset(rowLocation[0] - listLocation[0], rowLocation[1] - listLocation[1])
            selectionBounds.union(RectF(out))
        }
        selectionBounds.roundOut(out)
    }

    private fun clear() {
        dismissActions()
        anchor = unset
        focus = unset
        wordStart = unset
        wordEnd = unset
        waitingImages.toList().forEach { it.cancelRequest?.invoke() }
        waitingImages.clear()
        labelText.clear()
        retainedLabelCharacters = 0
        repaint()
        publishInteraction()
    }

    private fun publishInteraction() {
        val next = documentKey?.takeIf {
            !closed && (hasSelection() || dragging || gestureDownTime != Long.MIN_VALUE || dispatchingDown)
        }
        val previous = reportedInteraction
        if (previous == next) return
        reportedInteraction = next
        if (previous != null) onInteraction(interactionOwner, false, previous)
        if (next != null && reportedInteraction == next && documentKey == next && !closed)
            onInteraction(interactionOwner, true, next)
    }

    private companion object {
        const val COPY = 1
        const val SELECT_ALL = 2
        const val START_HERE = 0x0102a001
        const val EXTEND_HERE = 0x0102a002
    }
}
