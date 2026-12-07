package app.smallthingz.alldoc.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import app.smallthingz.alldoc.core.MarkdownDiagram
import app.smallthingz.alldoc.engine.DiagramGraphic
import app.smallthingz.alldoc.engine.DiagramReaderPaper
import app.smallthingz.alldoc.engine.DiagramRenderer
import app.smallthingz.alldoc.engine.DiagramSelectionMode
import app.smallthingz.alldoc.engine.DiagramSourceException
import app.smallthingz.alldoc.engine.DiagramTextDescription
import app.smallthingz.alldoc.engine.NativeDiagramRenderSession
import app.smallthingz.alldoc.theme.themed
import smallthingz.ui.alldoc.AllDocReaderActionFlow as NativeChoiceFlow
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlin.math.floor
import kotlin.math.sqrt
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.alldoc.AllDocSelectableLabels
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextRole
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.controls.ControlPalette
import smallthingz.ui.controls.ControlStyle
import smallthingz.ui.controls.textSurfaceRange
import smallthingz.ui.scroll.NativeScrollIndicatorHorizontalScrollView
import smallthingz.ui.scroll.horizontalContentGutterPx
import smallthingz.ui.reverb.ReverbDesign

/** The same physical viewport and pixel budget drive displayed and offscreen Markdown diagrams. */
internal data class MarkdownDiagramViewport(val availableWidth: Int, val density: Float, val zoom: Float,
    val readerPaper: DiagramReaderPaper? = null) {
    fun requestedWidth(width: Float): Double {
        val natural = width.toDouble() * density
        return (if (natural.isFinite() && natural > 0.0) minOf(availableWidth.toDouble(), natural)
            else availableWidth.toDouble()) * zoom
    }

    fun rasterWidth(width: Float, height: Float): Int {
        val ratio = height.toDouble() / width
        var pixels = floor(minOf(requestedWidth(width), 1440.0, 8192.0 / ratio,
            sqrt(2_000_000.0 / ratio))).toInt().coerceAtLeast(1)
        while (pixels > 1 && pixels * kotlin.math.ceil(pixels * ratio) > 2_000_000.0) pixels--
        return pixels
    }

    companion object {
        fun forRow(context: Context, rowWidth: Int, zoom: Float, readerPaper: DiagramReaderPaper? = null) = MarkdownDiagramViewport(
            (rowWidth - context.readerDp(32)).coerceAtLeast(0), context.resources.displayMetrics.density, zoom, readerPaper)
    }
}

