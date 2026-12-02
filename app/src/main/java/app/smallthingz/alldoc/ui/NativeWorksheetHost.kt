package app.smallthingz.alldoc.ui

import smallthingz.ui.scroll.NativeScrollIndicatorScrollView
import smallthingz.ui.reverb.ReverbDesign

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Point
import android.graphics.Rect
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.engine.SheetCellRange
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.components.NativeSurface
import smallthingz.ui.components.NativeSurfaceStyle
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.controls.ControlPalette
import kotlin.math.ceil

/** Preserve a subpixel-exclusive endpoint before moving to integer window coordinates. */
internal fun worksheetWindowPixel(local: Float, origin: Int): Int = kotlin.math.floor(local).toInt() + origin

/** Keeps the raster and its selection owner stable across model publications. */
internal class NativeWorksheetHost(context: Context) : FrameLayout(context) {
    val worksheet = NativeWorksheetView(context)
    var onTap: () -> Unit = {}
    var onScrollDirection: (Boolean) -> Unit = {}
    var onRevealControls: () -> Boolean = { false }
    var onCanvasMotion: () -> Unit = {}
    var visibleDockBounds: (Rect) -> Boolean = { false }
    var acceptsUpperRunway: (Float) -> Boolean = { false }
    var selectionInsets = ReaderSelectionToolbarInsets()
        set(value) { field = value; updateInsets() }
    private var contentRunway = ReaderSelectionToolbarInsets()
    private var paintBottomInset: Int? = null
    private var controlsTopInset = 0
    private val paintOrigin = Point()
    private val paintVisible = Rect()
    private val upperProjectionOrigin = Rect()
    private val paintObstruction = Rect()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var model: ReaderModel? = null
    private var identity = Long.MIN_VALUE
    private var sheetRevision = Long.MIN_VALUE
    private var sheet = -1
    private var active = false
    private var disposed = false
    private var controlPalette: ControlPalette = nativeSystemControlPalette(context)
    private var surfaceLabelsReady = false
    private class IdleControls(
        val model: ReaderModel, val identity: Long, val sheetRevision: Long, val sheet: Int,
        val showFrozenPanes: Boolean, val palette: ControlPalette, val configuration: Configuration,
        val density: Float, val direction: Int,
    )
    private var idleControls: IdleControls? = null
    private class RasterCallbacks(
        val model: ReaderModel, val identity: Long, val selectionRevision: Long, val sheet: Int,
        val geometry: app.smallthingz.alldoc.engine.SheetGeometry?, val actions: NativeWorksheetView.Actions,
    )
    private var rasterCallbacks: RasterCallbacks? = null
    private class RasterStyle(
        val settings: ThemeSettings, val scaledDensity: Float, val value: NativeWorksheetView.Style,
    )
    private var rasterStyle: RasterStyle? = null
    private var controlsBindRevision = 0L
    private var generation = 0L
    private var selected: SheetCellRange? = null
    private var anchor: SheetCellRange? = null
    private var focus: SheetCellRange? = null
    private var copyJob: Job? = null
    private var copying = false
    private var failed = false
    private var readingText = false
    private var cellText: String? = null
    private var lifecycle: Lifecycle? = null
    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_STOP) { suspendInput(); updateControls() }
        if (event == Lifecycle.Event.ON_START) { bindRaster(); updateControls() }
    }
    private var selectionHeightLimit = Int.MAX_VALUE
    private var laidOutSelectionHeight = 0
    private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val selectionOverlay = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(8), dp(4), dp(8), dp(4))
    }
    private val selectionSurface = NativeSurface(context, NativeSurfaceStyle(
        fillColor = 0xffece6f0.toInt(), cornerRadiusDp = 12f),
        onPaintedSurfaceChanged = { bindSelectionLabels(it as NativeSurface) }).apply {
        addView(selectionOverlay, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }
    private val overlayScroll = object : NativeScrollIndicatorScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val limit = selectionHeightLimit
            val bounded = if (limit == Int.MAX_VALUE) heightMeasureSpec else {
                val mode = MeasureSpec.getMode(heightMeasureSpec)
                val height = if (mode == MeasureSpec.UNSPECIFIED) limit
                    else minOf(limit, MeasureSpec.getSize(heightMeasureSpec))
                MeasureSpec.makeMeasureSpec(height, if (mode == MeasureSpec.EXACTLY) mode else MeasureSpec.AT_MOST)
            }
            super.onMeasure(widthMeasureSpec, bounded)
        }
    }.apply {
        isFillViewport = false
        isFocusable = false
        addView(selectionSurface, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }
    private val controls = NativeChoiceFlow(context)
    private val label = NativeText(context, nativeSystemControlPalette(context), NativeTextStyle(14f)).apply {
        minimumHeight = dp(48)
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(8), dp(4), dp(8), dp(4))
    }
    private val copy = button("Copy") { selected?.let { readSelection(it, false) } }
    private val text = button("Select text") {
        if (cellText != null) { cellText = null; updateControls(); bindRaster() }
        else selected?.let { readSelection(it, true) }
    }
    private val clear = button("Clear") { if (allowed()) select(null, null, null) }
    private val cell = object : NativeText(context, nativeSystemControlPalette(context), NativeTextStyle(14f)) {
        override fun onTextContextMenuItem(id: Int): Boolean = if (allowed() && cellText != null)
            super.onTextContextMenuItem(id) else true
        override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
            if ((keyCode == KeyEvent.KEYCODE_C && (event.isCtrlPressed || event.isMetaPressed)) ||
                keyCode == KeyEvent.KEYCODE_COPY || keyCode == KeyEvent.KEYCODE_INSERT && event.isCtrlPressed) {
                return if (allowed() && cellText != null) super.onKeyDown(keyCode, event) else true
            }
            return super.onKeyDown(keyCode, event)
        }
    }.apply {
        id = R.id.worksheet_selected_text
        // The locator must not persist extracted text or selection across ownership changes.
        isSaveEnabled = false
        setTextIsSelectable(true)
        setPadding(dp(8), dp(8), dp(8), dp(8))
    }
    private val freeze = button("Hide frozen panes") {
        if (allowed()) { worksheet.cancelMotion(); select(null, null, null); model?.toggleFrozenPanes(identity); bindRaster(); updateControls() }
    }
    private val progress = readerCircularProgress(context, nativeSystemControlPalette(context).accent, scope).apply {
        contentDescription = "Loading worksheet"
    }
    private val error = NativeText(context, nativeSystemControlPalette(context),
        NativeTextStyle(16f, lineHeightSp = 24f)).apply { gravity = Gravity.CENTER }
    private val retry = button("Retry") { if (allowed()) model?.retrySheet(identity) }.apply {
        contentDescription = "Retry worksheet"
    }
    private val statusContent = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(12), dp(12), dp(12))
    }
    private val status = NativeSurface(context, NativeSurfaceStyle(
        fillColor = 0xffece6f0.toInt(), cornerRadiusDp = 12f),
        onPaintedSurfaceChanged = { bindStatusLabel(it as NativeSurface) }).apply {
        addView(statusContent, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }
    private val errorScroll = NativeScrollIndicatorScrollView(context).apply {
        addView(error, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    private val selectedTextScroll = object : NativeScrollIndicatorScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            // Short cell text wraps naturally; longer text keeps the existing scroll ceiling.
            val mode = MeasureSpec.getMode(heightMeasureSpec)
            val limit = if (mode == MeasureSpec.UNSPECIFIED) dp(144)
                else minOf(dp(144), MeasureSpec.getSize(heightMeasureSpec))
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit,
                if (mode == MeasureSpec.EXACTLY) mode else MeasureSpec.AT_MOST))
        }
    }.apply { isFillViewport = false; addView(cell) }

    init {
        // Selection actions own a measured row, never the cells they operate on.
        column.addView(overlayScroll, LinearLayout.LayoutParams(-1, -2))
        column.addView(worksheet, LinearLayout.LayoutParams(-1, 0, 1f))
        // The shared button keeps a 48 dp minimum while allowing scaled/wrapped labels to grow.
        column.addView(freeze, LinearLayout.LayoutParams(-1, LayoutParams.WRAP_CONTENT))
        addView(column, LayoutParams(-1, -1))
        worksheet.acceptsExtendedPoint = ::acceptsExtendedPoint
        worksheet.acceptsUpperRunway = { y -> acceptsUpperRunway(y) }
        controls.addView(label); controls.addView(copy); controls.addView(text); controls.addView(clear)
        selectionOverlay.addView(controls, LinearLayout.LayoutParams(-1, -2))
        selectionOverlay.addView(selectedTextScroll, LinearLayout.LayoutParams(-1, -2))
        statusContent.addView(errorScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        statusContent.addView(retry)
        addView(status, LayoutParams(-1, -2, Gravity.BOTTOM))
        addView(progress, LayoutParams(dp(32), dp(32), Gravity.CENTER))
        surfaceLabelsReady = true
        updateControls()
    }

    private fun acceptsExtendedPoint(x: Float, y: Float): Boolean {
        if (!worksheet.getGlobalVisibleRect(paintVisible, paintOrigin)) return false
        val globalX = worksheetWindowPixel(x, paintOrigin.x)
        val globalY = worksheetWindowPixel(y, paintOrigin.y)
        if (!paintVisible.contains(globalX, globalY)) return false
        if (freeze.isShown && freeze.getGlobalVisibleRect(paintObstruction) &&
            paintObstruction.contains(globalX, globalY)) return false
        return !visibleDockBounds(paintObstruction) || !paintObstruction.contains(globalX, globalY)
    }

    fun applyUpperChromeFrame(root: ViewGroup, exposure: Float, running: Boolean, coveredBottom: Int, safeTop: Int) {
        // Host and chrome are siblings within the reader root. Convert from that
        // root's obstruction edge into the actual worksheet child's local space.
        upperProjectionOrigin.setEmpty()
        root.offsetDescendantRectToMyCoords(worksheet, upperProjectionOrigin)
        worksheet.applyUpperChromeFrame(exposure, running, maxOf(coveredBottom, safeTop) - upperProjectionOrigin.top)
    }

    fun setContentRunway(left: Int, top: Int, right: Int, bottom: Int, paintBottom: Int? = null,
        controlsTop: Int = top) {
        val next = ReaderSelectionToolbarInsets(left.coerceAtLeast(0), top.coerceAtLeast(0),
            right.coerceAtLeast(0), bottom.coerceAtLeast(0))
        val nextControlsTop = controlsTop.coerceAtLeast(next.top)
        if (contentRunway == next && paintBottomInset == paintBottom && controlsTopInset == nextControlsTop) return
        contentRunway = next
        paintBottomInset = paintBottom
        controlsTopInset = nextControlsTop
        requestLayout()
    }

    private fun applyContentRunway(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // Retain requested runways across resizes. The grid needs its headers and
        // some body space; the frozen-pane action also occupies this same column.
        val minimumWidth = ceil(worksheet.headerSize.x.toDouble()).toInt() + 1
        fun budget(spec: Int, padding: Int, minimum: Int): Int =
            if (MeasureSpec.getMode(spec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE
            else (MeasureSpec.getSize(spec) - padding - minimum).coerceAtLeast(0)
        val horizontal = budget(widthMeasureSpec, paddingLeft + paddingRight, minimumWidth)
        val left = contentRunway.left.coerceAtMost(horizontal)
        val right = contentRunway.right.coerceAtMost(horizontal - left)
        // Measure the action at its actual post-runway width before reserving vertical space.
        // A previous layout's height is stale after font-scale, label or width changes.
        val freezeHeight = if (freeze.isGone) 0 else {
            val width = android.view.ViewGroup.getChildMeasureSpec(widthMeasureSpec,
                paddingLeft + paddingRight + left + right, LayoutParams.MATCH_PARENT)
            freeze.measure(width, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            freeze.measuredHeight
        }
        val heading = ceil(worksheet.headingHeight.toDouble()).toInt()
        val minimumHeight = heading + 1 + freezeHeight
        val vertical = budget(heightMeasureSpec, paddingTop + paddingBottom, minimumHeight)
        val top = contentRunway.top.coerceAtMost(vertical)
        val physicalBottom = (paintBottomInset ?: 0).coerceIn(0, vertical - top)
        val leading = (controlsTopInset - top).coerceIn(0, vertical - top - physicalBottom)
        val bottom = contentRunway.bottom.coerceAtMost(vertical - top - leading)
        // Keep the camera below the header in both states. When there are no selection
        // controls, the exposed sheet paper above the camera belongs to the live grid.
        val controlsLeading = if (overlayScroll.isGone) 0 else leading
        if (worksheet.setLeadingRunway(leading - controlsLeading)) column.forceLayout()
        (overlayScroll.layoutParams as LinearLayout.LayoutParams).apply {
            if (topMargin != controlsLeading) { topMargin = controlsLeading; column.forceLayout() }
        }
        val paintExtension = paintBottomInset?.let { (bottom - it).coerceAtLeast(0) } ?: 0
        val overlap = if (paintExtension > 0) paintExtension + freezeHeight else 0
        worksheet.setPaintExtension(overlap)
        // Keep the same native frozen-pane control at its original safe position.
        // Its margins cancel its measured height in the column only while the grid extends underneath.
        (freeze.layoutParams as LinearLayout.LayoutParams).apply {
            if (topMargin != -overlap || bottomMargin != paintExtension) {
                topMargin = -overlap
                bottomMargin = paintExtension
                column.forceLayout()
            }
        }
        selectionHeightLimit = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE else {
            val bodyBudget = (MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom - top - bottom -
                leading - heading - freezeHeight).coerceAtLeast(0)
            // Keep a useful body when possible. In a smaller viewport retain positive body
            // space and scroll the same full-size native controls instead of shrinking them.
            val toolbarMinimum = dp(48) + selectionOverlay.paddingTop + selectionOverlay.paddingBottom
            val bodyMinimum = minOf(dp(48), (bodyBudget - toolbarMinimum).coerceAtLeast(1))
            (bodyBudget - bodyMinimum).coerceAtLeast(0)
        }
        val params = column.layoutParams as LayoutParams
        val paintBottom = bottom - paintExtension
        if (params.leftMargin != left || params.topMargin != top ||
            params.rightMargin != right || params.bottomMargin != paintBottom) {
            params.setMargins(left, top, right, paintBottom)
        }
    }

    fun bind(model: ReaderModel, active: Boolean) = bind(model, active, null)

    fun bind(model: ReaderModel, active: Boolean, resolvedPalette: ControlPalette?) {
        if (disposed) return
        this.model = model
        this.active = active && !model.loading && model.sheetMode
        if (!this.active) suspendInput()
        // Opening keeps the previously accepted pixels visible, without retaining input ownership.
        if (!model.loading && (identity != model.documentId || sheetRevision != model.sheetSelectionRevision || sheet != model.sheetPosition.sheet)) {
            copy.cancelInput(); text.cancelInput(); clear.cancelInput()
            freeze.cancelInput(); retry.cancelInput()
            cancelRead()
            selected = null; anchor = null; focus = null; cellText = null
            identity = model.documentId; sheetRevision = model.sheetSelectionRevision; sheet = model.sheetPosition.sheet
        }
        if (model.loading) {
            worksheet.isEnabled = false
            traceReaderUi("AllDoc.sheet.controls") { updateControls(resolvedPalette) }
            return
        }
        traceReaderUi("AllDoc.sheet.rasterBind") { bindRaster() }
        traceReaderUi("AllDoc.sheet.controls") { updateControls(resolvedPalette) }
    }

    private fun allowed(): Boolean = !disposed && active && isAttachedToWindow && isShown &&
        (lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) != false) &&
        model?.let { it.documentId == identity && it.sheetSelectionRevision == sheetRevision &&
            it.sheetPosition.sheet == sheet && it.sheetMode && !it.loading } == true

    private fun bindRaster() {
        if (disposed) return
        val current = model ?: return
        if (current.loading || identity != current.documentId) return
        val style = resolveRasterStyle(current.effectiveSettings, resources.displayMetrics.scaledDensity)
        val position = current.sheetPosition
        val boundGeometry = current.sheetGeometry?.takeIf { it.sheet.index == position.sheet }
        worksheet.bind(identity, boundGeometry, position, current.sheetFrame,
            selected, anchor, focus, active, current.sheetsLoading, current.sheetsError, cellText != null,
            style, rasterActions(current, boundGeometry), current.showFrozenPanes,
            selectionRevision = sheetRevision)
    }

    private fun resolveRasterStyle(settings: ThemeSettings, scaledDensity: Float): NativeWorksheetView.Style {
        val previous = rasterStyle
        if (previous != null && previous.settings == settings && previous.scaledDensity == scaledDensity) {
            return previous.value
        }
        val reading = DocumentColors.palette(settings)
        val background = reading.background
        val ink = reading.foreground
        val style = NativeWorksheetView.Style(background,
            androidx.core.graphics.ColorUtils.blendARGB(background, ink, .08f), ink,
            androidx.core.graphics.ColorUtils.blendARGB(background, ink, .3f), reading.link,
            12f * scaledDensity, 500)
        rasterStyle = RasterStyle(settings, scaledDensity, style)
        return style
    }

    // Only callback allocation is reused. Every bind still publishes current pixels,
    // pose, selection, admission and accessibility through NativeWorksheetView.bind.
    private fun rasterActions(current: ReaderModel,
        boundGeometry: app.smallthingz.alldoc.engine.SheetGeometry?): NativeWorksheetView.Actions {
        rasterCallbacks?.let { cached ->
            if (cached.model === current && cached.identity == identity &&
                cached.selectionRevision == sheetRevision && cached.sheet == sheet &&
                cached.geometry === boundGeometry) return cached.actions
        }
        val zoomIdentity = identity
        val zoomRevision = sheetRevision
        val callbacks = NativeWorksheetView.Actions(::allowed,
                { if (allowed()) current.updateSheetPosition(it, identity, sheetRevision) },
                { padded, visible, dx, dy -> if (allowed()) current.requestSheetViewport(padded, identity, sheetRevision, visible, dx, dy) else null },
                { size, density -> if (identity == current.documentId) current.updateSheetViewport(size, density, identity) },
                { if (allowed()) current.flushDocumentState() }, { if (allowed()) onScrollDirection(it) },
                { if (allowed()) onTap() }, { allowed() && onRevealControls() },
                { range, first, last ->
                    if (allowed()) {
                        // The view already closed this range over the merges of its bound geometry.
                        if (range == null || (boundGeometry != null && boundGeometry === model?.sheetGeometry))
                            select(range, first, last)
                        else select(null, null, null)
                    }
                },
                { selected }, { anchor }, { focus }, { cellText != null },
                { readSelection(it, false) }, {}, { _, _ -> }, { if (allowed()) onCanvasMotion() },
                requestExtended = { padded, visible, dx, dy, safeHeight ->
                    if (allowed()) current.requestSheetViewport(padded, identity, sheetRevision, visible, dx, dy,
                        safePaneHeight = safeHeight) else null
                }, requestWithUpper = { padded, visible, dx, dy, safe, upper ->
                    if (allowed()) current.requestSheetViewport(padded, identity, sheetRevision, visible, dx, dy,
                        safePaneHeight = safe, upperViewport = upper?.visible, upperSafeHeight = upper?.safeHeight) else null
                }, upperRegions = { if (allowed()) current.worksheetUpperRegions() else emptyList() },
                preparedUpperRegions = { if (allowed()) current.worksheetUpperRegions(allowOutgoing = false) else emptyList() },
                canCommitUpper = { allowed() && current.canArmWorksheetUpper() },
                zooming = { moving ->
                    val admitted = allowed()
                    if (!moving || admitted) current.setSheetZooming(moving, zoomIdentity, zoomRevision, resume = admitted)
                })
        rasterCallbacks = RasterCallbacks(current, identity, sheetRevision, sheet, boundGeometry, callbacks)
        return callbacks
    }

    private fun select(range: SheetCellRange?, first: SheetCellRange?, last: SheetCellRange?) {
        if (range != selected) {
            // Move input focus before the focused toolbar becomes GONE.
            if (range == null && overlayScroll.hasFocus() && allowed()) worksheet.requestFocus()
            copy.cancelInput(); text.cancelInput(); clear.cancelInput()
            cancelRead(); cellText = null
        }
        selected = range; anchor = first; focus = last
        updateControls(); bindRaster()
    }

    private fun readSelection(range: SheetCellRange, showText: Boolean): Boolean {
        val current = model ?: return false
        val geometry = current.sheetGeometry ?: return false
        if (!allowed() || copying || cellText != null || selected != range || !geometry.canCopySelection(range)) return false
        val readRange = if (showText) worksheetTextCell(geometry, range) ?: return false else range
        if (!showText && range.cellCount > SheetCellRange.MAX_CELLS) return false
        cancelRead(); copying = true; failed = false; readingText = showText
        val token = generation
        val owner = identity
        updateControls()
        copyJob = scope.launch {
            try {
                val value = current.sheetSelectionText(readRange, owner, sheetRevision)
                val result = if (showText && value != null) withContext(Dispatchers.Default) { worksheetCellText(value) } else value
                if (token != generation || !allowed() || identity != owner || selected != range) return@launch
                if (result == null) failed = true
                else if (showText) { worksheet.cancelMotion(); cellText = result; cell.text = result }
                else requireNotNull(context.getSystemService(ClipboardManager::class.java))
                    .setPrimaryClip(ClipData.newPlainText("AllDoc", result))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (token == generation && allowed()) failed = true }
            finally {
                if (token == generation) { copying = false; copyJob = null; updateControls(); bindRaster() }
            }
        }
        return true
    }

    private fun updateControls(resolvedPalette: ControlPalette? = null) {
        if (disposed) return
        val current = model
        // With pixels on screen, tile loading does not expose the progress view.
        // Raster and accessibility binding still run while all of these controls are hidden.
        val nextIdleControls = if (resolvedPalette != null && current != null && !current.loading &&
            current.sheetFrame != null && current.sheetsError == null && selected == null &&
            cellText == null && !copying && !failed && allowed() &&
            current.sheetGeometry?.sheet?.let { it.index == sheet && it.freezeRows == 0 && it.freezeColumns == 0 } == true) {
            val configuration = resources.configuration
            val density = resources.displayMetrics.density
            val previous = idleControls
            if (previous != null && previous.model === current && previous.identity == identity &&
                previous.sheetRevision == sheetRevision && previous.sheet == sheet &&
                previous.showFrozenPanes == current.showFrozenPanes && previous.palette == resolvedPalette &&
                previous.configuration == configuration && previous.density == density &&
                previous.direction == layoutDirection) {
                updateInsets()
                return
            }
            IdleControls(current, identity, sheetRevision, sheet, current.showFrozenPanes, resolvedPalette,
                Configuration(configuration), density, layoutDirection)
        } else null
        idleControls = null
        val revision = ++controlsBindRevision
        // Resolve paint before publishing callbacks; action admission and ink use this same bind.
        // A route may share its fresh palette within this bind; local events resolve anew.
        if (resolvedPalette != null) controlPalette = resolvedPalette
        else current?.let { controlPalette = NativeControlStyle(NativeReaderTheme.palette(context, it.appAppearance)).palette }
        worksheet.applyControlPalette(controlPalette)
        val admitted = allowed()
        progress.setColor(controlPalette.accent)
        AllDocAppearance.bindProgress(progress, controlPalette)
        val surfaceStyle = NativeSurfaceStyle(fillColor = controlPalette.raised, cornerRadiusDp = 12f)
        AllDocAppearance.bindSurface(selectionSurface, controlPalette, surfaceStyle)
        AllDocAppearance.bindSurface(status, controlPalette, surfaceStyle)
        overlayScroll.visibility = if (selected == null) View.GONE else View.VISIBLE
        val range = selected
        var selectionLabel = range?.let(::worksheetSelectionLabel).orEmpty()
        selectionOverlay.contentDescription = range?.let { "Selected cells ${worksheetSelectionLabel(it)}" }
        val reliable = range != null && current?.sheetGeometry?.canCopySelection(range) == true
        if (range != null && !reliable) {
            val canUseTextView = current?.info?.let { !it.windowedText && (it.textAvailable || it.reflowable) } == true
            if (canUseTextView) selectionLabel += "\nUse Text view to copy"
        } else if (range != null && range.cellCount > SheetCellRange.MAX_CELLS) selectionLabel += "\nToo many cells"
        if (!TextUtils.equals(label.text, selectionLabel)) label.text = selectionLabel
        val copyLabel = if (copying && !readingText) "Loading..." else if (failed && !readingText) "Retry copy" else "Copy"
        copy.contentDescription = copyLabel
        copy.bindReaderAction(controlPalette, text = copyLabel,
            enabled = admitted && !copying && cellText == null && reliable && range!!.cellCount <= SheetCellRange.MAX_CELLS)
        val textLabel = if (cellText != null) "Close text" else if (copying && readingText) "Loading..." else if (failed && readingText) "Retry text" else "Select text"
        if (text.label.getText() != textLabel) text.cancelInput()
        text.contentDescription = textLabel
        text.bindReaderAction(controlPalette, text = textLabel,
            enabled = admitted && !copying && range?.let { current?.sheetGeometry?.let { g -> worksheetTextCell(g, it) } } != null)
        clear.bindReaderAction(controlPalette, enabled = admitted)
        cell.visibility = if (cellText == null) View.GONE else View.VISIBLE
        (cell.parent as View).visibility = cell.visibility
        cell.isEnabled = admitted
        if (cellText == null) {
            cell.clearFocus()
            if (cell.text.isNotEmpty()) cell.text = ""
        }
        freeze.visibility = if (current?.sheetGeometry?.sheet?.let { it.freezeRows > 0 || it.freezeColumns > 0 } == true) View.VISIBLE else View.GONE
        val freezeLabel = if (current?.showFrozenPanes != false) "Hide frozen panes" else "Show frozen panes"
        if (freeze.label.getText() != freezeLabel) freeze.cancelInput()
        freeze.contentDescription = freezeLabel
        freeze.bindReaderAction(controlPalette, text = freezeLabel, enabled = admitted, container = controlPalette.raised)
        val loading = current?.sheetsLoading == true && current.sheetFrame == null
        progress.setPresentationActive(loading && admitted)
        progress.visibility = if (loading) View.VISIBLE else View.GONE
        val errorText = current?.sheetsError.orEmpty()
        if (!TextUtils.equals(error.text, errorText)) error.text = errorText
        status.visibility = if (current?.sheetsError == null) View.GONE else View.VISIBLE
        retry.bindReaderAction(controlPalette, enabled = admitted)
        // Equal fills need not publish a paint callback, including a content-only palette change.
        bindSelectionLabels(selectionSurface)
        bindStatusLabel(status)
        updateInsets()
        // A reentrant full bind can change the projection before this one finishes.
        idleControls = nextIdleControls.takeIf { revision == controlsBindRevision }
    }

    private fun bindSelectionLabels(surface: NativeSurface) {
        if (!surfaceLabelsReady || disposed) return
        AllDocAppearance.bindSurfaceLabel(label, surface, controlPalette)
        AllDocAppearance.bindSurfaceLabel(cell, surface, controlPalette)
        overlayScroll.bindIndicator(controlPalette, ReverbDesign.appearance.scrollIndicator)
        overlayScroll.bindIndicatorUnderlay(surface.paintedTextSurface)
        selectedTextScroll.bindIndicator(controlPalette, ReverbDesign.appearance.scrollIndicator)
        selectedTextScroll.bindIndicatorUnderlay(surface.paintedTextSurface)
    }

    private fun bindStatusLabel(surface: NativeSurface) {
        if (!surfaceLabelsReady || disposed) return
        AllDocAppearance.bindSurfaceLabel(error, surface, controlPalette)
        errorScroll.bindIndicator(controlPalette, ReverbDesign.appearance.scrollIndicator)
        errorScroll.bindIndicatorUnderlay(surface.paintedTextSurface)
    }

    private fun updateInsets() {
        (status.layoutParams as? LayoutParams)?.let {
            // Route insets and control binds may repeat while raster frames arrive.
            // setLayoutParams requests layout even for the same object and margins.
            if (it.leftMargin != selectionInsets.left || it.rightMargin != selectionInsets.right ||
                it.topMargin != selectionInsets.top || it.bottomMargin != selectionInsets.bottom) {
                it.leftMargin = selectionInsets.left; it.rightMargin = selectionInsets.right
                it.topMargin = selectionInsets.top; it.bottomMargin = selectionInsets.bottom
                status.layoutParams = it
            }
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        applyContentRunway(widthMeasureSpec, heightMeasureSpec)
        val outerWidth = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED)
            resources.displayMetrics.widthPixels else MeasureSpec.getSize(widthMeasureSpec)
        val available = (outerWidth - selectionInsets.left - selectionInsets.right -
            selectionOverlay.paddingLeft - selectionOverlay.paddingRight).coerceAtLeast(0)
        // A long action can wrap its label beside another action instead of taking a row alone.
        // At wider sizes the flow still places all naturally sized actions on one row.
        val actionWidth = ((available - dp(8)) / 2).coerceAtLeast(dp(48))
        for (button in arrayOf(copy, text, clear)) {
            val width = button.preferredWidth(false).coerceAtMost(actionWidth)
            if (button.layoutParams.width != width) button.layoutParams = button.layoutParams.apply { this.width = width }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val oldViewportHeight = worksheet.height
        val oldSelectionHeight = laidOutSelectionHeight
        val willShrink = overlayScroll.isVisible && overlayScroll.measuredHeight > oldSelectionHeight &&
            worksheet.measuredHeight in 1 until oldViewportHeight
        val selectedInGap = worksheet.takeExtendedSelectionReveal()
        val previouslyVisible = willShrink && (selectedInGap || worksheet.isSelectionFocusVisible())
        super.onLayout(changed, left, top, right, bottom)
        laidOutSelectionHeight = if (overlayScroll.isVisible) overlayScroll.height else 0
        // Reveal only when this row actually takes more space. Rebinding another cell,
        // clearing selection or growing the viewport never replays an earlier position.
        if (previouslyVisible && laidOutSelectionHeight > oldSelectionHeight &&
            worksheet.height in 1 until oldViewportHeight && allowed())
            worksheet.revealSelectionAfterViewportShrink()
    }

    private fun cancelRead() { generation++; copyJob?.cancel(); copyJob = null; copying = false; failed = false }
    private fun suspendInput() { worksheet.isEnabled = false; worksheet.cancelMotion(); cancelRead(); cellText = null; cell.clearFocus() }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (disposed) return
        lifecycle = findViewTreeLifecycleOwner()?.lifecycle
        lifecycle?.addObserver(lifecycleObserver)
        bindRaster(); updateControls()
    }
    override fun onDetachedFromWindow() {
        rasterCallbacks = null
        idleControls = null
        controlsBindRevision++
        suspendInput(); lifecycle?.removeObserver(lifecycleObserver); lifecycle = null
        super.onDetachedFromWindow()
    }
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_ESCAPE && event.action == KeyEvent.ACTION_DOWN && allowed() && selected != null) {
            if (cellText != null) { cellText = null; updateControls(); bindRaster() } else select(null, null, null)
            return true
        }
        return super.dispatchKeyEvent(event)
    }
    fun dispose() {
        if (disposed) return
        disposed = true; suspendInput(); progress.setPresentationActive(false)
        listOf(copy, text, clear, freeze, retry).forEach { it.close() }
        rasterCallbacks = null
        scope.cancel(); worksheet.release()
        lifecycle?.removeObserver(lifecycleObserver); lifecycle = null
    }
    private fun dp(value: Int) = context.readerDp(value)
    private fun button(label: String, action: () -> Unit) = nativeControlButton(context, label, action = action)
}
