package app.smallthingz.alldoc.ui

import smallthingz.ui.alldoc.AllDocFieldOutlines

import smallthingz.ui.alldoc.AllDocEditableFields

import smallthingz.ui.scroll.NativeScrollIndicatorScrollView
import smallthingz.ui.interaction.view.readCachedAnimatorDurationScale
import smallthingz.ui.reverb.ReverbFadeMotion
import smallthingz.ui.reverb.ReverbDesign

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.drawable.RippleDrawable
import smallthingz.ui.controls.ControlStyle
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.TextUtils
import android.text.method.SingleLineTransformationMethod
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.AlphaAnimation
import android.view.animation.AnimationUtils
import android.view.animation.Transformation
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.Space
import androidx.activity.ComponentDialog
import androidx.core.graphics.Insets
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.doOnAttach
import app.smallthingz.alldoc.BuildConfig
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.fonts.DocumentFontDocumentState
import app.smallthingz.alldoc.fonts.DocumentFontMatch
import app.smallthingz.alldoc.fonts.DocumentFontReportStatus
import app.smallthingz.alldoc.state.AppTheme
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.alldoc.AllDocSelectableLabels
import smallthingz.ui.components.NativeActionSheet
import smallthingz.ui.components.NativeChip
import smallthingz.ui.components.NativeChoice
import smallthingz.ui.components.NativeChoiceSemantics
import smallthingz.ui.components.NativeChoiceStyle
import smallthingz.ui.components.NativeFloatingDialog
import smallthingz.ui.components.NativeFloatingDialogContent
import smallthingz.ui.components.NativeLabeledTextField
import smallthingz.ui.components.NativeLabeledTextFieldStyle
import smallthingz.ui.components.NativeMaterialButtonStyle
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeSegmentedChoice
import smallthingz.ui.components.NativeSettingsRow
import smallthingz.ui.components.NativeSettingsRowStyle
import smallthingz.ui.components.NativeSurface
import smallthingz.ui.components.NativeSurfaceStyle
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextField
import smallthingz.ui.components.NativeTextFieldStyle
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.controls.ControlPalette
import smallthingz.ui.dsl.nativeView
import smallthingz.ui.geometry.Size
import smallthingz.ui.input.NativeAndroidInteropRequests
import smallthingz.ui.input.phase.NativeAndroidInteropNode

/** Reader top space follows delivered bar visibility while physical cutouts stay protected. */
internal fun readerSafeInsets(insets: WindowInsetsCompat): Insets {
    val stable = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
    val top = maxOf(insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.displayCutout()).top,
        insets.getInsets(WindowInsetsCompat.Type.systemBars()).top)
    return Insets.of(stable.left, top, stable.right, stable.bottom)
}

internal data class NativeDocumentSheet(val index: Int, val name: String)
internal data class NativeDocumentChromeState(
    val identity: Long, val active: Boolean, val title: String, val loading: Boolean, val hasDocument: Boolean,
    val searching: Boolean, val query: String, val searchCount: String, val searchCanStep: Boolean,
    val searchUnavailable: Boolean, val searchTextFallback: Boolean, val searchRetry: Boolean,
    val canSearch: Boolean, val canShare: Boolean, val canExport: Boolean, val canContents: Boolean,
    val canNotes: Boolean, val notesVisible: Boolean, val textMode: Boolean, val horizontal: Boolean,
    val textAvailable: Boolean, val presentationAvailable: Boolean, val continuous: Boolean,
    val page: Int, val pageCount: Int, val sheets: List<NativeDocumentSheet>, val selectedSheet: Int,
    val working: String?, val palette: NativeReaderPalette, val textSearch: Boolean = false,
    val canEdit: Boolean = false, val searchFailureDetails: String? = null,
    val fontReport: DocumentFontDocumentState? = null,
    val fontUpdate: String? = null,
    val canZoomPage: Boolean = false,
    val texArticle: Boolean = false,
)
internal data class NativeDocumentChromeCallbacks(
    val allowed: (Long) -> Boolean, val home: (Long) -> Unit, val info: (Long) -> Unit,
    val share: (Long) -> Unit, val export: (Long) -> Unit, val cancelWork: (Long) -> Unit,
    val openSearch: (Long) -> Unit, val query: (Long, String) -> Unit, val step: (Long, Int) -> Unit,
    val closeSearch: (Long) -> Unit, val searchFallback: (Long) -> Unit, val contents: (Long) -> Unit,
    val notes: (Long) -> Unit, val appearance: (Long) -> Unit, val pageView: (Long, Boolean) -> Unit,
    val textView: (Long) -> Unit, val jump: (Long, Int) -> Unit, val sheet: (Long, Int) -> Unit,
    val edit: (Long) -> Unit = {},
    val fonts: (Long, String) -> Unit = { _, _ -> },
    val zoomPage: (Long, Boolean) -> Unit = { _, _ -> },
)

internal class ReaderChromeFadeAnimation(
    start: Float, visible: Boolean, private val durationScale: () -> Float,
) : AlphaAnimation(start, start) {
    data class DrawFrame(val timeMillis: Long, val alpha: Float, val running: Boolean)

    /** Fixed-size diagnostic summary. Retarget sampling is not a delivered transformation. */
    internal class Timing(val targetScale: Float, val targetNs: Long) {
        var draws = 0; private set
        var firstTimeMillis = 0L; private set
        var lastTimeMillis = 0L; private set
        var firstNs = 0L; private set
        var lastNs = 0L; private set
        var endpointNs = 0L; private set
        var endpointTimeMillis = 0L; private set
        var firstScale = targetScale; private set
        var lastScale = targetScale; private set
        var minScale = targetScale; private set
        var maxScale = targetScale; private set
        var scaleChanges = 0; private set
        fun draw(timeMillis: Long, monotonicNs: Long, scale: Float, running: Boolean) {
            if (draws == 0) { firstTimeMillis = timeMillis; firstNs = monotonicNs; firstScale = scale }
            if (scale.toBits() != lastScale.toBits()) scaleChanges++
            lastTimeMillis = timeMillis; lastNs = monotonicNs; lastScale = scale
            minScale = minOf(minScale, scale); maxScale = maxOf(maxScale, scale)
            if (!running && endpointNs == 0L) { endpointNs = monotonicNs; endpointTimeMillis = timeMillis }
            draws++
        }
    }
    private val timingOwner = if (BuildConfig.DEBUG && BuildConfig.READER_TIMING)
        ReaderUiObservation.activeFullscreenTransition() else null
    internal var timing: Timing? = null; private set
    private var sampledScale = 0f
    private val fade = ReverbFadeMotion(start).apply {
        val scale = durationScale()
        if (timingOwner != null) timing = Timing(scale, System.nanoTime())
        target(visible, scale)
    }
    private var hasDrawnFrame = false
    private var lastDrawTimeMillis = 0L
    private var lastDrawAlpha = 0f
    private var lastDrawRunning = false
    val lastDraw: DrawFrame?
        get() = if (hasDrawnFrame) DrawFrame(lastDrawTimeMillis, lastDrawAlpha, lastDrawRunning) else null

    private var sampledFrameTime = Long.MIN_VALUE
    internal val running: Boolean get() = fade.running

    // Root projection and Android's eventual child transformation consume the same
    // sample. Sampling for reversal still does not publish a diagnostic draw.
    fun alphaForRetarget(timeMillis: Long): Float {
        if (sampledFrameTime != timeMillis) {
            sampledFrameTime = timeMillis
            val scale = durationScale()
            if (timingOwner != null) sampledScale = scale
            fade.frame(timeMillis * 1_000_000L, scale)
        }
        return fade.alpha
    }

    override fun getTransformation(currentTime: Long, outTransformation: Transformation): Boolean {
        val alpha = alphaForRetarget(currentTime)
        outTransformation.clear()
        outTransformation.alpha = alpha
        lastDrawTimeMillis = currentTime
        lastDrawAlpha = alpha
        lastDrawRunning = fade.running
        hasDrawnFrame = true
        if (timingOwner?.isActive == true) timing?.draw(currentTime, System.nanoTime(), sampledScale, lastDrawRunning)
        return lastDrawRunning
    }
}

/** A null animation records an explicit immediate visibility change. */
internal class ReaderChromeVisibilityTransition(val shown: Boolean, val animation: ReaderChromeFadeAnimation?)

