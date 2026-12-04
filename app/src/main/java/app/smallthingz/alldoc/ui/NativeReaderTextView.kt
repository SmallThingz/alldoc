package app.smallthingz.alldoc.ui

import android.content.Context
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Typeface
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.Spanned
import android.text.style.ClickableSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.method.LinkMovementMethod
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.KeyEvent
import android.view.GestureDetector
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.os.Bundle
import android.os.CancellationSignal
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.util.TypedValue
import android.widget.TextView
import android.widget.Toast
import android.text.TextPaint
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.core.view.ViewCompat
import androidx.core.view.doOnPreDraw
import app.smallthingz.alldoc.core.MarkdownBlock
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.core.MarkdownDiagram
import app.smallthingz.alldoc.core.MarkdownKind
import app.smallthingz.alldoc.state.TextPosition
import app.smallthingz.alldoc.engine.DiagramGraphic
import app.smallthingz.alldoc.engine.DiagramRenderer
import app.smallthingz.alldoc.theme.PaperTexture
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import smallthingz.ui.dsl.nativeView
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.controls.ControlPalette
import smallthingz.ui.controls.textSurfaceRange
import smallthingz.ui.scroll.NativeScrollIndicatorHorizontalScrollView
import smallthingz.ui.scroll.horizontalContentGutterPx
import smallthingz.ui.reverb.ReverbDesign

// Literal text between standalone TeX previews reflows; equation source and tables retain their authored width.
private val MarkdownBlock.usesHorizontalReader: Boolean
    get() = kind == MarkdownKind.TABLE || (kind == MarkdownKind.CODE && !softWrap)

internal data class NativeReaderTextState(
    val documentKey: Long,
    val text: String?,
    val markdown: MarkdownDocument?,
    val loading: Boolean,
    val position: TextPosition,
    val foreground: Int,
    val background: Int,
    val query: String,
    val active: Boolean,
    val settings: ThemeSettings = ThemeSettings(),
    val searching: Boolean = false,
    val retainInactiveDiagrams: Boolean = false,
    val retainPausedDiagramPresentation: Boolean = false,
    val nativeDiagramSession: app.smallthingz.alldoc.engine.NativeDiagramRenderSession? = null,
)

internal data class NativeReaderTextCallbacks(
    val onPosition: (Long, TextPosition) -> Unit,
    val onScrollEnd: (Long) -> Unit,
    val onLink: (Long, String) -> Unit,
    val onSearchResult: (Long, Int, Int) -> Unit,
    val onTap: (Long) -> Unit = {},
    val onSelectionInteraction: (Any, Boolean, Long) -> Unit = { _, _, _ -> },
    val onWordSelected: (Long) -> Unit = {},
)

