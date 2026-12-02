package app.smallthingz.alldoc.ui

import android.app.Activity
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.paging.AsyncPagingDataDiffer
import androidx.paging.CombinedLoadStates
import androidx.paging.LoadState
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListUpdateCallback
import app.smallthingz.alldoc.theme.DocumentColors
import smallthingz.ui.components.NativeBackdropStyle
import smallthingz.ui.components.NativeUiAppearance
import smallthingz.ui.reverb.ReverbDesign
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Retains paging and collection owners while other routes cover the library. */
internal class NativeReaderHomeRoute(
    private val activity: Activity,
    private val owner: LifecycleOwner,
    private val model: ReaderModel,
    private val access: ReaderAccessModel?,
    private val onOpen: () -> Unit,
    private val onInternalOpen: () -> Unit,
    private val onSettings: () -> Unit,
    private val onAbout: () -> Unit,
    private val onAccess: () -> Unit,
    private val editing: MarkdownEditModel? = null,
    private val onMarkdownDrafts: () -> Unit = {},
) : NativeReaderRoute {
    private val home = NativeReaderHome(activity).apply {
        background = ColorDrawable()
        if (Build.VERSION.SDK_INT >= 29) isForceDarkAllowed = false
    }
    override val view: View get() = home
    private var active = false
    private var loadStates: CombinedLoadStates? = null
    private var folderLoadStates: CombinedLoadStates? = null
    private var folderChildLoadStates: CombinedLoadStates? = null
    private var disposed = false
    private var pagePalette: NativeReaderPalette? = null
    private var pageBackdrops: NativeBackdropStyle? = null
    private var libraryRowsDirty = true
    private var libraryRows = emptyList<LibraryEntry>()
    private var libraryEmptyResult: LibraryEntry.EmptyResult? = null
    private var folderRowsDirty = true
    private var retainedFolderRows: FolderDocumentPresentation? = null
    private var childRowsDirty = true
    private var retainedChildRows: FolderChildPresentation? = null
    private val differ = AsyncPagingDataDiffer(
        diffCallback = object : DiffUtil.ItemCallback<LibraryEntry>() {
            override fun areItemsTheSame(oldItem: LibraryEntry, newItem: LibraryEntry) = oldItem.key == newItem.key
            override fun areContentsTheSame(oldItem: LibraryEntry, newItem: LibraryEntry) = oldItem == newItem
        },
        updateCallback = object : ListUpdateCallback {
            override fun onInserted(position: Int, count: Int) = run { libraryRowsDirty = true; scheduleBind() }
            override fun onRemoved(position: Int, count: Int) = run { libraryRowsDirty = true; scheduleBind() }
            override fun onMoved(fromPosition: Int, toPosition: Int) = run { libraryRowsDirty = true; scheduleBind() }
            override fun onChanged(position: Int, count: Int, payload: Any?) = run { libraryRowsDirty = true; scheduleBind() }
        },
    )
    private val folderDiffer = AsyncPagingDataDiffer(
        diffCallback = object : DiffUtil.ItemCallback<LibraryEntry>() {
            override fun areItemsTheSame(oldItem: LibraryEntry, newItem: LibraryEntry) = oldItem.key == newItem.key
            override fun areContentsTheSame(oldItem: LibraryEntry, newItem: LibraryEntry) = oldItem == newItem
        },
        updateCallback = object : ListUpdateCallback {
            override fun onInserted(position: Int, count: Int) = run { folderRowsDirty = true; scheduleBind() }
            override fun onRemoved(position: Int, count: Int) = run { folderRowsDirty = true; scheduleBind() }
            override fun onMoved(fromPosition: Int, toPosition: Int) = run { folderRowsDirty = true; scheduleBind() }
            override fun onChanged(position: Int, count: Int, payload: Any?) = run { folderRowsDirty = true; scheduleBind() }
        },
    )
    private val folderChildDiffer = AsyncPagingDataDiffer(
        diffCallback = object : DiffUtil.ItemCallback<FolderChildEntry>() {
            override fun areItemsTheSame(oldItem: FolderChildEntry, newItem: FolderChildEntry) =
                oldItem.prefix == newItem.prefix && oldItem.folder?.key == newItem.folder?.key
            override fun areContentsTheSame(oldItem: FolderChildEntry, newItem: FolderChildEntry) = oldItem == newItem
        },
        updateCallback = object : ListUpdateCallback {
            override fun onInserted(position: Int, count: Int) = run { childRowsDirty = true; scheduleBind() }
            override fun onRemoved(position: Int, count: Int) = run { childRowsDirty = true; scheduleBind() }
            override fun onMoved(fromPosition: Int, toPosition: Int) = run { childRowsDirty = true; scheduleBind() }
            override fun onChanged(position: Int, count: Int, payload: Any?) = run { childRowsDirty = true; scheduleBind() }
        },
    )
    private var pending = false
    private val refresh = Runnable { pending = false; if (!disposed) bind(active) }
    private val jobs: Job

    init {
        home.onOpen = { model.cancelAutomaticResume(); onOpen() }
        home.onSettings = onSettings
        home.onAbout = onAbout
        home.onRecent = { onInternalOpen(); model.reopenDocument(it) }
        home.onRecentRetry = model::refreshRecentDocuments
        home.onMarkdownDrafts = onMarkdownDrafts
        home.onResume = { if (model.showReader(true, model.documentId)) onInternalOpen() }
        home.onDismissRecent = model::dismissRecent
        home.onRecentUndoRestorationConsumed = model::consumeRecentUndoRestoration
        home.onCancelResume = {
            if (model.restoringLastDocument && !model.readerVisible && !model.loading) model.cancelAutomaticResume()
        }
        home.onLibrary = { onInternalOpen(); model.openLibraryDocument(it) }
        // A new mask is already authoritative while Paging still displays its previous results.
        home.isLibraryCategoryExcluded = { it in model.libraryHiddenTypes }
        home.isLibraryEmptyResultCurrent = { libraryEmptyResult?.query == model.libraryRequestedQuery }
        home.onLibraryAccess = onAccess
        home.onLibraryFilter = model::setLibraryFilter
        home.onLibraryBrowseReturn = model::restoreLibraryBrowse
        home.onLibrarySortChange = model::setLibrarySort
        home.onHiddenTypesChange = model::setLibraryHiddenTypes
        home.onLibrarySelected = model::setLibraryActive
        home.onLibraryVisible = model::setLibraryVisible
        home.onFolderVisible = model::setFolderVisible
        home.onLibraryScrolling = model::setLibraryScrolling
        home.onFolderSelected = model::selectFolderRoot
        home.onFolderEnter = model::enterLibraryFolder
        home.onFolderNavigate = model::navigateLibraryFolder
        home.onFolderChildAnchor = model::rememberLibraryFolderAnchor
        home.onFolderNavigationRetry = model::retryFolderNavigation
        home.onFolderChildrenRetry = { model.retryFolderNavigation(); folderChildDiffer.retry() }
        home.onFolderChildAccess = { index -> if (index in 0 until folderChildDiffer.itemCount) folderChildDiffer.getItem(index) }
        home.onFolderFilter = model::setFolderFilter
        home.onFolderSortChange = model::setFolderSort
        home.onFolderRetry = { folderDiffer.retry(); model.refreshLibraryFolders() }
        home.onFolderRootsRetry = {
            if (model.selectedFolderRoot == null && !model.folderRootsLoading && model.folderRootsError != null)
                model.refreshLibraryFolders()
        }
        home.onFolderAccess = { index -> if (index in 0 until folderDiffer.itemCount) folderDiffer.getItem(index) }
        home.onRecentVisible = model::setRecentPreviewsVisible
        home.onPreviewRequest = model::requestRecentPreview
        home.onRefresh = { differ.refresh(); model.refreshLibrary() }
        home.onRetry = differ::retry
        home.onPagingAccess = { index -> if (index in 0 until differ.itemCount) differ.getItem(index) }
        home.onTabSelected = model::cancelAutomaticResume
        // Equal refreshes settle presentation without replacing retained rows. Row edits and
        // the current folder scope independently invalidate their cached snapshots.
        differ.addOnPagesUpdatedListener { scheduleBind() }
        folderDiffer.addOnPagesUpdatedListener { scheduleBind() }
        folderChildDiffer.addOnPagesUpdatedListener { scheduleBind() }
        differ.addLoadStateListener { loadStates = it; scheduleBind() }
        folderDiffer.addLoadStateListener { folderLoadStates = it; scheduleBind() }
        folderChildDiffer.addLoadStateListener { folderChildLoadStates = it; scheduleBind() }
        jobs = owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { model.libraryPages.collectLatest { differ.submitData(it) } }
                launch { model.folderPages.collectLatest { folderDiffer.submitData(it) } }
                launch { model.folderChildPages.collectLatest { folderChildDiffer.submitData(it) } }
                launch { model.librarySettingsLoaded.collect { scheduleBind() } }
                editing?.let { editor -> launch {
                    editor.state.map { it.hasRecoverableDrafts }.distinctUntilChanged().collect { scheduleBind() }
                } }
            }
        }
    }

    /** The shared page recipe owns grain; this route only selects the page-paper preference. */
    internal fun applyPagePalette(palette: NativeReaderPalette,
        appearance: NativeUiAppearance = ReverbDesign.appearance) {
        if (pagePalette == palette && pageBackdrops == appearance.backdrops) return
        home.background = NativeReaderTheme.background(activity, palette, appearance = appearance)
        pagePalette = palette
        pageBackdrops = appearance.backdrops
    }

    internal fun homePaintDiagnostic(): org.json.JSONObject? {
        if (!app.smallthingz.alldoc.BuildConfig.DEBUG) return null
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper())
            return org.json.JSONObject().put("status", "not_main_thread")
        fun palette(value: NativeReaderPalette?): Any = value?.let {
            org.json.JSONObject().put("dark", it.dark).put("paper", it.paper)
                .put("backgroundArgb", it.background).put("surfaceArgb", it.surface)
                .put("raisedArgb", it.raised).put("fieldArgb", it.field)
                .put("schemeBackgroundArgb", it.colorScheme.background)
        } ?: org.json.JSONObject.NULL
        val appearance = model.appAppearance
        val fresh = NativeReaderTheme.palette(activity, appearance)
        return org.json.JSONObject().put("status", "observed")
            .put("observationUptimeMillis", android.os.SystemClock.uptimeMillis())
            .put("frameJoined", false).put("routeIdentity", System.identityHashCode(this))
            .put("active", active).put("disposed", disposed)
            .put("platformUiMode", activity.resources.configuration.uiMode)
            .put("appTheme", appearance.theme.name).put("appPaper", appearance.paper)
            .put("appTint", appearance.tint).put("freshResolvedPalette", palette(fresh))
            .put("cachedPaletteAtLastAssignment", palette(pagePalette))
            .put("cachedBackdropIdentity", pageBackdrops?.let { System.identityHashCode(it) } ?: org.json.JSONObject.NULL)
            .put("freshBackdropIdentity", System.identityHashCode(ReverbDesign.appearance.backdrops))
            .put("ownedViews", home.homePaintViews())
    }

    override fun bind(active: Boolean) {
        this.active = active
        val info = model.info
        val palette = NativeReaderTheme.palette(activity, model.appAppearance)
        applyPagePalette(palette)
        val colors = NativeHomeColors(palette.content, palette.muted, palette.accent, palette.surface,
            palette.raised, palette.muted, DocumentColors.palette(model.effectivePreviewSettings).background,
            field = palette.field, onAccent = palette.onAccent, paperTexture = palette.paper,
            basePalette = palette.colorScheme.pageControls, colorScheme = palette.colorScheme)
        val empty = LoadState.NotLoading(false)
        val worksheetLocation = if (!model.loading && model.currentDocumentAvailable && model.sheetMode) {
            val pose = model.sheetPosition
            model.sheetGeometry?.takeIf { geometry ->
                geometry.sheet.index == pose.sheet && geometry.sheet.rowCount > 0 && geometry.sheet.columnCount > 0 &&
                    model.workbook?.sheets?.any { it.index == pose.sheet } == true
            }?.let { geometry ->
                // Same viewport location as the worksheet's accessibility description;
                // the retained Present page is a separate anchor, not worksheet progress.
                val cell = "${worksheetColumn(geometry.columnAt(pose.x))}${geometry.rowAt(pose.y) + 1}"
                if (geometry.sheet.name.isBlank()) cell else "${geometry.sheet.name} · $cell"
            }
        } else null
        if (libraryRowsDirty) {
            val items = differ.snapshot().items
            libraryEmptyResult = items.singleOrNull() as? LibraryEntry.EmptyResult
            libraryRows = if (libraryEmptyResult == null) items else emptyList()
            libraryRowsDirty = false
        }
        val folderPath = model.folderPath
        val folderRows = if (model.folderNavigationLoading || model.folderNavigationError != null) null else {
            val prefix = model.folderPagePrefix
            if (folderRowsDirty || retainedFolderRows?.prefix != prefix) {
                retainedFolderRows = FolderDocumentPresentation(prefix, folderDiffer.snapshot().items)
                folderRowsDirty = false
            }
            retainedFolderRows
        }
        val childPrefix = model.folderChildPagePrefix
        val childRows = if (model.folderNavigationLoading || model.folderNavigationError != null ||
            folderPath == null || childPrefix == null) null else {
            if (childRowsDirty || retainedChildRows?.prefix != childPrefix) {
                retainedChildRows = FolderChildPresentation(childPrefix, folderChildDiffer.snapshot().items)
                childRowsDirty = false
            }
            retainedChildRows
        }
        home.render(NativeReaderHomeState(
            active = active, recent = model.recentDocuments, recentLoading = model.recentLoading,
            recentHistoryAvailable = model.recentHistoryAvailable,
            hasMarkdownDrafts = editing?.state?.value?.hasRecoverableDrafts == true,
            resumeLookupPending = model.restoringLastDocument && !model.readerVisible && !model.loading,
            recentDismissPending = model.recentDismissPending, recentUndoRestoration = model.recentUndoRestoration,
            currentTitle = info?.let { model.currentTitle }, currentHash = model.documentHash,
            currentAvailable = model.currentDocumentAvailable, currentRecentVisible = model.currentRecentVisible,
            currentPage = model.continueReadingPage,
            currentPageCount = info?.pageCount?.takeIf { it > 0 && model.currentDocumentAvailable },
            currentPageIsSlide = model.authoredSlides,
            currentLocationLabel = worksheetLocation,
            previews = model.recentPreviews, entries = libraryRows,
            refresh = loadStates?.refresh ?: empty, append = loadStates?.append ?: empty, prepend = loadStates?.prepend ?: empty,
            libraryPreviews = model.libraryPreviews, libraryScanning = model.libraryScanning,
            libraryScanError = model.libraryScanError, libraryAccessGranted = access?.granted == true,
            libraryScanProgress = model.libraryScanProgress,
            folderRoots = model.folderRoots, folderRootsLoading = model.folderRootsLoading,
            folderRootsError = model.folderRootsError, selectedFolderRoot = model.selectedFolderRoot,
            folderPath = folderPath, folderNavigationLoading = model.folderNavigationLoading,
            folderNavigationError = model.folderNavigationError, folderAnchorKey = model.folderAnchorKey, folderChildren = childRows?.folders.orEmpty(),
            folderChildrenRefresh = childRows?.loadState(folderChildLoadStates?.refresh, LoadState.Loading) ?: empty,
            folderChildrenAppend = childRows?.loadState(folderChildLoadStates?.append, empty) ?: empty,
            folderChildrenPrepend = childRows?.loadState(folderChildLoadStates?.prepend, empty) ?: empty,
            folderEntries = folderRows?.documents.orEmpty(), folderPreviews = model.folderPreviews,
            folderRefresh = folderRows?.loadState(folderLoadStates?.refresh, LoadState.Loading) ?: LoadState.Loading,
            folderAppend = folderRows?.loadState(folderLoadStates?.append, empty) ?: empty,
            folderPrepend = folderRows?.loadState(folderLoadStates?.prepend, empty) ?: empty, folderQuery = model.folderQuery, folderEditingQuery = model.folderEditingQuery, folderSort = model.folderSort,
            hiddenTypes = model.libraryHiddenTypes, librarySort = model.librarySort,
            libraryTypesEnabled = model.librarySettingsLoaded.value, colors = colors,
        ))
    }

    internal fun captureSettingsFocusReturn(): (() -> Unit)? =
        if (disposed) null else home.captureSettingsFocusReturn()

    override fun saveState(out: Bundle) { out.putBundle("home", home.saveHomeState()) }
    override fun restoreState(saved: Bundle) { saved.getBundle("home")?.let(home::restoreHomeState) }
    override fun handleBack(): Boolean = home.handleBack()
    override fun dispose() {
        disposed = true
        model.setLibraryVisible(emptyList())
        model.setFolderVisible(emptyList())
        model.setRecentPreviewsVisible(emptyList(), emptyList())
        model.setLibraryScrolling(false)
        home.removeCallbacks(refresh)
        jobs.cancel()
        home.release()
    }

    private fun scheduleBind() {
        if (disposed || pending) return
        pending = true
        home.postOnAnimation(refresh)
    }
}
