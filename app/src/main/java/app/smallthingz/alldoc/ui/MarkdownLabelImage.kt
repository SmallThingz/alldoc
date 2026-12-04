package app.smallthingz.alldoc.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.view.ActionMode
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityEvent
import android.widget.ImageView
import androidx.core.view.ViewCompat
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.engine.DiagramRect
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.TextBox
import kotlin.math.hypot
import smallthingz.ui.controls.ControlPalette
import smallthingz.ui.alldoc.AllDocSelectionHandlePainter

internal open class MarkdownLabelImage(context: Context) : ImageView(context) {
    private companion object { const val EXTEND_TO_DIAGRAM = 0x0102a002 }
    protected open val isMathExpression: Boolean get() = false
    var requestLabels: ((PointF?) -> Boolean)? = null
        set(value) {
            val changed = (field == null) != (value == null)
            field = value
            if (changed) sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        }
    var requestRangeLabels: (() -> Boolean)? = null
    var documentOwner: NativeTextSelection? = null
    var labelPage: PageText? = null
    var documentRange: NativeReaderPageSelection? = null
        set(value) {
            if (field == value) return
            field = value
            ViewCompat.setStateDescription(this, value?.let { "Selected: ${it.text}" })
            invalidate()
        }
    internal fun labelViewport() = viewport()
    var cancelRequest: (() -> Unit)? = null
    private var selected: NativeReaderPageSelection? = null
    val hasLabelSelection get() = selected != null || documentRange != null
    private var drag: NativeReaderSelectionDrag? = null
    private var actions: ActionMode? = null
    private var actionGeneration = 0L
    private val keys = NativeTextSelectionKeys()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var appControlPalette = nativeSystemControlPalette(context)
    private val fallbackHandlePainter = AllDocSelectionHandlePainter().apply { bind(appControlPalette) }
    private var handles: ReaderSelectionGrips? = null
    private var handleDensity = 0
    private var handleUiMode = 0
    private val handleArea = RectF()
    private var highlightBounds: RectF? = null
    private val handleDragArea = RectF()
    private val handleDragVisible = Rect()
    private val handleVisible = Rect()
    private val handleClip = RectF()
    private val startHandle = PointF()
    private val endHandle = PointF()
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var down: PointF? = null
    private var held = false
    private val press = Runnable {
        val point = down ?: return@Runnable
        val hit = bitmapPoint(point.x, point.y) ?: return@Runnable
        held = true
        requestLabels?.invoke(hit)
    }

    // Events arrive in child coordinates, including the parent's current scroll displacement.
    private fun viewport(bounds: RectF = RectF()): RectF? {
        bounds.set(drawable?.bounds ?: return null)
        imageMatrix.mapRect(bounds)
        bounds.offset(paddingLeft.toFloat(), paddingTop.toFloat())
        return bounds.takeUnless { it.isEmpty || !it.left.isFinite() || !it.top.isFinite() ||
            !it.right.isFinite() || !it.bottom.isFinite() }
    }

    internal fun bitmapPoint(x: Float, y: Float): PointF? {
        val area = viewport() ?: return null
        val visible = Rect()
        if (!getLocalVisibleRect(visible) || visible.isEmpty) return null
        return markdownLabelPoint(DiagramRect(area.left, area.top, area.right, area.bottom),
            DiagramRect(visible.left.toFloat(), visible.top.toFloat(), visible.right.toFloat(), visible.bottom.toFloat()),
            x, y)?.let { PointF(it.x, it.y) }
    }

    fun visibleBitmapBounds(): RectF? {
        val area = viewport() ?: return null
        val visible = Rect()
        if (!getLocalVisibleRect(visible)) return null
        val clipped = RectF(visible)
        if (!clipped.intersect(area)) return null
        return RectF((clipped.left - area.left) / area.width(), (clipped.top - area.top) / area.height(),
            (clipped.right - area.left) / area.width(), (clipped.bottom - area.top) / area.height())
    }