/** Virtualized text surface. The owner cancels its scope with the reader lifecycle. */
internal class NativeReaderTextView(
    context: Context,
    private val scope: CoroutineScope,
    private val callbacks: NativeReaderTextCallbacks,
    private val renderDiagram: ((Context, String, String, CancellationSignal) -> DiagramGraphic)? = null,
) : RecyclerView(context), ComponentCallbacks2 {
    private companion object {
        // One existing 2M-pixel ARGB raster ceiling, shared by all paused presentations.
        const val MAX_PAUSED_DIAGRAM_BYTES = 2_000_000L * 4L
    }
    private var nativeDiagrams: app.smallthingz.alldoc.engine.NativeDiagramRenderSession? = null
    // Track queued native offsets across request retirement; this does not own scrolling.
    private var issuedNativePlacement = 0L
    private var consumedNativePlacement = 0L
    private val layout: LinearLayoutManager = object : LinearLayoutManager(context) {
        override fun onRequestChildFocus(parent: RecyclerView, state: State, child: View, focused: View?): Boolean =
            focused is MarkdownLabelImage && focused.hasLabelSelection || super.onRequestChildFocus(parent, state, child, focused)

        private var placementAtLayout: Long? = null

        override fun scrollToPositionWithOffset(position: Int, offset: Int) {
            issuedNativePlacement++
            super.scrollToPositionWithOffset(position, offset)
        }

        override fun onLayoutChildren(recycler: RecyclerView.Recycler, state: RecyclerView.State) {
            placementAtLayout = null
            if (!state.isPreLayout) prepareSavedPlacementForLayout()
            val placement = if (!state.isPreLayout && issuedNativePlacement != consumedNativePlacement)
                issuedNativePlacement else null
            super.onLayoutChildren(recycler, state)
            if (!state.isPreLayout) placementAtLayout = placement
        }

        override fun onLayoutCompleted(state: RecyclerView.State) {
            val completed = placementAtLayout
            placementAtLayout = null
            super.onLayoutCompleted(state)
            // A command issued during this pass remains outstanding for the next layout.
            if (!state.isPreLayout && completed != null) consumedNativePlacement = completed
        }
    }
    private val rows = Rows()
    private val selection = NativeTextSelection(this, callbacks.onWordSelected, callbacks.onSelectionInteraction)
    /** Same one-shot synchronous debug clipboard marker as the page surface. */
    internal fun <T> withSelectionCopyMarkerForTest(marker: String, action: () -> T): T =
        selection.withSelectionCopyMarkerForTest(marker, action)

    private var appPalette: NativeReaderPalette? = null
    private var appControls = nativeSystemControlPalette(context)
    private val horizontalRows = mutableSetOf<Holder>()
    private var indicatorPaper: Int? = null
    private var indicatorRoughness = -1
    private var documentIndicatorSurface = 0L
    private var selectionOwnsTouch = false
    private var prepare: Job? = null
    private var searchJob: Job? = null
    private var searchDirty = false
    // Logical query retirement can precede the retained rows losing their painted spans.
    private var searchProjectionDirty = false
    private var searchRevealPending = false
    private var paperJob: Job? = null
    private var paperPaint: Paint? = null
    private var paperRevision = 0L
    private var generation = 0L
    private var chunks = emptyList<ReaderTextChunk>()
    private var sourceChunks = emptyList<ReaderTextChunk>()
    private var diagrams = emptyMap<Int, MarkdownDiagram>()
    private val sourceDiagrams = mutableSetOf<Int>()
    private var searchDiagrams = emptySet<Int>()
    private val diagramRows = mutableSetOf<NativeMarkdownDiagramRow>()
    private val pausedDiagramRows = mutableSetOf<NativeMarkdownDiagramRow>()
    private val pausedPresentationBounds = Rect()
    private var presentationCallbacksRegistered = false
    private var presentationCallbacksClosed = false
    private var diagramTrace: DiagramRowLifecycleTrace? = null
    private var starts = IntArray(0)
    private var source = ""
    private var markdown: MarkdownDocument? = null
    private var background = 0
    private var query = ""
    private var matches = IntArray(0)
    private var selected = -1
    private var pendingMatchOffset: Int? = null
    private var position = TextPosition()
    private var ink = 0xff202020.toInt()
    private var restoring = false
    private var placementRevision = 0L
    private var pendingPlacement: Pair<Int, TextPosition?>? = null
    private class DiagramPlacementParticipant(val holder: Holder, val row: NativeMarkdownDiagramRow, val start: Int)
    private class SavedPlacement(val generation: Long, val revision: Long, val documentKey: Long?,
        val index: Int, val start: Int, val saved: TextPosition, val trackDiagrams: Boolean) {
        var participants: MutableList<DiagramPlacementParticipant>? = null
        var needsCorrection = true
        var correctionPending = false
        var requestedTop: Int? = null
        var trailingChecked = false
        var remountAttempted = false
        var layoutParticipant: DiagramPlacementParticipant? = null
    }
    private var savedPlacement: SavedPlacement? = null
    private var savedPlacementListener: ViewTreeObserver.OnPreDrawListener? = null
    private data class DiagramToggleCapture(val start: Int, val generation: Long, val revision: Long, val documentKey: Long)
    private var diagramToggleCapture: DiagramToggleCapture? = null
    private var bound: NativeReaderTextState? = null
    private var pendingZoom = 1f
    private var zoomAnimator: ValueAnimator? = null
    private data class ZoomKeyPress(val keyCode: Int, val downTime: Long, val deviceId: Int, val documentKey: Long) {
        fun owns(event: KeyEvent, key: Long?) = key == documentKey && event.keyCode == keyCode &&
            event.downTime == downTime && event.deviceId == deviceId
    }
    private var zoomKeyHeld: ZoomKeyPress? = null
    private var zoomFocusTree: ViewTreeObserver? = null
    private val zoomFocusObserver = ViewTreeObserver.OnGlobalFocusChangeListener { _, focused ->
        var current = focused
        while (current != null && current !== this@NativeReaderTextView) current = current.parent as? View
        if (current !== this@NativeReaderTextView) {
            zoomKeyHeld = null
            selection.resetKeyOwnership()
        } else if (focused is TextView && focused.isTextSelectable || focused is MarkdownLabelImage && focused.hasLabelSelection) {
            // A local native selection owner must not inherit a held document shortcut.
            selection.resetKeyOwnership()
        }
    }
    private val zoomInAction = View.generateViewId()
    private val zoomOutAction = View.generateViewId()
    private val resetZoomAction = View.generateViewId()
    private var multiTouch = false
    private val tapDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent) = true
        override fun onSingleTapUp(event: MotionEvent): Boolean {
            if (!multiTouch && !selectionOwnsTouch && !selection.hasSelection() && !isLinkAt(event.x, event.y) && !isDiagramControlAt(event.x, event.y)) {
                bound?.takeIf { it.active }?.let { callbacks.onTap(it.documentKey) }
            }
            return false
        }
    })
    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            if (bound?.searching != false) return false
            zoomAnimator?.cancel()
            retireSavedPlacement()
            capturePosition()
            pendingZoom = position.zoom
            pivotX = detector.focusX
            pivotY = detector.focusY
            return true
        }
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            pendingZoom = (pendingZoom * detector.scaleFactor).coerceIn(TextPosition.MIN_ZOOM, TextPosition.MAX_ZOOM)
            scaleX = pendingZoom / position.zoom
            scaleY = scaleX
            return true
        }
        override fun onScaleEnd(detector: ScaleGestureDetector) {
            scaleX = 1f
            scaleY = 1f
            setZoom(pendingZoom)
        }
    })

    init {
        selection.useDiagramSession(scope, zoom = { position.zoom }, appearance = { bound?.settings }) { key ->
            if (renderDiagram == null && bound?.documentKey == key) diagramSession(key) else null
        }
        setWillNotDraw(false)
        clipToPadding = false
        isFocusableInTouchMode = true
        layoutManager = layout
        adapter = rows
        addOnScrollListener(object : OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (bound?.active == true) pendingPlacement?.let { (index, saved) ->
                    if (saved != null) tracePlacement(DiagramRowLifecycleTrace.PlacementEvent.OBSERVED, index, saved)
                }
                if (bound?.active == true && dy != 0) {
                    // RecyclerView reports layout-only range changes with zero deltas.
                    retireSavedPlacement()
                    if (!restoring) capturePosition()
                }
            }
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == SCROLL_STATE_DRAGGING) {
                    pendingPlacement?.let { (index, saved) ->
                        if (saved != null) tracePlacement(DiagramRowLifecycleTrace.PlacementEvent.CANCELLED_BY_DRAG, index, saved)
                    }
                    retireSavedPlacement()
                    placementRevision++
                    pendingPlacement = null
                    restoring = false
                }
                if (newState == SCROLL_STATE_IDLE && bound?.active == true && !restoring) {
                    capturePosition()
                    bound?.let { callbacks.onScrollEnd(it.documentKey) }
                }
            }
        })
    }

    /** Window chrome palette; document foreground/background remain owned by bind(state). */
    fun applyAppPalette(value: NativeReaderPalette) {
        if (appPalette == value) return
        appPalette = value
        appControls = NativeControlStyle(value).palette
        selection.applyAppPalette(appControls)
        diagramRows.forEach { it.applyAppPalette(appControls) }
        horizontalRows.forEach(::bindHorizontalIndicator)
    }

    fun bind(state: NativeReaderTextState) {
        val old = bound
        val nativeEnvironmentChanged = old != null && old.nativeDiagramSession !== state.nativeDiagramSession
        val samePresentation = old != null && old.documentKey == state.documentKey &&
            !nativeEnvironmentChanged &&
            old.text == state.text && old.markdown == state.markdown && !state.loading &&
            old.settings.normalized() == state.settings.normalized() &&
            old.foreground == state.foreground && old.background == state.background &&
            old.position.normalized().zoom == state.position.normalized().zoom
        // Appearance blocks editing and input without hiding the text surface. It can keep
        // the same bounded, visible completed pixels as a pause, without taking its pose.
        val retainPresentation = !state.active &&
            (state.retainPausedDiagramPresentation || state.retainInactiveDiagrams) &&
            samePresentation && !state.searching && presentationCallbacksRegistered
        val pausePresentation = retainPresentation && state.retainPausedDiagramPresentation
        // Decide before retirement erases pending ownership. Only a genuine task pause
        // promotes a settled visible diagram pose; generic covers keep requested intent.
        val pausedPosition = if (pausePresentation && old?.active == true && !old.searching &&
            old.position == state.position && position.zoom == state.position.normalized().zoom)
            settledPauseDiagramPosition() else null
        if (old?.active == true && !state.active) captureInteractionViewport()
        if (old == null || old.documentKey != state.documentKey || nativeEnvironmentChanged) {
            val previous = nativeDiagrams
            nativeDiagrams = null
            previous?.close()
            diagramTrace = if (app.smallthingz.alldoc.BuildConfig.DIAGRAM_TIMING) {
                try { DiagramRowLifecycleTrace.start() } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
            } else null
        }
        if (old != null && (old.documentKey != state.documentKey || !state.active || state.searching)) {
            zoomKeyHeld = null
            zoomAnimator?.cancel()
            diagramToggleCapture = null
            retireSavedPlacement()
        }
        bound = state
        if (nativeEnvironmentChanged && old?.documentKey == state.documentKey) {
            selection.retireInteraction()
            diagramRows.forEach { it.invalidateNativeEnvironment() }
        }
        if (pausedPosition != null) position = pausedPosition
        val admitPresentation = retainPresentation && old?.active == true && isShown && windowVisibility == View.VISIBLE
        var observedRemaining = -1L
        if (admitPresentation) {
            pausedDiagramRows.clear()
            var remaining = MAX_PAUSED_DIAGRAM_BYTES
            val focus = paddingTop + (height - paddingTop - paddingBottom).coerceAtLeast(0) / 3f
            diagramRows.filter { row ->
                val check = diagramPresentationCheck(row)
                if (check != DiagramRowLifecycleTrace.RetentionReason.ELIGIBLE)
                    row.observeRetention(DiagramRowLifecycleTrace.RetentionKind.CANDIDATE, check)
                check == DiagramRowLifecycleTrace.RetentionReason.ELIGIBLE
            }.sortedBy { row ->
                row.completedPresentationBounds(pausedPresentationBounds)
                val top = pausedPresentationBounds.top
                val bottom = pausedPresentationBounds.bottom
                when { focus < top -> top - focus; focus > bottom -> focus - bottom; else -> 0f }
            }.forEach { row ->
                val bytes = row.completedPresentationBytes
                if (bytes in 1L..remaining) {
                    pausedDiagramRows += row; remaining -= bytes
                    row.observeRetention(DiagramRowLifecycleTrace.RetentionKind.CANDIDATE,
                        DiagramRowLifecycleTrace.RetentionReason.SELECTED, bytes = bytes, remaining = remaining)
                } else row.observeRetention(DiagramRowLifecycleTrace.RetentionKind.CANDIDATE,
                    if (bytes <= 0L) DiagramRowLifecycleTrace.RetentionReason.IMAGE else DiagramRowLifecycleTrace.RetentionReason.BUDGET,
                    bytes = bytes, remaining = remaining)
            }
            observedRemaining = remaining
        } else if (!retainPresentation) {
            // A valid resume hands existing pixels back to active rows; every other change revokes them.
            if (!state.active || !samePresentation || state.searching) releasePausedDiagramPresentations(
                when {
                    !samePresentation -> DiagramRowLifecycleTrace.RetentionReason.BIND_CHANGED
                    state.searching -> DiagramRowLifecycleTrace.RetentionReason.SEARCH
                    else -> DiagramRowLifecycleTrace.RetentionReason.INACTIVE
                })
            else {
                val handedOff = pausedDiagramRows.size
                pausedDiagramRows.clear()
                if (handedOff > 0) observeRetention { observer ->
                    observer.retention(generation, placementRevision, DiagramRowLifecycleTrace.RetentionKind.DECISION,
                        DiagramRowLifecycleTrace.RetentionReason.HANDOFF, 0, 0, 0, windowVisibility, 0L, -1L, handedOff)
                }
            }
        }
        prunePausedDiagramPresentations(DiagramRowLifecycleTrace.RetentionReason.BIND)
        if (!state.active) diagramRows.forEach {
            it.setActive(false, retainCompletedGraphic = state.retainInactiveDiagrams &&
                !state.loading && old?.documentKey == state.documentKey,
                retainCompletedPresentation = it in pausedDiagramRows)
        }
        if (old?.active == true && !state.active) observeRetention { observer ->
            val flags = (if (old.active) 1 else 0) or (if (state.active) 2 else 0) or
                (if (state.retainPausedDiagramPresentation) 4 else 0) or (if (samePresentation) 8 else 0) or
                (if (state.searching) 16 else 0) or (if (presentationCallbacksRegistered) 32 else 0) or
                (if (isShown) 64 else 0) or (if (windowVisibility == View.VISIBLE) 128 else 0) or
                (if (pausePresentation) 256 else 0) or (if (admitPresentation) 512 else 0) or (if (state.loading) 1024 else 0)
            observer.retention(generation, placementRevision, DiagramRowLifecycleTrace.RetentionKind.DECISION,
                if (admitPresentation) DiagramRowLifecycleTrace.RetentionReason.ADMITTED else DiagramRowLifecycleTrace.RetentionReason.REJECTED,
                0, 0, flags, windowVisibility,
                if (observedRemaining >= 0L) MAX_PAUSED_DIAGRAM_BYTES - observedRemaining else 0L,
                observedRemaining, pausedDiagramRows.size)
        }
        if (old != null && (old.searching != state.searching || old.searching && old.active && !state.active))
            selection.retireInteraction()
        selection.setActive(state.active)
        diagramRows.forEach { it.labelInputEnabled = state.active && !state.searching }
        val roughness = if (state.settings.paper && state.settings.allowsModifiers) state.settings.paperRoughness.coerceIn(0, 100) else 0
        val previousRoughness = old?.settings?.let { if (it.paper && it.allowsModifiers) it.paperRoughness.coerceIn(0, 100) else 0 }
        bindDocumentIndicatorSurface(state.background, roughness)
        if (roughness != previousRoughness || roughness > 0 && old?.background != state.background) {
            val revision = ++paperRevision
            paperJob?.cancel()
            paperPaint = null
            invalidate()
            if (roughness > 0) paperJob = scope.launch {
                val paint = withContext(Dispatchers.Default) { PaperTexture.paint(roughness, state.background) }
                if (revision == paperRevision) { paperPaint = paint; invalidate() }
            }
        }
        selection.updateSource(state.documentKey, state.markdown?.plainText ?: state.text.orEmpty(),
            state.markdown?.texArticleBody)
        isEnabled = state.active
        if (!state.active) {
            if (old?.active == true) {
                restoring = true
                stopScroll()
                restoring = false
            }
            selection.dismissActions()
            selection.resetKeyOwnership()
            zoomKeyHeld = null
            if (searchJob?.isActive == true) {
                searchJob?.cancel()
                searchDirty = true
            }
        }
        val needsPreparation = old == null || old.documentKey != state.documentKey || old.text != state.text ||
            old.markdown != state.markdown || position.zoom != state.position.normalized().zoom
        if (needsPreparation) {
            if (old?.documentKey != state.documentKey) {
                query = ""
                pendingMatchOffset = null
                matches = IntArray(0)
                selected = -1
                chunks = emptyList()
                sourceChunks = emptyList()
                diagrams = emptyMap()
                sourceDiagrams.clear()
                searchDiagrams = emptySet()
                diagramRows.forEach { it.release() }
                starts = IntArray(0)
                stopScroll()
                searchProjectionDirty = false
                rows.notifyDataSetChanged()
            }
            show(state.text.orEmpty(), state.markdown, state.position, state.foreground, state.background)
        } else {
            // Color and image-policy changes do not change canonical chunks, search or selection.
            // Retained rows keep nonretryable source diagnostics while replacing only their raster.
            if (old?.settings != state.settings) diagramRows.forEach { it.updateAppearance(state.settings) }
            if (old?.foreground != state.foreground || old?.background != state.background) {
                ink = state.foreground
                background = state.background
                setBackgroundColor(background)
                rows.notifyItemRangeChanged(0, rows.itemCount, Unit)
            }
            if (old?.position != state.position && position != state.position.normalized()) {
                position = state.position.normalized()
                restorePosition(position)
            } else if (old?.active == false && state.active && prepare?.isActive != true) {
                // Inactive preparation cannot await rows which only begin rendering on activation.
                restorePosition(position)
            }
        }
        // Apply a new appearance before an inactive retained row can resume rendering.
        if (state.active) diagramRows.forEach { it.setActive(true) }
        if (state.query != query) {
            if (prepare?.isActive == true || !state.active) {
                searchProjectionDirty = searchProjectionDirty || matches.isNotEmpty() || searchDiagrams.isNotEmpty()
                query = state.query
                pendingMatchOffset = null
                matches = IntArray(0)
                selected = -1
                searchDirty = true
                searchRevealPending = state.query.isNotEmpty()
            } else search(state.query)
        }
        if (state.active && searchDirty && prepare?.isActive != true)
            search(query, revealFirst = searchRevealPending && pendingMatchOffset == null)
        updateZoomDescription()
        contentDescription = if (state.loading) "Loading document" else null
    }

    fun dispose() {
        presentationCallbacksClosed = true
        unregisterPresentationCallbacks()
        releasePausedDiagramPresentations(DiagramRowLifecycleTrace.RetentionReason.DISPOSE)
        retireSavedPlacement()
        bound = null
        selection.setActive(false)
        zoomAnimator?.cancel()
        generation++
        placementRevision++
        pendingPlacement = null
        prepare?.cancel()
        searchJob?.cancel()
        paperRevision++
        paperJob?.cancel()
        paperPaint = null
        tableGroups.values.forEach { it.clear() }
        tableGroups.clear()
        codeGroupWidths.values.forEach { it.cancel() }
        codeGroupWidths.clear()
        diagramRows.forEach { it.release() }
        diagramRows.clear()
        horizontalRows.clear()
        val previous = nativeDiagrams
        nativeDiagrams = null
        try { selection.close() } finally { previous?.close() }
    }

    override fun onDraw(canvas: Canvas) {
        paperPaint?.let { canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), it) }
        super.onDraw(canvas)
    }

    fun show(text: String, markdown: MarkdownDocument?, initial: TextPosition, foreground: Int, background: Int) {
        retireSavedPlacement()
        val ticket = ++generation
        diagramRows.forEach { it.release() }
        tableGroups.values.forEach { it.clear() }
        tableGroups.clear()
        codeGroupWidths.values.forEach { it.cancel() }
        codeGroupWidths.clear()
        placementRevision++
        pendingPlacement = null
        restoring = false
        prepare?.cancel()
        searchJob?.cancel()
        pendingMatchOffset = matches.getOrNull(selected)
        matches = IntArray(0)
        selected = -1
        source = markdown?.plainText ?: text
        this.markdown = markdown
        this.background = background
        val settings = bound?.settings
        bindDocumentIndicatorSurface(background,
            if (settings?.paper == true && settings.allowsModifiers) settings.paperRoughness else 0)
        position = initial.normalized()
        ink = foreground
        setBackgroundColor(background)
        val input = source
        val detachedEmpty = input.isEmpty() && markdown == null && !isAttachedToWindow &&
            bound?.let { !it.active && !it.loading && !it.searching && it.query.isEmpty() } == true
        if (detachedEmpty && chunks.isEmpty() && sourceChunks.isEmpty() && diagrams.isEmpty() &&
            sourceDiagrams.isEmpty() && searchDiagrams.isEmpty()) {
            // A detached page route has no text rows or selection text to prepare.
            prepare = null
            searchProjectionDirty = false
            search(query, revealFirst = searchRevealPending && pendingMatchOffset == null)
            return
        }
        val zoom = position.zoom
        val selectionKey = bound?.documentKey
        val retainedSelectionText = selectionKey?.let { selection.preparedTextFor(it, input) }
        prepare = scope.launch {
            val prepared = withContext(Dispatchers.Default) {
                val target = (2400f / (zoom * zoom)).toInt().coerceIn(8, 2400)
                val jobContext = coroutineContext
                val diagramBlocks = markdown?.diagrams().orEmpty()
                val preparedChunks = readerTextChunks(input, markdown, target) { jobContext.ensureActive() }.toMutableList()
                val represented = preparedChunks.mapTo(HashSet()) { it.start }
                for (diagram in diagramBlocks) {
                    jobContext.ensureActive()
                    if (diagram.start !in represented) {
                        val block = markdown?.blocks?.firstOrNull { it.start == diagram.start && it.kind == MarkdownKind.CODE }
                        preparedChunks += ReaderTextChunk("", diagram.start, block)
                    }
                }
                preparedChunks.sortBy { it.start }
                jobContext.ensureActive()
                val selectionText = retainedSelectionText ?: NativeSelectionText(input)
                jobContext.ensureActive()
                Triple(preparedChunks, diagramBlocks, selectionText)
            }
            if (ticket != generation) return@launch
            if (selectionKey != null) selection.installPreparedText(selectionKey, prepared.third)
            sourceChunks = prepared.first
            diagrams = prepared.second.associateBy { it.start }
            sourceDiagrams.retainAll(diagrams.keys)
            searchDiagrams = searchDiagrams.intersect(diagrams.keys)
            rebuildDiagramChunks()
            searchProjectionDirty = false
            rows.notifyDataSetChanged()
            restorePosition(position)
            search(query, revealFirst = searchRevealPending && pendingMatchOffset == null)
        }
    }

    fun search(value: String) = search(value, revealFirst = true)

    private fun search(value: String, revealFirst: Boolean) {
        val unchangedEmptyProjection = value.isEmpty() && query.isEmpty() &&
            searchJob?.isActive != true && !searchProjectionDirty && matches.isEmpty() && searchDiagrams.isEmpty()
        if (!unchangedEmptyProjection) retireSavedPlacement()
        if (value != query) {
            selection.retireInteraction()
            pendingMatchOffset = null
        }
        query = value
        searchJob?.cancel()
        if (bound?.active != true) { searchDirty = true; searchRevealPending = searchRevealPending || revealFirst; return }
        searchDirty = false
        searchRevealPending = revealFirst
        if (unchangedEmptyProjection) {
            // The current rows already have no search projection; keep their render owners.
            selected = -1
            pendingMatchOffset = null
            searchRevealPending = false
            bound?.let { callbacks.onSearchResult(it.documentKey, 0, 0) }
            return
        }
        val ticket = generation
        val input = source
        val article = markdown?.texArticleBody
        searchJob = scope.launch {
            val found = withContext(Dispatchers.Default) {
                val jobContext = coroutineContext
                readerTextSearchOffsets(input, value, article) { jobContext.ensureActive() }
            }
            if (ticket != generation || query != value) return@launch
            searchRevealPending = false
            matches = found
            selected = if (found.isEmpty()) -1 else pendingMatchOffset?.let { old ->
                found.indexOf(old).takeIf { it >= 0 }
            } ?: 0
            pendingMatchOffset = null
            val saved = position
            val previous = searchDiagrams
            searchDiagrams = diagrams.values.filter { diagram ->
                val first = found.binarySearch((diagram.start - value.length + 1).coerceAtLeast(0))
                val index = if (first >= 0) first else -first - 1
                found.getOrNull(index)?.let { it < diagram.end } == true
            }.mapTo(mutableSetOf()) { it.start }
            rebuildDiagramChunks()
            searchProjectionDirty = false
            rows.notifyDataSetChanged()
            if (previous != searchDiagrams && (selected < 0 || !revealFirst)) restorePosition(saved)
            bound?.let { callbacks.onSearchResult(it.documentKey, if (selected < 0) 0 else selected + 1, found.size) }
            if (selected >= 0 && revealFirst) reveal(found[selected])
        }
    }

    private fun rebuildDiagramChunks() {
        selection.updateDiagrams(diagrams.values.filter { it.start !in sourceDiagrams && it.start !in searchDiagrams })
        chunks = sourceChunks.filter { chunk ->
            val diagram = chunk.block?.horizontalGroupStart?.let(diagrams::get)
            diagram == null || chunk.start == diagram.start || diagram.start in sourceDiagrams || diagram.start in searchDiagrams
        }
        starts = IntArray(chunks.size) { chunks[it].start }
    }

    private fun toggleDiagram(start: Int) {
        val owner = bound?.takeIf { it.active } ?: return
        val row = starts.binarySearch(start)
        if (row < 0 || start in searchDiagrams) return
        selection.dismissActions()
        retireSavedPlacement()
        val capture = DiagramToggleCapture(start, generation, ++placementRevision, owner.documentKey)
        diagramToggleCapture = capture
        pendingPlacement = null
        restoring = false
        if (!sourceDiagrams.add(start)) sourceDiagrams.remove(start)
        val previousChunks = chunks
        rebuildDiagramChunks()
        val removed = (previousChunks.size - chunks.size).coerceAtLeast(0)
        val inserted = (chunks.size - previousChunks.size).coerceAtLeast(0)
        val tail = row + 1
        val retained = row in chunks.indices &&
            (0..row).all { chunks[it] === previousChunks[it] } &&
            (tail + removed until previousChunks.size).all { chunks[it - removed + inserted] === previousChunks[it] }
        if (retained) {
            // Only this diagram's contiguous source tail changes. Retain its head
            // and focused control, without navigating to the first source glyph.
            if (removed > 0) rows.notifyItemRangeRemoved(tail, removed)
            if (inserted > 0) rows.notifyItemRangeInserted(tail, inserted)
            rows.notifyItemChanged(row, Unit)
            if (removed > 0 || inserted > 0) {
                // Following async projections capture adapter indices when bound.
                rows.notifyItemRangeChanged(tail + inserted, chunks.size - tail - inserted, Unit)
            }
        } else rows.notifyDataSetChanged()
        captureDiagramToggleAfterLayout(capture, completed = false)
    }

    private fun captureDiagramToggleAfterLayout(capture: DiagramToggleCapture, completed: Boolean) {
        doOnPreDraw {
            if (diagramToggleCapture !== capture || capture.generation != generation ||
                capture.revision != placementRevision || bound?.documentKey != capture.documentKey ||
                bound?.active != true) return@doOnPreDraw
            if (completed) diagramToggleCapture = null
            // Record native layout/end clamping or intervening user movement;
            // this disclosure never issues a delayed scroll or focus request.
            capturePosition()
        }
        // Source projection can finish during pre-draw; request its one capture frame.
        postInvalidateOnAnimation()
    }

    private fun isDiagramControlAt(x: Float, y: Float): Boolean {
        val child = findChildViewUnder(x, y) ?: return false
        val row = (getChildViewHolder(child) as? Holder)?.diagram ?: return false
        return row.ownsControlAt(x - child.left, y - child.top)
    }

    private fun textTop(holder: Holder): Int {
        var view: View = holder.text
        var top = 0
        while (view !== holder.itemView) {
            top += view.top
            view = view.parent as? View ?: break
            top -= view.scrollY
        }
        return top
    }

    fun hasActiveSelection(document: Long) = bound?.let { it.active && it.documentKey == document } == true && selection.hasSelection()

    fun clearActiveSelection(document: Long): Boolean {
        if (!hasActiveSelection(document)) return false
        selection.retireInteraction()
        return true
    }

    fun stepMatch(delta: Int) {
        val document = bound?.takeIf { it.active } ?: return
        val hits = matches
        if (hits.isEmpty()) return
        val ticket = generation
        val projectedStarts = starts
        val searched = query
        val previousIndex = selected
        val previousOffset = hits.getOrNull(previousIndex)
        val nextIndex = Math.floorMod(selected + delta, hits.size)
        if (nextIndex != previousIndex) selection.retireInteraction()
        val nextOffset = hits[nextIndex]
        selected = nextIndex
        callbacks.onSearchResult(document.documentKey, nextIndex + 1, hits.size)
        // A callback may replace the document, search projection or selected match.
        if (bound?.active != true || bound?.documentKey != document.documentKey || generation != ticket ||
            matches !== hits || starts !== projectedStarts || query != searched || selected != nextIndex) return
        if (nextIndex != previousIndex) refreshSelectedSearchRows(previousOffset, nextOffset, searched.length)
        reveal(nextOffset)
    }

    private fun refreshSelectedSearchRows(previousOffset: Int?, nextOffset: Int, length: Int) {
        val current = searchMatchChunkRange(starts, nextOffset, length) ?: return
        val previous = previousOffset?.let { searchMatchChunkRange(starts, it, length) }
        if (previous == null) rows.notifyItemRangeChanged(current.first, current.last - current.first + 1, Unit)
        else if (previous.first <= current.last + 1 && current.first <= previous.last + 1) {
            val first = minOf(previous.first, current.first)
            val last = maxOf(previous.last, current.last)
            rows.notifyItemRangeChanged(first, last - first + 1, Unit)
        } else {
            rows.notifyItemRangeChanged(previous.first, previous.last - previous.first + 1, Unit)
            rows.notifyItemRangeChanged(current.first, current.last - current.first + 1, Unit)
        }
    }

    fun selectedSearchOffset(): Int? = matches.getOrNull(selected) ?: pendingMatchOffset

    fun captureViewport(): TextPosition {
        if (bound?.active == true) capturePosition()
        return position
    }

    /** Generic covers settle in-flight gestures; idle layout clamps retain the requested anchor. */
    fun captureInteractionViewport(): TextPosition {
        if (bound?.active == true && (scrollState != SCROLL_STATE_IDLE || selectionOwnsTouch)) {
            retireSavedPlacement()
            capturePosition()
        }
        return position
    }

    fun setContentRunway(left: Int, top: Int, right: Int, bottom: Int) {
        val l = left.coerceAtLeast(0)
        val t = top.coerceAtLeast(0)
        val r = right.coerceAtLeast(0)
        val b = bottom.coerceAtLeast(0)
        if (paddingLeft == l && paddingTop == t && paddingRight == r && paddingBottom == b) return
        capturePosition()
        val saved = position
        setPadding(l, t, r, b)
        restorePosition(saved)
    }

    fun setSelectionDockBounds(read: (Rect) -> Boolean) { selection.visibleDockBounds = read }

    fun restoreSearchOffset(offset: Int?) {
        pendingMatchOffset = offset?.takeIf { it >= 0 }
        val index = pendingMatchOffset?.let { matches.indexOf(it) } ?: -1
        if (index >= 0) {
            selected = index
            pendingMatchOffset = null
            rows.notifyDataSetChanged()
            bound?.let { callbacks.onSearchResult(it.documentKey, index + 1, matches.size) }
        }
    }

    private fun setZoom(value: Float) {
        val state = bound?.takeIf { it.active && !it.searching } ?: return
        val zoom = value.coerceIn(TextPosition.MIN_ZOOM, TextPosition.MAX_ZOOM)
        if (zoom == position.zoom) return
        retireSavedPlacement()
        capturePosition()
        position = position.copy(zoom = zoom)
        updateZoomDescription()
        callbacks.onPosition(state.documentKey, position)
        show(source, markdown, position, ink, background)
    }

    private fun animateZoom(value: Float) {
        val state = bound?.takeIf { it.active && !it.searching } ?: return
        val target = value.coerceIn(TextPosition.MIN_ZOOM, TextPosition.MAX_ZOOM)
        zoomAnimator?.cancel()
        if (target == position.zoom) return
        retireSavedPlacement()
        capturePosition()
        val anchor = position
        pivotX = paddingLeft.toFloat()
        pivotY = paddingTop.toFloat()
        val animator = ValueAnimator.ofFloat(anchor.zoom, target).apply { duration = 180 }
        zoomAnimator = animator
        animator.addUpdateListener {
            if (bound?.documentKey != state.documentKey || bound?.active != true) return@addUpdateListener
            val zoom = it.animatedValue as Float
            position = anchor.copy(zoom = zoom)
            updateZoomDescription()
            scaleX = zoom / anchor.zoom
            scaleY = scaleX
            callbacks.onPosition(state.documentKey, position)
        }
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (zoomAnimator !== animator) return
                zoomAnimator = null
                scaleX = 1f
                scaleY = 1f
                if (bound?.documentKey == state.documentKey && bound?.active == true) {
                    show(source, markdown, position, ink, background)
                    callbacks.onScrollEnd(state.documentKey)
                }
            }
        })
        animator.start()
    }

    private fun updateZoomDescription() {
        ViewCompat.setStateDescription(this, "Text size ${(position.zoom * 100).toInt()}%")
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (bound?.active != true || bound?.searching == true) return
        if (position.zoom < TextPosition.MAX_ZOOM) info.addAction(AccessibilityNodeInfo.AccessibilityAction(zoomInAction, "Zoom in"))
        if (position.zoom > TextPosition.MIN_ZOOM) info.addAction(AccessibilityNodeInfo.AccessibilityAction(zoomOutAction, "Zoom out"))
        if (position.zoom != 1f) info.addAction(AccessibilityNodeInfo.AccessibilityAction(resetZoomAction, "Reset zoom"))
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (bound?.active == true && bound?.searching == false) when (action) {
            zoomInAction -> if (position.zoom < TextPosition.MAX_ZOOM) { animateZoom(position.zoom * 1.25f); return true }
            zoomOutAction -> if (position.zoom > TextPosition.MIN_ZOOM) { animateZoom(position.zoom / 1.25f); return true }
            resetZoomAction -> if (position.zoom != 1f) { animateZoom(1f); return true }
        }
        return super.performAccessibilityAction(action, arguments)
    }

    private fun reveal(offset: Int) {
        if (chunks.isEmpty()) return
        retireSavedPlacement()
        restoring = false
        val index = chunkIndex(starts, offset).coerceIn(chunks.indices)
        val ticket = generation
        val placement = ++placementRevision
        pendingPlacement = index to null
        layout.scrollToPositionWithOffset(index, 0)
        doOnPreDraw {
            if (ticket != generation || placement != placementRevision) return@doOnPreDraw
            val holder = findViewHolderForAdapterPosition(index) as? Holder ?: return@doOnPreDraw
            if (holder.diagram?.showsImage == true) return@doOnPreDraw
            val view = holder.text
            val measured = view.layout ?: return@doOnPreDraw
            val sourceOffset = (offset - chunks[index].start).coerceAtLeast(0)
            val local = (holder.projection?.projection?.displayGlyph(sourceOffset) ?: sourceOffset).coerceIn(0, view.text.length)
            val line = measured.getLineForOffset(local)
            layout.scrollToPositionWithOffset(index, -textTop(holder) - view.paddingTop - measured.getLineTop(line))
            holder.scroll?.let { scroll ->
                val endSource = (sourceOffset + query.length).coerceAtMost(chunks[index].text.length)
                val end = (holder.projection?.projection?.displayGlyph(endSource) ?: endSource)
                    .coerceIn(local, measured.getLineEnd(line).coerceAtMost(view.text.length))
                val first = measured.getPrimaryHorizontal(local) + view.paddingLeft
                val last = measured.getPrimaryHorizontal(end) + view.paddingLeft
                var left = minOf(first, last)
                var right = maxOf(first, last)
                if (right - left > scroll.width) { left = first; right = first }
                val next = when {
                    left < scroll.scrollX -> kotlin.math.floor(left).toInt()
                    right > scroll.scrollX + scroll.width -> kotlin.math.ceil(right - scroll.width).toInt()
                    else -> scroll.scrollX
                }
                if (next != scroll.scrollX) holder.group?.restore(next.coerceAtLeast(0))
            }
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (bound?.active != true) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            multiTouch = false
            zoomAnimator?.cancel()
            diagramRows.forEach { it.dismissLabelOutside(event.x - it.left, event.y - it.top) }
        }
        if (event.pointerCount > 1) {
            multiTouch = true
            selection.dismissActions()
            selectionOwnsTouch = false
        }
        scaleDetector.onTouchEvent(event)
        tapDetector.onTouchEvent(event)
        if (!scaleDetector.isInProgress && event.pointerCount == 1 && selection.onTouchEvent(event)) {
            retireSavedPlacement()
            if (!selectionOwnsTouch) {
                val cancel = MotionEvent.obtain(event)
                cancel.action = MotionEvent.ACTION_CANCEL
                super.dispatchTouchEvent(cancel)
                cancel.recycle()
            }
            selectionOwnsTouch = event.actionMasked != MotionEvent.ACTION_UP && event.actionMasked != MotionEvent.ACTION_CANCEL
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) selectionOwnsTouch = false
        return super.dispatchTouchEvent(event)
    }

    private fun isLinkAt(x: Float, y: Float): Boolean {
        val child = findChildViewUnder(x, y) ?: return false
        val view = (getChildViewHolder(child) as? Holder)?.text ?: return false
        val text = view.text as? Spanned ?: return false
        val measured = view.layout ?: return false
        val listLocation = IntArray(2)
        val textLocation = IntArray(2)
        getLocationOnScreen(listLocation)
        view.getLocationOnScreen(textLocation)
        val localY = (y + listLocation[1] - textLocation[1] - view.totalPaddingTop + view.scrollY).toInt()
        val line = measured.getLineForVertical(localY.coerceAtLeast(0))
        val localX = x + listLocation[0] - textLocation[0] - view.totalPaddingLeft + view.scrollX
        val offset = measured.getOffsetForHorizontal(line, localX)
        return text.getSpans(offset, offset, ClickableSpan::class.java).isNotEmpty()
    }

    override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
        val owner = bound?.takeIf { it.active && !it.searching && hasFocus() && hasWindowFocus() }
        if (owner == null) zoomKeyHeld = null
        if (event != null) {
            val held = zoomKeyHeld
            val validModifiers = event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed
            if (held?.owns(event, owner?.documentKey) == true) {
                if (event.action == KeyEvent.ACTION_UP) { zoomKeyHeld = null; return true }
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (!validModifiers) zoomKeyHeld = null
                    else if (event.repeatCount > 0) zoomFromKey(event.keyCode)
                    return true
                }
            }
            // A released or disallowed modifier cannot rearm a still-held zoom key.
            if (!validModifiers && event.keyCode in intArrayOf(KeyEvent.KEYCODE_CTRL_LEFT,
                    KeyEvent.KEYCODE_CTRL_RIGHT, KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT,
                    KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT)) zoomKeyHeld = null
            if (owner != null && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && validModifiers &&
                event.keyCode in intArrayOf(KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_EQUALS,
                    KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_MINUS)) {
                zoomKeyHeld = ZoomKeyPress(event.keyCode, event.downTime, event.deviceId, owner.documentKey)
                zoomFromKey(event.keyCode)
                return true
            }
        }
        val focused = findFocus()
        if (focused is TextView && focused.isTextSelectable || focused is MarkdownLabelImage && focused.hasLabelSelection) {
            // Keep global zoom above, but let native selectable text receive its own keys and
            // Android's subsequent shortcut fallback. Canonical rows use our selection delegate.
            selection.resetKeyOwnership()
            return super.dispatchKeyEvent(event)
        }
        if (event != null && bound?.active == true && selection.onKeyEvent(event)) {
            retireSavedPlacement()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun zoomFromKey(keyCode: Int) {
        animateZoom(when (keyCode) {
            KeyEvent.KEYCODE_0 -> 1f
            KeyEvent.KEYCODE_MINUS -> position.zoom / 1.25f
            else -> position.zoom * 1.25f
        })
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            zoomKeyHeld = null
            selection.resetKeyOwnership()
        }
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (!gainFocus && !hasFocus()) {
            zoomKeyHeld = null
            selection.resetKeyOwnership()
        }
    }

    // The same eligibility checks and short-circuit order supply both the decision and its reason.
    private fun diagramPresentationCheck(row: NativeMarkdownDiagramRow): Int = when {
        width <= paddingLeft + paddingRight || height <= paddingTop + paddingBottom -> DiagramRowLifecycleTrace.RetentionReason.VIEWPORT
        row.parent !== this || !row.isAttachedToWindow || row.visibility != View.VISIBLE -> DiagramRowLifecycleTrace.RetentionReason.ROW_HIDDEN
        !row.completedPresentationBounds(pausedPresentationBounds) -> DiagramRowLifecycleTrace.RetentionReason.IMAGE
        !pausedPresentationBounds.intersect(paddingLeft, paddingTop, width - paddingRight, height - paddingBottom) -> DiagramRowLifecycleTrace.RetentionReason.CLIPPED
        else -> DiagramRowLifecycleTrace.RetentionReason.ELIGIBLE
    }

    private inline fun observeRetention(block: (DiagramRowLifecycleTrace) -> Unit) {
        val observer = diagramTrace?.takeIf { it.acceptingEvents } ?: return
        try { block(observer) } catch (_: Exception) { } catch (_: OutOfMemoryError) { }
    }

    internal fun observeReaderLifecycle(resumed: Boolean, routeActive: Boolean,
        sameDocument: Boolean, textSurface: Boolean, readerVisible: Boolean) = observeRetention { observer ->
        val flags = (if (routeActive) 1 else 0) or (if (resumed) 2 else 0) or
            (if (sameDocument) 4 else 0) or (if (textSurface) 8 else 0) or (if (readerVisible) 16 else 0)
        observer.retention(generation, placementRevision, DiagramRowLifecycleTrace.RetentionKind.LIFECYCLE,
            if (resumed) DiagramRowLifecycleTrace.RetentionReason.RESUME else DiagramRowLifecycleTrace.RetentionReason.PAUSE,
            0, 0, flags, windowVisibility, 0L, -1L, pausedDiagramRows.size)
    }

    private fun releasePausedDiagramPresentations(reason: Int, detail: Int = 0) {
        val released = pausedDiagramRows.size
        pausedDiagramRows.forEach { it.setActive(false) }
        pausedDiagramRows.clear()
        if (released > 0) observeRetention { observer ->
            observer.retention(generation, placementRevision, DiagramRowLifecycleTrace.RetentionKind.RELEASED,
                reason, detail, 0, 0, windowVisibility, 0L, -1L, released)
        }
    }

    private fun prunePausedDiagramPresentations(reason: Int) {
        val iterator = pausedDiagramRows.iterator()
        while (iterator.hasNext()) {
            val row = iterator.next()
            val check = diagramPresentationCheck(row)
            if (check != DiagramRowLifecycleTrace.RetentionReason.ELIGIBLE) {
                row.setActive(false)
                iterator.remove()
                row.observeRetention(DiagramRowLifecycleTrace.RetentionKind.PRUNED, reason, check)
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        // UI_HIDDEN is the ordinary task switch this bounded retention is for, not pressure.
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE &&
            level != ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            releasePausedDiagramPresentations(DiagramRowLifecycleTrace.RetentionReason.PRESSURE, level)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onLowMemory() = releasePausedDiagramPresentations(DiagramRowLifecycleTrace.RetentionReason.LOW_MEMORY)

    public override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        horizontalRows.forEach(::bindHorizontalIndicator)
        diagramRows.forEach { it.refreshIndicatorGeometry() }
        // Application callbacks need not change this Activity's effective row resources.
        prunePausedDiagramPresentations(DiagramRowLifecycleTrace.RetentionReason.CONFIG_CALLBACK)
    }

    private fun unregisterPresentationCallbacks() {
        if (!presentationCallbacksRegistered) return
        context.applicationContext.unregisterComponentCallbacks(this)
        presentationCallbacksRegistered = false
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!presentationCallbacksClosed && !presentationCallbacksRegistered) {
            context.applicationContext.registerComponentCallbacks(this)
            presentationCallbacksRegistered = true
        }
        val tree = viewTreeObserver
        if (tree.isAlive) {
            tree.addOnGlobalFocusChangeListener(zoomFocusObserver)
            zoomFocusTree = tree
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val correction = savedPlacement?.takeIf { it.correctionPending }
        super.onLayout(changed, left, top, right, bottom)
        if (savedPlacement === correction) correction?.correctionPending = false
        prunePausedDiagramPresentations(DiagramRowLifecycleTrace.RetentionReason.LAYOUT)
    }

    override fun onDetachedFromWindow() {
        unregisterPresentationCallbacks()
        releasePausedDiagramPresentations(DiagramRowLifecycleTrace.RetentionReason.DETACH)
        retireSavedPlacement()
        zoomFocusTree?.takeIf { it.isAlive }?.removeOnGlobalFocusChangeListener(zoomFocusObserver)
        zoomFocusTree = null
        selection.dismissActions()
        selection.resetKeyOwnership()
        zoomKeyHeld = null
        super.onDetachedFromWindow()
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        return scaleDetector.isInProgress || super.onInterceptTouchEvent(event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        return if (scaleDetector.isInProgress) true else super.onTouchEvent(event)
    }

    private fun tracePlacement(event: Int, index: Int, saved: TextPosition, requestOffset: Int = 0, requestKnown: Boolean = false) {
        val trace = diagramTrace ?: return
        if (!trace.acceptingEvents || diagrams.isEmpty()) return
        try {
            val holder = findViewHolderForAdapterPosition(index) as? Holder
            val firstIndex = layout.findFirstVisibleItemPosition()
            val first = layout.findViewByPosition(firstIndex)
            trace.placement(generation, placementRevision, event, index, saved.offset, saved.fraction, saved.zoom,
                holder?.diagram?.let(System::identityHashCode) ?: -1,
                holder?.itemView?.top ?: Int.MIN_VALUE, holder?.itemView?.height ?: Int.MIN_VALUE,
                firstIndex, first?.top ?: Int.MIN_VALUE, paddingTop, requestOffset, requestKnown, restoring)
        } catch (_: Exception) { } catch (_: OutOfMemoryError) { }
    }

    private fun retireSavedPlacement(clearPending: Boolean = true) {
        val owned = savedPlacement != null
        savedPlacement = null
        savedPlacementListener?.let { listener ->
            viewTreeObserver.takeIf { it.isAlive }?.removeOnPreDrawListener(listener)
        }
        savedPlacementListener = null
        if (clearPending && pendingPlacement?.second != null) pendingPlacement = null
        if (owned) restoring = false
    }

    private fun hasSettledMountedDiagram(index: Int): Boolean {
        if (isComputingLayout || hasPendingAdapterUpdates() || issuedNativePlacement != consumedNativePlacement) return false
        val holder = findViewHolderForAdapterPosition(index) as? Holder ?: return false
        val row = holder.diagram ?: return false
        return holder.bindingAdapterPosition == index && holder.itemView === row &&
            row.parent === this && row.isAttachedToWindow && row.visibility == View.VISIBLE &&
            !row.isLayoutRequested && row.width > 0 && row.height > 0 && row.showsImage &&
            row.completedPresentationBounds(Rect())
    }

    private fun restorePosition(saved: TextPosition) {
        if (chunks.isEmpty()) return
        val hadPendingPlacement = savedPlacement != null || pendingPlacement != null
        retireSavedPlacement()
        restoring = true
        val index = chunkIndex(starts, saved.offset).coerceIn(chunks.indices)
        val request = SavedPlacement(generation, ++placementRevision, bound?.documentKey,
            index, starts[index], saved, bound?.let { it.active && !it.searching } == true)
        savedPlacement = request
        pendingPlacement = index to saved
        // A newer restore must still overwrite an older queued native placement.
        val mountedDiagram = !hadPendingPlacement && request.trackDiagrams && hasSettledMountedDiagram(index)
        tracePlacement(DiagramRowLifecycleTrace.PlacementEvent.REQUEST, index, saved, 0, !mountedDiagram)
        val listener = ViewTreeObserver.OnPreDrawListener {
            settleSavedPlacement(request)
            // Keep loading feedback visible, but let a queued correction commit before drawing.
            savedPlacement !== request || !request.correctionPending
        }
        savedPlacementListener = listener
        viewTreeObserver.addOnPreDrawListener(listener)
        // A coarse jump can evict accepted neighbours before the fine restore returns here.
        // Keep this mounted cohort; pre-draw waits for any parent layout and uses fresh geometry.
        if (mountedDiagram) postInvalidateOnAnimation()
        else layout.scrollToPositionWithOffset(index, 0)
    }

    private fun prepareSavedPlacementForLayout() {
        val request = savedPlacement ?: return
        val participant = request.layoutParticipant ?: return
        request.layoutParticipant = null
        val requestedTop = request.requestedTop ?: return
        if (!request.trackDiagrams || request.generation != generation || request.revision != placementRevision ||
            request.documentKey != bound?.documentKey || starts.getOrNull(request.index) != request.start ||
            bound?.active != true || bound?.searching == true ||
            width <= paddingLeft + paddingRight || height <= paddingTop + paddingBottom) return
        val index = participant.holder.bindingAdapterPosition
        if (index == request.index || index !in chunks.indices ||
            participant !in request.participants.orEmpty() || participant.holder.itemView.parent !== this ||
            participant.holder.diagram !== participant.row || !participant.row.isAttachedToWindow ||
            starts[index] != participant.start) return
        // This token records delivered geometry; appearance can clear pixels while retaining accepted bounds.
        // Anchor in this native layout before upstream growth can recycle the already visible target.
        // No native scroll command is left queued by the asynchronous completion callback.
        layout.scrollToPositionWithOffset(request.index, requestedTop)
    }

    private fun settleSavedPlacement(request: SavedPlacement) {
        if (savedPlacement !== request) return
        if (request.generation != generation || request.revision != placementRevision ||
            request.documentKey != bound?.documentKey || starts.getOrNull(request.index) != request.start ||
            request.trackDiagrams && (bound?.active != true || bound?.searching == true)) {
            retireSavedPlacement()
            return
        }
        if (isComputingLayout || isLayoutRequested || hasPendingAdapterUpdates() || request.correctionPending ||
            width <= paddingLeft + paddingRight || height <= paddingTop + paddingBottom) return
        if (request.participants == null) {
            // Capture only this initial settled layout's mounted work. Later/offscreen rows never extend the request.
            request.participants = mutableListOf<DiagramPlacementParticipant>().also { participants ->
                if (request.trackDiagrams) for (childIndex in 0 until childCount) {
                    val holder = getChildViewHolder(getChildAt(childIndex)) as? Holder ?: continue
                    val index = holder.bindingAdapterPosition
                    val row = holder.diagram ?: continue
                    if (index in chunks.indices && row.isAttachedToWindow && !row.geometrySettled)
                        starts.getOrNull(index)?.let { participants += DiagramPlacementParticipant(holder, row, it) }
                }
            }
        }
        val participants = requireNotNull(request.participants)
        if (!request.trailingChecked && request.requestedTop != null) {
            layout.findViewByPosition(request.index)?.let { target ->
                request.trailingChecked = true
                val actualTop = layout.getDecoratedTop(target) -
                    (target.layoutParams as LayoutParams).topMargin - paddingTop
                // Only initial trailing work can release a measured end clamp. Never discover more rows.
                if (actualTop <= requireNotNull(request.requestedTop))
                    participants.removeAll { it.holder.bindingAdapterPosition > request.index }
            }
        }
        val changed = participants.removeAll { participant ->
            val index = participant.holder.bindingAdapterPosition
            val retired = participant.holder.itemView.parent !== this || !participant.row.isAttachedToWindow ||
                participant.holder.diagram !== participant.row || starts.getOrNull(index) != participant.start
            retired || participant.row.geometrySettled && !participant.row.isLayoutRequested &&
                !participant.holder.itemView.isLayoutRequested
        }
        if (changed) {
            request.needsCorrection = true
            request.remountAttempted = false
        }
        if (request.needsCorrection) {
            request.needsCorrection = false
            tracePlacement(DiagramRowLifecycleTrace.PlacementEvent.PRE_DRAW, request.index, request.saved)
            // A request made in pre-draw commits on the following onLayout, not at callback delivery.
            val requestedTop = adjustSavedPlacement(request.index, request.saved)
            if (requestedTop != null) {
                request.requestedTop = requestedTop
                request.correctionPending = true
                postInvalidateOnAnimation()
                return
            }
            if (!request.remountAttempted) {
                // Growth can detach the target. Mount it once, then use its actual line/row geometry.
                request.remountAttempted = true
                request.requestedTop = null
                request.needsCorrection = true
                request.correctionPending = true
                layout.scrollToPositionWithOffset(request.index, 0)
                postInvalidateOnAnimation()
                return
            }
        }
        if (participants.isEmpty()) {
            val horizontalProjection = chunks[request.index].block?.usesHorizontalReader == true &&
                (diagrams[request.start] == null || request.start in sourceDiagrams || request.start in searchDiagrams)
            // Keep the existing revision-gated horizontal projection callback independent.
            retireSavedPlacement(clearPending = !horizontalProjection)
        }
    }

    private fun adjustSavedPlacement(index: Int, saved: TextPosition): Int? {
        val holder = findViewHolderForAdapterPosition(index) as? Holder
        val view = holder?.text
        val lineLayout = view?.layout
        if (holder?.diagram?.showsImage == true) {
            val diagram = diagrams[chunks[index].start]
            val fraction = if (diagram != null && saved.offset > diagram.start)
                ((saved.offset - diagram.start).toFloat() / (diagram.end - diagram.start).coerceAtLeast(1)).coerceIn(0f, 1f)
            else saved.fraction
            val requestedTop = -(fraction * holder.itemView.height).toInt()
            tracePlacement(DiagramRowLifecycleTrace.PlacementEvent.ADJUST_REQUEST, index, saved, requestedTop, true)
            layout.scrollToPositionWithOffset(index, requestedTop)
            return requestedTop
        } else if (holder != null && view != null && lineLayout != null && lineLayout.lineCount > 0) {
            val sourceOffset = (saved.offset - chunks[index].start).coerceAtLeast(0)
            val local = (holder.projection?.projection?.displayGlyph(sourceOffset) ?: sourceOffset).coerceIn(0, view.text.length)
            val line = lineLayout.getLineForOffset(local)
            val height = lineLayout.getLineBottom(line) - lineLayout.getLineTop(line)
            val requestedTop = -textTop(holder) - view.paddingTop - lineLayout.getLineTop(line) - (saved.fraction * height).toInt()
            tracePlacement(DiagramRowLifecycleTrace.PlacementEvent.ADJUST_REQUEST, index, saved, requestedTop, true)
            layout.scrollToPositionWithOffset(index, requestedTop)
            return requestedTop
        }
        return null
    }

    private fun onTableProjectionReady(index: Int, revision: Long) {
        if (revision != placementRevision) return
        diagramToggleCapture?.takeIf { it.revision == revision && starts.getOrNull(index) == it.start }?.let {
            // Image/source completion can change row height after the first bind.
            captureDiagramToggleAfterLayout(it, completed = true)
        }
        val pending = pendingPlacement ?: return
        if (pending.first != index) return
        // The content callback precedes re-restoration; it does not certify settled geometry.
        pending.second?.let { tracePlacement(DiagramRowLifecycleTrace.PlacementEvent.CONTENT_READY, index, it) }
        savedPlacement?.let {
            it.needsCorrection = true
            it.remountAttempted = false
            postInvalidateOnAnimation()
            return
        }
        pendingPlacement = null
        val saved = pending.second
        if (saved != null) restorePosition(saved)
        else matches.getOrNull(selected)?.let(::reveal)
    }

    private fun settledPauseDiagramPosition(): TextPosition? {
        if (restoring || savedPlacement != null || pendingPlacement != null || isLayoutRequested ||
            scrollState != SCROLL_STATE_IDLE || selectionOwnsTouch || scaleDetector.isInProgress || zoomAnimator != null ||
            prepare?.isActive == true || searchJob?.isActive == true || pendingMatchOffset != null || searchRevealPending ||
            !isShown || windowVisibility != View.VISIBLE) return null
        val index = layout.findFirstVisibleItemPosition()
        if (index !in chunks.indices || !hasSettledMountedDiagram(index)) return null
        val holder = findViewHolderForAdapterPosition(index) as? Holder ?: return null
        val row = holder.diagram ?: return null
        if (diagramPresentationCheck(row) != DiagramRowLifecycleTrace.RetentionReason.ELIGIBLE) return null
        // Keep an already exact projection instead of round-tripping its floating-point fraction.
        if (position.offset == chunks[index].start &&
            paddingTop - (position.fraction * row.height).toInt() == row.top) return position
        // This is local resume state, including a settled bottom clamp, never a model write.
        return capturedDiagramPosition(index, holder)
    }

    private fun capturedDiagramPosition(index: Int, holder: Holder): TextPosition =
        position.copy(offset = chunks[index].start,
            fraction = ((paddingTop - holder.itemView.top).toFloat() / holder.itemView.height.coerceAtLeast(1)).coerceIn(0f, 1f))

    private fun capturePosition() {
        if (savedPlacement != null) return
        val index = layout.findFirstVisibleItemPosition()
        if (index !in chunks.indices) return
        val holder = findViewHolderForAdapterPosition(index) as? Holder ?: return
        if (holder.diagram?.showsImage == true) {
            position = capturedDiagramPosition(index, holder)
            bound?.let { callbacks.onPosition(it.documentKey, position) }
            return
        }
        val view = holder.text
        val lineLayout = view.layout ?: return
        if (lineLayout.lineCount == 0) return
        val y = (paddingTop - holder.itemView.top - textTop(holder) - view.paddingTop).coerceAtLeast(0)
        val line = lineLayout.getLineForVertical(y)
        val height = (lineLayout.getLineBottom(line) - lineLayout.getLineTop(line)).coerceAtLeast(1)
        val displayOffset = lineLayout.getLineStart(line)
        val sourceOffset = holder.projection?.projection?.sourceBoundary(displayOffset) ?: displayOffset
        position = position.copy(offset = chunks[index].start + sourceOffset,
            fraction = ((y - lineLayout.getLineTop(line)).toFloat() / height).coerceIn(0f, 1f))
        bound?.let { callbacks.onPosition(it.documentKey, position) }
    }

    private val tableGroups = LinkedHashMap<Int, NativeTableScrollGroup>(16, .75f, true)
    private val codeGroupWidths = LinkedHashMap<Int, Deferred<Int>>(16, .75f, true)

    /** A saved horizontal glyph belongs to its authored block, independently of the visible row. */
    private fun horizontalChunk(groupStart: Int, kind: MarkdownKind, saved: TextPosition): ReaderTextChunk? {
        if (saved.horizontalOffset < 0 || sourceChunks.isEmpty()) return null
        var first = 0
        var last = sourceChunks.lastIndex
        while (first <= last) {
            val middle = (first + last).ushr(1)
            if (sourceChunks[middle].start <= saved.horizontalOffset) first = middle + 1 else last = middle - 1
        }
        val chunk = sourceChunks.getOrNull(last) ?: return null
        return chunk.takeIf { it.block?.horizontalGroupStart == groupStart && it.block.kind == kind &&
            saved.horizontalOffset <= it.start + it.text.length }
    }

    /** Share one cancellable scan per authored CODE block and zoom generation, never one per row. */
    private fun codeGroupWidth(groupStart: Int, paint: TextPaint, padding: Int): Deferred<Int> =
        codeGroupWidths.getOrPut(groupStart) {
            val input = sourceChunks
            scope.async(Dispatchers.Default) {
                var width = 1
                var first = 0
                var last = input.size
                while (first < last) {
                    val middle = (first + last).ushr(1)
                    if (input[middle].start < groupStart) first = middle + 1 else last = middle
                }
                for (index in first until input.size) {
                    coroutineContext.ensureActive()
                    val chunk = input[index]
                    if (chunk.block?.horizontalGroupStart != groupStart || chunk.block.kind != MarkdownKind.CODE) break
                    val visible = visibleTextChunk(chunk.text, index == input.lastIndex)
                    width = maxOf(width, kotlin.math.ceil(android.text.Layout.getDesiredWidth(visible, paint)).toInt()
                        .coerceIn(1, (8192 - padding).coerceAtLeast(1)))
                }
                coroutineContext.ensureActive()
                width + padding
            }
        }

    private fun projectHorizontalStyles(projected: NativeTableProjection, styled: Spanned, length: Int) {
        styled.getSpans(0, styled.length, Any::class.java).forEach { span ->
            val start = styled.getSpanStart(span).coerceIn(0, length)
            val end = styled.getSpanEnd(span).coerceIn(start, length)
            if (start < end) {
                val range = projected.projection.displayRange(start, end)
                projected.display.setSpan(span, range.first, range.last + 1, styled.getSpanFlags(span))
            }
        }
    }
    private var tableWarningGeneration = -1L

    private fun trimTableGroups() {
        val measured = codeGroupWidths.entries.iterator()
        while (codeGroupWidths.size > 32 && measured.hasNext()) {
            val entry = measured.next()
            if (tableGroups[entry.key]?.isMounted() != true) {
                entry.value.cancel()
                measured.remove()
            }
        }
        val iterator = tableGroups.entries.iterator()
        while (tableGroups.size > 32 && iterator.hasNext()) {
            val group = iterator.next().value
            if (!group.isMounted()) {
                group.clear()
                iterator.remove()
            }
        }
    }

    /** Bound the existing document shader, including the flat fill before its async paint is ready.
     * No new texture is made; canonical 64px texels are sampled only when paper/color changes.
     */
    private fun bindDocumentIndicatorSurface(paper: Int, roughness: Int) {
        val amount = roughness.coerceIn(0, 100)
        if (indicatorPaper == paper && indicatorRoughness == amount) return
        indicatorPaper = paper
        indicatorRoughness = amount
        var darkest = paper
        var lightest = paper
        if (amount > 0 && paper ushr 24 == 255) {
            for (y in 0 until 64) for (x in 0 until 64) {
                val pixel = PaperTexture.pixel(paper, x, y, amount, paper)
                // PaperTexture offsets all three channels together: numeric RGB order is monotone.
                if ((pixel and 0x00ffffff) < (darkest and 0x00ffffff)) darkest = pixel
                if ((pixel and 0x00ffffff) > (lightest and 0x00ffffff)) lightest = pixel
            }
        }
        documentIndicatorSurface = textSurfaceRange(darkest, lightest)
        horizontalRows.forEach(::bindHorizontalIndicator)
        diagramRows.forEach { it.bindDocumentUnderlay(documentIndicatorSurface) }
    }

    private fun bindHorizontalIndicator(holder: Holder) {
        val scroll = holder.scroll ?: return
        val style = ReverbDesign.appearance.scrollIndicator
        val bottom = style.horizontalContentGutterPx(scroll.resources.displayMetrics.density)
        if (scroll.paddingBottom != bottom)
            scroll.setPadding(scroll.paddingLeft, scroll.paddingTop, scroll.paddingRight, bottom)
        scroll.bindIndicator(appControls, style)
        scroll.bindIndicatorUnderlay(documentIndicatorSurface,
            (scroll.background as? GradientDrawable)?.color?.defaultColor ?: Color.TRANSPARENT)
    }

    private fun readerTextPalette(content: Int = ink) = ControlPalette(
        surface = background, raised = background, content = content, muted = content,
        accent = content, onAccent = background, selection = (ink and 0x00ffffff) or 0x1a000000,
        outline = (ink and 0x00ffffff) or 0x40000000,
    )

    private fun diagramSession(key: Long?): app.smallthingz.alldoc.engine.NativeDiagramRenderSession {
        check(bound?.documentKey == key) { "Diagram document changed" }
        return bound?.nativeDiagramSession ?: nativeDiagrams ?: app.smallthingz.alldoc.engine.NativeDiagramRenderSession(context)
            .also { nativeDiagrams = it }
    }

    private inner class Rows : Adapter<Holder>() {
        override fun getItemViewType(position: Int): Int {
            val chunk = chunks[position]
            if (diagrams.containsKey(chunk.start)) return 2
            return if (chunk.block?.usesHorizontalReader == true) 1 else 0
        }
        override fun getItemCount() = chunks.size
        override fun onViewRecycled(holder: Holder) {
            horizontalRows.remove(holder)
            selection.unbindRow(holder.text)
            holder.job?.cancel()
            holder.job = null
            holder.diagram?.let { selection.unbindImage(it.selectionImage); it.release(); diagramRows.remove(it) }
            holder.scroll?.let { holder.group?.detach(it) }
            holder.group = null
            holder.projection = null
            holder.text.error = null
            ViewCompat.setStateDescription(holder.text, null)
            trimTableGroups()
            super.onViewRecycled(holder)
        }
        override fun onViewDetachedFromWindow(holder: Holder) {
            selection.unbindRow(holder.text)
            super.onViewDetachedFromWindow(holder)
        }
        override fun onViewAttachedToWindow(holder: Holder) {
            super.onViewAttachedToWindow(holder)
            bindHorizontalIndicator(holder)
            holder.diagram?.applyAppPalette(appControls)
            holder.diagram?.bindDocumentUnderlay(documentIndicatorSurface)
            val index = holder.bindingAdapterPosition
            if (index !in chunks.indices || holder.diagram?.showsImage == true) return
            val chunk = chunks[index]
            val visible = visibleReaderTextChunk(chunk, index == chunks.lastIndex)
            if (visible.isEmpty() && chunk.hasGeneratedProseSeparator) return
            if (chunk.start > source.length - visible.length ||
                !source.regionMatches(chunk.start, visible, 0, visible.length)) return
            val projection = holder.projection?.projection
            if (holder.text.text.toString() != (projection?.displayText ?: visible)) return
            selection.bindRow(holder.text, chunk.start, visible.length, projection,
                chunk.block?.takeIf { it.kind == MarkdownKind.LIST_ITEM }?.marker?.takeIf { it.isNotEmpty() })
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val text = nativeView(parent.context, { ReaderSelectionText(it, readerTextPalette(), NativeTextStyle(16f, 24f)) }) {
                movementMethod = LinkMovementMethod.getInstance()
                includeFontPadding = false
                val pad = context.readerDp(22)
                setPadding(pad, 0, pad, 0)
                layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            }
            if (viewType == 0) return Holder(text, text, null)
            val scroll = nativeView(parent.context, ::NativeScrollIndicatorHorizontalScrollView) {
                clipIndicatorContentToBottomPadding = true
                addView(text, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            if (viewType == 2) {
                val diagram = NativeMarkdownDiagramRow(parent.context, scope, scroll, renderDiagram).apply {
                    nativeSession = ::diagramSession
                    // The row owns the reader width; only its image and source scroll horizontally.
                    layoutParams = RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                }
                diagram.applyAppPalette(appControls)
                diagram.bindDocumentUnderlay(documentIndicatorSurface)
                diagramRows += diagram
                return Holder(diagram, text, scroll, diagram).also(::bindHorizontalIndicator)
            }
            scroll.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = context.readerDp(22)
                marginEnd = context.readerDp(22)
            }
            return Holder(scroll, text, scroll).also(::bindHorizontalIndicator)
        }
        override fun onBindViewHolder(holder: Holder, index: Int) {
            if (holder.scroll != null) horizontalRows += holder
            bindHorizontalIndicator(holder)
            selection.unbindRow(holder.text)
            holder.job?.cancel()
            holder.scroll?.let { scroll -> holder.group?.detach(scroll) }
            holder.group = null
            holder.projection = null
            val chunk = chunks[index]
            val visible = visibleReaderTextChunk(chunk, index == chunks.lastIndex)
            val separatorOnly = visible.isEmpty() && chunk.hasGeneratedProseSeparator
            holder.text.importantForAccessibility = if (separatorOnly) View.IMPORTANT_FOR_ACCESSIBILITY_NO
                else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            val rowHeight = if (separatorOnly) 0 else LayoutParams.WRAP_CONTENT
            val gap = kotlin.math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,
                readerMarkdownSpacingAfterSp(chunk) * position.zoom, resources.displayMetrics)).toInt()
            val rowParams = holder.itemView.layoutParams as LayoutParams
            if (rowParams.height != rowHeight || rowParams.bottomMargin != gap) {
                rowParams.height = rowHeight
                rowParams.bottomMargin = gap
                holder.itemView.layoutParams = rowParams
            }
            val documentKey = bound?.documentKey
            val diagram = diagrams[chunk.start]
            if (diagram != null && holder.diagram != null) {
                diagramRows += holder.diagram
                val ticket = generation
                val placement = placementRevision
                holder.diagram.lifecycleTrace = diagramTrace
                holder.diagram.lifecycleGeneration = generation
                holder.diagram.labelInputEnabled = bound?.let { it.active && !it.searching } == true
                holder.diagram.applyAppPalette(appControls)
                holder.diagram.bindDocumentUnderlay(documentIndicatorSurface)
                holder.diagram.bind(documentKey, diagram,
                    diagram.start in sourceDiagrams || diagram.start in searchDiagrams, diagram.start in searchDiagrams,
                    position.zoom, ink, background, bound?.active == true, bound?.settings ?: ThemeSettings(),
                    onToggle = { if (ticket == generation && bound?.documentKey == documentKey) toggleDiagram(diagram.start) },
                    onReady = {
                        if (ticket == generation && holder.bindingAdapterPosition == index && starts.getOrNull(index) == diagram.start) {
                            // Saved geometry belongs to the current request, even if this row predates its revision.
                            savedPlacement?.takeIf { it.generation == ticket }?.let { request ->
                                val participant = request.participants?.firstOrNull {
                                    it.holder === holder && it.row === holder.diagram && it.start == diagram.start
                                }
                                if (participant != null && request.requestedTop != null && index != request.index &&
                                    (index < request.index || request.trailingChecked)) request.layoutParticipant = participant
                                if (index <= request.index || participant != null) postInvalidateOnAnimation()
                            }
                            onTableProjectionReady(index, placement)
                        }
                    })
                if (holder.diagram.showsImage) {
                    if (renderDiagram == null) selection.bindImage(holder.diagram.selectionImage, diagram.start)
                    holder.text.text = ""
                    return
                }
                selection.unbindImage(holder.diagram.selectionImage)
            }
            val kind = chunk.block?.kind
            val (textSize, lineHeight) = when (kind) {
                MarkdownKind.HEADING -> when (chunk.block?.level) {
                    1 -> 30f to 36f
                    2 -> 28f to 36f
                    3 -> 24f to 30f
                    else -> 20f to 26f
                }
                MarkdownKind.CODE, MarkdownKind.TABLE -> 14f to 20f
                else -> 16f to 24f
            }
            val innerInset = context.readerDp(if (holder.scroll == null) 22 else 10)
            holder.text.setPadding(innerInset, 0, innerInset, 0)
            holder.text.foreground = if (kind == MarkdownKind.RULE) SectionRuleDrawable(holder.text, ink) else null
            holder.text.contentDescription = if (kind == MarkdownKind.RULE) "Section break" else null
            holder.text.error = null
            ViewCompat.setStateDescription(holder.text, null)
            holder.scroll?.background = GradientDrawable().apply {
                cornerRadius = context.readerDp(4).toFloat()
                setColor((ink and 0x00ffffff) or 0x0f000000)
            }
            bindHorizontalIndicator(holder)
            holder.text.applyPalette(readerTextPalette(if (kind == MarkdownKind.RULE) Color.TRANSPARENT else ink))
            holder.text.applyStyle(NativeTextStyle(textSize * position.zoom, lineHeight * position.zoom,
                weight = if (kind == MarkdownKind.HEADING) 700 else 400))
            if (kind == MarkdownKind.CODE || kind == MarkdownKind.TABLE) {
                // NativeTextStyle currently owns sans typography; document code has its own family.
                holder.text.typeface = Typeface.MONOSPACE
                holder.text.setLineHeight(kotlin.math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,
                    lineHeight * position.zoom, resources.displayMetrics)).toInt())
            }
            val available = width - paddingLeft - paddingRight - holder.text.paddingLeft - holder.text.paddingRight
            val maxMargin = if (available > 0)
                (available - (64 * resources.displayMetrics.density).toInt().coerceAtMost(available / 2)).coerceAtLeast(1)
            else Int.MAX_VALUE
            val text = nativeMarkdownText(chunk.block, visible, ink,
                holder.text.textSize, maxMargin,
                resources.displayMetrics.density) { target ->
                if (documentKey != null && bound?.documentKey == documentKey && bound?.active == true)
                    callbacks.onLink(documentKey, target)
            }
            val firstCandidate = (chunk.start - query.length + 1).coerceAtLeast(0)
            val found = matches.binarySearch(firstCandidate)
            val firstMatch = if (found >= 0) found else -found - 1
            val selectedFill = 0xffffc857.toInt()
            val selectedInk = if (selected >= 0) DocumentColors.contrastingInk(ink, selectedFill) else ink
            for (matchIndex in firstMatch until matches.size) {
                val match = matches[matchIndex]
                if (match >= chunk.start + visible.length) break
                val start = (match - chunk.start).coerceAtLeast(0)
                val end = (match + query.length - chunk.start).coerceAtMost(visible.length)
                if (start < end) {
                    val current = selected >= 0 && matches[selected] == match
                    text.setSpan(BackgroundColorSpan(if (current) selectedFill else 0x66ffc857), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    if (current) text.setSpan(ForegroundColorSpan(selectedInk), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            holder.text.isAccessibilityHeading = kind == MarkdownKind.HEADING && !separatorOnly
            // The shared authored width below keeps ordinary code lines unwrapped. A bounded
            // layout also aligns short RTL paragraphs; TextView's VERY_WIDE mode cannot do that.
            holder.text.setHorizontallyScrolling(false)
            holder.text.setText(text, TextView.BufferType.SPANNABLE)
            if (!separatorOnly && chunk.start <= source.length - visible.length &&
                source.regionMatches(chunk.start, visible, 0, visible.length))
                selection.bindRow(holder.text, chunk.start, visible.length,
                    accessibilityMarker = chunk.block?.takeIf { it.kind == MarkdownKind.LIST_ITEM }?.marker?.takeIf { it.isNotEmpty() })
            val block = chunk.block
            val doc = markdown
            val scroll = holder.scroll
            if (block != null && doc != null && scroll != null) {
                val ticket = generation
                val placement = placementRevision
                val paint = TextPaint(holder.text.paint)
                val group = tableGroups.getOrPut(block.horizontalGroupStart) {
                    NativeTableScrollGroup { scroller, x ->
                        retireSavedPlacement()
                        placementRevision++
                        pendingPlacement = null
                        val activeHolder = findContainingViewHolder(scroller) as? Holder
                        val viewLayout = activeHolder?.text?.layout
                        val projection = activeHolder?.projection
                        if (viewLayout != null && projection != null) {
                            position = projection.capture(viewLayout, x.toFloat() - (activeHolder?.text?.paddingLeft ?: 0), 0f, position)
                            bound?.let { callbacks.onPosition(it.documentKey, position) }
                        } else if (viewLayout != null && activeHolder != null) {
                            val activeIndex = activeHolder.bindingAdapterPosition
                            if (activeIndex in chunks.indices && chunks[activeIndex].block?.kind == MarkdownKind.CODE) {
                                val activeChunk = chunks[activeIndex]
                                position = NativeHorizontalAnchor.capture(viewLayout, activeChunk.start, x.toFloat() - activeHolder.text.paddingLeft,
                                    position.offset - activeChunk.start, position)
                                bound?.let { callbacks.onPosition(it.documentKey, position) }
                            }
                        }
                    }
                }
                holder.group = group
                group.attach(scroll)
                trimTableGroups()
                val saved = position
                val anchor = horizontalChunk(block.horizontalGroupStart, block.kind, saved)
                val padding = holder.text.paddingLeft + holder.text.paddingRight
                val textDirection = NativeHorizontalAnchor.direction(holder.text.textDirection, holder.text.layoutDirection)
                val breakStrategy = holder.text.breakStrategy
                val hyphenationFrequency = holder.text.hyphenationFrequency
                val contentLimit = (8192 - padding).coerceAtLeast(32)
                val lastSourceStart = sourceChunks.lastOrNull()?.start
                if (block.kind == MarkdownKind.CODE) {
                    val measuredWidth = codeGroupWidth(block.horizontalGroupStart, paint, padding)
                    val outerMargins = if (holder.diagram == null) 2 * context.readerDp(22) else 0
                    val viewportWidth = (this@NativeReaderTextView.width - paddingLeft - paddingRight - outerMargins)
                        .coerceIn(1, 8192)
                    holder.job = scope.launch {
                        val restored = withContext(Dispatchers.Default) {
                            val outerWidth = maxOf(measuredWidth.await(), viewportWidth)
                            coroutineContext.ensureActive()
                            val x = anchor?.takeIf { it.start != chunk.start }?.let { sibling ->
                                val value = visibleTextChunk(sibling.text, sibling.start == lastSourceStart)
                                val styled = nativeMarkdownText(sibling.block, value, ink, paint.textSize, maxMargin) {}
                                val measured = NativeHorizontalAnchor.layout(styled, paint,
                                    (outerWidth - padding).coerceAtLeast(1), textDirection, breakStrategy, hyphenationFrequency)
                                coroutineContext.ensureActive()
                                NativeHorizontalAnchor.restore(measured, sibling.start, saved)
                            }
                            outerWidth to x
                        }
                        if (ticket != generation || holder.bindingAdapterPosition != index || holder.group !== group) return@launch
                        group.expandWidth(restored.first)
                        trimTableGroups()
                        holder.text.doOnPreDraw {
                            if (ticket == generation && placement == placementRevision && holder.bindingAdapterPosition == index && holder.group === group) {
                                holder.text.layout?.let { measured ->
                                    (NativeHorizontalAnchor.restore(measured, chunk.start, saved) ?: restored.second)
                                        ?.let { group.restore(it + holder.text.paddingLeft) }
                                }
                                onTableProjectionReady(index, placement)
                            }
                        }
                    }
                    return
                }
                holder.job = scope.launch {
                    val result = withContext(Dispatchers.Default) {
                        val jobContext = coroutineContext
                        try {
                            // horizontalChunk admits only this authored group. Both fragments use this bind's paint and limit.
                            val check = { jobContext.ensureActive() }
                            val columns = NativeTableProjection.measureColumns(doc, block.horizontalGroupStart, paint, contentLimit, check)
                            val projected = NativeTableProjection.project(doc, block, paint, columns,
                                chunk.start, chunk.start + visible.length, check)
                            val x = anchor?.takeIf { it.start != chunk.start }?.let { sibling ->
                                val value = visibleTextChunk(sibling.text, sibling.start == lastSourceStart)
                                val remote = NativeTableProjection.project(doc, requireNotNull(sibling.block), paint, columns,
                                    sibling.start, sibling.start + value.length, check)
                                val styled = nativeMarkdownText(sibling.block, value, ink, paint.textSize, maxMargin) {}
                                projectHorizontalStyles(remote, styled, value.length)
                                jobContext.ensureActive()
                                val measured = NativeHorizontalAnchor.layout(remote.display, paint, remote.width,
                                    textDirection, breakStrategy, hyphenationFrequency)
                                jobContext.ensureActive()
                                remote.restore(measured, saved)
                            }
                            projected to x
                        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                        catch (_: IllegalArgumentException) { null }
                    }
                    if (ticket != generation || holder.bindingAdapterPosition != index || holder.group !== group) return@launch
                    val projected = result?.first
                    if (projected == null) {
                        val warning = "Table shown as plain text because its layout could not be rendered."
                        holder.text.error = warning
                        ViewCompat.setStateDescription(holder.text, warning)
                        if (tableWarningGeneration != ticket) {
                            tableWarningGeneration = ticket
                            Toast.makeText(context, warning, Toast.LENGTH_LONG).show()
                        }
                        return@launch
                    }
                    holder.projection = projected
                    projectHorizontalStyles(projected, text, visible.length)
                    holder.text.layoutParams = holder.text.layoutParams.apply { width = projected.width + padding }
                    group.expandWidth(projected.width + padding)
                    holder.text.setText(projected.display, TextView.BufferType.SPANNABLE)
                    if (holder.itemView.isAttachedToWindow)
                        selection.bindRow(holder.text, chunk.start, visible.length, projected.projection)
                    holder.text.doOnPreDraw {
                        if (ticket == generation && holder.bindingAdapterPosition == index && holder.projection === projected && holder.group === group) {
                            if (placement == placementRevision) holder.text.layout?.let { measured ->
                                (projected.restore(measured, saved) ?: result?.second)
                                    ?.let { group.restore(it + holder.text.paddingLeft) }
                            }
                            onTableProjectionReady(index, placement)
                        }
                    }
                }
            }
        }
    }
    private class Holder(view: View, val text: NativeText, val scroll: NativeScrollIndicatorHorizontalScrollView?, val diagram: NativeMarkdownDiagramRow? = null) : ViewHolder(view) {
        var job: Job? = null
        var group: NativeTableScrollGroup? = null
        var projection: NativeTableProjection? = null
    }
}

/** A foreground decoration keeps the shared text component and all canonical source code units. */
private class SectionRuleDrawable(private val text: TextView, ink: Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = (ink and 0x00ffffff) or 0x40000000
        strokeWidth = text.resources.displayMetrics.density
    }
    override fun draw(canvas: Canvas) {
        val y = text.height / 3f
        canvas.drawLine(text.paddingLeft.toFloat(), y, (text.width - text.paddingRight).toFloat(), y, paint)
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
    @Suppress("DEPRECATION")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
