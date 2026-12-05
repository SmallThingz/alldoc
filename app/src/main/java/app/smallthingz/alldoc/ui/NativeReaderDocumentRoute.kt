package app.smallthingz.alldoc.ui

import android.content.Intent
import android.content.ActivityNotFoundException
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.net.Uri
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Bundle
import android.view.Gravity
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.core.TexSource
import app.smallthingz.alldoc.engine.WorkbookInfo
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.fonts.DocumentFontSettingsAdapter
import app.smallthingz.alldoc.fonts.DocumentFontMatch
import app.smallthingz.alldoc.fonts.DocumentFontReportStatus
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import smallthingz.ui.components.NativeColorScheme
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.alldoc.AllDocStatusViewport
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.controls.textSurfaceForeground
import smallthingz.ui.dsl.nativeView
import smallthingz.ui.reverb.ReverbDesign

/** Owns the document surfaces and rejects callbacks from displaced documents. */
internal class NativeReaderDocumentRoute(
    private val activity: ComponentActivity,
    private val model: ReaderModel,
    private val onHome: (Long) -> Unit,
    private val onPanel: (String) -> Unit,
    private val onShare: (Long) -> Unit,
    private val onEdit: ((Long) -> Unit)? = null,
    private val launchLink: (Intent) -> Unit = { activity.startActivity(it) },
    private val documentFonts: DocumentFontSettingsAdapter? = null,
    private val onFonts: ((Long) -> Unit)? = null,
) : NativeReaderRoute {
    private data class PresentationRunway(val fit: ReaderSelectionToolbarInsets, val imeBottom: Int)
    private var presentationRunway: PresentationRunway? = null
    private var presentationFitTop = 0
    private var presentationFitBottom = 0
    private val presentationPageBounds = Rect()
    private val presentationBoundsScratch = Rect()
    private var rootMeasureWidth = 0
    private var rootMeasureHeight = 0
    private var presentationBandOwner: Long? = null
    private var presentationInputOwner: Long? = null
    private var pagesBoundIdentity: Long? = null
    private var pagesRootSelectionInsets = ReaderSelectionToolbarInsets()
    private val presentationBandTaps: GestureDetector by lazy {
        GestureDetector(activity, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(event: MotionEvent) = true
            override fun onSingleTapUp(event: MotionEvent): Boolean = surface.performClick()
        }).apply { setOnDoubleTapListener(null) }
    }
    private val root = nativeView(activity, { context -> object : FrameLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            // ReaderHost mounts routes MATCH_PARENT: use this traversal's root bounds
            // before measuring the weighted document/Notes panes.
            rootMeasureWidth = MeasureSpec.getSize(widthMeasureSpec)
            rootMeasureHeight = MeasureSpec.getSize(heightMeasureSpec)
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
        override fun onRtlPropertiesChanged(layoutDirection: Int) {
            super.onRtlPropertiesChanged(layoutDirection)
            post { syncReadingDirection() }
        }
        override fun dispatchDraw(canvas: Canvas) {
            if (currentSurface === worksheet && transitionOld == null && allowed(identity)) {
                val upper = chrome.worksheetUpperFrame(drawingTime)
                worksheet.applyUpperChromeFrame(this, upper.exposure, upper.running, upper.coveredBottom, safeTop)
                // Re-record both siblings on the existing fade's frames. There is no
                // separate motion clock or callback that outlives the chrome animation.
                if (upper.running) postInvalidateOnAnimation()
            }
            super.dispatchDraw(canvas)
        }
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            val handled = transitionOld != null || super.dispatchTouchEvent(event)
            // Controls get normal first refusal. A matching page DOWN has already claimed
            // its continuation; a DOWN taken by another view leaves it pending here.
            if (event.actionMasked == MotionEvent.ACTION_DOWN) pages.cancelPendingPresentationBandTap()
            return handled
        }
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (transitionOld != null) { readingEscape = null; return true }
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_TAB &&
                !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed &&
                revealForKeyboard(event.isShiftPressed)) return true
            // Selection, Find and focused child controls keep their existing Escape priority.
            val handled = super.dispatchKeyEvent(event)
            return if (event.keyCode == KeyEvent.KEYCODE_ESCAPE) handleReadingEscape(event, handled) else handled
        }
        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            if (!hasWindowFocus) {
                readingEscape = null
                retirePresentationBandInput()
                chrome.cancelSearchFocusReturn()
            }
        }
    } })
    override val view: View get() = root
    private val content = nativeView(activity, ::LinearLayout) {
        orientation = LinearLayout.VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        // These are document/notes panes, not baseline-aligned text. In landscape, baseline
        // measurement would first lay out the weighted reader at an unconstrained width.
        isBaselineAligned = false
    }
    private val surface: FrameLayout = nativeView(activity, { context -> object : FrameLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            if (pages.parent === this) {
                val width = MeasureSpec.getSize(widthMeasureSpec)
                val height = MeasureSpec.getSize(heightMeasureSpec)
                // Surface remains the first child of the explicitly LTR content row/column;
                // Notes changes its size, not its origin. Layout below also reconciles the
                // actual child rectangle before selection controls can draw.
                val origin = presentationBoundsScratch
                origin.setEmpty()
                root.offsetDescendantRectToMyCoords(this, origin)
                // A traversal can run between inset delivery and its posted render.
                // Both D and F must come from the same published inset snapshot.
                val runway = presentationRunway
                val requested = runway?.fit
                val horizontal = (width - 1).coerceAtLeast(0)
                val vertical = (height - 1).coerceAtLeast(0)
                // Notes already bounds the surface. Exclude only the IME overlap with
                // this pane, including when portrait Notes ends the pane above the IME.
                val paneBottom = runway?.let {
                    (origin.top + height - (rootMeasureHeight - it.imeBottom)).coerceIn(0, vertical)
                } ?: 0
                val fitVertical = vertical - paneBottom
                val left = requested?.let { (it.left - origin.left).coerceIn(0, horizontal) } ?: 0
                val fitTop = requested?.let { (it.top - origin.top).coerceIn(0, fitVertical) } ?: 0
                val right = requested?.let {
                    (origin.left + width - (rootMeasureWidth - it.right)).coerceIn(0, horizontal - left)
                } ?: 0
                val fitBottom = requested?.let {
                    (origin.top + height - paneBottom - (rootMeasureHeight - it.bottom)).coerceIn(0, fitVertical - fitTop)
                } ?: 0
                (pages.layoutParams as LayoutParams).setMargins(left, 0, right, paneBottom)
                if (fitTop != presentationFitTop || fitBottom != presentationFitBottom) presentationBandOwner = null
                presentationFitTop = fitTop
                presentationFitBottom = fitBottom
                pages.setPresentationFitInsets(fitTop, fitBottom)
                val boundsLeft = origin.left + left
                val boundsTop = origin.top
                val boundsRight = origin.left + width - right
                val boundsBottom = origin.top + height - paneBottom
                if (presentationPageBounds.left != boundsLeft || presentationPageBounds.top != boundsTop ||
                    presentationPageBounds.right != boundsRight || presentationPageBounds.bottom != boundsBottom) {
                    presentationPageBounds.set(boundsLeft, boundsTop, boundsRight, boundsBottom)
                    presentationBandOwner = null
                }
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            if (pages.parent !== this) return
            val bounds = presentationBoundsScratch
            bounds.set(0, 0, pages.width, pages.height)
            root.offsetDescendantRectToMyCoords(pages, bounds)
            if (presentationPageBounds.left != bounds.left || presentationPageBounds.top != bounds.top ||
                presentationPageBounds.right != bounds.right || presentationPageBounds.bottom != bounds.bottom) {
                presentationPageBounds.set(bounds)
                presentationBandOwner = null
                if (presentationRunway != null) requestLayout()
            }
            pagesBoundIdentity?.let { pages.updateSelectionInsets(it, pageSelectionInsets(pagesRootSelectionInsets)) }
        }
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                presentationBandOwner = identity.takeIf { presentationBandAllowed(it) &&
                    event.y >= pages.top && event.y < pages.bottom &&
                    (event.x < pages.left || event.x >= pages.right ||
                        event.y < pages.top + presentationFitTop || event.y >= pages.bottom - presentationFitBottom) }
            }
            val owner = presentationBandOwner ?: return false
            if (!presentationBandAllowed(owner) || event.pointerCount != 1) {
                presentationBandOwner = null
                val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                try { presentationBandTaps.onTouchEvent(cancel) } finally { cancel.recycle() }
                return false
            }
            val handled = presentationBandTaps.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL)
                presentationBandOwner = null
            return handled
        }
        override fun performClick(): Boolean {
            val owner = presentationBandOwner ?: return false
            if (!presentationBandAllowed(owner)) return false
            super.performClick()
            return chrome.revealForTap(owner)
        }
    } })
    private val notes = NativeReaderNotesPane(activity)
    private val openingContent = nativeView(activity, ::LinearLayout) { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
    private val openingProgress = readerCircularProgress(activity, nativeSystemControlPalette(activity).accent,
        activity.lifecycleScope, strokeWidthDp = 4f).apply {
        contentDescription = "Opening document"
    }
    private val openingLabel = NativeText(activity, nativeSystemControlPalette(activity),
        NativeTextStyle(sizeSp = 16f, lineHeightSp = 24f)).apply {
        text = context.getString(R.string.reader_opening_document)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(16), 0, dp(16), 0)
    }
    private var openingCancelOwner: Long? = null
    private val openingCancel = nativeControlButton(activity, "Cancel") {
        val owner = openingCancelOwner ?: return@nativeControlButton
        if (allowed(owner)) model.cancelLoading(owner)
    }

    private val opening = AllDocStatusViewport(activity, openingContent, openingCancel, activity.lifecycleScope)

    private var openingPaperScheme: NativeColorScheme? = null

    private fun bindOpeningCancelOwner(owner: Long?) {
        if (openingCancelOwner == owner) return
        openingCancel.cancelInput()
        openingCancelOwner = owner
    }
    private val textContainer = nativeView(activity, ::FrameLayout)
    private val textStatusBackground = AllDocAppearance.foregroundBackground(nativeSystemControlPalette(activity))
    private val textStatus = nativeView(activity, ::LinearLayout) {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        background = textStatusBackground
    }
    private val textStatusLabel = NativeText(activity, nativeSystemControlPalette(activity),
        NativeTextStyle(sizeSp = 16f, lineHeightSp = 24f)).apply {
        text = context.getString(R.string.reader_text_unavailable)
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(16), 0, dp(16), 0)
    }
    private var retryText: (() -> Unit)? = null
    private val textRetry = nativeControlButton(activity, "Retry text") { retryText?.invoke() }
    private val textStatusViewport = AllDocStatusViewport(activity, textStatus, textRetry, activity.lifecycleScope)

    private data class ReadingEscapeKey(val identity: Long, val device: Int, val downTime: Long) {
        fun matches(event: KeyEvent) = event.deviceId == device && event.downTime == downTime
    }
    private var readingEscape: ReadingEscapeKey? = null
    private var identity = Long.MIN_VALUE
    private var active = false
    private var retainInactiveDiagrams = false
    private val appearanceDiagramOwner = Any()
    private var resumed = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    private var disposed = false
    private var searching = false
    private var pageSearch = false
    private var textBeforeSearch = false
    private var query = ""
    private var textCount = ""
    private var textCanStep = false
    private var textFailure = false
    private var searchCollector: Job? = null
    private var pageFind: NativePageFindController? = null
    private var wholeFind: NativeWholeTextFindController? = null
    private var currentSurface: View? = null
    private var transitionOld: View? = null
    private var transitionGeneration = 0L
    private var textBackMotion: NativeReaderMotion? = null
    private var textRunwayGeneration = 0L
    private var textScrollGeneration = 0L
    private var waitingSurface: View? = null
    private var waitExpired = false
    private var waitGeneration = 0L
    private data class NormalChromeFrame(
        val hidden: Boolean, val width: Int, val height: Int, val safeInsets: ReaderSelectionToolbarInsets,
    )
    private var normalChromeFrame: NormalChromeFrame? = null
    private var lastPages: NativeReaderPagesState? = null
    private var lastText: NativeReaderTextState? = null
    private var notesNavigation = 0
    private var notesFloor = 0
    private var notesShown = false
    private var notesLeadingClearance = 0
    private var notesTrailingClearance = 0
    private var notesExposedBottom = 0
    private var tabWorkbook: WorkbookInfo? = null
    private var sheetTabs: List<NativeDocumentSheet> = emptyList()
    private var notesMeasureKey: Any? = null
    private var pendingRestore: Bundle? = null
    private var restoreSearchMode = false
    private var restoredTextMatch: Int? = null
    private var restoredPageOrdinal: Int? = null
    private var restoredWholeOrdinal: Long? = null
    private var safeLeft = 0
    private var safeTop = 0
    private var safeRight = 0
    private var safeBottom = 0
    private var systemBottom = 0
    private var imeBottom = 0
    private var hiddenReadingTop = 0
    private var visibleCaptionTop = 0
    private var cutoutBottom = 0
    private var presentationSafeTop = 0
    private var shortcut: NativeReaderFindShortcut? = null
    private val pages: NativeReaderPages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
        allowed = ::allowed,
        visiblePages = { id, range -> if (allowed(id)) model.requestVisiblePages(range, id) },
        measuredPageDemand = { id, range, page, displayed ->
            if (allowed(id)) model.requestMeasuredPageDemand(range, page, displayed, id)
        },
        position = { id, page, fraction -> if (id == model.documentId) model.updatePagePosition(page, fraction, id) },
        viewport = { id, value -> if (id == model.documentId) model.updateViewport(value, id) },
        gestureEnd = { id -> if (id == model.documentId) model.flushDocumentState() },
        zoomAnimation = { id, value -> if (id == model.documentId) model.setZoomAnimation(value, id) },
        currentPage = { id, page -> if (allowed(id)) model.updateCurrentPage(page, id) },
        pendingCurrentPage = { id, page -> if (allowed(id)) model.updateCurrentPage(page, id, displayed = false) },
        navigationSettled = { id -> if (allowed(id)) { notesNavigation++; render() } },
        scrollDirection = { _, _ -> },
        tap = { id -> chrome.toggleFromDocumentTap(id) },
        revealControls = { id -> chrome.revealForTap(id) },
        retryPage = { id, page -> if (allowed(id)) model.retryPage(page, id) },
        readText = { id ->
            if (!allowed(id) || model.textMode) false else {
                model.chooseTextView(id)
                model.documentId == id && model.textMode
            }
        },
        requestPageText = { id, page -> if (allowed(id)) model.requestPageText(page, id) },
        requestPageTextWithFailure = { id, page, failed ->
            if (allowed(id)) model.requestPageText(page, id, onFailure = failed) else failed()
        },
        visibleDockBounds = { bounds -> chrome.visibleDockBounds(bounds) },
        slideGeometryRevision = model::slideGeometryRevision,
        readSelectionPage = { id, page -> if (allowed(id)) model.readPageSearchText(page, id) else null },
        selectPageText = { id, page, start, end ->
            if (allowed(id)) model.selectPageText(page, start.x, start.y, end.x, end.y, id) else null
        },
        visibleRegions = { id, regions ->
            // Invalidation releases this owner's work even after a modal/pause blocks new demand.
            if (id == identity && id == model.documentId && (regions.isEmpty() || allowed(id)))
                model.requestVisibleRegions(regions, id)
        },
        restoreAfterDoubleTap = { id -> chrome.restoreAfterDoubleTap(id) },
        requestVisiblePageText = { id, page -> if (allowed(id)) model.requestPageText(page, id, explicit = false) },
        selectionInteraction = model::setDocumentFontInteraction,
        requestRenderedLabels = { id, page, request ->
            if (allowed(id)) model.requestRenderedLabels(page, id, request) else request.unavailable()
        },
    ))
    private val text: NativeReaderTextView = NativeReaderTextView(activity, activity.lifecycleScope, NativeReaderTextCallbacks(
        onPosition = { id, value -> if (allowed(id) && currentSurface === textContainer) model.updateTextPosition(value, id) },
        onScrollEnd = { id -> if (allowed(id) && currentSurface === textContainer) model.flushDocumentState() },
        onLink = { id, target ->
            if (allowed(id)) {
                try { launchLink(Intent(Intent.ACTION_VIEW, Uri.parse(target))) }
                catch (failure: ActivityNotFoundException) {
                    model.showError(ReaderModel.ErrorPresentation(
                        message = "No app can open this link. Install a compatible app and try again.",
                        diagnostic = failure.stackTraceToString(),
                        retryOpening = false,
                    ))
                } catch (failure: SecurityException) {
                    model.showError(ReaderModel.ErrorPresentation(
                        message = "This link could not be opened. Check that you have permission to open it.",
                        diagnostic = failure.stackTraceToString(),
                        retryOpening = false,
                    ))
                }
            }
        },
        onSearchResult = { id, index, count ->
            if (id == identity && searching && !pageSearch && currentSurface === textContainer) {
                val next = if (count == 0) "No matches" else "$index / $count"
                if (textCount != next || textCanStep != (count > 0)) { textCount = next; textCanStep = count > 0; render() }
            }
        },
        onTap = { id -> chrome.toggleFromDocumentTap(id) },
        onSelectionInteraction = model::setDocumentFontInteraction,
        onWordSelected = { id -> chrome.hideKeyboardForTextSelection(id) },
    )).apply { setSelectionDockBounds { bounds -> chrome.visibleDockBounds(bounds) } }
    private val worksheet = NativeWorksheetHost(activity).apply {
        visibleDockBounds = { bounds -> chrome.visibleDockBounds(bounds) }
        acceptsUpperRunway = { localY ->
            !searching && chrome.visibleOccupiedHeaderHeight == 0 && chrome.visibleOccupiedDockHeight == 0 &&
                localY >= (safeTop - hiddenReadingTop).coerceAtLeast(0)
        }
        onTap = { chrome.toggleFromDocumentTap(identity) }
        onScrollDirection = { }
        onCanvasMotion = { }
        onRevealControls = { false }
    }
    private val chrome = NativeDocumentChrome(activity, NativeDocumentChromeCallbacks(
        allowed = ::allowed,
        home = { id -> if (allowed(id)) onHome(id) },
        info = { id -> if (allowed(id)) onPanel("details") },
        share = { id -> if (allowed(id) && model.canShare) onShare(id) },
        export = { id -> if (allowed(id) && model.canExport) onPanel("export") },
        edit = { id -> if (allowed(id) && model.canEditMarkdown) onEdit?.invoke(id) },
        fonts = { id, snapshot ->
            if (allowed(id)) {
                val fontState = documentFonts?.state?.invoke()
                val report = fontState?.currentDocument
                if (fontState != null && report != null && report.snapshotId == snapshot && (fontState.documentUpdate != null ||
                    report.status == DocumentFontReportStatus.AVAILABLE &&
                    report.missingFaces.any { it.match != DocumentFontMatch.EXACT })) onFonts?.invoke(id)
            }
        },
        cancelWork = { id -> if (allowed(id)) { if (model.sharing) model.cancelShareAction()() else model.cancelExportAction()() } },
        openSearch = { id -> if (allowed(id)) openSearch(id) },
        query = { id, value -> if (allowed(id)) { query = value; render() } },
        step = { id, delta -> if (allowed(id)) stepSearch(delta) },
        closeSearch = { id -> if (allowed(id)) closeSearch(returnFocus = true) },
        searchFallback = { id -> if (allowed(id)) {
            if (pageFind?.state?.value?.textFallbackAvailable == true) fallbackSearch(id)
            else if (model.info?.windowedText == true) wholeFind?.retry() else pageFind?.retry()
        } },
        contents = { id -> if (allowed(id)) onPanel("contents") },
        notes = { id -> if (allowed(id)) {
            if (!searching && !model.horizontalPages && currentSurface === pages &&
                activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT)
                pages.preserveTerminalPageForNotesResize(id)
            model.setNotesVisible(!model.notesVisible, id)
        } },
        appearance = { id -> if (allowed(id)) onPanel("appearance") },
        zoomPage = { id, inward -> zoomPage(id, inward) },
        pageView = { id, horizontal -> if (allowed(id)) { closeSearch(); model.choosePageView(horizontal, id) } },
        textView = { id -> if (allowed(id)) { closeSearch(); model.chooseTextView(id) } },
        jump = { id, page -> if (allowed(id)) model.goToPage(page, id, fromPageControl = true) },
        sheet = { id, sheet -> if (allowed(id)) model.selectSheet(sheet, id) },
    ))
    private fun observeTextLifecycle() {
        if (!app.smallthingz.alldoc.BuildConfig.DIAGRAM_TIMING) return
        try {
            text.observeReaderLifecycle(resumed, active, identity == model.documentId,
                currentSurface === textContainer, model.readerVisible)
        } catch (_: Exception) { } catch (_: OutOfMemoryError) { }
    }
    private val lifecycle = object : DefaultLifecycleObserver {
        override fun onResume(owner: LifecycleOwner) {
            resumed = true
            observeTextLifecycle()
            render()
        }
        override fun onPause(owner: LifecycleOwner) {
            readingEscape = null; presentationBandOwner = null
            chrome.cancelSearchFocusReturn()
            if (active && currentSurface === textContainer) text.captureInteractionViewport()
            resumed = false
            observeTextLifecycle()
            render()
        }
    }

    init {
        openingContent.addView(openingProgress, LinearLayout.LayoutParams(dp(48), dp(48)))
        openingContent.addView(openingLabel); openingContent.addView(openingCancel)
        surface.layoutDirection = View.LAYOUT_DIRECTION_LOCALE
        notes.layoutDirection = View.LAYOUT_DIRECTION_LOCALE
        textStatus.addView(textStatusLabel); textStatus.addView(textRetry)
        text.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dx != 0 || dy != 0) textScrollGeneration++
            }
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState != RecyclerView.SCROLL_STATE_IDLE) textScrollGeneration++
            }
        })
        textContainer.addView(text, FrameLayout.LayoutParams(-1, -1))
        textContainer.addView(textStatusViewport, FrameLayout.LayoutParams(-1, -1))
        content.addView(surface, LinearLayout.LayoutParams(-1, 0, 1f))
        surface.addView(pages.selectionNoticeView, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        content.addView(notes, LinearLayout.LayoutParams(-1, dp(180)))
        root.addView(content, FrameLayout.LayoutParams(-1, -1))
        root.addView(chrome, FrameLayout.LayoutParams(-1, -1))
        pages.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = updatePresentationBandVisibility()
            override fun onViewDetachedFromWindow(view: View) = retirePresentationBandInput()
        })
        chrome.onOccupiedHeightChanged = { _, _ ->
            updatePresentationBandVisibility(dockLayoutChanged = true)
            if (currentSurface === worksheet) root.invalidate()
            val observer = if (app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING)
                ReaderUiObservation.activeFullscreenTransition() else null
            if (observer == null) root.post { render() }
            else root.post {
                if (observer.isActive) withReaderUiObservation(observer) {
                    traceReaderUi("AllDoc.route.occupiedRender") { render() }
                } else render()
            }
        }
        root.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val width = right - left
            val height = bottom - top
            if (width > 0 && height > 0) {
                if (width != oldRight - oldLeft || height != oldBottom - oldTop) {
                    notesFloor = 0
                    root.post { measureNotes() }
                }
                val landscape = activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
                val orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                val size = if (landscape) (width * .4f).toInt() else
                    notesFloor.coerceAtLeast(dp(48)).coerceAtMost(notesHeightLimit(height)) + notesExposedBottom
                val current = notes.layoutParams as LinearLayout.LayoutParams
                if (content.orientation != orientation || (if (landscape) current.width else current.height) != size) {
                    content.orientation = orientation
                    surface.layoutParams = if (landscape) LinearLayout.LayoutParams(0, -1, 1f) else LinearLayout.LayoutParams(-1, 0, 1f)
                    notes.layoutParams = if (landscape) LinearLayout.LayoutParams(size, -1) else LinearLayout.LayoutParams(-1, size)
                }
            }
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            pages.updatePresentationWindowInsets(insets)
            val safe = readerSafeInsets(insets)
            val cutout = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.displayCutout())
            val captionTop = insets.getInsets(WindowInsetsCompat.Type.captionBar()).top
            val hiddenTop = maxOf(cutout.top, captionTop)
            // Present fits against the same top obstructions the header clears, including
            // desktop caption bars. Bar visibility must not change the fitted page size.
            val stableTop = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()).top
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val bottom = maxOf(safe.bottom, ime)
            if (safeLeft != safe.left || safeTop != safe.top || safeRight != safe.right || safeBottom != bottom ||
                systemBottom != safe.bottom || imeBottom != ime || hiddenReadingTop != hiddenTop ||
                visibleCaptionTop != captionTop || cutoutBottom != cutout.bottom || presentationSafeTop != stableTop) {
                safeLeft = safe.left; safeTop = safe.top; safeRight = safe.right; safeBottom = bottom
                systemBottom = safe.bottom; imeBottom = ime
                hiddenReadingTop = hiddenTop; visibleCaptionTop = captionTop
                cutoutBottom = cutout.bottom; presentationSafeTop = stableTop
                root.post { render() }
            }
            insets
        }
        surface.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            if (right > left) model.setRenderWidth(right - left)
        }
        activity.lifecycle.addObserver(lifecycle)
        shortcut = NativeReaderFindShortcut(activity.window, root, activity.lifecycle,
            { allowed(identity) && canFind() && !model.loading },
            { openSearch(identity) }, { reverse -> revealForKeyboard(reverse) })
    }

    override fun bind(active: Boolean) = bind(active, retainInactiveDiagrams = false)
    internal fun captureFontsFocusReturn(): (() -> Unit)? = if (disposed) null else chrome.captureFontsFocusReturn()

    fun bind(active: Boolean, retainInactiveDiagrams: Boolean) {
        if (disposed) return
        traceReaderUi("AllDoc.route.bind") {
            if (!active) { readingEscape = null; presentationBandOwner = null; chrome.cancelSearchFocusReturn() }
            if (this.active && !active && currentSurface === textContainer) text.captureInteractionViewport()
            this.active = active
            this.retainInactiveDiagrams = retainInactiveDiagrams
            render()
        }
    }
    private fun allowed(id: Long): Boolean = !disposed && active && resumed && transitionOld == null && model.readerVisible &&
        id == model.documentId && model.error == null
    private fun canZoomPage(): Boolean = model.info?.continuous == false && !model.loading && !model.textMode &&
        !model.sheetMode && !searching && currentSurface === pages && pages.parent === surface && model.page in model.pageImages

    private fun zoomPage(id: Long, inward: Boolean) {
        if (allowed(id) && canZoomPage() && !chrome.hasOpenDialog()) pages.zoomByStep(id, inward)
    }

    private fun presentationGestureAllowed(owner: Long): Boolean = presentationInputOwner == owner && identity == owner && allowed(owner) &&
        currentSurface === pages && pages.parent === surface && presentationRunway != null && model.horizontalPages &&
        root.hasWindowFocus() && pages.isAttachedToWindow && pages.isShown && !searching && !chrome.hasOpenDialog()

    private fun presentationBandsExposed(): Boolean = pages.parent === surface && presentationRunway != null &&
        !searching && chrome.visibleOccupiedHeaderHeight == 0 && chrome.visibleOccupiedDockHeight == 0

    private fun presentationBandAllowed(owner: Long): Boolean = presentationGestureAllowed(owner) && presentationBandsExposed()

    private fun retirePresentationBandInput() {
        presentationBandOwner = null
        pages.cancelPendingPresentationBandTap()
    }

    private fun updatePresentationBandVisibility(dockLayoutChanged: Boolean = false) =
        timeFullscreenStage("AllDoc.route.selectionProjection") {
            val exposed = presentationBandsExposed()
            if (!presentationGestureAllowed(identity)) retirePresentationBandInput()
            else if (!exposed) presentationBandOwner = null
            // Keep the measured fit and the existing hidden-band gesture path. The dock
            // overlays document paint, and pages admit only the unoccluded lower space.
            val behindDock = pages.parent === surface && presentationRunway != null &&
                !searching && chrome.visibleOccupiedDockHeight > 0
            pages.setPresentationBandsExposed(exposed, behindDock, dockLayoutChanged)
        }

    private fun pageSelectionInsets(overlay: ReaderSelectionToolbarInsets): ReaderSelectionToolbarInsets {
        val bounds = presentationPageBounds
        if (presentationRunway == null) return if (notesShown &&
            activity.resources.configuration.orientation != android.content.res.Configuration.ORIENTATION_LANDSCAPE)
            overlay.copy(bottom = 0) else overlay
        if (bounds.isEmpty) return overlay
        val width = (bounds.width() - 1).coerceAtLeast(0)
        val height = (bounds.height() - 1).coerceAtLeast(0)
        val left = (overlay.left - bounds.left).coerceIn(0, width)
        val top = (overlay.top - bounds.top).coerceIn(0, height)
        return ReaderSelectionToolbarInsets(left, top,
            (bounds.right - (rootMeasureWidth - overlay.right)).coerceIn(0, width - left),
            (bounds.bottom - (rootMeasureHeight - overlay.bottom)).coerceIn(0, height - top))
    }

    private fun revealForKeyboard(reverse: Boolean): Boolean =
        allowed(identity) && chrome.revealForKeyboard(identity, reverse)

    private fun readingEscapeAllowed(owner: Long): Boolean = identity == owner && allowed(owner) &&
        root.isAttachedToWindow && root.hasWindowFocus() && currentSurface === pages &&
        !searching && !chrome.hasOpenDialog() && (pages.hasFocus() || chrome.hasFocus())

    private fun handleReadingEscape(event: KeyEvent, childHandled: Boolean): Boolean {
        readingEscape?.let { held ->
            if (!held.matches(event) || !readingEscapeAllowed(held.identity)) readingEscape = null
            else when (event.action) {
                KeyEvent.ACTION_DOWN -> return true
                KeyEvent.ACTION_UP -> { readingEscape = null; return true }
                else -> readingEscape = null
            }
        }
        if (childHandled) return true
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0 || !event.hasNoModifiers() ||
            !readingEscapeAllowed(identity)) return false
        val owner = identity
        if (!chrome.hideForKeyboard(owner) { pages.requestReadingFocus(owner) }) return false
        if (readingEscapeAllowed(owner)) readingEscape = ReadingEscapeKey(owner, event.deviceId, event.downTime)
        return true
    }

    private fun ensureIdentity(id: Long) {
        if (id == identity) return
        textRetry.cancelInput()
        readingEscape = null; presentationBandOwner = null
        pageFind?.close(); wholeFind?.close(); searchCollector?.cancel()
        pageFind = null; wholeFind = null; searchCollector = null
        identity = id
        retryText = retryTextAction(id)
        lastPages = null; lastText = null
        waitingSurface = null; waitExpired = false; waitGeneration++
        notesFloor = 0; notesMeasureKey = null; notesShown = false
        finishTransition()
        currentSurface?.let { surface.removeView(it) }; currentSurface = null
        searching = false; pageSearch = false; query = ""; textCount = ""; textCanStep = false
        textFailure = false
        restoreSearchMode = false
        restoredTextMatch = null
        restoredPageOrdinal = null; restoredWholeOrdinal = null
        pendingRestore?.let { saved ->
            if (saved.getLong("documentRouteIdentity", Long.MIN_VALUE) == id) {
                searching = saved.getBoolean("documentRouteSearching")
                pageSearch = saved.getBoolean("documentRoutePageSearch")
                textBeforeSearch = saved.getBoolean("documentRouteTextBefore")
                query = saved.getString("documentRouteQuery").orEmpty()
                restoreSearchMode = searching
                restoredTextMatch = saved.getInt("documentRouteTextMatch", -1).takeIf { it >= 0 }
                restoredPageOrdinal = saved.getInt("documentRoutePageOrdinal", -1).takeIf { it >= 0 }
                restoredWholeOrdinal = saved.getLong("documentRouteWholeOrdinal", -1).takeIf { it >= 0 }
                if (saved.containsKey("documentRouteNotesPage")) notes.restorePosition(NativeReaderNotesPosition(
                    id, saved.getBoolean("documentRouteNotesCurrent", true), saved.getInt("documentRouteNotesPage"),
                    saved.getInt("documentRouteNotesFirst"), saved.getInt("documentRouteNotesOffset")))
                chrome.restoreState(saved)
                NativeReaderPageCheckpoint.fromBundle(saved.getBundle("documentRoutePageCheckpoint"))?.let(pages::restoreCheckpoint)
            }
            pendingRestore = null
        }
    }

    internal fun retryTextAction(id: Long): () -> Unit = {
        if (allowed(id) && identity == id && currentSurface === textContainer && model.text == null && !model.textLoading) {
            textFailure = false; model.loadText(id)
        }
    }

    private fun notesHeightLimit(height: Int): Int {
        val available = (height - notesLeadingClearance - notesTrailingClearance).coerceAtLeast(0)
        return maxOf(dp(48), (available * .35f).toInt()).coerceAtMost(available)
    }

    private fun updateNotesRunway(showNotes: Boolean, landscape: Boolean, topClearance: Int,
        bottomClearance: Int, exposedBottomClearance: Int) {
        // The stable Notes body and reader split do not depend on chrome visibility.
        // Reclaim the hidden dock strip into Notes, compensating its height in the same
        // traversal as column padding. Never redistribute this strip to the weighted reader.
        val exposure = readerNotesExposure(showNotes && !landscape, bottomClearance, exposedBottomClearance)
        val columnBottom = exposure.columnBottom
        val oldExposure = notesExposedBottom
        notesExposedBottom = exposure.extraHeight
        if (oldExposure != notesExposedBottom && !landscape) {
            val params = notes.layoutParams as LinearLayout.LayoutParams
            if (params.height >= 0) {
                params.height = (params.height - oldExposure).coerceAtLeast(0) + notesExposedBottom
                notes.layoutParams = params
            }
        }
        val left = if (showNotes && !landscape) safeLeft else 0
        val top = if (showNotes && landscape) topClearance else 0
        val right = if (showNotes) safeRight else 0
        val bottom = if (showNotes && landscape) bottomClearance else 0
        val fitChanged = notesLeadingClearance != topClearance || notesTrailingClearance != bottomClearance ||
            notes.paddingLeft != left || notes.paddingTop != top ||
            notes.paddingRight != right || notes.paddingBottom != bottom
        if (fitChanged || content.paddingBottom != columnBottom) {
            notesLeadingClearance = topClearance
            notesTrailingClearance = bottomClearance
            content.setPadding(0, 0, 0, columnBottom)
            notes.setPadding(left, top, right, bottom)
            if (fitChanged) {
                notesFloor = 0
                notesMeasureKey = null
            }
        }
    }

    private fun measureNotes(reset: Boolean = false) {
        val width = root.width
        val height = root.height
        if (width <= 0 || height <= 0 || notes.visibility != View.VISIBLE ||
            activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) return
        if (reset) notesFloor = 0
        val maxHeight = notesHeightLimit(height)
        val measured = notes.desiredHeight(width, maxHeight).coerceIn(0, maxHeight)
        notesFloor = maxOf(notesFloor, measured)
        val params = notes.layoutParams as LinearLayout.LayoutParams
        val target = notesFloor.coerceAtLeast(dp(48)).coerceAtMost(maxHeight) + notesExposedBottom
        if (params.height != target) { params.height = target; notes.layoutParams = params }
    }

    private fun searchOwner() {
        val info = model.info ?: return
        if (!searching || !pageSearch || !info.supportsPageSearch) {
            pageFind?.update(query, false); wholeFind?.search(query, false)
            return
        }
        if (info.windowedText) {
            if (wholeFind == null) {
                val owner = NativeWholeTextFindController(activity.lifecycleScope, model, identity) { allowed(identity) }
                restoredWholeOrdinal?.let { owner.restorePosition(NativeWholeTextFindPosition(query, it)); restoredWholeOrdinal = null }
                wholeFind = owner
                searchCollector?.cancel()
                searchCollector = activity.lifecycleScope.launch { owner.state.collect { render() } }
            }
            wholeFind?.search(query, allowed(identity))
        } else {
            if (pageFind == null) {
                val owner = NativePageFindController(model, activity.lifecycleScope, identity) { allowed(identity) }
                restoredPageOrdinal?.let { owner.restorePosition(NativePageFindPosition(query, it)); restoredPageOrdinal = null }
                pageFind = owner
                searchCollector?.cancel()
                searchCollector = activity.lifecycleScope.launch { owner.state.collect { render() } }
            }
            pageFind?.update(query, allowed(identity))
        }
    }

    private fun clearTextBackMotion() {
        textBackMotion?.dispose()
        textBackMotion = null
    }

    private fun finishTransition() {
        transitionGeneration++
        clearTextBackMotion()
        textRunwayGeneration++
        currentSurface?.animate()?.setListener(null)?.cancel()
        currentSurface?.alpha = 1f
        transitionOld?.let { it.animate().cancel(); surface.removeView(it); it.alpha = 1f; it.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO }
        transitionOld = null
    }

    private fun switchSurface(chosen: View) {
        if (currentSurface === chosen) return
        readingEscape = null; presentationBandOwner = null
        finishTransition()
        val old = currentSurface
        if (old != null) model.flushDocumentState()
        // Cached text can replace pages immediately, before this render's next page bind.
        // Arm retention before detach so temporary search keeps its raster demand alive.
        if (old === pages && searching && !pageSearch && !textBeforeSearch && active && resumed &&
            model.readerVisible && model.error == null && !model.loading) {
            lastPages?.copy(active = false, retainInactiveRegions = true, details = model.pageDetails)?.let(pages::bind)
        }
        (chosen.parent as? android.view.ViewGroup)?.removeView(chosen)
        surface.addView(chosen, FrameLayout.LayoutParams(-1, -1))
        currentSurface = chosen
        chrome.setReadingArea(chosen, returnFocusFromChrome = if (chosen === pages) pages::requestReadingFocus else null)
        val owner = identity
        if (old == null || old === opening || chosen === opening || searching || !active || !resumed || !ValueAnimator.areAnimatorsEnabled()) {
            if (old != null) {
                if (old !== opening && chosen !== opening && !searching && active && resumed) {
                    val generation = transitionGeneration
                    chrome.retireReadingSurface(owner, old, chosen,
                        ownerCurrent = { generation == transitionGeneration && identity == owner &&
                            currentSurface === chosen && transitionOld == null && !disposed && active && resumed &&
                            !searching && model.readerVisible && model.documentId == owner && model.error == null && !model.loading },
                        remove = { surface.removeView(old) })
                } else surface.removeView(old)
            }
            return
        }
        transitionOld = old
        if (old === pages) lastPages?.copy(active = false, retainInactiveRegions = true)?.let(pages::bind)
        if (old === textContainer) lastText?.copy(active = false, retainInactiveDiagrams = false,
            retainPausedDiagramPresentation = false)?.let(text::bind)
        old.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        chosen.alpha = 0f
        val generation = ++transitionGeneration
        chosen.animate().alpha(1f).setDuration(180).setListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (generation != transitionGeneration || disposed) return
                chosen.animate().setListener(null)
                old.alpha = 1f
                old.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                chrome.retireReadingSurface(owner, old, chosen,
                    ownerCurrent = { generation == transitionGeneration && identity == owner &&
                        transitionOld === old && currentSurface === chosen && !disposed && active && resumed &&
                        model.readerVisible && model.documentId == owner && model.error == null && !model.loading },
                    remove = { surface.removeView(old) })
                transitionOld = null
                render()
            }
        }).start()
    }

    private fun render() {
        if (disposed) return
        if ((!active || !resumed || model.error != null || !model.readerVisible) &&
            (transitionOld != null || textBackMotion != null)) finishTransition()
        if (!model.textMode || chrome.hasOpenDialog()) clearTextBackMotion()
        val id = model.documentId
        ensureIdentity(id)
        val info = model.info
        val usable = allowed(id) && !model.loading
        if (restoreSearchMode && info != null && usable) {
            restoreSearchMode = false
            if (!canFind()) { searching = false; pageSearch = false; query = "" }
            else {
                // A saved text search cannot route a page-only document into unavailable extracted text.
                pageSearch = info.supportsPageSearch && (pageSearch || !info.textAvailable)
                if (!hasTexPreview()) model.setTextMode(!pageSearch, id, retainRaster = true)
            }
        }
        if (info != null && (model.textMode || info.continuous) && model.error != null && model.text == null && !model.textLoading) textFailure = true
        if (usable && !textFailure && info != null && (model.textMode || info.continuous)) model.loadText(id)
        searchOwner()
        val pageState = pageFind?.state?.value
        val wholeState = wholeFind?.state?.value
        val highlight = if (!searching || !pageSearch) null else wholeState?.highlight ?: pageState?.page?.let {
            ReaderPageSearchHighlight(it, pageState.boxes, pageState.revision, reveal = pageState.reveal,
                geometryRevision = pageState.geometryRevision)
        }
        val palette = DocumentColors.palette(model.effectiveSettings)
        val textViewAvailable = info?.let { !it.windowedText && (it.textAvailable || it.reflowable) } == true
        val textSurface = info?.continuous == true || model.textMode
        val destination = when { model.loading || info == null -> opening; model.sheetMode && !textSurface -> worksheet; textSurface -> textContainer; else -> pages }
        if (destination === pages && usable && info != null && info.pageCount > 0 && model.page !in model.pageImages && model.page !in model.failedPages)
            // Wake the blank current page while keeping the last viewport reported by the page view.
            model.requestVisiblePages(identity = id)
        val ready = when (destination) {
            textContainer -> model.text != null || !model.textLoading
            // The worksheet needs its first measured viewport before it can request a frame.
            worksheet -> true
            pages -> model.page in model.pageImages || model.page in model.failedPages
            else -> true
        }
        if (ready || destination === currentSurface) {
            waitingSurface = null; waitExpired = false; waitGeneration++
        } else if (waitingSurface !== destination) {
            waitingSurface = destination; waitExpired = false
            val ticket = ++waitGeneration
            root.postDelayed({
                if (!disposed && ticket == waitGeneration && waitingSurface === destination) {
                    waitExpired = true; render()
                }
            }, 100)
        }
        val chosen = if (!ready && !waitExpired && currentSurface != null && currentSurface !== opening) currentSurface!! else destination
        switchSurface(chosen)
        val input = usable && transitionOld == null
        opening.bindInteraction(id, chosen === opening && allowed(id))
        // Owned panels can retain completed visible rows. Standalone page retention is Appearance-only.
        // A task pause admits visible pixels separately; navigation and failed surfaces retire them.
        val retainTextDiagrams = retainInactiveDiagrams && !active && resumed && model.readerVisible &&
            identity == id && model.error == null && !model.loading && !model.textLoading &&
            transitionOld == null && destination === textContainer && chosen === textContainer
        val retainPageDiagram = retainInactiveDiagrams && !active && resumed && !searching &&
            model.readerVisible && identity == id && model.error == null && !model.loading &&
            transitionOld == null && destination === pages && chosen === pages && model.isStandaloneDiagramPresentation
        model.bindAppearanceDiagramOwner(appearanceDiagramOwner, retainPageDiagram)
        val retainPausedText = active && !resumed && model.readerVisible && identity == id &&
            model.error == null && !model.loading && !model.textLoading && !searching &&
            transitionOld == null && destination === textContainer && chosen === textContainer
        // The progress bar already names the loading state. The caption owns the empty state.
        openingLabel.importantForAccessibility = if (model.loading) View.IMPORTANT_FOR_ACCESSIBILITY_NO
            else View.IMPORTANT_FOR_ACCESSIBILITY_YES
        openingLabel.text = if (model.loading) activity.getString(R.string.reader_opening_document) else "No document open"
        openingProgress.setPresentationActive(active && resumed && model.loading && chosen === opening)
        openingProgress.visibility = if (model.loading) View.VISIBLE else View.GONE
        val cancelOwner = id.takeIf { model.loading && chosen === opening && allowed(it) }
        bindOpeningCancelOwner(cancelOwner)
        openingCancel.isEnabled = cancelOwner != null
        openingCancel.visibility = if (model.loading) View.VISIBLE else View.GONE
        val leading = maxOf(dp(64), chrome.occupiedHeaderHeight + dp(8))
        val normalTrailing = maxOf(dp(72), chrome.occupiedDockHeight + dp(8))
        val trailing = if (searching && !model.notesVisible) 0 else normalTrailing
        val showNotes = info != null && model.notesVisible && model.notes.hasContent
        val landscape = activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        if (showNotes != notesShown) { notesShown = showNotes; notesFloor = 0; notesMeasureKey = null }
        notes.visibility = if (showNotes) View.VISIBLE else View.GONE
        val chromeHidden = !searching && chrome.visibleOccupiedHeaderHeight == 0 && chrome.visibleOccupiedDockHeight == 0
        // Stable fitting clearances survive status-bar visibility changes. Actual physical
        // obstructions still bound the newly exposed Notes pixels and worksheet paint.
        val physicalBottom = maxOf(cutoutBottom, imeBottom)
        updateNotesRunway(showNotes, landscape, presentationSafeTop + leading, safeBottom + normalTrailing,
            if (chromeHidden) physicalBottom else safeBottom + normalTrailing)
        // The portrait reader ends above Notes, which owns the reclaimed bottom strip.
        // Transient status bars can overlay reading content. A visible window caption still occupies its strip.
        val readingTop = when {
            showNotes && !landscape && chosen === pages && !model.horizontalPages && !searching ->
                presentationSafeTop + leading
            chromeHidden -> hiddenReadingTop
            else -> safeTop + leading
        }
        // Only the live, unoccluded Normal page route reclaims cutout height. A window
        // caption is still occupied UI. Controls keep the independently delivered safe insets.
        val reclaimNormalCutout = chromeHidden && !showNotes && !model.horizontalPages &&
            chosen === pages && destination === pages && hiddenReadingTop > visibleCaptionTop
        val pageReadingTop = if (reclaimNormalCutout) visibleCaptionTop else readingTop
        val documentBottomInset = when {
            showNotes && !landscape -> 0
            chromeHidden -> maxOf(cutoutBottom, imeBottom)
            else -> safeBottom + trailing
        }
        // Opening Find precedes IME delivery. Do not briefly expand the Normal page runway at
        // the document tail; once the keyboard covers this floor, reserve only its actual inset.
        val pageBottomInset = if (searching && pageSearch && destination === pages && chosen === pages &&
            !model.horizontalPages && !model.notesVisible) maxOf(safeBottom, systemBottom + normalTrailing)
            else documentBottomInset
        val overlayLeading = chrome.visibleOccupiedHeaderHeight.let { if (it > 0) maxOf(dp(64), it + dp(8)) else 0 }
        val overlayTrailing = chrome.visibleOccupiedDockHeight.let { if (it > 0) maxOf(dp(72), it + dp(8)) else 0 }
        val overlayInsets = ReaderSelectionToolbarInsets(safeLeft, safeTop + overlayLeading, safeRight, safeBottom + overlayTrailing)
        // Selection/status controls use their document pane's local viewport. Present still
        // intersects the root-space overlay with its measured page rectangle below.
        val documentOverlayInsets = if (showNotes && !landscape) overlayInsets.copy(bottom = 0) else overlayInsets
        // Status controls occupy the same pane-local clear rectangle as worksheet controls.
        // Margins bound the scroll viewport itself, so its last action cannot scroll under chrome.
        for (status in listOf(opening, textStatusViewport)) {
            val params = status.layoutParams as? FrameLayout.LayoutParams ?: FrameLayout.LayoutParams(-1, -1)
            if (params.leftMargin != documentOverlayInsets.left || params.topMargin != documentOverlayInsets.top ||
                params.rightMargin != documentOverlayInsets.right || params.bottomMargin != documentOverlayInsets.bottom) {
                params.setMargins(documentOverlayInsets.left, documentOverlayInsets.top,
                    documentOverlayInsets.right, documentOverlayInsets.bottom)
                status.layoutParams = params
            }
        }
        val retainPageDetails = active && resumed && model.readerVisible && model.error == null && !model.loading &&
            ((searching && !pageSearch && !textBeforeSearch) || transitionOld === pages ||
                (transitionOld != null && chosen === pages))
        updateTextRunway(id, readingTop, documentBottomInset, input && chosen === textContainer && !searching)
        if (input && chosen === pages && destination === pages && !searching &&
            lastPages?.let { it.identity == id && it.horizontal == model.horizontalPages &&
                (it.leadingInset != pageReadingTop || it.trailingInset != pageBottomInset) } == true) {
            pages.preserveTerminalPageForNotesResize(id)
        }
        // The upper strip exposes live sheet paper and canvas gestures. Keep headings,
        // first/frozen cells and the safe camera below the header in both states.
        // The lower paint extension retains the terminal rows above the frozen control.
        // The measured selection row takes the same stable top clearance.
        val worksheetBottom = if (showNotes && !landscape) 0 else safeBottom + normalTrailing
        worksheet.setContentRunway(safeLeft, hiddenReadingTop, safeRight, worksheetBottom,
            paintBottom = if (showNotes && !landscape) null else physicalBottom,
            controlsTop = presentationSafeTop + leading)
        val chromePalette = traceReaderUi("AllDoc.route.palette") {
            NativeReaderTheme.palette(activity, model.appAppearance)
        }
        val nextPages = if (info != null) NativeReaderPagesState(id, info.pageCount, model.anchorPage, model.pageFraction,
            model.viewport, model.pagePositionRevision, model.pageImages, model.pageAspects, model.pageDetails,
            model.pageText, model.failedPages, highlight, model.horizontalPages,
            input && chosen === pages, info.supportsPageText, retainPageDetails, palette.background, pageReadingTop, pageBottomInset,
            documentOverlayInsets, supportsPointSelection = info.supportsPointSelection,
            supportsRenderedLabels = info.supportsRenderedLabels, explicitJump = model.isPageJump,
            restoredReadingPage = model.visibleReadingPage.takeIf { model.authoredSlides },
            standaloneDiagram = model.isStandaloneDiagramPresentation,
            appearanceDiagram = model.appearanceDiagramBitmap(appearanceDiagramOwner),
            slideGeometryRevisions = model.slideGeometryRevisions,
            canReadDocumentText = textViewAvailable && !model.loading && !model.textMode,
            normalCutoutReclaimed = reclaimNormalCutout,
            pageTextGeneration = model.pageTextGeneration) else null
        val nextNormalChromeFrame = if (nextPages?.active == true && !nextPages.horizontal &&
            destination === pages &&
            !searching && !showNotes && !model.notesVisible && imeBottom == 0 &&
            pages.parent === surface && pages.width == rootMeasureWidth && pages.height == rootMeasureHeight)
            NormalChromeFrame(chromeHidden, pages.width, pages.height,
                ReaderSelectionToolbarInsets(safeLeft, safeTop, safeRight, safeBottom))
        else null
        val previousChromeFrame = normalChromeFrame
        normalChromeFrame = nextNormalChromeFrame
        if (previousChromeFrame != null && nextNormalChromeFrame != null &&
            previousChromeFrame.hidden != chromeHidden &&
            previousChromeFrame.width == nextNormalChromeFrame.width &&
            previousChromeFrame.height == nextNormalChromeFrame.height &&
            previousChromeFrame.safeInsets == nextNormalChromeFrame.safeInsets) {
            val previous = lastPages
            if (previous != null && nextPages != null) preserveNormalChromePosition(previous, nextPages)
        }
        // Only the live Appearance bind may carry paint-only pixels across a render.
        if (destination === pages && nextPages != null) lastPages =
            if (nextPages.appearanceDiagram == null) nextPages else nextPages.copy(appearanceDiagram = null)
        if (transitionOld !== pages)
            (if (destination !== pages && chosen === pages) lastPages?.copy(active = false,
                retainInactiveRegions = retainPageDetails, details = model.pageDetails,
                selectionInsets = overlayInsets) else nextPages)?.let { snapshot ->
                // Present reserves a stable fit rectangle and keeps its exposed tap bands.
                // Chrome visibility changes the Normal runway, not this page geometry.
                presentationInputOwner = snapshot.identity.takeIf { snapshot.horizontal && snapshot.active }
                if (presentationBandOwner != presentationInputOwner) presentationBandOwner = null
                val requested = if (destination !== pages && chosen === pages) presentationRunway
                    else if (snapshot.horizontal) PresentationRunway(
                        ReaderSelectionToolbarInsets(safeLeft, presentationSafeTop + leading, safeRight, safeBottom + trailing),
                        imeBottom) else null
                if (presentationRunway != requested) {
                    presentationRunway = requested
                    presentationBandOwner = null
                    surface.requestLayout()
                }
                pagesBoundIdentity = snapshot.identity
                pagesRootSelectionInsets = overlayInsets
                traceReaderUi("AllDoc.route.pages") {
                    pages.bindFromRoute(snapshot.copy(selectionInsets = pageSelectionInsets(overlayInsets)),
                        chromePalette, model.effectiveSettings,
                        allowDetachedReuse = active && resumed && input && model.sheetMode && !searching &&
                            destination === worksheet && chosen === worksheet && currentSurface === worksheet &&
                            transitionOld == null)
                }
            }
        val richText = model.markdown.takeUnless { it?.texArticleBody != null && model.textMode }
        val nextText = NativeReaderTextState(id, model.text, richText, model.textLoading, model.textPosition,
            palette.foreground, palette.background, if (searching && !pageSearch) query else "", input && chosen === textContainer,
            model.effectiveSettings, searching = searching && !pageSearch, retainInactiveDiagrams = retainTextDiagrams,
            retainPausedDiagramPresentation = retainPausedText, nativeDiagramSession = model.nativeDiagramSession)
        if (destination === textContainer) lastText = nextText
        if (transitionOld !== textContainer) traceReaderUi("AllDoc.route.text") {
            text.bind(if (destination !== textContainer && chosen === textContainer)
                lastText?.copy(active = false, retainInactiveDiagrams = false,
                    retainPausedDiagramPresentation = false) ?: nextText else nextText)
        }
        if (searching && !pageSearch && model.text != null) restoredTextMatch?.let {
            text.restoreSearchOffset(it)
            restoredTextMatch = null
        }
        val visibleText = if (destination !== textContainer && chosen === textContainer) lastText?.text else model.text
        val visibleTextLoading = if (destination !== textContainer && chosen === textContainer) lastText?.loading == true else model.textLoading
        val unavailableText = visibleText == null && !visibleTextLoading
        val showTextStatus = chosen === textContainer && unavailableText
        textStatusViewport.visibility = if (showTextStatus) View.VISIBLE else View.GONE
        textStatusViewport.bindInteraction(id, showTextStatus && allowed(id))
        textRetry.visibility = if (unavailableText) View.VISIBLE else View.GONE
        timeFullscreenStage("AllDoc.route.selectionInsets") {
            worksheet.selectionInsets = documentOverlayInsets
            updateReaderSelectionNoticeMargins(pages.selectionNoticeView,
                overlayInsets.left + dp(16), overlayInsets.right + dp(16), documentOverlayInsets.bottom + dp(8))
            // Surface switches append a new reading child. Reorder the notice only then,
            // not on every unchanged bind: bringToFront also requests layout/invalidation.
            if (surface.getChildAt(surface.childCount - 1) !== pages.selectionNoticeView)
                pages.selectionNoticeView.bringToFront()
        }
        val controlStyle = NativeControlStyle(chromePalette)
        if (transitionOld !== worksheet) traceReaderUi("AllDoc.route.worksheet") {
            worksheet.bind(model, input && chosen === worksheet, controlStyle.palette)
        }
        if (info != null) traceReaderUi("AllDoc.route.notes") {
            notes.bind(info, model.notes, model.notesLoading, model.page, id, input && showNotes,
                { allowed(id) }, { page -> if (allowed(id)) { closeSearch(); model.choosePageView(model.horizontalPages, id); model.goToPage(page, id) } },
                if (model.notesLoadFailed) ({ if (allowed(id)) model.loadNotes(id) }) else null,
                { root.post { measureNotes(reset = true) } }, notesNavigation)
        }
        val notesKey = listOf(model.notes, model.notesLoading, model.page, root.width, root.height,
            landscape, notesLeadingClearance, notesTrailingClearance)
        if (showNotes && notesMeasureKey != notesKey) {
            notesMeasureKey = notesKey
            root.post { measureNotes() }
        }
        val count = if (!searching) "" else if (pageSearch) wholeState?.count ?: pageState?.count.orEmpty() else textCount
        val canStep = if (pageSearch) wholeState?.enabled ?: (pageState?.enabled == true) else textCanStep
        traceReaderUi("AllDoc.route.paint") {
            NativeReaderTheme.apply(activity, chromePalette)
            root.setBackgroundColor(chromePalette.background)
            if (chosen === opening) {
                // With App Paper off, the transparent viewport exposes the original flat route fill.
                val scheme = if (chromePalette.paper) chromePalette.colorScheme else null
                if (scheme != openingPaperScheme) {
                    opening.background = scheme?.let { ReverbDesign.appearance.backdrops.pageBackground(it) }
                    openingPaperScheme = scheme
                }
            }
            pages.setPageOutlineColor((chromePalette.outlineVariant and 0x00ffffff) or 0x80000000.toInt())
            openingProgress.setColor(controlStyle.accent)
            smallthingz.ui.alldoc.AllDocAppearance.bindProgress(openingProgress, controlStyle.palette)
            pages.applyPalette(chromePalette)
            text.applyAppPalette(chromePalette)
            openingLabel.applyPalette(controlStyle.palette)
            controlStyle.apply(openingCancel)
            AllDocAppearance.bindForegroundBackground(textStatusBackground, controlStyle.palette)
            textStatusLabel.applyPalette(controlStyle.palette)
            textStatusLabel.setTextColor(textSurfaceForeground(textStatusBackground.paintedTextSurface, controlStyle.palette.content))
            textRetry.bindReaderAction(controlStyle.palette, enabled = input, container = controlStyle.palette.raised)
            notes.applyPalette(chromePalette)
        }
        val fontState = if (onFonts != null) documentFonts?.state?.invoke() else null
        traceReaderUi("AllDoc.route.chrome") {
            chrome.bind(NativeDocumentChromeState(id, input, model.currentTitle, model.loading, info != null,
                searching, query, count, canStep, wholeState?.unavailable ?: (pageState?.unavailable == true),
                pageState?.textFallbackAvailable == true, pageState?.unavailable == true || wholeState?.unavailable == true,
                canFind(), model.canShare, model.canExport, model.outline.isNotEmpty() || model.contentsError != null,
                info?.supportsNotes == true && model.notes.hasContent, model.notesVisible, model.textMode,
                model.horizontalPages, textViewAvailable,
                model.canPresent, info?.continuous == true,
                model.page, info?.pageCount ?: 0, currentSheetTabs(),
                model.sheetPosition.sheet, when { model.sharing -> "Preparing original…"; model.exporting -> "Exporting…"; else -> null },
                chromePalette, textSearch = searching && !pageSearch, canEdit = onEdit != null && model.canEditMarkdown,
                searchFailureDetails = wholeState?.failureDetails,
                fontReport = fontState?.currentDocument, fontUpdate = fontState?.documentUpdate, canZoomPage = canZoomPage(),
                texArticle = model.markdown?.texArticleBody != null))
        }
        updatePresentationBandVisibility()
    }

    private fun currentSheetTabs(): List<NativeDocumentSheet> {
        val workbook = if (model.sheetMode) model.workbook else null
        if (workbook !== tabWorkbook) {
            sheetTabs = workbook?.sheets?.map { NativeDocumentSheet(it.index, it.name) }.orEmpty()
            tabWorkbook = workbook
        }
        return sheetTabs
    }

    private fun preserveNormalChromePosition(previous: NativeReaderPagesState, next: NativeReaderPagesState) {
        if (!previous.active || previous.horizontal || previous.identity != next.identity ||
            previous.positionRevision != next.positionRevision || previous.viewport != next.viewport ||
            next.page !in 0 until next.count || next.fraction !in 0f..1f ||
            previous.count != next.count || previous.aspects != next.aspects ||
            pages.isLayoutRequested || !pages.isShown || pages.isComputingLayout ||
            pages.hasPendingAdapterUpdates() || pages.scrollState != RecyclerView.SCROLL_STATE_IDLE ||
            !pages.canScrollVertically(-1) || !pages.canScrollVertically(1)) return

        val oldTop = pages.paddingTop
        val oldBottom = pages.height - pages.paddingBottom
        val available = (pages.height - 1).coerceAtLeast(0)
        val nextTop = next.leadingInset.coerceIn(0, available)
        val nextBottom = pages.height - next.trailingInset.coerceIn(0, available - nextTop)
        if (oldBottom <= oldTop || nextBottom <= nextTop ||
            (oldTop == nextTop && oldBottom == nextBottom)) return
        val layout = pages.layoutManager as? LinearLayoutManager ?: return
        // Natural scrolling can publish a newer logical anchor before the next page bind.
        // Verify a changed key against the placed first row, as position publication does.
        if ((previous.page != next.page || previous.fraction != next.fraction) &&
            layout.findFirstVisibleItemPosition() != next.page) return
        val saved = pages.saveCheckpoint(previous.page, previous.fraction) ?: return
        if (saved.page !in next.images || previous.images[saved.page]?.crop != next.images[saved.page]?.crop) return
        val row = layout.findViewByPosition(saved.page) ?: return
        val geometry = pages.pageGeometry(saved.page) ?: return
        val crop = geometry.source
        val sourceY = saved.sourceY * geometry.fullHeight
        if (geometry.fullHeight <= 0f || saved.sourceX !in crop.left..crop.right ||
            sourceY !in crop.top..crop.bottom) return

        // A retained checkpoint may have been projected into a different reading interval.
        // Use its source point on the currently measured row, before applying new padding.
        val projected = geometry.itemAt(saved.sourceX, sourceY)
        val x = row.left + projected.x
        val oldY = row.top + projected.y
        val left = pages.paddingLeft
        val right = pages.width - pages.paddingRight
        if (x < left || x >= right || oldY < oldTop || oldY >= oldBottom) return

        val first = geometry.itemAt(crop.left, crop.top)
        val last = geometry.itemAt(crop.right, crop.bottom)
        val top = maxOf(oldTop.toFloat(), nextTop.toFloat(), row.top + minOf(first.y, last.y))
        val bottom = minOf(oldBottom.toFloat(), nextBottom.toFloat(), row.top + maxOf(first.y, last.y))
        if (bottom <= top) return
        // If revealed chrome covers the probe, move to the nearest shared raster pixel.
        // Keep half a pixel inside its edge, including fractional crop bounds.
        val margin = minOf(.5f, (bottom - top) / 2f)
        val y = if (oldY >= top && oldY < bottom) oldY else oldY.coerceIn(top + margin, bottom - margin)
        val point = geometry.sourceAt(projected.x, y - row.top)
        if (point.x !in crop.left..crop.right || point.y !in crop.top..crop.bottom) return
        pages.restoreCheckpoint(saved.copy(
            anchorPage = next.page,
            anchorFraction = next.fraction,
            sourceX = point.x,
            sourceY = point.y / geometry.fullHeight,
            focusX = (x - left) / (right - left),
            focusY = (y - nextTop) / (nextBottom - nextTop),
        ))
    }

    private fun updateTextRunway(id: Long, top: Int, bottom: Int, preserveEnd: Boolean) {
        if (text.paddingLeft == safeLeft && text.paddingTop == top &&
            text.paddingRight == safeRight && text.paddingBottom == bottom) return
        val generation = ++textRunwayGeneration
        val pinEnd = preserveEnd && text.isShown && !text.isLayoutRequested &&
            text.scrollState == RecyclerView.SCROLL_STATE_IDLE &&
            text.canScrollVertically(-1) && !text.canScrollVertically(1)
        text.setContentRunway(safeLeft, top, safeRight, bottom)
        if (!pinEnd) return
        val scrollGeneration = textScrollGeneration
        // The text surface restores its leading source anchor during layout. At the
        // terminal edge, settle the trailing anchor after that placement instead.
        fun settleEnd() {
            text.doOnPreDraw {
                if (generation != textRunwayGeneration || scrollGeneration != textScrollGeneration ||
                    identity != id || !allowed(id) ||
                    currentSurface !== textContainer || searching ||
                    text.scrollState != RecyclerView.SCROLL_STATE_IDLE) return@doOnPreDraw
                if (text.isLayoutRequested) settleEnd()
                else if (text.canScrollVertically(1)) text.scrollBy(0, text.height)
            }
        }
        settleEnd()
    }

    private fun hasTexPreview() = model.info?.let {
        it.format == TexSource.FORMAT && TexSource.isPreview(it.fidelity)
    } == true

    // Page geometry can contain authored header/footer text absent from the semantic body export.
    // Keep this separate from Text view and export availability.
    private fun canFind() = model.info?.let { it.textAvailable || it.supportsPageSearch } == true

    private fun openSearch(id: Long) {
        if (!allowed(id) || model.loading || !canFind()) return
        if (!searching) {
            textBeforeSearch = model.textMode
            pageSearch = model.info?.supportsPageSearch == true && (!model.textMode || model.info?.textAvailable != true)
        }
        // The model publishes mode changes; reentrant binds must already see the Find intent.
        searching = true
        if (!hasTexPreview()) model.setTextMode(!pageSearch, id, retainRaster = true)
        clearTextBackMotion()
        render(); chrome.requestSearchFocus()
    }
    private fun fallbackSearch(id: Long) {
        if (!searching || !pageSearch || model.info?.let { it.textAvailable && !it.windowedText } != true) return
        pageSearch = false
        model.setTextMode(true, id, retainRaster = true)
        render(); chrome.requestSearchFocus()
    }
    private fun stepSearch(delta: Int) {
        when { pageSearch && model.info?.windowedText == true -> wholeFind?.step(delta); pageSearch -> pageFind?.step(delta); else -> text.stepMatch(delta) }
    }
    fun closeSearch(returnFocus: Boolean = false) {
        if (!returnFocus) chrome.cancelSearchFocusReturn()
        if (!searching) return
        val id = identity
        if (id == model.documentId && model.textMode != textBeforeSearch) model.setTextMode(textBeforeSearch, id, retainRaster = true)
        searching = false; pageSearch = false; query = ""; textCount = ""; textCanStep = false
        render()
    }
    override fun prepareHome(): Boolean {
        if (!allowed(identity) || chrome.hasOpenDialog()) return false
        if (currentSurface === textContainer) text.captureInteractionViewport()
        closeSearch()
        finishTransition()
        return allowed(identity)
    }
    override fun handleBack(): Boolean {
        if (transitionOld != null) return true
        if (currentSurface === textContainer && allowed(identity) && !chrome.hasOpenDialog() &&
            text.clearActiveSelection(identity)) return true
        if (chrome.handleBack()) return true
        if (searching) { closeSearch(); return true }
        if (currentSurface === pages && pages.clearActiveSelection(identity)) return true
        if (allowed(identity) && model.textMode) {
            clearTextBackMotion()
            model.choosePageView(model.horizontalPages, identity)
            return true
        }
        return false
    }
    override fun canPredictBack(): Boolean = transitionOld == null && !searching && !chrome.hasOpenDialog() &&
        !model.textMode && !(currentSurface === pages && pages.hasActiveSelection(identity)) &&
        !(currentSurface === textContainer && text.hasActiveSelection(identity))
    override fun followBack(progress: Float): Boolean {
        if (!allowed(identity) || searching || chrome.hasOpenDialog() || !model.textMode || currentSurface !== textContainer ||
            text.hasActiveSelection(identity)) return false
        if (!progress.isFinite()) return false
        val motion = textBackMotion ?: NativeReaderMotion(textContainer) {}.also { textBackMotion = it }
        motion.follow(progress)
        return true
    }
    override fun cancelBack() {
        val motion = textBackMotion ?: return
        motion.reveal {
            if (textBackMotion === motion) textBackMotion = null
            motion.dispose()
        }
    }
    override fun saveState(out: Bundle) {
        out.putLong("documentRouteIdentity", identity); out.putBoolean("documentRouteSearching", searching)
        out.putBoolean("documentRoutePageSearch", pageSearch); out.putBoolean("documentRouteTextBefore", textBeforeSearch)
        out.putString("documentRouteQuery", query)
        out.putInt("documentRouteTextMatch", text.selectedSearchOffset() ?: -1)
        out.putInt("documentRoutePageOrdinal", pageFind?.savePosition()?.ordinal ?: restoredPageOrdinal ?: -1)
        out.putLong("documentRouteWholeOrdinal", wholeFind?.savePosition()?.ordinal ?: restoredWholeOrdinal ?: -1)
        val notesPosition = notes.savePosition()?.takeIf { it.identity == identity && it.identity == model.documentId }
        if (notesPosition != null) {
            out.putBoolean("documentRouteNotesCurrent", notesPosition.currentPageOnly)
            out.putInt("documentRouteNotesPage", notesPosition.page)
            out.putInt("documentRouteNotesFirst", notesPosition.firstItem)
            out.putInt("documentRouteNotesOffset", notesPosition.offset)
        } else {
            out.remove("documentRouteNotesCurrent")
            out.remove("documentRouteNotesPage")
            out.remove("documentRouteNotesFirst")
            out.remove("documentRouteNotesOffset")
        }
        if (currentSurface === pages && pages.parent === surface && transitionOld == null && !searching &&
            identity == model.documentId && !model.loading && model.error == null) {
            pages.saveCheckpoint(model.anchorPage, model.pageFraction)?.let {
                out.putBundle("documentRoutePageCheckpoint", it.toBundle())
            }
        }
        chrome.saveState(out)
    }
    override fun restoreState(saved: Bundle) { pendingRestore = Bundle(saved); if (identity == model.documentId) { identity = Long.MIN_VALUE; render() } }
    internal fun dumpPageFrame(prefix: String, writer: java.io.PrintWriter) {
        if (!app.smallthingz.alldoc.BuildConfig.DEBUG) return
        writer.println("${prefix}alldocPageRoute=" + org.json.JSONObject()
            .put("documentEpoch", identity).put("active", active).put("resumed", resumed)
            .put("disposed", disposed).put("pagesCurrentSurface", currentSurface === pages)
            .put("status", if (disposed || !active || !resumed || currentSurface !== pages) "unavailable" else "active")
            .put("transitionActive", transitionOld != null))
        pages.dumpPageFrame(prefix, writer)
    }

    override fun dispose() {
        if (disposed) return
        model.bindAppearanceDiagramOwner(appearanceDiagramOwner, false)
        readingEscape = null; presentationBandOwner = null
        openingProgress.setPresentationActive(false)
        bindOpeningCancelOwner(null)
        opening.close(); textStatusViewport.close()
        disposed = true; activity.lifecycle.removeObserver(lifecycle); searchCollector?.cancel(); pageFind?.close(); wholeFind?.close()
        finishTransition()
        shortcut?.dispose(); shortcut = null
        pages.dispose(); text.dispose(); worksheet.dispose(); notes.release(); chrome.dispose(); model.flushDocumentState()
    }
    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density + .5f).toInt()
    private fun syncReadingDirection() {
        surface.layoutDirection = root.layoutDirection
        notes.layoutDirection = root.layoutDirection
    }
}

/** The GONE notice is excluded from this route's FrameLayout measurement. Reveal requests its layout. */
internal fun updateReaderSelectionNoticeMargins(notice: View, left: Int, right: Int, bottom: Int) {
    val params = notice.layoutParams as FrameLayout.LayoutParams
    if (params.leftMargin == left && params.rightMargin == right && params.bottomMargin == bottom) return
    params.setMargins(left, 0, right, bottom)
    if (notice.visibility != View.GONE) notice.layoutParams = params
}