/** Virtualized diagram with an explicit route back to its selectable, canonical source. */
internal class NativeMarkdownDiagramRow(context: Context, private val scope: CoroutineScope,
    val sourceScroll: HorizontalScrollView,
    private val renderDiagram: ((Context, String, String, CancellationSignal) -> DiagramGraphic)? = null,
) : LinearLayout(context) {
    private companion object {
        // One small SVG plus its text per active row: <1.7% of the 2,000,000-pixel ARGB ceiling.
        // Larger graphics still render normally; no extra bitmap or offscreen cache is retained.
        const val MAX_RETAINED_PAYLOAD_BYTES = 128L * 1024L
    }
    private var ownedNativeRenderSession: NativeDiagramRenderSession? = null
    var nativeSession: ((Long?) -> NativeDiagramRenderSession)? = null
    var labelInputEnabled: Boolean = true
        set(value) {
            if (value == field) return
            field = value
            if (!value) image.retire()
            updateLabelInput()
        }

    val selectionImage: MarkdownLabelImage get() = image

    private fun updateLabelInput() {
        val engine = diagram?.engine
        image.requestLabels = if (labelInputEnabled && active && !showingSource && bitmap != null &&
            (engine == "dot" || engine == "mermaid" || engine == "math") && renderDiagram == null) { hit -> selectLabel(hit, rangeOnly = false) } else null
        image.requestRangeLabels = if (image.requestLabels != null) ({ selectLabel(null, rangeOnly = true) }) else null
    }

    fun invalidateNativeEnvironment() {
        retireActionInput()
        retire(DiagramRowLifecycleTrace.Event.BIND_CHANGE)
        error = null
        val previous = ownedNativeRenderSession
        ownedNativeRenderSession = null
        previous?.close()
        schedule()
    }
    private val initialPalette = NativeControlStyle(NativeReaderTheme.palette(context, AppTheme.SYSTEM)).palette
    private var commandPalette = initialPalette
    private var documentUnderlay: Long? = null
    private var documentBackground = Color.WHITE
    private var documentForeground = Color.BLACK
    private val title = NativeText(context, initialPalette, NativeTextStyle(14f), NativeTextRole.MUTED).apply {
        maxLines = 2
        minimumHeight = context.readerDp(48)
        gravity = Gravity.CENTER_VERTICAL
    }
    private val toggle = nativeControlButton(context, "Source") { toggleAction?.invoke() }
    private val retry = nativeControlButton(context, "Retry diagram") {
        if (error?.retryable == true) { error = null; resetDetails(); schedule() }
    }
    private val status = NativeText(context, initialPalette, NativeTextStyle(14f), NativeTextRole.MUTED).apply {
        setPadding(context.readerDp(16), context.readerDp(8), context.readerDp(16), context.readerDp(8))
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val detailsToggle = nativeControlButton(context, "Details") { toggleDetails() }.apply { exposeReaderActionState() }
    private val details = NativeText(context, initialPalette, NativeTextStyle(14f, lineHeightSp = 20f), NativeTextRole.MUTED).apply {
        setPadding(context.readerDp(16), 0, context.readerDp(16), context.readerDp(8))
        setTextIsSelectable(true)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        visibility = View.GONE
    }
    // Errors are copyable UI metadata. Authored descriptions keep the plain details view above.
    private val errorDetails = AllDocSelectableLabels.create(context, initialPalette, "",
        NativeTextStyle(14f, lineHeightSp = 20f, fontFamily = "monospace"), NativeTextRole.MUTED).apply {
        setPadding(context.readerDp(16), 0, context.readerDp(16), context.readerDp(8))
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        visibility = View.GONE
    }
    private val image = object : MarkdownLabelImage(context) {
        override val isMathExpression: Boolean get() = diagram?.engine == "math"

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            // HorizontalScrollView otherwise discards the explicit display width.
            val displayWidth = layoutParams?.width ?: 0
            val imageWidthSpec = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED && displayWidth > 0) {
                MeasureSpec.makeMeasureSpec(displayWidth, MeasureSpec.EXACTLY)
            } else widthMeasureSpec
            super.onMeasure(imageWidthSpec, heightMeasureSpec)
        }
    }.apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        setBackgroundColor(Color.WHITE)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    }
    private val imageScroll = object : NativeScrollIndicatorHorizontalScrollView(context) {
        override fun computeScrollDeltaToGetChildRectOnScreen(rect: Rect): Int =
            if (image.hasLabelSelection && image.isFocused) 0 else super.computeScrollDeltaToGetChildRectOnScreen(rect)
    }.apply {
        clipIndicatorContentToBottomPadding = true
        setPadding(context.readerDp(16), context.readerDp(4), context.readerDp(16), context.readerDp(12))
        clipToPadding = false
        addView(image, LayoutParams(1, 0))
        visibility = View.GONE
    }
    private val header = NativeChoiceFlow(context).apply {
        setPadding(context.readerDp(16), context.readerDp(8), context.readerDp(16), 0)
        addView(title)
        addView(toggle)
        addView(detailsToggle)
    }
    private var compactMath = false
        set(value) {
            if (field == value) return
            field = value
            title.visibility = if (value) View.GONE else View.VISIBLE
            if (value && toggle.id == View.NO_ID) toggle.id = View.generateViewId()
            image.accessibilityTraversalBefore = if (value) toggle.id else View.NO_ID
        }
    private var diagram: MarkdownDiagram? = null
    private var documentKey: Long? = null
    private var zoom = 1f
    private var settings = ThemeSettings()
    private var active = false
    private var retainGraphicWhileInactive = false
    private var retainPresentationWhileInactive = false
    private var acceptedConfiguration: Configuration? = null
    private var showingSource = false
    private var searchSource = false
    private var toggleAction: (() -> Unit)? = null
    private var readyAction: (() -> Unit)? = null
    private var job: Job? = null
    private var cancellation: CancellationSignal? = null
    private var rasterCancellation: CancellationSignal? = null
    private var bitmap: Bitmap? = null
    private var labelSignal: CancellationSignal? = null
    private var labelJob: Job? = null
    private var retainedGraphic: DiagramGraphic? = null
    private var renderedWidth = 0
    private var revision = 0L
    internal var lifecycleTrace: DiagramRowLifecycleTrace? = null
    internal var lifecycleGeneration = 0L
    private var scheduleDepth = 0
    private var bindDepth = 0
    private data class DiagramFailure(val message: String, val retryable: Boolean,
        val statusMessage: String? = null)
    private var error: DiagramFailure? = null
    private enum class DetailsKind { ERROR, DESCRIPTION }
    private data class DiagramDetails(val kind: DetailsKind, val text: String)
    private var textDescription: DiagramTextDescription? = null
    private var detailsContent: DiagramDetails? = null
    private var detailsExpanded = false
    val showsImage: Boolean get() = !showingSource
    // Completion is independent of callback delivery and the coroutine's final cleanup.
    internal val geometrySettled: Boolean get() = showingSource || bitmap != null || error != null
    internal val completedPresentationBytes: Long get() {
        val accepted = bitmap ?: return 0L
        if (accepted.isRecycled || !isAttachedToWindow || showingSource || error != null ||
            status.visibility != View.GONE || image.drawable == null || renderedWidth <= 0 ||
            renderedWidth != (width - context.readerDp(32)).coerceAtLeast(0) ||
            acceptedConfiguration != resources.configuration) return 0L
        return accepted.allocationByteCount.toLong()
    }
    internal fun completedPresentationBounds(bounds: Rect): Boolean {
        if (completedPresentationBytes == 0L || imageScroll.visibility != View.VISIBLE ||
            image.width <= 0 || image.height <= 0 || image.width != image.layoutParams.width ||
            image.height != image.layoutParams.height) return false
        image.getDrawingRect(bounds)
        offsetDescendantRectToMyCoords(image, bounds)
        if (!bounds.intersect(imageScroll.left, imageScroll.top, imageScroll.right, imageScroll.bottom)) return false
        bounds.offset(left, top)
        return true
    }

    init {
        bindRetryOutline()
        bindCommandPaint()
        refreshIndicatorGeometry()
        image.cancelRequest = ::cancelLabels
        orientation = VERTICAL
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(status, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        detailsToggle.visibility = View.GONE
        addView(retry, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginStart = context.readerDp(16); bottomMargin = context.readerDp(8)
        })
        addView(details, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(errorDetails, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(imageScroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(sourceScroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        setPadding(0, 0, 0, context.readerDp(8))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY &&
            diagram?.engine == "math" && bitmap != null && imageScroll.visibility == View.VISIBLE &&
            sourceScroll.visibility == View.GONE && status.visibility == View.GONE &&
            detailsToggle.visibility == View.GONE && retry.visibility == View.GONE) {
            val rowWidth = MeasureSpec.getSize(widthMeasureSpec)
            val intrinsic = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            toggle.measure(intrinsic, intrinsic)
            val headerWidth = header.paddingLeft + toggle.measuredWidth + header.paddingRight
            val imageWidth = imageScroll.paddingLeft + image.layoutParams.width + imageScroll.paddingRight
            if (headerWidth.toLong() + imageWidth <= rowWidth - paddingLeft - paddingRight) {
                compactMath = true
                header.measure(MeasureSpec.makeMeasureSpec(headerWidth, MeasureSpec.EXACTLY), intrinsic)
                imageScroll.measure(MeasureSpec.makeMeasureSpec(imageWidth, MeasureSpec.EXACTLY), intrinsic)
                val contentHeight = maxOf(header.measuredHeight - header.paddingTop - header.paddingBottom,
                    imageScroll.measuredHeight - imageScroll.paddingTop - imageScroll.paddingBottom)
                val top = maxOf(header.paddingTop, imageScroll.paddingTop)
                val bottom = maxOf(header.paddingBottom, imageScroll.paddingBottom)
                setMeasuredDimension(rowWidth, resolveSize(paddingTop + top + contentHeight + bottom + paddingBottom,
                    heightMeasureSpec))
                return
            }
        }
        compactMath = false
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        if (!compactMath) {
            super.onLayout(changed, left, top, right, bottom)
            return
        }
        val rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
        val contentTop = paddingTop + maxOf(header.paddingTop, imageScroll.paddingTop)
        val contentBottom = height - paddingBottom - maxOf(header.paddingBottom, imageScroll.paddingBottom)
        fun place(child: View, atLeft: Boolean) {
            val x = if (atLeft) paddingLeft else width - paddingRight - child.measuredWidth
            val contentHeight = child.measuredHeight - child.paddingTop - child.paddingBottom
            val y = contentTop + (contentBottom - contentTop - contentHeight) / 2 - child.paddingTop
            child.layout(x, y, x + child.measuredWidth, y + child.measuredHeight)
        }
        place(imageScroll, atLeft = !rtl)
        place(header, atLeft = rtl)
    }

    fun bind(key: Long?, value: MarkdownDiagram, sourceVisible: Boolean, searchSource: Boolean,
        zoom: Float, foreground: Int, background: Int, active: Boolean, settings: ThemeSettings,
        onToggle: () -> Unit, onReady: () -> Unit) {
        if (lifecycleTrace == null) {
            bindNow(key, value, sourceVisible, searchSource, zoom, foreground, background, active, settings, onToggle, onReady)
            return
        }
        bindDepth++
        try {
            bindNow(key, value, sourceVisible, searchSource, zoom, foreground, background, active, settings, onToggle, onReady)
        } finally { bindDepth-- }
    }

    private fun bindNow(key: Long?, value: MarkdownDiagram, sourceVisible: Boolean, searchSource: Boolean,
        zoom: Float, foreground: Int, background: Int, active: Boolean, settings: ThemeSettings,
        onToggle: () -> Unit, onReady: () -> Unit) {
        val newDiagram = key != documentKey || diagram != value
        if (newDiagram || showingSource != sourceVisible || this.searchSource != searchSource || !active)
            retireActionInput()
        val nextSettings = settings.normalized()
        if (newDiagram || this.zoom != zoom || this.settings != nextSettings) {
            retire(DiagramRowLifecycleTrace.Event.BIND_CHANGE, keepGraphic = !newDiagram && readerPaper(this.settings) == readerPaper(nextSettings),
                detail = (if (newDiagram) 1 else 0) or (if (this.zoom != zoom) 2 else 0) or
                    (if (this.settings != nextSettings) 4 else 0))
            if (newDiagram || (this.zoom != zoom && error?.retryable == true)) error = null
        }
        if (newDiagram) {
            if (nativeSession == null) {
                val previous = ownedNativeRenderSession
                ownedNativeRenderSession = null
                previous?.close()
            }
            resetDetails()
            clearImageGeometry()
            imageScroll.scrollTo(0, 0)
        }
        documentKey = key
        diagram = value
        this.zoom = zoom
        this.settings = nextSettings
        documentBackground = background
        documentForeground = foreground
        refreshIndicatorGeometry()
        image.setBackgroundColor(DocumentColors.palette(nextSettings).background)
        showingSource = sourceVisible
        this.searchSource = searchSource
        this.active = active
        updateLabelInput()
        if (active) {
            retainGraphicWhileInactive = false
            retainPresentationWhileInactive = false
        }
        toggleAction = onToggle
        readyAction = onReady
        val math = value.engine == "math"
        val graphicName = if (math) "Math" else "Diagram"
        title.text = value.displayName.removeSuffix(" diagram")
        title.contentDescription = value.displayName
        updateImageDescription()
        bindMetadataPaint()
        retry.label.setText(if (math) "Retry math" else "Retry diagram")
        toggle.label.setText(if (sourceVisible) graphicName else "Source")
        bindCommandPaint()
        toggle.contentDescription = if (searchSource) "$graphicName source is shown for search results"
            else if (sourceVisible) "Show ${graphicName.lowercase()}" else "Show source"
        toggle.tooltipText = toggle.contentDescription
        details.isEnabled = active
        errorDetails.isEnabled = active
        if (sourceVisible || !active) retireDetailsInput()
        // Source/Appearance retain only bounded SVGs. A separately admitted pause may
        // keep this row's completed presentation; neither permission keeps pending work.
        if (sourceVisible || !active) retire(DiagramRowLifecycleTrace.Event.SOURCE_OR_INACTIVE,
            keepGraphic = sourceVisible && active || !active && retainGraphicWhileInactive,
            keepPresentation = !sourceVisible && !active && retainPresentationWhileInactive)
        sourceScroll.visibility = if (sourceVisible) View.VISIBLE else View.GONE
        imageScroll.visibility = if (sourceVisible || image.layoutParams.height == 0) View.GONE else View.VISIBLE
        if (sourceVisible) {
            status.text = if (searchSource) "Source shown for matching search results" else "$graphicName source"
            status.visibility = View.VISIBLE
            retry.visibility = View.GONE
            hideDetails()
        } else schedule()
    }

    /** App commands keep their own shared backing; document paint and render ownership are untouched. */
    fun applyAppPalette(palette: ControlPalette) {
        if (commandPalette == palette) {
            refreshIndicatorGeometry()
            return
        }
        commandPalette = palette
        bindMetadataPaint()
        refreshIndicatorGeometry()
        bindRetryOutline()
        bindCommandPaint()
    }

    /** The thumb sits in the viewport gutter, above the outer document paper, not image pixels. */
    fun bindDocumentUnderlay(surface: Long) {
        documentUnderlay = surface
        imageScroll.bindIndicatorUnderlay(surface)
    }

    fun refreshIndicatorGeometry() {
        val style = ReverbDesign.appearance.scrollIndicator
        val bottom = maxOf(context.readerDp(12),
            style.horizontalContentGutterPx(resources.displayMetrics.density))
        if (imageScroll.paddingBottom != bottom)
            imageScroll.setPadding(imageScroll.paddingLeft, imageScroll.paddingTop, imageScroll.paddingRight, bottom)
        imageScroll.bindIndicator(commandPalette, style)
        imageScroll.bindIndicatorUnderlay(documentUnderlay ?: textSurfaceRange(documentBackground))
    }

    private fun bindRetryOutline() {
        val outline = ControlStyle(context, commandPalette).shape(Color.TRANSPARENT, 12, commandPalette.outline)
        retry.foreground = AllDocAppearance.foregroundIcon(retry, outline, commandPalette)
    }

    /** Metadata keeps document contrast; only UI labels inherit app foreground grain. */
    private fun bindMetadataPaint() {
        val muted = ColorUtils.blendARGB(documentForeground, documentBackground, .28f)
        val raised = ColorUtils.blendARGB(documentBackground, documentForeground, .07f)
        val document = NativeControlStyle(documentForeground, muted, documentForeground,
            documentBackground, raised)
        val metadata = document.copy(basePalette = commandPalette).palette
        title.applyPalette(metadata)
        status.applyPalette(metadata)
        errorDetails.applyPalette(metadata)
        // Description is authored document prose, not an opted-in UI label.
        details.applyPalette(document.palette)
    }

    private fun bindCommandPaint() {
        toggle.bindReaderAction(commandPalette, enabled = active && !searchSource, container = commandPalette.raised)
        retry.bindReaderAction(commandPalette, enabled = active, container = commandPalette.raised)
        detailsToggle.bindReaderAction(commandPalette, enabled = active, container = commandPalette.raised)
    }

    /** Appearance is independent of canonical text preparation and cannot repair invalid source. */
    private fun readerPaper(value: ThemeSettings): DiagramReaderPaper? =
        if (renderDiagram == null) DiagramReaderPaper.from(value) else null

    fun updateAppearance(value: ThemeSettings) {
        val next = value.normalized()
        if (settings == next) return
        val retainPaint = readerPaper(settings) == readerPaper(next)
        settings = next
        retire(DiagramRowLifecycleTrace.Event.APPEARANCE, keepGraphic = retainPaint, detail = 1)
        image.setBackgroundColor(DocumentColors.palette(next).background)
        schedule()
    }

    fun setActive(value: Boolean, retainCompletedGraphic: Boolean = false,
        retainCompletedPresentation: Boolean = false) {
        val retain = !value && retainCompletedGraphic
        val presentation = !value && retainCompletedPresentation && completedPresentationBytes > 0L
        // Revocation must still retire resources when input was already inactive.
        if (active == value && retainGraphicWhileInactive == retain &&
            retainPresentationWhileInactive == presentation) return
        val observedPresentation = if (lifecycleTrace?.acceptingEvents == true && value &&
            retainPresentationWhileInactive) bitmap else null
        active = value
        updateLabelInput()
        retainGraphicWhileInactive = retain
        retainPresentationWhileInactive = presentation
        bindCommandPaint()
        details.isEnabled = value
        errorDetails.isEnabled = value
        if (!value) { retireActionInput(); retireDetailsInput() }
        if (!value) retire(DiagramRowLifecycleTrace.Event.SET_INACTIVE, keepGraphic = retain,
            keepPresentation = presentation, requestedPresentation = retainCompletedPresentation) else {
            schedule()
            if (observedPresentation != null && bitmap === observedPresentation)
                trace(DiagramRowLifecycleTrace.Event.PRESENTATION_RESUMED)
        }
    }

    fun release() {
        documentUnderlay = null
        retireActionInput()
        retainGraphicWhileInactive = false
        retire(DiagramRowLifecycleTrace.Event.RELEASE)
        clearImageGeometry()
        diagram = null
        documentKey = null
        toggleAction = null
        readyAction = null
        error = null
        resetDetails()
        val previous = ownedNativeRenderSession
        ownedNativeRenderSession = null
        previous?.close()
    }

    fun ownsControlAt(x: Float, y: Float): Boolean =
        hit(toggle, x, y) || hit(retry, x, y) || hit(detailsToggle, x, y) || hit(details, x, y) || hit(errorDetails, x, y) ||
            (image.hasLabelSelection && hit(imageScroll, x, y) && hit(image, x, y))

    fun dismissLabelOutside(x: Float, y: Float) {
        if ((labelSignal != null || image.hasLabelSelection) && !(hit(imageScroll, x, y) && hit(image, x, y))) image.retire()
    }
    private fun hit(view: View, x: Float, y: Float): Boolean {
        if (view.visibility != View.VISIBLE) return false
        var left = view.left.toFloat()
        var top = view.top.toFloat()
        var parent = view.parent
        while (parent is View && parent !== this) {
            left += parent.left - parent.scrollX
            top += parent.top - parent.scrollY
            parent = parent.parent
        }
        return x >= left && x < left + view.width && y >= top && y < top + view.height
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshIndicatorGeometry()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refreshIndicatorGeometry()
        trace(DiagramRowLifecycleTrace.Event.ATTACH)
        schedule()
    }
    override fun onDetachedFromWindow() {
        retireActionInput()
        retainGraphicWhileInactive = false
        retireDetailsInput()
        retire(DiagramRowLifecycleTrace.Event.DETACH)
        super.onDetachedFromWindow()
    }
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        if (!hasWindowFocus) { image.retire(); retireActionInput(); retireDetailsInput() }
        super.onWindowFocusChanged(hasWindowFocus)
    }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw) {
            trace(DiagramRowLifecycleTrace.Event.WIDTH_CHANGED, oldWidth = oldw, oldHeight = oldh)
            if (retainPresentationWhileInactive) retire(DiagramRowLifecycleTrace.Event.WIDTH_CHANGED)
            schedule()
        }
    }

    private fun toggleDetails() {
        val content = currentDetails() ?: return
        if (!active || showingSource || !isAttachedToWindow || detailsToggle.visibility != View.VISIBLE ||
            detailsContent != content) return
        detailsExpanded = !detailsExpanded
        if (!detailsExpanded) retireDetailsInput()
        showDetails(content)
    }

    private fun currentDetails(): DiagramDetails? {
        error?.let { return DiagramDetails(DetailsKind.ERROR, it.message) }
        return (textDescription as? DiagramTextDescription.Available)?.let {
            DiagramDetails(DetailsKind.DESCRIPTION, it.text)
        }
    }

    private fun unavailableDescription(reason: String): String = when (reason) {
        "limit_exceeded" -> "This diagram is too large for a complete text description. Show source to read its text."
        "unsupported_layout" -> "A complete text description is not available for this diagram layout. Show source to read its text."
        "unsupported_node" -> "A complete text description is not available for these diagram shapes. Show source to read its text."
        "label_unavailable" -> "Not all diagram labels could be read for a complete text description. Show source to read its text."
        "invalid_graph" -> "A complete text description could not be verified. Show source to read its text."
        else -> "This diagram type does not yet have a text description. Show source to read its text."
    }

    private fun updateImageDescription() {
        val name = diagram?.displayName ?: "Diagram"
        if (diagram?.engine == "math") {
            image.contentDescription = "$name. Show source to read or select the expression."
            return
        }
        image.contentDescription = when (val value = textDescription) {
            is DiagramTextDescription.Available -> "$name. Show description to read its text and connections."
            is DiagramTextDescription.Unavailable -> "$name. ${unavailableDescription(value.reason)}"
            null -> "$name. Show source to read or select the diagram text."
        }
    }

    private fun showDetails(content: DiagramDetails) {
        val description = content.kind == DetailsKind.DESCRIPTION
        val detailView = if (description) details else errorDetails
        if (detailsContent != content) {
            resetDetails()
            detailsContent = content
            // Parser caret markers use character columns; descriptions remain prose.
            detailView.applyStyle(NativeTextStyle(14f, lineHeightSp = 20f,
                fontFamily = if (description) "sans-serif" else "monospace"))
            // Full text is selectable; only the concise rendering status is a live region.
            detailView.text = content.text
        }
        detailsToggle.label.setText(if (description) {
            if (detailsExpanded) "Hide description" else "Description"
        } else if (detailsExpanded) "Hide details" else "Details")
        detailsToggle.contentDescription = if (description) {
            if (detailsExpanded) "Hide diagram description" else "Show diagram description"
        } else if (diagram?.engine == "math") {
            if (detailsExpanded) "Hide math error details" else "Show math error details"
        } else if (detailsExpanded) "Hide diagram error details" else "Show diagram error details"
        detailsToggle.tooltipText = detailsToggle.contentDescription
        ViewCompat.setStateDescription(detailsToggle, if (detailsExpanded) "Expanded" else "Collapsed")
        detailsToggle.visibility = View.VISIBLE
        detailView.importantForAccessibility = if (detailsExpanded) View.IMPORTANT_FOR_ACCESSIBILITY_YES
            else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        detailView.visibility = if (detailsExpanded) View.VISIBLE else View.GONE
    }

    private fun retireActionInput() {
        // A retained control must not finish an old press against a replacement action.
        toggle.cancelInput()
        retry.cancelInput()
    }

    private fun retireDetailsInput() {
        detailsToggle.cancelInput()
        details.cancelPendingInputEvents()
        details.isPressed = false
        details.clearFocus()
        errorDetails.cancelPendingInputEvents()
        errorDetails.isPressed = false
        errorDetails.clearFocus()
    }

    private fun hideDetails() {
        retireDetailsInput()
        detailsToggle.visibility = View.GONE
        details.visibility = View.GONE
        details.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        errorDetails.visibility = View.GONE
        errorDetails.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    private fun resetDetails() {
        hideDetails()
        detailsToggle.clearFocus()
        detailsContent = null
        detailsExpanded = false
        details.text = ""
        errorDetails.text = ""
    }

    private fun schedule() {
        if (lifecycleTrace == null) { scheduleNow(); return }
        scheduleDepth++
        try { scheduleNow() } finally { scheduleDepth-- }
    }

    private fun scheduleNow() {
        if (showingSource || !active) return
        if (bitmap != null && acceptedConfiguration != resources.configuration)
            retire(DiagramRowLifecycleTrace.Event.APPEARANCE, detail = 2)
        val value = diagram ?: return
        val graphicName = if (value.engine == "math") "Math" else "Diagram"
        if (!value.complete) error = DiagramFailure(
            if (value.engine == "math") "The math expression is incomplete. Show source to read the retained expression."
            else "The source is incomplete because the document was truncated. Open the complete document to render it.", false)
        else if (value.renderSource.isEmpty()) error = DiagramFailure("The ${graphicName.lowercase()} source is empty.", false)
        val failure = error
        if (failure != null) {
            status.text = failure.statusMessage ?: "$graphicName could not be rendered."
            status.visibility = View.VISIBLE
            retry.visibility = if (failure.retryable) View.VISIBLE else View.GONE
            imageScroll.visibility = View.GONE
            textDescription = null
            updateImageDescription()
            showDetails(DiagramDetails(DetailsKind.ERROR, failure.message))
            return
        }
        val available = (width - context.readerDp(32)).coerceAtLeast(0)
        if (isAttachedToWindow && job?.isActive == true && bitmap == null) {
            if (renderedWidth != available) {
                renderedWidth = available
                // Geometry can supersede raster work without retiring width-independent SVG production.
                rasterCancellation?.cancel()
            }
            return
        }
        if (!isAttachedToWindow || available == 0) {
            status.text = "Rendering ${graphicName.lowercase()}…"
            status.visibility = View.VISIBLE
            retry.visibility = View.GONE
            return
        }
        if (renderedWidth == available && (bitmap != null || job?.isActive == true)) return
        retire(DiagramRowLifecycleTrace.Event.SCHEDULE_RESTART, keepGraphic = true)
        renderedWidth = available
        // Only accepted dimensions for this content reserve space while pixels are replaced.
        imageScroll.visibility = if (image.layoutParams.height > 0) View.VISIBLE else View.GONE
        status.text = "Rendering ${graphicName.lowercase()}…"
        status.visibility = View.VISIBLE
        retry.visibility = View.GONE
        val ticket = revision
        val renderSettings = settings
        val renderZoom = zoom
        val signal = CancellationSignal()
        cancellation = signal
        // withContext can discard its return on cancellation; retain ownership until Main accepts it.
        val pending = AtomicReference<Bitmap?>()
        trace(DiagramRowLifecycleTrace.Event.SCHEDULE_LAUNCH)
        job = scope.launch {
            var ownedGraphic: DiagramGraphic? = null
            val pendingGraphic = AtomicReference<DiagramGraphic?>()
            var primary: Throwable? = null
            try {
                coroutineContext.ensureActive()
                if (ticket != revision || signal.isCanceled || !isAttachedToWindow || !active || showingSource) return@launch
                // Acquire on Main before suspension. The field may retire while IO still owns its loan.
                ownedGraphic = retainedGraphic?.retain()
                // Resolve the document owner on Main inside OOM recovery, then keep that exact owner on IO.
                val nativeOwner = if (renderDiagram != null || ownedGraphic != null) null else
                    nativeSession?.invoke(documentKey) ?: ownedNativeRenderSession
                    ?: NativeDiagramRenderSession(context).also { ownedNativeRenderSession = it }
                val graphic = try {
                    ownedGraphic ?: withContext(Dispatchers.IO) {
                        (renderDiagram?.invoke(context.applicationContext, value.renderSource, value.engine, signal)
                            ?: requireNotNull(nativeOwner).render(value.renderSource, value.engine, signal, readerPaper = readerPaper(renderSettings)))
                            .also { pendingGraphic.set(it) }
                    }
                } catch (_: OutOfMemoryError) {
                    coroutineContext.ensureActive()
                    if (ticket == revision && !signal.isCanceled && isAttachedToWindow && active && !showingSource) {
                        replaceRetainedGraphic(null)
                        error = DiagramFailure("There wasn't enough memory to render this diagram. Retry or show the source.", true)
                        schedule()
                        readyAction?.invoke()
                    }
                    return@launch
                }
                ownedGraphic = graphic
                pendingGraphic.compareAndSet(graphic, null)
                coroutineContext.ensureActive()
                if (ticket != revision || signal.isCanceled || !isAttachedToWindow || !active || showingSource) return@launch
                while (true) {
                    coroutineContext.ensureActive()
                    if (ticket != revision || signal.isCanceled || !isAttachedToWindow || !active || showingSource) return@launch
                    // SVG layout is width-independent; each raster owns its current configuration.
                    val rasterConfiguration = Configuration(resources.configuration)
                    val viewport = MarkdownDiagramViewport.forRow(context, width, renderZoom)
                    val rasterAvailable = viewport.availableWidth
                    renderedWidth = rasterAvailable
                    if (rasterAvailable == 0) {
                        replaceRetainedGraphic(graphic)
                        return@launch
                    }
                    val requestedWidth = viewport.requestedWidth(graphic.width)
                    val rasterSignal = CancellationSignal()
                    rasterCancellation = rasterSignal
                    val rendered = try {
                        withContext(Dispatchers.IO) {
                            val rasterWidth = viewport.rasterWidth(graphic.width, graphic.height)
                            val result = themed(graphic.raster(rasterWidth, rasterSignal, renderSettings), renderSettings, rasterSignal, emptyList())
                                .also { pending.set(it) }
                            graphic.timing?.firstThemeReady()
                            result
                        }
                    } catch (_: OutOfMemoryError) {
                        coroutineContext.ensureActive()
                        if (ticket == revision && !signal.isCanceled && isAttachedToWindow && active && !showingSource) {
                            replaceRetainedGraphic(null)
                            error = DiagramFailure("There wasn't enough memory to render this diagram. Retry or show the source.", true)
                            schedule()
                            readyAction?.invoke()
                        }
                        return@launch
                    } catch (cancelled: OperationCanceledException) {
                        coroutineContext.ensureActive()
                        if (!rasterSignal.isCanceled) throw cancelled
                        if (ticket != revision || signal.isCanceled || !isAttachedToWindow || !active || showingSource) return@launch
                        pending.getAndSet(null)?.recycle()
                        continue
                    } finally {
                        if (rasterCancellation === rasterSignal) rasterCancellation = null
                    }
                    coroutineContext.ensureActive()
                    if (ticket != revision || signal.isCanceled || !isAttachedToWindow || !active || showingSource) return@launch
                    if (rasterSignal.isCanceled || rasterConfiguration != resources.configuration ||
                        rasterAvailable != (width - context.readerDp(32)).coerceAtLeast(0)) {
                        pending.getAndSet(null)?.recycle()
                        continue
                    }
                    replaceRetainedGraphic(graphic)
                    bitmap = pending.getAndSet(null)
                    acceptedConfiguration = rasterConfiguration
                    val ratio = rendered.height.toDouble() / rendered.width
                    val displayWidth = minOf(requestedWidth, 8192.0, 8192.0 / ratio).toInt().coerceAtLeast(1)
                    image.layoutParams = image.layoutParams.apply {
                        width = displayWidth
                        height = (displayWidth * ratio).toInt().coerceAtLeast(1)
                    }
                    image.labelPage = null
                    image.documentRange = null
                    image.setImageBitmap(rendered)
                    updateLabelInput()
                    imageScroll.visibility = View.VISIBLE
                    textDescription = graphic.textDescription
                    updateImageDescription()
                    currentDetails()?.let(::showDetails)
                    status.visibility = View.GONE
                    retry.visibility = View.GONE
                    trace(DiagramRowLifecycleTrace.Event.PUBLISHED)
                    graphic.timing?.firstPublication()
                    readyAction?.invoke()
                    image.documentOwner?.imageRasterReady(image)
                    return@launch
                }
            } catch (cancelled: CancellationException) {
                primary = cancelled
                throw cancelled
            } catch (failure: OutOfMemoryError) {
                primary = failure
                coroutineContext.ensureActive()
                if (ticket == revision && !signal.isCanceled && isAttachedToWindow && active && !showingSource) {
                    replaceRetainedGraphic(null)
                    error = DiagramFailure("There wasn't enough memory to render this diagram. Retry or show the source.", true)
                    schedule()
                    readyAction?.invoke()
                }
            } catch (failure: Exception) {
                primary = failure
                if (ticket == revision && !signal.isCanceled && active && !showingSource) {
                    replaceRetainedGraphic(null)
                    val retryable = failure !is DiagramSourceException
                    val diagnostic = try {
                        if (value.engine == "math") failure.message ?: "Show source to inspect this expression."
                        else failure.stackTraceToString()
                    } catch (_: OutOfMemoryError) {
                        // Diagnostic formatting must preserve the existing low-memory recovery path.
                        failure.message?.ifBlank { null } ?:
                            if (retryable) "Try again or show the source." else "Show the source to inspect this diagram."
                    }
                    error = DiagramFailure(diagnostic, retryable)
                    schedule()
                    readyAction?.invoke()
                }
            } catch (failure: Throwable) {
                primary = failure
                throw failure
            } finally {
                if (ticket == revision) { job = null; cancellation = null }
                var cleanupFailure: Throwable? = null
                fun cleanup(action: () -> Unit) {
                    try { action() } catch (failure: Throwable) {
                        if (cleanupFailure == null) cleanupFailure = failure
                        else if (cleanupFailure !== failure) cleanupFailure!!.addSuppressed(failure)
                    }
                }
                cleanup { pending.getAndSet(null)?.recycle() }
                cleanup { pendingGraphic.getAndSet(null)?.close() }
                cleanup { ownedGraphic?.close() }
                cleanupFailure?.let { failure ->
                    if (primary == null) throw failure else if (primary !== failure) primary!!.addSuppressed(failure)
                }
            }
        }
    }

    private fun traceFlags(): Int =
        (if (active) 1 else 0) or (if (showingSource) 2 else 0) or
            (if (isAttachedToWindow) 4 else 0) or (if (job?.isActive == true) 8 else 0) or
            (if (bitmap != null) 16 else 0) or (if (retainedGraphic != null) 32 else 0) or
            (if (acceptedConfiguration == resources.configuration) 64 else 0) or
            (if (renderedWidth == (width - context.readerDp(32)).coerceAtLeast(0)) 128 else 0) or
            (if (status.visibility == View.GONE) 256 else 0) or
            (if (image.width == image.layoutParams.width && image.height == image.layoutParams.height) 512 else 0)

    private fun trace(event: Int, detail: Int = 0, oldWidth: Int = -1, oldHeight: Int = -1,
        keep: Int = 0, bytes: Long = 0L) {
        val observer = lifecycleTrace?.takeIf { it.acceptingEvents } ?: return
        try {
            observer.record(System.identityHashCode(this), lifecycleGeneration, revision, event,
                width, height, renderedWidth, oldWidth, oldHeight, detail, bindDepth, scheduleDepth,
                traceFlags(), keep, bytes)
        } catch (_: Exception) { } catch (_: OutOfMemoryError) { }
    }

    internal fun observeRetention(kind: Int, reason: Int, detail: Int = 0,
        bytes: Long = 0L, remaining: Long = -1L) {
        val observer = lifecycleTrace?.takeIf { it.acceptingEvents } ?: return
        try {
            observer.retention(lifecycleGeneration, revision, kind, reason, detail,
                System.identityHashCode(this), traceFlags(), windowVisibility, bytes, remaining, 0)
        } catch (_: Exception) { } catch (_: OutOfMemoryError) { }
    }

    private fun cancelLabels() {
        image.documentOwner?.imageRequestFinished(image)
        labelSignal?.cancel()
        labelSignal = null
        labelJob?.cancel()
        labelJob = null
    }

    private fun selectLabel(hit: PointF?, rangeOnly: Boolean): Boolean {
        val value = diagram ?: return false
        val original = bitmap ?: return false
        if (!labelInputEnabled || !active || showingSource || !hasWindowFocus() || completedPresentationBytes == 0L) return false
        val owner = nativeSession?.invoke(documentKey) ?: ownedNativeRenderSession ?: return false
        cancelLabels()
        val appearance = settings
        val ticket = revision
        val pixelWidth = original.width
        val pixelHeight = original.height
        val signal = CancellationSignal()
        val visible = image.visibleBitmapBounds() ?: return false
        val origin = IntArray(2).also(image::getLocationInWindow)
        val previousFocus = rootView.findFocus()
        val pending = AtomicReference<Bitmap?>()
        labelSignal = signal
        labelJob = scope.launch {
            var ownedGraphic: DiagramGraphic? = null
            try {
                coroutineContext.ensureActive()
                if (ticket != revision || signal.isCanceled || original !== bitmap) return@launch
                // Main acquires before suspension; a rebind may retire the field while IO draws.
                ownedGraphic = retainedGraphic?.takeIf { it.textGeometry != null }?.retain()
                val cohort = ownedGraphic
                val selected = withContext(Dispatchers.IO) {
                    (cohort?.retain() ?: owner.render(value.renderSource, value.engine, signal,
                        DiagramSelectionMode.SELECTION, readerPaper(appearance))).use { graphic ->
                        val raster = graphic.rasterWithLabels(pixelWidth, signal, appearance)
                        pending.set(raster.bitmap)
                        val labels = raster.labels ?: return@use null
                        if (raster.bitmap.width != pixelWidth || raster.bitmap.height != pixelHeight) return@use null
                        val selection = if (rangeOnly) null else
                            (if (hit == null) markdownVisibleWord(labels, visible) else nativePageWordSelection(0, labels, hit)) ?: return@use null
                        pending.set(themed(raster.bitmap, appearance, signal, emptyList()))
                        labels to selection
                    }
                }
                if (labelSignal !== signal || ticket != revision || original !== bitmap || !active || showingSource ||
                    !hasWindowFocus() || completedPresentationBytes == 0L || !rangeOnly && (rootView.findFocus() !== previousFocus ||
                    !origin.contentEquals(IntArray(2).also(image::getLocationInWindow)) || visible != image.visibleBitmapBounds())) return@launch
                val (page, word) = selected ?: return@launch
                val accepted = requireNotNull(pending.get())
                image.setImageBitmap(accepted)
                bitmap = pending.getAndSet(null)
                original.recycle()
                image.labelPage = page
                image.documentOwner?.imageReady(image, page, MarkdownDiagramViewport.forRow(context, width, zoom, readerPaper(appearance)))
                if (word != null) image.accept(word, hit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: OperationCanceledException) {
                // A row can be rebound while the native worker is returning its layout.
            } catch (_: Exception) {
                // The ordinary diagram and its source remain available on a selection-only failure.
            } catch (_: OutOfMemoryError) {
                // Keep the already published raster when the optional second render cannot fit.
            } finally {
                try { ownedGraphic?.close() }
                finally {
                    try { pending.getAndSet(null)?.takeUnless { it.isRecycled }?.recycle() }
                    finally {
                        if (labelSignal === signal) { labelSignal = null; labelJob = null; image.documentOwner?.imageRequestFinished(image) }
                    }
                }
            }
        }
        return true
    }

    private fun clearImageGeometry() {
        imageScroll.visibility = View.GONE
        if (image.layoutParams.height != 0) {
            image.layoutParams = image.layoutParams.apply { width = 1; height = 0 }
        }
    }

    private fun replaceRetainedGraphic(value: DiagramGraphic?) {
        val next = value?.takeIf { it.retainedUtf16Bytes <= MAX_RETAINED_PAYLOAD_BYTES }?.retain()
        val previous = retainedGraphic
        retainedGraphic = next
        previous?.close()
    }

    private fun retire(reason: Int, keepGraphic: Boolean = false, detail: Int = 0,
        keepPresentation: Boolean = false, requestedPresentation: Boolean = keepPresentation) {
        image.retire()
        image.requestLabels = null
        val presentationBytes = if (keepPresentation) completedPresentationBytes else 0L
        val presentation = presentationBytes > 0L
        trace(reason, detail, keep = (if (keepGraphic) 1 else 0) or (if (requestedPresentation) 2 else 0) or
            (if (keepGraphic && retainedGraphic != null) 4 else 0) or (if (presentation) 8 else 0), bytes = presentationBytes)
        retainPresentationWhileInactive = presentation
        val retiredGraphic = if (!keepGraphic) retainedGraphic.also { retainedGraphic = null } else null
        try {
        if (!presentation) {
            textDescription = null
            if (detailsContent?.kind == DetailsKind.DESCRIPTION) resetDetails() else retireDetailsInput()
            updateImageDescription()
        } else retireDetailsInput()
        revision++
        cancellation?.cancel()
        cancellation = null
        rasterCancellation?.cancel()
        rasterCancellation = null
        job?.cancel()
        job = null
        if (!presentation) {
            image.labelPage = null
            image.documentRange = null
            image.setImageDrawable(null)
            bitmap?.recycle()
            bitmap = null
            acceptedConfiguration = null
            renderedWidth = 0
        }
        } finally { retiredGraphic?.close() }
    }
}
