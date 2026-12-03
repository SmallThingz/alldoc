package app.smallthingz.alldoc.ui

import android.content.Context
import android.content.res.Configuration
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Rect
import android.text.Layout
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Parcelable
import android.text.format.DateUtils
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.paging.LoadState
import androidx.core.view.ViewCompat
import androidx.core.view.doOnLayout
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.core.takeScalarSafe
import app.smallthingz.alldoc.state.LibraryCategory
import app.smallthingz.alldoc.state.LibrarySort
import app.smallthingz.alldoc.state.LibraryDocument
import app.smallthingz.alldoc.state.LibraryRoot
import app.smallthingz.alldoc.state.LibraryFolderEntry
import app.smallthingz.alldoc.state.LibraryFolderKey
import app.smallthingz.alldoc.state.LibraryFolderPath
import app.smallthingz.alldoc.state.LibraryFolderSnapshot
import app.smallthingz.alldoc.state.LibraryHierarchyState
import app.smallthingz.alldoc.sources.LibraryScanProgress
import app.smallthingz.alldoc.state.StoredDocument
import app.smallthingz.alldoc.state.RecentUndoRestoration
import smallthingz.ui.alldoc.AllDocHomeActions
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.alldoc.AllDocHomeTopBar
import smallthingz.ui.reverb.ReverbDesign
import smallthingz.ui.alldoc.AllDocHomeNavigation
import smallthingz.ui.components.NativeDeterminateLinearProgress
import smallthingz.ui.components.NativeChoice
import smallthingz.ui.components.NativeSurface
import smallthingz.ui.components.NativeSurfaceStyle
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.components.NativeTextRole
import smallthingz.ui.dsl.child
import smallthingz.ui.dsl.nativeView
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.interaction.view.isNativeClickActivationKey
import smallthingz.ui.scroll.NativeScrollIndicatorScrollView
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Paging positions belong to the caller's differ, and are verified again at activation. */
internal data class NativeReaderHomeState(
    val active: Boolean = true,
    val recent: List<StoredDocument> = emptyList(),
    val recentLoading: Boolean = false,
    val recentHistoryAvailable: Boolean = true,
    val hasMarkdownDrafts: Boolean = false,
    val resumeLookupPending: Boolean = false,
    val recentDismissPending: Set<String> = emptySet(),
    val recentUndoRestoration: RecentUndoRestoration? = null,
    val currentTitle: String? = null,
    val currentHash: String? = null,
    val currentAvailable: Boolean = true,
    val currentRecentVisible: Boolean = true,
    val currentPage: Int? = null,
    val currentPageCount: Int? = null,
    val currentPageIsSlide: Boolean = false,
    val currentLocationLabel: String? = null,
    val previews: Map<String, Bitmap> = emptyMap(),
    val entries: List<LibraryEntry?> = emptyList(),
    val refresh: LoadState = LoadState.NotLoading(false),
    val append: LoadState = LoadState.NotLoading(false),
    val prepend: LoadState = LoadState.NotLoading(false),
    val libraryPreviews: Map<Long, LibraryCover> = emptyMap(),
    val libraryScanning: Boolean = false,
    val libraryScanProgress: LibraryScanProgress? = null,
    val folderRoots: List<LibraryRoot> = emptyList(),
    val folderPath: LibraryFolderPath? = null,
    val folderAnchorKey: LibraryFolderKey? = null,
    val folderNavigationLoading: Boolean = false,
    val folderNavigationError: String? = null,
    val folderChildren: List<LibraryFolderEntry?> = emptyList(),
    val folderChildrenRefresh: LoadState = LoadState.NotLoading(false),
    val folderChildrenAppend: LoadState = LoadState.NotLoading(false),
    val folderChildrenPrepend: LoadState = LoadState.NotLoading(false),
    val folderRootsLoading: Boolean = false,
    val folderRootsError: String? = null,
    val selectedFolderRoot: String? = null,
    val folderEntries: List<LibraryEntry?> = emptyList(),
    val folderRefresh: LoadState = LoadState.NotLoading(false),
    val folderAppend: LoadState = LoadState.NotLoading(false),
    val folderPrepend: LoadState = LoadState.NotLoading(false),
    val folderQuery: String = "",
    val folderEditingQuery: String? = null,
    val folderSort: LibrarySort = LibrarySort.MODIFIED_DESC,
    val folderPreviews: Map<Long, LibraryCover> = emptyMap(),
    val libraryScanError: String? = null,
    val libraryAccessGranted: Boolean = false,
    val hiddenTypes: Set<LibraryCategory> = emptySet(),
    val librarySort: LibrarySort = LibrarySort.MODIFIED_DESC,
    val libraryTypesEnabled: Boolean = true,
    val colors: NativeHomeColors,
)

private fun View.hasHomeAccessibilityFocus(includeVirtual: Boolean = false): Boolean {
    if (isAccessibilityFocused) return true
    if (includeVirtual) accessibilityNodeProvider?.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)?.let {
        it.recycle()
        return true
    }
    if (this is ViewGroup) {
        for (index in 0 until childCount) {
            if (getChildAt(index).hasHomeAccessibilityFocus(includeVirtual)) return true
        }
    }
    return false
}

internal class NativeReaderHome(context: Context) : LinearLayout(context) {
    var onOpen: () -> Unit = {}
    var onSettings: () -> Unit = {}
    var onAbout: () -> Unit = {}
    var onRecent: (String) -> Unit = {}
    var onRecentRetry: () -> Unit = {}
    var onMarkdownDrafts: () -> Unit = {}
    var onResume: () -> Unit = {}
    var onDismissRecent: (StoredDocument) -> Boolean = { false }
    var onRecentUndoRestorationConsumed: (RecentUndoRestoration) -> Boolean = { false }
    var onCancelResume: () -> Unit = {}
    var onLibrary: (LibraryDocument) -> Unit = {}
    var isLibraryCategoryExcluded: (LibraryCategory) -> Boolean = { it in state.hiddenTypes }
    var isLibraryEmptyResultCurrent: () -> Boolean = { true }
    var onLibraryAccess: () -> Unit = {}
    var onLibraryFilter: (String, LibraryCategory?) -> Unit = { _, _ -> }
    var onLibraryBrowseReturn: ((LibraryBrowseReturn) -> Unit)? = null
    var onHiddenTypesChange: (Set<LibraryCategory>) -> Unit = {}
    var onLibrarySortChange: (LibrarySort) -> Unit = {}
    var onLibrarySelected: (Boolean) -> Unit = {}
    var onLibraryVisible: (List<LibraryDocument>) -> Unit = {}
    var onFolderSelected: (String?) -> Unit = {}
    var onFolderEnter: (LibraryFolderPath, LibraryFolderKey) -> Unit = { _, _ -> }
    var onFolderNavigate: (LibraryFolderPath, Int, LibraryFolderKey?) -> Unit = { _, _, _ -> }
    var onFolderChildAnchor: (LibraryFolderPath, LibraryFolderKey?) -> Unit = { _, _ -> }
    var onFolderChildAccess: (Int) -> Unit = {}
    var onFolderChildrenRetry: () -> Unit = {}
    var onFolderNavigationRetry: () -> Unit = {}
    var onFolderRootsRetry: () -> Unit = {}
    var onFolderAccess: (Int) -> Unit = {}
    var onFolderRetry: () -> Unit = {}
    var onFolderFilter: (String, LibraryCategory?) -> Unit = { _, _ -> }
    var onFolderSortChange: (LibrarySort) -> Unit = {}
    var onLibraryScrolling: (Boolean) -> Unit = {}
    var onFolderVisible: (List<LibraryDocument>) -> Unit = {}
    var onRecentVisible: (List<StoredDocument>, List<String>) -> Unit = { _, _ -> }
    var onPreviewRequest: (String) -> Unit = {}
    var onRefresh: () -> Unit = {}
    var onRetry: () -> Unit = {}
    var onPagingAccess: (Int) -> Unit = {}
    var onTabSelected: () -> Unit = {}
    var inputAllowed: () -> Boolean = { true }