    private fun normalizedPoint(x: Float, y: Float, area: RectF) =
        PointF((x - area.left) / area.width(), (y - area.top) / area.height())

    /** Retained across artwork recreation and independent of the displayed bitmap. */
    fun applyAppPalette(value: ControlPalette) {
        if (appControlPalette == value) return
        appControlPalette = value
        handles?.bind(value)
        fallbackHandlePainter.bind(value)
        invalidate()
    }

    private fun updateHandles(value: NativeReaderPageSelection, area: RectF): ReaderSelectionGrips? {
        if (!getLocalVisibleRect(handleVisible)) return null
        handleClip.set(handleVisible)
        startHandle.set(area.left + value.start.x * area.width(), area.top + value.start.y * area.height())
        endHandle.set(area.left + value.end.x * area.width(), area.top + value.end.y * area.height())
        val density = resources.displayMetrics.densityDpi
        val uiMode = resources.configuration.uiMode
        val artwork = handles?.takeIf { density == handleDensity && uiMode == handleUiMode }
            ?: ReaderSelectionGrips(context).also {
                it.bind(appControlPalette)
                handles = it
                handleDensity = density
                handleUiMode = uiMode
            }
        artwork.setViewport(handleClip)
        artwork.place(NativeReaderSelectionHandle.Start, startHandle.x, startHandle.y, value.startRtl, handleAnchorVisible(startHandle))
        artwork.place(NativeReaderSelectionHandle.End, endHandle.x, endHandle.y, value.endRtl, handleAnchorVisible(endHandle))
        return artwork
    }

    private fun handleAnchorVisible(point: PointF): Boolean =
        point.x in handleClip.left..handleClip.right && point.y in handleClip.top..handleClip.bottom

