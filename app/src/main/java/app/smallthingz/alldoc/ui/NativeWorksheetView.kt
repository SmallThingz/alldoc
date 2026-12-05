package app.smallthingz.alldoc.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.GestureDetector
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.LinearInterpolator
import app.smallthingz.alldoc.engine.SheetCellRange
import app.smallthingz.alldoc.engine.SheetFrame
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetRaster
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.state.SheetPosition
import app.smallthingz.alldoc.state.ViewportState
import smallthingz.ui.alldoc.AllDocFlingCarry
import smallthingz.ui.alldoc.AllDocSelectionHandlePainter
import smallthingz.ui.animation.SplineBasedFloatDecayAnimationSpec
import smallthingz.ui.components.NativeForegroundGrain
import smallthingz.ui.controls.ControlPalette
import smallthingz.ui.scroll.NativeScrollIndicatorPainter
import smallthingz.ui.unit.Density
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max

/** The live worksheet owns pixels and input; its host binds published content and controls. */
internal class NativeWorksheetView(
    context: Context,
    private val accessibilityEnabled: () -> Boolean = {
        context.getSystemService(AccessibilityManager::class.java)?.isEnabled == true
    },
) : View(context) {
    internal data class Style(
        val paper: Int, val header: Int, val label: Int, val outline: Int, val selection: Int,
        val labelSize: Float, val labelWeight: Int,
    )

    internal data class Actions(
        val allowed: () -> Boolean,
        val position: (SheetPosition) -> Unit,
        val request: (SheetViewport, SheetViewport, Double, Double) -> SheetFrame?,
        val viewport: (WorksheetSize, Float) -> Unit,
        val settled: () -> Unit,
        val direction: (Boolean) -> Unit,
        val tap: () -> Unit,
        val reveal: () -> Boolean,
        val select: (SheetCellRange?, SheetCellRange?, SheetCellRange?) -> Unit,
        val selection: () -> SheetCellRange?,
        val selectionAnchor: () -> SheetCellRange?,
        val selectionFocus: () -> SheetCellRange?,
        val textOpen: () -> Boolean,
        val copy: (SheetCellRange) -> Boolean,
        val focus: (Boolean) -> Unit,
        val layout: (Float, Float) -> Unit,
        val canvasMotion: () -> Unit = {},
        val requestExtended: ((SheetViewport, SheetViewport, Double, Double, Double) -> SheetFrame?)? = null,
        val zooming: (Boolean) -> Unit = {},
        val requestWithUpper: ((SheetViewport, SheetViewport, Double, Double, Double?, UpperDemand?) -> SheetFrame?)? = null,
        val upperRegions: () -> List<SheetRaster> = { emptyList() },
        val preparedUpperRegions: (() -> List<SheetRaster>)? = null,
        val canCommitUpper: (() -> Boolean)? = null,
    )

    internal data class UpperDemand(val visible: SheetViewport, val safeHeight: Double)

    private var actions: Actions? = null
    private var documentKey = Long.MIN_VALUE
    private var selectionRevision = Long.MIN_VALUE
    private var geometry: SheetGeometry? = null
    private var showFrozenPanes = true
    private var requestedPose = SheetPosition()
    private var poseCacheRequest: SheetPosition? = null
    private var poseCacheGeometry: SheetGeometry? = null
    private var poseCacheWidth = -1f
    private var poseCacheHeight = -1f
    private var poseCacheDensity = -1f
    private var poseCache = requestedPose
    private var frame: SheetFrame? = null
    private var selection: SheetCellRange? = null
    private var selectionAnchor: SheetCellRange? = null
    private var selectionFocus: SheetCellRange? = null
    private var loading = false
    private var error: String? = null
    private var selectionTextOpen = false
    private var style = Style(Color.WHITE, Color.LTGRAY, Color.DKGRAY, Color.GRAY, Color.BLUE, 12f, 500)
    private var released = false
    private var ownerRevision = 0L
    private var frameBindRevision = 0L
    private val actionIds = IntArray(Action.entries.size) { freshActionId() }
    private fun actionId(action: Action) = actionIds[action.ordinal]
    private fun invalidateSelectionActions() {
        actionIds[Action.COPY.ordinal] = freshActionId()
        actionIds[Action.CLEAR.ordinal] = freshActionId()
        actionIds[Action.SELECT.ordinal] = freshActionId()
    }
    private fun invalidateSelectionNavigation() {
        catchableFling = null
        interruptedFling = null
        for (action in selectionNavigationActions) actionIds[action.ordinal] = freshActionId()
    }
    private var rasterSize: WorksheetRasterSize? = null
    private var lastRequest: SheetViewport? = null
    private var lastVisibleRequest: SheetViewport? = null
    private var plannedPose: SheetPosition? = null
    private var plannedWidth = -1f
    private var plannedHeight = -1f
    private var plannedDensity = -1f
    private var plannedSafePaneHeight: Double? = null
    private var lastRequestedCamera: SheetPosition? = null
    private var lastUpperDemand: UpperDemand? = null
    private var notifiedViewport = WorksheetSize.Zero
    private var notifiedDensity = 0f
    private val density get() = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var appControlPalette = nativeSystemControlPalette(context)
    private val handlePainter = AllDocSelectionHandlePainter().apply { bind(appControlPalette) }
    private val foregroundGrain = NativeForegroundGrain().apply { bind(appControlPalette) }
    private val scrollIndicatorPainter = NativeScrollIndicatorPainter().apply { bind(appControlPalette) }
    private val foregroundBounds = RectF()

    fun applyControlPalette(palette: ControlPalette) {
        if (released || appControlPalette == palette) return
        appControlPalette = palette
        handlePainter.bind(palette)
        foregroundGrain.bind(palette)
        scrollIndicatorPainter.bind(palette)
        invalidate()
    }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = this@NativeWorksheetView.style.labelSize
        typeface = Typeface.create(Typeface.DEFAULT, this@NativeWorksheetView.style.labelWeight, false)
    }
    private data class AccessibilityState(val owner: Long, val sheet: Int?, val row: Int?, val column: Int?,
        val zoom: Int, val active: Boolean, val loading: Boolean, val error: String?,
        val selection: SheetCellRange?, val selectionFocus: SheetCellRange?, val textOpen: Boolean, val copyable: Boolean,
        val upperProjected: Boolean, val firstUpperCell: SheetCellRange?)
    private var accessibilityState: AccessibilityState? = null
    private var accessibilityPending = false
    private var retiringAccessibilityOwner = false
    private val columnLabelIndices = IntArray(COLUMN_LABEL_CACHE_SIZE)
    private val columnLabelWidths = FloatArray(COLUMN_LABEL_CACHE_SIZE)
    private val columnLabels = arrayOfNulls<String>(COLUMN_LABEL_CACHE_SIZE)
    private var measuredRowCount = Int.MIN_VALUE
    private var rowCountLabelWidth = 0f
    // Row text depends only on its number. Keep a bounded cache across pan, zoom and rebinds.
    private val rowLabelNumbers = IntArray(256)
    private val rowLabels = Array(rowLabelNumbers.size) { "" }
    private val target = RectF()
    private var headerWidth = 0f
    internal var headingHeight = 0f
        private set
    private var leadingRunway = 0
    private var laidOutLeadingRunway = 0
    private var upperExposure = 0f
    private var upperLiftLimit = 0.0
    private var upperFadeStarted = false
    private var frozenLiftReady = false
    private data class PresentedWorksheet(val camera: SheetPosition, val projection: WorksheetPaintProjection,
        val rasters: List<SheetRaster>, val baseOrigin: WorksheetPoint, val baseSize: WorksheetSize,
        val safeHeight: Float)

    private var heldUpperPaint: PresentedWorksheet? = null
    private var consideredUpper: PresentedWorksheet? = null

    private data class DrawnWorksheet(val paint: PresentedWorksheet, val owner: Long,
        val geometry: SheetGeometry, val frozen: Boolean, val obstruction: Int,
        val windowX: Int, val windowY: Int)
    private val drawnLocation = IntArray(2)
    private var drawnWorksheet: DrawnWorksheet? = null
    private var requiresDrawnProjection = false
    private data class PressedMapping(val projection: WorksheetPaintProjection,
        val geometry: SheetGeometry, val frozen: Boolean, val windowX: Int?, val windowY: Int?)
    private var pressedMapping: PressedMapping? = null
    private var pressedCell: SheetCellRange? = null
    private var pressedProjectionInvalid = false

    private fun clearHeldUpperPaint() {
        heldUpperPaint = null
        consideredUpper = null
    }
    private var upperObstruction = 0
    private val updateUpperDemand = Runnable {
        if (admitted()) {
            notifyAccessibilityState()
            invalidate()
        }
    }
    private val headerHeight get() = leadingRunway + headingHeight
    private var labelHeight = 0f
    private var baselineOffset = 0f
    private var selectionGutter = false
    private var paintExtension = 0
    private var laidOutPaintExtension = 0
    private var extendedSelectionToReveal: SheetCellRange? = null
    internal var acceptsExtendedPoint: (Float, Float) -> Boolean = { _, _ -> false }
    internal var acceptsUpperRunway: (Float) -> Boolean = { false }
    private val handleRadius get() = 7f * density
    private fun bodyExtent(size: Int, heading: Float): Float {
        val available = (size - heading).coerceAtLeast(0f)
        val gutter = if (selectionGutter) minOf(handleRadius, (available - 1f).coerceAtLeast(0f)) else 0f
        return available - gutter
    }
    private val bodyWidth get() = bodyExtent(width, headerWidth)
    private val safeHeight get() = (height - paintExtension).coerceAtLeast(0)
    private val bodyHeight get() = bodyExtent(safeHeight, headerHeight)
    // The safe body still reserves the selection handle radius. Extended document paint
    // continues beneath the dock through that margin; it must not become a blank strip.
    private val paintBodyHeight get() = if (paintExtension > 0)
        (height - headerHeight).coerceAtLeast(0f) else bodyExtent(height, headerHeight)
    private val origin get() = WorksheetPoint(headerWidth, headerHeight)
    internal val bodySize get() = WorksheetSize(bodyWidth, bodyHeight)
    internal val currentPosition: SheetPosition get() = displayPose()
    internal val headerSize: WorksheetPoint get() = origin

    private var acceptedTouch = false
    private var pointerSequenceOwned = false
    private var longPressed = false
    private var moving = false
    private var dirtyMotion = false
    private var multiple = false
    private var suppressTap = false
    private var touchStartX = 0f
    private var touchStartY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var lastSpan = 0f
    private var accumulatedX = 0f
    private var accumulatedY = 0f
    private var accumulatedScale = 1f
    private var velocity: VelocityTracker? = null
    private var velocityPointer = -1
    private var velocitySamples = 0
    private var handle: WorksheetSelectionHandle? = null
    private var handleInitial: SheetCellRange? = null
    private var handleFixed: SheetCellRange? = null
    private var handleAnchor: SheetCellRange? = null
    private var handleFocus: SheetCellRange? = null
    private var handleScale = 1.0
    private var handleGrabOffset = WorksheetPoint.Zero
    private var animation: ValueAnimator? = null
    private var motionRevision = 0L
    private var zooming = false

    private fun setZooming(value: Boolean): Boolean {
        if (zooming == value) return true
        val owner = ownerRevision
        val motion = motionRevision
        zooming = value
        actions?.zooming?.invoke(value)
        return ownerRevision == owner && motionRevision == motion
    }
    private class FlingAxis(density: Density, private val initial: Float) {
        private val decay = SplineBasedFloatDecayAnimationSpec(density)
        val duration = decay.getDurationNanos(0f, initial)
        fun position(time: Long): Float = decay.getValueFromNanos(time, 0f, initial)
        fun velocity(time: Long): Float = if (time < duration) decay.getVelocityFromNanos(time, 0f, initial) else 0f
    }

    private class Fling(density: Density, xVelocity: Float, yVelocity: Float, val device: Int) {
        val x = FlingAxis(density, xVelocity)
        val y = FlingAxis(density, yVelocity)
        var time = 0L
    }

    private class InterruptedFling(
        val owner: Long, val geometry: SheetGeometry, val pose: SheetPosition, val device: Int,
        val horizontal: Boolean, val carry: AllDocFlingCarry,
    )

    private var catchableFling: Fling? = null
    private var interruptedFling: InterruptedFling? = null
    private var copyKeyDown = false
    private var tapRevealed = false
    private var doubleTap = false
    private var tapOwner = Long.MIN_VALUE
    private val viewConfiguration = ViewConfiguration.get(context)
    private val slop = viewConfiguration.scaledTouchSlop.toFloat()
    private val wheelSettled = Runnable { finishMotion() }

    private fun admitted() = !released && isEnabled && isAttachedToWindow && isShown && actions?.allowed?.invoke() == true

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        // The platform default washes the entire raster with a focus tint. Keep authored
        // pixels intact and indicate keyboard focus with the edge outline below instead.
        defaultFocusHighlightEnabled = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = "Worksheet"
        setWillNotDraw(false)
        if (Build.VERSION.SDK_INT >= 29) isForceDarkAllowed = false
    }

    internal fun bind(
        key: Long, sheet: SheetGeometry?, position: SheetPosition, pixels: SheetFrame?,
        selected: SheetCellRange?, anchor: SheetCellRange?, focus: SheetCellRange?,
        active: Boolean, loading: Boolean, error: String?, selectionTextOpen: Boolean,
        style: Style, callbacks: Actions, showFrozenPanes: Boolean = true,
        selectionRevision: Long = 0L,
    ) {
        traceReaderStage("AllDoc.sheet.bind") {
            if (released) return
            val replacing = documentKey != key || requestedPose.sheet != position.sheet ||
                this.selectionRevision != selectionRevision
            if (replacing) {
                cancelRetiringOwnerMotion()
                extendedSelectionToReveal = null
                ownerRevision++
                for (index in actionIds.indices) actionIds[index] = freshActionId()
                documentKey = key
                this.selectionRevision = selectionRevision
                requestedPose = position
                lastRequest = null
                lastVisibleRequest = null
                plannedPose = null
                lastRequestedCamera = null
                upperExposure = 0f
                upperLiftLimit = 0.0
                upperFadeStarted = false
                frozenLiftReady = false
                clearHeldUpperPaint()
                drawnWorksheet = null
                lastUpperDemand = null
                upperObstruction = 0
                removeCallbacks(updateUpperDemand)
                notifiedViewport = WorksheetSize.Zero
                notifiedDensity = 0f
                frame = null
            } else if (!acceptedTouch && animation == null && requestedPose != position) {
                requestedPose = position
            }
            actions = callbacks
            val activeChanged = isEnabled != active
            if (!active && isEnabled) {
                cancelMotion(cancelTaps = true)
                clearHeldUpperPaint()
                drawnWorksheet = null
            }
            if (activeChanged && active) {
                // Retirement can clear deferral without scheduling while hidden.
                // Re-admit the latest pose once, even if its raster inputs did not change.
                lastRequest = null
                lastVisibleRequest = null
                plannedPose = null
            }
            isEnabled = active
            val geometryChanged = geometry !== sheet
            geometry = sheet?.takeIf { it.sheet.index == position.sheet }
            if (this.showFrozenPanes != showFrozenPanes) {
                upperFadeStarted = false
                frozenLiftReady = false
                clearHeldUpperPaint()
                catchableFling = null
                interruptedFling = null
            }
            this.showFrozenPanes = showFrozenPanes
            frameBindRevision++
            frame = pixels?.takeIf { it.viewport.sheet == position.sheet }
            if (selection != selected) invalidateSelectionActions()
            if (activeChanged || geometryChanged || selection != selected || selectionAnchor != anchor || selectionFocus != focus ||
                this.selectionTextOpen != selectionTextOpen) invalidateSelectionNavigation()
            selection = selected
            requestSelectionLayout()
            selectionAnchor = anchor
            selectionFocus = focus
            this.loading = loading
            this.error = error
            this.selectionTextOpen = selectionTextOpen
            val typographyChanged = this.style.labelSize != style.labelSize || this.style.labelWeight != style.labelWeight
            this.style = style
            if (typographyChanged) {
                textPaint.textSize = style.labelSize
                textPaint.typeface = Typeface.create(Typeface.DEFAULT, style.labelWeight.coerceIn(1, 1000), false)
                clearHeaderMeasurements()
            }
            textPaint.color = style.label
            if (geometryChanged || typographyChanged) {
                if (geometryChanged) {
                    clearHeldUpperPaint()
                    drawnWorksheet = null
                }
                cancelMotion(cancelTaps = true)
                geometry?.let { current ->
                    val bounded = requestedPose.normalized().let { it.copy(
                        x = it.x.coerceAtMost(current.sheet.width), y = it.y.coerceAtMost(current.sheet.height)) }
                    if (bounded != requestedPose) { requestedPose = bounded; callbacks.position(bounded); callbacks.settled() }
                }
                updateMetrics()
            }
            requestRaster()
            timeWorksheetStage("AllDoc.sheet.accessibility") { notifyAccessibilityState() }
            invalidate()
        }
    }

    private fun notifyAccessibilityState() {
        if (!isAttachedToWindow || released || retiringAccessibilityOwner) return
        val visible = presentedWorksheet()
        val pose = visible?.camera
        val upper = visible != null && leadingRunway > 0 && visible.projection.liftedPixels > 0 &&
            selection == null
        val current = AccessibilityState(ownerRevision, geometry?.sheet?.index,
            pose?.let { geometry?.rowAt(it.y) }, pose?.let { geometry?.columnAt(it.x) },
            pose?.let { (it.zoom * 100).toInt() } ?: 0,
            admitted(), loading && frame == null, error, selection, selectionFocus, selectionTextOpen,
            selection?.let { geometry?.canCopySelection(it) } == true,
            upper, if (upper) firstVisibleCell()?.range else null)
        val previous = accessibilityState
        if (previous != current) accessibilityPending = true
        if (accessibilityPending && !acceptedTouch && animation == null) {
            accessibilityState = current
            accessibilityPending = false
            // Compare to the last stable state so a handle drag publishes one selection change.
            if (previous != null && previous.owner == current.owner && current.active &&
                (previous.selection != current.selection || previous.selectionFocus != current.selectionFocus)) {
                if (!accessibilityEnabled()) return
                @Suppress("DEPRECATION")
                val event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
                event.contentChangeTypes = if (Build.VERSION.SDK_INT >= 30)
                    AccessibilityEvent.CONTENT_CHANGE_TYPE_STATE_DESCRIPTION else AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT
                sendAccessibilityEventUnchecked(event)
            } else sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        }
    }

    private fun matchesPoseContext(sheet: SheetGeometry, width: Float, height: Float, pixels: Float) =
        poseCacheGeometry === sheet && poseCacheWidth == width && poseCacheHeight == height && poseCacheDensity == pixels

    private fun displayPose(): SheetPosition {
        val sheet = geometry ?: return requestedPose
        val width = bodyWidth; val height = bodyHeight; val pixels = density
        if (poseCacheRequest === requestedPose && matchesPoseContext(sheet, width, height, pixels)) return poseCache
        poseCacheRequest = requestedPose
        poseCacheGeometry = sheet
        poseCacheWidth = width; poseCacheHeight = height; poseCacheDensity = pixels
        val bounded = worksheetTransform(requestedPose, sheet.sheet.width, sheet.sheet.height,
            width.toDouble(), height.toDouble(), pixels.toDouble(), 0.0, 0.0, 0.0, 0.0, 1f)
        poseCache = if (bounded == requestedPose) requestedPose else bounded
        return poseCache
    }

    private fun clearHeaderMeasurements() {
        // A null label invalidates the whole slot and releases its string.
        columnLabels.fill(null)
        measuredRowCount = Int.MIN_VALUE
    }

    private fun measureRowCountLabel(rowCount: Int): Float {
        if (measuredRowCount != rowCount) {
            rowCountLabelWidth = textPaint.measureText(rowCount.toString())
            measuredRowCount = rowCount
        }
        return rowCountLabelWidth
    }

    private fun rowLabel(row: Int): String {
        val number = row + 1
        val slot = row % rowLabels.size
        if (rowLabelNumbers[slot] == number) return rowLabels[slot]
        val label = number.toString()
        rowLabelNumbers[slot] = number
        rowLabels[slot] = label
        return label
    }

    private fun updateMetrics() {
        val metrics = textPaint.fontMetrics
        labelHeight = metrics.descent - metrics.ascent
        baselineOffset = -(metrics.ascent + metrics.descent) / 2f
        val headings = geometry?.sheet?.showHeadings != false
        headerWidth = if (!headings) 0f else max(44f * density, measureRowCountLabel(geometry?.sheet?.rowCount ?: 999) + 16f * density)
        headingHeight = if (!headings) 0f else max(28f * density, labelHeight + 8f * density)
        actions?.layout?.invoke(headerWidth, headerHeight)
        val next = bodySize
        val callback = actions?.viewport
        if (callback != null && (next != notifiedViewport || density != notifiedDensity)) {
            notifiedViewport = next
            notifiedDensity = density
            callback(next, density)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (released) return
        clearHeaderMeasurements()
        updateMetrics()
        requestRaster()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        laidOutPaintExtension = paintExtension
        laidOutLeadingRunway = leadingRunway
        cancelMotion(cancelTaps = true)
        updateMetrics()
        requestRaster()
    }

    internal fun setPaintExtension(pixels: Int) {
        if (paintExtension == pixels) return
        paintExtension = pixels
        forceLayout()
    }

    internal fun setLeadingRunway(pixels: Int): Boolean {
        // Once this view has an upper runway, keep the draw fence through
        // subsequent ordinary layout, including when the selection bar mounts.
        if (pixels > 0) requiresDrawnProjection = true
        if (leadingRunway == pixels) return false
        leadingRunway = pixels
        forceLayout()
        return true
    }

    internal fun applyUpperChromeFrame(exposure: Float, running: Boolean, obstructedBottom: Int) {
        val obstruction = obstructedBottom.coerceAtLeast(0)
        val oldReady = frozenLiftReady
        if (exposure == 0f && !running) {
            upperFadeStarted = false
            frozenLiftReady = false
            clearHeldUpperPaint()
        } else if (!upperFadeStarted && leadingRunway > 0) {
            upperFadeStarted = true
            // A cold frozen seam keeps its already-painted body. The decision is
            // latched for this visibility cycle, including reversal and raster
            // refinements; a worker publication cannot move the band by itself.
            frozenLiftReady = hasFrozenRows() && (actions?.canCommitUpper?.invoke() != false) &&
                fullUpperProjectionCovered()
            if (frozenLiftReady && actions?.canCommitUpper != null) {
                val camera = displayPose()
                // Seed from the already qualified raster set, including if the
                // next request changes before Canvas records the first fade.
                val projection = paintProjection(camera, exposure = exposure)
                heldUpperPaint = PresentedWorksheet(camera, projection, paintRasters(allowOutgoing = false),
                    origin, WorksheetSize(bodyWidth, paintBodyHeight), bodyHeight)
            }
        }
        if (upperExposure == exposure && upperObstruction == obstruction && oldReady == frozenLiftReady) return
        upperExposure = exposure
        upperObstruction = obstruction
        if (leadingRunway <= 0) return
        invalidate()
        if (!running) {
            removeCallbacks(updateUpperDemand)
            post(updateUpperDemand)
        }
    }

    private fun hasFrozenRows(): Boolean = showFrozenPanes && (geometry?.sheet?.freezeRows ?: 0) > 0

    private fun paintRasters(allowOutgoing: Boolean = true): List<SheetRaster> {
        val ordinary = frame?.regions.orEmpty()
        val upper = actions?.let {
            if (allowOutgoing) it.upperRegions() else (it.preparedUpperRegions ?: it.upperRegions)()
        }.orEmpty()
        // An outgoing seam tile can overlap newly published ordinary pixels at the
        // new scale. Paint it underneath the current frame, using only its exposed area.
        return if (upper.isEmpty()) ordinary else upper + ordinary
    }

    private fun rastersForProjection(projection: WorksheetPaintProjection): List<SheetRaster> =
        if (projection.liftedPixels > 0.0) paintRasters() else frame?.regions.orEmpty()

    internal fun fullUpperProjectionCovered(): Boolean {
        val sheet = geometry ?: return false
        return coversProjection(sheet, paintProjection(exposure = 1f), paintRasters(allowOutgoing = false))
    }

    private fun coversProjection(sheet: SheetGeometry, projection: WorksheetPaintProjection,
        ready: List<SheetRaster>): Boolean {
        if (ready.isEmpty()) return false
        val bounds = RectF()
        val rasters = ArrayList<RectF>(ready.size)
        return projection.panes(sheet, showFrozenPanes, bodyHeight).all { pane ->
            paneCanvasBounds(projection, pane, bounds)
            val x = projection.origin.x + ((sheet.sheet.width - pane.x) * projection.scale).toFloat()
            val y = projection.origin.y + ((sheet.sheet.height - pane.y) * projection.scale).toFloat()
            bounds.right = minOf(bounds.right, x)
            bounds.bottom = minOf(bounds.bottom, y)
            rasters.clear()
            for (raster in ready) {
                if (rasterCanvasBounds(raster, pane, projection, target) && RectF.intersects(bounds, target))
                    rasters.add(RectF(target))
            }
            worksheetDrawnRegionsCover(bounds, rasters)
        }
    }

    private fun worksheetPaintCandidate(): PresentedWorksheet {
        val camera = displayPose()
        val projection = paintProjection(camera)
        return PresentedWorksheet(camera, projection, rastersForProjection(projection), origin,
            WorksheetSize(bodyWidth, paintBodyHeight), bodyHeight)
    }

    /** Input observes only what onDraw recorded. Incompatible layout/owner
     * state declines positional input until that layout actually draws. */
    private fun presentedWorksheet(): PresentedWorksheet? {
        if (!requiresDrawnProjection) return worksheetPaintCandidate()
        val last = drawnWorksheet ?: return null
        if (last.owner != ownerRevision || last.geometry !== geometry || last.frozen != showFrozenPanes) return null
        getLocationInWindow(drawnLocation)
        if (last.windowX != drawnLocation[0] || last.windowY != drawnLocation[1]) return null
        val paint = last.paint
        return paint.takeIf {
            it.baseOrigin == origin && it.baseSize == WorksheetSize(bodyWidth, paintBodyHeight) &&
                it.safeHeight == bodyHeight
        }
    }

    private fun paintWorksheetForDraw(): PresentedWorksheet {
        val candidate = worksheetPaintCandidate()
        val camera = candidate.camera
        val projection = candidate.projection
        val sheet = geometry ?: return candidate
        if (projection.liftedPixels <= 0 || !hasFrozenRows() || actions?.canCommitUpper == null) return candidate
        val held = heldUpperPaint
        if (held != null && acceptedTouch && !moving && held.baseOrigin == candidate.baseOrigin &&
            held.baseSize == candidate.baseSize && held.safeHeight == candidate.safeHeight &&
            held.projection != projection && paintProjection(held.camera) == held.projection) return held
        if (candidate != consideredUpper) {
            consideredUpper = candidate
            if (coversProjection(sheet, projection, candidate.rasters)) {
                heldUpperPaint = candidate
                return candidate
            }
        }
        val current = heldUpperPaint ?: return candidate
        if (current === candidate || current == candidate) return current
        // A true relayout owns the new viewport. Within unchanged bounds a
        // worker may swap pixels, but never jump the hidden pane to a new mapping.
        if (current.baseOrigin != candidate.baseOrigin || current.baseSize != candidate.baseSize ||
            current.safeHeight != candidate.safeHeight) {
            clearHeldUpperPaint()
            return candidate
        }
        if (current.camera == camera && current.projection == projection) return current
        val priorProjection = paintProjection(current.camera)
        if (priorProjection == current.projection) return current
        val redrawn = current.copy(projection = priorProjection)
        if (coversProjection(sheet, priorProjection, current.rasters)) {
            heldUpperPaint = redrawn
            return redrawn
        }
        // Only chrome motion can vary the lift of a held camera. Do not
        // substitute the pending camera's incomplete raster set.
        return held ?: current
    }

    private fun inputObstruction(): Int = maxOf(upperObstruction,
        if (requiresDrawnProjection) drawnWorksheet?.obstruction ?: 0 else 0)

    private fun acceptsCanvasPoint(x: Float, y: Float, obstruction: Int = upperObstruction): Boolean = when {
        leadingRunway > 0 && y < maxOf(obstruction, leadingRunway) ->
            y >= obstruction && (y >= leadingRunway || acceptsUpperRunway(y))
        else -> paintExtension == 0 || y < safeHeight || acceptsExtendedPoint(x, y)
    }

    private fun paintProjection(camera: SheetPosition = displayPose(), height: Float = paintBodyHeight,
        exposure: Float = if (!hasFrozenRows() || frozenLiftReady) upperExposure else 0f): WorksheetPaintProjection = worksheetPaintProjection(camera,
        origin, WorksheetSize(bodyWidth, height), minOf(leadingRunway.toDouble(), upperLiftLimit), exposure,
        worksheetScale(camera.zoom, density.toDouble()))

    private fun requestSelectionLayout() {
        if (selectionGutter != (selection != null)) requestLayout()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (laidOutPaintExtension != paintExtension || laidOutLeadingRunway != leadingRunway) {
            laidOutPaintExtension = paintExtension
            laidOutLeadingRunway = leadingRunway
            cancelMotion(cancelTaps = true)
            updateMetrics()
            invalidate()
        }
        val next = selection != null
        if (selectionGutter != next) {
            val previouslyVisible = next && selectionFocusVisible()
            // Commit before callbacks can rebind. The ordinary layout combines this
            // body change with the host's measured selection row.
            selectionGutter = next
            cancelMotion()
            updateMetrics()
            if (previouslyVisible) revealSelectionAfterViewportShrink()
        }
        requestRaster()
    }

    private fun requestRaster() {
        timeWorksheetStage("AllDoc.sheet.requestRaster") {
            // The next ordinary layout owns the final body size; do not start work for
            // the stale size between selecting a cell and laying out its action row.
            if (selectionGutter != (selection != null)) return
            if (!admitted() || geometry == null || bodyWidth < 1f || bodyHeight < 1f) return
            val camera = displayPose()
            val width = bodyWidth
            val baseHeight = paintBodyHeight
            val pixels = density
            val scale = worksheetScale(camera.zoom, pixels.toDouble())
            // Keep the ordinary raster scale and native patch envelope even when the
            // visible request includes earlier source rows. Required tiles can batch
            // independently of this padded context.
            val previousSize = rasterSize
            val size = previousSize?.takeIf { it.width == width.toDouble() && it.height == baseHeight.toDouble() }
                ?: WorksheetRasterSize(width.toDouble(), baseHeight.toDouble()).also { rasterSize = it }
            val request = lastRequest?.takeIf {
                size === previousSize && lastRequestedCamera == camera && plannedDensity == pixels
            } ?: size.request(camera, scale)
            val ratio = request.scale / scale
            val visibleWidth = ceil(width * ratio).toInt().coerceIn(1, request.width)
            val lift = if (leadingRunway > 0) worksheetUpperLiftLimit(leadingRunway, baseHeight, visibleWidth, ratio) else 0.0
            if (upperLiftLimit != lift) {
                upperLiftLimit = lift
                invalidate()
            }
            val safePaneHeight = if (paintExtension > 0) bodyHeight / scale else null
            val seamChanged = plannedSafePaneHeight != safePaneHeight
            val prepared = paintProjection(camera, exposure = 1f)
            // Prewarm after ordinary demand even with chrome shown. A genuine
            // viewport move may retire it without ever changing the body frame.
            val upper = if (actions?.requestWithUpper != null && prepared.liftedPixels > 0.0) UpperDemand(
                SheetViewport(camera.sheet, camera.x, prepared.pose.y, request.scale, visibleWidth,
                    ceil(prepared.size.height * ratio).toInt()).checked(), bodyHeight / scale) else null
            if (lastRequest == request && lastVisibleRequest != null && lastUpperDemand == upper && plannedPose == camera &&
                plannedWidth == width && plannedHeight == baseHeight && plannedDensity == pixels && !seamChanged) return
            val visible = SheetViewport(camera.sheet, camera.x, camera.y, request.scale, visibleWidth,
                ceil(baseHeight * ratio).toInt().coerceIn(1, request.height)).checked()
            // Commit only validated inputs, before a request callback can synchronously rebind.
            plannedPose = camera
            plannedWidth = width; plannedHeight = baseHeight; plannedDensity = pixels
            plannedSafePaneHeight = safePaneHeight
            if (request != lastRequest || visible != lastVisibleRequest || upper != lastUpperDemand || seamChanged) {
                val previous = lastRequestedCamera?.takeIf {
                    it.sheet == camera.sheet && it.zoom == camera.zoom && lastVisibleRequest?.scale == visible.scale
                }
                lastRequest = request
                lastVisibleRequest = visible
                lastUpperDemand = upper
                lastRequestedCamera = camera
                val revision = ownerRevision
                val bindRevision = frameBindRevision
                val dx = previous?.let { camera.x - it.x } ?: 0.0
                val dy = previous?.let { camera.y - it.y } ?: 0.0
                val extended = actions?.requestExtended
                val withUpper = actions?.requestWithUpper
                val accepted = when {
                    withUpper != null -> withUpper(request, visible, dx, dy, safePaneHeight, upper)
                    safePaneHeight != null && extended != null -> extended(request, visible, dx, dy, safePaneHeight)
                    else -> actions?.request?.invoke(request, visible, dx, dy)
                }
                if (accepted != null && ownerRevision == revision && frameBindRevision == bindRevision &&
                    lastRequest == request && lastVisibleRequest == visible && lastUpperDemand == upper &&
                    plannedSafePaneHeight == safePaneHeight && accepted.viewport.sheet == camera.sheet) frame = accepted
            }
        }
    }

    private fun publishPose(next: SheetPosition): Boolean {
        if (next == requestedPose) return false
        requestedPose = next
        dirtyMotion = true
        timeWorksheetStage("AllDoc.sheet.position") { actions?.position?.invoke(next) }
        requestRaster()
        invalidate()
        return true
    }

    private fun move(dx: Float, dy: Float, scale: Float = 1f, focusX: Float = bodyWidth / 2f, focusY: Float = bodyHeight / 2f): Boolean {
        return timeWorksheetStage("AllDoc.sheet.move") moveStage@{
            if (!admitted()) return@moveStage false
            val sheet = geometry ?: return@moveStage false
            // Recognized canvas intent also counts at a clamped edge and on either axis.
            if (dx != 0f || dy != 0f || scale != 1f) actions?.canvasMotion?.invoke()
            val current = displayPose()
            val width = bodyWidth; val height = bodyHeight; val pixels = density
            val next = timeWorksheetStage("AllDoc.sheet.transform") {
                worksheetTransform(current, sheet.sheet.width, sheet.sheet.height,
                    width.toDouble(), height.toDouble(), pixels.toDouble(),
                    focusX.toDouble(), focusY.toDouble(), dx.toDouble(), dy.toDouble(), scale)
            }
            if (next == current) return@moveStage false
            // The transform already bounded this pose. After the synchronous position callback,
            // displayPose still checks the requested reference and the full clamp context.
            if (geometry === sheet && matchesPoseContext(sheet, width, height, pixels)) {
                poseCacheRequest = next
                poseCache = next
            }
            if (!publishPose(next)) return@moveStage false
            if (abs(dy) > abs(dx) && dy != 0f) actions?.direction?.invoke(dy < 0f)
            true
        }
    }

    private fun finishMotion() {
        if (!setZooming(false)) return
        removeCallbacks(wheelSettled)
        if (dirtyMotion) {
            dirtyMotion = false
            actions?.settled?.invoke()
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SCROLLED)
        }
        notifyAccessibilityState()
    }

    internal fun cancelMotion(cancelTaps: Boolean = true) {
        if (cancelTaps) {
            val now = android.os.SystemClock.uptimeMillis()
            val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
            try { taps.onTouchEvent(event) } finally { event.recycle() }
        }
        motionRevision++
        catchableFling = null
        interruptedFling = null
        val previous = animation
        animation = null
        previous?.cancel()
        acceptedTouch = false
        moving = false
        suppressTap = true
        velocity?.recycle(); velocity = null
        handle = null
        handleGrabOffset = WorksheetPoint.Zero
        parent?.requestDisallowInterceptTouchEvent(false)
        finishMotion()
    }

    private fun cancelRetiringOwnerMotion() {
        // Settlement can synchronously rebind. Defer accessibility until new owner state is installed.
        val alreadyRetiring = retiringAccessibilityOwner
        retiringAccessibilityOwner = true
        try {
            cancelMotion()
        } finally {
            accessibilityState = null
            accessibilityPending = false
            retiringAccessibilityOwner = alreadyRetiring
        }
    }

    internal fun release() {
        clearHeldUpperPaint()
        drawnWorksheet = null
        if (released) return
        released = true
        removeCallbacks(updateUpperDemand)
        cancelRetiringOwnerMotion()
        pointerSequenceOwned = false
        ownerRevision++
        actions?.viewport?.invoke(WorksheetSize.Zero, 0f)
        actions = null
        frame = null
        geometry = null
        plannedPose = null
        poseCacheRequest = null
        poseCacheGeometry = null
        clearHeaderMeasurements()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateMetrics()
        requestRaster()
        notifyAccessibilityState()
    }

    override fun onDetachedFromWindow() {
        clearHeldUpperPaint()
        drawnWorksheet = null
        removeCallbacks(updateUpperDemand)
        lastRequestedCamera = null
        upperExposure = 0f
        upperLiftLimit = 0.0
        upperFadeStarted = false
        frozenLiftReady = false
        lastUpperDemand = null
        upperObstruction = 0
        cancelMotion()
        invalidateSelectionNavigation()
        super.onDetachedFromWindow()
    }
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) { copyKeyDown = false; cancelMotion() }
        invalidate()
    }
    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (!gainFocus) copyKeyDown = false
        actions?.focus?.invoke(gainFocus)
        invalidate()
    }

    private fun select(range: SheetCellRange?, anchor: SheetCellRange? = range, focus: SheetCellRange? = range) {
        val normalized = range?.normalized()?.let { geometry?.expandSelection(it) ?: it }
        if (selection != normalized) invalidateSelectionActions()
        if (selection != normalized || selectionAnchor != anchor || selectionFocus != focus) invalidateSelectionNavigation()
        selection = normalized
        selectionAnchor = anchor
        selectionFocus = focus
        actions?.select?.invoke(normalized, anchor, focus)
        requestSelectionLayout()
        invalidate()
        notifyAccessibilityState()
    }

    private fun synchronizeSelection() {
        val current = actions ?: return
        val range = current.selection()
        val anchor = current.selectionAnchor()
        val focus = current.selectionFocus()
        val textOpen = current.textOpen()
        if (selection != range || selectionAnchor != anchor || selectionFocus != focus ||
            selectionTextOpen != textOpen) invalidateSelectionNavigation()
        if (selection != range) {
            // Clear can revoke selection before composition rebinds the View.
            if (handle != null) cancelMotion()
            invalidateSelectionActions()
            selection = range
            requestSelectionLayout()
            invalidate()
        }
        selectionAnchor = anchor
        selectionFocus = focus
        selectionTextOpen = textOpen
    }

    private data class PaintedCell(val range: SheetCellRange, val point: WorksheetPoint)

    private fun cellAt(x: Float, y: Float): SheetCellRange? {
        val sheet = geometry ?: return null
        val paint = presentedWorksheet() ?: return null
        val projection = paint.projection
        return paintedCellAt(sheet, projection, projection.panes(sheet, showFrozenPanes, paint.safeHeight),
            WorksheetPoint(x, y), paint.rasters)?.range
    }

    private fun paintedCellAt(sheet: SheetGeometry, projection: WorksheetPaintProjection,
        panes: List<WorksheetPane>, point: WorksheetPoint, rasters: List<SheetRaster>): PaintedCell? {
        if (!acceptsCanvasPoint(point.x, point.y, inputObstruction())) return null
        val pane = projection.paneAt(panes, point) ?: return null
        // A shifted frozen seam can expose new source below the old body origin as
        // well as above it. Qualify every mapped point while the lift is active.
        if (projection.liftedPixels > 0.0) {
            val covered = rasters.any { region ->
                rasterCanvasBounds(region, pane, projection, target) && target.contains(point.x, point.y)
            }
            if (!covered) return null
        }
        val range = worksheetCellAt(sheet, projection.pose.copy(x = pane.x, y = pane.y), projection.origin,
            projection.size, point, density.toDouble()) ?: return null
        return PaintedCell(range, point)
    }

    private fun firstVisibleCell(): PaintedCell? {
        val sheet = geometry ?: return null
        val paint = presentedWorksheet() ?: return null
        val projection = paint.projection
        val origin = projection.origin
        val top = if (leadingRunway > 0) maxOf(origin.y, inputObstruction().toFloat()) else origin.y
        val panes = projection.panes(sheet, showFrozenPanes, paint.safeHeight)
        val regions = paint.rasters
        paintedCellAt(sheet, projection, panes, WorksheetPoint(origin.x, top), regions)?.let { return it }
        if (projection.liftedPixels == 0.0) return null
        // Find the first actual drawable pixel in each pane/tile intersection.
        // A missing upper tile must not remove entry to the retained body.
        val clip = RectF()
        var first: PaintedCell? = null
        for (pane in panes) {
            paneCanvasBounds(projection, pane, clip)
            for (region in regions) {
                if (!rasterCanvasBounds(region, pane, projection, target) || !target.intersect(clip)) continue
                val x = ceil(target.left - .5f) + .5f
                val firstY = ceil(maxOf(top, target.top) - .5f) + .5f
                // Continue in the same tile after any obstructed part of the runway.
                val y = if (firstY < leadingRunway && !acceptsUpperRunway(firstY)) leadingRunway + .5f else firstY
                if (!target.contains(x, y)) continue
                val previous = first?.point
                if (previous != null && (y > previous.y || y == previous.y && x >= previous.x)) continue
                first = paintedCellAt(sheet, projection, panes, WorksheetPoint(x, y), regions) ?: first
            }
        }
        return first
    }

    private fun selectPaintedCell(range: SheetCellRange, y: Float) {
        val sheet = geometry ?: return
        if ((paintExtension > 0 && y >= safeHeight) ||
            (upperExposure > 0f && leadingRunway > 0 &&
                !rangeVisible(sheet, range, paintProjection(height = bodyHeight, exposure = 0f)))) {
            extendedSelectionToReveal = range
        }
        select(range)
    }

    private fun selectFirstVisible(): Boolean {
        if (!admitted()) return false
        val cell = firstVisibleCell() ?: return false
        selectPaintedCell(cell.range, cell.point.y)
        return true
    }

    private fun focusedCell(sheet: SheetGeometry, range: SheetCellRange): SheetCellRange =
        selectionFocus ?: sheet.cellRange(range.lastRow, range.lastColumn)

    private fun moveSelection(row: Int, column: Int, extend: Boolean, requireNewCell: Boolean = false): Boolean {
        if (!admitted()) return false
        val selected = selection ?: return false
        val sheet = geometry ?: return false
        val focus = focusedCell(sheet, selected)
        val hit = worksheetSelectionFocusStep(sheet, focus, row, column)
        if (requireNewCell && hit == focus) return false
        val revealed = worksheetSelectionRevealPosition(sheet, displayPose(), focus, hit, bodySize, density.toDouble(), row, column)
        if (extend) {
            val anchor = selectionAnchor ?: sheet.cellRange(selected.firstRow, selected.firstColumn)
            select(anchor.bounds(hit), anchor, hit)
        } else select(hit)
        cancelMotion()
        if (revealed != displayPose()) publishPose(revealed)
        finishMotion()
        return true
    }

    internal fun isSelectionFocusVisible(): Boolean {
        synchronizeSelection()
        return selectionFocusVisible()
    }

    internal fun takeExtendedSelectionReveal(): Boolean {
        val pending = extendedSelectionToReveal
        extendedSelectionToReveal = null
        return pending != null && pending == selectionFocus
    }

    private fun selectionFocusVisible(): Boolean {
        val sheet = geometry ?: return false
        val selected = selection ?: return false
        val focus = selectionFocus ?: sheet.cellRange(selected.lastRow, selected.lastColumn)
        return rangeVisible(sheet, focus, paintProjection(height = bodyHeight))
    }

    private fun rangeVisible(sheet: SheetGeometry, focus: SheetCellRange, projection: WorksheetPaintProjection): Boolean {
        val origin = projection.origin
        val scale = projection.scale.toFloat()
        // Frozen panes already show their cells independently of the scrolling origin.
        // Match the current drawing projection, including the obscured upper edge.
        return projection.panes(sheet, showFrozenPanes, bodyHeight).any { pane ->
            val bounds = worksheetSelectionBounds(sheet, projection.pose.copy(x = pane.x, y = pane.y),
                origin, focus, density.toDouble())
            val top = origin.y + (pane.top * scale).toFloat()
            bounds.left >= origin.x + (pane.left * scale).toFloat() &&
                bounds.top >= (if (leadingRunway > 0) maxOf(top, upperObstruction.toFloat()) else top) &&
                bounds.right <= origin.x + (pane.right * scale).toFloat() &&
                bounds.bottom <= origin.y + (pane.bottom * scale).toFloat()
        }
    }

    internal fun revealSelectionAfterViewportShrink() {
        synchronizeSelection()
        if (!admitted() || acceptedTouch || animation != null || isSelectionFocusVisible()) return
        val sheet = geometry ?: return
        val selected = selection ?: return
        val focus = selectionFocus ?: sheet.cellRange(selected.lastRow, selected.lastColumn)
        val pose = displayPose()
        val scrolling = paintProjection(pose, height = bodyHeight, exposure = 0f)
            .panes(sheet, showFrozenPanes, bodyHeight).firstOrNull { !it.frozenX && !it.frozenY } ?: return
        val next = worksheetSelectionRevealPosition(sheet, pose, focus, focus, bodySize,
            density.toDouble(), 0, 0, revealSameFocus = true, pinnedWidth = scrolling.left, pinnedHeight = scrolling.top)
        if (next == pose) return
        cancelMotion()
        publishPose(next)
        finishMotion()
    }

    private fun step(x: Float, y: Float): Boolean {
        if (!admitted()) return false
        cancelMotion()
        val changed = move(-x, -y)
        finishMotion()
        return changed
    }

    private fun animateZoom(x: Float, y: Float, target: Float): Boolean {
        if (!admitted()) return false
        val sheet = geometry ?: return false
        val retiringOwner = ownerRevision
        val expectedMotion = motionRevision + 1
        cancelMotion()
        // Retirement can synchronously rebind through zooming(false) or settlement.
        // Only our own single retirement may precede this request's new animation.
        if (!admitted() || ownerRevision != retiringOwner || motionRevision != expectedMotion ||
            geometry !== sheet) return false
        val start = displayPose()
        val end = target.coerceIn(.25f, ViewportState.MAX_ZOOM)
        if (start.zoom == end) return false
        // Animated zoom shares pinch's retained-pixel refinement window. The model
        // still renders uncovered demand; a synchronous owner change retires this start.
        if (selection == null && !selectionTextOpen && !setZooming(true)) return false
        val generation = motionRevision
        val owner = ownerRevision
        val animator = ValueAnimator.ofFloat(start.zoom, end).apply {
            duration = 220L
            interpolator = android.view.animation.PathInterpolator(.4f, 0f, .2f, 1f)
            addUpdateListener {
                if (generation != motionRevision || owner != ownerRevision) return@addUpdateListener
                if (!admitted()) { cancelMotion(); return@addUpdateListener }
                run {
                    val next = worksheetTransform(start, sheet.sheet.width, sheet.sheet.height,
                        bodyWidth.toDouble(), bodyHeight.toDouble(), density.toDouble(),
                        x.toDouble(), y.toDouble(), 0.0, 0.0, (it.animatedValue as Float) / start.zoom)
                    publishPose(next)
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(value: Animator) {
                    if (animation === value && generation == motionRevision && owner == ownerRevision) {
                        animation = null; finishMotion()
                    }
                }
            })
        }
        animation = animator
        animator.start()
        return true
    }

    private fun captureInterruptedFling(event: MotionEvent): InterruptedFling? {
        val fling = catchableFling ?: return null
        val sheet = geometry ?: return null
        if (event.deviceId != fling.device || event.pointerCount != 1 || selection != null || selectionTextOpen) return null
        val vx = fling.x.velocity(fling.time)
        val vy = fling.y.velocity(fling.time)
        val horizontal = abs(vx) >= abs(vy)
        val velocity = if (horizontal) vx else vy
        if (!hasFlingRunway(sheet, horizontal, velocity)) return null
        return InterruptedFling(ownerRevision, sheet, displayPose(), fling.device, horizontal,
            AllDocFlingCarry(event.downTime, velocity))
    }

    private fun hasFlingRunway(sheet: SheetGeometry, horizontal: Boolean, velocity: Float): Boolean {
        if (!velocity.isFinite() || velocity == 0f) return false
        val pose = displayPose()
        val sample = if (velocity < 0f) -1.0 else 1.0
        val next = worksheetTransform(pose, sheet.sheet.width, sheet.sheet.height,
            bodyWidth.toDouble(), bodyHeight.toDouble(), density.toDouble(), 0.0, 0.0,
            if (horizontal) sample else 0.0, if (horizontal) 0.0 else sample, 1f)
        return if (horizontal) next.x != pose.x else next.y != pose.y
    }

    private fun fling(xVelocity: Float, yVelocity: Float, catchable: Boolean, device: Int) {
        // Keep the same sampled splines available for a possible catch on the next DOWN.
        val fling = Fling(Density(context), xVelocity, yVelocity, device)
        val durationNanos = max(fling.x.duration, fling.y.duration)
        if (durationNanos <= 0L) { finishMotion(); return }
        val generation = motionRevision
        val owner = ownerRevision
        var previousX = 0f
        var previousY = 0f
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = (durationNanos / 1_000_000L).coerceAtLeast(1L)
            interpolator = LinearInterpolator()
            addUpdateListener {
                if (generation != motionRevision || owner != ownerRevision) return@addUpdateListener
                if (!admitted()) { cancelMotion(); return@addUpdateListener }
                val nanos = ((it.animatedValue as Float).toDouble() * durationNanos).toLong()
                fling.time = nanos
                val x = fling.x.position(nanos)
                val y = fling.y.position(nanos)
                val dx = x - previousX; val dy = y - previousY
                previousX = x; previousY = y
                if ((dx != 0f || dy != 0f) && !move(dx, dy)) cancelMotion()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(value: Animator) {
                    if (animation === value && generation == motionRevision && owner == ownerRevision) {
                        animation = null
                        catchableFling = null
                        finishMotion()
                    }
                }
            })
        }
        catchableFling = fling.takeIf { catchable }
        animation = animator
        animator.start()
    }

    private val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent) = true
        override fun onSingleTapUp(event: MotionEvent): Boolean {
            synchronizeSelection()
            if (!admitted() || tapOwner != ownerRevision || suppressTap || multiple) return false
            tapRevealed = selection == null && actions?.reveal?.invoke() == true
            return tapRevealed
        }
        override fun onSingleTapConfirmed(event: MotionEvent): Boolean {
            synchronizeSelection()
            if (!admitted() || tapOwner != ownerRevision || suppressTap || multiple) return false
            if (tapRevealed) { tapRevealed = false; return performClick() }
            if (selection == null) actions?.tap?.invoke()
            else if (pressedProjectionMatches()) {
                val cell = cellAt(event.x, event.y)
                if (cell == pressedCell) select(cell)
            }
            return performClick()
        }
        override fun onLongPress(event: MotionEvent) {
            synchronizeSelection()
            if (!admitted() || tapOwner != ownerRevision || suppressTap || multiple) return
            if (!pressedProjectionMatches()) return
            cellAt(event.x, event.y)?.takeIf { it == pressedCell }?.let {
                suppressTap = true
                longPressed = true
                requestFocus()
                selectPaintedCell(it, event.y)
            }
        }
        override fun onDoubleTap(event: MotionEvent): Boolean {
            // A quick regrab belongs to the selection handle, even when the tap
            // detector still remembers the preceding stationary handle gesture.
            if (!admitted() || tapOwner != ownerRevision || handle != null) return false
            suppressTap = true
            doubleTap = true
            return true
        }
        override fun onDoubleTapEvent(event: MotionEvent): Boolean {
            if (!admitted() || tapOwner != ownerRevision || !doubleTap) return false
            if (event.actionMasked == MotionEvent.ACTION_UP)
                return animateZoom(event.x - headerWidth, event.y - headerHeight, if (displayPose().zoom > 1.5f) 1f else 2f)
            return true
        }
    })

    override fun performClick(): Boolean { super.performClick(); return true }

    private inline fun withCentroid(event: MotionEvent, omit: Int = -1,
        consume: (Float, Float, Float) -> Unit) {
        var x = 0f; var y = 0f; var count = 0
        for (i in 0 until event.pointerCount) if (i != omit) { x += event.getX(i); y += event.getY(i); count++ }
        if (count == 0) { consume(lastX, lastY, 0f); return }
        x /= count; y /= count
        var span = 0f
        for (i in 0 until event.pointerCount) if (i != omit) span += hypot(event.getX(i) - x, event.getY(i) - y)
        consume(x, y, span / count)
    }

    private fun inputMapping(): PressedMapping? {
        val sheet = geometry ?: return null
        val presentation = presentedWorksheet() ?: return null
        // The detector retains DOWN in the worksheet's then-local coordinates.
        // Even a same-size ancestor translation can move those coordinates in the window.
        val record = if (requiresDrawnProjection) drawnWorksheet else null
        return PressedMapping(presentation.projection, sheet, showFrozenPanes, record?.windowX, record?.windowY)
    }

    private fun pressedProjectionMatches(): Boolean {
        val pressed = pressedMapping
        val current = inputMapping()
        if (pressed == null || current == null || pressed.geometry !== current.geometry ||
            pressed.frozen != current.frozen || pressed.projection != current.projection ||
            pressed.windowX != current.windowX || pressed.windowY != current.windowY)
            pressedProjectionInvalid = true
        return !pressedProjectionInvalid
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        synchronizeSelection()
        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            taps.onTouchEvent(event)
            val consumed = pointerSequenceOwned
            pointerSequenceOwned = false
            cancelMotion()
            return consumed
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            if (!admitted() || !acceptsCanvasPoint(event.x, event.y)) return false
            val interrupted = captureInterruptedFling(event)
            val takeoverRevision = motionRevision + 1
            cancelMotion(cancelTaps = false)
            requestFocus()
            // Settlement and focus callbacks can synchronously rebind the same sheet at a new pose.
            if (interrupted != null && takeoverRevision == motionRevision && interrupted.owner == ownerRevision &&
                interrupted.geometry === geometry && interrupted.pose == displayPose() &&
                selection == null && !selectionTextOpen) interruptedFling = interrupted
            acceptedTouch = true
            pointerSequenceOwned = true
            longPressed = false
            suppressTap = false
            doubleTap = false
            tapOwner = ownerRevision
            pressedProjectionInvalid = false
            pressedMapping = inputMapping()
            pressedCell = cellAt(event.x, event.y)
            multiple = false
            accumulatedX = 0f; accumulatedY = 0f; accumulatedScale = 1f
            touchStartX = event.x; touchStartY = event.y
            lastX = event.x; lastY = event.y; lastSpan = 0f
            velocityPointer = event.getPointerId(0)
            velocitySamples = 1
            velocity = VelocityTracker.obtain().also { it.addMovement(event) }
            selection?.let { selected -> geometry?.let geometryScope@ { sheet ->
                val projection = pressedMapping?.projection ?: return@geometryScope
                val origin = projection.origin
                val pixelScale = projection.scale.toFloat()
                val point = WorksheetPoint(event.x, event.y)
                var nearest = Float.POSITIVE_INFINITY
                // A visible endpoint's hit area can extend into the handle gutter
                // or an adjacent frozen pane; choose from the same corners we draw.
                for (pane in projection.panes(sheet, showFrozenPanes, bodyHeight)) {
                    val bounds = worksheetSelectionBounds(sheet, projection.pose.copy(x = pane.x, y = pane.y),
                        origin, selected, density.toDouble())
                    val clip = WorksheetRect(origin.x + (pane.left * pixelScale).toFloat(),
                        origin.y + (pane.top * pixelScale).toFloat(),
                        origin.x + (pane.right * pixelScale).toFloat(),
                        origin.y + (pane.bottom * pixelScale).toFloat())
                    val candidate = worksheetSelectionHandle(bounds, point, 24f * density, clip) ?: continue
                    val corner = if (candidate == WorksheetSelectionHandle.START) bounds.topLeft else bounds.bottomRight
                    if (!acceptsCanvasPoint(corner.x, corner.y, inputObstruction())) continue
                    val distance = (point - corner).getDistanceSquared()
                    if (distance < nearest) {
                        nearest = distance; handle = candidate
                        handleGrabOffset = corner - point
                    }
                }
                handle?.let {
                    handleInitial = selected
                    handleFixed = worksheetSelectionFixedCell(sheet, selected, it)
                    handleAnchor = selectionAnchor
                    handleFocus = selectionFocus
                    handleScale = projection.scale
                    suppressTap = true
                }
            } }
            taps.onTouchEvent(event)
            return true
        }
        if (!acceptedTouch || !admitted()) {
            val consumed = pointerSequenceOwned
            if (event.actionMasked == MotionEvent.ACTION_UP) pointerSequenceOwned = false
            cancelMotion()
            return consumed
        }
        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN || event.actionMasked == MotionEvent.ACTION_POINTER_UP) {
            multiple = true
            interruptedFling = null
            longPressed = false
            suppressTap = true
            handle = null
            handleGrabOffset = WorksheetPoint.Zero
            velocity?.clear()
            velocitySamples = 0
            val remaining = event.pointerCount - if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) 1 else 0
            if (remaining < 2 && !setZooming(false)) return true
            velocityPointer = if (remaining == 1) event.getPointerId(if (event.actionIndex == 0) 1 else 0) else -1
            withCentroid(event, if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1) { x, y, span ->
                lastX = x; lastY = y; lastSpan = span
            }
            accumulatedX = 0f; accumulatedY = 0f; accumulatedScale = 1f
            taps.onTouchEvent(event)
            return true
        }
        if (event.pointerCount == 1) {
            val pointer = event.getPointerId(0)
            if (velocityPointer != pointer) { velocity?.clear(); velocitySamples = 0; velocityPointer = pointer }
            velocity?.addMovement(event)
            velocitySamples++
        } else { velocity?.clear(); velocitySamples = 0; velocityPointer = -1 }
        // UP may contain the final displacement without a preceding MOVE. Sample an
        // owned handle before retiring it, but keep pan/zoom updates MOVE-only.
        if ((event.actionMasked == MotionEvent.ACTION_MOVE || event.actionMasked == MotionEvent.ACTION_UP) && !longPressed) {
            val selected = handleInitial
            val fixed = handleFixed
            val corner = handle
            val sheet = geometry
            if (corner != null && selected != null && fixed != null && sheet != null && event.pointerCount == 1) {
                if (!pressedProjectionMatches()) {
                    // Leave the original selection and still retire the sequence on UP.
                    suppressTap = true
                } else {
                    val displacement = WorksheetPoint(event.x - touchStartX, event.y - touchStartY)
                    if (displacement == WorksheetPoint.Zero) select(selected, handleAnchor, handleFocus)
                    else {
                        val x = event.x + handleGrabOffset.x
                        val y = event.y + handleGrabOffset.y
                        // END denotes the exclusive edge, including at a pane or obstruction boundary.
                        val hitX = if (corner == WorksheetSelectionHandle.END) Math.nextDown(x) else x
                        val hitY = if (corner == WorksheetSelectionHandle.END) Math.nextDown(y) else y
                        val hit = when {
                            !acceptsCanvasPoint(hitX, hitY, inputObstruction()) -> null
                            upperExposure > 0f && leadingRunway > 0 ||
                                showFrozenPanes && (pressedMapping?.projection?.panes(sheet, true, bodyHeight)?.size ?: 0) > 1 ->
                                cellAt(hitX, hitY)
                            else -> worksheetSelectionDragCell(sheet, selected, corner, displacement, handleScale)
                        }
                        hit?.let { select(fixed.bounds(it), fixed, it) }
                    }
                }
            } else if (event.actionMasked == MotionEvent.ACTION_MOVE) {
                withCentroid(event) { x, y, span ->
                    val dx = x - lastX; val dy = y - lastY
                    val factor = if (event.pointerCount > 1 && span > 0f && lastSpan > 0f) span / lastSpan else 1f
                    accumulatedX += dx; accumulatedY += dy; accumulatedScale *= factor
                    if (!moving) moving = hypot(accumulatedX, accumulatedY) > slop || event.pointerCount > 1 && abs(1f - accumulatedScale) * lastSpan > slop
                    if (moving) {
                        suppressTap = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                        if (event.pointerCount > 1 && factor != 1f && selection == null && !selectionTextOpen &&
                            !setZooming(true)) return true
                        move(dx, dy, factor, lastX - headerWidth, lastY - headerHeight)
                    }
                    lastX = x; lastY = y; lastSpan = span
                }
            }
        }
        taps.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            // The tap callback can start an animated zoom or replace this input owner.
            // Its animation end/cancellation owns retirement after the second tap UP.
            if (tapOwner != ownerRevision) return true
            if (animation == null && !setZooming(false)) return true
            acceptedTouch = false
            pointerSequenceOwned = false
            parent?.requestDisallowInterceptTouchEvent(false)
            velocity?.computeCurrentVelocity(1000, viewConfiguration.scaledMaximumFlingVelocity.toFloat())
            val vx = if (velocitySamples >= 3) velocity?.getXVelocity(velocityPointer) ?: 0f else 0f
            val vy = if (velocitySamples >= 3) velocity?.getYVelocity(velocityPointer) ?: 0f else 0f
            velocity?.recycle(); velocity = null
            val panOnly = !multiple && !longPressed && !doubleTap && handle == null &&
                selection == null && !selectionTextOpen && event.pointerCount == 1
            handle = null
            handleGrabOffset = WorksheetPoint.Zero
            val interrupted = interruptedFling
            interruptedFling = null
            if (moving && max(abs(vx), abs(vy)) >= viewConfiguration.scaledMinimumFlingVelocity) {
                // The two-axis canvas only carries along a matching dominant axis.
                val horizontal = abs(vx) >= abs(vy)
                val velocity = if (horizontal) vx else vy
                val launch = interrupted?.takeIf {
                    panOnly && it.owner == ownerRevision && it.geometry === geometry && it.pose.zoom == requestedPose.zoom &&
                        it.device == event.deviceId && it.horizontal == horizontal &&
                        hasFlingRunway(it.geometry, horizontal, velocity)
                }?.carry?.launchVelocity(velocity, event.downTime, event.eventTime,
                    viewConfiguration.scaledMaximumFlingVelocity.toFloat()) ?: velocity
                fling(if (horizontal) launch else vx, if (horizontal) vy else launch, catchable = panOnly, device = event.deviceId)
            } else if (animation == null) finishMotion()
            moving = false
        }
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_SCROLL || !admitted()) return super.onGenericMotionEvent(event)
        if (event.isFromSource(InputDevice.SOURCE_CLASS_POINTER) && !acceptsCanvasPoint(event.x, event.y)) return false
        cancelMotion()
        val moved = move(event.getAxisValue(MotionEvent.AXIS_HSCROLL) * 48f * density,
            event.getAxisValue(MotionEvent.AXIS_VSCROLL) * 48f * density)
        if (moved) postDelayed(wheelSettled, 150)
        return moved || super.onGenericMotionEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        synchronizeSelection()
        if (!admitted()) return super.onKeyDown(keyCode, event)
        val copyChord = keyCode == KeyEvent.KEYCODE_COPY || keyCode == KeyEvent.KEYCODE_C &&
            (event.isCtrlPressed || event.isMetaPressed) && !event.isAltPressed && !event.isShiftPressed
        if (copyChord && selection != null && !selectionTextOpen) {
            if (!copyKeyDown && event.repeatCount != 0) return super.onKeyDown(keyCode, event)
            if (!copyKeyDown) { copyKeyDown = true; selection?.let { actions?.copy?.invoke(it) } }
            return true
        }
        val selected = selection != null
        // Match the cell-text owner's accessibility selection-navigation guard.
        // Viewport paging remains available; moving the range would close its text.
        val navigateSelection = selected && !selectionTextOpen
        val zoomChord = event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed
        val consumed = when (keyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_SPACE -> if (!selected) selectFirstVisible() else false
            KeyEvent.KEYCODE_DPAD_LEFT -> if (selected) navigateSelection && moveSelection(0, -1, event.isShiftPressed) else step(-64f * density, 0f)
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (selected) navigateSelection && moveSelection(0, 1, event.isShiftPressed) else step(64f * density, 0f)
            KeyEvent.KEYCODE_DPAD_UP -> if (selected) navigateSelection && moveSelection(-1, 0, event.isShiftPressed) else step(0f, -48f * density)
            KeyEvent.KEYCODE_DPAD_DOWN -> if (selected) navigateSelection && moveSelection(1, 0, event.isShiftPressed) else step(0f, 48f * density)
            KeyEvent.KEYCODE_PAGE_UP -> step(0f, -bodyHeight * .8f)
            KeyEvent.KEYCODE_PAGE_DOWN -> step(0f, bodyHeight * .8f)
            KeyEvent.KEYCODE_MOVE_HOME -> { cancelMotion(); publishPose(displayPose().copy(x = 0.0, y = 0.0)); finishMotion(); true }
            KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS -> zoomChord && animateZoom(bodyWidth / 2f, bodyHeight / 2f, displayPose().zoom * 1.5f)
            KeyEvent.KEYCODE_MINUS -> zoomChord && animateZoom(bodyWidth / 2f, bodyHeight / 2f, displayPose().zoom / 1.5f)
            KeyEvent.KEYCODE_ESCAPE -> if (selected && !selectionTextOpen) { select(null); true } else false
            else -> false
        }
        return consumed || super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_C || keyCode == KeyEvent.KEYCODE_COPY) && copyKeyDown) { copyKeyDown = false; return true }
        return super.onKeyUp(keyCode, event)
    }

    private fun verticalScrollLimit(sheet: SheetGeometry, scale: Double): Double =
        max(0.0, sheet.sheet.height - bodyHeight / scale)

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        synchronizeSelection()
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.ScrollView"
        info.isScrollable = false
        val pose = presentedWorksheet()?.camera
        val location = pose?.let { shown ->
            geometry?.let { "${it.sheet.name}, row ${it.rowAt(shown.y) + 1}, column ${worksheetColumn(it.columnAt(shown.x))}, ${(shown.zoom * 100).toInt()}%" }
        }
        val status = when { error != null -> "Unavailable"; loading && frame == null -> "Loading"; else -> null }
        var state = listOfNotNull(status, location).joinToString(", ").ifEmpty { "Loading" }
        selection?.let { range ->
            state += ", selected ${worksheetSelectionLabel(range)}"
            selectionFocus?.takeIf { it != range }?.let { state += ", selection focus ${worksheetSelectionLabel(it)}" }
        }
        if (Build.VERSION.SDK_INT >= 30) info.stateDescription = state else info.text = state
        val sheet = geometry ?: return
        if (!admitted() || pose == null) return
        // Advertise only directions the same clamped viewport used by step() can reach.
        val hasViewport = bodyWidth > 0f && bodyHeight > 0f
        val scale = worksheetScale(pose.zoom, density.toDouble())
        val left = hasViewport && pose.x > 0.0
        val right = hasViewport && pose.x < max(0.0, sheet.sheet.width - bodyWidth / scale)
        val up = hasViewport && pose.y > 0.0
        val down = hasViewport && pose.y < verticalScrollLimit(sheet, scale)
        info.isScrollable = left || right || up || down
        if (left) {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(actionId(Action.LEFT), Action.LEFT.title))
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT)
        }
        if (right) {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(actionId(Action.RIGHT), Action.RIGHT.title))
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT)
        }
        if (up) {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(actionId(Action.UP), Action.UP.title))
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP)
        }
        if (down) {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(actionId(Action.DOWN), Action.DOWN.title))
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN)
        }
        // Keep generic paging on the vertical axis whenever that axis has a range.
        val vertical = up || down
        if (if (vertical) up else left) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        if (if (vertical) down else right) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        if (pose.zoom < ViewportState.MAX_ZOOM)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(actionId(Action.ZOOM_IN), Action.ZOOM_IN.title))
        if (pose.zoom > .25f)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(actionId(Action.ZOOM_OUT), Action.ZOOM_OUT.title))
        val range = selection
        if (range == null) {
            if (firstVisibleCell() != null)
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(actionId(Action.SELECT), "Select first visible cell"))
        }
        else {
            if (!selectionTextOpen) {
                if (range.cellCount <= SheetCellRange.MAX_CELLS && sheet.canCopySelection(range))
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction(actionId(Action.COPY), "Copy selected cells"))
                val focus = focusedCell(sheet, range)
                for ((direction, navigationActions) in selectionNavigationByDirection) {
                    if (worksheetSelectionFocusStep(sheet, focus, direction.row, direction.column) != focus) {
                        for (action in navigationActions) {
                            info.addAction(AccessibilityNodeInfo.AccessibilityAction(actionId(action), action.title))
                        }
                    }
                }
            }
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(actionId(Action.CLEAR), "Clear cell selection"))
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        synchronizeSelection()
        if (!admitted()) return false
        return when (action) {
            actionId(Action.LEFT), AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id -> step(-bodyWidth * .8f, 0f)
            actionId(Action.RIGHT), AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id -> step(bodyWidth * .8f, 0f)
            actionId(Action.UP), AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id -> step(0f, -bodyHeight * .8f)
            actionId(Action.DOWN), AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id -> step(0f, bodyHeight * .8f)
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> {
                val sheet = geometry ?: return false
                if (bodyWidth <= 0f || bodyHeight <= 0f) return false
                val fraction = if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) .8f else -.8f
                val scale = worksheetScale(displayPose().zoom, density.toDouble())
                if (verticalScrollLimit(sheet, scale) > 0.0) step(0f, bodyHeight * fraction)
                else step(bodyWidth * fraction, 0f)
            }
            actionId(Action.ZOOM_IN) -> animateZoom(bodyWidth / 2f, bodyHeight / 2f, displayPose().zoom * 1.5f)
            actionId(Action.ZOOM_OUT) -> animateZoom(bodyWidth / 2f, bodyHeight / 2f, displayPose().zoom / 1.5f)
            actionId(Action.SELECT) -> selection == null && selectFirstVisible()
            actionId(Action.COPY) -> selection?.let { actions?.copy?.invoke(it) } ?: false
            actionId(Action.CLEAR) -> if (selection != null) { select(null); true } else false
            else -> {
                val navigation = selectionNavigationActions.firstOrNull { actionId(it) == action }
                    ?: return super.performAccessibilityAction(action, arguments)
                val direction = requireNotNull(navigation.direction)
                !selectionTextOpen && moveSelection(direction.row, direction.column, navigation.extend, requireNewCell = true)
            }
        }
    }

    private fun paneCanvasBounds(projection: WorksheetPaintProjection, pane: WorksheetPane, out: RectF) {
        val (x, y) = projection.origin
        val s = projection.scale
        out.set(x + (pane.left * s).toFloat(), y + (pane.top * s).toFloat(),
            x + (pane.right * s).toFloat(), y + (pane.bottom * s).toFloat())
    }

    private fun rasterCanvasBounds(region: SheetRaster, pane: WorksheetPane,
        projection: WorksheetPaintProjection, out: RectF): Boolean {
        val (bitmap, viewport) = region
        if (viewport.sheet != projection.pose.sheet || bitmap.isRecycled) return false
        val scale = projection.scale
        val ratio = scale / viewport.scale
        val x = projection.origin.x + (viewport.x - pane.x) * scale
        val y = projection.origin.y + (viewport.y - pane.y) * scale
        out.set(x.toFloat(), y.toFloat(), (x + bitmap.width * ratio).toFloat(),
            (y + bitmap.height * ratio).toFloat())
        return !out.isEmpty
    }

    private val paneClip = RectF()

    private fun drawRasterRegions(canvas: Canvas, regions: List<SheetRaster>, pane: WorksheetPane,
        projection: WorksheetPaintProjection) {
        for (index in regions.indices) {
            val region = regions[index]
            if (rasterCanvasBounds(region, pane, projection, target) && !canvas.quickReject(target, Canvas.EdgeType.AA))
                canvas.drawBitmap(region.bitmap, null, target, bitmapPaint)
        }
    }

    override fun onDraw(canvas: Canvas) {
        traceReaderStage("AllDoc.sheet.draw") {
            super.onDraw(canvas)
            canvas.drawColor(style.paper)
            val paintFrame = paintWorksheetForDraw()
            val projection = paintFrame.projection
            val pose = projection.pose
            val origin = projection.origin
            val bodyTop = origin.y
            val bodyBottom = bodyTop + projection.size.height
            val scale = projection.scale
            val pixelScale = scale.toFloat()
            val sheet = geometry
            val regions = paintFrame.rasters
            val drawPanes = if (sheet != null && (regions.isNotEmpty() ||
                (headerWidth > 0f && headingHeight > 0f) || selection?.sheet == sheet.sheet.index))
                projection.panes(sheet, showFrozenPanes, paintFrame.safeHeight)
                else emptyList()
            traceReaderStage("AllDoc.sheet.drawBody") {
                if (regions.isNotEmpty()) for (pane in drawPanes) {
                    val paneSave = canvas.save()
                    paneCanvasBounds(projection, pane, paneClip)
                    if (canvas.clipRect(paneClip)) {
                        drawRasterRegions(canvas, regions, pane, projection)
                    }
                    canvas.restoreToCount(paneSave)
                }
            }
            if (sheet == null) return
            traceReaderStage("AllDoc.sheet.drawHeaders") {
                if (headerWidth > 0f && headingHeight > 0f) {
                    val headingTop = bodyTop - headingHeight
                    paint.color = style.header
                    canvas.drawRect(0f, headingTop, headerWidth + bodyWidth, bodyTop, paint)
                    canvas.drawRect(0f, headingTop, headerWidth, bodyBottom, paint)
                    paint.color = style.outline
                    paint.strokeWidth = 1f
                    // Keep the first projected header without draw-time sets or boxed keys.
                    columnPanes@ for (paneIndex in drawPanes.indices) {
                        val pane = drawPanes[paneIndex]
                        for (previousIndex in 0 until paneIndex) {
                            val previous = drawPanes[previousIndex]
                            if (previous.left.compareTo(pane.left) == 0 &&
                                previous.right.compareTo(pane.right) == 0 && previous.x.compareTo(pane.x) == 0)
                                continue@columnPanes
                        }
                        val columnClip = canvas.save()
                        val clipLeft = headerWidth + (pane.left * pixelScale).toFloat()
                        val clipRight = headerWidth + (pane.right * pixelScale).toFloat()
                        canvas.clipRect(clipLeft, headingTop, clipRight, bodyTop)
                        var column = sheet.columnAt(pane.x + pane.left)
                        while (column < sheet.sheet.columnCount) {
                            val start = sheet.columnEdge(column); val end = sheet.columnEdge(column + 1)
                            val x = headerWidth + ((start - pane.x) * pixelScale).toFloat()
                            if (x >= clipRight) break
                            val right = headerWidth + ((end - pane.x) * pixelScale).toFloat()
                            if (right - x >= 12f * density) {
                                val slot = column and (COLUMN_LABEL_CACHE_SIZE - 1)
                                var label = columnLabels[slot]
                                if (label == null || columnLabelIndices[slot] != column) {
                                    label = worksheetColumn(column)
                                    columnLabelWidths[slot] = textPaint.measureText(label)
                                    columnLabels[slot] = label
                                    columnLabelIndices[slot] = column
                                }
                                if (right - x >= columnLabelWidths[slot] + 6f * density)
                                    canvas.drawText(label, (x + right) / 2f, headingTop + headingHeight / 2f + baselineOffset, textPaint)
                            }
                            canvas.drawLine(right, headingTop, right, bodyTop, paint)
                            column = worksheetHeaderNext(column, start, end, 12f * density / pixelScale.toDouble()) {
                                sheet.columnAt(it, column + 1)
                            }
                        }
                        canvas.restoreToCount(columnClip)
                    }
                    rowPanes@ for (paneIndex in drawPanes.indices) {
                        val pane = drawPanes[paneIndex]
                        for (previousIndex in 0 until paneIndex) {
                            val previous = drawPanes[previousIndex]
                            if (previous.top.compareTo(pane.top) == 0 &&
                                previous.bottom.compareTo(pane.bottom) == 0 && previous.y.compareTo(pane.y) == 0)
                                continue@rowPanes
                        }
                        val rowClip = canvas.save()
                        val clipTop = bodyTop + (pane.top * pixelScale).toFloat()
                        val clipBottom = bodyTop + (pane.bottom * pixelScale).toFloat()
                        canvas.clipRect(0f, clipTop, headerWidth, clipBottom)
                        var row = sheet.rowAt(pane.y + pane.top)
                        val labelGap = labelHeight + 2f * density
                        var lastLabelCenter = Float.NEGATIVE_INFINITY
                        while (row < sheet.sheet.rowCount) {
                            val start = sheet.rowEdge(row); val end = sheet.rowEdge(row + 1)
                            val y = bodyTop + ((start - pane.y) * pixelScale).toFloat()
                            if (y >= clipBottom) break
                            val bottom = bodyTop + ((end - pane.y) * pixelScale).toFloat()
                            val center = (y + bottom) / 2f
                            // Keep row orientation at low zoom: sample labels at their true cell centers,
                            // even when individual rows are shorter than text, without overlapping labels.
                            if (bottom > y && center - labelHeight / 2f >= clipTop &&
                                center + labelHeight / 2f <= clipBottom && center - lastLabelCenter >= labelGap) {
                                canvas.drawText(rowLabel(row), headerWidth / 2f, center + baselineOffset, textPaint)
                                lastLabelCenter = center
                            }
                            canvas.drawLine(0f, bottom, headerWidth, bottom, paint)
                            row = worksheetHeaderNext(row, start, end, (labelHeight + 2f * density) / pixelScale.toDouble()) {
                                sheet.rowAt(it, row + 1)
                            }
                        }
                        canvas.restoreToCount(rowClip)
                    }
                    canvas.drawLine(headerWidth, headingTop, headerWidth, bodyBottom, paint)
                    canvas.drawLine(0f, bodyTop, headerWidth + bodyWidth, bodyTop, paint)
                    // Apply the app grain once to the complete headers, including ink and rules.
                    // The strips meet at the bottom of the shared corner.
                    foregroundBounds.set(0f, headingTop, headerWidth + bodyWidth, bodyTop)
                    foregroundGrain.draw(canvas, this, foregroundBounds, 0f, style.header)
                    foregroundBounds.set(0f, bodyTop, headerWidth, bodyBottom)
                    foregroundGrain.draw(canvas, this, foregroundBounds, 0f, style.header)
                }
            }
            drawScrollIndicators(canvas, paintFrame.camera, sheet, pixelScale)
            selection?.takeIf { it.sheet == sheet.sheet.index }?.let { selected ->
                for (pane in drawPanes) {
                    val bounds = worksheetSelectionBounds(sheet, pose.copy(x = pane.x, y = pane.y), origin, selected, density.toDouble())
                    target.set(bounds.left, bounds.top, bounds.right, bounds.bottom)
                    val selectedClip = canvas.save()
                    val left = headerWidth + (pane.left * pixelScale).toFloat()
                    val top = bodyTop + (pane.top * pixelScale).toFloat()
                    val right = headerWidth + (pane.right * pixelScale).toFloat()
                    val bottom = bodyTop + (pane.bottom * pixelScale).toFloat()
                    canvas.clipRect(left, top, right, bottom)
                    handlePainter.drawRangeSelection(canvas, this@NativeWorksheetView,
                        target, density, style.paper, style.selection)
                    canvas.restoreToCount(selectedClip)
                    fun handle(x: Float, y: Float, kind: WorksheetSelectionHandle) {
                        if (worksheetSelectionCornerVisible(x, y, left, top, right, bottom, kind) && acceptsCanvasPoint(x, y)) {
                            handlePainter.drawRing(canvas, this@NativeWorksheetView, x, y, handleRadius, 3f * density)
                        }
                    }
                    handle(bounds.left, bounds.top, WorksheetSelectionHandle.START)
                    handle(bounds.right, bounds.bottom, WorksheetSelectionHandle.END)
                }
            }
            if (requiresDrawnProjection) {
                val previous = drawnWorksheet
                getLocationInWindow(drawnLocation)
                val drawn = DrawnWorksheet(paintFrame, ownerRevision, sheet, showFrozenPanes, upperObstruction,
                    drawnLocation[0], drawnLocation[1])
                drawnWorksheet = drawn
                if (previous != drawn) {
                    // Announce the recorded mapping after Canvas work. This
                    // callback reads the record and cannot promote pending work.
                    removeCallbacks(updateUpperDemand)
                    post(updateUpperDemand)
                }
            }
        }
    }

    private val focusRingWidth: Float
        get() = if (isFocused && !isInTouchMode && hasWindowFocus()) 2f * density else 0f

    private fun drawScrollIndicators(canvas: Canvas, pose: SheetPosition, sheet: SheetGeometry, pixelScale: Float) {
        // Intersect the body with the inside of the focus outline. A selection
        // gutter can already provide this clearance on the right and bottom.
        val ring = focusRingWidth
        val left = maxOf(headerWidth, ring)
        val top = maxOf(headerHeight, ring)
        val right = minOf(headerWidth + bodyWidth, width - ring)
        val bottom = minOf(headerHeight + bodyHeight, height - ring)
        if (right <= left || bottom <= top) return
        val color = if (androidx.core.graphics.ColorUtils.calculateLuminance(style.paper) > .5) 0x73000000 else 0x73ffffff
        val thickness = 3f * density
        worksheetThumb(pose.x, bodyWidth / pixelScale.toDouble(), sheet.sheet.width, (right - left).toDouble())?.let {
            foregroundBounds.set(left + it.first.toFloat(), maxOf(top, bottom - thickness),
                left + (it.first + it.second).toFloat(), bottom)
            scrollIndicatorPainter.draw(canvas, this, foregroundBounds, thickness, color)
        }
        worksheetThumb(pose.y, bodyHeight / pixelScale.toDouble(), sheet.sheet.height, (bottom - top).toDouble())?.let {
            foregroundBounds.set(maxOf(left, right - thickness), top + it.first.toFloat(), right,
                top + (it.first + it.second).toFloat())
            scrollIndicatorPainter.draw(canvas, this, foregroundBounds, thickness, color)
        }
    }

    override fun onDrawForeground(canvas: Canvas) {
        super.onDrawForeground(canvas)
        val stroke = focusRingWidth
        if (stroke > 0f) {
            val inset = stroke / 2f
            paint.color = style.selection
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = stroke
            canvas.drawRect(inset, inset, width - inset, height - inset, paint)
            paint.style = Paint.Style.FILL

            // Keep fractional stroke edges exactly as painted. Grain only the solid rim.
            val rim = stroke.toInt()
            if (rim > 0 && width > stroke && height > stroke) {
                val saved = canvas.save()
                try {
                    if (width > 2 * rim && height > 2 * rim) {
                        canvas.clipOutRect(rim, rim, width - rim, height - rim)
                    }
                    foregroundBounds.set(0f, 0f, width.toFloat(), height.toFloat())
                    foregroundGrain.draw(canvas, this, foregroundBounds, 0f, style.selection)
                } finally { canvas.restoreToCount(saved) }
            }
        }
    }

    private enum class Direction(val row: Int, val column: Int) {
        LEFT(0, -1), RIGHT(0, 1), UP(-1, 0), DOWN(1, 0),
    }

    private enum class Action(val title: String, val direction: Direction? = null, val extend: Boolean = false) {
        LEFT("Scroll left"), RIGHT("Scroll right"), UP("Scroll up"), DOWN("Scroll down"),
        ZOOM_IN("Zoom in"), ZOOM_OUT("Zoom out"), SELECT("Select first visible cell"),
        COPY("Copy selected cells"), CLEAR("Clear cell selection"),
        MOVE_LEFT("Move selected cell left", Direction.LEFT), MOVE_RIGHT("Move selected cell right", Direction.RIGHT),
        MOVE_UP("Move selected cell up", Direction.UP), MOVE_DOWN("Move selected cell down", Direction.DOWN),
        EXTEND_LEFT("Extend selection left", Direction.LEFT, extend = true),
        EXTEND_RIGHT("Extend selection right", Direction.RIGHT, extend = true),
        EXTEND_UP("Extend selection up", Direction.UP, extend = true),
        EXTEND_DOWN("Extend selection down", Direction.DOWN, extend = true),
    }

    private companion object {
        const val COLUMN_LABEL_CACHE_SIZE = 256 // Power of two for index masking.
        val selectionNavigationActions = Action.entries.filter { it.direction != null }
        val selectionNavigationByDirection = selectionNavigationActions.groupBy { requireNotNull(it.direction) }
        fun freshActionId() = 0x02000000 or generateViewId()
    }
}