/** Floating chrome; document gestures and viewport stay with the underlying surface. */
internal class NativeDocumentChrome(context: Context, private val callbacks: NativeDocumentChromeCallbacks,
    savedState: Bundle? = null) : FrameLayout(context) {
    private var state: NativeDocumentChromeState? = null
    private var shown = savedState?.getBoolean("readerChromeShown", true) ?: true
    private var dialogName: String? = savedState?.getString("readerChromeDialog")
    private var dialogIdentity = savedState?.getLong("readerChromeDialogIdentity", -1L) ?: -1L
    private var jumpDraft = savedState?.getString("readerChromeJumpDraft")
    private var jumpRevealTraceTaken = false
    private var dialog: ComponentDialog? = null
    private var dialogFocusReturnOwner: Any? = null
    internal var currentDialogContent: ViewGroup? = null
        private set
    private var dialogPalette: ((ControlPalette, NativeReaderPalette) -> Unit)? = null
    private var searchFailureDialogKey: Triple<Long, String, String>? = null
    private var tabSignature: List<NativeDocumentSheet>? = null
    private var tabRevealPending = false
    private var disposed = false
    private var controlStyle: NativeControlStyle? = null
    private var readingArea: View? = null
    private var readingAreaFocusReturn: ((Long) -> Boolean)? = null
    private val visibilityTransitions = mutableMapOf<View, ReaderChromeVisibilityTransition>()
    private data class SearchFocusReturn(val identity: Long, var successor: View?, var closingCallback: Boolean = false)
    private var searchFocusReturn: SearchFocusReturn? = null
    private var accessibilityAction = View.NO_ID
    private val initialPalette = NativeControlStyle(NativeReaderTheme.palette(context, AppTheme.SYSTEM)).palette
    var onOccupiedHeightChanged: (Int, Int) -> Unit = { _, _ -> }
    private var headerHeight = dp(56)
    private var findHeight = dp(56)
    val occupiedHeaderHeight: Int get() = if (state?.searching == true) findHeight else headerHeight
    var occupiedDockHeight: Int = dp(64)
        private set
    private val header = nativeView(context, ::LinearLayout) { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val topSafeSurface = NativeSurface(context, NativeSurfaceStyle(android.graphics.Color.TRANSPARENT, cornerRadiusDp = 0f)).apply {
        isClickable = false; isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = View.GONE
    }
    private val titleRipple = ControlStyle(context, initialPalette).let { style ->
        RippleDrawable(style.rippleColors(), null, style.shape(android.graphics.Color.WHITE))
    }
    private val title = NativeText(context, initialPalette, NativeTextStyle(16f, 24f, 500)).apply {
        isSingleLine = true
        // Keep the single-line layout and let NativeText draw the projected plain title ink.
        if (transformationMethod === SingleLineTransformationMethod.getInstance()) transformationMethod = null
        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        gravity = Gravity.CENTER_VERTICAL
        background = titleRipple
    }
    private val headerSurface = NativeSurface(context,
        NativeSurfaceStyle(android.graphics.Color.TRANSPARENT, cornerRadiusDp = 0f),
        onPaintedSurfaceChanged = { surface ->
            AllDocAppearance.bindSurfaceLabel(title, surface as NativeSurface, controlStyle?.palette ?: initialPalette)
        })
    private val home = iconButton("Home", R.drawable.ic_reader_home) { call { callbacks.home(it) } }
    private val findBar = NativeReaderFindBar(context)
    private val dock = nativeView(context, ::LinearLayout) { orientation = LinearLayout.VERTICAL }
    private var dockMargins = Insets.NONE
    private val workLabel = NativeText(context, initialPalette, NativeTextStyle(12f, 17f))
    private val dockSurface = NativeSurface(context,
        NativeSurfaceStyle(android.graphics.Color.TRANSPARENT, cornerRadiusDp = 16f),
        onPaintedSurfaceChanged = { surface ->
            AllDocAppearance.bindSurfaceLabel(workLabel, surface as NativeSurface, controlStyle?.palette ?: initialPalette)
        })
    // Measured sizes stay stable for document runways; overlay avoidance follows visible bars.
    val visibleOccupiedHeaderHeight: Int get() = when {
        findBar.visibility == View.VISIBLE -> findHeight
        headerSurface.visibility == View.VISIBLE -> headerHeight
        else -> 0
    }
    fun visibleDockBounds(out: android.graphics.Rect): Boolean =
        dockSurface.isShown && dockSurface.getGlobalVisibleRect(out)

    val visibleOccupiedDockHeight: Int get() = if (dockSurface.visibility == View.VISIBLE) occupiedDockHeight else 0
    private val tabRow = nativeView(context, ::LinearLayout) { orientation = LinearLayout.HORIZONTAL }
    private val tabScroll = nativeView(context, ::NativeTabScroll) { isHorizontalScrollBarEnabled = false; addView(tabRow) }
    private val actions = nativeView(context, ::LinearLayout) { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val actionScroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        addView(actions)
    }
    private val dockControls = nativeView(context, ::LinearLayout) { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val jump = textButton("Jump to page") { showJump() }.apply {
        tooltipText = contentDescription
    }
    private val search = iconButton("Find", R.drawable.ic_reader_search) { call { callbacks.openSearch(it) } }
    private val edit = iconButton("Edit Markdown", R.drawable.ic_reader_edit) {
        call { if (state?.let { value -> value.canEdit && value.hasDocument && !value.loading && !value.searching } == true) callbacks.edit(it) }
    }
    private val contents = iconButton("Contents", R.drawable.ic_reader_view_list) { call { callbacks.contents(it) } }
    private val notes = iconButton("Notes", R.drawable.ic_reader_notes) { call { callbacks.notes(it) } }
    private val appearance = iconButton("Reading appearance", R.drawable.ic_reader_palette) { call { callbacks.appearance(it) } }
    private val viewMode = iconButton("Reading view", R.drawable.ic_reader_view_carousel, ::showViewChoices)
    private val share = iconButton("Share", R.drawable.ic_reader_share) { call { callbacks.share(it) } }
    private val export = iconButton("Export", R.drawable.ic_reader_export) { call { callbacks.export(it) } }
    private val workRow = nativeView(context, ::LinearLayout) { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val cancel = textButton("Cancel") { call { callbacks.cancelWork(it) } }
    private val fontStatus = NativeSettingsRow(context, initialPalette, NativeSettingsRowStyle(
        minHeightDp = 48f, horizontalPaddingDp = 4f, verticalPaddingDp = 4f, gapDp = 8f,
        titleTextStyle = NativeTextStyle(13f, 18f, 500), detailTextStyle = NativeTextStyle(12f, 17f))).apply { visibility = View.GONE }
    private val fonts = textButton("Fonts") {
        call { identity -> state?.let(::visibleFontReport)?.let { report -> callbacks.fonts(identity, report.snapshotId) } }
    }.apply { contentDescription = "Document fonts"; visibility = View.GONE }
    private val retainedActions = listOf(home, jump, edit, search, contents, notes, appearance, viewMode, share, export, cancel, fonts)

    init {
        jump.exposeReaderActionState()
        notes.exposeReaderActionState()
        fonts.exposeReaderActionState()
        viewMode.exposeReaderActionState()
        header.minimumHeight = dp(56)
        header.setPadding(dp(4), 0, dp(4), 0)
        dock.setPadding(dp(4), 0, dp(4), 0)
        title.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        title.includeFontPadding = false
        title.setPadding(dp(8), 0, dp(8), 0)
        title.minimumHeight = dp(48)
        title.isFocusable = true
        header.addView(home); header.addView(title, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        header.addView(fonts, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        title.setOnClickListener { if (title.isShown && title.isEnabled) call { callbacks.info(it) } }
        ViewCompat.setAccessibilityDelegate(title, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
                val raw = state?.title
                if (raw != null && title.transformationMethod == null &&
                    !TextUtils.equals(raw, title.text) && ('\n' in raw || '\r' in raw)) {
                    info.text = raw
                }
            }
        })
        dock.addView(tabScroll)
        dock.addView(fontStatus, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        dockControls.addView(actionScroll, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        dockControls.addView(export)
        dock.addView(dockControls, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        tabScroll.onTouchStart = { tabRevealPending = false }
        listOf(jump, edit, search, contents, notes, appearance, viewMode, share).forEach(actions::addView)
        workLabel.minimumHeight = dp(48)
        workLabel.gravity = Gravity.CENTER_VERTICAL
        workRow.addView(workLabel, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)); workRow.addView(cancel); dock.addView(workRow)
        headerSurface.addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        dockSurface.addView(dock, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(topSafeSurface, LayoutParams(LayoutParams.MATCH_PARENT, 0, Gravity.TOP))
        addView(headerSurface, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP))
        addView(findBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP))
        addView(dockSurface, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.LEFT))
        listOf(headerSurface, findBar).forEach { bar ->
            bar.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
                val height = bottom - top
                if (height > 0 && height != (if (bar === findBar) findHeight else headerHeight)) {
                    if (bar === findBar) findHeight = height else headerHeight = height
                    onOccupiedHeightChanged(occupiedHeaderHeight, occupiedDockHeight)
                }
            }
        }
        dockSurface.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val height = bottom - top
            if (height > 0 && (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom)) {
                occupiedDockHeight = height
                onOccupiedHeightChanged(occupiedHeaderHeight, occupiedDockHeight)
            }
        }
        tabScroll.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (tabRevealPending && right > left && (right - left != oldRight - oldLeft))
                post { state?.let(::bind) }
        }
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val safe = readerSafeInsets(insets)
            val bottom = maxOf(safe.bottom, insets.getInsets(WindowInsetsCompat.Type.ime()).bottom)
            val margin = dp(8)
            // Keep the controls inset; the backing is measured after the visible bar.
            (topSafeSurface.layoutParams as LayoutParams).let {
                if (it.height != safe.top) { it.height = safe.top; topSafeSurface.layoutParams = it }
            }
            updateBarMargins(headerSurface, safe.left, safe.top, safe.right, 0)
            updateBarMargins(findBar, safe.left, safe.top, safe.right, bottom)
            val margins = Insets.of(safe.left + margin, 0, safe.right + margin, bottom + margin)
            if (dockMargins != margins) {
                dockMargins = margins
                requestLayout()
            }
            insets
        }
    }

    private fun updateBarMargins(bar: View, left: Int, top: Int, right: Int, bottom: Int) {
        val params = bar.layoutParams as LayoutParams
        // Reapplying identical LayoutParams can schedule another traversal during an inset delivery.
        if (params.leftMargin == left && params.topMargin == top &&
            params.rightMargin == right && params.bottomMargin == bottom) return
        params.setMargins(left, top, right, bottom)
        bar.layoutParams = params
    }

    fun bind(value: NativeDocumentChromeState) {
        if (disposed) return
        val previous = state
        // Revoke the old sheet before either bind-side dismissal can deliver its listener.
        if (!value.active || previous?.identity != value.identity) dialogFocusReturnOwner = null
        val previousShown = shown
        val previousVisibleHeader = visibleOccupiedHeaderHeight
        val previousVisibleDock = visibleOccupiedDockHeight
        searchFailureDialogKey?.let { key ->
            if (!value.active || !value.searching || value.identity != key.first ||
                value.query != key.second || value.searchFailureDetails != key.third) {
                // Failure details are transient; never reopen an old query's reason on resume.
                searchFailureDialogKey = null
                val stale = dialog
                dialog = null; dialogPalette = null; currentDialogContent = null
                stale?.dismiss()
            }
        }
        searchFocusReturn?.let { pending ->
            if (pending.identity != value.identity || rootView.findFocus() !== pending.successor ||
                (value.searching && previous?.searching != true)) cancelSearchFocusReturn()
        }
        if (dialogName != null && dialogIdentity != value.identity) { dialogName = null; jumpDraft = null }
        if (previous != null && previous.identity != value.identity) {
            // A key or pointer still held on retained chrome belonged to the previous document.
            retainedActions.forEach { it.cancelInput() }
            title.cancelPendingInputEvents()
            title.isPressed = false
            tabRow.cancelPendingInputEvents()
            for (index in 0 until tabRow.childCount) tabRow.getChildAt(index).isPressed = false
            val oldDialog = dialog
            dialog = null
            dialogPalette = null
            currentDialogContent = null
            oldDialog?.dismiss()
            findBar.release()
            if (dialogName == null) shown = true
        }
        if (previous?.searching == true && !value.searching) findBar.release()
        state = value
        if (previous != null && previous.searching != value.searching) post {
            if (!disposed) onOccupiedHeightChanged(occupiedHeaderHeight, occupiedDockHeight)
        }
        val usable = value.active && value.hasDocument && !value.loading
        // fling(0) can focus the scroller itself; inactive cleanup must not take another route's focus.
        actionScroll.isEnabled = usable
        tabScroll.isEnabled = usable
        val paletteChanged = previous?.palette != value.palette
        val style = controlStyle?.takeUnless { paletteChanged } ?: NativeControlStyle(value.palette)
        val styleChanged = controlStyle != style
        timeFullscreenStage("AllDoc.chrome.palette") {
            if (styleChanged) {
                controlStyle = style
                AllDocAppearance.bindSurface(topSafeSurface, style.palette, NativeSurfaceStyle(style.surface, cornerRadiusDp = 0f))
                AllDocAppearance.bindSurface(headerSurface, style.palette, NativeSurfaceStyle(style.surface, cornerRadiusDp = 0f))
                AllDocAppearance.bindSurface(dockSurface, style.palette, NativeSurfaceStyle(style.raised, cornerRadiusDp = 16f))
                fontStatus.applyPalette(style.palette)
                title.applyPalette(style.palette)
                workLabel.applyPalette(style.palette)
                titleRipple.setColor(ControlStyle(context, style.palette).rippleColors())
                // Surface callbacks follow painted changes; changed ink also needs an explicit bind.
                AllDocAppearance.bindSurfaceLabel(title, headerSurface, style.palette)
                AllDocAppearance.bindSurfaceLabel(workLabel, dockSurface, style.palette)
            }
            if (paletteChanged) findBar.applyPalette(value.palette)
            dialog?.let { applyDialogPalette(it, value.palette) }
        }
        val workStatusChanged = previous?.working != value.working
        timeFullscreenStage("AllDoc.chrome.actions") {
            if (previous?.title != value.title) {
                title.text = if (title.transformationMethod == null) {
                    SingleLineTransformationMethod.getInstance().getTransformation(value.title, title).toString()
                } else value.title
                title.contentDescription = "${value.title}, File info"
            }
            title.isEnabled = usable
            home.bindReaderAction(style.palette, enabled = value.active)
            val hasSheets = value.sheets.isNotEmpty()
            // Worksheets hide Jump. Keep its input binding and leave the unused caption alone.
            jump.bindReaderAction(style.palette, enabled = usable,
                text = if (hasSheets) jump.label.getText() else "${value.page + 1} / ${value.pageCount}")
            jump.visibility = if (!value.searching && !value.textMode && !hasSheets && value.pageCount > 1) View.VISIBLE else View.GONE
            ViewCompat.setStateDescription(jump, if (jump.visibility == View.VISIBLE)
                context.getString(R.string.reader_page_position, value.page + 1, value.pageCount) else null)
            search.visibility = if (!value.searching && value.canSearch) View.VISIBLE else View.GONE
            edit.visibility = if (!value.searching && value.canEdit) View.VISIBLE else View.GONE
            contents.visibility = if (!value.searching && value.canContents) View.VISIBLE else View.GONE
            notes.visibility = if (value.canNotes && (!value.searching || value.notesVisible)) View.VISIBLE else View.GONE
            listOf(appearance, viewMode, share, export).forEach { it.visibility = if (value.searching) View.GONE else View.VISIBLE }
            notes.isSelected = value.notesVisible
            viewMode.contentDescription = when {
                value.texArticle -> if (value.textMode) "Show TeX preview" else "Show TeX source"
                value.canZoomPage -> "View and zoom"
                else -> "Reading view"
            }
            viewMode.tooltipText = viewMode.contentDescription
            viewMode.isSelected = value.textMode || value.horizontal
            ViewCompat.setStateDescription(viewMode, when {
                value.texArticle -> if (value.textMode) "Source" else "Preview"
                value.textMode -> "Text"
                value.horizontal -> "Present"
                else -> "Normal"
            })
            for (control in listOf(search, contents, notes)) {
                control.bindReaderAction(style.palette, enabled = usable, ink = when {
                    !usable -> style.palette.muted
                    control.isSelected -> style.palette.accent
                    else -> style.palette.content
                })
            }
            for (control in listOf(appearance, viewMode)) {
                control.bindNeutralReaderAction(style.palette, enabled = usable,
                    enabledInk = if (control.isSelected) style.palette.accent else style.palette.content)
            }
            edit.bindReaderAction(style.palette, enabled = usable && value.canEdit)
            share.bindNeutralReaderAction(style.palette, enabled = usable && value.canShare)
            export.bindNeutralReaderAction(style.palette, enabled = usable && value.canExport)
            cancel.bindReaderAction(style.palette, enabled = usable)
            workRow.visibility = if (value.working != null) View.VISIBLE else View.GONE
            if (workStatusChanged) workLabel.text = value.working.orEmpty()
        }
        val fontStatusChanged = timeFullscreenStage("AllDoc.chrome.fonts") {
            val fontReport = visibleFontReport(value)
            val showFontStatus = fontReport != null && value.fontUpdate != null
            val statusChanged = showFontStatus != (fontStatus.visibility == View.VISIBLE) ||
                showFontStatus && previous?.fontUpdate != value.fontUpdate
            fontStatus.visibility = if (showFontStatus) View.VISIBLE else View.GONE
            fontStatus.isEnabled = usable
            fonts.visibility = if (fontReport == null) View.GONE else View.VISIBLE
            fonts.bindReaderAction(style.palette, enabled = usable && fontReport != null)
            if (fontReport != null) {
                val substituted = fontReport.missingFaces.any { it.match == DocumentFontMatch.SUBSTITUTE }
                val unknown = fontReport.missingFaces.any { it.match == DocumentFontMatch.UNKNOWN }
                val summary = when {
                    value.fontUpdate != null -> "Font update"
                    substituted && unknown -> "Font substitutions; some matches unknown"
                    substituted -> "Font substitutions reported"
                    else -> "Font matches unknown"
                }
                val detail = fontReport.compactDetail ?: "Layout font report; details in Fonts"
                val description = listOfNotNull(summary, detail, value.fontUpdate).joinToString(". ")
                fonts.tooltipText = description
                ViewCompat.setStateDescription(fonts, description)
                if (value.fontUpdate != null) fontStatus.bind("Font update", value.fontUpdate)
            } else {
                fonts.tooltipText = null
                ViewCompat.setStateDescription(fonts, null)
            }
            statusChanged
        }
        timeFullscreenStage("AllDoc.chrome.tabs") {
            // A single sheet has no tab strip. Keep real tab owners retained while Find hides them.
            val tabs = if (value.sheets.size > 1) value.sheets else emptyList()
            if (tabSignature != tabs) {
                tabSignature = tabs
                bindTabs(tabs, value.selectedSheet, style.palette)
            } else if (previous?.selectedSheet != value.selectedSheet) {
                tabRevealPending = true
                for (index in 0 until tabRow.childCount) {
                    val tab = tabRow.getChildAt(index)
                    tab.isSelected = tabs[index].index == value.selectedSheet
                    ViewCompat.setStateDescription(tab, if (tab.isSelected) "Selected" else "Not selected")
                }
            }
            if (value.active && shown && !value.searching && tabRevealPending) {
                val selectedTab = (0 until tabRow.childCount).map(tabRow::getChildAt).firstOrNull { it.isSelected }
                if (selectedTab != null) selectedTab.post {
                    if (tabRevealPending && state?.identity == value.identity && state?.active == true && shown &&
                        state?.searching == false && tabScroll.width > 0 && selectedTab.isSelected) {
                        val start = tabScroll.scrollX
                        val end = start + tabScroll.width
                        if (selectedTab.left < start) tabScroll.smoothScrollTo(selectedTab.left, 0)
                        else if (selectedTab.right > end) tabScroll.smoothScrollTo(selectedTab.right - tabScroll.width, 0)
                        tabRevealPending = false
                    }
                } else tabRevealPending = false
            }
            for (index in 0 until tabRow.childCount) (tabRow.getChildAt(index) as NativeChip).apply {
                bindChecked(tabs[index].index == value.selectedSheet, usable)
                if (styleChanged) applyPalette(style.palette)
            }
            tabScroll.visibility = if (!value.searching && tabs.isNotEmpty()) View.VISIBLE else View.GONE
        }
        val id = value.identity
        timeFullscreenStage("AllDoc.chrome.find") {
            // A hidden Find bar keeps its palette current and has no result or input work to bind.
            if (value.searching || previous == null || previous.searching || previous.identity != id) {
                findBar.setSearchLabel(if (value.textSearch) "Find in text" else "Find in document")
                findBar.bind(value.query, value.searchCount, value.searchCanStep, value.searchUnavailable,
                    value.searchTextFallback, value.searchRetry, usable && value.searching,
                    { searchPermitted(id, value.query, value.textSearch) },
                    { if (searchPermitted(id, value.query, value.textSearch)) callbacks.query(id, it) },
                    { if (searchPermitted(id, value.query, value.textSearch)) callbacks.step(id, it) },
                    { if (searchPermitted(id, value.query, value.textSearch)) closeSearchFromInput(id) },
                    { if (searchPermitted(id, value.query, value.textSearch)) callbacks.searchFallback(id) },
                    failureDetails = value.searchFailureDetails,
                    onDetails = { opener -> if (searchPermitted(id, value.query, value.textSearch)) showSearchFailure(opener) })
            }
            findBar.visibility = if (value.searching) View.VISIBLE else View.GONE
        }
        timeFullscreenStage("AllDoc.chrome.visibility") {
            val animateChrome = previous != null && previous.identity == value.identity && previous.active && value.active &&
                !previous.searching && !value.searching && isLaidOut && isAttachedToWindow && ValueAnimator.areAnimatorsEnabled()
            setChromeVisibility(headerSurface, shown && !value.searching, animateChrome)
            setChromeVisibility(topSafeSurface, shown || value.searching, animateChrome)
            setChromeVisibility(dockSurface, shown && (!value.searching || value.notesVisible), animateChrome)
        }
        if (value.horizontal && !value.searching && dockSurface.visibility == View.GONE &&
            (workStatusChanged || fontStatusChanged)) {
            // The GONE dock can still have a layout request and stop a descendant's next request.
            // Present needs a new measurement even while the dock stays hidden.
            requestLayout()
        }
        // Native fling(0) may synchronously move focus while stopping the inactive dock.
        // Complete this owned cleanup before recording the successor, just like re-enabling
        // controls. Callback-selected focus below still wins over this pending return.
        if (!value.active) {
            listOf(actionScroll, tabScroll).forEach { scroll ->
                val x = scroll.scrollX
                scroll.fling(0)
                scroll.scrollTo(x, scroll.scrollY)
            }
        }
        if (!value.searching) searchFocusReturn?.successor = rootView.findFocus()
        if (previousVisibleHeader != visibleOccupiedHeaderHeight || previousVisibleDock != visibleOccupiedDockHeight)
            timeFullscreenStage("AllDoc.chrome.occupied") { onOccupiedHeightChanged(occupiedHeaderHeight, occupiedDockHeight) }
        appearance.tooltipText = if (shown && !value.searching && usable) "Reading appearance" else null
        if (!value.active) {
            val covered = dialog
            dialog = null
            dialogPalette = null
            currentDialogContent = null
            covered?.dismiss()
            findBar.hideKeyboard()
        }
        else if (dialog == null && dialogName != null) post { if (state?.identity == id && state?.active == true && dialog == null) reopenDialog() }
        if (previousShown != shown || previous?.searching != value.searching) updateAccessibilityAction()
        finishSearchFocusReturn(value)
    }
    internal fun lastVisibilityTransition(bar: View): ReaderChromeVisibilityTransition? = visibilityTransitions[bar]

    internal data class WorksheetUpperFrame(val exposure: Float, val running: Boolean, val coveredBottom: Int)

    /** The reader root samples with the same drawingTime used for these children. */
    internal fun worksheetUpperFrame(timeMillis: Long): WorksheetUpperFrame {
        if (disposed || state?.active != true) return WorksheetUpperFrame(0f, false, 0)
        if (state?.searching == true) return WorksheetUpperFrame(0f, false, maxOf(findBar.bottom, topSafeSurface.bottom))
        val headerFade = headerSurface.animation as? ReaderChromeFadeAnimation
        val backingFade = topSafeSurface.animation as? ReaderChromeFadeAnimation
        val headerAlpha = headerFade?.alphaForRetarget(timeMillis) ?: if (headerSurface.isShown) 1f else 0f
        val backingAlpha = backingFade?.alphaForRetarget(timeMillis) ?: if (topSafeSurface.isShown) 1f else 0f
        val obstruction = maxOf(if (headerAlpha > 0f) headerSurface.bottom else 0,
            if (backingAlpha > 0f) topSafeSurface.bottom else 0)
        return WorksheetUpperFrame((1f - headerAlpha).coerceIn(0f, 1f),
            headerFade?.running == true || backingFade?.running == true, obstruction)
    }

    // Legacy View animations let a GONE child finish drawing while its layout runway
    // and accessibility descendants are retired immediately.
    private fun setChromeVisibility(bar: View, visible: Boolean, animate: Boolean) {
        val target = if (visible) View.VISIBLE else View.GONE
        if (!animate) bar.clearAnimation()
        if (bar.visibility == target) return
        val animation = if (animate) {
            val currentTime = AnimationUtils.currentAnimationTimeMillis()
            val start = when (val previous = bar.animation) {
                is ReaderChromeFadeAnimation -> previous.alphaForRetarget(currentTime)
                null -> if (visible) 0f else 1f
                else -> Transformation().also { previous.getTransformation(currentTime, it) }.alpha
            }
            // Keep Android's disappearing-child draw path. Reverb owns the alpha,
            // easing, and completion time; the transformation never changes layout.
            ReaderChromeFadeAnimation(start, visible) { readCachedAnimatorDurationScale(context) }
                .also(bar::startAnimation)
        } else null
        visibilityTransitions[bar] = ReaderChromeVisibilityTransition(visible, animation)
        bar.visibility = target
    }

    override fun drawChild(canvas: Canvas, child: View, drawingTime: Long): Boolean {
        if (child !== topSafeSurface) return super.drawChild(canvas, child, drawingTime)
        // The backing paints the status strip and side gutters. The bar paints its own fill.
        // A disappearing bar still draws at its laid-out bounds after it becomes GONE.
        val bar = when {
            findBar.visibility == View.VISIBLE || findBar.animation != null -> findBar
            headerSurface.visibility == View.VISIBLE || headerSurface.animation != null -> headerSurface
            else -> return super.drawChild(canvas, child, drawingTime)
        }
        val save = canvas.save()
        try {
            canvas.clipOutRect(bar.left.toFloat(), bar.top.toFloat(), bar.right.toFloat(), bar.bottom.toFloat())
            return super.drawChild(canvas, child, drawingTime)
        } finally {
            canvas.restoreToCount(save)
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        // Android admits disappearing children with a draw animation as pointer targets.
        if (event.actionMasked == MotionEvent.ACTION_DOWN && !shown && state?.searching != true) return false
        return super.dispatchTouchEvent(event)
    }

    private fun bindVisibilityChange() {
        state?.let { current ->
            if (BuildConfig.DEBUG && BuildConfig.READER_TIMING && ReaderUiObservation.activeFullscreenTransition() != null)
                traceReaderUi("AllDoc.chrome.visibilityBind") { bind(current) }
            else bind(current)
        }
        updateAccessibilityAction()
    }

    fun toggleFromDocumentTap(identity: Long) {
        if (!permitted(identity) || state?.searching == true || dialog != null) return
        shown = !shown
        bindVisibilityChange()
    }
    private fun visibleFontReport(value: NativeDocumentChromeState): DocumentFontDocumentState? =
        value.fontReport?.takeIf { report -> value.hasDocument && !value.loading && !value.searching &&
            (value.fontUpdate != null || report.status == DocumentFontReportStatus.AVAILABLE &&
                report.missingFaces.any { it.match != DocumentFontMatch.EXACT }) }

    internal fun captureFontsFocusReturn(): (() -> Unit)? {
        val current = state ?: return null
        val report = visibleFontReport(current) ?: return null
        if (disposed || !isAttachedToWindow || !fonts.isAttachedToWindow) return null
        val token = fonts.windowToken ?: return null
        val root = rootView
        return {
            if (shown && permitted(current.identity) && rootView === root && fonts.windowToken == token &&
                fonts.isAttachedToWindow && fonts.isShown && fonts.isEnabled && hasWindowFocus() && !isInTouchMode &&
                state?.let(::visibleFontReport)?.snapshotId == report.snapshotId) fonts.requestFocus()
        }
    }
    fun revealForTap(identity: Long): Boolean {
        if (!permitted(identity) || state?.searching == true || dialog != null || shown) return false
        shown = true
        bindVisibilityChange()
        return true
    }
    fun restoreAfterDoubleTap(identity: Long) {
        if (!permitted(identity) || state?.searching == true || dialog != null || !shown) return
        shown = false
        bindVisibilityChange()
    }
    fun revealForKeyboard(identity: Long, reverse: Boolean): Boolean {
        if (!permitted(identity) || state?.searching == true || dialog != null || shown) return false
        shown = true
        bindVisibilityChange()
        val target = if (reverse) listOf(export, share, viewMode, appearance, notes, contents, search, edit, jump, home)
            .firstOrNull { it.visibility == View.VISIBLE && it.isEnabled } else home
        target?.requestFocus()
        return true
    }
    fun hideForKeyboard(identity: Long, returnReadingFocus: () -> Boolean): Boolean {
        fun permittedHide() = permitted(identity) && shown && state?.searching != true && dialog == null
        if (!permittedHide() || !returnReadingFocus() || !permittedHide()) return false
        shown = false
        bindVisibilityChange()
        return true
    }
    fun setReadingArea(view: View, returnFocusFromChrome: ((Long) -> Boolean)? = null) {
        readingArea?.let { if (accessibilityAction != View.NO_ID) ViewCompat.removeAccessibilityAction(it, accessibilityAction) }
        readingArea = view
        readingAreaFocusReturn = returnFocusFromChrome
        accessibilityAction = View.NO_ID
        updateAccessibilityAction()
    }
    fun retireReadingSurface(identity: Long, retiring: View, retained: View,
        ownerCurrent: () -> Boolean, remove: () -> Unit) {
        val pending = searchFocusReturn
        if (pending == null) { remove(); return }
        val successor = pending.successor
        val closingCallback = pending.closingCallback
        val parent = retiring.parent
        val root = rootView
        fun currentOwner(): Boolean = searchFocusReturn === pending && pending.successor === successor &&
            pending.closingCallback == closingCallback && pending.identity == identity && !disposed && shown &&
            rootView === root && isAttachedToWindow && isShown && hasWindowFocus() && !isInTouchMode &&
            state?.let { it.identity == identity && it.hasDocument && !it.loading && it.canSearch &&
                (!it.active && !it.searching || closingCallback && it.active && it.searching) } == true &&
            readingArea === retained && retained.isAttachedToWindow && retained.isShown && retained.hasWindowFocus() &&
            parent != null && retained.parent === parent && retained.rootView === root && ownerCurrent()
        var ancestor = successor
        while (ancestor != null && ancestor !== retiring) ancestor = ancestor.parent as? View
        val retiringOwnsFocus = successor != null && ancestor === retiring
        if (!currentOwner() || retiring === retained || !retiring.isAttachedToWindow || root.findFocus() !== successor) {
            cancelSearchFocusReturn(); remove(); return
        }
        val observer = root.viewTreeObserver
        if (!observer.isAlive) { cancelSearchFocusReturn(); remove(); return }
        fun expected(view: View?): Boolean = view == null || view === successor || retiringOwnsFocus && view === retained
        val listener = ViewTreeObserver.OnGlobalFocusChangeListener { old, next ->
            if (searchFocusReturn === pending && (!expected(old) || !expected(next))) cancelSearchFocusReturn()
        }
        // Detach callbacks can choose newer focus before native removal assigns its fallback.
        // Watch only this synchronous owned mutation; never restore a canceled return token.
        observer.addOnGlobalFocusChangeListener(listener)
        try { remove() } finally { if (observer.isAlive) observer.removeOnGlobalFocusChangeListener(listener) }
        if (searchFocusReturn !== pending) return
        val focused = root.findFocus()
        if (!currentOwner() || retiring.parent != null || retiring.isAttachedToWindow) cancelSearchFocusReturn()
        else if (retiringOwnsFocus && focused === retained) pending.successor = retained
        else if (retiringOwnsFocus || focused !== successor) cancelSearchFocusReturn()
    }
    fun requestSearchFocus(): Boolean {
        cancelSearchFocusReturn()
        return findBar.requestSearchFocus()
    }
    fun hideKeyboardForTextSelection(identity: Long) {
        if (permitted(identity) && state?.textSearch == true && dialog == null && findBar.hasFocus()) findBar.hideKeyboard()
    }
    fun cancelSearchFocusReturn() { searchFocusReturn = null }
    private fun closeSearchFromInput(identity: Long) {
        val returnKeyboardFocus = shown && !isInTouchMode && findBar.hasFocus()
        findBar.release()
        val pending = if (returnKeyboardFocus) SearchFocusReturn(identity, rootView.findFocus(), closingCallback = true) else null
        searchFocusReturn = pending
        try { callbacks.closeSearch(identity) } finally { pending?.closingCallback = false }
        if (state?.searching != false) cancelSearchFocusReturn()
    }
    private fun finishSearchFocusReturn(value: NativeDocumentChromeState) {
        val pending = searchFocusReturn ?: return
        if (value.searching) return
        if (disposed || pending.identity != value.identity || !shown || !value.hasDocument || value.loading ||
            !value.canSearch || !hasWindowFocus() || isInTouchMode || !search.isAttachedToWindow || !search.isShown ||
            rootView.findFocus() !== pending.successor) {
            cancelSearchFocusReturn()
            return
        }
        // Closing text Find may restore the styled surface before its transition admits input.
        // Keep only the framework's immediate successor; any newer focus choice wins.
        if (!value.active) return
        cancelSearchFocusReturn()
        if (permitted(value.identity) && search.isEnabled && search.isFocusable && search.width > 0 && search.height > 0)
            search.requestFocus()
    }
    internal val currentDialog: ComponentDialog? get() = dialog
    fun hasOpenDialog(): Boolean = dialog != null
    fun handleBack(): Boolean {
        if (dialog != null) { dialog?.dismiss(); return true }
        val current = state ?: return false
        if (current.searching && permitted(current.identity)) {
            closeSearchFromInput(current.identity)
            return true
        }
        return false
    }
    fun restoreState(saved: Bundle) {
        shown = saved.getBoolean("readerChromeShown", true)
        dialogName = saved.getString("readerChromeDialog")
        dialogIdentity = saved.getLong("readerChromeDialogIdentity", -1L)
        jumpDraft = saved.getString("readerChromeJumpDraft")
        state?.takeIf { dialogName == null || it.identity == dialogIdentity }?.let(::bind)
        updateAccessibilityAction()
    }
    fun saveState(out: Bundle) {
        out.putBoolean("readerChromeShown", shown); out.putString("readerChromeDialog", dialogName)
        out.putLong("readerChromeDialogIdentity", dialogIdentity); out.putString("readerChromeJumpDraft", jumpDraft)
    }
    fun dispose() {
        headerSurface.clearAnimation()
        dockSurface.clearAnimation()
        topSafeSurface.clearAnimation()
        visibilityTransitions.clear()
        cancelSearchFocusReturn()
        dialogFocusReturnOwner = null
        disposed = true; searchFailureDialogKey = null; dialogName = null; dialog?.dismiss(); dialog = null
        dialogPalette = null; currentDialogContent = null; findBar.release(); state = null
        retainedActions.forEach { it.close() }
        for (index in 0 until tabRow.childCount) (tabRow.getChildAt(index) as NativeChip).close()
        appearance.tooltipText = null
        tabScroll.onTouchStart = {}
        readingArea?.let { if (accessibilityAction != View.NO_ID) ViewCompat.removeAccessibilityAction(it, accessibilityAction) }
        readingArea = null; readingAreaFocusReturn = null; accessibilityAction = View.NO_ID
    }
    private fun updateAccessibilityAction() {
        val area = readingArea ?: return
        if (accessibilityAction != View.NO_ID) ViewCompat.removeAccessibilityAction(area, accessibilityAction)
        accessibilityAction = View.NO_ID
        if (state?.searching == true) return
        accessibilityAction = ViewCompat.addAccessibilityAction(area, if (shown) "Hide reading controls" else "Show reading controls") { _, _ ->
            val id = state?.identity ?: return@addAccessibilityAction false
            if (readingArea !== area || !permitted(id) || state?.searching == true || dialog != null)
                return@addAccessibilityAction false
            val returnFocus = readingAreaFocusReturn
            if (shown && hasFocus() && !isInTouchMode && returnFocus != null) {
                // Move keyboard focus before hiding its chrome ancestor. Pages treats this
                // owned handoff as reading focus and cancels its automatic keyboard reveal.
                fun ownsSurface() = readingArea === area && readingAreaFocusReturn === returnFocus
                if (hideForKeyboard(id) { ownsSurface() && returnFocus(id) && ownsSurface() })
                    return@addAccessibilityAction true
                if (!ownsSurface() || !permitted(id) || state?.searching == true || dialog != null)
                    return@addAccessibilityAction false
                if (!shown) return@addAccessibilityAction true
            }
            toggleFromDocumentTap(id)
            true
        }
    }
    private fun permitted(identity: Long): Boolean = !disposed && state?.let { it.identity == identity && it.active } == true && callbacks.allowed(identity)
    private fun searchPermitted(identity: Long, query: String, textSearch: Boolean): Boolean =
        permitted(identity) && state?.let { it.searching && it.query == query && it.textSearch == textSearch } == true
    private inline fun call(action: (Long) -> Unit) { state?.identity?.let { if (shown && permitted(it)) action(it) } }
    private fun bindTabs(sheets: List<NativeDocumentSheet>, selectedSheet: Int, palette: ControlPalette) {
        for (index in 0 until tabRow.childCount) (tabRow.getChildAt(index) as NativeChip).close()
        tabRow.removeAllViews()
        tabRevealPending = true
        sheets.forEach { sheet ->
            val tab = NativeChip(context, palette,
                NativeChoiceStyle(radiusDp = 12f, outlined = false, textStyle = NativeTextStyle(14f, 20f, 600)),
                NativeChoiceSemantics.TAB)
            tab.text = sheet.name
            tab.contentDescription = sheet.name
            tab.maxWidth = dp(240)
            tab.setSingleLine()
            tab.ellipsize = android.text.TextUtils.TruncateAt.END
            tab.bindChecked(sheet.index == selectedSheet)
            tab.onActivationRequest = {
                val owner = state?.identity
                if (owner == null || !shown || !tab.isShown || !permitted(owner)) false else {
                    if (state?.selectedSheet != sheet.index) callbacks.sheet(owner, sheet.index)
                    true
                }
            }
            ViewCompat.setStateDescription(tab, if (tab.isSelected) "Selected" else "Not selected")
            ViewCompat.setAccessibilityDelegate(tab, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = "android.app.ActionBar\$Tab"
                    info.isSelected = host.isSelected
                }
            })
            tabRow.addView(tab)
        }
    }
    private interface JumpRevealObservation {
        fun cancel()
        fun begin(error: String)
        fun observe(phase: String, guardPassed: Boolean? = null, fullFit: Boolean? = null,
                    requestResult: Boolean? = null)
        fun afterReveal()
    }

    private fun jumpFieldStyle(colors: NativeReaderPalette) = NativeLabeledTextFieldStyle(
        errorColor = colors.error, containerColor = colors.raised, minimumWidthDp = 0f,
        editorStyle = NativeTextFieldStyle(radiusDp = 4f, minHeightDp = 56f, textStyle = NativeTextStyle(16f, 24f)),
    )
    private fun showSearchFailure(opener: View) {
        val current = state ?: return
        val details = current.searchFailureDetails ?: return
        if (dialog != null || !searchPermitted(current.identity, current.query, current.textSearch)) return
        val palette = NativeControlStyle(current.palette).palette
        val message = AllDocSelectableLabels.create(context, palette, details,
            NativeTextStyle(14f, 20f, fontFamily = "monospace"))
        val heading = dialogHeading("Search unavailable", palette)
        lateinit var next: NativeFloatingDialog
        val close = textButton("Close details") { if (dialog === next && next.isShowing) next.dismiss() }
        val actions = NativeChoiceFlow(context).apply { addView(close) }
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(heading, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(message, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(actions, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            })
        }
        val scroll = NativeScrollIndicatorScrollView(context).apply { addView(body) }
        val panel = floatingPanel(current.palette, scroll)
        next = NativeFloatingDialog(opener, resources.displayMetrics.density, { next.dismiss() }) { themed, _, _ ->
            floatingContent(themed, "Search unavailable", panel, message, close::close)
        }
        dialogName = null; jumpDraft = null; dialogIdentity = current.identity
        searchFailureDialogKey = Triple(current.identity, current.query, details)
        dialog = next
        currentDialogContent = panel
        dialogPalette = { value, colors ->
            scroll.bindIndicator(value, ReverbDesign.appearance.scrollIndicator)
            AllDocAppearance.bindModalSurface(panel, colors.colorScheme, floatingStyle(colors), ReverbDesign.appearance); heading.applyPalette(value)
            scroll.bindIndicatorUnderlay(panel.paintedTextSurface)
            message.applyPalette(value); close.bindReaderAction(value)
        }
        attachDialog(next, opener)
        findBar.hideKeyboard()
        showFloating(next)
        applyDialogPalette(next, current.palette)
    }
    private fun showJump() {
        val current = state ?: return
        if (!permitted(current.identity) || current.pageCount < 2) return
        val palette = NativeControlStyle(current.palette).palette
        val fieldStyle = jumpFieldStyle(current.palette)
        val input = NativeTextField(context, palette, fieldStyle.editorStyle).apply {
            AllDocEditableFields.enable(this)
            // Keep pasted text intact for validation while still offering a numeric keyboard.
            inputType = InputType.TYPE_CLASS_TEXT
            setRawInputType(InputType.TYPE_CLASS_NUMBER)
            imeOptions = EditorInfo.IME_ACTION_GO; setSingleLine()
            setText(jumpDraft ?: (current.page + 1).toString()); selectAll(); contentDescription = "Page number"
        }
        val field = NativeLabeledTextField(context, palette, "", fieldStyle, input)
            .also { AllDocFieldOutlines.enable(it) }
        val heading = dialogHeading("Jump to page", palette)
        val scroller = NativeScrollIndicatorScrollView(context).apply {
            clipToPadding = true
            clipChildren = true
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(heading, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                addView(field, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            })
        }
        val contentRightPadding = scroller.paddingRight
        fun bindJumpIndicator(value: ControlPalette) {
            val style = ReverbDesign.appearance.scrollIndicator
            scroller.setPadding(scroller.paddingLeft, scroller.paddingTop,
                maxOf(contentRightPadding, style.contentGutterPx(resources.displayMetrics.density)), scroller.paddingBottom)
            scroller.bindIndicator(value, style)
        }
        bindJumpIndicator(palette)
        val buttons = NativeChoiceFlow(context, dialogActionPair = true)
        val panel = floatingPanel(current.palette, scroller, buttons)
        lateinit var next: NativeFloatingDialog
        // Default-off: one invalid Jump transaction per Chrome; no document, draft or error text.
        val revealObservation: JumpRevealObservation? = if (BuildConfig.LIBRARY_OBSERVATION) try { object :
            JumpRevealObservation, ViewTreeObserver.OnPreDrawListener, View.OnAttachStateChangeListener {
            private var active = false
            private var expectedError: String? = null
            private var observer: ViewTreeObserver? = null
            override fun cancel() {
                active = false
                expectedError = null
                val captured = observer
                observer = null
                try {
                    if (captured?.isAlive == true) captured.removeOnPreDrawListener(this)
                    else if (captured != null) panel.viewTreeObserver.let {
                        if (it.isAlive) it.removeOnPreDrawListener(this)
                    }
                } catch (_: Exception) { } catch (_: OutOfMemoryError) { }
                try { field.removeOnAttachStateChangeListener(this) }
                catch (_: Exception) { } catch (_: OutOfMemoryError) { }
            }
            override fun begin(error: String) {
                cancel()
                if (jumpRevealTraceTaken) return
                jumpRevealTraceTaken = true
                active = true
                expectedError = error
                try {
                    field.addOnAttachStateChangeListener(this)
                    observe("REQUEST") // Immediately after setError; geometry may still be stale.
                } catch (_: Exception) { cancel() } catch (_: OutOfMemoryError) { cancel() }
            }
            override fun observe(phase: String, guardPassed: Boolean?, fullFit: Boolean?,
                                 requestResult: Boolean?) {
                if (!active) return
                try {
                    fun geometry(view: View): String {
                        val screen = IntArray(2)
                        view.getLocationOnScreen(screen)
                        val visible = android.graphics.Rect()
                        val hasVisible = view.getGlobalVisibleRect(visible)
                        return "local=${view.left},${view.top},${view.right},${view.bottom} " +
                            "measured=${view.measuredWidth},${view.measuredHeight} " +
                            "screen=${screen[0]},${screen[1]},${view.width},${view.height} " +
                            "globalVisible=$hasVisible:${visible.toShortString()} " +
                            "padding=${view.paddingLeft},${view.paddingTop},${view.paddingRight},${view.paddingBottom} " +
                            "layoutRequested=${view.isLayoutRequested} scroll=${view.scrollX},${view.scrollY}"
                    }
                    val window = android.graphics.Rect()
                    panel.getWindowVisibleDisplayFrame(window)
                    Log.i("AllDocLibraryObserve", "phase=JUMP_$phase owner=JUMP guardPassed=$guardPassed " +
                        "fullFit=$fullFit requestResult=$requestResult sameDialog=${dialog === next} " +
                        "showing=${next.isShowing} currentOwner=${state?.identity == current.identity} " +
                        "active=${state?.active} disposed=$disposed attached=${field.isAttachedToWindow} " +
                        "shown=${field.isShown} supportVisible=${field.supportingView.visibility == View.VISIBLE} " +
                        "sameError=${expectedError != null && field.supportingView.text.toString() == expectedError} " +
                        "editorFocused=${input.isFocused} windowFocus=${panel.hasWindowFocus()} " +
                        "rootLayoutRequested=${panel.isLayoutRequested} windowVisible=${window.toShortString()} " +
                        "field=[${geometry(field)}] support=[${geometry(field.supportingView)}] " +
                        "scroller=[${geometry(scroller)}]")
                } catch (_: Exception) { cancel() } catch (_: OutOfMemoryError) { cancel() }
            }
            override fun afterReveal() {
                if (!active) return
                try {
                    val captured = panel.viewTreeObserver
                    if (!captured.isAlive) { cancel(); return }
                    observer = captured
                    captured.addOnPreDrawListener(this)
                } catch (_: Exception) { cancel() } catch (_: OutOfMemoryError) { cancel() }
            }
            override fun onPreDraw(): Boolean {
                try {
                    if (active && dialog === next && next.isShowing && permitted(current.identity) &&
                        field.isAttachedToWindow && field.isShown && expectedError != null &&
                        field.supportingView.text.toString() == expectedError) {
                        // This precedes any later native window pan; it is not a presented-frame claim.
                        observe("PREDRAW_POSE")
                    }
                } catch (_: Exception) { } catch (_: OutOfMemoryError) { }
                finally { cancel() }
                return true
            }
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) { cancel() }
        } } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null } else null
        val errorReveal = object : View.OnLayoutChangeListener, View.OnAttachStateChangeListener {
            private var pendingError: String? = null
            fun cancel() {
                pendingError = null
                panel.removeOnLayoutChangeListener(this)
                field.removeOnAttachStateChangeListener(this)
            }
            private fun reveal() {
                val error = pendingError
                cancel()
                if (error == null || dialog !== next || !next.isShowing || !permitted(current.identity) ||
                    !field.isAttachedToWindow || !field.isShown || field.supportingView.visibility != View.VISIBLE ||
                    field.supportingView.text.toString() != error) {
                    revealObservation?.observe("CALLBACK", guardPassed = false)
                    revealObservation?.cancel()
                    return
                }
                // Keep the caret's existing pose when both editor and feedback cannot fit together.
                val fullFit = field.height <= scroller.height - scroller.paddingTop - scroller.paddingBottom
                revealObservation?.observe("CALLBACK", guardPassed = true, fullFit = fullFit)
                if (fullFit) {
                    // Share the native scroll animation so a resize's older editor-only target
                    // cannot overwrite this whole-field reveal during the next draw.
                    val requestResult = field.requestRectangleOnScreen(android.graphics.Rect(0, 0, field.width, field.height), false)
                    revealObservation?.observe("REQUEST_RETURN", guardPassed = true, fullFit = true, requestResult = requestResult)
                }
                revealObservation?.afterReveal()
            }
            fun request(error: String) {
                cancel()
                pendingError = error
                if (panel.isLaidOut && !panel.isLayoutRequested && !field.isLayoutRequested) reveal()
                else {
                    // Observe the containing layout after its retained scroller has laid out the field.
                    panel.addOnLayoutChangeListener(this)
                    field.addOnAttachStateChangeListener(this)
                }
            }
            override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int,
                oldL: Int, oldT: Int, oldR: Int, oldB: Int) { reveal() }
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) { cancel() }
        }
        jumpDraft = input.text.toString()
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (dialog === next && next.isShowing && permitted(current.identity)) {
                    jumpDraft = s?.toString()
                    errorReveal.cancel()
                    revealObservation?.cancel()
                    field.setError(null)
                }
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        dialogName = "jump"; dialogIdentity = current.identity
        fun submit() {
            if (dialog !== next || !next.isShowing || !permitted(current.identity)) return
            val live = state ?: return
            if (!live.hasDocument || live.loading || live.pageCount < 1) return
            val page = input.text.toString().toIntOrNull()
            if (page == null || page !in 1..live.pageCount) {
                val error = "Enter a page from 1 to ${live.pageCount}"
                field.setError(error)
                revealObservation?.begin(error)
                errorReveal.request(error)
                return
            }
            errorReveal.cancel()
            revealObservation?.cancel()
            finishDialogAction(next) { callbacks.jump(current.identity, page - 1) }
        }
        val dismiss = textButton("Cancel") { if (dialog === next && next.isShowing) {
            errorReveal.cancel(); revealObservation?.cancel(); next.dismiss()
        } }
        val go = textButton("Go", ::submit)
        buttons.addView(dismiss); buttons.addView(go)
        next = NativeFloatingDialog(jump, resources.displayMetrics.density, { next.dismiss() }) { themed, _, _ ->
            floatingContent(themed, "Jump to page", panel, input) {
                errorReveal.cancel(); revealObservation?.cancel(); dismiss.close(); go.close()
            }
        }
        input.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_GO) { submit(); true } else false
        }
        dialog = next
        currentDialogContent = panel
        dialogPalette = { value, colors ->
            bindJumpIndicator(value)
            AllDocAppearance.bindModalSurface(panel, colors.colorScheme, floatingStyle(colors), ReverbDesign.appearance)
            scroller.bindIndicatorUnderlay(panel.paintedTextSurface)
            heading.applyPalette(value); field.applyPalette(value); field.applyStyle(jumpFieldStyle(colors))
            dismiss.bindReaderAction(value); go.bindReaderAction(value)
        }
        attachDialog(next, jump)
        showFloating(next)
        applyDialogPalette(next, current.palette)
    }
    private fun showViewChoices() {
        val current = state ?: return
        if (!permitted(current.identity)) return
        if (current.continuous) {
            if (current.textMode) callbacks.pageView(current.identity, false)
            else if (current.textAvailable) callbacks.textView(current.identity)
            return
        }
        val choices = mutableListOf("Normal" to 0)
        if (current.presentationAvailable) choices += "Present" to 1
        if (current.textAvailable) choices += "Text" to 2
        if (choices.size == 1 && !current.canZoomPage) { callbacks.pageView(current.identity, !current.horizontal); return }
        val selected = if (current.textMode) 2 else if (current.horizontal) 1 else 0
        dialogName = "view"; dialogIdentity = current.identity
        val palette = NativeControlStyle(current.palette).palette
        val flow = object : NativeSegmentedChoice(context, palette, NativeChoiceStyle(
            radiusDp = 12f, horizontalPaddingDp = 4f, verticalPaddingDp = 16f,
            outlined = false, iconSizeDp = 24f, iconGapDp = 8f, iconAbove = true,
        ), gapDp = 8f, activateOnFocusNavigation = false) {
            override val fillWrappedCells: Boolean get() = true
        }
        AllDocAppearance.enableIconGrain(flow)
        flow.bind(choices.map { (label, choice) ->
            NativeChoice(choice.toString(), label, context.getDrawable(when (choice) {
                0 -> R.drawable.ic_reader_view_day
                1 -> R.drawable.ic_reader_view_carousel
                else -> R.drawable.ic_reader_notes
            }), contentDescription = "$label view")
        }, selected.toString())
        choices.forEach { (_, choice) -> flow.choiceView(choice.toString())?.apply {
            minWidth = dp(72); minimumWidth = dp(72); setSingleLine()
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, 600, false)
            setLineHeight(android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                20f, resources.displayMetrics).toInt())
        } }
        val title = if (current.canZoomPage) "View and zoom" else "Reading view"
        lateinit var next: NativeActionSheet
        val close = readerSheetClose(context, palette)
        next = NativeActionSheet.create(viewMode, readerSheetStyle(context, current.palette), title,
            { next.dismiss() }, close)
        flow.onSelectionRequest = selection@{ id ->
            if (dialog !== next || !next.isShowing || !permitted(current.identity)) return@selection false
            finishDialogAction(next) {
                when (val choice = id.toInt()) {
                    2 -> if (!current.textMode) callbacks.textView(current.identity)
                    else -> if (current.textMode || current.horizontal != (choice == 1) || current.sheets.isNotEmpty() && current.pageCount == 0)
                        callbacks.pageView(current.identity, choice == 1)
                }
            }
            true
        }
        var pendingZoom: Boolean? = null
        fun zoom(inward: Boolean) {
            if (pendingZoom != null || dialog !== next || !next.isShowing || !permitted(current.identity) ||
                state?.canZoomPage != true) return
            pendingZoom = inward
            next.dismiss()
        }
        val zoomHeading = if (current.canZoomPage) NativeText(context, palette, NativeTextStyle(14f, 20f, 600)).apply {
            text = context.getString(R.string.reader_zoom_heading)
            ViewCompat.setAccessibilityHeading(this, true)
        } else null
        val zoomIn = zoomHeading?.let { textButton("Zoom in") { zoom(true) } }
        val zoomOut = zoomHeading?.let { textButton("Zoom out") { zoom(false) } }
        val requests = NativeAndroidInteropRequests()
        val body = object : LinearLayout(next.context) {
            override fun requestDisallowInterceptTouchEvent(disallow: Boolean) {
                requests.request(disallow)
                super.requestDisallowInterceptTouchEvent(disallow)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            addView(flow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            if (zoomHeading != null) {
                addView(zoomHeading, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(12)
                })
                addView(NativeChoiceFlow(next.context).apply {
                    addView(requireNotNull(zoomIn)); addView(requireNotNull(zoomOut))
                }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            }
        }
        val hit = next.contentContext.hit(body, listOf(NativeAndroidInteropNode(body, requests)), minimumTouchTarget = Size.Zero)
        next.setContent(body, Space(next.context), listOf(hit), scrollable = true)
        ViewCompat.setAccessibilityPaneTitle(next.contentView, title)
        dialog = next
        currentDialogContent = next.contentView as ViewGroup
        dialogPalette = { value, colors ->
            AllDocAppearance.bindForegroundIcon(close.view.background, value)
            next.updateStyle(readerSheetStyle(context, colors))
            flow.applyPalette(value)
            zoomHeading?.applyPalette(value)
            zoomIn?.bindReaderAction(value); zoomOut?.bindReaderAction(value)
        }
        attachDialog(next, viewMode, onRetire = { flow.close(); zoomIn?.close(); zoomOut?.close() }) {
            val inward = pendingZoom ?: return@attachDialog
            if (permitted(current.identity) && state?.canZoomPage == true && state?.searching == false)
                callbacks.zoomPage(current.identity, inward)
        }
        next.show(); applyDialogPalette(next, current.palette)
    }
    private inline fun finishDialogAction(value: ComponentDialog, action: () -> Unit) {
        if (dialog !== value || !value.isShowing) return
        // Accepted actions must not be restored by a reentrant bind or state save.
        dialog = null; dialogPalette = null; currentDialogContent = null; dialogName = null; jumpDraft = null
        try { action() } finally { value.dismiss() }
    }
    private fun attachDialog(value: ComponentDialog, opener: View, onRetire: () -> Unit = {}, afterDismiss: () -> Unit = {}) {
        val originatingIdentity = state?.identity
        val focusReturnOwner = Any()
        dialogFocusReturnOwner = focusReturnOwner
        value.setOnKeyListener { _, code, event ->
            if (code == KeyEvent.KEYCODE_ESCAPE) {
                if (event.action == KeyEvent.ACTION_UP) value.dismiss()
                true
            } else false
        }
        value.setOnDismissListener {
            onRetire()
            if (dialog === value) {
                dialog = null; dialogPalette = null; currentDialogContent = null
                dialogName = null; jumpDraft = null; searchFailureDialogKey = null
                afterDismiss()
            }
            if (dialogFocusReturnOwner !== focusReturnOwner) return@setOnDismissListener
            dialogFocusReturnOwner = null
            val current = state
            if (dialog == null && current?.active == true &&
                current.identity == originatingIdentity && !disposed && !isInTouchMode && opener.isShown &&
                opener.isEnabled && rootView.findFocus() == null) opener.requestFocus()
        }
    }

    private fun dialogHeading(title: String, palette: ControlPalette) =
        NativeText(context, palette, NativeTextStyle(20f, 26f, 600)).apply {
            text = title; isAccessibilityHeading = true
            setPadding(0, 0, 0, dp(12))
        }

    private fun floatingStyle(colors: NativeReaderPalette) =
        AllDocAppearance.floatingSurfaceStyle(colors.colorScheme)

    private fun floatingPanel(colors: NativeReaderPalette, scroller: NativeScrollIndicatorScrollView, actions: View? = null): NativeSurface {
        val palette = NativeControlStyle(colors).palette
        val style = floatingStyle(colors)
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(scroller, if (actions == null) LinearLayout.LayoutParams(-1, -2) else LinearLayout.LayoutParams(-1, 0, 1f))
            if (actions != null) addView(actions, LinearLayout.LayoutParams(-1, -2))
        }
        scroller.bindIndicator(palette, ReverbDesign.appearance.scrollIndicator)
        return object : NativeSurface(context, style,
            onPaintedSurfaceChanged = { scroller.bindIndicatorUnderlay((it as NativeSurface).paintedTextSurface) }) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val width = minOf(dp(480), (MeasureSpec.getSize(widthMeasureSpec) - dp(32)).coerceAtLeast(0))
                val height = minOf((resources.displayMetrics.heightPixels * .88f).toInt(), MeasureSpec.getSize(heightMeasureSpec))
                super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
            }
        }.apply {
            AllDocAppearance.bindModalSurface(this, colors.colorScheme, style, ReverbDesign.appearance)
            scroller.bindIndicatorUnderlay(paintedTextSurface)
            setPadding(dp(20), dp(16), dp(20), dp(8))
            addView(column, LayoutParams(-1, -2))
        }
    }

    private fun floatingContent(themed: Context, title: String, panel: NativeSurface, focus: View,
        dispose: () -> Unit): NativeFloatingDialogContent {
        val content = FrameLayout(themed).apply {
            addView(panel, LayoutParams(-1, -2, Gravity.CENTER))
            ViewCompat.setOnApplyWindowInsetsListener(this) { target, insets ->
                val safe = Insets.max(readerSafeInsets(insets), insets.getInsets(WindowInsetsCompat.Type.ime()))
                target.setPadding(safe.left, safe.top, safe.right, safe.bottom)
                insets
            }
        }
        focus.doOnAttach { it.requestFocus() }
        return NativeFloatingDialogContent(content, predictiveMotionTarget = panel,
            bindWindowAccessibility = { ViewCompat.setAccessibilityPaneTitle(panel, title) }, dispose = dispose)
    }

    private fun showFloating(value: NativeFloatingDialog) {
        value.window?.setLayout(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        value.show()
    }
    private fun reopenDialog() { when (dialogName) { "jump" -> showJump(); "view" -> showViewChoices(); else -> dialogName = null } }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val params = dockSurface.layoutParams as LayoutParams
        val available = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight -
            dockMargins.left - dockMargins.right).coerceAtLeast(0)
        val bounded = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED
        params.width = if (bounded) minOf(available, dp(560)) else LayoutParams.MATCH_PARENT
        // Center within the physical safe interval before FrameLayout places the dock.
        val spare = if (bounded) available - params.width else 0
        params.setMargins(dockMargins.left + spare / 2, 0, dockMargins.right + (spare - spare / 2), dockMargins.bottom)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (dockSurface.visibility == View.GONE && state?.let { it.horizontal && !it.searching } == true) {
            // Present reserves the dock even while FrameLayout skips this GONE child.
            measureChildWithMargins(dockSurface, widthMeasureSpec, 0, heightMeasureSpec, 0)
            val height = dockSurface.measuredHeight
            if (height > 0 && height != occupiedDockHeight) {
                occupiedDockHeight = height
                post { if (!disposed) onOccupiedHeightChanged(occupiedHeaderHeight, occupiedDockHeight) }
            }
        }
        if (topSafeSurface.visibility == View.VISIBLE) {
            val bar = if (findBar.visibility == View.VISIBLE) findBar else headerSurface
            val bottom = (bar.layoutParams as LayoutParams).topMargin + bar.measuredHeight
            // Paint through side-safe gutters without changing control or document geometry.
            topSafeSurface.measure(MeasureSpec.makeMeasureSpec(topSafeSurface.measuredWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(maxOf((topSafeSurface.layoutParams as LayoutParams).height, bottom), MeasureSpec.EXACTLY))
        }
    }
    private fun applyDialogPalette(value: ComponentDialog, colors: NativeReaderPalette) {
        val palette = NativeControlStyle(colors).palette
        dialogPalette?.invoke(palette, colors)
        value.window?.let { window -> WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !colors.dark
            isAppearanceLightNavigationBars = !colors.dark
        } }
    }
    private fun textButton(label: String, action: () -> Unit) =
        readerAction(context, label, initialPalette, onClick = action).apply {
            contentDescription = label
        }
    private fun iconButton(label: String, icon: Int, action: () -> Unit) =
        readerAction(context, "", initialPalette, style = NativeMaterialButtonStyle(0,
            minimumWidthDp = 48, minimumHeightDp = 48, iconSizeDp = 24,
            radiusDp = 24f, showLabel = false), onClick = action).apply {
            setLeadingIcon(context.getDrawable(icon)?.mutate())
            contentDescription = label
            tooltipText = label
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        }
    private fun dp(value: Int) = (resources.displayMetrics.density * value + .5f).toInt()
}

private class NativeTabScroll(context: Context) : HorizontalScrollView(context) {
    var onTouchStart: () -> Unit = {}
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) onTouchStart()
        return super.dispatchTouchEvent(event)
    }
}