    fun accept(value: NativeReaderPageSelection, hit: PointF?) {
        documentOwner?.let { owner ->
            owner.startImageSelection(this, value, hit != null && held && down != null)
            return
        }
        selected = value
        ViewCompat.setStateDescription(this, "Selected: ${value.text}")
        isFocusableInTouchMode = true
        requestFocus()
        if (hit != null && held && down != null) viewport()?.let { area ->
            drag = NativeReaderSelectionDrag(0, hit, NativeReaderSelectionHandle.End, false,
                initialSelection = value, initialPoint = hit, wordTolerance = PointF(),
                distanceScale = PointF(area.width(), area.height()))
            parent.requestDisallowInterceptTouchEvent(true)
        }
        invalidate()
        actions?.let { it.invalidateContentRect(); return }
        val generation = ++actionGeneration
        val created = startActionMode(object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                if (generation != actionGeneration) return false
                menu.add(0, android.R.id.copy, 0, android.R.string.copy)
                return true
            }
            override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false
            override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
                if (generation == actionGeneration) selectionBounds(outRect) else outRect.setEmpty()
            }
            override fun onActionItemClicked(mode: ActionMode, item: MenuItem) =
                generation == actionGeneration && item.itemId == android.R.id.copy && copyLabel()
            override fun onDestroyActionMode(mode: ActionMode) {
                if (generation != actionGeneration) return
                actions = null
                retire()
            }
        }, ActionMode.TYPE_FLOATING)
        if (generation == actionGeneration) actions = created else created?.finish()
    }

    internal fun selectionBounds(out: Rect) {
        out.setEmpty()
        val area = viewport() ?: return
        val visible = Rect()
        if (!getLocalVisibleRect(visible)) return
        val box = RectF()
        val rounded = Rect()
        for (label in (documentRange ?: selected)?.boxes.orEmpty()) {
            box.set(area.left + area.width() * label.left, area.top + area.height() * label.top,
                area.left + area.width() * label.right, area.top + area.height() * label.bottom)
            box.roundOut(rounded)
            if (rounded.intersect(visible)) out.union(rounded)
        }
    }

    private fun stopDrag() {
        if (drag != null) parent?.requestDisallowInterceptTouchEvent(false)
        drag = null
        handleDragArea.setEmpty()
    }

    private fun clearSelection() {
        keys.reset()
        stopDrag()
        selected = null
        handles?.clear()
        ViewCompat.setStateDescription(this, documentRange?.let { "Selected: ${it.text}" })
        isFocusableInTouchMode = false
        isFocusable = false
        invalidate()
    }

    fun retire() {
        removeCallbacks(press)
        down = null
        held = false
        cancelRequest?.invoke()
        actionGeneration++
        val previous = actions
        actions = null
        clearSelection()
        previous?.finish()
    }

    private fun copyLabel(): Boolean {
        val value = selected ?: return false
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Diagram label", value.text))
        retire()
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (requestLabels != null && !hasLabelSelection) {
            info.isLongClickable = true
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK,
                if (isMathExpression) "Select a visible word in the expression" else "Select a visible diagram word"))
        }
        if (documentOwner?.hasAnchor() == true && requestLabels != null)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(EXTEND_TO_DIAGRAM,
                if (isMathExpression) "Extend selection to end of expression" else "Extend selection to end of diagram"))
        (documentRange ?: selected)?.let {
            info.text = it.text
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_COPY)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(R.id.diagram_previous_word,
                if (isMathExpression) "Previous visible word in the expression" else "Previous visible diagram word"))
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(R.id.diagram_next_word,
                if (isMathExpression) "Next visible word in the expression" else "Next visible diagram word"))
        }
    }
    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (action == EXTEND_TO_DIAGRAM) return documentOwner?.extendToImage(this) == true
        if (action == AccessibilityNodeInfo.ACTION_COPY && documentRange != null) return documentOwner?.copyRange() == true
        if (action == AccessibilityNodeInfo.ACTION_LONG_CLICK && !hasLabelSelection) requestLabels?.let { return it(null) }
        if (action == AccessibilityNodeInfo.ACTION_COPY && selected != null) return copyLabel()
        if (action == R.id.diagram_previous_word || action == R.id.diagram_next_word) {
            val current = documentRange ?: selected ?: return false
            val page = current.cachedPage ?: return false
            val visible = visibleBitmapBounds() ?: return false
            val word = markdownVisibleWord(page, visible, current, action == R.id.diagram_next_word) ?: return false
            accept(word, null)
            return true
        }
        return super.performAccessibilityAction(action, arguments)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (selected != null && keys.onKeyEvent(event, isShown, isFocused && hasWindowFocus(),
                copy = { copyLabel() }, selectAll = {})) return true
        if (selected != null && event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            retire()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (!gainFocus && selected != null) retire()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val value = documentRange ?: selected ?: return
        val area = viewport(handleArea) ?: return
        // Preserve the translucent bitmap overlay; only its hue follows app chrome.
        paint.color = (appControlPalette.accent and 0x00ffffff) or 0x55000000
        fallbackHandlePainter.drawOverlay(canvas, this, inkBounds = {
            val bounds = highlightBounds ?: RectF().also { highlightBounds = it }
            value.highlightPath.computeBounds(bounds, true)
            bounds.set(area.left + bounds.left * area.width(),
                area.top + bounds.top * area.height(),
                area.left + bounds.right * area.width(),
                area.top + bounds.bottom * area.height())
            bounds
        }) { overlay ->
            overlay.translate(area.left, area.top)
            overlay.scale(area.width(), area.height())
            overlay.drawPath(value.highlightPath, paint)
        }
        if (documentRange != null) return
        val artwork = updateHandles(value, area) ?: return
        if (artwork.hasArtwork) {
            artwork.draw(canvas, this)
        } else {
            val radius = context.readerDp(6).toFloat()
            if (handleAnchorVisible(startHandle)) fallbackHandlePainter.drawDot(canvas, this, startHandle.x, startHandle.y, radius)
            if (handleAnchorVisible(endHandle)) fallbackHandlePainter.drawDot(canvas, this, endHandle.x, endHandle.y, radius)
        }
    }

    private fun beginHandle(x: Float, y: Float): Boolean {
        val value = selected ?: return false
        val area = viewport(handleArea) ?: return false
        val artwork = updateHandles(value, area) ?: return false
        val endpoint = if (artwork.hasArtwork) artwork.pick(x, y) else fallbackHandleAt(x, y)
        val movingStart = when (endpoint) {
            NativeReaderSelectionHandle.Start -> true
            NativeReaderSelectionHandle.End -> false
            null -> return false
        }
        drag = NativeReaderSelectionDrag(0, if (movingStart) value.end else value.start,
            if (movingStart) NativeReaderSelectionHandle.Start else NativeReaderSelectionHandle.End, false, value,
            normalizedPoint(x, y, area), distanceScale = PointF(area.width(), area.height()))
        handleDragArea.set(area)
        handleDragVisible.set(handleVisible)
        parent.requestDisallowInterceptTouchEvent(true)
        return true
    }

    private fun fallbackHandleAt(x: Float, y: Float): NativeReaderSelectionHandle? {
        if (!handleClip.contains(x, y)) return null
        fun distance(point: PointF) = if (handleAnchorVisible(point)) hypot(x - point.x, y - point.y)
            else Float.POSITIVE_INFINITY
        val start = distance(startHandle)
        val end = distance(endHandle)
        if (minOf(start, end) > context.readerDp(24)) return null
        return if (start < end) NativeReaderSelectionHandle.Start else NativeReaderSelectionHandle.End
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (requestLabels == null) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!beginHandle(event.x, event.y)) {
                    retire()
                    down = PointF(event.x, event.y)
                    postDelayed(press, ViewConfiguration.getLongPressTimeout().toLong())
                }
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                down?.let { if (hypot(event.x - it.x, event.y - it.y) > slop) {
                    removeCallbacks(press); down = null
                    if (held && drag == null) cancelRequest?.invoke()
                } }
                val source: PageText? = selected?.cachedPage
                val activeDrag = drag
                // The knob can be below the bitmap. Keep the finger offset from its text anchor.
                val point = if (activeDrag?.isHandleDrag == true) {
                    val area = viewport(handleArea)
                    if (area == null || area != handleDragArea ||
                        !getLocalVisibleRect(handleVisible) || handleVisible != handleDragVisible) {
                        // A different transform invalidates the grab offset for this gesture.
                        handleDragArea.setEmpty()
                        null
                    } else normalizedPoint(event.x, event.y, area)
                } else if (activeDrag != null) bitmapPoint(event.x, event.y) else null
                if (source != null && point != null) activeDrag?.cachedRangeSelection(source, point)?.let {
                    if (selected?.startOffset != it.startOffset || selected?.endOffset != it.endOffset)
                        ViewCompat.setStateDescription(this, "Selected: ${it.text}")
                    selected = it
                    invalidate()
                    actions?.invalidateContentRect()
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    removeCallbacks(press); down = null; held = false
                    stopDrag()
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> retire()
        }
        return true
    }
}

internal fun markdownVisibleWord(page: PageText, visible: RectF, current: NativeReaderPageSelection? = null,
    forward: Boolean = true): NativeReaderPageSelection? {
    val candidates = page.boxes.asSequence().filter { word ->
        word.right > visible.left && word.left < visible.right && word.bottom > visible.top && word.top < visible.bottom &&
            (current == null || if (forward) word.start >= current.endOffset else word.end <= current.startOffset)
    }
    val word = if (forward) candidates.minByOrNull(TextBox::start) else candidates.maxByOrNull(TextBox::end)
    return word?.let { nativeRenderedWordSelection(0, page, it) }
}
