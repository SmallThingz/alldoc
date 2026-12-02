package app.smallthingz.alldoc.ui

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.SystemClock
import android.provider.DocumentsContract
import android.util.Log
import app.smallthingz.alldoc.BuildConfig
import app.smallthingz.alldoc.core.NativeFuzzy
import app.smallthingz.alldoc.core.takeScalarSafe
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import app.smallthingz.alldoc.sources.LibraryInput
import app.smallthingz.alldoc.sources.LibraryIndex
import app.smallthingz.alldoc.sources.LibraryAccess
import app.smallthingz.alldoc.sources.LibraryScanProgress
import app.smallthingz.alldoc.sources.PreparedDocument
import app.smallthingz.alldoc.state.LibraryCatalog
import app.smallthingz.alldoc.state.cancellableCatalogRead
import app.smallthingz.alldoc.state.LibraryDocument
import app.smallthingz.alldoc.state.LibraryFile
import app.smallthingz.alldoc.state.LibraryPage
import app.smallthingz.alldoc.state.LibraryCategory
import app.smallthingz.alldoc.state.LibraryQuery
import app.smallthingz.alldoc.state.LibrarySort
import app.smallthingz.alldoc.state.LibraryRoot
import app.smallthingz.alldoc.state.LibraryFolderKey
import app.smallthingz.alldoc.state.LibraryFolderPath
import app.smallthingz.alldoc.state.StoredDocument
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import app.smallthingz.alldoc.engine.DiagramFontPlan
import app.smallthingz.alldoc.fonts.DocumentFontSnapshot
import kotlinx.coroutines.sync.withLock
import kotlin.properties.Delegates