    private val recentState = NativeRecentScrollState()
    private val libraryState = NativeLibraryScrollState()
    private val folderState = NativeLibraryScrollState()
    private val recentView = NativeHomeCollectionView(context, false)
    private val libraryView = NativeHomeCollectionView(context, true)
    private val folderView = NativeHomeCollectionView(context, false, pagedList = true)
    private val controls = NativeLibraryControls(context)
    private val initialPalette = nativeSystemControlPalette(context)
    private var upperChromeHeightLimit = Int.MAX_VALUE
    private var budgetCompactHeader = false
    private val upperChrome = nativeView(context, ::LinearLayout) { orientation = VERTICAL }
    // Retain all action Views and their owner while the constrained window scrolls the upper chrome.
    private val upperChromeViewport = object : NativeScrollIndicatorScrollView(context) {
        private var down: MotionEvent? = null
        private var inputRetired = false

        fun reconcileAdmission(): Boolean {
            if (this@NativeReaderHome.allowed() && isAttachedToWindow && isShown && hasWindowFocus()) {
                inputRetired = false
                return true
            }
            retireInput()
            return false
        }

        fun retireInput() {
            if (inputRetired) return
            inputRetired = true
            val cancel = down
            down = null
            if (cancel != null) {
                cancel.action = MotionEvent.ACTION_CANCEL
                try {
                    super.dispatchTouchEvent(cancel)
                } finally {
                    cancel.recycle()
                }
            }
            // Replace pending platform scroll motion at the current in-range offset.
            if (isLaidOut && (canScrollVertically(-1) || canScrollVertically(1))) super.fling(0)
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (!reconcileAdmission()) return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    down?.recycle()
                    down = MotionEvent.obtainNoHistory(event)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (down == null) return false
                    down?.recycle()
                    down = null
                }
                else -> if (down == null) return false
            }
            val handled = super.dispatchTouchEvent(event)
            if (!handled && event.actionMasked == MotionEvent.ACTION_DOWN) {
                down?.recycle()
                down = null
            }
            return handled
        }

        override fun onGenericMotionEvent(event: MotionEvent): Boolean =
            reconcileAdmission() && super.onGenericMotionEvent(event)

        override fun dispatchKeyEvent(event: KeyEvent): Boolean =
            reconcileAdmission() && super.dispatchKeyEvent(event)

        override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
            if (action == android.view.accessibility.AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS)
                return super.performAccessibilityAction(action, arguments)
            return reconcileAdmission() && super.performAccessibilityAction(action, arguments)
        }

        override fun requestChildRectangleOnScreen(child: View, rectangle: Rect, immediate: Boolean): Boolean =
            reconcileAdmission() && super.requestChildRectangleOnScreen(child, rectangle, immediate)

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            // Platform size changes may also start a smooth reveal for the focused child.
            if (reconcileAdmission()) super.onSizeChanged(w, h, oldw, oldh)
        }

        override fun canScrollVertically(direction: Int): Boolean {
            // The base View predicate omits the last pixel of forward scroll.
            val range = computeVerticalScrollRange() - computeVerticalScrollExtent()
            return if (direction < 0) scrollY > 0 else scrollY < range
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val height = if (upperChromeHeightLimit == Int.MAX_VALUE) heightMeasureSpec else {
                val available = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED)
                    upperChromeHeightLimit else minOf(upperChromeHeightLimit, MeasureSpec.getSize(heightMeasureSpec))
                MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST)
            }
            super.onMeasure(widthMeasureSpec, height)
        }
    }.apply {
        isFocusable = false
        overScrollMode = OVER_SCROLL_NEVER
        addView(upperChrome, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        bindIndicator(initialPalette, ReverbDesign.appearance.scrollIndicator)
    }
    private val homeActions = AllDocHomeActions(context, ReverbDesign.appearance)
    private fun newScanStatus() = NativeText(context, initialPalette, NativeTextStyle(12f, 16f), NativeTextRole.MUTED).apply {
        includeFontPadding = false
        setPadding(context.readerDp(16), context.readerDp(4), context.readerDp(16), context.readerDp(4))
    }
    private val scanStatus = newScanStatus().apply { visibility = View.GONE }
    private val scanStatusMeasure by lazy(::newScanStatus)
    private var scanStatusPending = false
    private var laidOutScanStatusHeight = 0
    private var adjustingScanStatusAnchor = false
    private val message = NativeText(context, initialPalette).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val retry = homeActions.retry("Retry", initialPalette) {
        if (canRetryLibrary()) {
            if (tab == 1 && state.refresh is LoadState.Error) onRetry() else onRefresh()
        }
    }
    private val progressSlot = ReaderProgressSlot(FrameLayout(context).apply { tag = "library-progress-slot" })
    private var progressAccent = initialPalette.accent
    private var progressTrack = initialPalette.raised
    private val pullingProgress = NativeDeterminateLinearProgress(context, progressAccent, progressTrack,
        resources.displayMetrics.density).apply { id = View.generateViewId() }
    private val loadingProgressHolder = lazy {
        readerIndeterminateProgress(context, progressAccent, progressTrack, readerProgressScope(this)).apply {
            id = View.generateViewId()
            AllDocAppearance.bindProgress(this, controlStyle?.palette ?: initialPalette)
        }
    }
    private val loadingProgress by loadingProgressHolder
    private val headerBar = AllDocHomeTopBar(context, initialPalette, ReverbDesign.appearance,
        aboutLabel = "About AllDoc",
        openLabel = context.getString(R.string.action_open), settingsLabel = "Settings",
        identityIcon = context.getDrawable(R.mipmap.ic_launcher),
        openIcon = context.getDrawable(R.drawable.ic_reader_folder_open),
        settingsIcon = context.getDrawable(R.drawable.ic_reader_settings),
        onAbout = { runHeaderAction(onAbout) },
        onOpen = { runHeaderAction(onOpen) }, onSettings = { runHeaderAction(onSettings) })
    private val open = headerBar.open
    private val settings = headerBar.settings
    private val brand = headerBar.identity
    private val header = nativeView(context, ::FrameLayout)
    private val headerSurface = NativeSurface(context, NativeSurfaceStyle(initialPalette.surface, cornerRadiusDp = 0f,
        noise = false, noiseSeed = NoiseDrawable.SEED_TOP_BAR))
    private val inlineRecentTitle = NativeText(context, initialPalette, NativeTextStyle(18f, 24f, 600)).apply {
        tag = "inline-recent-heading"; maxLines = 1; ellipsize = null; visibility = View.GONE
        ViewCompat.setAccessibilityHeading(this, true)
    }
    private val inlineRecentDrafts = readerAction(context, "", initialPalette) {
        if (inlineRecentHeading && allowed() && header.isShown && hasWindowFocus()) displayedRecent.firstOrNull()
            ?.takeIf { it.key == "markdown-drafts" && it.actionLabel != null }
            ?.let { recentAction(it, NativeHomeCollectionView.OPEN) }
    }.apply { tag = "inline-recent-drafts"; visibility = View.GONE }
    private val tabChoices = listOf(
        NativeChoice("recents", "Recents", context.getDrawable(R.drawable.ic_reader_history)?.mutate(), contentDescription = "Recents"),
        NativeChoice("library", "Library", context.getDrawable(R.drawable.ic_reader_description)?.mutate(), contentDescription = "Library"),
        NativeChoice("folders", "Folders", context.getDrawable(R.drawable.ic_reader_folder_open)?.mutate(), contentDescription = "Folders"),
    )
    private val navigation = AllDocHomeNavigation.create(context, initialPalette).apply {
        bind(tabChoices, "recents")
        onSelectionRequest = { id ->
            selectTab(when (id) { "library" -> 1; "folders" -> 2; else -> 0 })
        }
    }
    private val navigationViewport = AllDocHomeNavigation.scrollHost(context, navigation).apply {
        // Retained font metrics can resize the tab row without resizing Home itself.
        navigation.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop)
                navigation.post { revealSelectedNavigation() }
        }
    }
    private val navigationRevealBounds = Rect()
    private var controlStyle: NativeControlStyle? = null
    private var controlStyleColors: NativeHomeColors? = null
    private lateinit var state: NativeReaderHomeState
    private var tab = 0
    private var query = ""
    private data class LibraryBrowseAnchor(val target: LibraryBrowseTarget, val sort: LibrarySort,
        val hiddenTypes: Set<LibraryCategory>, val width: Int, val compact: Boolean, val offset: Int,
        val request: LibraryBrowseReturn? = null, val appliedCompact: Boolean? = null,
        val grid: LibraryGridSnapshot? = null)
    private data class LibraryGridShape(val width: Int, val height: Int, val spans: Int, val direction: Int,
        val density: Float, val metrics: NativeHomeMetrics, val densityStep: Int)
    private data class LibraryGridSnapshot(val shape: LibraryGridShape, val rows: List<NativeHomeItem>,
        val state: Parcelable)
    private var libraryBrowseAnchor: LibraryBrowseAnchor? = null
    private var densityStep = 0
    private var requested = emptySet<String>()
    private var lastRecent: Pair<List<StoredDocument>, List<String>>? = null
    private var lastLibrary: List<LibraryDocument>? = null
    private var lastFolder: List<LibraryDocument>? = null
    private data class CollectionPresentation(
        val tab: Int, val query: String, val densityStep: Int,
        val shortHeight: Boolean, val compactRows: Boolean, val compactSearch: Boolean,
        val imeVisible: Boolean, val headerCollapsed: Boolean, val inputAdmitted: Boolean,
        val width: Int, val height: Int, val direction: Int, val density: Float, val metrics: NativeHomeMetrics,
    )
    private var lastCollectionPresentation: CollectionPresentation? = null
    private fun collectionPresentation() = CollectionPresentation(tab, query, densityStep,
        shortHeight, compactLibraryRows, compactLibrarySearch, searchImeVisible, headerCollapsed,
        content.acceptsCollectionInput(), width, height, layoutDirection, resources.displayMetrics.density,
        nativeHomeMetrics(context))
    private var displayedRecent = emptyList<NativeHomeItem>()
    private var displayedLibrary = emptyList<NativeHomeItem>()
    private var projectedLibraryState: NativeReaderHomeState? = null
    private var displayedFolders = emptyList<NativeHomeItem>()
    private data class FolderRootAnchor(val key: String?, val index: Int, val offset: Int)
    private var folderRootAnchor: FolderRootAnchor? = null
    private var pendingFolderRootReturn = false
    private data class FolderTrailAnchor(val key: String?, val child: LibraryFolderKey?, val offset: Int,
        val headerCollapsed: Boolean? = null,
        val filterScope: Triple<String, LibrarySort, Set<LibraryCategory>>? = null,
        val refreshSnapshot: LibraryFolderSnapshot? = null)
    private data class FolderKeyboardOpener(val parent: LibraryFolderPath, val child: LibraryFolderKey,
        val filterScope: Triple<String, LibrarySort, Set<LibraryCategory>>)
    private class FolderKeyboardReturn(val source: LibraryFolderPath, val opener: FolderKeyboardOpener) {
        var checkedChildren: List<LibraryFolderEntry?>? = null
        var openerInChildren = false
    }
    // Entries follow the shared folder trail and are pruned as its paths diverge.
    private val folderKeyboardOpeners = mutableMapOf<Int, FolderKeyboardOpener>()
    private var returningFolderFocus: FolderKeyboardReturn? = null
    private var confirmingFolderKey = false
    private val homeFocusListener = ViewTreeObserver.OnGlobalFocusChangeListener { _, focus ->
        libraryView.onLibraryInputFocusChanged(focus)
        if (focus != null && !folderView.hasFocus()) returningFolderFocus = null
    }
    private var folderTrailRoot: String? = null
    private var folderTrailUris = emptyList<String>()
    private val folderTrailAnchors = ArrayList<FolderTrailAnchor?>()
    private var folderTrailFilter: Triple<String, LibrarySort, Set<LibraryCategory>>? = null
    private var renderedFolderPath: Pair<String, List<String>>? = null
    private var pendingFolderAnchor: FolderTrailAnchor? = null
    private var folderHeaderRestoring = false
    private var restoredFolderPosition = false
    private var lastFolderChildAnchor: Pair<LibraryFolderPath, LibraryFolderKey?>? = null
    private var controlsScope = -1
    private val querySelections = arrayOfNulls<NativeLibraryQuerySnapshot>(3)
    private var lastCollectionScrolling = false
    private var tabPosition = 0f
    private val sectionViews by lazy { arrayOf(recentView, libraryView, folderView) }
    private var selectedLibrary = false

    private fun sectionId(index: Int): String = when (index) {
        1 -> "library"
        2 -> "folders"
        else -> "recents"
    }

    private fun selectedFolder(value: NativeReaderHomeState) =
        value.folderRoots.firstOrNull { it.uri == value.selectedFolderRoot }

    private fun activeCollection() = sectionViews[tab.coerceIn(0, 2)]
    private var undoViewport: RecentUndoViewportCapture? = null
    private var observation: Job? = null
    private var libraryViewportObservation: Job? = null
    private var retired = false
    private var searchImeVisible = false
    private var compactLibrarySearch = false
    private var compactLibraryRows = false
    private var reconciliationPending = false
    private val reconcileRenderedState = Runnable {
        reconciliationPending = false
        if (!retired && isAttachedToWindow) {
            if (scanStatusPending && !scanStatusMotionActive()) renderScanStatus()
            if (::state.isInitialized && (pendingFolderRootReturn || folderHeaderRestoring || pendingFolderAnchor?.refreshSnapshot != null)) {
                reconcileFolderNavigation(state)
                content.expandHeaderIfResultsFit()
            }
            reconcileLibraryBrowse()
            publishVisible()
            reconcileUndo()
        }
    }
    private var presentedCurrentHash: String? = null
    private var hasPresentedCurrent = false
    private var headerCollapsed = false
    private var stackedHeader = false
    private var shortHeight = false
    private var inlineRecentHeading = false
    private var restoreRecentHeadingKeyboardFocus = false
    private val recentHeadingVisibleBounds = Rect()
    private var recentDraftsAccessibilityWindow: IBinder? = null
    private val restoreRecentDraftsAccessibilityFocus = Runnable { finishRecentDraftsAccessibilityFocus() }
    private var recentHeadingReflowPending = false
    private var recentHeadingReflowPosted = false
    private val recentHeadingReflow = Runnable {
        recentHeadingReflowPosted = false
        if (canFinishRecentHeadingReflow()) requestLayout()
    }
    private enum class HeaderFocusRole { LICENSES, ABOUT, OPEN, SETTINGS, DRAFTS }
    private var restoredHeaderFocus: HeaderFocusRole? = null
    private var restoredHeaderFocusAdmitted = false
    private var pulling = false
    private var pullFraction = 0f
    private var restoredFilterPending = false
    private var tabMotion: ValueAnimator? = null
    private var motionGeneration = 0
    private var refreshActionId = View.NO_ID
    private var refreshKeyDownTime = Long.MIN_VALUE
    private var refreshKeyDeviceId = Int.MIN_VALUE

    private enum class PagerPhase { OFF, CANDIDATE, YIELDED, CLAIMED, CANCELLED }

    private val content = object : FrameLayout(context) {
        private var downX = 0f
        private var downY = 0f
        private var gestureTab = -1
        private var gestureWidth = 0
        private var gestureLayoutDirection = View.LAYOUT_DIRECTION_LTR
        private var pointerId = -1
        private var singlePointerGesture = false
        private var gestureMode = 0
        private var collectionOrigin = false
        private var pagerOrigin = false
        private var pagerDelta = 0
        private var pagerPhase = PagerPhase.OFF
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var ownerGeneration = 0L
        // A child CANCEL (interception or pinch) does not end the outer physical sequence.
        private var sequenceGeneration: Long? = null
        private var deferHeaderForSequence = false
        private var pointerDispatchDepth = 0
        private var windowInputActive = false
        private var ownerWasAdmitted = false
        private var requestedHeaderCollapsed = false
        private var headerRender: Runnable? = null

        private fun admitted() = allowed() && this@NativeReaderHome.isEnabled && isEnabled && windowInputActive && tabMotion == null
        private fun ownsSequence() = sequenceGeneration == ownerGeneration && admitted() && tab == gestureTab &&
            width == gestureWidth && layoutDirection == gestureLayoutDirection
        private fun headerLayoutBlocked() = pointerDispatchDepth != 0 || deferHeaderForSequence
        private fun inward(event: MotionEvent): Float {
            val physical = downX - event.rawX
            val logical = if (gestureLayoutDirection == View.LAYOUT_DIRECTION_RTL) -physical else physical
            return logical * if (pagerDelta == 0) 1 else pagerDelta
        }
        private fun matchesPointer(event: MotionEvent) = event.pointerCount == 1 && event.getPointerId(0) == pointerId

        fun acceptsCollectionInput() = admitted()
        fun canChangeSearchPresentation(): Boolean = !admitted() ||
            !headerLayoutBlocked() && searchCollection().scrollState == RecyclerView.SCROLL_STATE_IDLE &&
                !searchCollection().hasHomeAccessibilityFocus()
        fun refreshHeaderPresentation() { scheduleHeaderRender() }
        fun hasCurrentPointerSequence() = sequenceGeneration == ownerGeneration
        fun defersScanStatusLayout() = headerLayoutBlocked()

        fun setWindowInputActive(active: Boolean) {
            windowInputActive = active
            reconcileAdmission()
        }

        fun reconcileAdmission() {
            val current = admitted()
            if (current == ownerWasAdmitted) return
            ownerWasAdmitted = current
            if (!current) invalidateOwner()
            else if (sequenceGeneration != null && sequenceGeneration != ownerGeneration) {
                // Android can drop the old terminal during an app/owner switch. An explicit
                // owner return releases layout deferral, while the token still rejects its tail.
                deferHeaderForSequence = false
                scheduleHeaderRender()
            }
        }

        fun invalidateOwner(endSequence: Boolean = false, releaseHeaderDeferral: Boolean = false) {
            ownerGeneration++
            requestedHeaderCollapsed = headerCollapsed
            headerRender?.let { removeCallbacks(it) }
            headerRender = null
            pagerPhase = if (gestureMode != 0 || pagerPhase == PagerPhase.CLAIMED || pagerPhase == PagerPhase.CANCELLED) {
                PagerPhase.CANCELLED
            } else PagerPhase.YIELDED
            pulling = false
            pullFraction = 0f
            renderLibraryProgress()
            if (releaseHeaderDeferral) deferHeaderForSequence = false
            if (endSequence) {
                sequenceGeneration = null
                deferHeaderForSequence = false
                gestureMode = 0
                collectionOrigin = false
                pagerOrigin = false
                pagerPhase = PagerPhase.OFF
            }
        }

        fun resetHeader() {
            retireFolderHeaderRestoration()
            invalidateOwner(releaseHeaderDeferral = true)
            headerCollapsed = false
            requestedHeaderCollapsed = false
        }

        fun restoreFolderHeader(collapse: Boolean) {
            requestedHeaderCollapsed = collapse && !headerControlsHaveFocus()
            applyHeaderState()
            updateSearchImePresentation()
        }

        fun requestHeader(collapse: Boolean, fromScroll: Boolean = true) {
            if (!admitted() || !isSearchSection()) return
            if (fromScroll && pointerDispatchDepth != 0 && !ownsSequence()) return
            requestedHeaderCollapsed = collapse
            scheduleHeaderRender()
        }

        fun expandHeaderIfResultsFit() {
            if (tab == 2 && ::state.isInitialized && (state.folderNavigationLoading || folderHeaderRestoring ||
                    pendingFolderAnchor != null && state.folderNavigationError == null ||
                    this@NativeReaderHome.isLayoutRequested || !folderLayoutSettled())) return
            if (isSearchSection() && !searchCollection().canScrollVertically(-1) && !searchCollection().canScrollVertically(1)) {
                requestHeader(false, fromScroll = false)
            }
        }

        private fun scheduleHeaderRender() {
            val searchChanged = (compactLibrarySearch != requestedCompactLibrarySearch() ||
                compactLibraryRows != requestedCompactLibraryRows() || searchCollection().hasPendingCompactLibraryColumns) &&
                canChangeSearchPresentation()
            if ((!searchChanged && requestedHeaderCollapsed == headerCollapsed) || headerLayoutBlocked() || headerRender != null ||
                !isAttachedToWindow || !admitted() || !isSearchSection()) return
            val generation = ownerGeneration
            val update = object : Runnable {
                override fun run() {
                    if (headerRender !== this) return
                    headerRender = null
                    if (generation == ownerGeneration && isAttachedToWindow && admitted() && isSearchSection() && !headerLayoutBlocked()) {
                        renderPostedHeader()
                    }
                }
            }
            headerRender = update
            post(update)
        }

        fun applyHeaderState() {
            if (headerLayoutBlocked() || !isAttachedToWindow || !admitted() || !isSearchSection()) return
            // Keyboard or accessibility focus may have entered since the scroll request.
            if (requestedHeaderCollapsed && headerControlsHaveFocus()) requestedHeaderCollapsed = false
            headerCollapsed = requestedHeaderCollapsed
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            pointerDispatchDepth++
            try {
                reconcileAdmission()
                val action = event.actionMasked
                var settlingCollection: NativeHomeCollectionView? = null
                if (action == MotionEvent.ACTION_DOWN) {
                    if (sequenceGeneration != null) invalidateOwner(endSequence = true)
                    sequenceGeneration = ownerGeneration
                    deferHeaderForSequence = admitted()
                    if (!admitted()) invalidateOwner()
                    downX = event.rawX; downY = event.rawY
                    pointerId = event.getPointerId(0); gestureTab = tab
                    gestureWidth = width; gestureLayoutDirection = layoutDirection
                    singlePointerGesture = event.pointerCount == 1
                    gestureMode = 0; pagerPhase = PagerPhase.OFF
                    val collection = activeCollection()
                    collectionOrigin = admitted() && collection.isPointerInputAdmitted && event.pointerCount == 1 && collection.visibility == View.VISIBLE &&
                        event.x >= collection.left && event.x < collection.right && event.y >= collection.top && event.y < collection.bottom
                    if (tab == 2 && collectionOrigin) retireAutomaticFolderAnchor()
                    if (tab == 1 && collectionOrigin && query.isBlank()) retireLibraryBrowse()
                    val edge = context.readerDp(32)
                    val logicalX = if (gestureLayoutDirection == View.LAYOUT_DIRECTION_RTL) width - event.x else event.x
                    pagerDelta = when {
                        logicalX >= width - edge && tab < 2 -> 1
                        logicalX <= edge && tab > 0 -> -1
                        else -> 0
                    }
                    pagerOrigin = collectionOrigin && pagerDelta != 0
                    if (pagerOrigin && collection.scrollState == RecyclerView.SCROLL_STATE_SETTLING) settlingCollection = collection
                } else {
                    if (sequenceGeneration == null) return false
                    if (sequenceGeneration == ownerGeneration && !ownsSequence()) invalidateOwner()
                    if (sequenceGeneration != ownerGeneration) {
                        // Do not forward a retired stream into a reactivated child. Normal
                        // interception cancels its old target; consume the tail without action.
                        pagerPhase = PagerPhase.CANCELLED
                        gestureMode = 3
                        super.requestDisallowInterceptTouchEvent(false)
                    }
                    if (!matchesPointer(event) || action == MotionEvent.ACTION_CANCEL) {
                        singlePointerGesture = false
                        pulling = false
                        pullFraction = 0f
                        renderLibraryProgress()
                        pagerPhase = if (gestureMode != 0 || pagerPhase == PagerPhase.CLAIMED || pagerPhase == PagerPhase.CANCELLED) {
                            PagerPhase.CANCELLED
                        } else PagerPhase.YIELDED
                    } else if (action == MotionEvent.ACTION_MOVE && pagerPhase == PagerPhase.CANDIDATE) {
                        val dx = inward(event)
                        val dy = kotlin.math.abs(event.rawY - downY)
                        if (!ownsSequence() || dx < -slop || dy > slop && dy >= kotlin.math.abs(dx)) {
                            pagerPhase = PagerPhase.YIELDED
                        } else if (dx > slop * 2 && dx > dy * 1.5f) {
                            pagerPhase = PagerPhase.CLAIMED
                            gestureMode = 1
                            // Only this proven settling edge gesture releases the child's disallow.
                            // Normal dispatch/onIntercept then delivers the child's framework CANCEL.
                            super.requestDisallowInterceptTouchEvent(false)
                        }
                    }
                }
                try {
                    val handled = super.dispatchTouchEvent(event)
                    if (action == MotionEvent.ACTION_DOWN) {
                        val settling = settlingCollection
                        if (settling != null) {
                            pagerPhase = if (handled && ownsSequence() && settling.isPointerInputAdmitted && settling.isPointerSequenceActive &&
                                settling.scrollState == RecyclerView.SCROLL_STATE_DRAGGING) PagerPhase.CANDIDATE else PagerPhase.YIELDED
                        }
                        if (!handled) {
                            sequenceGeneration = null
                            deferHeaderForSequence = false
                            collectionOrigin = false; pagerOrigin = false
                            scheduleHeaderRender()
                        }
                    }
                    return handled || pagerPhase == PagerPhase.CANCELLED
                } finally {
                    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                        if (action == MotionEvent.ACTION_CANCEL) invalidateOwner()
                        sequenceGeneration = null
                        deferHeaderForSequence = false
                        gestureMode = 0; pagerPhase = PagerPhase.OFF
                        collectionOrigin = false; pagerOrigin = false
                        expandHeaderIfResultsFit()
                        scheduleHeaderRender()
                        if (tab == 0) this@NativeReaderHome.requestLayout()
                    }
                }
            } finally {
                pointerDispatchDepth--
                scheduleHeaderRender()
                scheduleScanStatusAfterMotion()
            }
        }

        override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
            if (pagerPhase == PagerPhase.CLAIMED || pagerPhase == PagerPhase.CANCELLED) return true
            if (event.actionMasked != MotionEvent.ACTION_MOVE || !ownsSequence() || !singlePointerGesture || !matchesPointer(event)) return false
            val dx = inward(event)
            val dy = event.rawY - downY
            if (pagerPhase == PagerPhase.OFF && pagerOrigin && dx > slop * 2 && dx > kotlin.math.abs(dy) * 1.5f) {
                pagerPhase = PagerPhase.CLAIMED
                gestureMode = 1
            } else if (collectionOrigin && refreshReady() && !libraryView.canScrollVertically(-1) &&
                dy > slop * 3 && dy > kotlin.math.abs(dx) * 1.5f) {
                gestureMode = 2
                pulling = true
                pullFraction = (dy / context.readerDp(64)).coerceIn(0f, 1f)
                renderLibraryProgress()
            }
            return gestureMode != 0
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (gestureMode == 0) return false
            if (event.actionMasked == MotionEvent.ACTION_MOVE && gestureMode == 2 && pagerPhase != PagerPhase.CANCELLED &&
                ownsSequence() && singlePointerGesture && matchesPointer(event)) {
                pullFraction = ((event.rawY - downY) / context.readerDp(64)).coerceIn(0f, 1f)
                renderLibraryProgress()
            } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                val threshold = context.readerDp(64)
                if (ownsSequence() && singlePointerGesture && matchesPointer(event)) {
                    if (gestureMode == 1 && pagerPhase == PagerPhase.CLAIMED && pagerDelta != 0 && inward(event) >= threshold) selectTab(gestureTab + pagerDelta)
                    if (gestureMode == 2 && pagerPhase != PagerPhase.CANCELLED && event.rawY - downY >= threshold && refreshReady()) onRefresh()
                }
                gestureMode = 0; pulling = false; pullFraction = 0f
                if (::state.isInitialized) render(state)
            } else if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                gestureMode = 0; pulling = false; pullFraction = 0f
                if (::state.isInitialized) render(state)
            }
            return true
        }
    }

    init {
        orientation = VERTICAL
        header.setPaddingRelative(context.readerDp(8), context.readerDp(4), context.readerDp(8), context.readerDp(4))
        updateHeaderHeight()
        header.child(headerBar, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        header.child(inlineRecentTitle, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.CENTER_VERTICAL).apply { marginStart = context.readerDp(56) })
        header.child(inlineRecentDrafts, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
            Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = context.readerDp(104) })
        headerSurface.child(header, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        upperChrome.child(headerSurface, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        controls.onQueryChange = { value ->
            if (tab == 1) changeLibraryQuery(value)
            else if (tab == 2 && ::state.isInitialized && selectedFolder(state) != null) {
                if (value.takeScalarSafe(LIBRARY_QUERY_LIMIT).trim() != state.folderQuery) {
                    pendingFolderAnchor = null
                    retireFolderHeaderRestoration()
                    folderState.requestScrollToItem(0)
                }
                onFolderFilter(value, null)
            }
        }
        controls.onHiddenTypesChange = { hidden ->
            if (tab == 2) { pendingFolderAnchor = null; retireFolderHeaderRestoration() }
            retireLibraryBrowse()
            if (tab == 2) folderState.requestScrollToItem(0) else libraryState.requestScrollToItem(0)
            onHiddenTypesChange(hidden)
        }
        controls.onSortChange = { sort ->
            if (tab == 2) { pendingFolderAnchor = null; retireFolderHeaderRestoration() }
            if (tab == 1) {
                retireLibraryBrowse()
                libraryState.requestScrollToItem(0)
                onLibrarySortChange(sort)
            }
            else if (tab == 2 && ::state.isInitialized && selectedFolder(state) != null) {
                folderState.requestScrollToItem(0); onFolderSortChange(sort)
            }
        }
        val error = nativeView(context, ::LinearLayout) {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(context.readerDp(16), context.readerDp(4), context.readerDp(8), context.readerDp(4))
        }
        error.child(message, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        error.child(retry, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        content.child(recentView, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        content.child(libraryView, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        content.child(folderView, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        upperChrome.child(controls, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        upperChrome.child(error, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        upperChrome.child(progressSlot.view, LayoutParams(LayoutParams.MATCH_PARENT, context.readerDp(3)))
        upperChrome.child(scanStatus, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        child(upperChromeViewport, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        child(content, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        child(navigationViewport, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            setMargins(context.readerDp(14), context.readerDp(4), context.readerDp(14), context.readerDp(8))
        })
        recentView.bindRecent(recentState)
        libraryView.gridPreview = { item ->
            if (::state.isInitialized) libraryCover(item, state.entries, state.libraryPreviews) else null
        }
        libraryView.compactLibraryLayoutAllowed = { content.canChangeSearchPresentation() }
        libraryView.bindLibrary(libraryState)
        folderView.gridPreview = { item ->
            if (::state.isInitialized) libraryCover(item, state.folderEntries, state.folderPreviews) else null
        }
        folderView.bindLibrary(folderState)
        val listener = object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                // A wheel or focus reveal can move the viewport without a settling state.
                if (recyclerView === libraryView && dy != 0 && query.isBlank() && !adjustingScanStatusAnchor)
                    retireLibraryBrowse()
                if (recyclerView === folderView && dy != 0 && !adjustingScanStatusAnchor)
                    pendingFolderRootReturn = false
                if (!adjustingScanStatusAnchor && ::state.isInitialized && isSearchSection() &&
                    recyclerView === searchCollection() && dy != 0 &&
                    !(recyclerView === folderView && folderHeaderRestoring) && !headerControlsHaveFocus()) {
                    val collapse = dy > 0 && recyclerView.canScrollVertically(1)
                    content.requestHeader(collapse)
                }
                // The Library collector receives the geometry updated by its scroll listener.
                if (recyclerView !== libraryView || libraryViewportObservation?.isActive != true) publishVisible()
            }
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (recyclerView === folderView && newState != RecyclerView.SCROLL_STATE_IDLE) retireAutomaticFolderAnchor()
                if (recyclerView === libraryView && newState != RecyclerView.SCROLL_STATE_IDLE && query.isBlank())
                    retireLibraryBrowse()
                if (recyclerView === folderView && newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    pendingFolderAnchor = null
                    retireFolderHeaderRestoration()
                }
                if (newState != RecyclerView.SCROLL_STATE_IDLE) publishCollectionScrolling()
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) controls.dismissKeyboard()
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    content.refreshHeaderPresentation()
                    scheduleScanStatusAfterMotion()
                    if (recyclerView === recentView) requestLayout()
                }
                publishVisible()
                if (newState == RecyclerView.SCROLL_STATE_IDLE) publishCollectionScrolling()
            }
        }
        recentView.addOnScrollListener(listener)
        libraryView.addOnScrollListener(listener)
        folderView.addOnScrollListener(listener)
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val visible = insets.isVisible(WindowInsetsCompat.Type.ime()) &&
                insets.getInsets(WindowInsetsCompat.Type.ime()).bottom > 0
            if (searchImeVisible != visible) {
                searchImeVisible = visible
                requestLayout()
            }
            insets
        }
    }

    override fun requestSendAccessibilityEvent(child: View, event: AccessibilityEvent): Boolean {
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED)
            cancelRecentDraftsAccessibilityFocus()
        val cleared = event.eventType == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED
        val sent = super.requestSendAccessibilityEvent(child, event)
        if (cleared) {
            content.refreshHeaderPresentation()
            if (tab == 0) requestLayout()
        }
        return sent
    }

    // Geometry also belongs to the retained/outgoing Library during tab or owner changes.
    private fun requestedCompactLibraryRows(): Boolean =
        shortHeight || (searchImeVisible && isSearchSection() && controls.hasFocus())

    private fun requestedCompactLibrarySearch(): Boolean =
        shortHeight && searchImeVisible && allowed() && isSearchSection() && tabMotion == null && !headerCollapsed &&
            !header.hasFocus() && !header.hasHomeAccessibilityFocus() &&
            !navigation.hasFocus() && !navigation.hasHomeAccessibilityFocus()

    private fun updateSearchImePresentation(): Boolean {
        // Home's host has already reserved max(system bars, IME) in this View's padding.
        // Keep filenames beside thumbnails in short views and during docked search.
        // Passive chrome yields only when the keyboard leaves a short viewport.
        // A drag may dismiss IME: retain this geometry through its existing pointer/fling
        // boundary; retain an accessibility-focused row too. The existing owner-bound
        // header render applies the latest state once that focus/scroll boundary clears.
        val canChange = content.canChangeSearchPresentation()
        val compact = if (canChange) requestedCompactLibrarySearch() else compactLibrarySearch
        val rows = if (canChange) requestedCompactLibraryRows() else compactLibraryRows
        val rowsChanged = compactLibraryRows != rows
        val changed = compactLibrarySearch != compact || rowsChanged
        if (rowsChanged && tab == 1 && query.isBlank() && libraryBrowseAnchor?.request == null) {
            libraryBrowseAnchor = if (rows && searchImeVisible && controls.hasFocus()) captureLibraryBrowseAnchor() else null
        }
        compactLibrarySearch = compact
        compactLibraryRows = rows
        val headerVisibility = if ((tab == 0 || !headerCollapsed) && !compact) View.VISIBLE else View.GONE
        if (header.visibility != headerVisibility) {
            if (headerVisibility != View.VISIBLE) cancelHeaderInput()
            header.visibility = headerVisibility
        }
        headerSurface.visibility = header.visibility
        controls.visibility = if (isSearchSection() && !headerCollapsed) View.VISIBLE else View.GONE
        navigationViewport.visibility = if (compact) View.GONE else View.VISIBLE
        if (rowsChanged) {
            libraryView.setCompactLibraryRows(rows)
            folderView.setCompactRecentRows(rows)
        }
        return changed
    }

    private fun revealSelectedNavigation() {
        val selected = navigation.selectedId ?: return
        navigation.doOnLayout {
            // Let the native scroll host finish its own layout/clamping before revealing a tab.
            navigationViewport.post {
                if (!allowed() || !navigation.isAttachedToWindow || !navigation.isShown ||
                    navigation.selectedId != selected) return@post
                // Accessibility and keyboard focus can coexist on opposite destinations.
                // Passive reveal prioritizes accessibility, then keyboard, then selection.
                var accessibilityTarget: View? = null
                var keyboardTarget: View? = null
                for (index in tabChoices.indices) {
                    val destination = navigation.choiceView(tabChoices[index].id) ?: continue
                    if (destination.hasHomeAccessibilityFocus()) {
                        accessibilityTarget = destination
                        break
                    }
                    if (keyboardTarget == null && destination.hasFocus()) keyboardTarget = destination
                }
                val target = accessibilityTarget ?: keyboardTarget
                    ?: navigation.choiceView(selected) ?: return@post
                navigationRevealBounds.set(0, 0, target.width, target.height)
                target.requestRectangleOnScreen(navigationRevealBounds, true)
            }
        }
    }

    private fun runHeaderAction(action: () -> Unit) {
        if (!allowed() || tabMotion != null || !headerBar.isShown || !hasWindowFocus()) return
        controls.dismissKeyboard(force = true)
        action()
    }

    private fun cancelHeaderInput() {
        brand.cancelInput()
        open.cancelInput()
        settings.cancelInput()
        inlineRecentDrafts.cancelInput()
    }

    /** On-demand debug metadata only: fixed owned ancestors, never row content or private paint. */
    internal fun homePaintViews(): org.json.JSONArray {
        if (!app.smallthingz.alldoc.BuildConfig.DEBUG) return org.json.JSONArray()
        check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
        val result = org.json.JSONArray()
        // Window pixels matching the retained portrait gutter; not a hit-test or pixel sample.
        val gutterX = 16
        val gutterY = 1000
        for ((role, view) in listOf("home" to this, "content" to content,
            "recents" to recentView, "library" to libraryView, "folders" to folderView)) {
            val location = IntArray(2)
            view.getLocationInWindow(location)
            val drawable = view.background
            val tint = view.backgroundTintList
            val filter = drawable?.colorFilter
            val bounds = org.json.JSONArray(listOf(location[0], location[1],
                location[0] + view.width, location[1] + view.height))
            result.put(org.json.JSONObject().put("role", role)
                .put("viewIdentity", System.identityHashCode(view))
                .put("parentIdentity", view.parent?.let { System.identityHashCode(it) } ?: org.json.JSONObject.NULL)
                .put("visibility", view.visibility).put("shown", view.isShown)
                .put("attached", view.isAttachedToWindow).put("alpha", view.alpha)
                .put("pressed", view.isPressed)
                .put("forceDarkAllowed", if (android.os.Build.VERSION.SDK_INT >= 29) view.isForceDarkAllowed else org.json.JSONObject.NULL)
                .put("layoutBoundsInWindow", bounds)
                .put("translationX", view.translationX).put("translationY", view.translationY)
                .put("scaleX", view.scaleX).put("scaleY", view.scaleY).put("rotation", view.rotation)
                .put("gutterWindowPixels", org.json.JSONArray(listOf(gutterX, gutterY)))
                .put("gutterInLayoutBounds", gutterX >= location[0] && gutterX < location[0] + view.width &&
                    gutterY >= location[1] && gutterY < location[1] + view.height)
                .put("backgroundClass", drawable?.javaClass?.name ?: org.json.JSONObject.NULL)
                .put("backgroundIdentity", drawable?.let { System.identityHashCode(it) } ?: org.json.JSONObject.NULL)
                .put("backgroundAlpha", drawable?.alpha ?: org.json.JSONObject.NULL)
                .put("directColorDrawableArgb", (drawable as? android.graphics.drawable.ColorDrawable)?.color ?: org.json.JSONObject.NULL)
                .put("backgroundTintArgb", tint?.getColorForState(view.drawableState, tint.defaultColor) ?: org.json.JSONObject.NULL)
                .put("backgroundTintMode", view.backgroundTintMode?.name ?: org.json.JSONObject.NULL)
                .put("colorFilterClass", filter?.javaClass?.name ?: org.json.JSONObject.NULL)
                .put("colorFilterIdentity", filter?.let { System.identityHashCode(it) } ?: org.json.JSONObject.NULL))
        }
        return result
    }

    internal fun captureSettingsFocusReturn(): (() -> Unit)? {
        if (retired || !isAttachedToWindow || !settings.isAttachedToWindow) return null
        val token = settings.windowToken ?: return null
        val root = rootView
        return {
            if (allowed() && isAttachedToWindow && settings.isAttachedToWindow &&
                rootView === root && settings.windowToken == token && hasWindowFocus() &&
                !isInTouchMode && settings.isShown && settings.isEnabled && settings.isFocusable) {
                settings.requestFocus()
            }
        }
    }

    private fun headerControlsHaveFocus() = controls.hasFocus() || header.hasFocus() ||
        controls.hasHomeAccessibilityFocus() || header.hasHomeAccessibilityFocus()

    private fun allowed() = !retired && ::state.isInitialized && state.active && inputAllowed()

    private fun canRetryLibrary() = allowed() && hasWindowFocus() && tab in 1..2 && tabMotion == null &&
        (tab == 1 && state.refresh is LoadState.Error || state.libraryScanError != null && !state.libraryScanning)

    private fun ownsRefreshInput(): Boolean = allowed() && isEnabled && isAttachedToWindow && isShown && hasWindowFocus() &&
        tab == 1 && tabMotion == null && libraryView.isEnabled && libraryView.isShown && content.acceptsCollectionInput()

    private fun refreshReady() = ownsRefreshInput() && !state.libraryScanning && state.refresh !is LoadState.Loading

    private fun canRefreshLibrary() = refreshReady() && !content.hasCurrentPointerSequence()

    private fun requestLibraryRefresh(): Boolean {
        if (!canRefreshLibrary()) return false
        onRefresh()
        return true
    }

    private fun clearRefreshKey() {
        refreshKeyDownTime = Long.MIN_VALUE
        refreshKeyDeviceId = Int.MIN_VALUE
    }

    private fun removeRefreshAction() {
        if (refreshActionId == View.NO_ID) return
        ViewCompat.removeAccessibilityAction(libraryView, refreshActionId)
        refreshActionId = View.NO_ID
    }

    private fun bindRefreshAction() {
        if (!refreshReady()) removeRefreshAction()
        else if (refreshActionId == View.NO_ID) {
            refreshActionId = ViewCompat.addAccessibilityAction(libraryView, "Refresh library") { _, _ ->
                requestLibraryRefresh()
            }
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            retireHeaderFocusRestoration()
            returningFolderFocus = null
        }
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            libraryView.clearLibraryDpad()
            retireHeaderFocusRestoration()
            returningFolderFocus = null
        }
        if (event.keyCode == KeyEvent.KEYCODE_F5) {
            if (!ownsRefreshInput()) clearRefreshKey()
            val owned = event.downTime == refreshKeyDownTime && event.deviceId == refreshKeyDeviceId
            if (owned && (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP)) {
                if (event.action == KeyEvent.ACTION_UP) clearRefreshKey()
                return true
            }
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && event.hasNoModifiers() && canRefreshLibrary()) {
                // Refresh can synchronously publish loading state. Retain the accepted key
                // sequence so repeats and its terminal cannot issue another refresh.
                refreshKeyDownTime = event.downTime
                refreshKeyDeviceId = event.deviceId
                return requestLibraryRefresh()
            }
        }
        val confirm = isNativeClickActivationKey(event.keyCode)
        if (!confirm || event.action != KeyEvent.ACTION_UP || event.isCanceled || !event.hasNoModifiers() ||
            tab != 2 || !folderView.hasFocus() || isInTouchMode) return super.dispatchKeyEvent(event)
        confirmingFolderKey = true
        try { return super.dispatchKeyEvent(event) }
        finally { confirmingFolderKey = false }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        content.setWindowInputActive(hasWindowFocus())
        if (retired) return
        viewTreeObserver.addOnGlobalFocusChangeListener(homeFocusListener)
        if (::state.isInitialized) render(state)
        val owner = findViewTreeLifecycleOwner() ?: return
        observation = owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { recentState.changes.collect { publishVisible(); reconcileUndo() } }
                launch {
                    val collector = requireNotNull(coroutineContext[Job])
                    libraryViewportObservation = collector
                    try {
                        libraryState.changes.collect {
                            reconcileLibraryBrowse()
                            publishVisible()
                            content.expandHeaderIfResultsFit()
                        }
                    } finally {
                        if (libraryViewportObservation === collector) libraryViewportObservation = null
                    }
                }
                launch { folderState.changes.collect {
                    // Model renders already reconcile folder scope. Geometry changes only need to finish a restore.
                    if (::state.isInitialized && (pendingFolderRootReturn || pendingFolderAnchor != null || folderHeaderRestoring || restoredFolderPosition)) {
                        reconcileFolderNavigation(state)
                    }
                    publishVisible()
                    content.expandHeaderIfResultsFit()
                } }
            }
        }
    }

    override fun onDetachedFromWindow() {
        upperChromeViewport.retireInput()
        retireLibraryBrowse()
        retireAutomaticFolderAnchor()
        viewTreeObserver.removeOnGlobalFocusChangeListener(homeFocusListener)
        clearFolderKeyboardFocus()
        retireHeaderFocusRestoration()
        clearRefreshKey()
        removeRefreshAction()
        cancelRenderedStateReconciliation()
        content.setWindowInputActive(false)
        content.invalidateOwner(endSequence = true)
        settleTabs(clearDemands = true)
        observation?.cancel(); observation = null
        publishLibrary(emptyList())
        if (lastFolder != emptyList<LibraryDocument>()) { lastFolder = emptyList(); onFolderVisible(emptyList()) }
        if (lastCollectionScrolling) { lastCollectionScrolling = false; onLibraryScrolling(false) }
        super.onDetachedFromWindow()
    }
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        if (!hasWindowFocus) {
            cancelRecentDraftsAccessibilityFocus()
            upperChromeViewport.retireInput()
            retireAutomaticFolderAnchor()
            clearRefreshKey()
            returningFolderFocus = null
            cancelHeaderInput()
            retry.cancelInput()
        }
        content.setWindowInputActive(hasWindowFocus)
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus && tabMotion != null) settleTabs()
        if (::state.isInitialized && !retired) render(state)
    }
    private fun selectTab(next: Int): Boolean {
        if (!allowed() || next !in 0..2) return false
        retireAutomaticFolderAnchor()
        clearFolderKeyboardFocus()
        retireHeaderFocusRestoration()
        clearRefreshKey()
        undoViewport = null
        content.resetHeader()
        controls.dismissKeyboard(); onTabSelected()
        if (tab == 1 && (next == 1 || query.isBlank())) retireLibraryBrowse()
        if (next == tab && tabMotion == null) {
            val scroll = when (tab) { 0 -> recentState; 1 -> libraryState; else -> folderState }
            scroll.requestScrollToItem(0)
            render(state)
        } else animateTab(next)
        if (next == 1) onLibraryFilter(query, null)
        return true
    }

    private fun animateTab(next: Int) {
        cancelRecentDraftsAccessibilityFocus()
        motionGeneration++
        tabMotion?.cancel()
        tabMotion = null
        tab = next
        val start = tabPosition
        if (!isAttachedToWindow || !hasWindowFocus() || content.width <= 0 ||
            start == next.toFloat() || !ValueAnimator.areAnimatorsEnabled()) {
            settleTabs()
            render(state)
            return
        }
        val startBound = minOf(start, next.toFloat())
        val endBound = maxOf(start, next.toFloat())
        val firstPane = kotlin.math.floor(startBound).toInt()
        val lastPane = kotlin.math.ceil(endBound).toInt()
        sectionViews.forEachIndexed { index, view ->
            view.visibility = if (index in firstPane..lastPane) View.VISIBLE else View.GONE
        }
        showTabPosition(start)
        val generation = motionGeneration
        val animator = ValueAnimator.ofFloat(start, next.toFloat()).apply {
            duration = 220
            addUpdateListener {
                if (generation != motionGeneration) return@addUpdateListener
                if (!ValueAnimator.areAnimatorsEnabled()) {
                    settleTabs()
                    if (::state.isInitialized) render(state)
                    return@addUpdateListener
                }
                val previousPosition = tabPosition
                showTabPosition((it.animatedValue as Float).coerceIn(startBound, endBound))
                if (sectionViews.indices.any { index ->
                        motionExposesPane(index, previousPosition) != motionExposesPane(index, tabPosition)
                    }) publishVisible()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (generation != motionGeneration) return
                    tabMotion = null
                    settleTabs()
                    if (::state.isInitialized) render(state)
                }
            })
        }
        tabMotion = animator
        render(state)
        // Rendering calls the route synchronously. It can retire or retarget this animator.
        if (tabMotion === animator) animator.start()
    }

    private fun settleTabs(clearDemands: Boolean = false) {
        motionGeneration++
        tabMotion?.cancel()
        tabMotion = null
        tabPosition = tab.toFloat()
        sectionViews.forEachIndexed { index, view ->
            view.translationX = 0f
            view.visibility = if (tab == index) View.VISIBLE else View.GONE
        }
        if (clearDemands || retired) clearPreviewDemands() else publishVisible()
        publishCollectionScrolling(forceIdle = clearDemands || retired)
    }

    private fun showTabPosition(position: Float) {
        tabPosition = position.coerceIn(0f, 2f)
        val width = content.width.toFloat()
        val direction = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) -1f else 1f
        sectionViews.forEachIndexed { index, view ->
            if (view.visibility == View.VISIBLE)
                view.translationX = (index.toFloat() - tabPosition) * width * direction
        }
    }

    private fun motionExposesPane(index: Int, position: Float) = kotlin.math.abs(index.toFloat() - position) < 1f

    private fun paneExposed(index: Int): Boolean = state.active &&
        if (tabMotion != null) motionExposesPane(index, tabPosition) else tab == index

    private fun renderPostedHeader() {
        val presentation = collectionPresentation()
        if (tab != 1 || isLayoutRequested || presentation != lastCollectionPresentation || shortHeight ||
            searchImeVisible || compactLibrarySearch || compactLibraryRows || libraryView.hasPendingCompactLibraryColumns ||
            pendingFolderAnchor != null || folderHeaderRestoring || restoredHeaderFocus != null) {
            render(state)
            return
        }
        content.applyHeaderState()
        if (headerCollapsed == presentation.headerCollapsed) return
        // Ordinary Library chrome only changes visibility; its collections retain their bindings.
        updateSearchImePresentation()
        lastCollectionPresentation = presentation.copy(headerCollapsed = headerCollapsed)
        if (!reconciliationPending) reconciliationPending = post(reconcileRenderedState)
    }

    fun render(value: NativeReaderHomeState) {
        if (retired) return
        val admitsInput = value.active && inputAllowed()
        if (!admitsInput || !value.hasMarkdownDrafts) cancelRecentDraftsAccessibilityFocus()
        if (!admitsInput) upperChromeViewport.retireInput()
        // Cover and count publications can arrive together in one route bind. A local
        // render of the same state still applies pending presentation changes.
        if (::state.isInitialized && value !== state && tabMotion == null && pendingFolderAnchor == null &&
            !folderHeaderRestoring && restoredHeaderFocus == null && !isLayoutRequested &&
            lastCollectionPresentation == collectionPresentation()) {
            val previous = state
            // During a scan, refresh loading already has the busy chrome and cannot admit refresh input.
            val refresh = if (reusableLibraryRefreshWhileScanning(previous.libraryScanning, value.libraryScanning,
                    value.entries.isNotEmpty(), previous.refresh, value.refresh)) previous.refresh else value.refresh
            if (value.copy(previews = previous.previews, libraryPreviews = previous.libraryPreviews,
                    folderPreviews = previous.folderPreviews, libraryScanProgress = previous.libraryScanProgress,
                    refresh = refresh) == previous) {
                state = value
                upperChromeViewport.reconcileAdmission()
                renderPreviews(previous, value)
                if (projectedLibraryState === previous) projectedLibraryState = value
                if (!sameNativeHomeScanStatus(previous.libraryScanProgress, value.libraryScanProgress)) renderScanStatus()
                return
            }
        }
        if (::state.isInitialized && !state.folderNavigationLoading && state.folderNavigationError == null) {
            val previous = folderPath(state)
            val next = folderPath(value)
            val masking = value.folderNavigationLoading || value.folderNavigationError != null
            val samePathRefresh = previous != null && next != null && previous.snapshot.rootUri == next.snapshot.rootUri &&
                previous.snapshot != next.snapshot &&
                previous.segments.map { it.uri } == next.segments.map { it.uri }
            if (previous != null) {
                val refreshSnapshot = if (samePathRefresh) next?.snapshot else
                    value.folderRoots.firstOrNull { it.uri == previous.snapshot.rootUri }?.hierarchy?.takeIf {
                        value.folderNavigationLoading && previous == next && it != previous.snapshot
                    }
                if (refreshSnapshot != null) {
                    // The refresh mask can precede the new path; never overwrite an explicit restore.
                    if (pendingFolderAnchor == null || pendingFolderAnchor?.refreshSnapshot != null) {
                        pendingFolderAnchor = if (automaticFolderAnchorIdle() && !folderView.hasPendingAdapterUpdates()) {
                            captureFolderAnchor(previous, prepareRestore = false)?.copy(refreshSnapshot = refreshSnapshot)
                        } else null
                    }
                } else if (masking) captureFolderAnchor(previous)
            }
        }
        if (restoredHeaderFocus != null) {
            // Initial inactive construction is not a route departure.
            if (value.active) restoredHeaderFocusAdmitted = true
            else if (restoredHeaderFocusAdmitted) retireHeaderFocusRestoration()
        }
        val previous = if (::state.isInitialized) state else null
        state = value
        upperChromeViewport.reconcileAdmission()
        // A reconstructed Home can bind as an underlay before it first becomes active.
        if (previous?.active == true && !value.active) pendingFolderRootReturn = false
        if (!value.active || selectedFolder(value) == null) clearFolderKeyboardFocus()
        content.reconcileAdmission()
        if (!ownsRefreshInput()) clearRefreshKey()
        val retainedStyle = controlStyle
        val style = if (retainedStyle != null && controlStyleColors == value.colors) retainedStyle
            else NativeControlStyle(value.colors, value.colors.basePalette)
        controlStyleColors = value.colors
        if (retainedStyle != style) {
            controlStyle = style
            message.applyPalette(style.palette)
            navigation.applyPalette(style.palette)
            upperChromeViewport.bindIndicator(style.palette, ReverbDesign.appearance.scrollIndicator)
            headerBar.bindPalette(style.palette.copy(raised = style.field))
            inlineRecentTitle.applyPalette(style.palette)
            bindInlineRecentDrafts(inlineRecentDrafts.isEnabled)
            progressAccent = style.accent
            progressTrack = style.field
            AllDocAppearance.bindProgress(pullingProgress, style.palette)
            pullingProgress.bind(pullFraction, progressAccent, progressTrack, resources.displayMetrics.density,
                operationId = 0L, terminal = true)
            // Palette changes may arrive during tab motion, when the mounted slot is retained.
            // Repaint existing indicators without creating an unused loading animation.
            if (loadingProgressHolder.isInitialized()) {
                AllDocAppearance.bindProgress(loadingProgress, style.palette)
                loadingProgress.bindColors(progressAccent, progressTrack, resources.displayMetrics.density)
            }
        }
        controls.applyStyle(style, value.colors.colorScheme)
        AllDocAppearance.bindSurface(headerSurface, style.palette,
            NativeSurfaceStyle(style.surface, cornerRadiusDp = 0f, noiseSeed = NoiseDrawable.SEED_TOP_BAR))
        if (!value.active) {
            if (tabMotion != null) settleTabs() else {
                publishRecent(emptyList(), emptyList())
                requested = emptySet()
            }
        }
        val recentActive = value.active && tab == 0 && tabMotion == null
        val libraryActive = value.active && tab == 1 && tabMotion == null
        val folderActive = value.active && tab == 2 && tabMotion == null
        val libraryOwnerActive = value.active && (tab != 0 || tabMotion != null)
        publishCollectionScrolling()
        if (selectedLibrary != libraryOwnerActive) { selectedLibrary = libraryOwnerActive; onLibrarySelected(libraryOwnerActive) }
        if (libraryActive && restoredFilterPending) {
            restoredFilterPending = false
            onLibraryFilter(query, null)
        }
        renderScopedControls(value, libraryActive, folderActive)
        content.applyHeaderState()
        updateHeaderHeight()
        // Library's brand and search controls share the existing deferred collapse transaction.
        // They leave together for document space; no new gesture owner or idle animation is added.
        updateSearchImePresentation()
        if (tabMotion == null) {
            recentView.visibility = if (tab == 0) View.VISIBLE else View.GONE
            libraryView.visibility = if (tab == 1) View.VISIBLE else View.GONE
            folderView.visibility = if (tab == 2) View.VISIBLE else View.GONE
        }
        val selectedTab = sectionId(tab)
        if (navigation.selectedId != selectedTab) {
            navigation.bind(tabChoices, selectedTab)
            revealSelectedNavigation()
        }
        navigation.isEnabled = allowed()
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            tabChoices.forEach { choice -> navigation.choiceView(choice.id)?.stateDescription =
                if (choice.id == selectedTab) "Selected" else "Not selected" }
        }
        val actionsEnabled = allowed() && tabMotion == null
        headerBar.setActionsEnabled(actionsEnabled)
        val failure = if (tab == 1 && value.refresh is LoadState.Error) "Library results couldn't be updated." else value.libraryScanError
        (message.parent as View).visibility = if (tab in 1..2 && failure != null) View.VISIBLE else View.GONE
        message.text = failure.orEmpty()
        val retryDescription = if (tab == 1 && value.refresh is LoadState.Error) "Retry library results" else "Retry library scan"
        if (retry.contentDescription != retryDescription) {
            retry.cancelInput()
            retry.contentDescription = retryDescription
        }
        val retryEnabled = canRetryLibrary()
        if (retainedStyle != style || retry.isEnabled != retryEnabled)
            homeActions.bindRetry(retry, style.palette, enabled = retryEnabled)
        renderLibraryProgress()
        renderScanStatus()
        // A Library page can change while Recents is hidden. Rebuild date labels on exposure,
        // but keep the exact grouped list across unrelated page deliveries in the meantime.
        val reuseRecentRows = tab == 1 && tabMotion == null && recentView.visibility != View.VISIBLE &&
            previous != null && previous.entries !== value.entries && sameRecentRowInputs(previous, value)
        if (!reuseRecentRows) displayedRecent = nativeHomeItemsWithRecentGroups(recentItems(value))
        val previousLibrary = projectedLibraryState
        if (previousLibrary !== value) {
            if (previousLibrary == null || !sameLibraryDocumentInputs(previousLibrary, value)) {
                displayedLibrary = libraryItems(value)
            } else if (!sameLibraryPagingRows(previousLibrary, value)) {
                // A prepend or append status changes only the rows around the current page.
                displayedLibrary = libraryItems(value, retainedPage = displayedLibrary)
            }
        }
        // Empty recovery rows depend on the live query, even with the same route state.
        projectedLibraryState = value.takeIf { it.entries.isNotEmpty() }
        val reuseFolderRows = libraryActive && previous != null && previous !== value && previous.active &&
            pendingFolderAnchor == null && !folderHeaderRestoring &&
            lastCollectionPresentation == collectionPresentation() && sameFolderRowInputs(previous, value)
        if (!reuseFolderRows) displayedFolders = nativeHomeItemsWithRecentGroups(folderItems(value))
        reconcileFolderNavigation(value)
        folderState.setCanAppend(selectedFolder(value) != null && (!value.folderAppend.endOfPaginationReached ||
            value.folderQuery.isBlank() && folderPath(value) != null && !value.folderChildrenAppend.endOfPaginationReached))
        if (recentActive && value.currentAvailable && value.currentRecentVisible && value.currentHash != null && !value.resumeLookupPending) {
            if (hasPresentedCurrent && presentedCurrentHash != value.currentHash) recentState.requestScrollToItem(0)
            presentedCurrentHash = value.currentHash
            hasPresentedCurrent = true
        }
        libraryState.setCanAppend(!value.append.endOfPaginationReached)
        // Fit after measurement: resolving this view's padding here can re-enter
        // render from onRtlPropertiesChanged before Android finishes that resolution.
        requestLayout()
        val collectionInputAllowed = content.acceptsCollectionInput()
        val collectionMetrics = nativeHomeMetrics(context)
        recentView.bind(displayedRecent, recentActive && collectionInputAllowed, { allowed() && tab == 0 }, value.colors, 0, ::recentAction, {}, { false },
            metrics = collectionMetrics)
        libraryView.bind(displayedLibrary, libraryActive && collectionInputAllowed, { allowed() && tab == 1 }, value.colors, densityStep, ::libraryAction,
            { item -> if (state.entries.getOrNull(item.pagingIndex)?.key == item.key) onPagingAccess(item.pagingIndex) },
            { direction -> val next = (densityStep + direction).coerceIn(0, 2)
                if (!allowed() || tab != 1 || compactLibraryRows || next == densityStep) false else {
                    val layout = libraryState.layoutInfo
                    val anchor = layout.visibleItemsInfo.firstOrNull { layout.intersectsViewport(it) }
                    val index = anchor?.index ?: libraryState.savedIndex
                    val entry = displayedLibrary.getOrNull(index)?.let { state.entries.getOrNull(it.pagingIndex) }
                    if (anchor != null && entry?.key != anchor.key) return@bind false
                    val offset = if (anchor == null || entry == null || anchor.height <= 0) libraryState.savedOffset else {
                        val width = nativeLibraryCellWidth(layout.viewportSize.width, resources.displayMetrics.density, next, collectionMetrics.body)
                        val document = (entry as? LibraryEntry.Document)?.value
                        val aspect = libraryCoverAspect(document?.title, document?.mimeType, document?.hash)
                        val height = (anchor.height - (anchor.width / aspect).roundToInt() + (width / aspect).roundToInt()).coerceAtLeast(1)
                        val clipped = layout.viewportStartOffset - anchor.topOffset
                        if (clipped <= 0) (-anchor.topOffset).coerceAtLeast(0) else
                            ((clipped.toDouble() / anchor.height * height).roundToInt() - layout.viewportStartOffset).coerceIn(0, (height - 1 - layout.viewportStartOffset).coerceAtLeast(0))
                    }
                    retireLibraryBrowse()
                    densityStep = next
                    render(state)
                    libraryState.requestScrollToItem(index, offset)
                    true
                } }, metrics = collectionMetrics)
        folderView.bind(displayedFolders, folderActive && collectionInputAllowed, { allowed() && tab == 2 },
            value.colors, 0, ::folderAction,
            { item ->
                if (!state.folderNavigationLoading && state.folderNavigationError == null) {
                    if (state.folderQuery.isBlank() && item.folderChildIndex in state.folderChildren.indices &&
                        item.folderPath == folderPath(state)) {
                        val child = state.folderChildren[item.folderChildIndex]
                        if (child == null || currentFolderChild(item) != null) onFolderChildAccess(item.folderChildIndex)
                    } else if (state.folderEntries.getOrNull(item.pagingIndex)?.key == item.key) onFolderAccess(item.pagingIndex)
                }
            },
            { false }, metrics = collectionMetrics)
        updateGridPreviews(previous, value)
        publishCollectionScrolling()
        bindRefreshAction()
        lastCollectionPresentation = collectionPresentation()
        if (isAttachedToWindow && !reconciliationPending) {
            reconciliationPending = post(reconcileRenderedState)
        }
    }

    private fun renderPreviews(previous: NativeReaderHomeState, value: NativeReaderHomeState) {
        if (previous.previews != value.previews) {
            val preview: (NativeHomeItem) -> Bitmap? = { value.previews[it.key] }
            displayedRecent = recentView.updatePreviews(preview)
        }
        updateGridPreviews(previous, value)
    }

    private fun updateGridPreviews(previous: NativeReaderHomeState?, value: NativeReaderHomeState) {
        if (previous == null || previous.entries !== value.entries || previous.libraryPreviews != value.libraryPreviews)
            libraryView.refreshGridPreviews()
        if (previous == null || previous.folderEntries !== value.folderEntries || previous.folderPreviews != value.folderPreviews)
            folderView.refreshGridPreviews()
    }

    private fun cancelRenderedStateReconciliation() {
        removeCallbacks(reconcileRenderedState)
        reconciliationPending = false
        removeCallbacks(recentHeadingReflow)
        recentHeadingReflowPosted = false
        cancelRecentDraftsAccessibilityFocus()
    }

    private fun compactHomeHeader(): Boolean =
        shortHeight && (tab == 0 || resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)

    private fun updateHeaderHeight() {
        val compact = compactHomeHeader() || budgetCompactHeader
        val startAligned = stackedHeader && budgetCompactHeader
        val minimum = headerBar.headerMinimumHeight(compact, stackedHeader && !startAligned)
        val verticalPadding = headerBar.headerVerticalPadding(compact, stackedHeader && !startAligned)
        if (header.minimumHeight != minimum) {
            cancelHeaderInput()
            header.minimumHeight = minimum
        }
        if (header.paddingTop != verticalPadding || header.paddingBottom != verticalPadding)
            header.setPaddingRelative(header.paddingStart, verticalPadding, header.paddingEnd, verticalPadding)
        if (startAligned) headerBar.bindStartAlignedCompactLayout()
        else headerBar.bindLayout(compact, stackedHeader)
    }

    private fun updateHeaderWidth(availableWidth: Int): Boolean {
        // A centered mark needs the same clear wing on each side of the two trailing actions.
        val stacked = headerBar.requiresStackedLayout(availableWidth - header.paddingStart - header.paddingEnd)
        if (stackedHeader == stacked) return false
        stackedHeader = stacked
        updateHeaderHeight()
        return true
    }

    private fun listDraftsAction(): View? = recentView.findViewHolderForAdapterPosition(0)?.itemView
        ?.takeIf { it.tag == "markdown-drafts" }?.findViewWithTag("document-primary-action")

    private fun visibleRecentDraftsAction(action: View?): View? = action?.takeIf {
        it.isShown && it.isEnabled && it.width > 0 && it.height > 0 &&
            it.getGlobalVisibleRect(recentHeadingVisibleBounds) &&
            recentHeadingVisibleBounds.width() >= it.width && recentHeadingVisibleBounds.height() >= it.height
    }

    private fun cancelRecentDraftsAccessibilityFocus() {
        if (recentDraftsAccessibilityWindow == null) return
        recentDraftsAccessibilityWindow = null
        removeCallbacks(restoreRecentDraftsAccessibilityFocus)
    }

    private fun finishRecentDraftsAccessibilityFocus() {
        val window = recentDraftsAccessibilityWindow ?: return
        // Descendant events cancel a pending move; the root check also covers focus outside Home.
        if (!allowed() || !isAttachedToWindow || !hasWindowFocus() || windowToken != window ||
            tab != 0 || tabMotion != null || inlineRecentHeading || !state.hasMarkdownDrafts ||
            rootView.hasHomeAccessibilityFocus(includeVirtual = true)) {
            cancelRecentDraftsAccessibilityFocus()
            return
        }
        // A publication can request another layout after this handoff was posted.
        // Keep the original owner until that layout completes; never poll or scroll.
        if (isLayoutRequested || recentView.isLayoutRequested || recentView.isComputingLayout ||
            recentView.hasPendingAdapterUpdates()) return
        val action = listDraftsAction()
        if (action?.isLayoutRequested == true) return
        if (action == null || action.windowToken != window || visibleRecentDraftsAction(action) == null) {
            cancelRecentDraftsAccessibilityFocus()
            return
        }
        recentDraftsAccessibilityWindow = null
        action.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
    }

    private fun bindInlineRecentDrafts(enabled: Boolean) {
        val palette = controlStyle?.palette ?: initialPalette
        inlineRecentDrafts.bindReaderAction(palette, enabled = enabled,
            ink = if (enabled) palette.accent else palette.muted)
    }

    private fun updateRecentHeading(availableWidth: Int): Boolean {
        val item = displayedRecent.firstOrNull()
        val title = item?.title.orEmpty()
        val drafts = item != null && item.key == "markdown-drafts" && item.actionLabel != null
        if (inlineRecentTitle.text.toString() != title) inlineRecentTitle.text = title
        val draftsLabel = if (drafts) item?.actionLabel.orEmpty() else ""
        if (inlineRecentDrafts.label.getText() != draftsLabel) {
            inlineRecentDrafts.cancelInput()
            inlineRecentDrafts.bindReaderAction(controlStyle?.palette ?: initialPalette, text = draftsLabel,
                ink = (controlStyle?.palette ?: initialPalette).accent)
        }
        inlineRecentDrafts.contentDescription = item?.actionDescription
        val unspecified = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        inlineRecentTitle.measure(unspecified, unspecified)
        inlineRecentDrafts.measure(unspecified, unspecified)
        val target = context.readerDp(48)
        // Both complete logical wings must clear the geometrically centered brand.
        val wing = (availableWidth - target) / 2 - maxOf(header.paddingStart, header.paddingEnd) - context.readerDp(112)
        var combined = !stackedHeader && shortHeight && tab == 0 && tabMotion == null && title.isNotEmpty() && wing > 0 &&
            inlineRecentTitle.measuredWidth <= wing && inlineRecentTitle.measuredHeight <= target &&
            (!drafts || inlineRecentDrafts.measuredWidth <= wing && inlineRecentDrafts.measuredHeight <= target)
        recentHeadingReflowPending = combined && !inlineRecentHeading && (content.hasCurrentPointerSequence() ||
            recentView.scrollState != RecyclerView.SCROLL_STATE_IDLE || recentView.hasPendingAdapterUpdates() ||
            recentView.hasHomeAccessibilityFocus())
        if (recentHeadingReflowPending) combined = false
        val showDrafts = combined && drafts
        val changed = combined != inlineRecentHeading || (inlineRecentDrafts.visibility == View.VISIBLE) != showDrafts
        if (!changed) {
            val enabled = showDrafts && allowed()
            if (inlineRecentDrafts.isEnabled != enabled) bindInlineRecentDrafts(enabled)
            return false
        }
        // The embedded action is about to gain or lose its header bounds.
        inlineRecentDrafts.cancelInput()
        val outgoing = if (inlineRecentHeading) inlineRecentDrafts else listDraftsAction()
        val keyboardFocus = outgoing?.hasFocus() == true
        cancelRecentDraftsAccessibilityFocus()
        // List focus already defers a move into the header. Only a disappearing
        // inline action can hand service focus directly to the same Drafts row.
        if (inlineRecentHeading && !combined && drafts && tab == 0 && tabMotion == null &&
            allowed() && hasWindowFocus() && inlineRecentDrafts.isAccessibilityFocused)
            recentDraftsAccessibilityWindow = windowToken
        // Keep keyboard focus on a visible control while its original target moves.
        if (keyboardFocus) settings.requestFocus()
        val committed = recentView.committedItems
        val sameMembers = committed.size == displayedRecent.size &&
            committed.indices.all { committed[it].key == displayedRecent[it].key }
        recentView.setInlineRecentHeading(combined, preserveAnchor = sameMembers)
        inlineRecentHeading = combined
        inlineRecentTitle.visibility = if (combined) View.VISIBLE else View.GONE
        inlineRecentDrafts.visibility = if (showDrafts) View.VISIBLE else View.GONE
        bindInlineRecentDrafts(showDrafts && allowed() && tab == 0 && tabMotion == null)
        if (keyboardFocus) restoreRecentHeadingKeyboardFocus = true
        return true
    }

    private fun canFinishRecentHeadingReflow(): Boolean = recentHeadingReflowPending &&
        isAttachedToWindow && isShown && tab == 0 && content.acceptsCollectionInput() &&
        !content.hasCurrentPointerSequence() && recentView.scrollState == RecyclerView.SCROLL_STATE_IDLE &&
        !recentView.hasPendingAdapterUpdates() && !recentView.hasHomeAccessibilityFocus()

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val statusHeight = if (scanStatus.visibility == View.VISIBLE) scanStatus.measuredHeight else 0
        val statusAnchor = if (!changed && statusHeight != laidOutScanStatusHeight)
            captureScanStatusAnchor() else null
        super.onLayout(changed, left, top, right, bottom)
        laidOutScanStatusHeight = statusHeight
        statusAnchor?.let(::restoreScanStatusAnchor)
        // A layout can settle a Library return or folder anchor without changing row geometry.
        // Child publication can precede layout readiness; its settled snapshot may then compare equal.
        // Complete that same owner after View.layout clears the flag, even if row facts stay equal.
        if (!reconciliationPending && (libraryBrowseAnchor?.request != null || returningFolderFocus != null || pendingFolderRootReturn || folderHeaderRestoring || pendingFolderAnchor?.refreshSnapshot != null ||
                tabMotion != null && paneExposed(2) && folderPath(state) != null)) {
            reconciliationPending = post(reconcileRenderedState)
        }
        restoreHeaderKeyboardFocus()
        if (!recentHeadingReflowPosted && canFinishRecentHeadingReflow()) {
            // View.layout clears this view's layout-request flag after onLayout returns.
            // Recheck the current owner and idle gates outside that completing layout.
            recentHeadingReflowPosted = post(recentHeadingReflow)
        }
        if (recentDraftsAccessibilityWindow != null) {
            removeCallbacks(restoreRecentDraftsAccessibilityFocus)
            if (!post(restoreRecentDraftsAccessibilityFocus)) recentDraftsAccessibilityWindow = null
        }
        val restoreKeyboard = restoreRecentHeadingKeyboardFocus
        restoreRecentHeadingKeyboardFocus = false
        if (!restoreKeyboard || !allowed() || !hasWindowFocus() || tab != 0 || tabMotion != null || !settings.hasFocus()) return
        val action = if (inlineRecentHeading) inlineRecentDrafts else listDraftsAction()
        // An offscreen action keeps the keyboard fallback without moving the list anchor.
        (visibleRecentDraftsAction(action) ?: settings).requestFocus()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        var measureAgain = updateHeaderWidth((measuredWidth - paddingLeft - paddingRight).coerceAtLeast(0))
        // The host reserves system bars and the keyboard in this route's padding.
        val availableHeight = (measuredHeight - paddingTop - paddingBottom).coerceAtLeast(0)
        val compact = MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED &&
            availableHeight > 0 && availableHeight <= context.readerDp(400)
        if (compact != shortHeight) {
            shortHeight = compact
            updateHeaderHeight()
            recentView.setCompactRecentRows(compact)
            measureAgain = true
        }
        if (updateSearchImePresentation()) measureAgain = true
        if (updateRecentHeading((measuredWidth - paddingLeft - paddingRight).coerceAtLeast(0))) measureAgain = true
        if (measureAgain) super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (updateUpperChromeBudget(heightMeasureSpec)) super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun updateUpperChromeBudget(heightMeasureSpec: Int): Boolean {
        val nextLimit = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY &&
            navigationViewport.visibility == View.VISIBLE) {
            val margins = navigationViewport.layoutParams as LayoutParams
            val navigationHeight = navigationViewport.measuredHeight + margins.topMargin + margins.bottomMargin
            val available = (measuredHeight - paddingTop - paddingBottom - navigationHeight).coerceAtLeast(0)
            val minTarget = context.readerDp(48)
            // Keep a full upper action reachable if it fits. When both 48 dp regions fit,
            // the weighted collection receives its minimum before upper chrome expands.
            maxOf(available - minTarget, minTarget).coerceAtMost(available)
        } else Int.MAX_VALUE
        // The ScrollView measures its child without a height cap. Reconstruct the nominal stack
        // even while the smaller header is installed so a second measure cannot oscillate modes.
        val nominalCompact = compactHomeHeader()
        val nominalStackHeight = upperChrome.measuredHeight - headerSurface.measuredHeight +
            headerBar.headerMinimumHeight(nominalCompact, stackedHeader)
        val canCompact = if (stackedHeader)
            headerBar.canUseStartAlignedCompactLayout(header.measuredWidth - header.paddingLeft - header.paddingRight)
        else !nominalCompact
        val compactForBudget = headerSurface.visibility == View.VISIBLE && nominalStackHeight > nextLimit && canCompact
        val limitChanged = upperChromeHeightLimit != nextLimit
        val headerChanged = budgetCompactHeader != compactForBudget
        if (limitChanged) {
            upperChromeHeightLimit = nextLimit
            upperChromeViewport.forceLayout()
        }
        if (headerChanged) {
            budgetCompactHeader = compactForBudget
            updateHeaderHeight()
        }
        return limitChanged || headerChanged
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if ((w != oldw || h != oldh) && ::state.isInitialized) revealSelectedNavigation()
        if (w != oldw && ::state.isInitialized) {
            cancelHeaderInput()
            retry.cancelInput()
            content.invalidateOwner(releaseHeaderDeferral = true)
            if (tabMotion != null) { settleTabs(); render(state) }
            content.refreshHeaderPresentation()
            scheduleScanStatusAfterMotion()
        }
    }

    override fun onRtlPropertiesChanged(layoutDirection: Int) {
        super.onRtlPropertiesChanged(layoutDirection)
        if (::state.isInitialized) {
            cancelHeaderInput()
            retry.cancelInput()
            content.invalidateOwner(releaseHeaderDeferral = true)
            settleTabs()
            render(state)
        }
    }

    private fun renderLibraryProgress() {
        if (!::state.isInitialized) return
        // Keep this existing slot and its text stable throughout horizontal settling.
        if (tabMotion != null) return
        val selected = tab == 1 || tab == 2
        val active = !retired && selected && state.active && tabMotion == null
        val dataLoading = if (tab == 2) state.folderRefresh is LoadState.Loading && state.folderEntries.isNotEmpty()
            else state.refresh is LoadState.Loading && state.entries.isNotEmpty()
        val loading = state.libraryScanning || dataLoading
        val density = resources.displayMetrics.density
        val indicator = when {
            !active -> null
            loading -> loadingProgress.apply { bindColors(progressAccent, progressTrack, density) }
            pulling -> pullingProgress.apply {
                // The finger owns this fraction; it must not trail a smoothed animation.
                bind(pullFraction, progressAccent, progressTrack, density, operationId = 0L, terminal = true)
            }
            else -> null
        }
        progressSlot.view.contentDescription = when (indicator) {
            null -> null
            pullingProgress -> "Pull to refresh"
            else -> "Updating documents"
        }
        progressSlot.view.labelFor = indicator?.id ?: View.NO_ID
        progressSlot.view.visibility = when {
            !selected -> View.GONE
            indicator != null -> View.VISIBLE
            else -> View.INVISIBLE
        }
        progressSlot.show(indicator)
    }

    private fun scanStatusMotionActive(): Boolean = tabMotion != null || content.defersScanStatusLayout() ||
        activeCollection().scrollState != RecyclerView.SCROLL_STATE_IDLE

    private fun scheduleScanStatusAfterMotion() {
        if (scanStatusPending && !reconciliationPending && isAttachedToWindow && !scanStatusMotionActive()) {
            reconciliationPending = post(reconcileRenderedState)
        }
    }

    private fun renderScanStatus() {
        if (tabMotion != null) return
        val active = !retired && state.active && tab in 1..2
        val record = state.libraryScanProgress
        val text = if (active && (record != null || state.libraryScanning)) nativeHomeScanStatus(state.libraryScanning, record) else null
        val visible = scanStatus.visibility == View.VISIBLE
        controlStyle?.palette?.let { scanStatus.applyPalette(it) }
        if (text == null && !visible || visible && text == scanStatus.text) {
            scanStatusPending = false
            return
        }
        // The scanner may finish during a drag or fling. Only a reflow waits for idle.
        if (active && scanStatusMotionActive() && !(visible && text != null && scanStatusKeepsHeight(text))) {
            scanStatusPending = true
            return
        }
        scanStatusPending = false
        if (text != null) scanStatus.text = text
        scanStatus.visibility = if (text == null) View.GONE else View.VISIBLE
    }

    private fun scanStatusKeepsHeight(text: String): Boolean {
        val width = scanStatus.width
        val layout = scanStatus.layout ?: return false
        if (width <= 0 || scanStatus.isLayoutRequested) return false
        if (layout.lineCount == 1 && Layout.getDesiredWidth(text, scanStatus.paint) <= layout.width) return true
        val probe = scanStatusMeasure
        probe.text = text
        probe.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        return probe.measuredHeight == scanStatus.height
    }

    private data class ScanStatusAnchor(val collection: NativeHomeCollectionView, val position: Int,
        val key: String, val top: Int, val items: List<NativeHomeItem>)

    private fun captureScanStatusAnchor(): ScanStatusAnchor? {
        if (!::state.isInitialized || !state.active || tab !in 1..2 || scanStatusMotionActive()) return null
        val collection = activeCollection()
        if (collection.visibility != View.VISIBLE || collection.hasPendingAdapterUpdates() ||
            !collection.canScrollVertically(-1)) return null
        val manager = collection.layoutManager ?: return null
        val bounds = Rect()
        val start = collection.paddingTop
        val end = collection.height - collection.paddingBottom
        val items = collection.committedItems
        var completeRow: ScanStatusAnchor? = null
        var partialRow: ScanStatusAnchor? = null
        for (index in 0 until collection.childCount) {
            val row = collection.getChildAt(index)
            val position = collection.getChildAdapterPosition(row)
            val key = row.tag as? String ?: continue
            if (items.getOrNull(position)?.key != key) continue
            manager.getDecoratedBoundsWithMargins(row, bounds)
            if (bounds.bottom <= start || bounds.top >= end) continue
            val top = content.top + collection.top + bounds.top
            val anchor = ScanStatusAnchor(collection, position, key, top, items)
            if (bounds.top >= start && bounds.bottom <= end) {
                if (row.hasFocus() || row.hasHomeAccessibilityFocus()) return anchor
                if (completeRow == null || top < completeRow.top) completeRow = anchor
            } else if (partialRow == null || top < partialRow.top) {
                partialRow = anchor
            }
        }
        return completeRow ?: partialRow
    }

    private fun restoreScanStatusAnchor(anchor: ScanStatusAnchor) {
        val collection = anchor.collection
        if (activeCollection() !== collection || scanStatusMotionActive() || collection.hasPendingAdapterUpdates() ||
            collection.committedItems !== anchor.items) return
        val manager = collection.layoutManager ?: return
        val row = manager.findViewByPosition(anchor.position)?.takeIf { it.tag == anchor.key } ?: return
        val bounds = Rect()
        manager.getDecoratedBoundsWithMargins(row, bounds)
        // Both tops use Home coordinates, so the difference includes movement of the list itself.
        val delta = content.top + collection.top + bounds.top - anchor.top
        if (delta == 0) return
        adjustingScanStatusAnchor = true
        try { collection.scrollBy(0, delta) } finally { adjustingScanStatusAnchor = false }
    }

    private fun readingActivity(timestamp: Long?): String? {
        if (timestamp == null || timestamp <= 0 || timestamp > System.currentTimeMillis()) return null
        // Cached recency also advances on saved reader state; it is not a last-open clock.
        val date = if (DateUtils.isToday(timestamp)) "Today" else DateUtils.formatDateTime(context, timestamp,
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH or DateUtils.FORMAT_SHOW_YEAR)
        return "Reading activity · $date"
    }

    private fun sameRecentRowInputs(previous: NativeReaderHomeState, next: NativeReaderHomeState): Boolean =
        previous.recent == next.recent && previous.recentLoading == next.recentLoading &&
            previous.recentHistoryAvailable == next.recentHistoryAvailable && previous.hasMarkdownDrafts == next.hasMarkdownDrafts &&
            previous.resumeLookupPending == next.resumeLookupPending && previous.recentDismissPending == next.recentDismissPending &&
            previous.currentTitle == next.currentTitle && previous.currentHash == next.currentHash &&
            previous.currentAvailable == next.currentAvailable && previous.currentRecentVisible == next.currentRecentVisible &&
            previous.currentPage == next.currentPage && previous.currentPageCount == next.currentPageCount &&
            previous.currentPageIsSlide == next.currentPageIsSlide && previous.currentLocationLabel == next.currentLocationLabel &&
            previous.previews == next.previews

    private fun recentItems(value: NativeReaderHomeState): List<NativeHomeItem> = buildList {
        val current = value.currentTitle != null && value.currentAvailable && value.currentRecentVisible
        val first = if (current) value.recent.firstOrNull { it.hash == value.currentHash } else value.recent.firstOrNull()
        val firstTitle = if (current) value.currentTitle else first?.title
        val firstHash = if (current) value.currentHash else first?.hash
        add(NativeHomeItem(if (value.hasMarkdownDrafts) "markdown-drafts" else if (current) "continue-heading" else "recent-heading",
            if (current) "Continue reading" else "Recent documents", NativeHomeKind.HEADER,
            actionLabel = if (value.hasMarkdownDrafts) "Drafts" else null,
            actionDescription = "Resume Markdown drafts".takeIf { value.hasMarkdownDrafts }))
        if (value.resumeLookupPending || value.recentLoading && (firstTitle == null || !value.recentHistoryAvailable)) add(NativeHomeItem("recent-loading", if (value.resumeLookupPending) "Checking last document" else "Loading recents", NativeHomeKind.LOADING, actionLabel = if (value.resumeLookupPending) "Cancel" else null))
        if (firstTitle != null) {
            val page = value.currentPage; val count = value.currentPageCount
            val location = value.currentLocationLabel?.takeIf { current && it.isNotBlank() }
            val paged = location == null && current && page != null && count != null && count > 1 && page in 0 until count
            val size = first?.metadata?.sizeBytes?.takeIf { it > 0 }?.let(::readerBytes).orEmpty()
            val subtitle = when {
                !current -> size
                location != null -> location
                paged -> {
                    val unit = if (value.currentPageIsSlide) "Slide" else "Page"
                    "$unit ${page!! + 1} of $count"
                }
                else -> readingActivity(first?.lastOpenedAt) ?: size
            }
            val saved = if (current || first == null) null else nativeSavedPage(first)
            add(NativeHomeItem(firstHash ?: "current", firstTitle, NativeHomeKind.RECENT, revision = first?.recentRevision ?: -1,
                subtitle = subtitle, bitmap = firstHash?.let(value.previews::get), featured = current,
                mimeType = first?.metadata?.mimeType, sourceHash = firstHash, enabled = firstHash !in value.recentDismissPending,
                progressLabel = saved?.label,
                progress = if (paged) (page!! + 1).toFloat() / count!!
                    else saved?.fraction, removable = first != null))
        }
        val remaining = value.recent.filterNot { it.hash == firstHash }
        if (current && remaining.isNotEmpty()) add(NativeHomeItem("recent-heading", "Recent documents", NativeHomeKind.HEADER))
        remaining.forEach { item ->
            val saved = nativeSavedPage(item)
            add(NativeHomeItem(item.hash, item.title, NativeHomeKind.RECENT,
                revision = item.recentRevision, subtitle = item.metadata.sizeBytes?.takeIf { it > 0 }?.let(::readerBytes).orEmpty(), bitmap = value.previews[item.hash],
                progressLabel = saved?.label, progress = saved?.fraction,
                mimeType = item.metadata.mimeType, sourceHash = item.hash, enabled = item.hash !in value.recentDismissPending, removable = true))
        }
        if (!value.recentHistoryAvailable && !value.resumeLookupPending && !value.recentLoading) {
            add(NativeHomeItem("recent-unavailable", "Recent documents couldn't be loaded.", NativeHomeKind.MESSAGE,
                actionLabel = "Retry", actionDescription = "Retry recent documents"))
        } else if (value.recentHistoryAvailable && !value.resumeLookupPending && !value.recentLoading && firstTitle == null) {
            add(NativeHomeItem("recent-empty", "No recent documents", NativeHomeKind.MESSAGE,
                actionLabel = "Open a document", actionDescription = "Open a document"))
        }
    }

    // Recovery actions keep the query/filter or access meaning that their visible row advertised.
    private fun recoveryFilter(value: NativeReaderHomeState, query: String) =
        "${value.hiddenTypes.fold(0) { mask, type -> mask or (1 shl type.code) }}:$query"

    private fun filteredRecoveryKey(value: NativeReaderHomeState) = "library-filtered:${recoveryFilter(value, query)}"

    private fun folderRecoveryKey(value: NativeReaderHomeState, root: LibraryRoot) =
        "folder-filtered:${root.uri.length}:${root.uri}:${recoveryFilter(value, value.folderQuery)}"

    private fun folderDocumentErrorKey(value: NativeReaderHomeState, root: LibraryRoot, edge: String, failure: LoadState.Error): String {
        val request = (failure.error as? FolderDocumentLoadFailure)?.prefix.orEmpty()
        return "folder-$edge-error:$request${root.uri.length}:${root.uri}:${value.folderSort.name}:${recoveryFilter(value, value.folderQuery)}"
    }

    private fun emptyRootsKey(value: NativeReaderHomeState) = "folder-roots-empty:${value.libraryAccessGranted}"

    private fun emptyRecoveryKey(value: NativeReaderHomeState) = "library-empty:${value.libraryAccessGranted}"

    private fun libraryRecoveryReady() = state.entries.isEmpty() && !state.libraryScanning &&
        state.refresh is LoadState.NotLoading && state.libraryScanError == null && isLibraryEmptyResultCurrent()

    private fun sameLibraryDocumentInputs(previous: NativeReaderHomeState, next: NativeReaderHomeState): Boolean =
        next.entries.isNotEmpty() && previous.currentAvailable == next.currentAvailable &&
            previous.currentHash == next.currentHash && previous.recent == next.recent && previous.entries == next.entries

    private fun sameLibraryPagingRows(previous: NativeReaderHomeState, next: NativeReaderHomeState): Boolean =
        (previous.prepend is LoadState.Error) == (next.prepend is LoadState.Error) &&
            (previous.append is LoadState.Loading) == (next.append is LoadState.Loading) &&
            (previous.append is LoadState.Error) == (next.append is LoadState.Error)

    private fun libraryItems(value: NativeReaderHomeState, retainedPage: List<NativeHomeItem>? = null): List<NativeHomeItem> = buildList {
        if (value.prepend is LoadState.Error) add(NativeHomeItem("library-prepend-error", "", NativeHomeKind.ACTION,
            actionLabel = "Retry", actionDescription = "Retry earlier documents"))
        if (retainedPage != null) retainedPage.filterTo(this) { it.pagingIndex >= 0 }
        else if (value.entries.isNotEmpty()) addDocumentRows(value, value.entries, "placeholder") else when {
            value.refresh is LoadState.Loading || value.libraryScanning -> if (!value.libraryScanning) add(NativeHomeItem("library-loading", "", NativeHomeKind.LOADING))
            value.refresh is LoadState.Error || value.libraryScanError != null -> Unit
            !isLibraryEmptyResultCurrent() -> add(NativeHomeItem("library-loading", "", NativeHomeKind.LOADING))
            query.isNotBlank() || value.hiddenTypes.isNotEmpty() -> add(NativeHomeItem(filteredRecoveryKey(value), "No matches", NativeHomeKind.MESSAGE,
                subtitle = if (query.isNotBlank()) "Try another name or clear your search." else "Choose more document types to see your files.",
                actionLabel = if (query.isNotBlank()) "Clear search" else "Show all types", secondActionLabel = if (query.isNotBlank() && value.hiddenTypes.isNotEmpty()) "Show all types" else null,
                enabled = query.isNotBlank() || value.libraryTypesEnabled, secondaryEnabled = value.libraryTypesEnabled))
            else -> add(NativeHomeItem(emptyRecoveryKey(value), if (value.libraryAccessGranted) "No documents found" else "Browse your documents", NativeHomeKind.MESSAGE,
                actionLabel = if (value.libraryAccessGranted) "Open a document" else "Allow access", actionDescription = if (value.libraryAccessGranted) "Open a document" else "Allow document access"))
        }
        if (value.append is LoadState.Loading) add(NativeHomeItem("library-appending", "", NativeHomeKind.LOADING))
        if (value.append is LoadState.Error) add(NativeHomeItem("library-append-error", "", NativeHomeKind.ACTION,
            actionLabel = "Retry", actionDescription = "Retry loading more documents"))
    }

    private fun recentAction(item: NativeHomeItem, action: Int): Boolean {
        if (!allowed() || tab != 0) return false
        if (item.key == "markdown-drafts") {
            if (action != NativeHomeCollectionView.OPEN || !state.hasMarkdownDrafts || tabMotion != null ||
                !content.acceptsCollectionInput()) return false
            onMarkdownDrafts()
            return true
        }
        if (item.key == "recent-loading") { if (state.resumeLookupPending) onCancelResume(); return state.resumeLookupPending }
        if (item.key == "recent-empty") {
            if (action != NativeHomeCollectionView.OPEN || tabMotion != null || !content.acceptsCollectionInput() ||
                !state.recentHistoryAvailable || state.recentLoading || state.resumeLookupPending ||
                state.recent.isNotEmpty() || state.currentTitle != null && state.currentAvailable && state.currentRecentVisible) return false
            onOpen()
            return true
        }
        if (item.key == "recent-unavailable") {
            if (action != NativeHomeCollectionView.OPEN || tabMotion != null || !content.acceptsCollectionInput() ||
                state.recentHistoryAvailable || state.recentLoading || state.resumeLookupPending) return false
            onRecentRetry()
            return true
        }
        val document = state.recent.firstOrNull { it.hash == item.key && it.recentRevision == item.revision }
        if (item.key in state.recentDismissPending) return false
        if (action == NativeHomeCollectionView.REMOVE) {
            if (document == null) return false
            val before = undoObservation()
            val row = before.visible.firstOrNull { it.hash == document.hash && it.offset + it.size > before.geometry.start && it.offset < before.geometry.end }
            val anchor = before.visible.firstOrNull { candidate -> before.membership.any { it.hash == candidate.hash } && candidate.offset + candidate.size > before.geometry.start && candidate.offset < before.geometry.end }
            val capture = if (before.active && !before.scrolling && row != null) RecentUndoViewportCapture(
                RecentMembership(document.hash, document.recentRevision), row.offset, before.membership, before.geometry, anchor) else null
            return if (onDismissRecent(document)) { undoViewport = capture; true } else false
        }
        if (item.kind != NativeHomeKind.RECENT) return false
        undoViewport = null
        if (state.currentAvailable && state.currentRecentVisible && item.key == (state.currentHash ?: "current")) onResume()
        else if (document != null) onRecent(item.key) else return false
        return true
    }

    private fun retireLibraryBrowse() {
        libraryBrowseAnchor?.request?.retire()
        libraryBrowseAnchor = null
    }

    private fun libraryGridShape() = LibraryGridShape(libraryView.width, libraryView.height,
        (libraryView.layoutManager as StaggeredGridLayoutManager).spanCount, libraryView.layoutDirection,
        resources.displayMetrics.density, nativeHomeMetrics(context), densityStep)

    // Paging keys include their generation. A native span lookup instead identifies adapter
    // positions; validate each document and layout-affecting row before handing it back.
    private fun libraryGridRows(): List<NativeHomeItem>? {
        val items = libraryView.committedItems
        if (state.entries.size !in 1..LIBRARY_WINDOW_SIZE || items.size != state.entries.size) return null
        val origin = (state.entries.first() as? LibraryEntry.Document)?.browseRow?.sourcePosition ?: return null
        return items.mapIndexed { index, row ->
            val entry = state.entries[index] as? LibraryEntry.Document ?: return null
            if (row.pagingIndex != index || row.key != entry.key || row.kind != NativeHomeKind.COVER ||
                entry.browseRow?.sourcePosition != origin + index) return null
            row.copy(key = entry.value.id.toString(), bitmap = null)
        }
    }

    private fun captureLibraryGrid(): LibraryGridSnapshot? {
        val shape = libraryGridShape()
        if (compactLibraryRows || shape.spans < 2) return null
        val rows = libraryGridRows() ?: return null
        val saved = libraryView.layoutManager?.onSaveInstanceState() ?: return null
        // RecyclerView 1.4 shares its lazy span lookup in SavedState. The next IME span
        // change invalidates that live lookup, so detach it while it still describes this grid.
        val parcel = Parcel.obtain()
        return try {
            parcel.writeParcelable(saved, 0)
            parcel.setDataPosition(0)
            @Suppress("DEPRECATION")
            val detached = parcel.readParcelable<Parcelable>(saved.javaClass.classLoader) ?: return null
            LibraryGridSnapshot(shape, rows, detached)
        } finally { parcel.recycle() }
    }

    private fun captureLibraryBrowseAnchor(): LibraryBrowseAnchor? {
        if (!::state.isInitialized || libraryState.isScrollInProgress ||
            libraryView.hasPendingAdapterUpdates() || onLibraryBrowseReturn == null) return null
        val layout = libraryState.layoutInfo
        val visible = layout.visibleItemsInfo.firstOrNull { layout.intersectsViewport(it) } ?: return null
        val row = libraryView.committedItems.getOrNull(visible.index)?.takeIf { it.key == visible.key } ?: return null
        val entry = (state.entries.getOrNull(row.pagingIndex) as? LibraryEntry.Document)?.takeIf { it.key == row.key } ?: return null
        val browse = entry.browseRow ?: return null
        if (browse.query.category != null || browse.query.sort != state.librarySort || browse.query.excluded != state.hiddenTypes ||
            browse.sourcePosition == 0 && visible.topOffset >= 0) return null
        val grid = captureLibraryGrid()
        val first = (state.entries.firstOrNull() as? LibraryEntry.Document)?.browseRow?.sourcePosition
        val target = if (grid != null && first != null && browse.sourcePosition - first == row.pagingIndex)
            LibraryBrowseTarget(entry.value.id, browse.sourcePosition, first, maxOf(LIBRARY_INITIAL_LOAD_SIZE, grid.rows.size))
        else LibraryBrowseTarget(entry.value.id, browse.sourcePosition)
        return LibraryBrowseAnchor(target, state.librarySort, state.hiddenTypes, libraryView.width,
            compactLibraryRows, (-visible.topOffset).coerceAtLeast(0), grid = grid)
    }

    private fun changeLibraryQuery(value: String) {
        val next = value.takeScalarSafe(LIBRARY_QUERY_LIMIT)
        if (query.trim() == next.trim()) { query = next; return }
        val wasBrowsing = query.isBlank()
        val browsing = next.isBlank()
        if (wasBrowsing && !browsing) {
            // Opening the keyboard may already have reflowed the grid into compact rows.
            // Prefer the position captured before that geometry changed.
            if (libraryBrowseAnchor?.request != null) retireLibraryBrowse()
            if (libraryBrowseAnchor == null) libraryBrowseAnchor = captureLibraryBrowseAnchor()
        }
        query = next
        val resume = onLibraryBrowseReturn
        val anchor = libraryBrowseAnchor?.takeIf { !wasBrowsing && browsing && it.request == null &&
            it.sort == state.librarySort && it.hiddenTypes == state.hiddenTypes }
        if (anchor != null && resume != null) {
            val request = LibraryBrowseReturn(anchor.target)
            libraryBrowseAnchor = anchor.copy(request = request)
            resume(request)
        } else {
            if (browsing) retireLibraryBrowse()
            libraryState.requestScrollToItem(0)
            onLibraryFilter(next, null)
        }
        if (::state.isInitialized && state.entries.isEmpty()) render(state)
    }

    private fun reconcileLibraryBrowse() {
        val anchor = libraryBrowseAnchor ?: return
        val request = anchor.request ?: return
        if (!::state.isInitialized || tab != 1 || query.isNotBlank() || anchor.sort != state.librarySort ||
            anchor.hiddenTypes != state.hiddenTypes) { retireLibraryBrowse(); return }
        if (!allowed() || !hasWindowFocus() || tabMotion != null || !libraryView.isShown ||
            libraryView.hasPendingAdapterUpdates() || libraryView.isLayoutRequested ||
            libraryView.isPointerSequenceActive || libraryState.isScrollInProgress || state.refresh !is LoadState.NotLoading ||
            anchor.appliedCompact == compactLibraryRows) return
        val first = (state.entries.firstOrNull() as? LibraryEntry.Document)?.browseRow ?: return
        if (first.request !== request) return
        val entry = if (request.found) state.entries.firstOrNull {
            it is LibraryEntry.Document && it.value.id == anchor.target.documentId &&
                request.target.contains(it.browseRow?.sourcePosition ?: -1)
        } else state.entries.firstOrNull()
        if (entry == null) { retireLibraryBrowse(); return }
        val index = libraryView.committedItems.indexOfFirst { it.key == entry.key }
        if (index < 0) return
        val sameGeometry = request.found && anchor.compact == compactLibraryRows && anchor.width == libraryView.width
        val preserveOffset = if (sameGeometry) anchor.offset else 0
        val compact = compactLibraryRows
        libraryState.requestAutomaticScrollToItem(index, preserveOffset, savedGrid = {
            anchor.grid?.takeIf { sameGeometry && !compact && !libraryView.isLayoutRequested && it.shape == libraryGridShape() &&
                it.rows == libraryGridRows() }?.state
        }) {
            if (libraryBrowseAnchor !== anchor || !allowed() || !hasWindowFocus() || tab != 1 || tabMotion != null ||
                !libraryView.isShown || compactLibraryRows != compact || libraryView.hasPendingAdapterUpdates() ||
                libraryState.isScrollInProgress || libraryView.isPointerSequenceActive ||
                libraryView.committedItems.getOrNull(index)?.key != entry.key) false else {
                // The same document remains the anchor when dismissal returns to normal tiles.
                if (request.found && !anchor.compact && compact) libraryBrowseAnchor = anchor.copy(appliedCompact = true)
                else retireLibraryBrowse()
                true
            }
        }
    }

    private fun libraryAction(item: NativeHomeItem, action: Int): Boolean {
        if (!allowed() || tab != 1) return false
        when (item.key) {
            filteredRecoveryKey(state) -> {
                if (!libraryRecoveryReady()) return false
                when {
                    action == NativeHomeCollectionView.OPEN && query.isNotBlank() -> {
                        changeLibraryQuery("")
                        controls.render(query, state.hiddenTypes, true, state.libraryTypesEnabled, state.librarySort)
                    }
                    state.libraryTypesEnabled && state.hiddenTypes.isNotEmpty() &&
                        (action == NativeHomeCollectionView.OPEN && query.isBlank() ||
                            action == NativeHomeCollectionView.SECONDARY && query.isNotBlank()) -> {
                        retireLibraryBrowse()
                        libraryState.requestScrollToItem(0)
                        onHiddenTypesChange(emptySet())
                    }
                    else -> return false
                }
            }
            emptyRecoveryKey(state) -> {
                if (action != NativeHomeCollectionView.OPEN || !libraryRecoveryReady() ||
                    query.isNotBlank() || state.hiddenTypes.isNotEmpty()) return false
                if (state.libraryAccessGranted) onOpen() else onLibraryAccess()
            }
            "library-prepend-error", "library-append-error" -> {
                if (action != NativeHomeCollectionView.OPEN) return false
                val loadState = if (item.key == "library-prepend-error") state.prepend else state.append
                if (loadState !is LoadState.Error) return false
                onRetry()
            }
            else -> {
                val entry = state.entries.getOrNull(item.pagingIndex) as? LibraryEntry.Document ?: return false
                if (entry.key != item.key || entry.value.revision != item.revision ||
                    isLibraryCategoryExcluded(entry.value.category)) return false
                controls.dismissKeyboard(force = true)
                onLibrary(entry.value)
            }
        }
        return true
    }

    private fun isSearchSection(): Boolean = tab == 1 || tab == 2 && ::state.isInitialized && selectedFolder(state) != null

    private fun searchCollection() = if (tab == 2) folderView else libraryView

    private fun renderScopedControls(value: NativeReaderHomeState, libraryActive: Boolean, folderActive: Boolean) {
        val scope = when { tab == 1 -> 1; tab == 2 && selectedFolder(value) != null -> 2; else -> -1 }
        val changed = scope != controlsScope
        if (changed && controlsScope >= 0) {
            querySelections[controlsScope] = controls.querySnapshot()
            controls.retireSearchScope()
        }
        val selection = if (changed && scope >= 0) querySelections[scope] else null
        controlsScope = scope
        if (changed && scope < 0) content.resetHeader()
        controls.renderScope(if (scope == 2) value.folderEditingQuery ?: value.folderQuery else query, value.hiddenTypes,
            (libraryActive || folderActive && scope == 2) && inputAllowed(), value.libraryTypesEnabled,
            if (scope == 2) value.folderSort else value.librarySort, selection)
    }

    private fun clearPreviewDemands() {
        publishRecent(emptyList(), emptyList())
        requested = emptySet()
        publishLibrary(emptyList())
        if (lastFolder != emptyList<LibraryDocument>()) { lastFolder = emptyList(); onFolderVisible(emptyList()) }
    }

    private fun publishCollectionScrolling(forceIdle: Boolean = false) {
        val moving = !forceIdle && !retired && isAttachedToWindow && ::state.isInitialized && state.active &&
            (tabMotion != null || sectionViews.any { it.visibility == View.VISIBLE && it.scrollState != RecyclerView.SCROLL_STATE_IDLE })
        if (moving != lastCollectionScrolling) { lastCollectionScrolling = moving; onLibraryScrolling(moving) }
    }

    private fun folderLocationTitle(raw: String): String {
        val uri = android.net.Uri.parse(raw)
        if (uri.scheme == "file") return uri.path?.takeIf { it.isNotBlank() } ?: raw
        val identifier = runCatching { android.provider.DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
        return identifier?.let { "Location $it" } ?: raw
    }

    private fun folderLocationSubtitle(root: app.smallthingz.alldoc.state.LibraryRoot): String {
        val uri = android.net.Uri.parse(root.uri)
        val count = "${root.documents} indexed " + if (root.documents == 1L) "document" else "documents"
        return listOfNotNull(uri.authority?.takeIf { uri.scheme != "file" && it.isNotBlank() }, count).joinToString(" · ")
    }

    private fun MutableList<NativeHomeItem>.addDocumentRows(value: NativeReaderHomeState, entries: List<LibraryEntry?>,
        placeholderPrefix: String, kind: NativeHomeKind = NativeHomeKind.COVER) {
        val storedPositions = value.recent.associateBy { it.hash }
        entries.forEachIndexed { index, entry -> when (entry) {
            is LibraryEntry.Document -> {
                val saved = entry.value.hash?.let(storedPositions::get)?.let {
                    nativeSavedPage(it, entry.value.displayTitle, entry.value.mimeType)
                }
                add(NativeHomeItem(entry.key, entry.value.displayTitle, kind,
                    revision = entry.value.revision,
                    subtitle = if (entry.value.displayTitle != entry.value.title) "Matched: ${entry.value.title}" else "",
                    mimeType = entry.value.mimeType, sourceHash = entry.value.hash,
                    aspect = libraryCoverAspect(entry.value.title, entry.value.mimeType, entry.value.hash),
                    progressLabel = saved?.label, progress = saved?.fraction,
                    featured = value.currentAvailable && value.currentHash != null && value.currentHash == entry.value.hash,
                    pagingIndex = index))
            }
            is LibraryEntry.EmptyResult -> Unit
            null -> add(NativeHomeItem("$placeholderPrefix-$index", "", kind, enabled = false, pagingIndex = index))
        } }
    }

    private fun folderPath(value: NativeReaderHomeState): LibraryFolderPath? = value.folderPath?.takeIf {
        it.snapshot.rootUri == selectedFolder(value)?.uri && it.segments.isNotEmpty()
    }

    private fun folderNodeKey(key: LibraryFolderKey): String = buildString {
        append("folder-node:")
        for (part in listOf(key.rootUri, key.parentUri, key.uri)) { append(part.length); append(':'); append(part) }
    }

    private fun folderRootTitle(root: LibraryRoot): String =
        root.hierarchy?.rootDisplayName?.takeIf { it.isNotBlank() } ?: folderLocationTitle(root.uri)

    private fun currentFolderChild(item: NativeHomeItem): LibraryFolderEntry? {
        val path = folderPath(state) ?: return null
        if (state.folderQuery.isNotBlank() || state.folderNavigationLoading || state.folderNavigationError != null ||
            item.folderPath != path) return null
        return state.folderChildren.getOrNull(item.folderChildIndex)?.takeIf {
            it.snapshotGeneration == path.snapshot.generation && it.key.rootUri == path.snapshot.rootUri &&
                it.key.parentUri == path.segments.last().uri && folderNodeKey(it.key) == item.key
        }
    }

    private fun folderLayoutSettled(): Boolean = !folderView.isLayoutRequested && !folderView.isComputingLayout &&
        folderView.committedItems == displayedFolders &&
        folderState.savedIndex == folderState.firstVisibleItemIndex &&
        folderState.savedOffset == folderState.firstVisibleItemScrollOffset

    private fun automaticFolderAnchorIdle(): Boolean = tab == 2 && folderView.isShown && content.acceptsCollectionInput() &&
        folderView.scrollState == RecyclerView.SCROLL_STATE_IDLE && !folderView.isPointerSequenceActive &&
        !content.hasCurrentPointerSequence()

    private fun retireAutomaticFolderAnchor() {
        pendingFolderRootReturn = false
        if (pendingFolderAnchor?.refreshSnapshot != null) pendingFolderAnchor = null
    }

    private fun retireFolderHeaderRestoration() {
        folderHeaderRestoring = false
        pendingFolderAnchor = pendingFolderAnchor?.copy(headerCollapsed = null)
    }

    private fun folderFilterScope(value: NativeReaderHomeState) =
        Triple(value.folderQuery, value.folderSort, value.hiddenTypes.toSet())

    private fun captureFolderAnchor(path: LibraryFolderPath, prepareRestore: Boolean = true): FolderTrailAnchor? {
        if (folderHeaderRestoring || isLayoutRequested || !folderLayoutSettled()) return null
        reconcileFolderTrail(path)
        val layout = folderState.layoutInfo
        // NativeHomeScrollState publishes rows in adapter order, including stable duplicate positions.
        val first = layout.visibleItemsInfo.firstOrNull { layout.intersectsViewport(it) } ?: return null
        val manager = folderView.layoutManager ?: return null
        val row = manager.findViewByPosition(first.index)?.takeIf {
            folderView.getChildAdapterPosition(it) == first.index && it.tag == first.key
        } ?: return null
        val topMargin = (row.layoutParams as ViewGroup.MarginLayoutParams).topMargin
        // RecyclerView restores from the decorated edge including its margin.
        val offset = folderView.paddingTop - (manager.getDecoratedTop(row) - topMargin)
        val item = displayedFolders.getOrNull(first.index)?.takeIf { it.key == first.key }
        val child = item?.let(::currentFolderChild)?.key
        val anchor = FolderTrailAnchor(first.key as? String, child, offset,
            headerCollapsed, folderFilterScope(state))
        folderTrailAnchors[path.segments.lastIndex] = anchor
        if (prepareRestore) pendingFolderAnchor = anchor
        return anchor
    }

    private fun clearFolderKeyboardFocus() {
        folderKeyboardOpeners.clear()
        returningFolderFocus = null
    }

    private fun reconcileFolderTrail(path: LibraryFolderPath) {
        if (folderTrailRoot == path.snapshot.rootUri && folderTrailUris.size == path.segments.size &&
            folderTrailUris.indices.all { folderTrailUris[it] == path.segments[it].uri }) return
        val uris = path.segments.map { it.uri }
        if (folderTrailRoot != path.snapshot.rootUri) {
            folderTrailRoot = path.snapshot.rootUri
            folderTrailUris = emptyList()
            folderTrailAnchors.clear()
            clearFolderKeyboardFocus()
        }
        val shared = uris.indices.takeWhile { folderTrailUris.getOrNull(it) == uris[it] }.count()
        folderKeyboardOpeners.keys.removeAll { it >= shared }
        while (folderTrailAnchors.size > shared) folderTrailAnchors.removeAt(folderTrailAnchors.lastIndex)
        while (folderTrailAnchors.size < uris.size) folderTrailAnchors.add(null)
        folderTrailUris = uris
    }

    private fun reconcileFolderRootReturn(value: NativeReaderHomeState) {
        if (!pendingFolderRootReturn || value.selectedFolderRoot != null || !automaticFolderAnchorIdle() ||
            !folderLayoutSettled() || folderView.hasPendingAdapterUpdates()) return
        val locations = folderView.committedItems
        val anchor = folderRootAnchor
        val index = if (anchor?.key != null) locations.indexOfFirst { it.key == anchor.key }
            else anchor?.index?.takeIf { it in locations.indices } ?: -1
        // A loading projection does not establish that a saved location is missing.
        val needsLoadedLocations = anchor?.key == null || index < 0
        if (needsLoadedLocations && value.folderRootsLoading) return
        folderState.requestAutomaticScrollToItem(index.coerceAtLeast(0), if (index >= 0) anchor?.offset ?: 0 else 0) {
            if (!pendingFolderRootReturn || state.selectedFolderRoot != null || !automaticFolderAnchorIdle() ||
                !folderLayoutSettled() || folderView.hasPendingAdapterUpdates() || folderView.committedItems !== locations ||
                needsLoadedLocations && state.folderRootsLoading) false
            else { pendingFolderRootReturn = false; true }
        }
    }

    private fun reconcileFolderNavigation(value: NativeReaderHomeState) {
        reconcileFolderRootReturn(value)
        val filter = folderFilterScope(value)
        if (folderTrailFilter != null && folderTrailFilter != filter) {
            // Searching a child replaces that child's pose, not its ancestors' saved poses.
            // Each ancestor is reusable only when its captured result scope matches again.
            if (folderTrailAnchors.isNotEmpty()) folderTrailAnchors[folderTrailAnchors.lastIndex] = null
            pendingFolderAnchor = null
            folderHeaderRestoring = false
            returningFolderFocus = null
        }
        folderTrailFilter = filter
        val path = folderPath(value)
        val identity = path?.let { it.snapshot.rootUri to it.segments.map { segment -> segment.uri } }
        if (identity != renderedFolderPath) {
            folderHeaderRestoring = false
            renderedFolderPath = identity
            if (path != null) {
                reconcileFolderTrail(path)
                pendingFolderAnchor = if (restoredFolderPosition) null
                    else folderTrailAnchors[path.segments.lastIndex]?.takeIf { it.filterScope == filter }
                        ?: FolderTrailAnchor(null, null, 0)
            } else pendingFolderAnchor = null
        }
        pendingFolderAnchor?.refreshSnapshot?.let { refresh ->
            if (!automaticFolderAnchorIdle() || (!value.folderNavigationLoading && path?.snapshot != refresh))
                retireAutomaticFolderAnchor()
        }
        if (value.folderNavigationLoading || value.folderNavigationError != null ||
            value.folderQuery.isBlank() && value.folderChildrenRefresh is LoadState.Loading) return
        if (folderView.committedItems != displayedFolders) return
        if (folderHeaderRestoring) {
            if (isLayoutRequested || !folderLayoutSettled()) return
            folderHeaderRestoring = false
        }
        restoredFolderPosition = false
        val anchor = pendingFolderAnchor ?: return
        if (anchor.refreshSnapshot != null && (isLayoutRequested || folderView.hasPendingAdapterUpdates() || !folderLayoutSettled())) return
        if (anchor.child == null && value.folderRefresh is LoadState.Loading) return
        if (anchor.child != null && value.folderAnchorKey != anchor.child) {
            pendingFolderAnchor = null
            if (anchor.refreshSnapshot == null) folderState.requestScrollToItem(0)
            return
        }
        val matching = anchor.key?.let { key -> displayedFolders.indexOfFirst { it.key == key }.takeIf { it >= 0 } }
        if (anchor.refreshSnapshot != null) {
            if (matching == null) retireAutomaticFolderAnchor()
            else folderState.requestAutomaticScrollToItem(matching, anchor.offset) { admitAutomaticFolderAnchor(anchor, matching) }
            return
        }
        if (anchor.child != null && matching == null) return
        pendingFolderAnchor = null
        restoreFolderAnchorHeader(anchor)
        folderState.requestScrollToItem(matching ?: 0, if (matching == null) 0 else anchor.offset)
    }

    private fun admitAutomaticFolderAnchor(anchor: FolderTrailAnchor, index: Int): Boolean {
        if (pendingFolderAnchor !== anchor) return false
        pendingFolderAnchor = null
        if (retired || !automaticFolderAnchorIdle() || !isAttachedToWindow || !state.active ||
            state.folderNavigationLoading || state.folderNavigationError != null ||
            (state.folderQuery.isBlank() && state.folderChildrenRefresh is LoadState.Loading) ||
            (anchor.child == null && state.folderRefresh is LoadState.Loading) ||
            (anchor.child != null && state.folderAnchorKey != anchor.child) ||
            folderPath(state)?.snapshot != anchor.refreshSnapshot || anchor.filterScope != folderFilterScope(state) ||
            isLayoutRequested || folderView.hasPendingAdapterUpdates() || !folderLayoutSettled() ||
            folderView.committedItems.getOrNull(index)?.key != anchor.key) return false
        restoreFolderAnchorHeader(anchor)
        return true
    }

    private fun restoreFolderAnchorHeader(anchor: FolderTrailAnchor) {
        anchor.headerCollapsed?.let { collapse ->
            // Apply the retained chrome before the queued anchor layout, so both use
            // the same viewport. Its synthetic scroll must not replace that choice.
            folderHeaderRestoring = true
            content.restoreFolderHeader(collapse)
        }
        if (folderHeaderRestoring && isAttachedToWindow && !reconciliationPending) {
            reconciliationPending = post(reconcileRenderedState)
        }
    }

    private fun navigateFolder(path: LibraryFolderPath, ancestor: Int, keyboard: Boolean) {
        if (!allowed() || tab != 2 || path != folderPath(state) || ancestor !in path.segments.indices) return
        if (!state.folderNavigationLoading && state.folderNavigationError == null) captureFolderAnchor(path)
        val filter = folderFilterScope(state)
        val saved = folderTrailAnchors.getOrNull(ancestor)?.takeIf { it.filterScope == filter }
        val branch = path.segments.getOrNull(ancestor + 1)?.takeIf { state.folderQuery.isBlank() }?.let {
            LibraryFolderKey(path.snapshot.rootUri, path.segments[ancestor].uri, it.uri)
        }
        returningFolderFocus = if (keyboard && branch != null && folderView.hasFocus() && !isInTouchMode) {
            folderKeyboardOpeners[ancestor]?.takeIf {
                it.child == branch && it.filterScope == filter &&
                    it.parent == path.copy(segments = path.segments.take(ancestor + 1))
            }?.let { FolderKeyboardReturn(path, it) }
        } else null
        val child = if (saved == null) branch else saved.child
        if (saved == null && child != null) {
            folderTrailAnchors[ancestor] = FolderTrailAnchor(folderNodeKey(child), child, 0, filterScope = filter)
        }
        pendingFolderAnchor = folderTrailAnchors.getOrNull(ancestor)?.takeIf { it.filterScope == filter }
        folderHeaderRestoring = false
        controls.dismissKeyboard()
        onFolderNavigate(path, ancestor, child)
    }

    private fun sameFolderRowInputs(previous: NativeReaderHomeState, next: NativeReaderHomeState): Boolean =
        // Route snapshots are retained when only Library pages change. Compare their identity so
        // the hidden grid does not walk either paging window just to decide whether to rebuild it.
        previous.folderRoots === next.folderRoots && previous.folderChildren === next.folderChildren &&
            previous.folderEntries === next.folderEntries && previous.recent === next.recent &&
            previous.selectedFolderRoot == next.selectedFolderRoot && previous.folderPath === next.folderPath &&
            previous.folderRootsLoading == next.folderRootsLoading && previous.folderRootsError == next.folderRootsError &&
            previous.folderNavigationLoading == next.folderNavigationLoading && previous.folderNavigationError == next.folderNavigationError &&
            previous.folderChildrenRefresh == next.folderChildrenRefresh && previous.folderChildrenAppend == next.folderChildrenAppend &&
            previous.folderChildrenPrepend == next.folderChildrenPrepend && previous.folderRefresh == next.folderRefresh &&
            previous.folderAppend == next.folderAppend && previous.folderPrepend == next.folderPrepend &&
            previous.folderQuery == next.folderQuery && previous.folderSort == next.folderSort &&
            previous.folderAnchorKey == next.folderAnchorKey && previous.hiddenTypes == next.hiddenTypes &&
            previous.libraryAccessGranted == next.libraryAccessGranted && previous.libraryTypesEnabled == next.libraryTypesEnabled &&
            previous.libraryScanning == next.libraryScanning && previous.currentAvailable == next.currentAvailable &&
            previous.currentHash == next.currentHash

    private fun folderItems(value: NativeReaderHomeState): List<NativeHomeItem> = buildList {
        val root = selectedFolder(value)
        if (root == null) {
            add(NativeHomeItem("folder-heading", "Folders", NativeHomeKind.HEADER))
            value.folderRoots.forEach { location -> add(NativeHomeItem(
                "folder-location:${location.uri}", folderRootTitle(location), NativeHomeKind.RECENT,
                subtitle = folderLocationSubtitle(location), folder = true)) }
            if (value.folderRootsLoading) add(NativeHomeItem("folder-roots-loading", "Loading locations", NativeHomeKind.LOADING))
            value.folderRootsError?.let { error -> add(NativeHomeItem("folder-roots-error", "Some locations could not be loaded", NativeHomeKind.MESSAGE,
                subtitle = error, actionLabel = "Retry")) }
            if (value.folderRoots.isEmpty() && !value.folderRootsLoading && value.folderRootsError == null) {
                add(NativeHomeItem(emptyRootsKey(value), "No indexed locations", NativeHomeKind.MESSAGE,
                    subtitle = "No accessible scan locations are currently available.",
                    actionLabel = if (value.libraryAccessGranted) "Refresh" else "Allow access"))
            }
            return@buildList
        }
        val path = folderPath(value)
        val current = path?.segments?.lastOrNull()
        val name = current?.displayName?.takeIf { it.isNotBlank() } ?: current?.uri ?: folderRootTitle(root)
        val hasParent = path != null && path.segments.size > 1
        add(NativeHomeItem("folder-location-heading", name, NativeHomeKind.HEADER,
            revision = path?.snapshot?.generation ?: 0, folderPath = path,
            secondaryEnabled = !value.folderNavigationLoading,
            actionLabel = if (hasParent) "Back" else "Locations",
            actionDescription = if (hasParent) "Back to parent folder" else "Back to locations"))
        if (value.folderNavigationLoading) {
            add(NativeHomeItem("folder-navigation-loading", "Opening folder", NativeHomeKind.LOADING))
            return@buildList
        }
        if (value.folderNavigationError != null) {
            add(NativeHomeItem("folder-navigation-error", "Folder could not be opened", NativeHomeKind.MESSAGE,
                subtitle = value.folderNavigationError, actionLabel = "Retry"))
            return@buildList
        }
        if (path == null) {
            add(NativeHomeItem("folder-hierarchy-unavailable", "Folders are not indexed yet", NativeHomeKind.MESSAGE,
                subtitle = "Documents from this location remain available.", actionLabel = "Refresh"))
        } else if (path.snapshot.state == LibraryHierarchyState.PREVIOUS_COMPLETE) {
            add(NativeHomeItem("folder-hierarchy-previous", "Showing previously indexed folders", NativeHomeKind.MESSAGE))
        }
        if (path != null && value.folderQuery.isBlank()) {
            folderChildRetryKey("prepend", value.folderChildrenPrepend)?.let { key ->
                add(NativeHomeItem(key, "", NativeHomeKind.ACTION, folderPath = path, actionLabel = "Retry"))
            }
            value.folderChildren.forEachIndexed { index, child ->
                if (child == null) {
                    add(NativeHomeItem("folder-child-placeholder:$index", "Loading folder", NativeHomeKind.RECENT,
                        enabled = false, folder = true, folderPath = path, folderChildIndex = index))
                } else if (child.snapshotGeneration == path.snapshot.generation && child.key.rootUri == root.uri &&
                    child.key.parentUri == path.segments.last().uri) {
                    add(NativeHomeItem(folderNodeKey(child.key), child.displayName?.takeIf { it.isNotBlank() } ?: child.key.uri,
                        NativeHomeKind.RECENT, revision = child.snapshotGeneration, folder = true,
                        folderPath = path, folderChildIndex = index))
                }
            }
            if (value.folderChildrenRefresh is LoadState.Loading && value.folderChildren.isEmpty())
                add(NativeHomeItem("folder-children-loading", "Loading folders", NativeHomeKind.LOADING))
            folderChildRetryKey("refresh", value.folderChildrenRefresh)?.let { key ->
                add(NativeHomeItem(key, "Folders could not be loaded", NativeHomeKind.MESSAGE, folderPath = path, actionLabel = "Retry"))
            }
            if (value.folderChildrenAppend is LoadState.Loading)
                add(NativeHomeItem("folder-children-appending", "Loading folders", NativeHomeKind.LOADING))
            folderChildRetryKey("append", value.folderChildrenAppend)?.let { key ->
                add(NativeHomeItem(key, "", NativeHomeKind.ACTION, folderPath = path, actionLabel = "Retry"))
            }
        }
        add(NativeHomeItem("folder-documents-heading", "Documents", NativeHomeKind.HEADER))
        if (value.folderPrepend is LoadState.Error) add(NativeHomeItem(
            folderDocumentErrorKey(value, root, "prepend", value.folderPrepend), "", NativeHomeKind.ACTION, folderPath = path, actionLabel = "Retry"))
        if (value.folderRefresh is LoadState.Error) {
            add(NativeHomeItem(folderDocumentErrorKey(value, root, "refresh", value.folderRefresh), "Documents could not be loaded", NativeHomeKind.MESSAGE,
                folderPath = path, actionLabel = "Retry", actionDescription = "Retry folder documents"))
        }
        if (value.folderEntries.isNotEmpty()) {
            addDocumentRows(value, value.folderEntries, "folder-placeholder", NativeHomeKind.RECENT)
        } else when {
            value.folderRefresh is LoadState.Loading -> add(NativeHomeItem("folder-loading", "Loading documents", NativeHomeKind.LOADING))
            value.folderRefresh is LoadState.Error -> Unit
            value.folderQuery.isNotBlank() || value.hiddenTypes.isNotEmpty() -> add(NativeHomeItem(folderRecoveryKey(value, root), "No matching documents", NativeHomeKind.MESSAGE,
                folderPath = path, enabled = value.folderQuery.isNotBlank() || value.libraryTypesEnabled,
                subtitle = if (value.folderQuery.isNotBlank()) "Try another name or clear your search." else "Choose more document types to see your files.",
                actionLabel = if (value.folderQuery.isNotBlank()) "Clear search" else "Show all types",
                secondActionLabel = if (value.folderQuery.isNotBlank() && value.hiddenTypes.isNotEmpty()) "Show all types" else null,
                secondaryEnabled = value.libraryTypesEnabled))
            else -> add(NativeHomeItem("folder-empty", if (path == null) "No indexed documents in this location" else "No indexed documents in this folder", NativeHomeKind.MESSAGE,
                subtitle = if (value.libraryScanning) "The index is still being updated." else "Only indexed documents are shown."))
        }
        if (value.folderAppend is LoadState.Loading) add(NativeHomeItem("folder-appending", "Loading documents", NativeHomeKind.LOADING))
        if (value.folderAppend is LoadState.Error) add(NativeHomeItem(
            folderDocumentErrorKey(value, root, "append", value.folderAppend), "", NativeHomeKind.ACTION, folderPath = path, actionLabel = "Retry"))
    }

    private fun captureFolderRootAnchor(): FolderRootAnchor? {
        if (!folderLayoutSettled() || folderView.hasPendingAdapterUpdates()) return null
        val layout = folderState.layoutInfo
        val first = layout.visibleItemsInfo.firstOrNull { layout.intersectsViewport(it) } ?: return null
        val key = first.key as? String ?: return null
        if (key != "folder-heading" && !key.startsWith("folder-location:")) return null
        if (folderView.committedItems.getOrNull(first.index)?.key != key) return null
        val manager = folderView.layoutManager ?: return null
        val row = manager.findViewByPosition(first.index)?.takeIf {
            folderView.getChildAdapterPosition(it) == first.index && it.tag == key
        } ?: return null
        val bounds = Rect().also { manager.getDecoratedBoundsWithMargins(row, it) }
        return FolderRootAnchor(key, first.index, folderView.paddingTop - bounds.top)
    }

    private fun returnToFolderRoots() {
        pendingFolderRootReturn = true
        onFolderSelected(null)
    }

    private fun folderAction(item: NativeHomeItem, action: Int): Boolean {
        if (!allowed() || tab != 2) return false
        when {
            item.key.startsWith("folder-location:") -> {
                val root = state.folderRoots.firstOrNull { "folder-location:${it.uri}" == item.key } ?: return false
                pendingFolderRootReturn = false
                folderRootAnchor = captureFolderRootAnchor()
                onFolderSelected(root.uri)
                folderState.requestScrollToItem(0)
            }
            item.key == "folder-location-heading" -> {
                val path = folderPath(state)
                if (item.folderPath != path) return false
                if (action >= NativeHomeCollectionView.FOLDER_ANCESTOR) {
                    val ancestor = action - NativeHomeCollectionView.FOLDER_ANCESTOR
                    if (path == null || state.folderNavigationLoading || ancestor !in 0 until path.segments.lastIndex) return false
                    navigateFolder(path, ancestor, confirmingFolderKey)
                } else if (path != null && state.folderNavigationLoading) {
                    navigateFolder(path, path.segments.lastIndex, confirmingFolderKey)
                } else if (path != null && path.segments.size > 1) {
                    navigateFolder(path, path.segments.lastIndex - 1, confirmingFolderKey)
                }
                else returnToFolderRoots()
            }
            item.key.startsWith("folder-node:") -> {
                val child = currentFolderChild(item) ?: return false
                val path = requireNotNull(item.folderPath)
                captureFolderAnchor(path)
                returningFolderFocus = null
                if (confirmingFolderKey && folderView.findFocus()?.tag == item.key) {
                    folderKeyboardOpeners[path.segments.lastIndex] = FolderKeyboardOpener(path, child.key, folderFilterScope(state))
                } else folderKeyboardOpeners.remove(path.segments.lastIndex)
                controls.dismissKeyboard()
                onFolderEnter(path, child.key)
            }
            item.key == "folder-navigation-error" -> onFolderNavigationRetry()
            item.key.startsWith("folder-children-prepend-error:") || item.key.startsWith("folder-children-refresh-error:") ||
                item.key.startsWith("folder-children-append-error:") -> {
                if (action != NativeHomeCollectionView.OPEN || state.folderQuery.isNotBlank() ||
                    state.folderNavigationLoading || state.folderNavigationError != null ||
                    item.folderPath == null || item.folderPath != folderPath(state) || displayedFolders.none { it.key == item.key } ||
                    !folderChildRetryCurrent(item.key, state.folderChildrenRefresh, state.folderChildrenAppend, state.folderChildrenPrepend)) return false
                onFolderChildrenRetry()
            }
            item.key == "folder-roots-error" -> {
                if (action != NativeHomeCollectionView.OPEN || state.selectedFolderRoot != null ||
                    state.folderRootsLoading || state.folderRootsError == null) return false
                onFolderRootsRetry()
            }
            item.key == "folder-hierarchy-unavailable" -> onRefresh()
            item.key == emptyRootsKey(state) -> {
                if (action != NativeHomeCollectionView.OPEN || state.folderRoots.isNotEmpty() ||
                    state.folderRootsLoading || state.folderRootsError != null) return false
                if (state.libraryAccessGranted) onRefresh() else onLibraryAccess()
            }
            item.key.startsWith("folder-refresh-error:") || item.key.startsWith("folder-prepend-error:") ||
                item.key.startsWith("folder-append-error:") -> {
                if (action != NativeHomeCollectionView.OPEN || state.folderNavigationLoading || state.folderNavigationError != null ||
                    item.folderPath != folderPath(state) || displayedFolders.none { it.key == item.key }) return false
                onFolderRetry()
            }
            item.key.startsWith("folder-filtered:") -> {
                val root = selectedFolder(state) ?: return false
                if (item.key != folderRecoveryKey(state, root) || item.folderPath != folderPath(state) ||
                    state.folderNavigationLoading || state.folderNavigationError != null ||
                    state.folderEntries.isNotEmpty() || state.folderRefresh !is LoadState.NotLoading) return false
                when {
                    action == NativeHomeCollectionView.OPEN && state.folderQuery.isNotBlank() -> onFolderFilter("", null)
                    state.libraryTypesEnabled && state.hiddenTypes.isNotEmpty() &&
                        (action == NativeHomeCollectionView.OPEN && state.folderQuery.isBlank() ||
                            action == NativeHomeCollectionView.SECONDARY && state.folderQuery.isNotBlank()) -> onHiddenTypesChange(emptySet())
                    else -> return false
                }
                folderState.requestScrollToItem(0)
            }
            else -> {
                if (selectedFolder(state) == null || state.folderNavigationLoading || state.folderNavigationError != null) return false
                val entry = state.folderEntries.getOrNull(item.pagingIndex) as? LibraryEntry.Document ?: return false
                if (entry.key != item.key || entry.value.revision != item.revision ||
                    isLibraryCategoryExcluded(entry.value.category)) return false
                controls.dismissKeyboard(force = true)
                onLibrary(entry.value)
            }
        }
        return true
    }

    private fun publishVisible() {
        if (retired || !::state.isInitialized) return
        publishFolders()
        if (!paneExposed(0)) { publishRecent(emptyList(), emptyList()); requested = emptySet() }
        else publishRecentViewport()
        if (!paneExposed(1)) publishLibrary(emptyList()) else {
            publishLibrary(visibleDocuments(libraryState.layoutInfo, displayedLibrary, state.entries, lastLibrary))
        }
    }

    private fun publishRecentViewport() {
        val layout = recentState.layoutInfo
        if (nativeRecentViewportMatches(layout, displayedRecent, state.recent, state.currentHash, lastRecent, requested)) return
        val hashes = ArrayList<String>()
        val documents = ArrayList<StoredDocument>()
        val seen = HashSet<String>()
        for (row in layout.visibleItemsInfo) {
            if (row.offset + row.size <= layout.viewportStartOffset || row.offset >= layout.viewportEndOffset) continue
            val hash = row.key as? String ?: continue
            val document = state.recent.firstOrNull { it.hash == hash }
            if (document == null && hash != state.currentHash) continue
            val displayed = displayedRecent.getOrNull(row.index)
            // Recycler geometry may still belong to the committed order while a diff is pending.
            if ((displayed?.kind != NativeHomeKind.RECENT || displayed.key != hash) &&
                displayedRecent.none { it.kind == NativeHomeKind.RECENT && it.key == hash }) continue
            if (seen.add(hash)) {
                hashes.add(hash)
                if (document != null) documents.add(document)
            }
        }
        publishRecent(documents, hashes)
        val previousRequests = requested
        val request = onPreviewRequest
        for (hash in hashes) if (hash !in previousRequests) request(hash)
        requested = seen
    }

    private fun publishRecent(documents: List<StoredDocument>, hashes: List<String>) {
        val previous = lastRecent
        if (previous == null || documents != previous.first || hashes != previous.second) {
            lastRecent = documents to hashes
            onRecentVisible(documents, hashes)
        }
    }

    private fun publishLibrary(documents: List<LibraryDocument>) {
        if (documents != lastLibrary) { lastLibrary = documents; onLibraryVisible(documents) }
    }

    private fun NativeLibraryLayoutInfo.intersectsViewport(row: NativeLibraryItemInfo): Boolean =
        row.topOffset + row.height > viewportStartOffset && row.topOffset < viewportEndOffset

    private fun visibleDocumentAt(
        layout: NativeLibraryLayoutInfo,
        row: NativeLibraryItemInfo,
        displayedItems: List<NativeHomeItem>,
        entries: List<LibraryEntry?>,
    ): LibraryDocument? {
        if (!layout.intersectsViewport(row)) return null
        val displayed = displayedItems.getOrNull(row.index) ?: return null
        val entry = entries.getOrNull(displayed.pagingIndex) as? LibraryEntry.Document ?: return null
        return entry.value.takeIf { entry.key == row.key }
    }

    private fun matchesVisibleDocuments(
        layout: NativeLibraryLayoutInfo,
        displayedItems: List<NativeHomeItem>,
        entries: List<LibraryEntry?>,
        previous: List<LibraryDocument>,
    ): Boolean {
        var matched = 0
        for (index in layout.visibleItemsInfo.indices) {
            val row = layout.visibleItemsInfo[index]
            val document = visibleDocumentAt(layout, row, displayedItems, entries) ?: continue
            if (matched == previous.size || document != previous[matched]) return false
            matched++
        }
        return matched == previous.size
    }

    private fun visibleDocuments(
        layout: NativeLibraryLayoutInfo,
        displayedItems: List<NativeHomeItem>,
        entries: List<LibraryEntry?>,
        previous: List<LibraryDocument>?,
    ): List<LibraryDocument> {
        // A repeated ID cannot match the previous distinct list. Let the fallback
        // resolve duplicates in viewport order along with other changed results.
        if (previous != null && matchesVisibleDocuments(layout, displayedItems, entries, previous)) return previous
        val documents = ArrayList<LibraryDocument>()
        val seenIds = HashSet<Long>()
        for (row in layout.visibleItemsInfo) {
            val document = visibleDocumentAt(layout, row, displayedItems, entries) ?: continue
            if (seenIds.add(document.id)) documents.add(document)
        }
        return documents
    }

    private fun restoreFolderKeyboardFocus(path: LibraryFolderPath?) {
        val returning = returningFolderFocus ?: return
        val opener = returning.opener
        if (state.folderNavigationError != null || opener.filterScope != folderFilterScope(state) ||
            tab != 2 || !allowed() || !hasWindowFocus() || isInTouchMode || !folderView.hasFocus()) {
            returningFolderFocus = null
            return
        }
        // The route can reconcile the old child once more before it binds the loading state.
        if (path == returning.source) return
        if (path != opener.parent) {
            returningFolderFocus = null
            return
        }
        if (state.folderNavigationLoading || state.folderChildrenRefresh is LoadState.Loading) return
        // The path may bind before its scoped child page. Check each paging snapshot once.
        val children = state.folderChildren
        if (returning.checkedChildren !== children) {
            returning.checkedChildren = children
            returning.openerInChildren = children.any {
                it != null && it.key == opener.child && it.snapshotGeneration == opener.parent.snapshot.generation
            }
        }
        if (!returning.openerInChildren || pendingFolderAnchor != null || folderHeaderRestoring ||
            isLayoutRequested || !folderLayoutSettled()) return
        returningFolderFocus = null
        val key = folderNodeKey(opener.child)
        val layout = folderState.layoutInfo
        val visible = layout.visibleItemsInfo.firstOrNull { it.key == key && layout.intersectsViewport(it) } ?: return
        folderView.restoreVisibleRowFocus(key, visible.index)
    }

    private fun publishFolders() {
        if (retired || !::state.isInitialized) return
        val documents = if (!paneExposed(2) || selectedFolder(state) == null) emptyList() else {
            visibleDocuments(folderState.layoutInfo, displayedFolders, state.folderEntries, lastFolder)
        }
        if (documents != lastFolder) { lastFolder = documents; onFolderVisible(documents) }
        val path = folderPath(state)
        restoreFolderKeyboardFocus(path)
        if (paneExposed(2) && path != null && !state.folderNavigationLoading && state.folderNavigationError == null &&
            (state.folderQuery.isNotBlank() || state.folderChildrenRefresh !is LoadState.Loading) && pendingFolderAnchor == null &&
            !folderHeaderRestoring && !isLayoutRequested && folderLayoutSettled()) {
            val child = captureFolderAnchor(path, prepareRestore = false)?.child
            val previous = lastFolderChildAnchor
            if (state.folderQuery.isBlank() && (previous == null || previous.first != path || previous.second != child)) {
                lastFolderChildAnchor = path to child
                onFolderChildAnchor(path, child)
            }
        }
    }

    private fun undoObservation(): RecentUndoViewportObservation {
        val layout = recentState.layoutInfo
        val metrics = resources.displayMetrics
        return RecentUndoViewportObservation(
            recentView.committedItems.filter { it.kind == NativeHomeKind.RECENT }.map { RecentMembership(it.key, it.revision) },
            RecentViewportGeometry(layout.viewportSize.width, layout.viewportSize.height, layout.viewportStartOffset,
                layout.viewportEndOffset, metrics.density, resources.configuration.fontScale),
            layout.visibleItemsInfo.mapNotNull { row -> (row.key as? String)?.let { RecentVisibleRow(it, row.offset, row.size) } },
            allowed() && tab == 0 && !state.resumeLookupPending, recentState.isScrollInProgress, state.recentUndoRestoration)
    }

    private fun reconcileUndo() {
        if (retired || !isAttachedToWindow || !::state.isInitialized) return
        val event = state.recentUndoRestoration
        val captured = undoViewport
        if (captured == null) { if (event != null) onRecentUndoRestorationConsumed(event); return }
        val decision = decideRecentUndoViewport(captured, undoObservation())
        undoViewport = decision.capture
        if (event != null && decision.restoreIndex != null) {
            // Undo membership excludes section/action rows; the recycler's positions include them.
            val index = recentView.committedItems.indexOfFirst { it.kind == NativeHomeKind.RECENT &&
                it.key == event.dismissal.hash && it.revision == event.restoredRevision }
            if (index >= 0 && onRecentUndoRestorationConsumed(event)) recentState.requestScrollToItem(index, -captured.offset)
        } else if (event != null && decision.capture == null) onRecentUndoRestorationConsumed(event)
    }

    private fun retireHeaderFocusRestoration() {
        restoredHeaderFocus = null
        restoredHeaderFocusAdmitted = false
    }

    private fun headerKeyboardFocusRole(): HeaderFocusRole? {
        if (!allowed() || isInTouchMode || tabMotion != null) return null
        return when {
            brand.hasFocus() -> HeaderFocusRole.ABOUT
            open.hasFocus() -> HeaderFocusRole.OPEN
            settings.hasFocus() -> HeaderFocusRole.SETTINGS
            tab == 0 && (inlineRecentDrafts.hasFocus() || listDraftsAction()?.hasFocus() == true) -> HeaderFocusRole.DRAFTS
            else -> null
        }
    }

    private fun restoreHeaderKeyboardFocus() {
        val role = restoredHeaderFocus ?: return
        if (!allowed() || !isAttachedToWindow || !hasWindowFocus() || !isShown || !isEnabled || tabMotion != null) return
        if (isInTouchMode || role == HeaderFocusRole.DRAFTS && tab != 0) {
            retireHeaderFocusRestoration()
            return
        }
        if (role == HeaderFocusRole.DRAFTS && recentView.hasPendingAdapterUpdates()) return
        val visible = android.graphics.Rect()
        fun visibleTarget(view: View?) = view?.takeIf {
            it.isShown && it.isEnabled && it.isFocusable && it.width > 0 && it.height > 0 &&
                it.getGlobalVisibleRect(visible) && visible.width() >= it.width && visible.height() >= it.height
        }
        val target = when (role) {
            HeaderFocusRole.LICENSES, HeaderFocusRole.ABOUT -> visibleTarget(brand)
            HeaderFocusRole.OPEN -> visibleTarget(open)
            HeaderFocusRole.SETTINGS -> visibleTarget(settings)
            HeaderFocusRole.DRAFTS -> visibleTarget(if (inlineRecentHeading) inlineRecentDrafts else listDraftsAction())
                ?: visibleTarget(settings)
        }
        // Consume before requesting focus; never retry over a later user choice or scroll to a hidden action.
        retireHeaderFocusRestoration()
        target?.requestFocus()
    }

    fun saveHomeState(): Bundle = Bundle().apply {
        putString("headerKeyboardFocus", (restoredHeaderFocus ?: headerKeyboardFocusRole())?.name)
        putInt("tab", tab); putString("query", query); putInt("density", densityStep)
        putInt("recentIndex", recentState.savedIndex); putInt("recentOffset", recentState.savedOffset)
        putInt("libraryIndex", libraryState.savedIndex); putInt("libraryOffset", libraryState.savedOffset)
        if (pendingFolderRootReturn) putBoolean("folderReturnToLocations", true)
        else {
            putInt("folderIndex", folderState.savedIndex)
            putInt("folderOffset", folderState.savedOffset)
        }
        putString("folderRootKey", folderRootAnchor?.key)
        putInt("folderRootIndex", folderRootAnchor?.index ?: -1)
        putInt("folderRootOffset", folderRootAnchor?.offset ?: 0)
        for (scope in 1..2) {
            val selection = if (controlsScope == scope) controls.querySnapshot() else querySelections[scope]
            if (selection != null) {
                putString("sectionQuery$scope", selection.query)
                putInt("sectionSelectionStart$scope", selection.start)
                putInt("sectionSelectionEnd$scope", selection.end)
            }
        }
    }

    fun handleBack(): Boolean {
        if (isSearchSection() && controls.handleBack()) return true
        if (tab == 2 && ::state.isInitialized && selectedFolder(state) != null) {
            val path = folderPath(state)
            if (path != null && state.folderNavigationLoading) navigateFolder(path, path.segments.lastIndex, keyboard = true)
            else if (path != null && path.segments.size > 1) navigateFolder(path, path.segments.lastIndex - 1, keyboard = true)
            else returnToFolderRoots()
            return true
        }
        return false
    }

    fun restoreHomeState(saved: Bundle) {
        cancelRecentDraftsAccessibilityFocus()
        retireLibraryBrowse()
        clearFolderKeyboardFocus()
        clearRefreshKey()
        content.invalidateOwner(releaseHeaderDeferral = true)
        tab = saved.getInt("tab", 0).coerceIn(0, 2)
        restoredHeaderFocus = HeaderFocusRole.entries.firstOrNull { it.name == saved.getString("headerKeyboardFocus") }
        restoredHeaderFocusAdmitted = false
        query = saved.getString("query").orEmpty().takeScalarSafe(LIBRARY_QUERY_LIMIT)
        restoredFilterPending = tab == 1
        densityStep = saved.getInt("density", 0).coerceIn(0, 2)
        val rootIndex = saved.getInt("folderRootIndex", -1)
        folderRootAnchor = if (rootIndex >= 0)
            FolderRootAnchor(saved.getString("folderRootKey"), rootIndex, saved.getInt("folderRootOffset", 0)) else null
        pendingFolderRootReturn = saved.getBoolean("folderReturnToLocations", false)
        controlsScope = -1
        for (scope in 1..2) {
            val text = saved.getString("sectionQuery$scope")
            val start = saved.getInt("sectionSelectionStart$scope", -1)
            val end = saved.getInt("sectionSelectionEnd$scope", -1)
            querySelections[scope] = if (text != null && start in 0..text.length && end in 0..text.length)
                NativeLibraryQuerySnapshot(text, start, end) else null
        }
        restoredFolderPosition = !pendingFolderRootReturn
        pendingFolderAnchor = null
        folderHeaderRestoring = false
        if (!pendingFolderRootReturn)
            folderState.requestScrollToItem(saved.getInt("folderIndex", 0), saved.getInt("folderOffset", 0))
        settleTabs()
        recentState.requestScrollToItem(saved.getInt("recentIndex", 0), saved.getInt("recentOffset", 0))
        libraryState.requestScrollToItem(saved.getInt("libraryIndex", 0), saved.getInt("libraryOffset", 0))
        if (::state.isInitialized) render(state)
    }

    fun release() {
        if (retired) return
        upperChromeViewport.retireInput()
        retireLibraryBrowse()
        clearFolderKeyboardFocus()
        retireHeaderFocusRestoration()
        retired = true
        progressSlot.show(null)
        progressSlot.view.visibility = if (tab == 1 || tab == 2) View.INVISIBLE else View.GONE
        clearRefreshKey()
        removeRefreshAction()
        cancelRenderedStateReconciliation()
        content.invalidateOwner(endSequence = true)
        settleTabs()
        observation?.cancel(); observation = null
        if (selectedLibrary) onLibrarySelected(false)
        onLibraryVisible(emptyList()); onRecentVisible(emptyList(), emptyList())
        onFolderVisible(emptyList())
        onLibraryScrolling(false)
        lastCollectionScrolling = false
        controls.release()
        headerBar.close()
        listOf(retry, inlineRecentDrafts).forEach { it.close() }
        recentView.release(); libraryView.release()
        folderView.release()
    }
}