/** A foreground, finite catalog scan, independent of reading history. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class ReaderLibrary(private val application: Application, parent: CoroutineScope,
    private val onChange: () -> Unit = {},
    previewCache: LibraryPreviews? = null,
    acquireDiagramFonts: ((DocumentFontSnapshot, CancellationSignal) -> DiagramFontPlan)? = null,
    onDiagramEnvironmentNeeded: () -> Unit = {},
    private val onError: (String) -> Unit) {
    private val owner = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(parent.coroutineContext + owner)
    private val catalog = LibraryCatalog(application)
    private val observation = LibraryObservation.create()
    @Volatile private var pageSource: LibraryPageSource<*>? = null
    @Volatile private var folderPageSource: FolderDocumentPaging? = null
    private data class LibraryRequest(val query: LibraryQuery, val browseReturn: LibraryBrowseReturn? = null)
    private val filter = MutableStateFlow(LibraryRequest(LibraryQuery()))
    val requestedQuery: LibraryQuery get() = filter.value.query
    private data class FolderQuery(val query: LibraryQuery, val serial: Long) {
        val prefix = "folder-$serial:"
    }
    private val folderFilter = MutableStateFlow(FolderQuery(LibraryQuery(), 0))
    private val folderNavigation = LibraryFolderNavigation()
    private var folderNavigationJob: Job? = null
    private data class FolderChildren(val path: LibraryFolderPath, val initialKey: Int?, val serial: Long) {
        val prefix = "folder-children-$serial:"
    }
    private var folderChildSerial = 0L
    private data class FolderResolution(val path: LibraryFolderPath?, val offset: Int?, val anchor: LibraryFolderKey?)
    private val folderChildScope = MutableStateFlow<FolderChildren?>(null)
    private var folderViewportAnchor: Pair<LibraryFolderPath, LibraryFolderKey?>? = null
    private var folderRequestedAnchor: LibraryFolderKey? = null
    var folderAnchorKey by Delegates.observable<LibraryFolderKey?>(null) { _, old, new -> if (old != new) onChange() }
        private set
    @Volatile private var folderChildSource: LibraryFolderPaging? = null
    var sort by Delegates.observable(LibrarySort.MODIFIED_DESC) { _, old, new -> if (old != new) onChange() }
        private set
    private val settingsLoaded = MutableStateFlow(false)
    val settingsReady: StateFlow<Boolean> get() = settingsLoaded
    private var queryGeneration = 0L
    private var settingsRevision = 0L
    @Volatile private var persistedHiddenTypes = emptySet<LibraryCategory>()
    var hiddenTypes by Delegates.observable<Set<LibraryCategory>>(emptySet()) { _, old, new -> if (old != new) onChange() }
        private set
    val pages = combine(filter, settingsLoaded) { request, ready -> request.takeIf { ready } }.filterNotNull().flatMapLatest { request ->
        val serial = ++queryGeneration
        val query = request.query
        Pager(PagingConfig(pageSize = 48, initialLoadSize = request.browseReturn?.target?.loadSize ?: LIBRARY_INITIAL_LOAD_SIZE,
            prefetchDistance = 8, maxSize = LIBRARY_WINDOW_SIZE, enablePlaceholders = false), initialKey = request.browseReturn?.target?.initialKey) {
            LibraryPageSource<LibraryEntry>(read = { offset, limit, check ->
                val target = observation?.readTarget()
                catalog.readPage(offset, limit, query, check).also { page ->
                    if (target != null) observation?.read(catalog, target, serial, query, offset, page, check)
                }
            }, project = { rows, offset -> rows.mapIndexed { index, document ->
                val browse = if (query.text.isEmpty()) LibraryBrowseRow(offset + index, query, request.browseReturn) else null
                LibraryEntry.Document(document, "$serial:document:${document.id}", browse)
            } }, browseReturn = request.browseReturn,
                emptyRefreshItem = { LibraryEntry.EmptyResult(query, "$serial:empty") }).also { pageSource = it }
        }.flow
    }.cachedIn(scope)
    // A separate window preserves Library's query, pages and scroll anchor while browsing a root.
    val folderPages = combine(folderFilter, settingsLoaded) { request, ready -> request.takeIf { ready } }
        .filterNotNull().flatMapLatest { request ->
            val query = request.query
            if (query.rootUri == null) flowOf(PagingData.empty<LibraryEntry>()) else {
                Pager(PagingConfig(pageSize = 48, initialLoadSize = 48, prefetchDistance = 8,
                    maxSize = 144, enablePlaceholders = false)) {
                    FolderDocumentPaging(request.prefix, query) { offset, limit, check ->
                        catalog.readPage(offset, limit, query, check)
                    }.also { folderPageSource = it }
                }.flow
            }
        }.cachedIn(scope)
    val folderChildPages = folderChildScope.flatMapLatest { children ->
        if (children == null) flowOf(PagingData.empty<FolderChildEntry>()) else {
            val path = children.path
            Pager(PagingConfig(pageSize = 48, initialLoadSize = 48, prefetchDistance = 8,
                maxSize = 144, enablePlaceholders = false), initialKey = children.initialKey) {
                LibraryFolderPaging(path, children.prefix) { offset, limit, _ ->
                    cancellableCatalogRead { signal ->
                        catalog.folderChildren(path.snapshot.rootUri, path.segments.last().uri, offset, limit, signal)
                    }
                }.also { folderChildSource = it }
            }.flow
        }
    }.cachedIn(scope)
    val selectedFolderRoot: String? get() = folderNavigation.root
    val folderPath: LibraryFolderPath? get() = folderNavigation.path
    val folderNavigationLoading: Boolean get() = folderNavigation.loading
    val folderNavigationError: String? get() = folderNavigation.error
    val folderPagePrefix: String get() = folderFilter.value.prefix
    val folderChildPagePrefix: String? get() = folderChildScope.value?.prefix
    val folderQuery: String get() = folderFilter.value.query.text
    // Editing text is separate from the normalized result/navigation query.
    var folderEditingQuery: String = ""
        private set
    val folderSort: LibrarySort get() = folderFilter.value.query.sort
    var folderRoots by Delegates.observable<List<LibraryRoot>>(emptyList()) { _, old, new -> if (old != new) onChange() }
        private set
    var folderRootsLoading by Delegates.observable(false) { _, old, new -> if (old != new) onChange() }
        private set
    var folderRootsError by Delegates.observable<String?>(null) { _, old, new -> if (old != new) onChange() }
        private set
    private var rootsJob: Job? = null
    private var rootsGeneration = 0L
    var previews by Delegates.observable<Map<Long, LibraryCover>>(emptyMap()) { _, old, new -> if (old != new) onChange() }
        private set
    var folderPreviews by Delegates.observable<Map<Long, LibraryCover>>(emptyMap()) { _, old, new -> if (old != new) onChange() }
        private set
    var scanning by Delegates.observable(false) { _, old, new -> if (old != new) onChange() }
        private set
    var scanError by Delegates.observable<String?>(null) { _, old, new -> if (old != new) onChange() }
        private set
    var scanProgress by Delegates.observable<LibraryScanProgress?>(null) { _, old, new ->
        if (!sameNativeHomeScanStatus(old, new)) onChange()
    }
        private set
    private var active = false
    private var foreground = true
    private var requestedScrolling = false
    private var dirty = true
    @Volatile private var closed = false
    private var scan: Job? = null
    private var scanUpdates: LibraryScanUpdates? = null
    private var progressUpdates: LibraryScanProgressUpdates? = null
    private var signal: CancellationSignal? = null
    private var scanGeneration = 0L
    private var visible = emptyMap<Long, LibraryDocument>()
    private var libraryVisible = emptyMap<Long, LibraryDocument>()
    private var folderVisible = emptyMap<Long, LibraryDocument>()
    private var appearance = ThemeSettings(ReadingMode.ORIGINAL)
    private val covers = previewCache ?: LibraryPreviews(application,
        acquireDiagramFonts = acquireDiagramFonts, onDiagramEnvironmentNeeded = onDiagramEnvironmentNeeded,
        onSourceChanged = { document -> updateCatalog { catalog.invalidate(document) } },
        onSourceMissing = { document -> updateCatalog { catalog.removeLocation(document) } }) { document, image, generation ->
        scope.launch {
            try {
                if (!canPublish(document, generation)) return@launch
                val previous = visible[document.id] ?: return@launch
                val hash = requireNotNull(document.hash)
                val canonical = withContext(Dispatchers.IO) {
                    // An unchanged cover needs the same location check as resolve, but no write transaction.
                    val unchanged = if (previous.hash == hash && previous.mimeType == document.mimeType) {
                        catalog.location(document.uri)?.takeIf { current ->
                            current.id == document.id && current.revision == document.revision &&
                                current.hash == hash && current.mimeType == document.mimeType
                        }
                    } else null
                    unchanged ?: catalog.resolve(document, hash)
                } ?: return@launch
                if (previous.hash != canonical.hash || canonical.id != document.id ||
                    canonical.revision != document.revision) invalidatePages()
                if (!canPublish(document, generation)) return@launch
                if (canonical.id == document.id && canonical.revision == document.revision) {
                    fun coverFor(target: LibraryDocument?): LibraryCover? = target?.takeIf {
                        it.mimeType == canonical.mimeType &&
                            (if (it.hash == null) it.revision == document.revision else it.hash == canonical.hash)
                    }?.let { LibraryCover(it.revision, canonical.hash, canonical.mimeType, image) }
                    coverFor(libraryVisible[document.id])?.let { previews = previews + (document.id to it) }
                    coverFor(folderVisible[document.id])?.let { folderPreviews = folderPreviews + (document.id to it) }
                }
            } catch (_: Exception) { /* Covers must never prevent reading. */ }
        } // The shared preview cache and visible cards may both retain this immutable bitmap.
    }

    init {
        val revision = settingsRevision
        scope.launch {
            try {
                val saved = ReaderModel.orderedStateRead { LibraryCatalog(application).use { it.hiddenTypes().also { value -> persistedHiddenTypes = value } } }
                if (revision == settingsRevision) {
                    hiddenTypes = saved
                    filter.value = LibraryRequest(filter.value.query.copy(excluded = saved))
                    setFolderQuery(folderFilter.value.query.copy(excluded = saved))
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { onError("Library settings couldn’t be loaded.") }
            finally { settingsLoaded.value = true }
        }
    }

    fun setFilter(text: String, category: LibraryCategory?, browseReturn: LibraryBrowseReturn? = null) {
        val current = filter.value.query
        val next = current.copy(text = text.takeScalarSafe(LIBRARY_QUERY_LIMIT).trim(), category = category)
        if (current != next) filter.value = LibraryRequest(next, browseReturn.takeIf {
            current.text.isNotEmpty() && next.text.isEmpty() && current.category == next.category
        })
    }

    fun setFolderFilter(text: String, category: LibraryCategory?) {
        folderEditingQuery = text.takeScalarSafe(LIBRARY_QUERY_LIMIT)
        setFolderQuery(folderFilter.value.query.copy(text = folderEditingQuery.trim(), category = category))
        onChange()
    }

    fun setFolderSort(value: LibrarySort) {
        if (closed || folderSort == value) return
        setFolderQuery(folderFilter.value.query.copy(sort = value))
        onChange()
    }

    fun selectFolder(root: String?) {
        if (closed || root == selectedFolderRoot && !folderNavigationLoading) return
        if (root != null && folderRoots.none { it.uri == root }) {
            folderRootsError = "That location is no longer available."
            refreshFolders()
            return
        }
        loadFolder(root, null, retainPath = false)
    }

    fun enterFolder(path: LibraryFolderPath, key: LibraryFolderKey) {
        if (closed) return
        val visited = folderNavigation.enter(path, key) ?: return
        loadFolder(path.snapshot.rootUri, visited, retainPath = true)
    }

    fun navigateFolder(path: LibraryFolderPath, ancestor: Int, anchor: LibraryFolderKey?) {
        if (closed) return
        val visited = folderNavigation.navigate(path, ancestor) ?: return
        if (anchor != null && (anchor.rootUri != path.snapshot.rootUri || anchor.parentUri != visited.last())) return
        loadFolder(path.snapshot.rootUri, visited, retainPath = true, anchor = anchor)
    }

    fun rememberFolderAnchor(path: LibraryFolderPath, anchor: LibraryFolderKey?) {
        if (closed || folderNavigationLoading || folderNavigationError != null || !folderNavigation.accepts(path)) return
        if (anchor != null && (anchor.rootUri != path.snapshot.rootUri || anchor.parentUri != path.segments.last().uri)) return
        folderViewportAnchor = path to anchor
    }

    fun retryFolderNavigation() {
        if (!closed) selectedFolderRoot?.let { loadFolder(it, folderNavigation.requestedVisited, retainPath = true, anchor = folderRequestedAnchor) }
    }

    private fun setFolderQuery(value: LibraryQuery, force: Boolean = false) {
        if (!force && value == folderFilter.value.query) return
        folderFilter.value = FolderQuery(value, folderFilter.value.serial + 1)
    }

    private fun loadFolder(root: String?, visited: List<String>?, retainPath: Boolean, anchor: LibraryFolderKey? = null) {
        val retainedAnchor = folderViewportAnchor?.takeIf { it.first == folderPath && visited == it.first.segments.map { segment -> segment.uri } }?.second
        val requestedAnchor = anchor ?: retainedAnchor
        val request = folderNavigation.begin(root, visited, retainPath)
        folderRequestedAnchor = requestedAnchor
        folderNavigationJob?.cancel()
        // Mask while pending, but retain the bounded pagers: Back to this same scope can reuse a
        // deep document window without guessing its relative index or querying document payloads.
        setFolderVisible(emptyList())
        if (root == null) {
            setFolderQuery(folderFilter.value.query.copy(rootUri = null, folderUri = null), force = true)
            folderChildScope.value = null
            folderViewportAnchor = null
            folderAnchorKey = null
        }
        onChange()
        if (root == null) return
        folderNavigationJob = scope.launch {
            try {
                val resolved = withContext(Dispatchers.IO) {
                    cancellableCatalogRead { signal ->
                        val snapshot = catalog.folderSnapshot(root, signal)
                        val path = if (snapshot == null) null else {
                            val current = visited?.let { catalog.folderPath(root, it, signal) }
                            current ?: catalog.folderPath(root, listOf(snapshot.rootFolderUri), signal)
                                ?: throw ConcurrentModificationException("The indexed location changed.")
                        }
                        val target = requestedAnchor?.takeIf { path != null && it.rootUri == root && it.parentUri == path.segments.last().uri }
                        val offset = if (path != null && target != null) catalog.folderChildOffset(path, target, signal) else null
                        FolderResolution(path, offset, target.takeIf { offset != null })
                    }
                }
                if (!closed && folderNavigation.current(request)) {
                    val path = resolved.path
                    setFolderQuery(folderFilter.value.query.copy(rootUri = root, folderUri = path?.segments?.last()?.uri))
                    if (folderChildScope.value?.path != path) folderChildScope.value = path?.let {
                        FolderChildren(it, resolved.offset, ++folderChildSerial)
                    }
                    folderAnchorKey = resolved.anchor
                    folderViewportAnchor = path?.let { it to resolved.anchor }
                    folderNavigation.finish(request, path)
                    onChange()
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (!closed && folderNavigation.finish(request, null, "That indexed folder couldn’t be loaded.")) onChange()
            }
        }
    }

    /** Metadata and permission checks only; provider enumeration belongs to the existing scan. */
    fun refreshFolders() {
        if (closed) return
        val generation = ++rootsGeneration
        rootsJob?.cancel()
        folderRootsLoading = true
        folderRootsError = null
        rootsJob = scope.launch {
            try {
                val (accessible, admitted) = withContext(Dispatchers.IO) {
                    val configured = catalog.roots().toSet()
                    val granted = application.contentResolver.persistedUriPermissions
                        .filter { it.isReadPermission && DocumentsContract.isTreeUri(it.uri) && it.uri.toString() in configured }
                        .map { it.uri.toString() }
                    val roots = (LibraryAccess.roots(application).map { Uri.fromFile(it).toString() } + granted).distinct().sorted()
                    val indexed = catalog.rootSummaries().associateBy { it.uri }
                    roots to roots.mapNotNull { indexed[it]?.takeIf { root -> root.documents > 0 } }
                }
                if (!closed && generation == rootsGeneration) {
                    folderRoots = admitted
                    if (selectedFolderRoot != null && admitted.none { it.uri == selectedFolderRoot }) {
                        val accessLost = selectedFolderRoot !in accessible
                        loadFolder(null, null, retainPath = false)
                        if (accessLost) folderRootsError = "The selected location is no longer available."
                    } else if (selectedFolderRoot != null && !folderNavigationLoading && folderNavigationError == null) {
                        val currentRoot = admitted.firstOrNull { it.uri == selectedFolderRoot }
                        if (currentRoot?.hierarchy != folderPath?.snapshot) {
                            loadFolder(selectedFolderRoot, folderPath?.segments?.map { it.uri }, retainPath = true)
                        }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (!closed && generation == rootsGeneration) folderRootsError = "Locations couldn’t be loaded."
            } finally {
                if (!closed && generation == rootsGeneration) folderRootsLoading = false
            }
        }
    }

    fun updateSort(value: LibrarySort) {
        if (closed || sort == value) return
        sort = value
        filter.value = LibraryRequest(filter.value.query.copy(sort = value))
    }

    fun updateHiddenTypes(value: Set<LibraryCategory>) {
        if (closed || settingsLoaded.value && hiddenTypes == value) return
        val revision = ++settingsRevision
        val requested = value.toSet()
        hiddenTypes = requested
        filter.value = LibraryRequest(filter.value.query.copy(excluded = requested))
        setFolderQuery(folderFilter.value.query.copy(excluded = requested))
        // Accepted settings survive model teardown and coalesce with newer selections.
        ReaderModel.enqueueStateWrite("library-hidden-types") {
            var restored = persistedHiddenTypes
            val saved = try {
                LibraryCatalog(application).use { store ->
                    restored = store.hiddenTypes()
                    persistedHiddenTypes = restored
                    store.setHiddenTypes(requested)
                    persistedHiddenTypes = requested
                }
                true
            } catch (failure: Exception) {
                Log.e("AllDoc", "Could not save library settings", failure)
                restored = persistedHiddenTypes
                false
            }
            scope.launch {
                if (closed || revision != settingsRevision) return@launch
                if (!saved) {
                    hiddenTypes = restored
                    filter.value = LibraryRequest(filter.value.query.copy(excluded = restored))
                    setFolderQuery(folderFilter.value.query.copy(excluded = restored))
                    onError("Library settings couldn’t be saved.")
                }
            }
        }
    }

    private fun updateCatalog(action: () -> Boolean) {
        scope.launch {
            try { if (withContext(Dispatchers.IO) { action() }) invalidatePages() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Optional cover failure; opening still validates the source. */ }
        }
    }

    private fun canPublish(document: LibraryDocument, generation: Long): Boolean = !closed && active && foreground &&
        visible[document.id]?.revision == document.revision && covers.isCurrent(document.id, document.revision, generation)

    fun setVisible(documents: List<LibraryDocument>) {
        val next = documents.associateBy { it.id }
        // An outgoing pager page still draws its covers after its demand window becomes empty.
        // Keep that one published window; workers still receive the empty request below.
        if (foreground && next.isNotEmpty()) previews = cachedPreviews(next, previews)
        libraryVisible = next
        updateVisibleDemand()
    }

    fun setFolderVisible(documents: List<LibraryDocument>) {
        val next = documents.associateBy { it.id }
        if (foreground && next.isNotEmpty()) folderPreviews = cachedPreviews(next, folderPreviews)
        folderVisible = next
        updateVisibleDemand()
    }

    private fun updateVisibleDemand() {
        visible = when {
            folderVisible.isEmpty() -> libraryVisible
            libraryVisible.isEmpty() -> folderVisible
            else -> buildMap {
                putAll(libraryVisible)
                for ((id, document) in folderVisible) putIfAbsent(id, document)
            }
        }
        publishPreviewDemand()
    }

    private fun publishPreviewDemand() {
        if (active && foreground) {
            // Movement can arrive before activation. Install its gate before admitting any rows.
            if (requestedScrolling) covers.setScrolling(true)
            covers.setVisible(visible.values, true)
            // On settlement, replace the old window before a queued worker may resume.
            if (!requestedScrolling) covers.setScrolling(false)
        } else {
            // Retire the old demand before releasing its gate; keep the caller's request for return.
            covers.setVisible(emptyList(), false)
            covers.setScrolling(false)
        }
    }

    fun setAppearance(value: ThemeSettings) {
        if (appearance == value) return
        appearance = value
        covers.setAppearance(value)
        previews = if (foreground) cachedPreviews(libraryVisible) else emptyMap()
        folderPreviews = if (foreground) cachedPreviews(folderVisible) else emptyMap()
    }

    fun setFontGeneration(value: String?) = setFontEnvironment(value, null)

    fun setFontEnvironment(value: String?, diagramFonts: DiagramFontPlan?) {
        if (!covers.setFontEnvironment(value, diagramFonts)) return
        previews = if (foreground) cachedPreviews(libraryVisible) else emptyMap()
        folderPreviews = if (foreground) cachedPreviews(folderVisible) else emptyMap()
    }

    fun fontEnvironmentPreparationFailed(value: String?) = covers.fontEnvironmentPreparationFailed(value)

    fun setActive(value: Boolean) {
        if (active == value) return
        active = value
        if (value) refreshFolders()
        updateWork()
    }

    fun setForeground(value: Boolean) {
        if (foreground == value) return
        foreground = value
        if (value && active) refreshFolders()
        // A stopped Activity needs no published thumbnail window. Republish warm covers before
        // restarting recovery so returning to Library does not unnecessarily flash placeholders.
        previews = if (value) cachedPreviews(libraryVisible) else emptyMap()
        folderPreviews = if (value) cachedPreviews(folderVisible) else emptyMap()
        updateWork()
    }

    private fun cachedPreviews(documents: Map<Long, LibraryDocument>, retained: Map<Long, LibraryCover> = emptyMap()) = buildMap {
        for ((id, document) in documents) {
            val cover = retained[id]?.takeIf { it.matches(document) && !it.bitmap.isRecycled }
            val next = cover ?: covers.cached(document)?.let { LibraryCover(document.revision, document.hash, document.mimeType, it) }
            if (next != null) put(id, next)
        }
    }

    private fun updateWork() {
        publishPreviewDemand()
        if (active && foreground) { if (dirty && scan?.isActive != true) startScan() }
        else stopScan()
    }

    fun refresh() {
        refreshFolders()
        dirty = true
        if (active && foreground) startScan()
    }

    fun setScrolling(value: Boolean) {
        if (requestedScrolling == value) return
        requestedScrolling = value
        // A motion-only change keeps the already installed, ordered viewport.
        covers.setScrolling(active && foreground && value)
    }

    fun addFolder(uri: Uri) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    application.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    catalog.addRoot(uri.toString())
                }
                refresh()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { onError("Couldn’t access that folder.") }
        }
    }

    private fun stopScan() {
        progressUpdates?.finish()?.let { if (!closed) scanProgress = it }
        progressUpdates = null
        scanGeneration++
        signal?.cancel()
        scanUpdates?.finish()
        scanUpdates = null
        scan?.cancel()
        signal = null
        scanning = false
    }

    private fun startScan() {
        stopScan()
        val generation = scanGeneration
        val cancellation = CancellationSignal().also { signal = it }
        scanProgress = LibraryScanProgress()
        scanError = null
        scanning = true
        val updates = LibraryScanUpdates(scope) { if (!closed) invalidatePages() }
        scanUpdates = updates
        fun current() = !closed && generation == scanGeneration && signal === cancellation && !cancellation.isCanceled
        val progress = LibraryScanProgressUpdates(scope, ::current) { scanProgress = it }
        progressUpdates = progress
        scan = scope.launch {
            try {
                val result = scanGate.withLock { withContext(Dispatchers.IO) {
                    LibraryIndex(application, catalog).scan(cancellation, updates::changed, progress::changed)
                } }
                if (current()) {
                    dirty = false
                    scanProgress = result
                    scanError = if (result.complete) null else "Some folders couldn’t be scanned."
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (current()) {
                    dirty = false
                    scanError = "Library scan couldn’t finish."
                }
            } finally {
                val lastProgress = progress.finish()
                if (progressUpdates === progress) progressUpdates = null
                updates.finish()
                if (scanUpdates === updates) scanUpdates = null
                if (current()) {
                    lastProgress?.let { scanProgress = it }
                    scanning = false; signal = null
                    refreshFolders()
                }
            }
        }
    }

    fun beginObservation(owner: Long) { observation?.begin(owner) }

    /** Worker-only catalog mutations; incoming snapshots have already been hashed by DocumentSources. */
    fun record(prepared: PreparedDocument, owner: Long? = null, checkCancelled: () -> Unit = {}) {
        if (closed) return
        val target = observation?.startRecord(owner, prepared)
        var eligible = 0; var discoveredCount = 0; var resolvedCount = 0
        try {
            val locations = listOfNotNull(prepared.sourceUri, prepared.importUri.takeIf { prepared.importVerified }).distinct()
            eligible = locations.size
            for (uri in locations) {
                val location = uri.toString()
                val discovered = catalog.discoverOpened(LibraryFile(location, prepared.displayName, prepared.session.info.mimeType,
                    prepared.sizeBytes, 0), prepared.hash) ?: continue
                discoveredCount++
                if (catalog.resolve(discovered, prepared.hash) != null) resolvedCount++
            }
            invalidatePages()
        } catch (failure: Throwable) {
            observation?.recordResult(target, eligible, discoveredCount, resolvedCount,
                if (failure is CancellationException || failure is OperationCanceledException) "CANCELLED" else "FAILED")
            throw failure
        }
        observation?.recordResult(target, eligible, discoveredCount, resolvedCount, when {
            eligible == 0 -> "NO_ELIGIBLE"
            discoveredCount == 0 -> "REJECTED"
            resolvedCount == eligible -> "RESOLVED"
            else -> "PARTIAL"
        })
        observation?.canonical(catalog, target, checkCancelled)
    }

    fun seed(recent: List<StoredDocument>) {
        if (closed) return
        for (saved in recent) for (uri in listOfNotNull(saved.metadata.sourceUri)) {
            val previous = catalog.location(uri)
            if (LibraryInput.isMissingPrivateFile(application, Uri.parse(uri))) {
                if (previous != null) catalog.removeLocation(previous)
            } else if (previous == null) catalog.discover(LibraryFile(uri, saved.title,
                saved.metadata.mimeType, saved.metadata.sizeBytes, 0))
        }
        invalidatePages()
    }

    fun invalidate(document: LibraryDocument) {
        if (catalog.invalidate(document)) invalidatePages()
    }

    fun removeLocation(uri: String, hash: String) {
        check(!closed) { "Library cleanup is deferred until the next open." }
        if (catalog.removeLocation(uri, hash)) invalidatePages()
    }

    private fun invalidatePages() { pageSource?.invalidate(); folderPageSource?.invalidate(); folderChildSource?.invalidate() }

    private companion object { val scanGate = Mutex() }

    fun close() {
        closed = true
        observation?.close()
        stopScan()
        covers.close()
        previews = emptyMap()
        folderPreviews = emptyMap()
        owner.cancel()
        CoroutineScope(Dispatchers.IO).launch { owner.join(); runCatching { catalog.close() } }
    }
}

/** Coalesce UI-only progress; unlike committed catalog changes, retired scans never publish. */
internal class LibraryScanProgressUpdates(private val scope: CoroutineScope,
    private val current: () -> Boolean, private val publish: (LibraryScanProgress) -> Unit) {
    private var latest: LibraryScanProgress? = null
    private var pending: Job? = null
    private var stopped = false

    @Synchronized fun changed(value: LibraryScanProgress) {
        if (stopped) return
        latest = value
        if (pending == null) pending = scope.launch(start = CoroutineStart.LAZY) {
            delay(250)
            val value = synchronized(this@LibraryScanProgressUpdates) {
                if (stopped || pending !== coroutineContext[Job]) return@synchronized null
                pending = null
                latest
            }
            if (value != null && current()) publish(value)
        }.also { it.start() }
    }

    /** Caller applies this snapshot only while it still owns the exact generation and signal. */
    @Synchronized fun finish(): LibraryScanProgress? {
        stopped = true
        pending?.cancel(); pending = null
        return latest
    }
}


/** Coalesce committed catalog changes, with one trailing refresh and no idle work. */
internal class LibraryScanUpdates(private val scope: CoroutineScope,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime, private val invalidate: () -> Unit) {
    private var lastUpdate = -250L
    private var pending: Job? = null
    private var stopped = false

    @Synchronized fun changed() {
        // A provider may finish a committed batch after cancellation; its rows still need publishing.
        if (stopped) { invalidate(); return }
        val now = elapsed()
        val remaining = 250 - (now - lastUpdate)
        if (remaining <= 0) {
            pending?.cancel(); pending = null
            lastUpdate = now
            invalidate()
        } else if (pending == null) {
            pending = scope.launch(start = CoroutineStart.LAZY) {
                delay(remaining)
                synchronized(this@LibraryScanUpdates) {
                    if (pending !== coroutineContext[Job]) return@synchronized
                    pending = null
                    lastUpdate = elapsed()
                    invalidate()
                }
            }.also { it.start() }
        }
    }

    @Synchronized fun finish() {
        stopped = true
        pending?.let { it.cancel(); pending = null; invalidate() }
    }
}

/** Default-off scalar QA only. One target; no URI, name, hash or content is emitted or persisted. */
private class LibraryObservation private constructor() {
    class Target(val owner: Long, val hash: String, val alias: String,
        val sourceEligible: Boolean, val importPresent: Boolean, val importVerified: Boolean) {
        var query = -1L
        var reads = 0
    }
    private var owner: Long? = null
    private var target: Target? = null
    private var events = 0

    @Synchronized fun begin(value: Long) { owner = value; target = null; events = 0 }
    @Synchronized fun close() { owner = null; target = null }
    @Synchronized fun startRecord(value: Long?, prepared: PreparedDocument): Target? {
        if (value == null || value != owner) return null
        return try {
            Target(value, prepared.hash, prepared.displayName, prepared.sourceUri != null,
                prepared.importUri != null, prepared.importVerified).also { target = it }
        } catch (_: OutOfMemoryError) { null }
    }
    @Synchronized private fun current(value: Target): Boolean = target === value && owner == value.owner
    @Synchronized fun readTarget(): Target? = target?.takeIf { events <= MAX_EVENTS && current(it) }

    fun recordResult(value: Target?, eligible: Int, discovered: Int, resolved: Int, status: String) {
        if (value == null) return
        emit(value) { "phase=RECORD status=$status sourceEligible=${value.sourceEligible} " +
            "importPresent=${value.importPresent} importVerified=${value.importVerified} " +
            "eligible=$eligible discovered=$discovered resolved=$resolved" }
    }

    fun canonical(catalog: LibraryCatalog, value: Target?, check: () -> Unit) {
        if (value == null || !current(value)) return
        val fields = sample(catalog, value, null, check)
        emit(value) { "phase=CANONICAL $fields" }
    }

    fun read(catalog: LibraryCatalog, captured: Target?, serial: Long, query: LibraryQuery, offset: Int,
        page: LibraryPage, check: () -> Unit) {
        val value = captured ?: return
        val next = synchronized(this) {
            if (!current(value) || events > MAX_EVENTS || serial < value.query) return
            if (serial != value.query) { value.query = serial; value.reads = 0 }
            if (value.reads >= MAX_READS) return
            ++value.reads
        }
        val ordinal = next
        if (!current(value)) return
        if (ordinal == 1) {
            val fields = sample(catalog, value, query, check)
            emit(value) { "phase=QUERY query=$serial $fields" }
        }
        check()
        // This is before Paging's generation acceptance/empty-tail retry, never UI delivery.
        emit(value) { "phase=READ query=$serial ledger=${page.generation} offset=$offset count=${page.rows.size} " +
            "readContainsTarget=${page.rows.any { it.hash == value.hash }}" }
    }

    private fun sample(catalog: LibraryCatalog, value: Target, query: LibraryQuery?, check: () -> Unit): String {
        if (!current(value)) return "probe=RETIRED"
        return try {
            check()
            val canonical = catalog.find(value.hash)
            check()
            if (!current(value)) return "probe=RETIRED"
            val common = if (canonical == null) "probe=KNOWN canonicalPresent=false" else
                "probe=KNOWN canonicalPresent=true sameCanonicalName=${canonical.title == value.alias}"
            if (query == null) common else {
                val text = query.text.trim()
                val matches = if (text.isEmpty()) booleanArrayOf(true, true) else
                    NativeFuzzy.matches(text, listOf(value.alias, canonical?.title.orEmpty()), check)
                val admitted = canonical != null && canonical.category in LibraryCategory.available &&
                    (query.category == null || canonical.category == query.category) && canonical.category !in query.excluded
                "$common queryBlank=${text.isEmpty()} aliasMatches=${matches[0]} " +
                    "canonicalMatches=${canonical != null && matches[1]} categoryAdmitted=$admitted"
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (cancelled: OperationCanceledException) { throw cancelled }
        catch (_: Exception) { "probe=UNKNOWN" }
        catch (_: OutOfMemoryError) { "probe=UNKNOWN" }
    }

    @Synchronized private fun emit(value: Target, fields: () -> String) {
        if (!current(value) || events > MAX_EVENTS) return
        val ordinal = events++
        try {
            Log.i("AllDocLibraryObserve", if (ordinal == MAX_EVENTS) "owner=${value.owner} phase=LIMIT_REACHED count=$MAX_EVENTS"
                else "owner=${value.owner} ${fields()}")
        } catch (_: Exception) { } catch (_: OutOfMemoryError) { }
    }

    companion object {
        private const val MAX_EVENTS = 32
        private const val MAX_READS = 3
        fun create(): LibraryObservation? = if (BuildConfig.LIBRARY_OBSERVATION) {
            try { LibraryObservation() } catch (_: OutOfMemoryError) { null }
        } else null
    }
}
