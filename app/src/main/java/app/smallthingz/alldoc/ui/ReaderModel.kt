package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.effectivePdfPaperRoughness

import android.app.Application
import android.graphics.Bitmap
import java.lang.ref.WeakReference
import android.graphics.RectF
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.CancellationSignal
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.core.renderedFenceEngine
import app.smallthingz.alldoc.core.DocumentProbe
import app.smallthingz.alldoc.core.takeScalarSafe
import app.smallthingz.alldoc.engine.DocumentNotes
import app.smallthingz.alldoc.engine.DocumentOutlineEntry
import app.smallthingz.alldoc.engine.themed
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.rasterRegionsFor
import app.smallthingz.alldoc.engine.SheetFrame
import app.smallthingz.alldoc.engine.SheetRaster
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.engine.WorkbookInfo
import app.smallthingz.alldoc.state.FixedPageFormat
import app.smallthingz.alldoc.state.SheetPosition
import kotlinx.coroutines.CompletableDeferred
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.engine.WorksheetRequestTiming
import app.smallthingz.alldoc.engine.PageBaseObservation
import app.smallthingz.alldoc.engine.PageBaseObservation.Kind as BaseKind
import app.smallthingz.alldoc.engine.PageBaseObservation.Reason as BaseReason
import app.smallthingz.alldoc.engine.observePageBase
import app.smallthingz.alldoc.engine.WorksheetRequestTiming.Stage as WorksheetStage
import app.smallthingz.alldoc.engine.WorksheetRequestTiming.Outcome as WorksheetOutcome
import app.smallthingz.alldoc.engine.ReaderTiming
import app.smallthingz.alldoc.engine.measureOpenStage
import app.smallthingz.alldoc.engine.AdaptiveSlideTextRenderer
import app.smallthingz.alldoc.engine.WordDisplayRenderer
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.render.RetainedSlideProcess
import app.smallthingz.alldoc.render.OfficeReaderFormat
import app.smallthingz.alldoc.render.WordReaderRetainedBase
import app.smallthingz.alldoc.engine.DocumentFontRefreshableSession
import app.smallthingz.alldoc.engine.DocumentFontReportingSession
import app.smallthingz.alldoc.engine.DocumentFontPageRenderingSession
import app.smallthingz.alldoc.engine.PreparedFontSession
import app.smallthingz.alldoc.fonts.DocumentFontSnapshot
import app.smallthingz.alldoc.fonts.DocumentFontUsage
import app.smallthingz.alldoc.fonts.DocumentFontStores
import app.smallthingz.alldoc.fonts.DocumentFontManager
import app.smallthingz.alldoc.fonts.DocumentFontCatalog
import app.smallthingz.alldoc.fonts.DocumentFontDocumentState
import app.smallthingz.alldoc.fonts.DocumentFontReportStatus
import app.smallthingz.alldoc.fonts.documentFontReport
import app.smallthingz.alldoc.engine.nativeSheetRaster
import app.smallthingz.alldoc.engine.nativeDiagramSession
import app.smallthingz.alldoc.engine.DiagramFontPlan
import app.smallthingz.alldoc.engine.NativeDiagramRenderSession
import app.smallthingz.alldoc.engine.SheetRenderAdmission
import app.smallthingz.alldoc.engine.SheetRenderSuperseded
import app.smallthingz.alldoc.engine.WorksheetPatchPixels
import app.smallthingz.alldoc.engine.SheetOriginalLifetime
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextSelection
import app.smallthingz.alldoc.engine.SheetCellRange
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.engine.retainRecentPageImages as retainCachedPages
import app.smallthingz.alldoc.ipc.DescriptorOutput
import app.smallthingz.alldoc.pdf.PdfPasswordException
import app.smallthingz.alldoc.pdf.PdfPasswordUnsupportedException
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppAppearanceStore
import app.smallthingz.alldoc.state.LibraryCategory
import app.smallthingz.alldoc.state.LibrarySort
import app.smallthingz.alldoc.state.LibraryDocument
import app.smallthingz.alldoc.sources.ExampleDocument
import app.smallthingz.alldoc.sources.ExampleDocuments
import app.smallthingz.alldoc.sources.DocumentSources
import app.smallthingz.alldoc.sources.UnsupportedDocumentNameException
import app.smallthingz.alldoc.sources.RecentDocuments
import app.smallthingz.alldoc.sources.PreparedDocument
import app.smallthingz.alldoc.sources.SavedFormat
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.DocumentMetadata
import app.smallthingz.alldoc.state.DocumentState
import app.smallthingz.alldoc.state.DocumentStore
import app.smallthingz.alldoc.state.RecentDismissal
import app.smallthingz.alldoc.state.RecentUndoRestoration
import app.smallthingz.alldoc.state.DocumentViewMode
import app.smallthingz.alldoc.state.StoredDocument
import app.smallthingz.alldoc.state.TextPosition
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.engine.PdfMarginProbe
import app.smallthingz.alldoc.engine.PdfReaderSource
import app.smallthingz.alldoc.engine.originalPdfRasterOwner
import app.smallthingz.alldoc.engine.pdfReaderDisplay
import app.smallthingz.alldoc.theme.RegionThemeContext
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/** The owner survives configuration changes; every worker holds a lease until it stops. */
class ReaderModel internal constructor(application: Application, private val suppliedStore: DocumentStore?,
    private val suppliedSources: DocumentSources?,
    private val pdfPaperGrainQualified: Boolean = app.smallthingz.alldoc.BuildConfig.PDF_PAPER_GRAIN_QUALIFIED
) : AndroidViewModel(application) {
    constructor(application: Application) : this(application, null, null)
    private val mutableChanges = MutableStateFlow(0L)
    val changes: StateFlow<Long> = mutableChanges.asStateFlow()
    private val mutableExternalOpen = MutableStateFlow<Intent?>(null)
    internal val pendingExternalOpen: StateFlow<Intent?> = mutableExternalOpen.asStateFlow()
    private var externalOpenRestored = false

    internal fun restoreExternalOpen(saved: Intent?) {
        if (externalOpenRestored) return
        externalOpenRestored = true
        mutableExternalOpen.value = saved?.let(::Intent)
    }

    internal fun queueExternalOpen(incoming: Intent) {
        externalOpenRestored = true
        mutableExternalOpen.value = Intent(incoming)
    }

    internal fun consumeExternalOpen(expected: Intent): Boolean {
        if (mutableExternalOpen.value !== expected) return false
        mutableExternalOpen.value = null
        return true
    }

    private fun notifyChange() { mutableChanges.value = mutableChanges.value + 1 }

    private fun <T> mutableStateOf(initial: T, referential: Boolean = false): ReadWriteProperty<Any?, T> =
        object : ReadWriteProperty<Any?, T> {
            private var value = initial
            override fun getValue(thisRef: Any?, property: KProperty<*>): T = value
            override fun setValue(thisRef: Any?, property: KProperty<*>, newValue: T) {
                if (if (referential) value === newValue else value == newValue) return
                value = newValue
                notifyChange()
            }
        }

    private fun mutableLongStateOf(initial: Long) = mutableStateOf(initial)
    var info by mutableStateOf<DocumentInfo?>(null)
        private set
    var source by mutableStateOf<Uri?>(null)
        private set
    var loading by mutableStateOf(false)
        private set
    var openingCancelled = false
        private set
    var pageLoading by mutableStateOf(false)
        private set
    var textLoading by mutableStateOf(false)
        private set
    private var shareCancellation: CancellationSignal? = null
    var sharing by mutableStateOf(false)
        private set
    var exporting by mutableStateOf(false)
        private set
    internal open class ErrorPresentation(val message: String, val diagnostic: String? = null,
        val retryOpening: Boolean = true)
    private class WorksheetMemoryFailure : ErrorPresentation("Not enough memory.")
    private var errorRevision = 0L
    internal var errorPresentation by mutableStateOf<ErrorPresentation?>(null)
        private set
    var error: String?
        get() = errorPresentation?.message
        private set(value) {
            val previous = errorPresentation
            if (previous !is WorksheetMemoryFailure && previous?.diagnostic == null &&
                previous?.message == value && previous?.retryOpening != false) return
            errorRevision++
            errorPresentation = value?.let { ErrorPresentation(it) }
        }
    internal class ExportResult(val documentId: Long, val destination: Uri, val mime: String)
    internal var exportResult by mutableStateOf<ExportResult?>(null)
        private set
    private var noticeValue by mutableStateOf<String?>(null)
    var notice: String?
        get() = noticeValue
        private set(value) {
            exportResult = null
            noticeValue = value
        }
    var bitmap by mutableStateOf<Bitmap?>(null)
        private set
    internal var pageImages by mutableStateOf<Map<Int, ReaderPageImage>>(emptyMap())
        private set
    internal var pageDetails by mutableStateOf<Map<Int, ReaderPageDetail>>(emptyMap())
        private set
    internal var slideGeometryRevisions by mutableStateOf<Map<Int, Long>>(emptyMap())
        private set
    internal fun slideGeometryRevision(index: Int) = slideGeometryRevisions[index] ?: 0L

    internal var pageText by mutableStateOf<Map<Int, PageText>>(emptyMap())
        private set
    // Revokes view-owned speech when text/session ownership changes, including an empty cache.
    internal var pageTextGeneration by mutableStateOf(0L)
        private set
    var pageAspects by mutableStateOf<Map<Int, Float>>(emptyMap())
        private set
    var pageFraction = 0f
        private set
    private var jumpRevision = -1L
    internal val authoredSlides get() = info?.let {
        !it.continuous && !it.reflowable && !it.supportsSheets &&
            (it.format.equals("PPTX", ignoreCase = true) && it.fidelity == "VISUAL_BEST_EFFORT" ||
                FixedPageFormat.fromLayout(it.format, it.mimeType, it.fidelity)?.isOpenDocumentPresentation == true)
    } == true
    internal val isPageJump get() = jumpRevision == pagePositionRevision
    var pagePositionRevision by mutableStateOf(0L)
        private set
    var horizontalPages by mutableStateOf(false)
        private set
    var text by mutableStateOf<String?>(null)
        private set
    internal var markdown by mutableStateOf<MarkdownDocument?>(null)
        private set
    var page by mutableStateOf(0)
        private set
    var anchorPage by mutableStateOf(0)
        private set
    internal var visibleReadingPage: Int? = null
        private set
    // Requested jumps can move page before the reading viewport confirms it.
    internal val continueReadingPage: Int?
        get() {
            val document = info ?: return null
            if (loading || !currentDocumentAvailable || document.continuous || textMode || sheetMode) return null
            return visibleReadingPage?.takeIf { it in 0 until document.pageCount }
        }
    var documentHash by mutableStateOf<String?>(null)
        private set
    var currentTitle by mutableStateOf("")
        private set
    var readerVisible by mutableStateOf(false)
        private set
    var restoringLastDocument by mutableStateOf(false)
        private set
    var viewport by mutableStateOf(ViewportState())
        private set
    var textMode by mutableStateOf(false)
        private set
    var workbook by mutableStateOf<WorkbookInfo?>(null)
        private set
    var sheetGeometry by mutableStateOf<SheetGeometry?>(null)
        private set
    // Installed only by the owned timing fixture; never shared between readers.
    internal var worksheetRequestTiming: WorksheetRequestTiming? = null
    private var pageBaseObservation: PageBaseObservation? = null
    internal fun beginPageBaseObservation(index: Int, capacity: Int = 128): PageBaseObservation? {
        if (!app.smallthingz.alldoc.BuildConfig.DEBUG || !app.smallthingz.alldoc.BuildConfig.READER_TIMING) return null
        pageBaseObservation?.close()
        return PageBaseObservation(documentId, renderGeneration, index, capacity).also { pageBaseObservation = it }
    }
    private inline fun baseObservation(index: Int = -1): PageBaseObservation? =
        if (app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING)
            pageBaseObservation?.let { it.matching(documentId, renderGeneration, if (index < 0) it.page else index) } else null
    private fun observedBase(probe: PageBaseObservation, image: ReaderPageImage?): PageBaseObservation.Base? =
        probe.base(image, image?.bitmap, image?.themeContext, image?.retainedBytes ?: 0L,
            image?.themeContext?.byteCount ?: 0L)
    private inline fun writeObservedBaseMap(next: Map<Int, ReaderPageImage>, reason: BaseReason) {
        val probe = baseObservation()
        val before = if (app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING)
            probe?.capture {
                check(!probe.writeInProgress)
                probe.writeInProgress = true
                observedBase(probe, pageImages[probe.page])
            } else null
        pageImages = next
        observePageBase(probe) { active ->
            if (active.matching(documentId, renderGeneration) != null)
                active.add(BaseKind.MAP_WRITE, reason, before = before,
                    after = observedBase(active, pageImages[active.page]),
                    charged = chargedPageBytes(pageImages), order = pageImages.keys.toList(),
                    result = pageImages === next)
            active.writeInProgress = false
        }
    }

    var sheetFrame by mutableStateOf<SheetFrame?>(null)
        private set
    private var liveSheetPosition = SheetPosition()
    private var publishedSheetPosition = liveSheetPosition
    private var sheetPoseRevision by mutableLongStateOf(0L)
    var sheetPosition: SheetPosition
        get() { sheetPoseRevision; return liveSheetPosition }
        private set(value) {
            liveSheetPosition = value
            publishSheetPosition()
        }
    private fun publishSheetPosition() {
        if (publishedSheetPosition != liveSheetPosition) {
            publishedSheetPosition = liveSheetPosition
            sheetPoseRevision++
        }
    }
    internal var sheetSelectionRevision by mutableLongStateOf(0L)
        private set
    var sheetsLoading by mutableStateOf(false)
        private set
    var sheetsError by mutableStateOf<String?>(null)
        private set
    val sheetMode get() = info?.supportsSheets == true && !horizontalPages && !textMode
    val canPresent get() = info?.let { !it.continuous && (it.pageCount > 0 || it.supportsSheets) } == true
    private var preferredTextMode = false
    var textPosition by mutableStateOf(TextPosition())
        private set
    var currentRecentVisible by mutableStateOf(true)
        private set
    var recentDismissPending by mutableStateOf<Set<String>>(emptySet())
        private set
    var recentUndo by mutableStateOf<RecentDismissal?>(null)
        private set
    var recentUndoRestoration by mutableStateOf<RecentUndoRestoration?>(null)
        private set
    private var recentPublication = 0L
    private var recentActionRevision = 0L
    var recentDocuments by mutableStateOf<List<StoredDocument>>(emptyList())
        private set
    var recentLoading by mutableStateOf(true)
        private set
    private var recentHistoryReady = false
    val recentHistoryAvailable get() = recentHistoryReady
    private var recentHistoryInitializing = true
    private var copySettingsHydrated = false
    var recentPreviews by mutableStateOf<Map<String, Bitmap>>(emptyMap())
        private set
    private val recentPreviewKeys = HashMap<String, String>()
    private val library = ReaderLibrary(application, viewModelScope, onChange = ::notifyChange,
        acquireDiagramFonts = ::acquireDiagramFonts,
        onDiagramEnvironmentNeeded = ::requestDiagramEnvironment) { notice = it }
    internal val libraryPages get() = library.pages
    internal val folderPages get() = library.folderPages
    internal val folderChildPages get() = library.folderChildPages
    internal val folderPagePrefix get() = library.folderPagePrefix
    internal val folderChildPagePrefix get() = library.folderChildPagePrefix
    val folderPath get() = library.folderPath
    val folderNavigationLoading get() = library.folderNavigationLoading
    val folderNavigationError get() = library.folderNavigationError
    val folderAnchorKey get() = library.folderAnchorKey
    internal val libraryPreviews get() = library.previews
    internal val folderPreviews get() = library.folderPreviews
    val libraryScanning get() = library.scanning
    val libraryScanError get() = library.scanError
    internal val libraryScanProgress get() = library.scanProgress
    val folderRoots get() = library.folderRoots
    val folderRootsLoading get() = library.folderRootsLoading
    val folderRootsError get() = library.folderRootsError
    val selectedFolderRoot get() = library.selectedFolderRoot
    val folderQuery get() = library.folderQuery
    internal val folderEditingQuery get() = library.folderEditingQuery
    val folderSort get() = library.folderSort
    val libraryHiddenTypes get() = library.hiddenTypes
    val librarySort get() = library.sort
    internal val libraryRequestedQuery get() = library.requestedQuery
    val librarySettingsLoaded get() = library.settingsReady
    fun setLibraryFilter(query: String, category: LibraryCategory?) = library.setFilter(query, category)
    internal fun restoreLibraryBrowse(request: LibraryBrowseReturn) = library.setFilter("", null, request)
    fun setLibrarySort(value: LibrarySort) = library.updateSort(value)
    fun setLibraryHiddenTypes(value: Set<LibraryCategory>) = library.updateHiddenTypes(value)
    fun setLibraryActive(active: Boolean) = library.setActive(active)
    fun setLibraryVisible(documents: List<LibraryDocument>) = library.setVisible(documents)
    fun setFolderVisible(documents: List<LibraryDocument>) = library.setFolderVisible(documents)
    fun setLibraryScrolling(scrolling: Boolean) {
        library.setScrolling(scrolling)
        previews.setScrolling(scrolling)
    }
    fun selectFolderRoot(root: String?) = library.selectFolder(root)
    fun enterLibraryFolder(path: app.smallthingz.alldoc.state.LibraryFolderPath, key: app.smallthingz.alldoc.state.LibraryFolderKey) = library.enterFolder(path, key)
    fun navigateLibraryFolder(path: app.smallthingz.alldoc.state.LibraryFolderPath, ancestor: Int, anchor: app.smallthingz.alldoc.state.LibraryFolderKey?) = library.navigateFolder(path, ancestor, anchor)
    fun rememberLibraryFolderAnchor(path: app.smallthingz.alldoc.state.LibraryFolderPath, anchor: app.smallthingz.alldoc.state.LibraryFolderKey?) = library.rememberFolderAnchor(path, anchor)
    fun retryFolderNavigation() = library.retryFolderNavigation()
    fun setFolderFilter(query: String, category: LibraryCategory?) = library.setFolderFilter(query, category)
    fun setFolderSort(value: LibrarySort) = library.setFolderSort(value)
    fun refreshLibraryFolders() = library.refreshFolders()
    fun setAppVisible(visible: Boolean) {
        library.setForeground(visible)
        foreground = visible
        if (!visible) {
            shareCancellation?.cancel()
        }
        updateRecentPreviewVisibility(visible)
        if (visible) {
            recentPreviewHashes.forEach(::requestRecentPreview)
            refreshRecentDocuments()
            startPageRender()
            if (textMode || info?.continuous == true) loadText()
            if (bitmap != null || text != null || sheetFrame != null) discoverMetadata()
        } else {
            stopRecentCheck()
            rendering.cancel(); pausePageDetails(); attemptedPages.clear(); pageLoading = false
            retireResidentSlide()
            pauseSelection()
            stopTextExtraction()
            pauseMetadata()
            pauseSheets()
            // Keep the exact visible pixels for return; release only speculative page references.
            // Published images can still belong to Compose, so leave recycling to their owners/GC.
            replacePageImages(pageImages.filterKeys { it == page || it in visiblePages })
            pageDetails = pageDetails.filterKeys { it == page || it in visiblePages }
            recentPreviews = emptyMap()
            recentPreviewKeys.clear()
        }
    }
    fun refreshLibrary() { library.refresh(); refreshRecentDocuments() }
    fun addLibraryFolder(uri: Uri) = library.addFolder(uri)

    fun openLibraryDocument(document: LibraryDocument) {
        val uri = Uri.parse(document.uri)
        openDocument(uri, OpenRequest(uri, mimeHint = document.mimeType)) { options, signal ->
            prepareSource {
                sources.openWithFonts(uri, options, signal, ::acquireDocumentFonts, mimeHint = document.mimeType, allowFontFallback = true, acquireDiagramFonts = ::acquireDiagramFonts).also { prepared ->
                    if (document.hash != null && prepared.hash != document.hash) {
                        runCatching { library.invalidate(document) }
                    }
                }
            }
        }
    }

    // Instance-local converter seam. Both call sites stay on Dispatchers.IO.
    private var sheetCoverCapture: (Bitmap, List<RasterRegion>?, CancellationSignal) -> DocumentPreviews.Companion.Cached =
        { original, regions, signal -> DocumentPreviews.sheetRasterCover(original, regions, signal) }

    // Preparation may allocate/copy; admission below stays synchronous on the model's Main owner.
    private var sheetCoverPrepare: (DocumentPreviews, String, DocumentPreviews.Companion.Cached,
        PreviewFontDependency?) -> DocumentPreviews.PreparedPage? = { cache, key, cover, fonts ->
        cache.preparePage(key, cover.image, android.graphics.Color.TRANSPARENT, cover.regions, fontDependency = fonts)
    }

    private val previews: DocumentPreviews by lazy {
        DocumentPreviews(getApplication<Application>(), acquireDiagramFonts = ::acquireDiagramFonts,
            onDiagramEnvironmentNeeded = ::requestDiagramEnvironment) { key, image, generation ->
            val hash = DocumentPreviews.contentHash(key)
            viewModelScope.launch {
                if (foreground && hash in recentPreviewHashes && previews.isCurrent(generation) && isHomeDocument(hash) && previewKey(hash) == key) {
                    val next = LinkedHashMap(recentPreviews)
                    next.keys.removeAll { !isHomeDocument(it) }
                    recentPreviewKeys.keys.retainAll(next.keys)
                    recentPreviewKeys[hash] = key
                    next[hash] = image
                    recentPreviews = next
                }
            }
        }.also {
            it.setAppearance(effectivePreviewSettings)
            val plan = retainedDiagramFonts(desiredDocumentFontGeneration)
            try { it.setFontEnvironment(desiredDocumentFontGeneration, plan) }
            finally { retireDiagramFonts(plan) }
        }
    }
    private fun previewKey(hash: String): String = DocumentPreviews.key(hash,
        if (hash == documentHash && info != null) info?.mimeType
        else recentDocuments.firstOrNull { it.hash == hash }?.metadata?.mimeType
            ?: recentPreviewDocuments.firstOrNull { it.hash == hash }?.metadata?.mimeType,
        desiredDocumentFontGeneration)
    private fun discardChangedPreviewModes() {
        recentPreviews = recentPreviews.filter { (hash, _) -> recentPreviewKeys[hash] == previewKey(hash) }
        recentPreviewKeys.keys.retainAll(recentPreviews.keys)
    }
    private fun isHomeDocument(hash: String) = hash == documentHash || recentDocuments.any { it.hash == hash }
    private var recentCandidates = emptyList<StoredDocument>()
    private var missingRecentHashes by mutableStateOf<Set<String>>(emptySet())
    val currentDocumentAvailable get() = !stateAvailable || documentHash !in missingRecentHashes
    private var recentCheck: Job? = null
    private var recentSignal: CancellationSignal? = null
    private val recentGate = Mutex()
    private fun updateRecent(value: List<StoredDocument>) {
        recentPublication++
        recentHistoryReady = true
        recentCandidates = value.filter { DocumentProbe.supportedHistory(it.title, it.metadata.mimeType) }
        stopRecentCheck()
        refreshRecentDocuments()
    }
    fun dismissRecent(expected: StoredDocument): Boolean {
        if (!foreground || readerVisible || loading || expected.hash in recentDismissPending ||
            recentDocuments.none { it.hash == expected.hash && it.recentRevision == expected.recentRevision }) return false
        recentDismissPending = recentDismissPending + expected.hash
        recentUndo = null
        recentUndoRestoration = null
        val publication = recentPublication
        val actionRevision = ++recentActionRevision
        viewModelScope.launch {
            try {
                val (receipt, history) = readState {
                    store.dismissRecent(expected.hash, expected.recentRevision) to runCatching { store.recentDocuments() }
                }
                history.exceptionOrNull()?.let {
                    android.util.Log.w("AllDoc", "Could not refresh recent history", it)
                    if (actionRevision == recentActionRevision) notice = "Recents could not be refreshed."
                }
                if (receipt == null) {
                    if (actionRevision == recentActionRevision) notice = "Recent history changed. Try again."
                    if (publication == recentPublication) history.getOrNull()?.let(::updateRecent)
                }
                else {
                    val newer = recentCandidates.any { it.hash == receipt.hash && it.recentRevision > receipt.revision }
                    if (!newer) {
                        if (documentHash == receipt.hash) currentRecentVisible = false
                        recentDocuments = recentDocuments.filterNot { it.hash == expected.hash && it.recentRevision == expected.recentRevision }
                        if (actionRevision == recentActionRevision) recentUndo = receipt
                    }
                    updateRecent(if (publication == recentPublication && history.isSuccess) history.getOrThrow() else recentCandidates.filterNot {
                        it.hash == expected.hash && it.recentRevision == expected.recentRevision
                    })
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                android.util.Log.w("AllDoc", "Could not update recent history", failure)
                if (actionRevision == recentActionRevision) notice = "Could not update Recents. Try again."
            }
            finally { recentDismissPending = recentDismissPending - expected.hash }
        }
        return true
    }

    fun undoRecentDismissal(expected: RecentDismissal) {
        if (recentUndo != expected || expected.hash in recentDismissPending) return
        recentDismissPending = recentDismissPending + expected.hash
        recentUndoRestoration = null
        val navigation = navigationRevision
        val publication = recentPublication
        val actionRevision = ++recentActionRevision
        viewModelScope.launch {
            try {
                val (restored, history) = readState {
                    val restored = if (store.undoRecentDismissal(expected)) store.get(expected.hash) else null
                    restored to runCatching { store.recentDocuments() }
                }
                history.exceptionOrNull()?.let {
                    android.util.Log.w("AllDoc", "Could not refresh recent history", it)
                    if (actionRevision == recentActionRevision) notice = "Recents could not be refreshed."
                }
                if (restored != null) {
                    val newer = recentCandidates.any { it.hash == restored.hash && it.recentRevision > restored.recentRevision }
                    if (!newer && documentHash == restored.hash) currentRecentVisible = true
                    updateRecent(if (publication == recentPublication && history.isSuccess) history.getOrThrow() else if (newer) recentCandidates else
                        (recentCandidates.filterNot { it.hash == restored.hash } + restored)
                            .sortedWith(compareByDescending<StoredDocument> { it.lastOpenedAt }.thenByDescending { it.hash }).take(50))
                    if (!newer && actionRevision == recentActionRevision && navigation == navigationRevision && foreground && !readerVisible)
                        recentUndoRestoration = RecentUndoRestoration(expected, restored.recentRevision)
                } else {
                    if (actionRevision == recentActionRevision) notice = "Recent history changed. Undo is no longer available."
                    if (publication == recentPublication) history.getOrNull()?.let(::updateRecent)
                }
                if (recentUndo == expected) recentUndo = null
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                android.util.Log.w("AllDoc", "Could not update recent history", failure)
                if (actionRevision == recentActionRevision) notice = "Could not update Recents. Try again."
            }
            finally { recentDismissPending = recentDismissPending - expected.hash }
        }
    }

    fun consumeRecentUndoRestoration(expected: RecentUndoRestoration): Boolean {
        if (recentUndoRestoration != expected) return false
        recentUndoRestoration = null
        return foreground && !readerVisible
    }

    fun dismissRecentUndo(expected: RecentDismissal) { if (recentUndo == expected) recentUndo = null }

    internal fun refreshRecentDocuments() {
        if (!foreground || recentCheck?.isActive == true) return
        // Foreground entry can precede the ordered history read. Do not publish an empty result.
        recentLoading = true
        if ((!recentHistoryReady || !copySettingsHydrated) && recentHistoryInitializing) return
        val signal = CancellationSignal().also { recentSignal = it }
        recentCheck = viewModelScope.launch {
            var timeout: Job? = null
            try {
                if (!recentHistoryReady || !copySettingsHydrated) {
                    // Retry only unavailable startup values. Successful empty history is ready
                    // too, and a later document admission need not reload its recent rows.
                    val needsHistory = !recentHistoryReady
                    val needsCopies = !copySettingsHydrated
                    val revision = copyRevision
                    val (copies, loaded) = readState {
                        fun <T> component(read: () -> T): Result<T> = try { Result.success(read()) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) { Result.failure(failure) }
                        val settings = if (needsCopies) component { store.copySettings() } else null
                        // Keep each successful component independently. History failure must
                        // not discard a readable durable policy or its ordered rollback value.
                        settings?.onSuccess { committedCopySettings = it }
                        val history = if (needsHistory) component { store.recentDocuments() } else null
                        settings to history
                    }
                    copies?.onSuccess {
                        if (copyRevision == revision) copySettings = it
                        copySettingsHydrated = true
                    }?.onFailure(::stateFailure)
                    loaded?.onSuccess { history ->
                        recentCandidates = history.filter { DocumentProbe.supportedHistory(it.title, it.metadata.mimeType) }
                        recentHistoryReady = true
                    }?.onFailure(::stateFailure)
                    if (copies?.isSuccess == true) refreshStorageUsage()
                }
                // An unavailable history stays retryable without clearing already-visible rows.
                if (!recentHistoryReady) return@launch
                val candidates = recentCandidates
                timeout = launch(Dispatchers.Default) { delay(2_000); signal.cancel() }
                val visible = try {
                    withContext(Dispatchers.IO) { recentGate.withLock {
                        RecentDocuments.visible(getApplication(), candidates, signal, sources::importUri)
                    } }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { candidates }
                val hashes = visible.mapTo(HashSet()) { it.hash }
                missingRecentHashes = candidates.mapTo(HashSet()) { it.hash }.apply { removeAll(hashes) }
                recentDocuments = recentCandidates.filter { it.hash in hashes }
                recentPreviews = recentPreviews.filterKeys(::isHomeDocument)
                discardChangedPreviewModes()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { stateFailure(failure) }
            finally {
                timeout?.cancel()
                // A superseded check must not clear its successor's pending state.
                if (recentSignal === signal) recentLoading = false
            }
        }
    }
    private fun stopRecentCheck() {
        recentSignal?.cancel()
        recentCheck?.cancel()
        recentSignal = null
        recentCheck = null
        recentLoading = false
    }
    private var recentPreviewDocuments = emptyList<StoredDocument>()
    private var recentPreviewHashes = emptyList<String>()
    fun setRecentPreviewsVisible(documents: List<StoredDocument>, hashes: List<String>) {
        // Painted hashes include the current card even before it has a stored history row.
        // Keep this bounded viewport across Activity stops; Home exit supplies an empty one.
        recentPreviewHashes = hashes.asSequence().filter(DocumentPreviews::validHash).distinct().take(50).toList()
        recentPreviewDocuments = documents.filter { it.hash in recentPreviewHashes }.take(50)
        discardChangedPreviewModes()
        updateRecentPreviewVisibility(foreground)
    }
    private fun updateRecentPreviewVisibility(active: Boolean) {
        if (active) previews.setVisible(recentPreviewDocuments, recentPreviewHashes.toSet())
        else previews.setVisible(emptyList(), emptySet())
    }
    fun requestRecentPreview(hash: String) {
        if (!foreground) return
        try {
            val key = previewKey(hash)
            if (recentPreviewKeys[hash] != key) {
                recentPreviews = recentPreviews - hash
                recentPreviewKeys.remove(hash)
            }
            if (hash !in recentPreviews && isHomeDocument(hash)) {
                val warm = previews.cached(key)
                if (warm != null) {
                    if (hash !in recentPreviewHashes) return
                    recentPreviewKeys[hash] = key
                    recentPreviews = recentPreviews + (hash to warm)
                } else previews.request(key)
            }
        } catch (_: OutOfMemoryError) { /* An optional thumbnail must not interrupt Home. */ }
    }
    var compoundSettingsReady by mutableStateOf(false)
        private set
    var copySettings by mutableStateOf(CopySettings())
        private set
    enum class CopyUsageState { UNKNOWN, CURRENT, STALE }
    var copyUsageState by mutableStateOf(CopyUsageState.UNKNOWN)
        private set
    var copyUsageBytes by mutableStateOf(0L)
        private set
    var copyUsageCount by mutableStateOf(0)
        private set
    var storageLabel by mutableStateOf("Documents/AllDoc")
        private set
    var storageWarning by mutableStateOf<String?>(null)
        private set
    var storageBusy by mutableStateOf(false)
        private set
    var appAppearance by mutableStateOf(AppAppearance())
        private set
    val appTheme get() = appAppearance.theme
    private val appAppearanceStore = AppAppearanceStore(application)
    private var appAppearanceRevision = 0L
    var settings by mutableStateOf(ThemeSettings(mode = ReadingMode.SYSTEM))
        private set
    private var darkSystemTheme by mutableStateOf(application.resources.configuration.uiMode and
        Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
    val effectiveSettings get() = settings.resolved(darkSystemTheme)
    val effectivePreviewSettings get() = defaultSettings.resolved(darkSystemTheme)
    var hideMargins by mutableStateOf(false)
        private set
    val canHideMargins get() = info?.supportsMargins == true
    var outline by mutableStateOf<List<DocumentOutlineEntry>>(emptyList())
        private set
    var contentsLoading by mutableStateOf(false)
        private set
    var contentsError by mutableStateOf<String?>(null)
        private set
    private var contentsLoaded = false
    var notes by mutableStateOf(DocumentNotes())
        private set
    var notesVisible by mutableStateOf(false)
        private set
    var notesLoading by mutableStateOf(false)
        private set
    var notesLoadFailed by mutableStateOf(false)
        private set
    private var notesLoaded = false
    private enum class MetadataDiscovery { IDLE, WAITING_FOR_VISIBLE_BASE, STARTED }
    private var metadataDiscovery = MetadataDiscovery.IDLE
    var sizeBytes by mutableStateOf(0L)
        private set
    private var defaultSettings by mutableStateOf(ThemeSettings(ReadingMode.SYSTEM))
    val appearanceForControls get() = (if (readerVisible && documentHash != null) settings else defaultSettings).normalized()
    internal val documentPaperAvailability: DocumentPaperAvailability
        get() {
            if (!readerVisible || documentHash == null || !usesFixedPdfPaper(current)) {
                return DocumentPaperAvailability.TEXTURED
            }
            val source = pageImages[page]?.pdfSource
            if (source?.applied == false) return DocumentPaperAvailability.PDF_AUTHORED
            if (!pdfPaperGrainQualified) return DocumentPaperAvailability.SOLID
            return if (source?.roughness == pdfPaperRoughness(effectiveSettings)) DocumentPaperAvailability.TEXTURED
                else DocumentPaperAvailability.PDF_PENDING
        }

    private fun pdfPaperRoughness(appearance: ThemeSettings) =
        if (pdfPaperGrainQualified) appearance.effectivePdfPaperRoughness() else 0

    private fun usesFixedPdfPaper(lease: Lease?) =
        !textMode && !sheetMode && info?.continuous == false && lease?.session?.pdfReaderDisplay != null

    private var appearanceRevision = 0L
    private var defaultRevision = 0L
    private var copyRevision = 0L
    private var locationRevision = 0L
    private var navigationRevision = 0L
    private var lastQueuedState: Pair<String, DocumentState>? = null
    private var stateAvailable = false
    private val store get() = suppliedStore ?: SharedStore ?: DocumentStore(getApplication()).also { SharedStore = it }
    private val sources get() = suppliedSources ?: sharedSources(getApplication())
    // Accessed only by StateWorker, so a new hash receives the latest ordered default.
    private var defaultAppearance = ThemeSettings(ReadingMode.SYSTEM)
    private var defaultLoaded = false
    private var committedCopySettings = CopySettings()
    private val documentFontStore = DocumentFontStores.forApplication(application)
    private val documentFontManager = DocumentFontManager(application, viewModelScope,
        documentFontStore, DocumentFontCatalog.forApplication(application), onChange = ::notifyChange,
        onGenerationChanged = { generation -> refreshDocumentFonts(generation, ::acquireDocumentFonts) })
    internal val documentFontsState get() = documentFontManager.state.let { state ->
        val update = when {
            documentFontsRefreshing -> "Applying the font update…"
            current?.fontsUnavailable == true -> "Document fonts could not be loaded. Using the renderer's default fonts."
            documentFontsWaitingForInteraction -> "The font update is waiting until selection or editing ends."
            documentFontsPending -> "The font update has not been applied to this document."
            else -> null
        }
        if (state.documentUpdate == update) state else state.copy(documentUpdate = update)
    }
    internal fun refreshDocumentFontSettings() = documentFontManager.refresh()
    internal fun refreshDocumentFontReport(identity: Long = documentId) {
        if (identity != documentId || loading || info == null) return
        resetDocumentFontUsage()
        requestDocumentFontUsage()
    }
    internal fun importDocumentFonts(uri: Uri) = documentFontManager.import(uri)
    internal fun downloadDocumentFonts(snapshotId: String) = documentFontManager.downloadAvailable(snapshotId)
    internal fun cancelDocumentFonts(operationId: String) = documentFontManager.cancel(operationId)
    internal fun retryDocumentFonts(operationId: String) = documentFontManager.retry(operationId)
    internal fun removeDocumentFont(sha256: String) = documentFontManager.remove(sha256)
    internal fun fontImportUnavailable() = documentFontManager.importUnavailable()
    private fun acquireDocumentFonts(signal: CancellationSignal): DocumentFontSnapshot =
        documentFontStore.acquire { signal.throwIfCanceled() }

    private fun verifiedPdfFontGeneration(signal: CancellationSignal): String =
        documentFontStore.verifiedGeneration { signal.throwIfCanceled() }

    // The preparation lock is worker-only. The ownership lock never covers I/O, so Main
    // can retain/publish an already prepared environment without waiting for enumeration.
    private val diagramFontPreparation = Any()
    private val diagramFontOwnership = Any()
    private var cachedDiagramFonts: DiagramFontPlan? = null
    @Volatile private var diagramFontsClosed = false
    private var diagramPreparationGeneration: String? = null
    private var diagramPreparationOwner: Any? = null
    private val diagramFontPreparing = Task { }

    private fun retainedDiagramFonts(generation: String?): DiagramFontPlan? = synchronized(diagramFontOwnership) {
        if (diagramFontsClosed) null
        else cachedDiagramFonts?.takeIf { it.managedGeneration == generation }?.retain()
    }

    /** Called only by an actually parsed diagram/Markdown source or a dependent cover worker.
     * The input is borrowed; the returned plan is an independent owned loan. */
    private fun acquireDiagramFonts(managed: DocumentFontSnapshot, signal: CancellationSignal): DiagramFontPlan =
        synchronized(diagramFontPreparation) {
            signal.throwIfCanceled()
            if (diagramFontsClosed) throw android.os.OperationCanceledException()
            retainedDiagramFonts(managed.generation)?.let { return@synchronized it }
            var prepared: DiagramFontPlan? = null
            var result: DiagramFontPlan? = null
            try {
                NativeDiagramRenderSession(getApplication<Application>(), managed).use { helper ->
                    prepared = helper.preparePlan(signal)
                }
                signal.throwIfCanceled()
                val ready = requireNotNull(prepared)
                check(ready.managedGeneration == managed.generation)
                result = ready.retain()
                var previous: DiagramFontPlan? = null
                val published = synchronized(diagramFontOwnership) {
                    if (diagramFontsClosed) throw android.os.OperationCanceledException()
                    signal.throwIfCanceled()
                    // An older admitted request still gets its exact environment, but may not
                    // replace the latest inventory's cache or relabel its preview results.
                    if (desiredDocumentFontGeneration == null || desiredDocumentFontGeneration == managed.generation) {
                        previous = cachedDiagramFonts
                        cachedDiagramFonts = ready
                        prepared = null
                        true
                    } else false
                }
                closeDiagramFonts(previous)
                prepared?.close()
                prepared = null
                if (published) {
                    val generation = ready.managedGeneration
                    val fingerprint = ready.fingerprint
                    viewModelScope.launch { publishDiagramEnvironment(generation, fingerprint) }
                }
                val owned = requireNotNull(result)
                result = null
                owned
            } catch (failure: Throwable) {
                try { result?.close() }
                catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
                try { prepared?.close() }
                catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
                throw failure
            }
        }

    /** A recorded dependent cover can request preparation without first opening the reader. */
    private fun requestDiagramEnvironment() {
        viewModelScope.launch {
            if (diagramFontsClosed) return@launch
            val generation = desiredDocumentFontGeneration ?: return@launch
            if (diagramFontPreparing.running && diagramPreparationGeneration == generation) return@launch
            diagramFontPreparing.cancel()
            val requestOwner = Any()
            diagramPreparationGeneration = generation
            diagramPreparationOwner = requestOwner
            diagramFontPreparing.start { signal ->
                var managed: DocumentFontSnapshot? = null
                var plan: DiagramFontPlan? = null
                var environmentAccepted = false
                try {
                    withContext(Dispatchers.IO) {
                        managed = acquireDocumentFonts(signal)
                        if (managed?.generation != generation) throw DocumentFontGenerationChanged()
                        plan = acquireDiagramFonts(requireNotNull(managed), signal)
                    }
                    signal.throwIfCanceled()
                    environmentAccepted = publishDiagramEnvironment(generation, requireNotNull(plan).fingerprint)
                } catch (failure: Exception) {
                    if (!cancelled(failure, signal))
                        android.util.Log.w("AllDoc", "Could not prepare diagram cover fonts", failure)
                } finally {
                    try {
                        withContext(NonCancellable + Dispatchers.IO) {
                            try { closeDiagramFonts(plan) }
                            finally {
                                runCatching { managed?.close() }.onFailure {
                                    android.util.Log.w("AllDoc", "Could not close diagram font input", it)
                                }
                            }
                        }
                    } finally {
                        if (diagramPreparationOwner === requestOwner) {
                            diagramPreparationOwner = null
                            diagramPreparationGeneration = null
                            if (!environmentAccepted && !diagramFontsClosed && desiredDocumentFontGeneration == generation) {
                                // End the dependent-cover wait without retrying from this terminal
                                // callback. A later actual viewport/idle demand may try again.
                                library.fontEnvironmentPreparationFailed(generation)
                                previews.fontEnvironmentPreparationFailed(generation)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun publishDiagramEnvironment(generation: String, fingerprint: String): Boolean {
        if (diagramFontsClosed || desiredDocumentFontGeneration != generation) return false
        val plan = retainedDiagramFonts(generation) ?: return false
        try {
            if (plan.fingerprint != fingerprint) return false
            updatePreviewFontEnvironment(generation, plan)
            return true
        } finally { retireDiagramFonts(plan) }
    }

    private fun updatePreviewFontEnvironment(generation: String?, plan: DiagramFontPlan?) {
        library.setFontEnvironment(generation, plan)
        if (previews.setFontEnvironment(generation, plan)) {
            recentPreviews = emptyMap()
            recentPreviewKeys.clear()
            if (foreground) recentPreviewHashes.forEach(::requestRecentPreview)
        }
    }

    private fun retireDiagramFonts(plan: DiagramFontPlan?) {
        if (plan != null) CloseWorker.execute { closeDiagramFonts(plan) }
    }

    /** Invoked only by workers; retirement must not replace a primary source/render failure. */
    private fun closeDiagramFonts(plan: DiagramFontPlan?) {
        runCatching { plan?.close() }.onFailure {
            android.util.Log.w("AllDoc", "Could not close a retired diagram font environment", it)
        }
    }

    private var current: Lease? = null
    /** Borrowed by the bound text surface; the accepted document session owns its lifetime. */
    internal val nativeDiagramSession get() = current?.session?.nativeDiagramSession
    internal var documentFontGeneration by mutableStateOf<String?>(null)
        private set
    internal var documentFontsRefreshing by mutableStateOf(false)
        private set
    private var fontRefreshRevision = 0L
    @Volatile private var desiredDocumentFontGeneration: String? = null
    private var desiredDocumentFontAcquire: ((CancellationSignal) -> DocumentFontSnapshot)? = null
    private val documentFontInteractions = java.util.IdentityHashMap<Any, Long>()
    private data class FontFallbackNotice(val published: String, val remainder: String?)
    private var documentFontFallbackNotice: FontFallbackNotice? = null
    private var fontRefreshDeferredForInteraction by mutableStateOf(false)
    internal val documentFontsPending: Boolean get() = current?.let { owner ->
        owner.session is DocumentFontRefreshableSession && desiredDocumentFontGeneration?.let {
            it != owner.fontGeneration
        } == true
    } == true
    internal val documentFontsWaitingForInteraction: Boolean get() =
        fontRefreshDeferredForInteraction && documentFontsPending && hasDocumentFontInteraction()

    /** Each retained selection/editor owner releases only its original document's interaction.
     * A completed held selection is still active; focus loss and pointer-up are not an end. */
    internal fun setDocumentFontInteraction(owner: Any, active: Boolean, identity: Long) {
        if (active) {
            if (identity != documentId || documentFontInteractions[owner] == identity) return
            documentFontInteractions[owner] = identity
        } else {
            if (documentFontInteractions[owner] != identity) return
            documentFontInteractions.remove(owner)
        }
        notifyChange()
        if (!active && identity == documentId && !hasDocumentFontInteraction())
            reconcileDeferredDocumentFonts()
    }

    private fun hasDocumentFontInteraction(): Boolean = documentFontInteractions.values.any { it == documentId }

    private fun reconcileDeferredDocumentFonts() {
        if (fontRefreshDeferredForInteraction) reconcileDocumentFontGeneration()
    }

    private fun reconcileDocumentFontGeneration() {
        if (loading || hasDocumentFontInteraction() || !documentFontsPending) return
        val generation = desiredDocumentFontGeneration ?: return
        val acquire = desiredDocumentFontAcquire ?: return
        refreshDocumentFonts(generation, acquire)
    }
    private val fontRefreshing = Task { documentFontsRefreshing = false }
    private val fontUsageReading = Task { }
    private var fontUsageRevision = 0L
    private class DocumentFontGenerationChanged : java.io.IOException("Installed document fonts changed during refresh")
    private data class OpenRequest(val uri: Uri?, val hash: String? = null, val persistPermission: Boolean = false,
        val mimeHint: String? = null, val addToRecents: Boolean = true)
    private var passwordRetry: OpenRequest? = null
    private data class PasswordChallenge(val identity: Long, val message: String)
    private var passwordChallenge by mutableStateOf<PasswordChallenge?>(null)
    val passwordRequired get() = canRetryOpening && passwordChallenge?.let {
        it.identity == documentId && it.message == error
    } == true
    val sourceHashHint get() = documentHash ?: passwordRetry?.hash
    val sourceMimeHint get() = info?.mimeType ?: passwordRetry?.mimeHint
    val canRetryOpening get() = readerVisible && !loading && info == null && errorPresentation?.retryOpening == true &&
        (passwordRetry != null || source != null)
    var documentId by mutableStateOf(0L)
        private set
    private var renderWidth = 0
    private var zoomAnimationStart: ViewportState? = null
    private var foreground = true
    private var visiblePages = 0..0
    private var pageDemandRevision = 0L
    private var renderGeneration = 0L
    private var textGeneration = 0L
    private val renderLock = Mutex()
    private data class RenderWork(val page: Int, val signal: CancellationSignal, val preview: Boolean = false)
    private var renderWork by mutableStateOf<RenderWork?>(null)
    private val attemptedPages = HashSet<Int>()
    private var pageImageRecency = emptyList<Int>()
    // Weak ownership: a completed decision must not keep a displaced bitmap cache alive.
    private class PageRetentionDecision(val images: WeakReference<Map<Int, ReaderPageImage>>,
        val recency: List<Int>, val document: Long, val page: Int, val visible: IntRange,
        val order: List<Int>, val details: Map<Int, PageRegion>)
    private var pageRetentionDecision: PageRetentionDecision? = null
    private class RejectedPdfPrefetch(val index: Int, val document: Long, val generation: Long,
        val owner: WeakReference<Lease>, val appearance: ThemeSettings, val budget: Long, val width: Int,
        val order: List<Int>, val visible: List<Int>, val recency: List<Int>,
        val details: Map<Int, PageRegion>, val images: WeakReference<Map<Int, ReaderPageImage>>)
    private var rejectedPdfPrefetch: RejectedPdfPrefetch? = null
    // A rejected first base owns only scalar admission evidence, never its recycled pixels.
    private class CapacityRejectedBase(val owner: WeakReference<Lease>, val appearance: ThemeSettings,
        val budget: Long, val width: Int, val aspect: Float, val zoom: Float, val rotation: Int,
        val bytes: Long, var checkedRevision: Long)
    private val capacityRejectedBases = HashMap<Int, CapacityRejectedBase>()
    private val capacityRecoverySpent = HashSet<Int>()
    private var capacityRecoveryDocument = -1L
    private var capacityRecoveryGeneration = -1L
    private var pageCapacityRevision = 0L
    private var failedBasePages by mutableStateOf<Set<Int>>(emptySet())
    private var failedDetails by mutableStateOf<Map<Int, PageRegion>>(emptyMap())
    val failedPages get() = if (failedDetails.isEmpty()) failedBasePages else failedBasePages + failedDetails.keys
    private var previewSaved = false
    private val opening = Task { loading = false }
    private val rendering = Task { pageLoading = false }
    private val detailing = Task { }
    // A recovered full may itself expire before its first detail. Bound automatic
    // recovery to one full per outstanding viewport demand, across base identities.
    private val slideRecovery = HashMap<Int, PageRegion>()
    // Main replaces these maps wholesale. The PDF worker samples one snapshot under renderLock.
    @Volatile private var detailRequests = emptyMap<Int, PageRegion>()
    private val attemptedDetails = HashMap<Int, PageRegion>()
    private var detailGeneration = 0L
    private val extracting = Task { textLoading = false }
    private val selecting = Task { }
    private val selectionRequests = LinkedHashSet<Int>()
    private val selectionRequestFailures = HashMap<Int, () -> Unit>()
    private val explicitSelections = HashSet<Int>()
    private val selectionSignals = HashSet<CancellationSignal>()
    private val textSearchSignals = HashSet<CancellationSignal>()
    private var selectionResume: Job? = null
    private var selectionPage: Int? = null
    private val selectionFailures = HashSet<Int>()
    private val saving = Task { }
    // Distinct from the session pause, which cannot see private split/output pixels.
    // A cancelled coroutine owns this until its raster finally has released them.
    private val sheetRasterScratch = Mutex()
    private val sheetRendering = Task(reportMemoryFailure = { showError(WorksheetMemoryFailure()) }) {
        trimSheetRegions()
        sheetsLoading = false
        sheetsError = "Not enough memory."
    }
    private val printLayout = Task { sheetsLoading = false }
    private data class SheetWork(val viewport: SheetViewport, val appearance: ThemeSettings,
        val tiles: List<WorksheetTile> = emptyList(), val optional: Boolean = false,
        val requested: SheetViewport = viewport, val upper: SheetViewport? = null,
        val boundedTransition: SheetBoundedTransition? = null,
        val upperCrops: List<WorksheetUpperCrop> = emptyList(),
        val upperCacheTrim: List<WorksheetTileKey> = emptyList(), val upperSafeHeight: Double? = null,
        val upperFrozen: Boolean = false)
    private data class SheetBoundedTransition(val demand: SheetDemandPlan, val ordinary: SheetViewport?,
        val retained: SheetFrame?, val protectedBytes: Long, val outsideBytes: Long = 0L)
    /** Borrowed by one synchronous viewport request and its undispatched startup pass. */
    private data class SheetDemandPlan(val request: SheetViewport, val geometry: SheetGeometry,
        val document: Long, val selection: Long, val generation: Long,
        val appearance: ThemeSettings, val frozenPanes: Boolean, val safePaneHeight: Double?,
        val visible: List<WorksheetTile>)
    private var sheetRequest: SheetViewport? = null
    // Native required replies read this immutable demand on the raster thread.
    @Volatile private var sheetVisibleRequest: SheetViewport? = null
    private var sheetSafePaneHeight: Double? = null
    private var sheetUpperRequest: SheetViewport? = null
    private var sheetUpperSafeHeight: Double? = null
    private var sheetUpperTiles = LinkedHashMap<WorksheetTileKey, SheetRaster>()
    private var sheetUpperAppearance: ThemeSettings? = null
    private val sheetPaintBorrows = WorksheetPublishedBorrowLedger()
    private var sheetUpperAccounting = false

    private data class SheetUpperReady(val frame: SheetFrame, val ordinary: SheetViewport,
        val ordinarySafeHeight: Double?, val upper: SheetViewport, val upperSafeHeight: Double?,
        val frozen: Boolean, val generation: Long, val appearance: ThemeSettings, val rasters: List<SheetRaster>)

    private var sheetUpperReady by mutableStateOf<SheetUpperReady?>(null)
    private var sheetUpperOutgoing by mutableStateOf<List<SheetRaster>>(emptyList())
    var showFrozenPanes by mutableStateOf(true)
        private set
    private var sheetMotionX = 0.0
    private var sheetMotionY = 0.0
    private var sheetPrefetchBlocked = false
    private var sheetZooming = false
    private var optionalSheetAdmission: SheetRenderAdmission<WorksheetTileKey>? = null
    private val sheetVisibleTiles = WorksheetVisibleTileMemo()
    private var sheetTiles = java.util.LinkedHashMap<WorksheetTileKey, SheetRaster>(16, .75f, true)
    private var sheetHasBoundedTransitionHistory = false
    private var sheetVisibleSize = WorksheetSize.Zero
    private var sheetDensity = 0f
    private var pendingSheet: SheetWork? = null
    private var renderedSheet: SheetWork? = null
    // Immutable published pixels remain GC-owned: a View/render thread may still borrow them.
    private var sheetRegions = emptyList<SheetRaster>()
    private var sheetRegionAppearance: ThemeSettings? = null
    private var sheetFrameAppearance: ThemeSettings? = null
    private var sheetRegionDocument = -1L
    private var sheetRegionSelection = -1L
    private val sheetRegionBudget: Long by lazy {
        val lowRam = getApplication<Application>().getSystemService(android.app.ActivityManager::class.java)?.isLowRamDevice == true
        minOf(Runtime.getRuntime().maxMemory() / if (lowRam) 6 else 3,
            (if (lowRam) 24L else 96L) * 1024 * 1024)
    }
    private var sheetGeneration = 0L
    private var sheetResident = false
    private var sheetCovering = false
    private var sheetCoverDelay = 250L
    private var sheetCoverWake: CompletableDeferred<Unit>? = null
    private var sheetPause: CompletableDeferred<Unit>? = null
    private var preparingPrint = false
    private val outlining = Task { contentsLoading = false }
    private val annotating = Task {
        notesLoading = false
        notesLoaded = false
        notesLoadFailed = true
        notes = DocumentNotes(warnings = listOf("Notes could not be loaded."))
    }
    private var pendingExport by mutableStateOf<Export?>(null)
    private var activeExport by mutableStateOf<Export?>(null, referential = true)
    // Only immutable complete-text writers have independent readers; native/image export stays exclusive.
    private val exportBlocksReading get() = activeExport?.let { !it.independentText } == true
    internal class ExportFailure(val sourceName: String, val message: String)
    internal var exportFailure by mutableStateOf<ExportFailure?>(null, referential = true)
        private set
    val canShare get() = !sharing && !exporting && pendingExport == null && !loading && readerVisible && current?.original != null
    val canExport get() = !sharing && !exporting && pendingExport == null && exportFailure == null
    internal val canEditMarkdown get() = !loading && !sharing && !exporting && readerVisible &&
        info?.format == "md" && current?.original != null

    /** The editor receives independently owned complete bytes, never a borrowed snapshot path. */
    internal suspend fun readMarkdownEditSource(identity: Long): app.smallthingz.alldoc.editing.MarkdownEditSource? {
        if (identity != documentId || !canEditMarkdown) return null
        val owner = current?.borrow() ?: return null
        val original = owner.original ?: run { owner.release(); return null }
        val admission = owner.editSource
        try {
            val ownedImport = admission?.ownedImportSourceUri?.let { admittedUri ->
                if (admittedUri != admission.verifiedImportUri) throw java.io.IOException(
                    "Couldn’t reconnect this saved copy. Open the intended saved draft from Resume drafts.")
                app.smallthingz.alldoc.editing.MarkdownOwnedImportAdmission(admittedUri)
            }
            val sourceUri = if (ownedImport != null) admission?.restoredOriginUri ?: ownedImport.uri
                else admission?.sourceUri
            val importUri = if (ownedImport != null) ownedImport.uri.takeIf { it != sourceUri }
                else admission?.importUri
            val copied = withContext(Dispatchers.IO) {
                val limit = app.smallthingz.alldoc.core.DocumentParser.TEXT_LIMIT
                if (original.bytes !in 0L..limit.toLong()) throw java.io.IOException(
                    "This Markdown file is larger than the editor's 512 KiB limit. It remains available in the reader.")
                val output = java.io.ByteArrayOutputStream(original.bytes.toInt())
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                original.file.inputStream().use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (output.size().toLong() + read > limit) throw java.io.IOException(
                            "This Markdown file is larger than the editor's 512 KiB limit. No source was truncated.")
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                    }
                }
                val hash = digest.digest().joinToString("") { "%02x".format(it) }
                if (output.size().toLong() != original.bytes || hash != original.hash)
                    throw java.io.IOException("The admitted Markdown source could not be verified. Reopen the document before editing.")
                app.smallthingz.alldoc.editing.MarkdownEditSource(output.toByteArray(), original.name,
                    original.hash, sourceUri, importUri, original.mime, ownedImport)
            }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            return copied.takeIf { identity == documentId && current === owner && !loading }
        } finally {
            owner.release()
        }
    }

    internal fun dismissExportFailure(expected: ExportFailure) {
        if (exportFailure === expected) exportFailure = null
    }

    private val slideMemory = object : ComponentCallbacks2 {
        override fun onConfigurationChanged(configuration: Configuration) = Unit

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onTrimMemory(level: Int) {
            if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
                trimVisibleSlide(resumeVisible = level < ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun onLowMemory() = trimVisibleSlide(resumeVisible = true)
    }

    private fun trimVisibleSlide(resumeVisible: Boolean) {
        val currentDisplay = (current?.session as? DocumentFontPageRenderingSession)?.officeDisplayRenderer
        if (currentDisplay == null || currentDisplay !== slideDemandOwner ||
            !OfficeReaderFormat.PPTX.admits(effectiveSettings) || textMode || sheetMode || exportBlocksReading) {
            retireResidentSlide()
            return
        }
        val resume = resumeVisible && foreground && readerVisible && zoomAnimationStart == null
        val owner = current
        val generation = renderGeneration
        // Snapshot published demand on main, including detail queued behind a full or another tile.
        val replacements = if (!resume) emptyList() else detailRequests.mapNotNull { (index, wanted) ->
            val base = pageImages[index]
            if (base?.wordBase?.retained != null && (index == page || index in visiblePages) &&
                index !in failedBasePages && slideRecovery[index] == wanted && needsDetail(index, wanted))
                Triple(index, wanted, base) else null
        }
        val interrupted = renderWork?.takeUnless { it.preview }?.page
        rendering.cancel()
        pausePageDetails()
        interrupted?.let { attemptedPages.remove(it) }
        val detachedWrapper = retireResidentSlide()
        if (detachedWrapper && current === owner && renderGeneration == generation && foreground && readerVisible &&
            !textMode && !sheetMode && !exportBlocksReading && zoomAnimationStart == null) {
            // One reset per matching foreground trim, even if the detached wrapper's child already expired.
            val expired = replacements.mapNotNull { (index, wanted, base) ->
                if (pageImages[index] !== base || detailRequests[index] != wanted || slideRecovery[index] != wanted ||
                    index != page && index !in visiblePages || index in failedBasePages || !needsDetail(index, wanted))
                    return@mapNotNull null
                slideRecovery.remove(index)
                attemptedPages.remove(index)
                attemptedDetails.remove(index)
                index to base.copy(slideBaseExpired = true)
            }
            if (expired.isNotEmpty()) replacePageImages(pageImages + expired)
        }
        if (resume) {
            val pending = nextPage(pageOrder(), pageBudget())
            if (pending != null && (pending == page || pending in visiblePages) || pendingVisibleDetail())
                startPageRender()
            else if (pageImages[page] != null && !previewSaved) scheduleSlideCover()
        }
    }

    private var slideDemandOwner: WordDisplayRenderer? = null
    private var slideDemandColors: Pair<Int, Int>? = null

    private var slideCoverTimer: Job? = null
    private var slideCoverIdle = false

    private fun resetSlideCover() {
        slideCoverTimer?.cancel()
        slideCoverTimer = null
        slideCoverIdle = false
    }

    private fun scheduleSlideCover() {
        if (slideCoverTimer != null || slideCoverIdle || previewSaved || documentHash == null) return
        val session = current ?: return
        val identity = documentId
        slideCoverTimer = viewModelScope.launch {
            delay(30_000)
            slideCoverTimer = null
            if (current !== session || documentId != identity || !foreground || !readerVisible ||
                textMode || sheetMode || exportBlocksReading || previewSaved) return@launch
            slideCoverIdle = true
            startPageRender()
        }
    }

    private fun recordSlideDemand(display: WordDisplayRenderer, appearance: ThemeSettings) {
        resetSlideCover()
        slideDemandOwner = display
        val colors = DocumentColors.palette(appearance)
        slideDemandColors = colors.background to colors.foreground
    }

    private fun retireResidentSlide(): Boolean {
        resetSlideCover()
        val owner = slideDemandOwner ?: return false
        slideDemandOwner = null
        slideDemandColors = null
        val retire = owner.captureSlideRetirement() ?: return false
        // The worker is already detached. A new demand enters the transport directly
        // and waits for the visual slot under its own absolute deadline.
        CloseWorker.execute { runCatching { retire() } }
        return true
    }

    init {
        application.registerComponentCallbacks(slideMemory)
        viewModelScope.launch {
            try { withContext(Dispatchers.IO) { app.smallthingz.alldoc.sources.OriginalShares.prune(getApplication()) } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                android.util.Log.w("AllDoc", "Shared original cleanup failed", failure)
                if (notice == null) notice = "Couldn’t clean up shared originals."
            }
        }
        library.setAppearance(effectivePreviewSettings)
        StateWorker.execute {
            drainStateWrites()
            val app = runCatching { appAppearanceStore.readAppearance() }.getOrElse { stateFailure(it); AppAppearance() }
            val saved = loadDefaultAppearance()
            viewModelScope.launch {
                if (appAppearanceRevision == 0L) appAppearance = app
                if (defaultRevision == 0L) { defaultSettings = saved; updateHomeAppearance() }
                if (appearanceRevision == 0L && documentHash == null) applyAppearance(saved)
            }
            runCatching { reconcileImports(); store.copySettings() to store.recentDocuments() }.onSuccess { (copies, recent) ->
                committedCopySettings = copies
                viewModelScope.launch {
                    if (copyRevision == 0L) copySettings = copies
                    copySettingsHydrated = true
                    recentHistoryInitializing = false
                    updateRecent(recent)
                    viewModelScope.launch(Dispatchers.IO) { runCatching { library.seed(recent) } }
                    refreshStorageUsage()
                }
            }.onFailure { failure ->
                stateFailure(failure)
                viewModelScope.launch {
                    recentHistoryInitializing = false
                    recentLoading = false
                }
            }
            // Main receives this after the hydrated values above, including valid fallbacks on failure.
            viewModelScope.launch { compoundSettingsReady = true; documentFontManager.refresh() }
        }
    }

    fun open(uri: Uri, password: String? = null, persistPermission: Boolean = false, mimeHint: String? = null) {
        open(uri, password, persistPermission, mimeHint, observation = null)
    }

    internal fun open(uri: Uri, password: String? = null, persistPermission: Boolean = false, mimeHint: String? = null,
        observation: ReaderTiming.Open?,
    ) {
        val request = OpenRequest(uri, persistPermission = persistPermission, mimeHint = mimeHint?.takeIf { it.length <= 128 })
        openObservedDocument(uri, request, observation) { options, signal, timing ->
            prepareSource {
                val context = getApplication<Application>()
                if (persistPermission) runCatching {
                    context.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                sources.openWithFonts(uri, options, signal, ::acquireDocumentFonts, password, mimeHint = request.mimeHint,
                    allowFontFallback = true, acquireDiagramFonts = ::acquireDiagramFonts, openObservation = timing,
                    acquirePdfFontGeneration = ::verifiedPdfFontGeneration)
            }
        }
    }

    fun openExample(example: ExampleDocument) {
        openDocument(null) { options, signal ->
            prepareSource {
                val uri = ExampleDocuments.materialize(getApplication(), example, signal)
                sources.openWithFonts(uri, options, signal, ::acquireDocumentFonts, mimeHint = example.mime, allowFontFallback = true, acquireDiagramFonts = ::acquireDiagramFonts)
            }
        }
    }

    /** A rejected incoming request still owns navigation and cancels the previous open. */
    fun rejectOpen(message: String) = openDocument(null) { _, _ -> throw java.io.IOException(message) }

    fun reopenDocument(hash: String, fallback: Uri? = null, password: String? = null, mimeHint: String? = null,
        addToRecents: Boolean = true) {
        val request = OpenRequest(fallback, hash, mimeHint = mimeHint?.takeIf { it.length <= 128 },
            addToRecents = addToRecents)
        openDocument(fallback, request) { options, signal ->
            val saved = readState { runCatching { store.get(hash) }.getOrElse {
                if (fallback == null) throw it else null
            } }
            // This is a layout-only hint. The actual reader palette still comes from restored state.
            val wordLayoutOnlyForHash = saved?.takeIf {
                val state = it.state
                state.mode == DocumentViewMode.PAGES && state.appearance.mode != ReadingMode.ORIGINAL &&
                    state.page == 0 && (state.visiblePage == null || state.visiblePage == 0) &&
                    state.viewport.zoom == 1f && !state.hideMargins
            }?.hash
            prepareSource {
                val retained = try { sources.importUri(hash, options, signal) }
                catch (failure: Exception) {
                    if (cancelled(failure, signal)) throw failure
                    null
                }
                val retainedLocations = listOfNotNull(retained?.toString(), saved?.metadata?.importUri)
                val savedFormat = saved?.let { SavedFormat(it.hash, it.title, it.metadata.mimeType) }
                val fallbackFormat = fallback?.takeIf { request.mimeHint != null }?.let {
                    SavedFormat(hash, it.lastPathSegment?.substringAfterLast('/') ?: "Document", request.mimeHint)
                }
                val locations = (retainedLocations + listOfNotNull(saved?.metadata?.sourceUri, fallback?.toString())).distinct()
                var lastFailure: Exception? = null
                var prepared: PreparedDocument? = null
                for (location in locations) {
                    signal.throwIfCanceled()
                    try {
                        val format = savedFormat.takeIf { location in retainedLocations || location == saved?.metadata?.sourceUri }
                            ?: fallbackFormat.takeIf { location == fallback?.toString() }
                        val opened = sources.openWithFonts(Uri.parse(location), options, signal, ::acquireDocumentFonts, password, format,
                            allowFontFallback = true, acquireDiagramFonts = ::acquireDiagramFonts,
                            wordLayoutOnlyForHash = wordLayoutOnlyForHash,
                            acquirePdfFontGeneration = ::verifiedPdfFontGeneration)
                        val editOrigin = saved?.metadata?.sourceUri?.takeIf {
                            opened.hash == saved?.hash && opened.hash == hash &&
                                opened.ownedImportSourceUri != null && location in retainedLocations &&
                                it != location && it != opened.importUri?.toString()
                        }
                        prepared = if (editOrigin != null) opened.copy(restoredEditOriginUri = Uri.parse(editOrigin)) else opened
                        break
                    }
                    catch (failure: Exception) {
                        if (cancelled(failure, signal) || failure is PdfPasswordException || failure is PdfPasswordUnsupportedException) throw failure
                        lastFailure = failure
                    }
                }
                if (prepared == null) {
                    prepared = sources.openRecoveredIndexedWithFonts(hash, saved?.metadata?.sizeBytes,
                        signal, ::acquireDocumentFonts, password, allowFontFallback = true,
                        acquireDiagramFonts = ::acquireDiagramFonts, wordLayoutOnlyForHash = wordLayoutOnlyForHash)
                }
                prepared ?: throw (lastFailure ?: java.io.IOException("File unavailable."))
            }
        }
    }

    fun restoreLastDocument() {
        if (restoringLastDocument) return
        restoringLastDocument = true
        val version = documentId
        val navigation = navigationRevision
        viewModelScope.launch {
            try {
                val hash = readState {
                    try { validateResume() }
                    catch (failure: Exception) { stateFailure(failure); null }
                }
                if (hash != null && version == documentId && navigation == navigationRevision && info == null && !loading) {
                    reopenDocument(hash, addToRecents = false)
                }
            } finally {
                if (version == documentId && navigation == navigationRevision) restoringLastDocument = false
            }
        }
    }

    fun cancelAutomaticResume() {
        navigationRevision++
        restoringLastDocument = false
    }

    fun retryWithPassword(password: String, identity: Long = documentId, expectedMessage: String? = error) {
        if (identity != documentId || !passwordRequired || expectedMessage == null || error != expectedMessage) return
        val request = passwordRetry ?: return
        retry(request, password)
    }

    private fun retry(request: OpenRequest, password: String? = null) {
        if (request.hash != null) reopenDocument(request.hash, request.uri, password, request.mimeHint, request.addToRecents)
        else request.uri?.let { open(it, password, request.persistPermission, request.mimeHint) }
    }

    private suspend fun prepareSource(block: () -> PreparedDocument): PreparedDocument {
        var prepared: PreparedDocument? = null
        try {
            try { withContext(Dispatchers.IO) { prepared = traceReaderStage("AllDoc.source.prepare", block) } }
            finally { withContext(NonCancellable + StateDispatcher) { traceReaderStage("AllDoc.source.reconcile") { reconcileImports() } } }
            return requireNotNull(prepared).also { prepared = null }
        } finally {
            prepared?.let { orphan -> withContext(NonCancellable + Dispatchers.IO) { orphan.close() } }
        }
    }

    /** Module-local prepared-source admission follows the same navigation, state and lease path. */
    internal fun openPreparedDocument(uri: Uri?,
        opener: suspend (CopySettings?, CancellationSignal) -> PreparedDocument) = openDocument(uri, opener = opener)

    // Existing instrumentation resolves this exact method name and three-argument signature.
    private fun openDocument(uri: Uri?, retry: OpenRequest? = null,
        opener: suspend (CopySettings?, CancellationSignal) -> PreparedDocument) {
        openObservedDocument(uri, retry, observation = null) { options, signal, _ -> opener(options, signal) }
    }

    private fun openObservedDocument(uri: Uri?, retry: OpenRequest?, observation: ReaderTiming.Open?,
        opener: suspend (CopySettings?, CancellationSignal, ReaderTiming.Open?) -> PreparedDocument) {
        recentUndoRestoration = null
        library.setActive(false)
        // Navigation already left Home. Cancel its optional recovery before the
        // next posted Home binding can compete with visible document rendering.
        setRecentPreviewsVisible(emptyList(), emptyList())
        flushDocumentState()
        openingCancelled = false
        if (app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING)
            pageBaseObservation?.invalidateScope()
        documentId++
        documentFontInteractions.clear()
        documentFontFallbackNotice = null
        fontRefreshDeferredForInteraction = false
        zoomAnimationStart = null
        val version = documentId
        library.beginObservation(version)
        passwordRetry = retry
        passwordChallenge = null
        cancelAutomaticResume()
        readerVisible = true
        saveResume(null)
        cancelWork()
        current?.retire()
        current = null
        documentFontGeneration = null
        source = uri
        documentHash = null
        currentTitle = ""
        stateAvailable = false
        lastQueuedState = null
        info = null
        workbook = null
        sheetGeometry = null
        sheetFrame = null
        clearSheetRegions()
        sheetPosition = SheetPosition()
        sheetVisibleSize = WorksheetSize.Zero
        sheetDensity = 0f
        sheetRequest = null; sheetVisibleRequest = null; sheetSafePaneHeight = null
        pendingSheet = null
        renderedSheet = null
        sheetsError = null
        outline = emptyList()
        contentsError = null
        contentsLoaded = false
        notes = DocumentNotes()
        notesLoaded = false
        notesLoadFailed = false
        metadataDiscovery = MetadataDiscovery.IDLE
        notesVisible = false
        sizeBytes = 0
        bitmap = null
        replacePageImages(emptyMap())
        pageImageRecency = emptyList()
        pageAspects = emptyMap()
        pageFraction = 0f
        horizontalPages = false
        pagePositionRevision++
        previewSaved = false
        sheetCoverDelay = 250L
        text = null
        markdown = null
        page = 0
        anchorPage = 0
        visibleReadingPage = null
        preferredTextMode = false
        textMode = false
        loading = true
        error = null
        notice = null
        opening.start { signal ->
            val timing = if (app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING)
                observation?.takeIf { it.acceptEpoch(version) } else null
            var opened: PreparedDocument? = null
            var outcome: ReaderTiming.Open.Outcome? = null
            try {
                val (options, optionsWarning) = readState {
                    try { store.copySettings() to null }
                    catch (_: Exception) { null to "Saved settings are unavailable." }
                }
                opened = traceReaderOperation("AllDoc.open.prepare") {
                    timing.measureOpenStage(ReaderTiming.Open.Phase.PREPARE, signal) { opener(options, signal, timing) }
                }
                signal.throwIfCanceled()
                val prepared = requireNotNull(opened)
                timing?.admitSource(prepared.hash)
                val documentInfo = withContext(Dispatchers.IO) {
                    val paginated = traceReaderStage("AllDoc.open.paginate") {
                        timing.measureOpenStage(ReaderTiming.Open.Phase.PAGINATE, signal) {
                            val session = prepared.session
                            val initial = session.info
                            if (initial.supportsSheets) initial else {
                                val count = session.pageCount(signal)
                                session.info.copy(pageCount = count)
                            }
                        }
                    }
                    // Both admission steps are worker-only. Keep their order without a
                    // Main round trip; retain the Job gate from the former dispatch boundary.
                    ensureActive()
                    signal.throwIfCanceled()
                    if (app.smallthingz.alldoc.BuildConfig.LIBRARY_OBSERVATION) {
                        runCatching { library.record(prepared, version, signal::throwIfCanceled) }.onFailure {
                            // Only the opt-in probe adds cancellation checks; preserve ordinary admission.
                            if (it is CancellationException || it is android.os.OperationCanceledException) throw it
                        }
                    } else runCatching { library.record(prepared) }
                    paginated
                }
                val restored = traceReaderOperation("AllDoc.open.restore.wait") {
                    timing.measureOpenStage(ReaderTiming.Open.Phase.RESTORE_WAIT, signal) {
                        readState {
                            traceReaderStage("AllDoc.open.restore") {
                                timing.measureOpenStage(ReaderTiming.Open.Phase.RESTORE, signal) {
                                    restoreState(prepared, documentInfo, retry?.addToRecents != false)
                                }
                            }
                        }
                    }
                }
                timing?.recordRestoredState(restored.available)
                signal.throwIfCanceled()
                if (version == documentId) {
                    val editSourceUri = (uri ?: prepared.sourceUri ?: prepared.importUri)?.toString()
                    val editMetadata = restored.recent.firstOrNull { it.hash == prepared.hash }?.metadata
                    val editImportUri = prepared.importUri?.toString()?.takeIf { it != editSourceUri }
                        ?: editMetadata?.importUri?.takeIf { it != editSourceUri }
                        ?: editMetadata?.sourceUri?.takeIf { it != editSourceUri }
                    current = Lease(prepared.session, prepared.snapshotFile?.let {
                        app.smallthingz.alldoc.sources.OriginalSnapshot(it, prepared.hash, prepared.sizeBytes, prepared.displayName,
                            prepared.originalMimeType ?: "application/octet-stream")
                    }, EditSourceAdmission(editSourceUri, editImportUri, prepared.ownedImportSourceUri?.toString(),
                        prepared.importUri?.toString()?.takeIf { prepared.importVerified }, prepared.restoredEditOriginUri?.toString()),
                        if (prepared.fontsUnavailable) null else prepared.fontGeneration
                            ?: (prepared.session as? DocumentFontRefreshableSession)?.documentFontGeneration,
                        fontsUnavailable = prepared.fontsUnavailable)
                    opened = null // The model now owns the session, including publication failures.
                    passwordRetry = null
                    passwordChallenge = null
                    info = documentInfo
                    documentFontGeneration = current?.fontGeneration
                    sheetResident = documentInfo.supportsSheets // The lazy Office constructor already imported its workbook.
                    source = uri ?: prepared.sourceUri ?: prepared.importUri
                    documentHash = prepared.hash
                    timing?.publishMetadata()
                    traceFirstOpenStage("AllDoc.open.publish.and.request") {
                        discardChangedPreviewModes()
                        currentTitle = restored.title
                        currentRecentVisible = restored.recentVisible
                        if (recentUndo?.hash == prepared.hash && restored.recentVisible) recentUndo = null
                        sizeBytes = prepared.sizeBytes
                        if (restored.available) updateRecent(restored.recent)
                        missingRecentHashes = missingRecentHashes - prepared.hash
                        val saved = restored.state
                        page = if (documentInfo.supportsSheets && documentInfo.pageCount == 0) saved.page else saved.page.coerceIn(0, (documentInfo.pageCount - 1).coerceAtLeast(0))
                        anchorPage = page
                        visibleReadingPage = saved.visiblePage?.takeIf { it in 0 until documentInfo.pageCount }
                        viewport = saved.viewport
                        sheetPosition = saved.sheetPosition
                        pageFraction = saved.pageFraction
                        horizontalPages = saved.horizontalPages && canPresent
                        pagePositionRevision++
                        visiblePages = page..page
                        textPosition = saved.textPosition
                        preferredTextMode = saved.mode == DocumentViewMode.TEXT && !documentInfo.windowedText && (documentInfo.textAvailable || documentInfo.reflowable)
                        textMode = preferredTextMode
                        notesVisible = saved.notesVisible && documentInfo.supportsNotes
                        hideMargins = saved.hideMargins && canHideMargins
                        settings = saved.appearance.normalized()
                        appearanceRevision++
                        stateAvailable = restored.available
                        lastQueuedState = if (restored.available) prepared.hash to saved else null
                        loading = false
                        resetDocumentFontUsage()
                        val openingWarnings = listOfNotNull(optionsWarning, prepared.retentionWarning, restored.warning).distinct()
                        val withoutFontWarning = openingWarnings.takeIf { it.isNotEmpty() }?.joinToString(" ")
                        val openingNotice = if (prepared.fontsUnavailable)
                            (openingWarnings + "Installed fonts are unavailable. Using the renderer's default fonts.").joinToString(" ")
                        else withoutFontWarning
                        notice = openingNotice
                        documentFontFallbackNotice = if (prepared.fontsUnavailable && openingNotice != null)
                            FontFallbackNotice(openingNotice, withoutFontWarning) else null
                        if (readerVisible) saveResume(prepared.hash.takeIf { restored.available })
                        if (!foreground || !readerVisible || textMode) pauseSheets()
                        if (saved.horizontalPages && documentInfo.supportsSheets && documentInfo.pageCount == 0 && !textMode)
                            choosePageView(true) // Resolve genuine print pages only when restoring Present.
                        else if (textMode || info?.continuous == true) loadText()
                        else traceFirstOpenStage("AllDoc.open.render.request") { render() }
                        traceFirstOpenStage("AllDoc.open.storage.dispatch") { refreshStorageUsage() }
                        // Inventory may have changed while this open had no current session.
                        // Reconcile against this admitted owner and its latest restored pose now.
                        // A failed registry acquisition is not retried by this same open. A later
                        // successful inventory publication or explicit Fonts retry can reconcile it.
                        if (!prepared.fontsUnavailable)
                            traceFirstOpenStage("AllDoc.open.font.reconcile") { reconcileDocumentFontGeneration() }
                    }
                    if (timing != null) outcome = ReaderTiming.Open.Outcome.COMPLETE
                } else if (timing != null) outcome = ReaderTiming.Open.Outcome.STALE
            } catch (failure: Exception) {
                val wasCancelled = cancelled(failure, signal)
                if (timing != null && wasCancelled) outcome = ReaderTiming.Open.Outcome.CANCELLED
                if (!wasCancelled && version == documentId) {
                    val displayed = message(failure)
                    passwordChallenge = if (failure is PdfPasswordException) PasswordChallenge(version, displayed) else null
                    if (failure is UnsupportedDocumentNameException && retry?.hash == null) {
                        showError(ErrorPresentation(displayed, retryOpening = false))
                    } else error = displayed
                    loading = false
                }
            } finally {
                // This terminal ends the open attempt. Orphan disposal is outside the observed stages.
                timing?.finish(if (signal.isCanceled && outcome != ReaderTiming.Open.Outcome.COMPLETE)
                    ReaderTiming.Open.Outcome.CANCELLED else outcome ?: ReaderTiming.Open.Outcome.FAILED)
                opened?.let { orphan ->
                    withContext(NonCancellable + Dispatchers.IO) {
                        try { orphan.close() }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) { android.util.Log.w("AllDoc", "Could not close an abandoned document", failure) }
                    }
                }
            }
        }
    }

    /** Called on Main after an installed-font generation is committed. Preparation uses the
     * document that is current now, not whichever document was open when a download began. */
    internal fun refreshDocumentFonts(generation: String, acquire: (CancellationSignal) -> DocumentFontSnapshot) {
        desiredDocumentFontAcquire = acquire
        if (desiredDocumentFontGeneration == generation && documentFontsRefreshing) return
        val previewChanged = desiredDocumentFontGeneration != generation
        desiredDocumentFontGeneration = generation
        if (previewChanged) {
            diagramFontPreparing.cancel()
            diagramPreparationGeneration = null
            diagramPreparationOwner = null
        }
        val diagramFonts = retainedDiagramFonts(generation)
        try { updatePreviewFontEnvironment(generation, diagramFonts) }
        finally { retireDiagramFonts(diagramFonts) }
        val revision = ++fontRefreshRevision
        fontRefreshing.cancel()
        documentFontsRefreshing = false
        fontRefreshDeferredForInteraction = false
        val owner = current?.borrow() ?: return
        val capable = owner.session as? DocumentFontRefreshableSession
        if (capable == null || loading || owner.fontGeneration == generation) {
            owner.release()
            return
        }
        if (hasDocumentFontInteraction()) {
            fontRefreshDeferredForInteraction = true
            owner.release()
            return
        }
        val identity = documentId
        documentFontsRefreshing = true
        fontRefreshing.start { signal ->
            // Assign on the worker before returning: cancelled Main delivery must not leak a
            // successfully prepared replacement or its immutable font/source leases.
            var prepared: PreparedFontSession? = null
            var replacementSession: DocumentSession? = null
            var primaryFailure: Throwable? = null
            var refreshInventoryAfter = false
            var reconcileAfterInteraction = false
            try {
                withContext(Dispatchers.IO) {
                    var fonts: DocumentFontSnapshot? = acquire(signal)
                    try {
                        signal.throwIfCanceled()
                        if (fonts?.generation != generation) throw DocumentFontGenerationChanged()
                        val transferred = requireNotNull(fonts)
                        fonts = null // The capability consumes this snapshot even if preparation fails.
                        prepared = capable.prepareFontRefresh(transferred, signal)
                    } catch (failure: Throwable) {
                        try { fonts?.close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
                        throw failure
                    }
                }
                signal.throwIfCanceled()
                val candidate = requireNotNull(prepared)
                if (identity != documentId || current !== owner || revision != fontRefreshRevision ||
                    desiredDocumentFontGeneration != generation || candidate.fontGeneration != generation) return@start
                if (hasDocumentFontInteraction()) {
                    // A selection/edit may have started while the worker prepared this layout.
                    // Retain the readable owner and close this unaccepted candidate in finally.
                    fontRefreshDeferredForInteraction = true
                    reconcileAfterInteraction = true
                    return@start
                }
                replacementSession = candidate.session
                adoptDocumentFonts(owner, candidate)
            } catch (failure: Exception) {
                primaryFailure = failure
                if (failure is DocumentFontGenerationChanged) {
                    // This inventory snapshot became stale before acquisition, not a renderer
                    // failure. A fresh ordered inventory publication selects the actual target.
                    if (identity == documentId && current === owner && revision == fontRefreshRevision)
                        refreshInventoryAfter = true
                } else if (!cancelled(failure, signal)) {
                    android.util.Log.w("AllDoc", "Document font refresh failed", failure)
                    if (identity == documentId && revision == fontRefreshRevision) {
                        if (current === owner) notice = "Could not apply document fonts. The current document is unchanged."
                        else if (replacementSession != null && current?.session === replacementSession)
                            notice = "Document fonts were applied, but the view could not refresh. Reopen the document to retry."
                    }
                }
            } catch (failure: OutOfMemoryError) {
                primaryFailure = failure
                if (!signal.isCanceled) {
                    android.util.Log.w("AllDoc", "Not enough memory for document font refresh", failure)
                    if (identity == documentId && revision == fontRefreshRevision) {
                        if (current === owner) notice = "Not enough memory to apply document fonts. The current document is unchanged."
                        else if (replacementSession != null && current?.session === replacementSession)
                            notice = "Document fonts were applied, but there was not enough memory to refresh the view. Reopen the document to retry."
                    }
                }
            } finally {
                try {
                    try { withContext(NonCancellable + Dispatchers.IO) { prepared?.close() } }
                    catch (closing: Throwable) {
                        val original = primaryFailure
                        if (original != null) original.addSuppressed(closing)
                        android.util.Log.w("AllDoc", "Could not close an unused document font session", original ?: closing)
                    }
                } finally {
                    try { owner.release() }
                    finally {
                        if (revision == fontRefreshRevision) {
                            documentFontsRefreshing = false
                            // The unchanged-generation reconciliation callback must see a settled
                            // operation, rather than being mistaken for duplicate in-flight work.
                            if (refreshInventoryAfter) documentFontManager.refresh()
                            else if (reconcileAfterInteraction) reconcileDeferredDocumentFonts()
                        }
                    }
                }
            }
        }
    }

    /** Retire layout-dependent work without a new navigation/document identity. Existing
     * export/print leases keep the previous backend, source and font snapshot until done. */
    private fun adoptDocumentFonts(previous: Lease, candidate: PreparedFontSession) {
        check(current === previous && !hasDocumentFontInteraction())
        // Allocate while the candidate still owns the backend, including allocation failure.
        val replacement = Lease(candidate.session, previous.original, previous.editSource, candidate.fontGeneration)
        // Retire old geometry/metadata work while pauseSheets still borrows the old backend.
        pauseMetadata()
        pauseSelection(clear = true)
        pauseSheets()
        stopTextExtraction()
        rendering.cancel()
        pausePageDetails(clear = true)
        retireResidentSlide()
        candidate.takeSession() // Non-allocating ownership commit; current is updated immediately.
        current = replacement
        previous.retire()
        info = candidate.info
        documentFontGeneration = candidate.fontGeneration
        if (previous.fontsUnavailable) {
            val ownedNotice = documentFontFallbackNotice
            documentFontFallbackNotice = null
            if (ownedNotice != null && notice == ownedNotice.published) notice = ownedNotice.remainder
        }
        resetDocumentFontUsage()
        contentsLoaded = false
        contentsError = null
        outline = emptyList()
        notesLoaded = false
        notesLoadFailed = false
        notes = DocumentNotes()
        bitmap = null
        pageAspects = emptyMap()
        workbook = null
        sheetGeometry = null
        sheetFrame = null
        renderedSheet = null
        pendingSheet = null
        sheetsError = null
        if (errorPresentation is WorksheetMemoryFailure) error = null
        clearSheetRegions()
        sheetResident = candidate.info.supportsSheets
        sheetSelectionRevision++
        previewSaved = false
        // Original-layout readers currently persist a page/fraction, not a paragraph ID.
        // Preserve the latest pose, clamping only an index removed by repagination.
        visibleReadingPage = visibleReadingPage?.takeIf { it in 0 until candidate.info.pageCount }
        if (!candidate.info.supportsSheets || candidate.info.pageCount > 0) {
            val last = (candidate.info.pageCount - 1).coerceAtLeast(0)
            page = page.coerceIn(0, last)
            anchorPage = anchorPage.coerceIn(0, last)
            val first = visiblePages.first.coerceIn(0, last)
            visiblePages = first..visiblePages.last.coerceIn(first, last)
        }
        pagePositionRevision++
        // Source/hash, drafts, text/Markdown, query, TextPosition and current viewport stay.
        render()
        if (textMode || candidate.info.continuous) loadText()
        if (!foreground || !readerVisible || textMode) pauseSheets()
        if (text != null || bitmap != null) discoverMetadata()
    }

    private fun resetDocumentFontUsage() {
        fontUsageRevision++
        fontUsageReading.cancel()
        val owner = current
        if (owner == null || info == null) { documentFontManager.bindDocument(null); return }
        val supported = owner.session is DocumentFontReportingSession
        documentFontManager.bindDocument(DocumentFontDocumentState(
            "$documentId:${owner.fontGeneration ?: "builtin"}:$fontUsageRevision", currentTitle,
            if (owner.fontsUnavailable) DocumentFontReportStatus.UNAVAILABLE
                else if (supported) DocumentFontReportStatus.PENDING else DocumentFontReportStatus.UNSUPPORTED,
            detail = if (owner.fontsUnavailable) "Installed fonts could not be loaded. This document uses the renderer's default fonts; retry in Fonts."
                else if (supported) "Read a page to inspect its observed primary font choices."
                else "This renderer does not report document font usage."))
    }

    private fun preferredFontReportPage(): Int = visibleReadingPage ?: page

    /** Read only the renderer's already-produced observation; this never starts another layout.
     * The report carries its actual requested page and explicitly limited primary-face scope. */
    private fun requestDocumentFontUsage() {
        val owner = current?.borrow() ?: return
        val reporter = owner.session as? DocumentFontReportingSession
        val generation = owner.fontGeneration
        if (reporter == null || generation == null) { owner.release(); return }
        val identity = documentId
        val revision = ++fontUsageRevision
        val preferredPage = preferredFontReportPage()
        val rendering = renderGeneration
        val preferredImage = pageImages[preferredPage]
        val retainedUsage = preferredImage?.fontUsage?.takeIf { it.page == preferredPage && it.generation == generation }
        val title = currentTitle
        val slides = authoredSlides
        val reportId = "$identity:$generation:$revision"
        fun currentReport() = identity == documentId && current === owner &&
            revision == fontUsageRevision && owner.fontGeneration == generation &&
            preferredPage == preferredFontReportPage() && rendering == renderGeneration
        fun currentImageEvidence(): Boolean {
            val image = pageImages[preferredPage]
            return image?.bitmap === preferredImage?.bitmap && image?.fontUsage === preferredImage?.fontUsage
        }
        fontUsageReading.start { signal ->
            try {
                val usage = retainedUsage ?: withContext(Dispatchers.IO) { reporter.documentFontUsage(preferredPage, signal) }
                signal.throwIfCanceled()
                val mapped = if (usage == null || usage.generation != generation) null else withContext(Dispatchers.Default) {
                    documentFontReport(usage, reportId, title, authoredSlides = slides, preferredPage = preferredPage)
                }
                signal.throwIfCanceled()
                if (currentReport()) {
                    if (mapped == null || !currentImageEvidence()) {
                        documentFontManager.bindDocument(DocumentFontDocumentState(reportId, currentTitle,
                            DocumentFontReportStatus.UNAVAILABLE,
                            detail = if (mapped == null) "This layout has not reported font usage for its current font generation."
                                else "Font usage could not be read for this layout."))
                    } else {
                        val (report, requests) = mapped
                        documentFontManager.bindDocument(report, requests)
                    }
                }
            } catch (failure: Exception) {
                if (!cancelled(failure, signal) && currentReport()) {
                    android.util.Log.w("AllDoc", "Could not read document font usage", failure)
                    documentFontManager.bindDocument(DocumentFontDocumentState(reportId, currentTitle,
                        DocumentFontReportStatus.UNAVAILABLE, detail = "Font usage could not be read for this layout."))
                }
            } catch (_: OutOfMemoryError) {
                if (!signal.isCanceled && currentReport()) documentFontManager.bindDocument(
                    DocumentFontDocumentState(reportId, currentTitle, DocumentFontReportStatus.UNAVAILABLE,
                        detail = "Not enough memory to read font usage for this layout."))
            } finally { owner.release() }
        }
    }

    /** Restore the cancelled home state without replaying its URI or the Activity's intent. */
    internal fun restoreCancelledOpen(uri: Uri?) {
        source = uri
        openingCancelled = true
        passwordRetry = null
        passwordChallenge = null
        readerVisible = false
    }

    fun cancelLoading(identity: Long = documentId) {
        if (identity != documentId || !loading) return
        openingCancelled = true
        passwordRetry = null
        passwordChallenge = null
        if (app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING)
            pageBaseObservation?.invalidateScope()
        documentId++
        documentFontInteractions.clear()
        documentFontFallbackNotice = null
        fontRefreshDeferredForInteraction = false
        library.beginObservation(documentId)
        opening.cancel()
        loading = false
        readerVisible = false
        saveResume(null)
        notice = "Opening cancelled."
    }

    fun showReader(visible: Boolean, identity: Long = documentId): Boolean {
        if (identity != documentId || visible && info == null && !loading) return false
        if (!visible) {
            shareCancellation?.cancel(); passwordRetry = null; passwordChallenge = null; refreshRecentDocuments()
        }
        navigationRevision++
        recentUndoRestoration = null
        if (!visible && loading) {
            cancelLoading(identity)
            return true
        }
        if (readerVisible == visible) {
            if (!visible) saveResume(null)
            return true
        }
        readerVisible = visible
        if (visible) {
            library.setActive(false)
            startPageRender()
            if (textMode || info?.continuous == true) loadText()
            if (bitmap != null || text != null || sheetFrame != null) discoverMetadata()
        } else {
            rendering.cancel(); pausePageDetails(); attemptedPages.clear(); pageLoading = false
            retireResidentSlide()
            pauseSelection()
            stopTextExtraction()
            pauseMetadata()
            pauseSheets()
        }
        flushDocumentState()
        saveResume(if (visible && stateAvailable) documentHash else null)
        return true
    }

    fun updateViewport(value: ViewportState, identity: Long = documentId) {
        if (identity != documentId || info == null) return
        val previous = viewport
        viewport = value.normalized()
        if (rasterTargetChanged(previous, viewport) &&
            !textMode && info?.continuous != true && zoomAnimationStart == null) refinePages()
    }
    fun setZoomAnimation(active: Boolean, identity: Long = documentId) {
        if (identity != documentId || info == null) return
        if (active) {
            if (zoomAnimationStart == null) { zoomAnimationStart = viewport; pausePageDetails() }
        } else {
            val start = zoomAnimationStart ?: return
            zoomAnimationStart = null
            if (rasterTargetChanged(start, viewport))
                refinePages()
            else startPageRender()
        }
    }
    fun updateTextPosition(value: TextPosition, identity: Long = documentId) {
        if (identity == documentId && info != null) textPosition = value.normalized()
    }
    fun setTextMode(value: Boolean, identity: Long = documentId, retainRaster: Boolean = false) {
        if (identity != documentId) return
        val next = value && info?.let { !it.windowedText && (it.textAvailable || it.reflowable) } == true
        if (textMode == next) return
        if (preparingPrint) pauseSheets()
        printLayout.cancel()
        preparingPrint = false
        textMode = next
        if (next) pauseSelection()
        if (retainRaster && info?.let { !it.continuous && !it.supportsSheets && it.pageCount > 0 } == true) {
            // Temporary Search keeps only the current page. Real appearance/document changes
            // still clear these caches through render(); canceled work cannot publish across generations.
            pausePageDetails()
            replacePageImages(pageImages.filterKeys { it == page })
            pageDetails = pageDetails.filterKeys { it in pageImages }
            detailRequests = detailRequests.filterKeys { it == page }
            attemptedDetails.clear()
            failedDetails = emptyMap()
            refinePages()
        } else render()
        if (next) retireResidentSlide()
        if (next || info?.continuous == true) { bitmap = null; loadText() } else stopTextExtraction()
        flushDocumentState()
    }

    /** Capture the hash and values together; later document changes cannot redirect this write. */
    fun flushDocumentState() {
        // Native motion publishes its live pose without rebuilding the reader each frame.
        // Settlement/background flush makes non-viewport consumers observe the final position.
        publishSheetPosition()
        val hash = documentHash ?: return
        if (!stateAvailable) return
        val snapshot = DocumentState(anchorPage, viewport, textPosition,
            if (preferredTextMode) DocumentViewMode.TEXT else DocumentViewMode.PAGES,
            settings, hideMargins, pageFraction, horizontalPages, notesVisible, sheetPosition,
            visiblePage = visibleReadingPage?.takeIf { it in 0 until (info?.pageCount ?: 0) }).normalized()
        val queued = hash to snapshot
        if (lastQueuedState == queued) return
        lastQueuedState = queued
        recentCandidates = recentCandidates.map { if (it.hash == hash) it.copy(state = snapshot) else it }
        recentDocuments = recentDocuments.map { if (it.hash == hash) it.copy(state = snapshot) else it }
        enqueueStateWrite("document:$hash") {
            try {
                check(store.saveState(hash, snapshot)) { "Reading history unavailable." }
            } catch (failure: Exception) {
                viewModelScope.launch { if (lastQueuedState == queued) lastQueuedState = null }
                stateFailure(failure)
            }
        }
    }

    fun updateCopySettings(value: CopySettings) {
        if (copySettings != value) invalidateCopyUsage()
        if (copySettings.treeUri != value.treeUri) ++locationRevision
        val revision = ++copyRevision
        copySettings = value
        enqueueStateWrite("copies") {
            try {
                store.saveCopySettings(value)
                committedCopySettings = value
                viewModelScope.launch { if (copyRevision == revision) refreshStorageUsage() }
            } catch (failure: Exception) {
                val restored = runCatching { store.copySettings() }.getOrDefault(committedCopySettings)
                committedCopySettings = restored
                viewModelScope.launch {
                    if (copyRevision == revision) {
                        invalidateCopyUsage()
                        copySettings = restored
                    }
                }
                stateFailure(failure)
            }
        }
    }

    fun useStorageFolder(uri: Uri) {
        val revision = ++locationRevision
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver.takePersistableUriPermission(uri,
                        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                }
                // A restored picker result can precede startup preference hydration.
                changes.map { compoundSettingsReady }.first { it }
                if (locationRevision == revision) updateCopySettings(copySettings.copy(treeUri = uri.toString()))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (locationRevision == revision) error = "Could not use that folder. ${message(failure)}"
            }
        }
    }

    private fun invalidateCopyUsage() {
        if (copyUsageState == CopyUsageState.CURRENT) copyUsageState = CopyUsageState.STALE
    }

    private var refreshStorageAgain = false
    fun refreshStorageUsage() {
        invalidateCopyUsage()
        if (storageBusy) { refreshStorageAgain = true; return }
        storageBusy = true
        viewModelScope.launch {
            val warnings = linkedSetOf<String>()
            try {
                val options = readState { store.copySettings() }
                val existing = withContext(NonCancellable + StateDispatcher) { traceReaderStage("AllDoc.source.reconcile") { reconcileImports() } }
                if (existing != null) {
                    warnings += existing
                    // A failed reference write forbids more deletion, not truthful usage observation.
                    val observed = withContext(Dispatchers.IO) { sources.observeStatus(options) }
                    if (copySettings == options) {
                        copyUsageBytes = observed.bytes
                        copyUsageCount = observed.count
                        storageLabel = observed.location
                        copyUsageState = CopyUsageState.CURRENT
                    } else refreshStorageAgain = true
                    storageWarning = existing
                    return@launch
                }
                do {
                    if (copySettings != options) { refreshStorageAgain = true; break }
                    var status: app.smallthingz.alldoc.sources.CopyStatus? = null
                    var references: String? = null
                    try { withContext(Dispatchers.IO) { status = sources.status(options) } }
                    finally {
                        // Receipt acknowledgement is a durability boundary, including on cancellation.
                        references = withContext(NonCancellable + StateDispatcher) { traceReaderStage("AllDoc.source.reconcile") { reconcileImports() } }
                        references?.let(warnings::add)
                    }
                    val completed = requireNotNull(status)
                    completed.warning?.let(warnings::add)
                    if (copySettings != options) { refreshStorageAgain = true; break }
                    copyUsageBytes = completed.bytes
                    copyUsageCount = completed.count
                    storageLabel = completed.location
                    copyUsageState = CopyUsageState.CURRENT
                    storageWarning = warnings.takeIf { it.isNotEmpty() }?.joinToString(" ")
                    if (references != null) break
                    if (!isActive) throw CancellationException("Storage trimming cancelled")
                } while (completed.trimPending)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                invalidateCopyUsage()
                warnings += message(failure)
                storageWarning = warnings.joinToString(" ")
            }
            finally {
                if (!isActive) invalidateCopyUsage()
                storageBusy = false
                if (refreshStorageAgain) { refreshStorageAgain = false; refreshStorageUsage() }
            }
        }
    }

    fun clearRetainedCopies() {
        if (storageBusy) return
        invalidateCopyUsage()
        storageBusy = true
        viewModelScope.launch {
            try {
                val warnings = linkedSetOf<String>()
                val existing = withContext(NonCancellable + StateDispatcher) { traceReaderStage("AllDoc.source.reconcile") { reconcileImports() } }
                existing?.let(warnings::add)
                if (existing == null) {
                    var after: String? = null
                    do {
                        var change: app.smallthingz.alldoc.sources.CopyChange? = null
                        var references: String? = null
                        try { withContext(Dispatchers.IO) { change = sources.clear(after) } }
                        finally {
                            // A cancelled caller still commits reference invalidations for its durable batch.
                            references = withContext(NonCancellable + StateDispatcher) { traceReaderStage("AllDoc.source.reconcile") { reconcileImports() } }
                            references?.let(warnings::add)
                        }
                        val completed = requireNotNull(change)
                        completed.warning?.let(warnings::add)
                        if (references != null) break // Do not fill the receipt journal after a failed reconciliation.
                        after = completed.continuation
                        if (!isActive) throw CancellationException("Storage clearing cancelled")
                    } while (after != null)
                }
                withContext(Dispatchers.IO) {
                    try { previews.clear() }
                    catch (_: OutOfMemoryError) {
                        warnings += "Previews could not be cleared."
                    }
                }
                recentPreviews = emptyMap()
                recentPreviewKeys.clear()
                updateRecent(readState { store.recentDocuments() })
                notice = warnings.takeIf { it.isNotEmpty() }?.joinToString(" ")
                    ?: "Retained copies cleared. Reading positions were kept."
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = message(failure) }
            finally {
                storageBusy = false
                refreshStorageAgain = false
                refreshStorageUsage()
            }
        }
    }

    private fun preferences() = getApplication<Application>().getSharedPreferences("reader", 0)
    // StateWorker may drain an early preference write before the model's initialization read.
    private fun loadDefaultAppearance(): ThemeSettings {
        if (!defaultLoaded) {
            defaultAppearance = runCatching {
                val saved = preferences()
                val mode = ReadingMode.valueOf(saved.getString("mode", "SYSTEM")!!)
                val hasSavedAppearance = saved.contains("mode") || saved.contains("imageTreatment") ||
                    saved.contains("paperRoughness") || saved.contains("paper") || saved.contains("tint")
                // Older preferences without a roughness key mean zero, not the new-value default.
                val roughness = saved.getInt("paperRoughness", if (hasSavedAppearance) 0 else 20)
                ThemeSettings(mode,
                    when {
                        saved.contains("imageTreatment") -> ImageTreatment.valueOf(saved.getString("imageTreatment", "AUTO")!!)
                        else -> ImageTreatment.AUTO
                    }, roughness,
                    saved.getBoolean("paper", mode == ReadingMode.SEPIA),
                    saved.getBoolean("tint", mode == ReadingMode.SEPIA)).normalized()
            }.getOrDefault(ThemeSettings(ReadingMode.SYSTEM, paperRoughness = 0))
            defaultLoaded = true
        }
        return defaultAppearance
    }
    private suspend fun <T> readState(block: () -> T): T = orderedStateRead(block)
    // Commit conditional invalidations before acknowledging durable, versioned receipts.
    private fun reconcileImports(): String? {
        var failure: Exception? = null
        try {
            sources.pendingEvictions().chunked(1000).forEach { batch ->
                store.clearMatchingImports(batch.map { it.hash to it.importUri })
                batch.forEach { library.removeLocation(it.importUri, it.hash) }
                sources.acknowledgeEvictions(batch.map { it.id })
            }
        } catch (error: Exception) { failure = error }
        // Deleted copies must not remain cold-resume targets even if reference cleanup failed.
        try { validateResume() } catch (error: Exception) { if (failure == null) failure = error }
        return failure?.let {
            "Saved copies could not be refreshed."
        }?.also { warning -> viewModelScope.launch { storageWarning = warning } }
    }

    private data class RestoredState(val title: String, val state: DocumentState,
        val recent: List<StoredDocument>, val available: Boolean, val warning: String?, val recentVisible: Boolean = true)

    private fun restoreState(prepared: PreparedDocument, documentInfo: DocumentInfo, addToRecents: Boolean): RestoredState {
        val initial = DocumentState(appearance = defaultAppearance,
            horizontalPages = prepared.session.info.fidelity == "DIAGRAM")
        var warning: String? = null
        val imported = try { sources.importUri(prepared.hash)?.toString() }
        catch (_: Exception) { warning = "Saved copies are unavailable."; null }
        return try {
            val metadata = DocumentMetadata(prepared.displayName, prepared.session.info.mimeType, prepared.sizeBytes,
                prepared.sourceUri?.toString(), imported)
            val saved = store.open(prepared.hash, metadata, initial, addToRecents)
            // Reuse the count already obtained by this successful natural open. Text fallbacks,
            // reflowable documents and worksheets have no stable authored-page progress denominator.
            val fixedCount = if (documentInfo.reflowable || documentInfo.continuous || documentInfo.supportsSheets) 0
                else documentInfo.pageCount
            val observed = try {
                store.recordFixedPageTotal(prepared.hash, saved.lastOpenedAt, documentInfo.format,
                    documentInfo.mimeType, documentInfo.fidelity, fixedCount)
            } catch (_: Exception) { false }
            if (!observed) {
                // Keep the accepted reading pose, but do not write this session's positions after
                // a failed/stale qualification: an older fixed total could otherwise label text pages.
                return RestoredState(saved.title, saved.state, emptyList(), false,
                    listOfNotNull(warning, "Reading position and progress could not be saved.").joinToString(" "),
                    saved.recentVisible)
            }
            RestoredState(saved.title, saved.state, store.recentDocuments(), true, warning, saved.recentVisible)
        } catch (_: Exception) {
            RestoredState(prepared.displayName, initial, emptyList(), false,
                "Reading position could not be saved.", recentVisible = addToRecents)
        }
    }
    // StateWorker owns validation and publication together, preserving switch/Home ordering.
    private fun resumeTarget(hash: String?): String? {
        if (hash == null) return null
        val saved = store.get(hash) ?: return null
        val metadata = saved.metadata
        if (!DocumentProbe.supportedHistory(saved.title, metadata.mimeType)) return null
        if (metadata.sourceUri != null || sources.importUri(hash) != null) return hash
        val imported = metadata.importUri ?: return null
        return hash.takeUnless { sources.hasPendingEviction(hash, imported) }
    }
    private fun commitResume(hash: String?) {
        val preferences = preferences()
        val previous = preferences.getString("activeDocument", null)
        if (previous != hash && !runCatching { preferences.edit().putString("activeDocument", hash).commit() }.getOrDefault(false)) {
            // commit() changes the memory map even when its disk write fails. Restore it so
            // the next request for this same target still attempts persistence.
            runCatching { preferences.edit().putString("activeDocument", previous).commit() }
            error("Could not save the active document.")
        }
    }
    private fun validateResume(): String? = resumeTarget(preferences().getString("activeDocument", null))
        .also(::commitResume)
    private fun saveResume(hash: String?) {
        enqueueStateWrite("resume") {
            try { commitResume(resumeTarget(hash)) }
            catch (failure: Exception) { stateFailure(failure) }
        }
    }

    private fun stateFailure(failure: Throwable) {
        android.util.Log.w("AllDoc", "Could not save document state", failure)
        viewModelScope.launch { notice = "Reading settings could not be saved." }
    }

    fun goToPage(index: Int, identity: Long = documentId, fromPageControl: Boolean = false) {
        if (identity != documentId || index !in 0 until (info?.pageCount ?: 0)) return
        page = index
        if (missingVisiblePage(index)) attemptedPages.remove(index)
        anchorPage = index
        pageFraction = 0f
        pagePositionRevision++
        if (fromPageControl && authoredSlides) jumpRevision = pagePositionRevision
        viewport = viewport.copy(centerX = .5f, centerY = .5f)
        requestVisiblePages(index..index)
        syncPage()
        flushDocumentState()
    }

    fun updatePagePosition(index: Int, fraction: Float, identity: Long = documentId) {
        if (identity != documentId || index !in 0 until (info?.pageCount ?: 0)) return
        anchorPage = index
        pageFraction = fraction.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
    }

    fun updateCurrentPage(index: Int, identity: Long = documentId, displayed: Boolean = true) {
        if (identity != documentId || index !in 0 until (info?.pageCount ?: 0)) return
        if (page == index && (!displayed || textMode || visibleReadingPage == index)) return
        val demand = ++pageDemandRevision
        recordDisplayedPage(index, displayed)
        if (identity != documentId || demand != pageDemandRevision || !updateReadingPage(index)) return
        syncPage()
        startPageRender()
    }

    private fun recordDisplayedPage(index: Int, displayed: Boolean) {
        if (displayed && !textMode && visibleReadingPage != index) {
            visibleReadingPage = index
            requestDocumentFontUsage()
        }
    }

    private fun updateReadingPage(index: Int): Boolean {
        if (page == index) return false
        page = index
        attemptedPages.clear()
        return true
    }

    fun setHorizontalPages(value: Boolean, identity: Long = documentId) {
        if (identity != documentId || horizontalPages == value) return
        choosePageView(value, identity)
    }

    fun chooseTextView(identity: Long = documentId) {
        if (identity != documentId || loading || info?.let { !it.windowedText && (it.textAvailable || it.reflowable) } != true) return
        preferredTextMode = true
        setTextMode(true, identity)
        flushDocumentState()
    }

    fun choosePageView(horizontal: Boolean, identity: Long = documentId) {
        if (identity != documentId || info == null || loading) return
        if (horizontal && !canPresent) return
        if (horizontal && info?.supportsSheets == true && info?.pageCount == 0) {
            if (!foreground || !readerVisible) { horizontalPages = true; return }
            if (preparingPrint) return
            horizontalPages = false // Keep the grid usable if explicit print layout fails.
            pauseSheets()
            val owner = current?.borrow() ?: return
            val version = documentId
            val generation = sheetGeneration
            preparingPrint = true
            sheetsLoading = true
            printLayout.start { signal ->
                try {
                    sheetPause?.await()
                    val value = withContext(Dispatchers.IO) { owner.session.printInfo(signal) }
                    signal.throwIfCanceled()
                    check(value.pageCount > 0) { "Print layout unavailable" }
                    if (version == documentId && generation == sheetGeneration && foreground && readerVisible) {
                        info = value.copy(warnings = (value.warnings + workbook?.warnings.orEmpty()).distinct())
                        page = page.coerceIn(0, value.pageCount - 1)
                        anchorPage = anchorPage.coerceIn(0, value.pageCount - 1)
                        visiblePages = page..page
                        preparingPrint = false
                        choosePageView(true, version)
                    }
                } catch (failure: Exception) {
                    if (!cancelled(failure, signal) && version == documentId && generation == sheetGeneration) notice = message(failure)
                } finally {
                    owner.release()
                    if (version == documentId && generation == sheetGeneration) {
                        preparingPrint = false
                        sheetsLoading = false
                        startPageRender()
                    }
                }
            }
            return
        }
        // Normal and Present use the same raster pixels; changing their layout must not blank them.
        val retainPages = !textMode && info?.let { !it.continuous && !it.supportsSheets && it.pageCount > 0 } == true
        if (preparingPrint) pauseSheets()
        printLayout.cancel()
        preparingPrint = false
        preferredTextMode = false
        horizontalPages = horizontal
        if (textMode) { textMode = false; stopTextExtraction() }
        if (retainPages) refinePages() else render()
        flushDocumentState()
    }

    fun setNotesVisible(value: Boolean, identity: Long = documentId) {
        if (identity != documentId || info == null || loading) return
        val next = value && info?.supportsNotes == true
        if (notesVisible == next) return
        notesVisible = next
        if (next) loadNotes(identity)
        flushDocumentState()
    }

    private fun updateHomeAppearance() {
        val appearance = effectivePreviewSettings
        library.setAppearance(appearance)
        if (previews.setAppearance(appearance)) {
            recentPreviews = emptyMap()
            recentPreviewKeys.clear()
            if (foreground) recentPreviewHashes.forEach(::requestRecentPreview)
        }
    }

    fun setSystemDark(value: Boolean) {
        if (darkSystemTheme == value) return
        darkSystemTheme = value
        updateHomeAppearance()
        if (settings.mode == ReadingMode.SYSTEM) { bitmap = null; render() }
    }

    fun setHideMargins(value: Boolean, identity: Long = documentId) {
        if (identity != documentId || !canHideMargins || hideMargins == value) return
        hideMargins = value
        pageAspects = emptyMap()
        viewport = ViewportState(rotation = viewport.rotation)
        bitmap = null
        render()
        flushDocumentState()
    }

    private fun pauseMetadata() {
        pauseSelection()
        outlining.cancel()
        annotating.cancel()
        contentsLoading = false
        notesLoading = false
        metadataDiscovery = MetadataDiscovery.IDLE
    }

    private fun discoverMetadata(waitForBases: Boolean = true) {
        if (metadataDiscovery == MetadataDiscovery.STARTED || !foreground || !readerVisible ||
            info == null || textLoading || exportBlocksReading) return
        // A restored open Notes pane already represents user intent. Otherwise let missing
        // visible PDF bases use the same worker slot before automatic outline/notes scans.
        if (waitForBases && !textMode && !notesVisible && info?.mimeType == "application/pdf" &&
            effectiveSettings.mode != ReadingMode.ORIGINAL && current?.session?.pdfReaderDisplay != null) {
            val active = renderWork?.takeUnless { it.preview || it.signal.isCanceled }?.page
            if (pageOrder().any { index ->
                    (index == page || index in visiblePages) && missingVisiblePage(index) &&
                        (index == active || index !in attemptedPages)
                }) {
                metadataDiscovery = MetadataDiscovery.WAITING_FOR_VISIBLE_BASE
                return
            }
        }
        metadataDiscovery = MetadataDiscovery.STARTED
        if (info?.supportsOutline == true && contentsError == null) loadContents()
        loadNotes()
    }

    private fun recheckDeferredMetadata(waitForBases: Boolean = true) {
        if (metadataDiscovery == MetadataDiscovery.WAITING_FOR_VISIBLE_BASE) discoverMetadata(waitForBases)
    }

    fun loadContents(identity: Long = documentId) {
        if (identity != documentId || !foreground || !readerVisible || contentsLoaded || contentsLoading) return
        val owner = current?.borrow() ?: return
        contentsError = null
        contentsLoading = true
        outlining.start { signal ->
            try {
                val entries = withContext(Dispatchers.IO) { owner.session.outline(signal) }
                signal.throwIfCanceled()
                if (identity == documentId) { outline = entries; contentsLoaded = true }
            } catch (failure: Exception) {
                if (!cancelled(failure, signal) && identity == documentId) contentsError = message(failure)
            } catch (_: OutOfMemoryError) {
                if (!signal.isCanceled && identity == documentId) contentsError = "Not enough memory to load contents."
            } finally {
                if (identity == documentId && !signal.isCanceled) contentsLoading = false
                owner.release()
            }
        }
    }

    fun loadNotes(identity: Long = documentId) {
        if (identity != documentId || !foreground || !readerVisible || notesLoaded || notesLoading || info?.supportsNotes != true) return
        val owner = current?.borrow() ?: return
        notesLoading = true
        annotating.start { signal ->
            try {
                val result = withContext(Dispatchers.IO) { owner.session.notes(signal) }
                signal.throwIfCanceled()
                if (identity == documentId) { notes = result; notesLoaded = true; notesLoadFailed = false }
            } catch (_: OutOfMemoryError) {
                if (!signal.isCanceled && identity == documentId) {
                    notesLoaded = false
                    notesLoadFailed = true
                    notes = DocumentNotes(warnings = listOf("Not enough memory to load notes."))
                }
            } catch (failure: Exception) {
                if (!cancelled(failure, signal) && identity == documentId) {
                    notesLoaded = false
                    notesLoadFailed = true
                    notes = DocumentNotes(warnings = listOf("Notes could not be loaded: ${message(failure)}"))
                }
            } finally {
                if (identity == documentId && !signal.isCanceled) notesLoading = false
                owner.release()
            }
        }
    }

    internal fun createPrintAdapter(identity: Long = documentId): DocumentPrintAdapter? {
        if (identity != documentId || loading) return null
        val owner = current?.borrow() ?: return null
        pauseSheets()
        return DocumentPrintAdapter(owner.session, currentTitle.ifBlank { "Document" }) {
            owner.release()
            startPageRender()
        }
    }

    fun setRenderWidth(width: Int) {
        if (width <= 0) return
        val next = width.coerceIn(720, 1600)
        if (next == renderWidth) return
        renderWidth = next
        refinePages()
    }

    private fun refinePages() {
        // Size and zoom changes keep the published page while background detail is replaced.
        if (app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING)
            pageBaseObservation?.invalidateScope()
        renderGeneration++
        rendering.cancel()
        attemptedPages.clear()
        failedBasePages = emptySet()
        syncPage()
        startPageRender()
    }

    fun updateAppTheme(value: AppTheme) = updateAppAppearance(
        appAppearance.copy(theme = value), changeTheme = true, changePaper = false, changeTint = false)

    fun updateAppAppearance(value: AppAppearance) {
        val previous = appAppearance
        // A same-value whole snapshot is still an explicit choice during startup hydration.
        val all = value == previous
        updateAppAppearance(value, all || value.theme != previous.theme,
            all || value.paper != previous.paper, all || value.tint != previous.tint)
    }

    private fun updateAppAppearance(value: AppAppearance, changeTheme: Boolean, changePaper: Boolean, changeTint: Boolean) {
        val previous = appAppearance
        val revision = ++appAppearanceRevision
        appAppearance = value
        // Independent field intents must not replace one another before the read barrier drains them.
        enqueueStateWrite("app-appearance-${AppAppearanceWriteSequence.incrementAndGet()}") {
            var restored = previous
            try {
                val committed = appAppearanceStore.updateAppearance { current ->
                    restored = current
                    current.copy(theme = if (changeTheme) value.theme else current.theme,
                        paper = if (changePaper) value.paper else current.paper,
                        tint = if (changeTint) value.tint else current.tint)
                }
                viewModelScope.launch { if (appAppearanceRevision == revision) appAppearance = committed }
            } catch (failure: Exception) {
                // Conditional rollback may preserve newer external fields; reconcile without another write.
                val current = try { appAppearanceStore.currentAppearance() }
                catch (readFailure: Exception) { failure.addSuppressed(readFailure); restored }
                viewModelScope.launch { if (appAppearanceRevision == revision) appAppearance = current }
                stateFailure(failure)
            }
        }
    }

    fun setAppearance(requested: ThemeSettings, identity: Long = documentId) {
        if (identity != documentId || loading) return
        val value = requested.normalized()
        val revision = ++appearanceRevision
        if (readerVisible && documentHash != null) {
            applyAppearance(value)
            flushDocumentState()
            return
        }
        val globalRevision = ++defaultRevision
        defaultSettings = value
        updateHomeAppearance()
        if (documentHash == null) applyAppearance(value)
        enqueueStateWrite("appearance") {
            val restored = loadDefaultAppearance()
            val saved = runCatching {
                getApplication<Application>().getSharedPreferences("reader", 0).edit()
                    .putString("mode", value.mode.name).putString("imageTreatment", value.imageTreatment.name)
                    .putInt("paperRoughness", value.paperRoughness)
                    .putBoolean("paper", value.paper).putBoolean("tint", value.tint).commit()
            }.getOrDefault(false)
            if (saved) defaultAppearance = value
            else {
                // Restore the shared preference map as well as these controls. A fresh model
                // must not reload a value whose disk write failed; newer writes run after this.
                runCatching { preferences().edit().putString("mode", restored.mode.name)
                    .putString("imageTreatment", restored.imageTreatment.name)
                    .putInt("paperRoughness", restored.paperRoughness)
                    .putBoolean("paper", restored.paper).putBoolean("tint", restored.tint).commit() }
                viewModelScope.launch {
                    if (defaultRevision == globalRevision) {
                        defaultSettings = restored
                        updateHomeAppearance()
                        if (appearanceRevision == revision && documentHash == null) applyAppearance(restored)
                    }
                    notice = "Could not save appearance."
                }
            }
        }
    }

    private data class AppearanceDiagramFrame(val lease: WeakReference<Lease>, val bitmap: WeakReference<Bitmap>,
        val identity: Long, val generation: Long, val positionRevision: Long, val viewport: ViewportState,
        val anchor: Int, val fraction: Float)

    private var appearanceDiagramOwner: Any? = null
    private var appearanceDiagramFrame: AppearanceDiagramFrame? = null

    internal fun bindAppearanceDiagramOwner(owner: Any, enabled: Boolean) {
        if (enabled && appearanceDiagramOwner !== owner) {
            appearanceDiagramOwner = owner
            appearanceDiagramFrame = null
        } else if (!enabled && appearanceDiagramOwner === owner) {
            appearanceDiagramOwner = null
            appearanceDiagramFrame = null
        }
    }

    internal val isStandaloneDiagramPresentation: Boolean
        get() = info?.let { it.fidelity == "DIAGRAM" && it.pageCount == 1 } == true &&
            horizontalPages && !textMode && !hideMargins && page == 0

    private fun canKeepAppearanceDiagram() = appearanceDiagramOwner != null && isStandaloneDiagramPresentation &&
        foreground && readerVisible && documentHash != null && !loading && error == null &&
        exportFailure == null && zoomAnimationStart == null && page !in failedPages

    private fun currentAppearanceDiagram(): AppearanceDiagramFrame? = appearanceDiagramFrame?.takeIf {
        canKeepAppearanceDiagram() && current != null && it.lease.get() === current &&
            it.identity == documentId && it.generation == renderGeneration && it.positionRevision == pagePositionRevision &&
            it.viewport == viewport && it.anchor == anchorPage && it.fraction == pageFraction &&
            it.bitmap.get()?.isRecycled == false && page !in pageImages
    }.also { appearanceDiagramFrame = it }

    internal fun appearanceDiagramBitmap(owner: Any): WeakReference<Bitmap>? =
        if (appearanceDiagramOwner === owner) currentAppearanceDiagram()?.bitmap else null

    private fun applyAppearance(requested: ThemeSettings) {
        val value = requested.normalized()
        if (settings == value) return
        val lease = current
        if (usesFixedPdfPaper(lease) &&
            pdfPaperRoughness(settings) == pdfPaperRoughness(value) &&
            settings.copy(paperRoughness = value.paperRoughness) == value) {
            settings = value
            return
        }
        val previous = if (canKeepAppearanceDiagram() && lease != null) {
            val base = pageImages[page]
            if (base != null && base.bitmap === bitmap && !base.bitmap.isRecycled && base.crop == null &&
                base.renderedLabels == null && page !in pageDetails) {
                AppearanceDiagramFrame(WeakReference(lease), WeakReference(base.bitmap), documentId,
                    renderGeneration + 1, pagePositionRevision, viewport, anchorPage, pageFraction)
            } else currentAppearanceDiagram()?.copy(generation = renderGeneration + 1)
        } else null
        settings = value
        bitmap = null
        render(previous)
    }

    private fun render(appearanceFrame: AppearanceDiagramFrame? = null) {
        pausePageDetails()
        slideRecovery.clear()
        attemptedDetails.clear()
        failedDetails = emptyMap()
        pageDetails = emptyMap()
        if (app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING)
            pageBaseObservation?.invalidateScope()
        renderGeneration++
        appearanceDiagramFrame = appearanceFrame
        rendering.cancel()
        if (slideDemandOwner != null) {
            val colors = DocumentColors.palette(effectiveSettings)
            if (!OfficeReaderFormat.PPTX.admits(effectiveSettings) ||
                slideDemandColors != (colors.background to colors.foreground)) retireResidentSlide()
        }
        replacePageImages(emptyMap())
        pageImageRecency = emptyList()
        attemptedPages.clear()
        failedBasePages = emptySet()
        syncPage()
        startPageRender()
    }

    fun requestVisiblePages(range: IntRange = visiblePages, identity: Long = documentId) =
        applyPageDemand(range, identity)

    internal fun requestMeasuredPageDemand(range: IntRange, readingPage: Int, displayed: Boolean, identity: Long) =
        applyPageDemand(range, identity, readingPage, displayed)

    private fun applyPageDemand(range: IntRange, identity: Long, readingPage: Int? = null, displayed: Boolean = false) {
        if (identity != documentId) return
        val count = info?.pageCount ?: return
        if (range.isEmpty() || count == 0) return
        val first = range.first.coerceIn(0, count - 1)
        val next = first..range.last.coerceIn(first, minOf(count - 1, first + 253))
        val demand = ++pageDemandRevision
        fun isCurrent() = identity == documentId && demand == pageDemandRevision
        val previous = visiblePages
        val anchor = readingPage?.takeIf { it in 0 until count }
        val demandPage = anchor ?: page
        val narrowed = next.first in previous && next.last in previous
        val widened = demandPage == page && previous.first in next && previous.last in next
        val keepPdfDetail = previous != next && detailing.running && (narrowed || widened) &&
            detailRequests.isNotEmpty() && detailRequests.keys.all { it in next && pageImages[it]?.pdfSource != null } &&
            if (narrowed) pageBudget(next, demandPage).let { budget ->
                !needsPage(demandPage, budget) && next.none { needsPage(it, budget) }
            } else detailRequests.keys.all { it == page || it in previous } && canKeepPdfDetailOnWidening(next)
        if (previous != next && !keepPdfDetail) {
            // Cancellation can synchronously submit a successor. It sees the last complete
            // demand, and the older call must then leave the successor's bookkeeping alone.
            pausePageDetails()
            if (!isCurrent()) return
        }
        visiblePages = next
        if (anchor != null) updateReadingPage(anchor)
        if (previous != next) {
            slideRecovery.keys.removeAll { it !in next }
            detailRequests = detailRequests.filterKeys { it in next }
            failedDetails = failedDetails.filterKeys { it in next }
            if (!keepPdfDetail) attemptedDetails.clear()
            pageDetails = pageDetails.filterKeys { it in next }
            attemptedPages.clear()
            failedBasePages = failedBasePages.intersect(pageOrder().toSet())
        }
        if (anchor != null) recordDisplayedPage(anchor, displayed)
        if (!isCurrent()) return
        startPageRender()
        if (isCurrent()) pageOrder().take(2).filter { it in pageImages }.forEach {
            requestPageText(it, identity, explicit = false)
        }
    }

    private fun canKeepPdfDetailOnWidening(range: IntRange): Boolean {
        val replacing = renderWork?.takeUnless { it.preview || it.signal.isCanceled }?.page
        val budget = pageBudget(range)
        val required = (listOf(page) + range).distinct().associateWith { index ->
            val base = pageImages[index] ?: return false
            if (index == replacing || index in failedBasePages || base.bitmap.isRecycled ||
                base.pdfSource == null || base.themeContext != null || needsPage(index, budget)) return false
            base
        }
        // Retention selects required bases before optional pages and keeps context-free bases by identity.
        return chargedPageBytes(required)?.let { it <= pageCacheBudget } == true
    }

    private fun pendingVisiblePixels(): Boolean {
        // The current page leads pageOrder. A fresh missing base needs pixels at any budget.
        if (pageImages.isEmpty() && page in 0 until (info?.pageCount ?: 0) &&
            page !in attemptedPages && page !in failedBasePages) return true
        val order = pageOrder()
        val budget = pageBudget()
        val active = renderWork?.takeUnless { it.preview || it.signal.isCanceled }?.page
        return order.any {
            (it == page || it in visiblePages) && (it == active || it !in attemptedPages && needsPage(it, budget))
        } || pendingVisibleDetail()
    }

    /** Visible pixels retire only optional metadata; an explicit selection keeps its place. */
    private fun prioritizeVisiblePixels() {
        selectionRequests.retainAll(explicitSelections)
        val active = selectionPage
        explicitSelections.retainAll(selectionRequests + listOfNotNull(active))
        if (active != null && active !in explicitSelections) {
            selecting.cancel()
            selectionPage = null
        }
        if (!selecting.running && selectionRequests.isNotEmpty()) startPageTextRequests()
    }

    internal fun requestRenderedLabels(index: Int, identity: Long, request: RenderedLabelRequest) {
        if (identity != documentId || index != 0 || !request.current() || info?.supportsRenderedLabels != true ||
            !readerVisible || !foreground || exportBlocksReading || textMode) {
            request.unavailable()
            return
        }
        val base = pageImages[index]
        val owner = if (base == null) null else current?.borrow()
        if (base == null || owner == null) { request.unavailable(); return }
        val appearance = effectiveSettings
        val generation = renderGeneration
        val width = base.bitmap.width
        val height = base.bitmap.height
        selecting.start { signal ->
            var selected: Bitmap? = null
            var published = false
            try {
                val job = requireNotNull(kotlinx.coroutines.currentCoroutineContext()[Job])
                request.attachCancellation { signal.cancel(); job.cancel() }
                signal.throwIfCanceled()
                // Capture on the worker before its dispatcher can reject a cancelled delivery.
                val labels = withContext(Dispatchers.IO) {
                    renderLock.withLock {
                        owner.session.renderPageWithLabels(index, width, appearance, signal)?.let { page ->
                            selected = page.bitmap
                            page.bitmap.prepareToDraw()
                            page.labels
                        }
                    }
                }
                signal.throwIfCanceled()
                val image = selected
                if (image == null || labels == null || image.width != width || image.height != height ||
                    image.allocationByteCount > base.bitmap.allocationByteCount || identity != documentId ||
                    owner !== current || generation != renderGeneration || pageImages[index] !== base || !request.current()) return@start
                val labeled = base.copy(bitmap = image, themeContext = null,
                    themeContextRequired = false, renderedLabels = labels, fontUsage = null, wordBase = null, pdfSource = null, pdfAppliedSource = null,
                    pdfAuthoredSource = null, pdfRequestedRoughness = 0, pdfAuthoredRetry = false,
                    pdfSourceRequired = false, unscaledAuthoredPdf = false)
                val retained = retainPageImages(pageImages + (index to labeled))
                if (retained[index] !== labeled) return@start
                pausePageDetails()
                detailRequests = detailRequests - index
                pageDetails = pageDetails - index
                attemptedDetails.remove(index)
                published = true
                publishPageImages(retained)
                syncPage()
            } catch (failure: Exception) {
                if (cancelled(failure, signal)) throw failure
            } catch (_: OutOfMemoryError) {
                // The ordinary image already on screen still belongs to the original request.
            } finally {
                try {
                    request.detachCancellation()
                    if (!published) { selected?.recycle(); request.unavailable() }
                } finally { owner.release() }
            }
        }
    }

    /** Keep only a few page layouts; dragging a selection never reparses a document. */
    internal fun requestPageText(index: Int, identity: Long = documentId, explicit: Boolean = true,
        onFailure: (() -> Unit)? = null) {
        if (identity != documentId || !readerVisible || !foreground || exportBlocksReading || textMode ||
            info?.let { !it.supportsPageText || explicit && it.supportsPointSelection } == true ||
            index !in 0 until (info?.pageCount ?: 0)) { onFailure?.invoke(); return }
        if (index in pageText) return
        if (!explicit && pendingVisiblePixels()) return
        if (onFailure != null) selectionRequestFailures[index] = onFailure
        if (explicit) { explicitSelections.add(index); prioritizeSelection() }
        if (index in selectionFailures && !explicit || selectionPage == index) return
        if (explicit) selectionFailures.remove(index)
        selectionRequests.add(index)
        selectionRequests.retainAll((pageOrder().take(3) + index).toSet())
        while (selectionRequests.size > 3) selectionRequests.remove(selectionRequests.first())
        // Bounded metadata eviction must not leave a gesture waiting for work no longer queued.
        val discarded = selectionRequestFailures.keys.filter { it !in selectionRequests && it != selectionPage }
            .mapNotNull { selectionRequestFailures.remove(it) }
        explicitSelections.retainAll(selectionRequests + listOfNotNull(selectionPage))
        // Detach the entire retired batch before callbacks can reconcile fonts or enqueue work.
        discarded.forEach { it() }
        if (identity == documentId && readerVisible && foreground && !exportBlocksReading && !textMode)
            startPageTextRequests()
    }

    private fun startPageTextRequests() {
        if (selecting.running || selectionRequests.isEmpty()) return
        val owner = current?.borrow() ?: return
        val version = documentId
        selecting.start { signal ->
            try {
                while (selectionRequests.isNotEmpty()) {
                    signal.throwIfCanceled()
                    val requested = selectionRequests.first().also { selectionRequests.remove(it) }
                    selectionPage = requested
                    val geometry = slideGeometryRevision(requested)
                    val base = publishedSlideBase(requested)
                    try {
                        val result = withContext(Dispatchers.IO) {
                            renderLock.withLock { readBoundPageText(owner.session, requested, base, signal) }
                        } ?: PageText("", emptyList(), complete = false)
                        signal.throwIfCanceled()
                        if (version == documentId && current === owner && slideGeometryRevision(requested) == geometry) {
                            val retained = LinkedHashMap<Int, PageText>()
                            retained[requested] = result
                            // Background completions must not evict text from the current reading page.
                            // Read the current page here: navigation may have changed during extraction.
                            if (page != requested) pageText[page]?.let { retained[page] = it }
                            pageText.entries.forEach { if (retained.size < 3 && it.key !in retained) retained[it.key] = it.value }
                            pageText = retained
                            finishPageTextRequest(requested, failed = false)
                            finishExplicitSelection(requested, version)
                        }
                    } catch (failure: Exception) {
                        if (cancelled(failure, signal)) throw failure
                        if (version == documentId && current === owner && slideGeometryRevision(requested) == geometry) {
                            selectionFailures.add(requested)
                            selectionFailures.retainAll(pageOrder().toSet())
                            if (finishExplicitSelection(requested, version)) notice = "Could not load text selection. Try again."
                            finishPageTextRequest(requested, failed = true)
                        }
                    } catch (_: OutOfMemoryError) {
                        if (!signal.isCanceled && version == documentId && current === owner && slideGeometryRevision(requested) == geometry) {
                            selectionFailures.add(requested)
                            selectionFailures.retainAll(pageOrder().toSet())
                            val explicit = explicitSelections.isNotEmpty()
                            if (explicitSelections.remove(requested)) notice = "Not enough memory for text selection."
                            selectionRequests.clear()
                            explicitSelections.clear()
                            val failedRequests = selectionRequestFailures.values.toList()
                            selectionRequestFailures.clear()
                            failedRequests.forEach { it() }
                            if (explicit) resumeAfterSelection(version)
                        }
                        break
                    }
                }
            } finally {
                if (!signal.isCanceled && version == documentId && current === owner) selectionPage = null
                owner.release()
            }
        }
    }

    private fun finishPageTextRequest(index: Int, failed: Boolean) {
        val notify = selectionRequestFailures.remove(index)
        if (failed) notify?.invoke()
    }

    /** Interactive selection yields only optional pixels; visible work keeps its session ownership. */
    private fun prioritizeSelection() {
        selectionResume?.cancel(); selectionResume = null
        if (sheetCovering) pauseSheets()
        renderWork?.takeIf { it.preview || it.page != page && it.page !in visiblePages }?.let {
            rendering.cancel()
            attemptedPages.remove(it.page)
        }
    }

    private fun selectionPreemptsPrefetch() = explicitSelections.isNotEmpty() ||
        selectionSignals.isNotEmpty() || selectionResume?.isActive == true

    private fun resumeAfterSelection(identity: Long) {
        if (identity != documentId || !foreground || !readerVisible || exportBlocksReading ||
            explicitSelections.isNotEmpty() || selectionSignals.isNotEmpty()) return
        selectionResume?.cancel()
        selectionResume = viewModelScope.launch {
            delay(100) // Coalesce handle samples before restarting optional work.
            selectionResume = null
            if (identity == documentId && foreground && readerVisible && !exportBlocksReading) startPageRender()
        }
    }

    private fun finishExplicitSelection(index: Int, identity: Long) =
        explicitSelections.remove(index).also { if (it) resumeAfterSelection(identity) }

    private fun pauseSelection(clear: Boolean = false) {
        selectionResume?.cancel(); selectionResume = null
        selectionSignals.forEach { it.cancel() }
        textSearchSignals.forEach { it.cancel() }
        selecting.cancel()
        selectionPage = null
        selectionRequests.clear()
        selectionRequestFailures.clear()
        explicitSelections.clear()
        if (clear) {
            pageText = emptyMap()
            selectionFailures.clear()
            pageTextGeneration++
        }
    }

    internal suspend fun readNativePageSearch(index: Int, query: String, remaining: Int,
        selected: app.smallthingz.alldoc.engine.NativePageMatchId?, identity: Long = documentId):
        app.smallthingz.alldoc.engine.NativePageSearchResult? {
        if (identity != documentId || info?.nativePageSearch != true || index !in 0 until (info?.pageCount ?: 0)) return null
        return readSelection(identity, selectionPriority = false) { session, signal ->
            session.searchPage(index, query, remaining, selected, signal)
        }
    }

    internal suspend fun readPageSearchText(index: Int, identity: Long = documentId): PageText? {
        if (identity != documentId || info?.supportsPageSearch != true || index !in 0 until (info?.pageCount ?: 0)) return null
        val geometry = slideGeometryRevision(index)
        val base = publishedSlideBase(index)
        return readSelection(identity) { session, signal -> readBoundPageText(session, index, base, signal) }
            .takeIf { slideGeometryRevision(index) == geometry }
    }

    /** Whole-file search owns immutable text I/O, not the visible page renderer's lock. */
    internal suspend fun findWholeText(query: String, ordinal: Long, identity: Long = documentId): app.smallthingz.alldoc.engine.DocumentTextSearchResult? {
        if (identity != documentId || info?.windowedText != true) return null
        return readSelection(identity, serializeRender = false, selectionPriority = false) { session, signal ->
            session.findText(query, ordinal, signal)
        }
    }

    internal suspend fun selectPageText(index: Int, startX: Float, startY: Float, endX: Float, endY: Float,
        identity: Long = documentId): PageTextSelection? {
        val geometry = slideGeometryRevision(index)
        val base = publishedSlideBase(index)
        return readSelection(identity) { session, signal ->
            if (base == null) session.selectPageText(index, startX, startY, endX, endY, signal)
            else slideTextRenderer(session).selectPageText(base, startX, startY, endX, endY, signal)
        }.takeIf { slideGeometryRevision(index) == geometry }
    }

    private fun publishedSlideBase(index: Int) = pageImages[index]?.wordBase?.takeIf {
        it.full.stamp.format == OfficeReaderFormat.PPTX
    }

    private fun slideTextRenderer(session: DocumentSession): AdaptiveSlideTextRenderer =
        (session as? DocumentFontPageRenderingSession)?.officeDisplayRenderer as? AdaptiveSlideTextRenderer
            ?: throw java.io.IOException("Published Adaptive slide has no bound text renderer")

    private fun readBoundPageText(session: DocumentSession, index: Int, base: WordReaderRetainedBase?,
        signal: CancellationSignal): PageText? =
        if (base == null) session.pageText(index, signal) else slideTextRenderer(session).pageText(base, signal)

    internal suspend fun sheetSelectionText(range: SheetCellRange, identity: Long = documentId,
        revision: Long = sheetSelectionRevision): String? {
        if (revision != sheetSelectionRevision || range.sheet != sheetPosition.sheet) return null
        return readSelection(identity, sheet = true) { session, signal -> session.sheetText(range, signal) }
            .takeIf { revision == sheetSelectionRevision && range.sheet == sheetPosition.sheet }
    }

    /** Pure results only: the live UI decides whether its selection still owns the clipboard. */
    private suspend fun <T> readSelection(identity: Long, sheet: Boolean = false, serializeRender: Boolean = true,
        selectionPriority: Boolean = true, operation: (DocumentSession, CancellationSignal) -> T): T? {
        if (identity != documentId || !readerVisible || !foreground || exportBlocksReading) return null
        return suspendCancellableCoroutine { continuation ->
            val owner = current?.borrow()
            if (owner == null) { continuation.resume(null); return@suspendCancellableCoroutine }
            val signal = CancellationSignal()
            val signals = if (selectionPriority) selectionSignals else textSearchSignals
            signals.add(signal)
            if (selectionPriority) prioritizeSelection()
            val pausedSheet = sheetPause
            val job = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    pausedSheet?.await() // The old optional worker must retire before text can restart it.
                    val result = withContext(Dispatchers.IO) {
                        if (serializeRender) renderLock.withLock { operation(owner.session, signal) }
                        else operation(owner.session, signal)
                    }
                    signal.throwIfCanceled()
                    continuation.resume(result.takeIf { identity == documentId && current === owner && readerVisible && foreground && !exportBlocksReading })
                } catch (failure: Exception) {
                    continuation.resumeWithException(failure)
                } catch (_: OutOfMemoryError) {
                    continuation.resumeWithException(java.io.IOException("Not enough memory for text selection."))
                } finally {
                    signals.remove(signal)
                    if (sheet && owner === current) {
                        sheetResident = true
                        if (!foreground || !readerVisible || !sheetMode) pauseSheets()
                    }
                    owner.release()
                    if (selectionPriority) resumeAfterSelection(identity)
                }
            }
            continuation.invokeOnCancellation { signal.cancel(); job.cancel() }
        }
    }

    /** At most two viewport-sized patches; never a zoom-sized full-page allocation. */
    internal fun requestVisibleRegions(regions: Map<Int, PageRegion>, identity: Long = documentId) {
        if (identity != documentId) return
        val count = info?.pageCount ?: return
        // Equal demand still wakes rendering. Reuse the owned map only while its pages remain valid.
        val next = if (detailRequests == regions && detailRequests.keys.all { it in 0 until count }) {
            detailRequests
        } else {
            regions.entries.asSequence().filter { it.key in 0 until count }
                .take(2).associateTo(LinkedHashMap()) { it.key to it.value }
        }
        if (next == detailRequests) { startPageRender(); return }
        val reusable = next.size == detailRequests.size && next.all { (index, region) ->
            pageDetails[index]?.let { pageDetailCovers(it.region, region, next.size) } == true ||
                detailRequests[index]?.let { pageDetailCovers(pageDetailHalo(it, next.size), region, next.size) } == true
        }
        if (!reusable) pausePageDetails()
        if (next.size != detailRequests.size) attemptedDetails.clear()
        val contextRetryPages = if (detailRequests.keys.any { it !in next }) next.keys
            else next.keys - detailRequests.keys
        slideRecovery.entries.removeAll { next[it.key] != it.value }
        detailRequests = next
        attemptedDetails.entries.removeAll { next[it.key] != it.value }
        failedDetails = failedDetails.filter { (index, region) -> next[index] == region }
        pageDetails = pageDetails.filter { (index, detail) ->
            index in next && detail.bitmap.allocationByteCount <= pageDetailBudget(next.size)
        }
        // Panning over the same page does not retry a context that could not be admitted.
        contextRetryPages.filter { pageImages[it]?.missingThemeContext == true }.forEach { attemptedPages.remove(it) }
        startPageRender()
    }

    private fun pausePageDetails(clear: Boolean = false) {
        detailGeneration++
        detailing.cancel()
        if (clear) {
            slideRecovery.clear()
            detailRequests = emptyMap()
            attemptedDetails.clear()
            failedDetails = emptyMap()
            pageDetails = emptyMap()
        }
    }

    private fun startPageDetails() {
        if (detailing.running || detailRequests.isEmpty() || zoomAnimationStart != null || exportBlocksReading ||
            !foreground || !readerVisible || textMode || sheetMode || info?.continuous == true) return
        if (missingVisiblePage(page) || visiblePages.any(::missingVisiblePage)) return
        if (!pendingVisibleDetail()) return
        val owner = current?.borrow() ?: return
        val identity = documentId
        val generation = detailGeneration
        val appearance = effectiveSettings
        detailing.start { signal ->
            try {
                // ReaderPages already coalesces gesture/layout changes before requesting regions.
                while (identity == documentId && generation == detailGeneration) {
                    val request = detailRequests.entries.firstOrNull { (index, region) ->
                        needsDetail(index, region)
                    } ?: break
                    val index = request.key
                    val wanted = request.value
                    val upgrading = renderWork?.takeIf { it.page == index && !it.preview }
                    if (upgrading != null) {
                        // Await only this page's publication, not adjacent prefetch or the native lock.
                        changes.map { renderWork }.first { it !== upgrading }
                        continue
                    }
                    val base = pageImages.getValue(index)
                    val baseGeneration = renderGeneration
                    val context = base.themeContext
                    val requestCount = detailRequests.size
                    val budget = pageDetailBudget(requestCount)
                    val region = pageDetailHalo(wanted, requestCount)
                    var result: Bitmap? = null
                    var renderWarnings: List<String> = emptyList()
                    var superseded = false
                    fun failed() {
                        if (!signal.isCanceled && identity == documentId && generation == detailGeneration &&
                            pageImages[index] === base && detailRequests[index] == wanted) {
                            attemptedDetails[index] = wanted
                            failedDetails = failedDetails + (index to wanted)
                        }
                    }
                    try {
                        if (base.wordBase?.retained != null) {
                            val display = (owner.session as? DocumentFontPageRenderingSession)?.officeDisplayRenderer
                                ?: throw IllegalStateException("Retained slide owner unavailable")
                            recordSlideDemand(display, appearance)
                            signal.throwIfCanceled()
                            if (!foreground || !readerVisible || textMode || exportBlocksReading ||
                                generation != detailGeneration || current !== owner ||
                                detailRequests[index] != wanted || index != page && index !in visiblePages) continue
                        }
                        withContext(Dispatchers.IO) {
                            renderLock.withLock {
                                signal.throwIfCanceled()
                                if (pageImages[index] !== base || renderWork?.let { it.page == index && !it.preview } == true) {
                                    superseded = true
                                    return@withLock
                                }
                                result = if (base.pdfSource != null) {
                                    val latest = detailRequests
                                    val currentWanted = latest[index]
                                    // Successive pans can each fit the preceding halo but leave this queued halo.
                                    if (currentWanted == null || (currentWanted != wanted || latest.size != requestCount) &&
                                        !pageDetailCovers(region, currentWanted, latest.size)) {
                                        superseded = true
                                        return@withLock
                                    }
                                    checkNotNull(owner.session.pdfReaderDisplay).readerDetail(base.pdfSource, region, signal)
                                } else if (base.wordBase != null) {
                                    val display = checkNotNull((owner.session as DocumentFontPageRenderingSession).officeDisplayRenderer)
                                    display.readerDetail(base.wordBase, region, signal)
                                } else owner.session.renderRegionWithContext(index, region, appearance, signal, context)
                                result?.let { image ->
                                    check(image.width == region.width && image.height == region.height)
                                    check(image.allocationByteCount.toLong() <= budget)
                                    signal.throwIfCanceled()
                                    image.prepareToDraw()
                                    renderWarnings = owner.session.info.warnings
                                }
                            }
                        }
                        signal.throwIfCanceled()
                        if (superseded) continue
                        // An upgrade begun after native work starts still cannot publish an old-policy patch.
                        if (identity == documentId && generation == detailGeneration &&
                            detailRequests[index]?.let { pageDetailCovers(region, it, detailRequests.size) } == true && pageImages[index] === base) {
                            if (base.pdfSource != null && result == null) {
                                // The bounded PDF cache released this source. Keep the visible bitmap
                                // while the normal base pass reacquires it for the requested detail.
                                if (app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING)
                                    writeObservedBaseMap(pageImages + (index to base.copy(pdfSource = null)), BaseReason.CONTEXT_CLEAR)
                                else pageImages = pageImages + (index to base.copy(pdfSource = null))
                                pageDetails = pageDetails - index
                                attemptedPages.remove(index)
                                attemptedDetails.remove(index)
                                continue
                            }
                            slideRecovery.remove(index)
                            attemptedDetails[index] = detailRequests.getValue(index)
                            failedDetails = failedDetails - index
                            result?.let { image ->
                                val nextInfo = info?.let { it.copy(warnings = (it.warnings + renderWarnings).distinct()) }
                                val nextDetails = pageDetails.filterKeys { it in detailRequests } + (index to ReaderPageDetail(image, region))
                                // Publication stores pixels before notifying observers; never recycle after it begins.
                                result = null
                                pageDetails = nextDetails
                                info = nextInfo
                            }
                        }
                    } catch (failure: RetainedSlideProcess.BaseUnavailable) {
                        signal.throwIfCanceled()
                        if (identity != documentId || generation != detailGeneration || current !== owner ||
                            !foreground || !readerVisible || textMode || exportBlocksReading ||
                            renderGeneration != baseGeneration || index != page && index !in visiblePages ||
                            pageImages[index] !== base || detailRequests[index] != wanted) continue
                        if (base.wordBase?.retained == null || slideRecovery[index] == wanted) {
                            failed()
                            continue
                        }
                        slideRecovery[index] = wanted
                        pageDetails = pageDetails - index
                        attemptedDetails.remove(index)
                        attemptedPages.remove(index)
                        // Keep the visible bitmap and its matching selection geometry until
                        // normal full publication replaces both. No detail can use this base.
                        replacePageImages(pageImages + (index to base.copy(slideBaseExpired = true)))
                        break
                    } catch (failure: Exception) {
                        if (cancelled(failure, signal)) throw failure
                        failed()
                    } catch (_: OutOfMemoryError) {
                        failed()
                        break // The base page remains usable; do not retry this patch every frame.
                    } finally { result?.recycle() }
                }
            } finally {
                owner.release()
                if (!signal.isCanceled && identity == documentId && generation == detailGeneration) {
                    startPageRender()
                    pageOrder().filter { it in pageImages }.take(2).forEach { requestPageText(it, identity, explicit = false) }
                }
            }
        }
    }

    private fun needsDetail(index: Int, region: PageRegion) =
        pageImages[index]?.let { !it.missingThemeContext &&
            (it.wordBase?.retained == null || index == page || index in visiblePages) } == true && attemptedDetails[index] != region && failedDetails[index] != region &&
            pageDetails[index]?.let { pageDetailCovers(it.region, region, detailRequests.size) } != true

    private fun pendingVisibleDetail() = detailRequests.any { (index, region) -> needsDetail(index, region) }

    fun retryPage(index: Int, identity: Long = documentId) {
        if (identity != documentId || index !in failedPages) return
        capacityRejectedBases.remove(index) // Explicit Retry does not replenish automatic credit.
        if (rejectedPdfPrefetch?.index == index) rejectedPdfPrefetch = null
        val retained = pageImages[index]
        if (index in failedBasePages && retained?.pdfAuthoredSource != null) {
            // Authorize one explicit recovery, never an automatic zoom/viewport retry.
            // The positive->fallback guard remains independent, including during Retry.
            if (app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING)
                writeObservedBaseMap(pageImages + (index to retained.copy(pdfAuthoredRetry = true)), BaseReason.RETRY_SET)
            else pageImages = pageImages + (index to retained.copy(pdfAuthoredRetry = true))
        }
        slideRecovery.remove(index)
        failedBasePages = failedBasePages - index
        failedDetails = failedDetails - index
        attemptedPages.remove(index)
        attemptedDetails.remove(index)
        syncPage()
        startPageRender()
    }

    private fun pageOrder(): List<Int> {
        val count = info?.pageCount ?: return emptyList()
        val slideDisplay = (current?.session as? DocumentFontPageRenderingSession)?.officeDisplayRenderer
        val visibleSlideOnly = slideDisplay?.readerFormat == OfficeReaderFormat.PPTX &&
            OfficeReaderFormat.PPTX.admits(effectiveSettings) &&
            app.smallthingz.alldoc.render.DocRenderCore.packagedOfficeReaderAvailable
        val adjacent = if (viewport.zoom <= 1f && !visibleSlideOnly) listOf(visiblePages.last + 1, visiblePages.first - 1) else emptyList()
        return (listOf(page) + visiblePages + adjacent)
            .asSequence().filter { it in 0 until count }.distinct().take(256).toList()
    }

    private val pageCacheBudget = 48L * 1024 * 1024

    private fun pageBudget(range: IntRange = visiblePages, readingPage: Int = page): Long {
        // Reserve the same adjacent capacity at both ends of a document.
        val visibleCount = range.count() + if (readingPage in range) 0 else 1
        val slots = visibleCount + if (viewport.zoom <= 1f) 2 else 0
        return pageCacheBudget / slots.coerceAtMost(info?.pageCount ?: slots).coerceAtLeast(1)
    }

    private fun retainPageImages(
        candidates: Map<Int, ReaderPageImage>,
        order: List<Int> = pageOrder(),
    ): Map<Int, ReaderPageImage> {
        val observation = baseObservation()
        val visible = order.filter { it == page || it in visiblePages }
        val detailPages = visible.filter { it in detailRequests }
        val contextPages = (detailPages + order).distinct().take(2)
        val visibleBases = visible.mapNotNull { candidates[it] }
        val prefetchBytes = order.sumOf { if (it in visible) 0L else candidates[it]?.retainedBytes ?: 0L }
        var contextBudget = pageCacheBudget - visibleBases.sumOf { it.retainedBytes }
        val retainedContexts = HashSet<Int>()
        for (index in contextPages) {
            val context = candidates[index]?.themeContext ?: continue
            val required = index in detailPages
            val available = if (required) contextBudget else contextBudget - prefetchBytes
            // The helper can retain the first image over budget. Keep its requested context
            // with it when this would only displace speculative pages.
            val fits = context.byteCount <= available
            val keep = fits || required && index == page && visibleBases.size == 1
            observePageBase(observation) { probe -> if (index == probe.page)
                probe.add(BaseKind.CONTEXT, if (!keep) BaseReason.CONTEXT_CAPACITY else if (fits)
                    BaseReason.CONTEXT_FITS else BaseReason.REQUIRED_CURRENT_CONTEXT,
                    charged = context.byteCount, remaining = available, result = keep,
                    wanted = order, history = pageImageRecency)
            }
            if (keep) {
                retainedContexts.add(index)
                contextBudget -= context.byteCount
            }
        }
        return retainCachedPages(order, visible, candidates, pageImageRecency, pageCacheBudget,
            retainedBytes = { it.retainedBytes + (it.themeContext?.byteCount ?: 0L) },
            observation = observation,
            prepare = { index, candidate ->
                if (candidate.themeContext == null || index in retainedContexts) candidate
                else {
                    observePageBase(observation) { probe -> if (index == probe.page && index !in contextPages)
                        probe.add(BaseKind.CONTEXT, BaseReason.CONTEXT_NOT_PRIORITIZED,
                            charged = candidate.themeContext?.byteCount ?: 0L, wanted = order)
                    }
                    candidate.copy(themeContext = null)
                }
            })
    }

    private fun retainCurrentPageImages(order: List<Int>) {
        val images = pageImages
        val recency = pageImageRecency
        val previous = pageRetentionDecision
        if (previous != null && previous.images.get() === images && previous.recency === recency &&
            previous.document == documentId && previous.page == page && previous.visible == visiblePages &&
            previous.order == order && previous.details === detailRequests) {
            observePageBase(baseObservation()) { probe ->
                val base = observedBase(probe, images[probe.page])
                probe.add(BaseKind.MEMO, BaseReason.MEMO_FIXED_POINT, before = base, after = base,
                    wanted = order, history = recency, charged = chargedPageBytes(images))
            }
            return
        }
        pageRetentionDecision = null
        val retained = retainPageImages(images, order)
        // Memoize only a fixed point, before any notifying publication. A changed result
        // follows the original path and is evaluated again on the next wake. Map equality
        // alone is insufficient: viewing recency has its own ordered representation.
        if (retained == images && retained.keys.toList() == recency) {
            pageRetentionDecision = PageRetentionDecision(WeakReference(images), recency,
                documentId, page, visiblePages, order, detailRequests)
            observePageBase(baseObservation()) { probe ->
                val base = observedBase(probe, images[probe.page])
                probe.add(BaseKind.MEMO, BaseReason.FIXED_POINT, before = base, after = base,
                    wanted = order, history = recency, charged = chargedPageBytes(images))
            }
        } else {
            publishPageImages(retained)
        }
    }

    private fun publishPageImages(retained: Map<Int, ReaderPageImage>) {
        pageImageRecency = retained.keys.toList()
        replacePageImages(retained)
    }

    private fun replacePageImages(retained: Map<Int, ReaderPageImage>) {
        resetCapacityRecoveryScope()
        if (capacityRejectedBases.isNotEmpty()) {
            val before = chargedPageBytes(pageImages)
            val after = chargedPageBytes(retained)
            if (before != null && after != null && after < before) pageCapacityRevision++
            capacityRejectedBases.keys.removeAll(retained.keys)
        }
        val changed = (pageImages.keys + retained.keys).filter { index ->
            val old = publishedSlideBase(index)
            val next = retained[index]?.wordBase?.takeIf { it.full.stamp.format == OfficeReaderFormat.PPTX }
            old !== next
        }
        if (app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING)
            writeObservedBaseMap(retained, BaseReason.MAP_REPLACEMENT)
        else pageImages = retained
        if (changed.isNotEmpty()) {
            slideGeometryRevisions = slideGeometryRevisions + changed.associateWith { slideGeometryRevision(it) + 1 }
            pageText = pageText - changed
            selectionFailures.removeAll(changed.toSet())
            // An in-flight request for this page can only publish against its captured base.
            selectionPage?.takeIf { it in changed }?.let { selectionRequests.add(it) }
        }
    }

    private fun missingVisiblePage(index: Int) = index !in pageImages && index !in failedBasePages

    private fun resetCapacityRecoveryScope() {
        if (capacityRecoveryDocument == documentId && capacityRecoveryGeneration == renderGeneration) return
        capacityRecoveryDocument = documentId
        capacityRecoveryGeneration = renderGeneration
        capacityRejectedBases.clear()
        capacityRecoverySpent.clear()
        pageCapacityRevision = 0L
    }

    private fun chargedPageBytes(images: Map<Int, ReaderPageImage>): Long? {
        var total = 0L
        for (image in images.values) {
            if (image.bitmap.isRecycled) return null
            val context = image.themeContext?.byteCount ?: 0L
            if (image.retainedBytes < 0L || context < 0L || image.retainedBytes > Long.MAX_VALUE - context) return null
            val bytes = image.retainedBytes + context
            if (total > Long.MAX_VALUE - bytes) return null
            total += bytes
        }
        return total
    }

    private fun rememberCapacityRejection(index: Int, candidate: ReaderPageImage, owner: Lease,
        appearance: ThemeSettings, budget: Long, pose: ViewportState) {
        resetCapacityRecoveryScope()
        capacityRejectedBases.remove(index)
        if (index in capacityRecoverySpent || index in pageImages || index != page && index !in visiblePages ||
            current !== owner || appearance != effectiveSettings || hideMargins || candidate.crop != null ||
            pose.zoom != viewport.zoom || pose.rotation != viewport.rotation || budget != pageBudget()) return
        val aspect = pageAspects[index] ?: return
        if (candidate.renderWidth != renderWidth(aspect, budget)) return
        val bytes = chargedPageBytes(mapOf(index to candidate)) ?: return
        val resident = chargedPageBytes(pageImages) ?: return
        // No oversized-first-image exception and no speculative pruning in this sufficient-fit proof.
        if (bytes <= 0L || bytes > pageCacheBudget || resident <= pageCacheBudget - bytes) return
        capacityRejectedBases[index] = CapacityRejectedBase(WeakReference(owner), appearance, budget,
            candidate.renderWidth, aspect, pose.zoom, pose.rotation, bytes, pageCapacityRevision)
    }

    private fun admitCapacityRecovery(order: List<Int>) {
        resetCapacityRecoveryScope()
        if (capacityRejectedBases.isEmpty() || !foreground || !readerVisible || sheetMode || textMode ||
            exportBlocksReading || info?.continuous == true || renderWidth == 0) return
        var resident: Long? = null
        for (index in order) {
            val rejected = capacityRejectedBases[index] ?: continue
            if (index in capacityRecoverySpent || index in pageImages || index !in failedBasePages ||
                rejected.owner.get() !== current || rejected.appearance != effectiveSettings || hideMargins ||
                rejected.budget != pageBudget() || rejected.aspect != pageAspects[index] ||
                rejected.width != renderWidth(rejected.aspect, rejected.budget) ||
                rejected.zoom != viewport.zoom || rejected.rotation != viewport.rotation) {
                capacityRejectedBases.remove(index)
                continue
            }
            if (index != page && index !in visiblePages || rejected.checkedRevision == pageCapacityRevision) continue
            val motion = zoomAnimationStart
            if (motion != null && (motion.zoom != viewport.zoom || motion.rotation != viewport.rotation)) continue
            rejected.checkedRevision = pageCapacityRevision
            val bytes = resident ?: chargedPageBytes(pageImages)?.also { resident = it } ?: return
            if (bytes > pageCacheBudget - rejected.bytes) continue
            // Consume before notifying observers. Capacity oscillation or a second rejection cannot rearm it.
            capacityRecoverySpent.add(index)
            capacityRejectedBases.remove(index)
            attemptedPages.remove(index)
            failedBasePages = failedBasePages - index
            return
        }
    }

    private fun repeatsRejectedPdfPrefetch(index: Int, order: List<Int>, budget: Long): Boolean {
        val rejected = rejectedPdfPrefetch ?: return false
        if (index != rejected.index || index == page || index in visiblePages || index in pageImages ||
            viewport.zoom != 1f || hideMargins || rejected.document != documentId ||
            rejected.generation != renderGeneration || rejected.owner.get() !== current ||
            rejected.budget != budget ||
            rejected.images.get() !== pageImages || rejected.recency !== pageImageRecency ||
            rejected.details != detailRequests || rejected.order != order ||
            rejected.appearance != effectiveSettings) return false
        return rejected.visible == order.filter { it == page || it in visiblePages } &&
            pageAspects[index]?.let { renderWidth(it, budget) } == rejected.width
    }

    private fun nextPage(order: List<Int>, budget: Long): Int? {
        order.firstOrNull { (it == page || it in visiblePages) && missingVisiblePage(it) && it !in attemptedPages }
            ?.let { index ->
                observePageBase(baseObservation(index)) { it.add(BaseKind.REUSE, BaseReason.ABSENT_BASE, result = true) }
                return index
            }
        val pending = order.firstOrNull { it !in attemptedPages && needsPage(it, budget) } ?: return null
        if (pending == page || pending in visiblePages || pending in pageImages || viewport.zoom != 1f ||
            current?.session?.pdfReaderDisplay == null) return pending

        // A wider visible window lowers the per-page budget. Resize an already
        // drawable adjacent PDF base before a new neighbor can evict it.
        order.firstOrNull { index ->
            index != page && index !in visiblePages && index !in attemptedPages && index !in failedBasePages &&
                pageImages[index]?.let { it.bitmap.allocationByteCount > budget } == true
        }?.let { index ->
            observePageBase(baseObservation(index)) { it.add(BaseKind.REUSE, BaseReason.FORCED_BUDGET_DOWNGRADE,
                budget = budget, charged = pageImages[index]?.bitmap?.allocationByteCount?.toLong(), result = true) }
            return index
        }
        if (!repeatsRejectedPdfPrefetch(pending, order, budget)) return pending
        observePageBase(baseObservation(pending)) { it.add(BaseKind.REUSE, BaseReason.REJECTED_PREFETCH_FIXED_POINT, result = false) }
        return order.firstOrNull { it != pending && it !in attemptedPages && needsPage(it, budget) }
    }

    // Half-step tiers avoid restarting native work for every pinch delta.
    private fun renderScale(pose: ViewportState) = kotlin.math.ceil(pose.zoom.coerceAtLeast(1f) * 2f) / 2f
    private fun rasterTargetChanged(before: ViewportState, after: ViewportState) =
        renderScale(before) != renderScale(after) || before.rotation % 2 != after.rotation % 2 ||
            (before.zoom == 1f) != (after.zoom == 1f) &&
                ((current?.session as? DocumentFontPageRenderingSession)?.wordFitRenderer != null ||
                    current?.session?.fittedPageRasterWidthLimit != null)
    private fun renderWidth(aspect: Float, budget: Long, baseWidth: Int = renderWidth,
        pose: ViewportState = viewport, crop: RectF? = null) =
        pageRenderWidth(baseWidth, renderScale(pose), aspect, pose.rotation % 2 != 0, budget,
            crop?.width() ?: 1f, crop?.height() ?: 1f)

    private fun needsPage(index: Int, budget: Long): Boolean {
        val observation = baseObservation(index)
        if (index in failedBasePages) {
            observePageBase(observation) { it.add(BaseKind.REUSE, BaseReason.FAILED_BASE, result = false) }
            return false
        }
        val image = pageImages[index]
        if (image == null) {
            observePageBase(observation) { it.add(BaseKind.REUSE, BaseReason.ABSENT_BASE, result = true) }
            return true
        }
        if (image.missingThemeContext && index in detailRequests) {
            observePageBase(observation) { it.add(BaseKind.REUSE, BaseReason.MISSING_CONTEXT, result = true) }
            return true
        }
        val fitMatches = if (viewport.zoom == 1f && (current?.session as? DocumentFontPageRenderingSession)?.wordFitRenderer != null)
            image.wordFit?.matches(renderWidth, viewport.rotation % 2 != 0, budget) == true
        else cappedPageFitMatches(current?.session?.fittedPageRasterWidthLimit, viewport.zoom,
            image.renderedLabels != null, image.bitmap.width) {
            pageAspects[index]?.let { renderWidth(it, budget) }
        }
        val bytes = image.bitmap.allocationByteCount
        val needsRaster = needsPageRaster(bytes, budget, image.renderWidth, fitMatches,
            sameRaster = { width ->
                !hideMargins && image.crop == null && image.renderedLabels == null &&
                    current?.session?.matchesCachedPageRaster(index, image.bitmap, width) == true
            }, observation = observation) {
            renderWidth(image.bitmap.height.toFloat() / image.bitmap.width, budget, crop = image.crop)
        }
        if (!needsRaster || bytes > budget || fitMatches != null || !image.unscaledAuthoredPdf ||
            hideMargins || effectiveSettings.mode != ReadingMode.ORIGINAL)
            return needsRaster
        // Larger nominal widths can resolve to the same PDF allocation and transform.
        val upgrade = current?.session?.pdfReaderDisplay?.matchesCachedAuthoredRaster(index, image.bitmap) { aspect ->
            renderWidth(aspect, budget)
        } != true
        observePageBase(observation) { it.add(BaseKind.REUSE, if (upgrade) BaseReason.PDF_UPGRADE else BaseReason.PDF_EQUIVALENT, result = upgrade) }
        return upgrade
    }

    private fun syncPage() {
        bitmap = pageImages[page]?.bitmap
        pageLoading = foreground && readerVisible && !sheetMode && !textMode && info?.continuous != true && renderWidth > 0 && info != null && bitmap == null && page !in failedBasePages
    }

    // The view also holds the motion flag during ordinary drags and flings. An
    // uncached visible page must not wait for stable pan/coast to end. A changing
    // zoom or rotation must still wait. Keep upgrades,
    // neighbours, covers and detail deferred, and never admit an intermediate zoom tier.
    private fun missingPageDuringStableMotion(index: Int?): Boolean {
        val start = zoomAnimationStart ?: return false
        return start.zoom == viewport.zoom && start.rotation == viewport.rotation &&
            index != null && (index == page || index in visiblePages) && missingVisiblePage(index)
    }

    private fun startPageRender() {
        rejectedPdfPrefetch?.let {
            if (it.document != documentId || it.generation != renderGeneration || it.owner.get() !== current ||
                it.index == page || it.index in visiblePages) rejectedPdfPrefetch = null
        }
        if (pendingVisiblePixels()) prioritizeVisiblePixels()
        if (info?.supportsSheets == true && info?.pageCount == 0 && horizontalPages && !textMode) {
            if (foreground && readerVisible) choosePageView(true)
            return
        }
        if (sheetMode) { pageLoading = false; startSheetRender(); return }
        if (sheetResident || sheetRendering.running) pauseSheets()
        var order = pageOrder()
        if (foreground && readerVisible) {
            if (pageImages.isEmpty()) {
                pageRetentionDecision = null
                pageImageRecency = emptyList()
            } else {
                retainCurrentPageImages(order)
            }
        }
        if (!rendering.running) {
            val identity = documentId
            val generation = renderGeneration
            val owner = current
            admitCapacityRecovery(order)
            if (identity != documentId || generation != renderGeneration || owner !== current) return
            order = pageOrder()
        }
        syncPage()
        // A viewport change can leave only adjacent prefetch running.
        recheckDeferredMetadata()
        val pendingPage = nextPage(order, pageBudget())
        val missingCurrent = pendingPage == page && missingVisiblePage(page)
        val visibleWork = pendingPage != null && (pendingPage == page || pendingPage in visiblePages)
        val missingVisible = visibleWork && pendingPage?.let(::missingVisiblePage) == true
        val visibleDetail = pendingVisibleDetail()
        renderWork?.let { work ->
            val optional = work.preview || work.page != page && work.page !in visiblePages
            // A retained base is already drawable. Yield its upgrade to any blank visible
            // page, while preserving first-raster work for the existing visible window.
            val upgradeDelaysVisible = missingVisible && work.page != pendingPage && work.page in pageImages
            if (work.page !in order || optional && (visibleWork || visibleDetail) ||
                missingCurrent && work.page != page || upgradeDelaysVisible) {
                rendering.cancel()
                if (!work.preview) attemptedPages.remove(work.page)
            }
        }
        if (missingCurrent && detailing.running) pausePageDetails()
        startPageDetails()
        if (rendering.running || zoomAnimationStart != null && !missingPageDuringStableMotion(pendingPage) ||
            exportBlocksReading || !foreground || !readerVisible || textMode || info?.continuous == true || renderWidth == 0) return
        if ((pendingPage == null || pendingPage !in visiblePages && pendingPage != page) &&
            (visibleDetail || selectionPreemptsPrefetch())) return
        fun coverDue(): Boolean {
            if (previewSaved || documentHash == null || pageImages[page] == null) return false
            if (pageImages.values.none { it.wordBase?.retained != null } || slideCoverIdle) return true
            scheduleSlideCover()
            return false
        }
        if (pendingPage == null && !coverDue()) return
        val owner = current?.borrow() ?: return
        val version = documentId
        val generation = renderGeneration
        val appearance = effectiveSettings
        val cropMargins = hideMargins
        val baseWidth = renderWidth
        val pose = viewport
        val renderer = owner.session as? DocumentFontPageRenderingSession
        val drawSemanticPage = !cropMargins && renderer == null &&
            owner.session.rendersPageAppearanceDirectly
        val officeDisplay = renderer?.officeDisplayRenderer
        val pdf = owner.session.pdfReaderDisplay
        val pdfDisplay = pdf?.takeIf { appearance.mode != ReadingMode.ORIGINAL }
        val authoredPdf = pdf?.takeIf { appearance.mode == ReadingMode.ORIGINAL && !cropMargins &&
            renderer == null && !drawSemanticPage }
        val pdfPalette = pdfDisplay?.let { app.smallthingz.alldoc.theme.DocumentColors.palette(appearance) }
        val pdfRoughness = pdfPaperRoughness(appearance)
        val themedOffice = officeDisplay?.readerFormat?.admits(appearance) == true &&
            app.smallthingz.alldoc.render.DocRenderCore.packagedOfficeReaderAvailable
        val fitRenderer = if (pose.zoom == 1f) renderer?.wordFitRenderer else null
        syncPage()
        rendering.start { signal ->
            try {
                // A synchronous cancellation callback can supersede this startup.
                signal.throwIfCanceled()
                var prefetchExhausted = false
                while (version == documentId && generation == renderGeneration && foreground && readerVisible && !textMode && !exportBlocksReading) {
                    if (!prefetchExhausted) admitCapacityRecovery(pageOrder())
                    signal.throwIfCanceled()
                    if (version != documentId || generation != renderGeneration || current !== owner) break
                    val wanted = pageOrder()
                    val admittedBudget = pageBudget()
                    val next = nextPage(wanted, admittedBudget)
                    if (zoomAnimationStart != null && !missingPageDuringStableMotion(next)) break
                    // After adjacent OOM, stop allocating bases. A newly missing visible
                    // page must not be bypassed by the optional cover fallback either.
                    if (prefetchExhausted && (pageImages[page] == null || visiblePages.any { it !in pageImages } ||
                            next != null && (next == page || next in visiblePages))) break
                    if ((next == null || next !in visiblePages && next != page) &&
                        (pendingVisibleDetail() || selectionPreemptsPrefetch())) break
                    // Ready the visible pages and their bounded neighbors before optional cover work.
                    // The cover renders from the session; it does not borrow an evictable base bitmap.
                    val previewHash = documentHash.takeIf { (next == null || prefetchExhausted) && coverDue() }
                    if (previewHash != null) {
                        val index = page
                        renderWork = RenderWork(index, signal, preview = true)
                        try {
                            withContext(Dispatchers.IO) {
                                val (preview, key, dependency) = renderLock.withLock {
                                    signal.throwIfCanceled()
                                    val cover = DocumentPreviews.nativePageCover(owner.session, index, signal)
                                    try {
                                        val key = DocumentPreviews.key(previewHash, owner.session.info.mimeType, owner.fontGeneration)
                                        Triple(cover, key, PreviewFontDependency.from(owner.session))
                                    } catch (failure: Throwable) {
                                        cover.recycle()
                                        throw failure
                                    }
                                }
                                try {
                                    signal.throwIfCanceled()
                                    previews.savePage(key, preview.image, android.graphics.Color.TRANSPARENT,
                                        preview.regions, preview.shadow, fontDependency = dependency)
                                } finally { preview.recycle() }
                            }
                        } catch (_: OutOfMemoryError) { /* Thumbnail is optional. */ }
                        catch (failure: Exception) { if (cancelled(failure, signal)) throw failure }
                        signal.throwIfCanceled()
                        if (version == documentId && generation == renderGeneration) previewSaved = true
                        if (renderWork?.signal === signal) renderWork = null
                        continue
                    }
                    val index = next?.takeUnless { prefetchExhausted } ?: break
                    val wasVisible = index in visiblePages
                    val motionBase = zoomAnimationStart != null
                    capacityRejectedBases.remove(index)
                    attemptedPages.add(index)
                    renderWork = RenderWork(index, signal)
                    observePageBase(baseObservation(index)) { probe ->
                        probe.add(BaseKind.REQUEST, if (pageImages[index] == null) BaseReason.ADMITTED_ABSENT else BaseReason.ADMITTED_RETAINED,
                            before = observedBase(probe, pageImages[index]), budget = admittedBudget,
                            wanted = wanted, history = pageImageRecency,
                            pose = listOf(pose.zoom.toRawBits(), pose.rotation, cropMargins.compareTo(false),
                                appearance.mode.ordinal, baseWidth), triggerPage = index)
                    }
                    var result: Bitmap? = null
                    var themeContext: RegionThemeContext? = null
                    var renderWarnings: List<String> = emptyList()
                    var renderedFontUsage: DocumentFontUsage? = null
                    var wordBase: app.smallthingz.alldoc.render.WordReaderRetainedBase? = null
                    var pdfSource: PdfReaderSource? = null
                    val previousImage = pageImages[index]
                    val recoverAuthoredPdf = previousImage?.pdfAuthoredRetry == true
                    if (recoverAuthoredPdf && previousImage != null) {
                        // Consume before dispatch; failed/cancelled work cannot grant a later zoom.
                        if (app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING)
                            writeObservedBaseMap(pageImages + (index to previousImage.copy(pdfAuthoredRetry = false)), BaseReason.RETRY_CONSUMED)
                        else pageImages = pageImages + (index to previousImage.copy(pdfAuthoredRetry = false))
                    }
                    var crop = if (cropMargins) previousImage?.crop else null
                    val discoverCrop = cropMargins && previousImage == null
                    var requestedWidth = 1
                    var rasterResampled = false
                    var authoredBase: Bitmap? = null
                    val singleLeasePdf = authoredPdf?.takeIf {
                        index !in pageAspects && (index == page && pageImages.isEmpty() ||
                            pose.zoom == 1f && previousImage == null && index != page && index !in visiblePages)
                    }
                    try {
                        if (themedOffice && officeDisplay?.readerFormat == OfficeReaderFormat.PPTX) {
                            if (index != page && index !in visiblePages) continue
                            recordSlideDemand(officeDisplay, appearance)
                            signal.throwIfCanceled()
                            if (!foreground || !readerVisible || textMode || exportBlocksReading ||
                                generation != renderGeneration || current !== owner ||
                                index != page && index !in visiblePages) continue
                        }
                        // PDF layout geometry survives raster eviction and width/appearance upgrades.
                        // Cropped layout aspects are not source geometry; keep their normal query path.
                        val retainedPdfAspect = if (pdf != null && !cropMargins) pageAspects[index] else null
                        val aspect = retainedPdfAspect ?: traceFirstOpenOperation("AllDoc.page.aspect.dispatch.wall") {
                            withContext(Dispatchers.IO) {
                                traceFirstOpenOperation("AllDoc.page.aspect.worker.wall") {
                                    renderLock.withLock {
                                        traceFirstOpenStage("AllDoc.page.aspect.locked") {
                                            signal.throwIfCanceled()
                                            if (singleLeasePdf != null) {
                                                var measured: Float? = null
                                                authoredBase = traceReaderStage("AllDoc.page.raster") {
                                                    singleLeasePdf.renderAuthoredPage(index, signal) { pageAspect ->
                                                        measured = pageAspect
                                                        renderWidth(pageAspect, admittedBudget, baseWidth, pose).also { requestedWidth = it }
                                                    }
                                                }
                                                if (authoredBase != null) return@withLock checkNotNull(measured)
                                            }
                                            fitRenderer?.fitPageAspect(index, signal) ?: owner.session.pageAspect(index, appearance, signal)
                                        }
                                    }
                                }
                            }
                        }
                        signal.throwIfCanceled()
                        if (generation != renderGeneration || version != documentId) break
                        if (!cropMargins || index !in pageAspects) rememberAspect(index, aspect)
                        // A wider visible range can keep this first raster while lowering its cap.
                        val rasterBudget = if (authoredPdf != null && singleLeasePdf == null &&
                            retainedPdfAspect == null && previousImage == null && wasVisible &&
                            pose.zoom == 1f && viewport.zoom == pose.zoom && viewport.rotation == pose.rotation &&
                            current === owner && appearance == effectiveSettings && !hideMargins &&
                            index in visiblePages && missingVisiblePage(index)) {
                            minOf(admittedBudget, pageBudget())
                        } else admittedBudget
                        traceFirstOpenOperation("AllDoc.page.base.dispatch.wall") {
                            withContext(Dispatchers.IO) {
                                traceFirstOpenOperation("AllDoc.page.base.worker.wall") {
                                    renderLock.withLock {
                                        traceFirstOpenStage("AllDoc.page.base.locked") {
                                            var pdfMarginProbe: PdfMarginProbe? = null
                                            fun raster(width: Int, authoredProbe: Boolean = false,
                                                reuseProbe: PdfMarginProbe? = null): Bitmap {
                                                signal.throwIfCanceled()
                                                requestedWidth = width
                                                val image = authoredBase?.also { authoredBase = null } ?: traceReaderStage("AllDoc.page.raster") {
                                                    if (authoredProbe && renderer == null && pdfPalette != null) {
                                                        val probe = pdfDisplay?.renderAuthoredMarginProbe(index, width, signal)
                                                        pdfMarginProbe = probe
                                                        if (probe != null) return@traceReaderStage probe.bitmap
                                                    }
                                                    if (pdfDisplay != null && pdfPalette != null && !authoredProbe) {
                                                        val rendered = if (reuseProbe == null) {
                                                            pdfDisplay.readerBase(index, width, pdfPalette.background, pdfPalette.foreground,
                                                                signal, pdfRoughness)
                                                        } else pdfDisplay.readerBaseFromMarginProbe(index, width, pdfPalette.background,
                                                            pdfPalette.foreground, reuseProbe, signal, pdfRoughness)
                                                        pdfSource = rendered.source
                                                        rendered.bitmap
                                                    } else if (drawSemanticPage) owner.session.renderPage(index, width, appearance, signal)
                                                    else if (renderer == null) owner.session.renderDiagramSourceBeforeTheme(index, width, appearance, signal)
                                                        ?: owner.session.renderPage(index, width, ThemeSettings(ReadingMode.ORIGINAL), signal)
                                                    else {
                                                        val settings = ThemeSettings(ReadingMode.ORIGINAL)
                                                        val rendered = if (themedOffice && !authoredProbe)
                                                            requireNotNull(officeDisplay).readerBase(index, width, appearance, generation,
                                                                fitRenderer != null, signal)
                                                        else fitRenderer?.renderFitPage(index, width, settings, signal)
                                                            ?: renderer.renderPageWithFontUsage(index, width, settings, signal)
                                                        wordBase = rendered.wordBase
                                                        renderedFontUsage = rendered.fontUsage?.takeIf {
                                                            it.page == index && it.generation == owner.fontGeneration
                                                        }
                                                        rendered.bitmap
                                                    }
                                                }
                                                try {
                                                    if (image.allocationByteCount <= rasterBudget) return image
                                                    val scale = kotlin.math.sqrt(rasterBudget.toDouble() / image.allocationByteCount) * .99
                                                    val reduced = Bitmap.createScaledBitmap(image,
                                                        (image.width * scale).toInt().coerceAtLeast(1),
                                                        (image.height * scale).toInt().coerceAtLeast(1), true)
                                                    if (reduced !== image) {
                                                        image.recycle()
                                                        rasterResampled = true
                                                    }
                                                    requestedWidth = (requestedWidth * scale).toInt().coerceAtLeast(1)
                                                    return reduced
                                                } catch (failure: Throwable) { image.recycle(); throw failure }
                                            }
                                            val target = if (authoredBase != null) requestedWidth
                                                else renderWidth(aspect, rasterBudget, baseWidth, pose, crop)
                                            val firstWidth = if (discoverCrop) pageMarginProbeWidth(target, aspect) else target
                                            var image = raster(firstWidth, authoredProbe = discoverCrop)
                                            try {
                                                if (discoverCrop) {
                                                    crop = detectPageMargins(image, signal)
                                                    val detail = renderWidth(aspect, rasterBudget, baseWidth, pose, crop)
                                                    // A fitted Word page uses its final crop width even when the probe is close.
                                                    val replaceProbe = if (fitRenderer != null) firstWidth != detail else requestedWidth < detail * .8
                                                    if (replaceProbe || themedOffice || pdfDisplay != null) {
                                                        val reuseProbe = pdfMarginProbe?.takeIf {
                                                            !rasterResampled && firstWidth == detail && it.bitmap === image
                                                        }
                                                        if (reuseProbe == null) image.recycle()
                                                        image = raster(detail, reuseProbe = reuseProbe)
                                                    }
                                                }
                                            } catch (failure: Throwable) { if (!image.isRecycled) image.recycle(); throw failure }
                                            result = if (pdfSource != null || drawSemanticPage && !rasterResampled) image else {
                                                try { owner.session.themePage(index, image, appearance, signal) }
                                                catch (failure: Throwable) { if (!image.isRecycled) image.recycle(); throw failure }
                                            }
                                            signal.throwIfCanceled()
                                            themeContext = owner.session.pageThemeContext(index, appearance, signal)
                                            renderWarnings = owner.session.info.warnings
                                        }
                                    }
                                    signal.throwIfCanceled()
                                    requireNotNull(result).prepareToDraw()
                                }
                            }
                        }
                        signal.throwIfCanceled()
                        // A label request can publish its matching bitmap while an ordinary fit is rendering.
                        if (pose.zoom == 1f && owner.session.fittedPageRasterWidthLimit != null &&
                            previousImage?.renderedLabels == null && pageImages[index]?.renderedLabels != null) continue
                        if (version != documentId || current !== owner || generation != renderGeneration) continue
                        if (motionBase && rasterTargetChanged(pose, viewport)) {
                            // A subsequent pinch owns a different target. Recycle this unpublished
                            // fit raster and let settlement render the final tier.
                            attemptedPages.remove(index)
                            continue
                        }
                        val publicationOrder = pageOrder()
                        if (index in publicationOrder) {
                            val publishedPdf = pageImages[index]?.pdfAppliedSource
                            val replacementPdf = pdfSource
                            if (publishedPdf != null && replacementPdf != null && pdfPalette != null &&
                                publishedPdf.keepsAppliedAppearance(replacementPdf, pdfPalette.background,
                                    pdfPalette.foreground, pdfRoughness)) {
                                // A non-cancelled derivative/reopen failure may return a valid authored
                                // fallback. Do not publish it over same-policy semantic pixels. Keep
                                // the last base (and any still-matching detail); the existing Retry owns
                                // recovery. Finally recycles only this unpublished fallback bitmap.
                                failedBasePages = failedBasePages + index
                                syncPage()
                                continue
                            }
                            val authoredPdfSource = pageImages[index]?.pdfAuthoredSource
                            val explicitAuthoredRecovery = recoverAuthoredPdf &&
                                pageImages[index]?.bitmap === previousImage?.bitmap &&
                                authoredPdfSource === previousImage?.pdfAuthoredSource
                            if (!explicitAuthoredRecovery && authoredPdfSource != null &&
                                replacementPdf != null && pdfPalette != null &&
                                authoredPdfSource.keepsAuthoredAppearance(replacementPdf, pdfPalette.background,
                                    pdfPalette.foreground, pdfRoughness, pageImages.getValue(index).pdfRequestedRoughness)) {
                                // Retain authored base/details across automatic zoom. The unpublished
                                // themed upgrade is disposed by finally; a deliberate Retry can recover.
                                failedBasePages = failedBasePages + index
                                syncPage()
                                continue
                            }
                            val image = requireNotNull(result)
                            val bounds = crop
                            // Bitmap dimensions are rounded at each raster resolution. Using them
                            // for layout moves the page whenever an asynchronous upgrade arrives.
                            rememberAspect(index, pageDisplayAspect(aspect, bounds?.width() ?: 1f, bounds?.height() ?: 1f))
                            val candidates = pageImages + (index to ReaderPageImage(image, crop, requestedWidth, themeContext,
                                fontUsage = renderedFontUsage, wordBase = wordBase, pdfSource = pdfSource,
                                pdfRequestedRoughness = pdfRoughness,
                                wordFit = if (fitRenderer != null) WordPageFit(baseWidth, pose.rotation % 2 != 0, rasterBudget) else null,
                                unscaledAuthoredPdf = authoredPdf != null && !rasterResampled))
                            val retained = retainPageImages(candidates, publicationOrder)
                            // A fit PDF neighbour is optional. Keep one recent drawable page
                            // outside the current window and its lookahead for a reverse visit.
                            val optionalFitPdf = pdf != null && viewport.zoom == 1f && index != page && index !in visiblePages
                            val recentOutsideOrder = if (optionalFitPdf)
                                pageImageRecency.firstOrNull { it !in publicationOrder && it in pageImages }
                            else null
                            // The range can widen while lookahead is in flight. Keep the
                            // other drawable neighbor until its budgeted replacement is ready.
                            val losesCachedNeighbor = optionalFitPdf && publicationOrder.any { neighbor ->
                                neighbor != index && neighbor != page && neighbor !in visiblePages &&
                                    neighbor !in retained && pageImages[neighbor]?.bitmap?.isRecycled == false
                            }
                            var observedRejection: BaseReason? = null
                            val rejected = when {
                                index !in retained -> {
                                    if (app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING)
                                        observedRejection = BaseReason.CANDIDATE_REJECTED
                                    true
                                }
                                recentOutsideOrder != null && recentOutsideOrder !in retained -> {
                                    if (app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING)
                                        observedRejection = BaseReason.HISTORY_PROTECTED
                                    true
                                }
                                losesCachedNeighbor -> {
                                    if (app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING)
                                        observedRejection = BaseReason.NEIGHBOR_PROTECTED
                                    true
                                }
                                previousImage != null && pageImages.keys.any {
                                    (it == page || it in visiblePages) && it !in retained
                                } -> {
                                    if (app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING)
                                        observedRejection = BaseReason.VISIBLE_PROTECTED
                                    true
                                }
                                else -> false
                            }
                            if (rejected) {
                                observePageBase(baseObservation()) { probe ->
                                    probe.add(BaseKind.PUBLICATION_REJECTED, checkNotNull(observedRejection),
                                        before = observedBase(probe, pageImages[probe.page]),
                                        after = observedBase(probe, retained[probe.page]),
                                        budget = pageCacheBudget, charged = chargedPageBytes(retained),
                                        wanted = publicationOrder, history = pageImageRecency,
                                        result = false, triggerPage = index)
                                }
                                // Both PdfSession authored paths share the sizing contract. For
                                // themed output, only an applied immutable derivative can seed it.
                                val exactPdf = when {
                                    authoredPdf != null && replacementPdf == null &&
                                        owner.session.originalPdfRasterOwner === authoredPdf -> authoredPdf
                                    replacementPdf?.applied == true && replacementPdf.immutableSnapshot -> pdfDisplay
                                    else -> null
                                }
                                if (index in retained && recentOutsideOrder != null && recentOutsideOrder !in retained &&
                                    !losesCachedNeighbor && previousImage == null && index !in pageImages &&
                                    !cropMargins && !hideMargins && !rasterResampled && themeContext == null &&
                                    pose.zoom == 1f &&
                                    !signal.isCanceled && version == documentId && generation == renderGeneration &&
                                    current === owner && appearance == effectiveSettings && rasterBudget == pageBudget() &&
                                    pageAspects[index]?.let { renderWidth(it, rasterBudget) } == requestedWidth &&
                                    image.config == Bitmap.Config.ARGB_8888 &&
                                    image.allocationByteCount.toLong() == image.width.toLong() * image.height * 4L &&
                                    exactPdf?.matchesCachedAuthoredRaster(index, image) { requestedWidth } == true) {
                                    rejectedPdfPrefetch = RejectedPdfPrefetch(index, version, generation, WeakReference(owner),
                                        appearance, rasterBudget, requestedWidth, publicationOrder,
                                        publicationOrder.filter { it == page || it in visiblePages },
                                        pageImageRecency, detailRequests, WeakReference(pageImages))
                                }
                                // Only a successful first raster rejected for bytes may recover once after
                                // published capacity becomes sufficient. All other failures keep explicit Retry.
                                if (index !in pageImages && (index == page || index in visiblePages)) {
                                    if (index !in retained && previousImage == null && !rasterResampled)
                                        rememberCapacityRejection(index, candidates.getValue(index), owner,
                                            appearance, rasterBudget, pose)
                                    failedBasePages = failedBasePages + index
                                    syncPage()
                                }
                                continue
                            }
                            if (index in failedDetails) {
                                failedDetails = failedDetails - index
                                attemptedDetails.remove(index)
                            }
                            if (previousImage?.themeContext !== retained[index]?.themeContext ||
                                previousImage?.wordBase !== retained[index]?.wordBase ||
                                previousImage?.pdfSource !== retained[index]?.pdfSource) {
                                pageDetails = pageDetails - index
                                attemptedDetails.remove(index)
                            }
                            info = info?.let { it.copy(warnings = (it.warnings + renderWarnings).distinct()) }
                            result = null // Published pixels may still be borrowed by the native view.
                            publishPageImages(retained)
                            requestPageText(index, version, explicit = false)
                            startPageDetails()
                            syncPage()
                            discoverMetadata()
                            if (current === owner) requestDocumentFontUsage()
                        }
                    } catch (_: OutOfMemoryError) {
                        if (!signal.isCanceled && version == documentId && generation == renderGeneration &&
                            current === owner && index in pageOrder()) {
                            capacityRejectedBases.remove(index)
                            failedBasePages = failedBasePages + index
                            if (index == page && index !in pageImages) error = "Not enough memory."
                            syncPage()
                            if (index != page && index !in visiblePages) {
                                // The small cover used to precede prefetch. Still allow its one
                                // optional attempt after adjacent OOM, without another base allocation.
                                prefetchExhausted = true
                                continue
                            }
                        }
                        break
                    } catch (failure: Exception) {
                        if (cancelled(failure, signal)) throw failure
                        val previousErrorRevision = errorRevision
                        val presentation = if (index == page && index !in pageImages && owner.session.info.fidelity == "DIAGRAM") {
                            withContext(Dispatchers.Default) {
                                ErrorPresentation("Could not render this diagram.", failure.stackTraceToString())
                            }
                        } else null
                        if (signal.isCanceled || version != documentId || generation != renderGeneration ||
                            current !== owner || !foreground || !readerVisible || textMode ||
                            exportBlocksReading) break
                        capacityRejectedBases.remove(index)
                        if (zoomAnimationStart != null && !missingPageDuringStableMotion(index)) {
                            // Reconsider this suppressed failure once the zoom settles. A fit-motion
                            // first raster uses ordinary failure/Retry ownership instead of retry churn.
                            attemptedPages.remove(index)
                            break
                        }
                        if (index !in pageOrder()) continue
                        failedBasePages = failedBasePages + index
                        if (index == page && index !in pageImages && errorRevision == previousErrorRevision) {
                            if (presentation == null) error = message(failure) else showError(presentation)
                        }
                        syncPage()
                    } finally {
                        authoredBase?.recycle()
                        result?.recycle()
                        if (renderWork?.signal === signal) renderWork = null
                        // Reconsider a failed or backed-off visible base before optional work.
                        if (!signal.isCanceled && version == documentId && generation == renderGeneration && current === owner)
                            recheckDeferredMetadata()
                    }
                }
            } finally {
                if (renderWork?.signal === signal) renderWork = null
                owner.release()
                if (!signal.isCanceled || officeDisplay?.readerFormat != OfficeReaderFormat.PPTX) startPageDetails()
                if (!signal.isCanceled && version == documentId && generation == renderGeneration && current === owner) {
                    // An exhausted pass (including OOM) cannot service any more bases.
                    recheckDeferredMetadata(waitForBases = false)
                    pageOrder().filter { it in pageImages }.take(2)
                        .forEach { requestPageText(it, version, explicit = false) }
                }
            }
        }
    }

    fun updateSheetPosition(value: SheetPosition, identity: Long = documentId,
        revision: Long = sheetSelectionRevision) {
        if (identity != documentId || info?.supportsSheets != true || revision != sheetSelectionRevision ||
            value.sheet != sheetPosition.sheet) return
        if (workbook?.sheets?.none { it.index == value.sheet } == true) return
        val next = value.normalized()
        val geometry = sheetGeometry?.takeIf { it.sheet.index == next.sheet }
        liveSheetPosition = if (geometry == null) next else next.copy(
            x = next.x.coerceAtMost(geometry.sheet.width), y = next.y.coerceAtMost(geometry.sheet.height))
    }

    fun selectSheet(index: Int, identity: Long = documentId) {
        if (identity != documentId || workbook?.sheets?.none { it.index == index } != false || sheetPosition.sheet == index) return
        pauseSelection()
        sheetSelectionRevision++
        if (sheetCovering) pauseSheets()
        sheetPosition = SheetPosition(index)
        sheetGeometry = null
        sheetFrame = null
        clearSheetRegions()
        sheetRequest = null; sheetVisibleRequest = null; sheetSafePaneHeight = null
        pendingSheet = null
        renderedSheet = null
        sheetsError = null
        startSheetRender()
        flushDocumentState()
    }

    internal fun updateSheetViewport(size: WorksheetSize, density: Float, identity: Long = documentId) {
        if (identity != documentId || info?.supportsSheets != true) return
        sheetVisibleSize = size
        sheetDensity = density
    }

    internal fun setSheetZooming(value: Boolean, identity: Long = documentId,
        revision: Long = sheetSelectionRevision, resume: Boolean = true) {
        if (identity != documentId || revision != sheetSelectionRevision || sheetZooming == value ||
            value && (!sheetMode || !foreground || !readerVisible)) return
        sheetZooming = value
        // Final demand is already stored even when the View deduplicates its last pose.
        // An inactive host still retires its flag, but does not schedule work.
        if (!value && resume) {
            val generation = sheetGeneration
            // Dispatch (not Main.immediate): an end may reenter from the finishing
            // worker's state publication while Task.running is still true.
            viewModelScope.launch(Dispatchers.Main) {
                if (identity == documentId && revision == sheetSelectionRevision &&
                    generation == sheetGeneration && !sheetZooming) startSheetRender()
            }
        }
    }

    fun requestSheetViewport(value: SheetViewport, identity: Long = documentId,
        revision: Long = sheetSelectionRevision, visible: SheetViewport = value,
        motionX: Double = 0.0, motionY: Double = 0.0, safePaneHeight: Double? = null,
        upperViewport: SheetViewport? = null, upperSafeHeight: Double? = null): SheetFrame? {
        traceReaderStage("AllDoc.sheet.panDemand") {
            if (identity != documentId || !sheetMode || revision != sheetSelectionRevision ||
                value.sheet != sheetPosition.sheet) return null
            val request = value.checked()
            val checkedVisible = visible.checked().also { require(it.sheet == request.sheet && it.scale == request.scale) }
            require(safePaneHeight == null || safePaneHeight.isFinite() && safePaneHeight > 0.0)
            val admittedUpper = upperViewport?.checked()?.also {
                require(it.sheet == request.sheet && it.scale == request.scale && it.x == checkedVisible.x &&
                    it.width == checkedVisible.width && it.y <= checkedVisible.y && upperSafeHeight != null &&
                    upperSafeHeight.isFinite() && upperSafeHeight > 0.0)
            }
            val upperChanged = admittedUpper != sheetUpperRequest || upperSafeHeight != sheetUpperSafeHeight
            val seamChanged = safePaneHeight != sheetSafePaneHeight
            val nextMotionX = motionX.takeIf { it.isFinite() } ?: 0.0
            val nextMotionY = motionY.takeIf { it.isFinite() } ?: 0.0
            val coverDemandChanged = request != sheetRequest || checkedVisible != sheetVisibleRequest || seamChanged ||
                nextMotionX != sheetMotionX || nextMotionY != sheetMotionY
            // Visible demand can fit a previously exceeded budget within the same padded request.
            // Identical failing demand must not retry, and geometry failures still need Retry.
            if ((request != sheetRequest || checkedVisible != sheetVisibleRequest || seamChanged) &&
                sheetGeometry?.sheet?.index == request.sheet) sheetsError = null
            if (request != sheetRequest || seamChanged || upperChanged) sheetPrefetchBlocked = false
            if (seamChanged) renderedSheet = null
            sheetRequest = request
            sheetVisibleRequest = checkedVisible
            sheetSafePaneHeight = safePaneHeight
            sheetUpperRequest = admittedUpper
            sheetUpperSafeHeight = upperSafeHeight
            if (admittedUpper != null) sheetUpperAccounting = true
            if (admittedUpper == null) {
                sheetUpperReady = null
                sheetUpperOutgoing = emptyList()
                sheetUpperTiles.clear()
                sheetUpperAppearance = null
            }
            sheetMotionX = nextMotionX
            sheetMotionY = nextMotionY
            // Covered motion can make a missing directional fringe eligible without pendingSheet.
            if (coverDemandChanged || upperChanged) sheetCoverWake?.complete(Unit)
            // Retire optional pixels without ending the gesture that owns the new demand.
            if (sheetCovering) pauseSheets(retireZoom = false)
            val demand = timeWorksheetStage("AllDoc.sheet.snapshotDemand") { snapshotSheetDemand() }
            val admission = optionalSheetAdmission
            if (demand != null && admission != null) {
                val compatible = currentSheetRegions(demand.appearance)
                val missing = HashSet<WorksheetTileKey>()
                for (tile in demand.visible) {
                    if (!compatible || cachedSheetTile(tile) == null) missing.add(tile.key)
                }
                admission.updateMissingVisible(missing)
            }
            val reusedFrame = timeWorksheetStage("AllDoc.sheet.refreshFrame") { refreshSheetFrame(demand) }
            if (coverDemandChanged || upperChanged) refreshSheetUpper(demand)
            timeWorksheetStage("AllDoc.sheet.startRender") { startSheetRender(demand, reusedFrame) }
            return sheetFrame
        }
    }

    fun retrySheet(identity: Long = documentId) {
        if (identity != documentId || !sheetMode) return
        pauseSheets()
        clearSheetRegions(keepUpperDemand = true)
        sheetsError = null
        renderedSheet = null
        startSheetRender()
    }

    private fun clearSheetRegions(keepUpperDemand: Boolean = false) {
        sheetZooming = false
        sheetVisibleTiles.clear()
        sheetTiles.clear()
        if (!keepUpperDemand) {
            sheetUpperRequest = null
            sheetUpperSafeHeight = null
        }
        // Retry keeps the currently presented upper paint alive while it repopulates
        // both caches. It cannot advertise that outgoing paint as a new ready set.
        if (keepUpperDemand) sheetUpperOutgoing = worksheetUpperRegions()
        else sheetUpperOutgoing = emptyList()
        sheetUpperReady = null
        sheetUpperTiles.clear()
        sheetUpperAppearance = null
        sheetHasBoundedTransitionHistory = false
        sheetMotionX = 0.0; sheetMotionY = 0.0
        sheetPrefetchBlocked = false
        sheetRegions = emptyList()
        sheetRegionAppearance = null
        if (sheetFrame == null) sheetFrameAppearance = null
        sheetRegionDocument = -1L
        sheetRegionSelection = -1L
    }

    private fun currentSheetRegions(appearance: ThemeSettings): Boolean =
        sheetRegionDocument == documentId && sheetRegionSelection == sheetSelectionRevision &&
            sheetRegionAppearance == appearance

    private fun cachedSheetTile(tile: WorksheetTile): SheetRaster? = sheetTiles[tile.key]?.takeIf {
        it.viewport == tile.viewport && !it.bitmap.isRecycled
    }

    private fun usesFrozenTilePlan(geometry: SheetGeometry, request: SheetViewport) =
        showFrozenPanes && (geometry.sheet.freezeRows != 0 || geometry.sheet.freezeColumns != 0) &&
            request == (sheetVisibleRequest ?: sheetRequest)

    private fun sheetPlan(request: SheetViewport): WorksheetTilePlan? {
        val geometry = sheetGeometry?.takeIf { it.sheet.index == request.sheet } ?: return null
        return if (usesFrozenTilePlan(geometry, request))
            planFrozenWorksheetTiles(geometry, request, sheetSafePaneHeight, sheetMotionX, sheetMotionY)
        else planWorksheetTiles(request, geometry.sheet.width, geometry.sheet.height, sheetMotionX, sheetMotionY)
    }

    private fun sheetFringe(request: SheetViewport, spare: Long, demand: SheetDemandPlan?): List<WorksheetTile> {
        val geometry = sheetGeometry?.takeIf { it.sheet.index == request.sheet } ?: return emptyList()
        val right = kotlin.math.ceil(geometry.sheet.width * request.scale).toLong()
        val bottom = kotlin.math.ceil(geometry.sheet.height * request.scale).toLong()
        val cached = HashSet<WorksheetTileKey>()
        for ((key, raster) in sheetTiles) {
            if (key.sheet != request.sheet || key.scale != request.scale) continue
            if (raster.viewport.width.toLong() == minOf(WORKSHEET_TILE_EDGE.toLong(), right - key.gridX * WORKSHEET_TILE_EDGE) &&
                raster.viewport.height.toLong() == minOf(WORKSHEET_TILE_EDGE.toLong(), bottom - key.gridY * WORKSHEET_TILE_EDGE))
                cached.add(key)
        }
        return planWorksheetFringe(geometry, request, usesFrozenTilePlan(geometry, request),
            sheetSafePaneHeight, sheetMotionX, sheetMotionY, spare, cached,
            demand?.visibleFor(request, effectiveSettings))
    }

    fun toggleFrozenPanes(identity: Long = documentId) {
        if (identity != documentId || !sheetMode) return
        showFrozenPanes = !showFrozenPanes
        renderedSheet = null
        val request = sheetRequest
        if (request != null) {
            // Pane changes can reduce required tiles without changing either viewport.
            // Geometry failures still require Retry.
            if (sheetGeometry?.sheet?.index == sheetPosition.sheet) sheetsError = null
            requestSheetViewport(request, identity, sheetSelectionRevision, sheetVisibleRequest ?: request,
                safePaneHeight = sheetSafePaneHeight, upperViewport = sheetUpperRequest, upperSafeHeight = sheetUpperSafeHeight)
            if (sheetUpperRequest != null) refreshSheetUpper()
        }
    }

    private fun snapshotSheetDemand(): SheetDemandPlan? {
        val request = sheetVisibleRequest ?: sheetRequest ?: return null
        val geometry = sheetGeometry?.takeIf { it.sheet.index == request.sheet } ?: return null
        val appearance = effectiveSettings
        val visible = if (usesFrozenTilePlan(geometry, request)) {
            sheetVisibleTiles.clear()
            sheetPlan(request)?.visible ?: return null
        } else {
            sheetVisibleTiles.plan(request, geometry.sheet.width, geometry.sheet.height, sheetMotionX, sheetMotionY)
        }
        return SheetDemandPlan(request, geometry, documentId, sheetSelectionRevision,
            sheetGeneration, appearance, showFrozenPanes, sheetSafePaneHeight, visible)
    }

    private fun SheetDemandPlan.visibleFor(request: SheetViewport, appearance: ThemeSettings): List<WorksheetTile>? =
        visible.takeIf { this.request == request && geometry === sheetGeometry &&
            document == documentId && selection == sheetSelectionRevision && generation == sheetGeneration &&
            this.appearance == appearance && frozenPanes == showFrozenPanes && safePaneHeight == sheetSafePaneHeight &&
            request == (sheetVisibleRequest ?: sheetRequest) && sheetMode }

    private fun sheetUpperCrops(ordinary: List<WorksheetTile>): List<WorksheetUpperCrop> {
        val upper = sheetUpperRequest ?: return emptyList()
        val geometry = sheetGeometry?.takeIf { it.sheet.index == upper.sheet } ?: return emptyList()
        return worksheetUpperCrops(geometry, upper, sheetUpperSafeHeight,
            ordinary.mapTo(HashSet()) { it.key }, showFrozenPanes)
    }

    private fun cachedSheetUpper(crop: WorksheetUpperCrop): SheetRaster? =
        sheetUpperTiles[crop.tile.key]?.takeIf { sheetUpperAppearance == effectiveSettings && crop.accepts(it) }

    private fun refreshSheetUpper(demand: SheetDemandPlan? = null) {
        val request = sheetVisibleRequest
        val upper = sheetUpperRequest
        val frame = sheetFrame
        val appearance = effectiveSettings
        val previous = sheetUpperReady?.rasters.orEmpty().ifEmpty { sheetUpperOutgoing }
        if (request == null || upper == null || frame == null || !foreground || !readerVisible || !sheetMode) {
            sheetUpperReady = null
            return
        }
        val ordinary = demand?.visibleFor(request, appearance) ?: sheetPlan(request)?.visible.orEmpty()
        val crops = sheetUpperCrops(ordinary)
        val keys = crops.mapTo(HashSet()) { it.tile.key }
        sheetUpperTiles.keys.retainAll(keys)
        val prepared = crops.mapNotNull(::cachedSheetUpper)
        val ready = currentSheetRegions(appearance) && sheetFrameAppearance == appearance &&
            frame.viewport.scale == request.scale && ordinary.isNotEmpty() &&
            ordinary.all { cachedSheetTile(it) != null } && prepared.size == crops.size
        if (ready) {
            sheetUpperReady = SheetUpperReady(frame, request, sheetSafePaneHeight, upper,
                sheetUpperSafeHeight, showFrozenPanes, sheetGeneration, appearance, prepared)
            sheetUpperOutgoing = emptyList()
        } else {
            // The last complete paint may still back an armed view while ordinary
            // or upper work catches up. Never use it to arm a different reveal.
            sheetUpperOutgoing = previous
            sheetUpperReady = null
        }
    }

    internal fun worksheetUpperRegions(allowOutgoing: Boolean = true): List<SheetRaster> {
        val ready = sheetUpperReady
        if (ready != null && ready.frame === sheetFrame && ready.ordinary == sheetVisibleRequest &&
            ready.ordinarySafeHeight == sheetSafePaneHeight && ready.upper == sheetUpperRequest &&
            ready.upperSafeHeight == sheetUpperSafeHeight && ready.frozen == showFrozenPanes &&
            ready.generation == sheetGeneration && ready.appearance == effectiveSettings) return ready.rasters
        return if (allowOutgoing) ready?.rasters.orEmpty().ifEmpty { sheetUpperOutgoing } else emptyList()
    }

    internal fun canArmWorksheetUpper(): Boolean {
        val frame = sheetFrame ?: return false
        val request = sheetVisibleRequest ?: return false
        val ordinary = sheetPlan(request)?.visible ?: return false
        val held = frame.regions
        // Once armed, a normal complete replacement at this pose must be able
        // to coexist with the committed picture and at least one native tile.
        val body = held.sumOf(::sheetTileCharge) + ordinary.size * WORKSHEET_TILE_BYTES
        return body + sheetPaintBorrows.outsideBytes(held) +
            3L * WORKSHEET_TILE_BYTES <= sheetRegionBudget
    }

    private fun upperRasterCharge(raster: SheetRaster): Long = raster.bitmap.allocationByteCount.toLong()

    // A cached or outgoing upper fragment may be live even when a previous
    // frame's cache key was removed. Retain the full identity union.
    private fun outsideOrdinaryPaintBytes(guarded: Collection<SheetRaster>): Long =
        if (!sheetUpperAccounting) 0L else sheetPaintBorrows.outsideBytes(guarded)

    private fun upperWork(appearance: ThemeSettings, request: SheetViewport, visible: List<WorksheetTile>): SheetWork? {
        val upper = sheetUpperRequest ?: return null
        val context = sheetRequest ?: return null
        val wanted = sheetUpperCrops(visible)
        val missing = wanted.filter { cachedSheetUpper(it) == null }
        if (missing.isEmpty()) return null
        val bright = wanted.mapNotNull(::cachedSheetUpper)
        val finalCrops = bright.sumOf(::upperRasterCharge) + missing.sumOf { it.bytes }
        val required = visible.mapTo(HashSet()) { it.key }
        val frame = sheetFrame ?: return null
        val borrowed = frame.regions
        val reserve = sheetRegionAllowanceForVisibleTiles(request, visible)
        var ordinaryBytes = sheetTiles.values.sumOf(::sheetTileCharge)
        val release = ArrayList<WorksheetTileKey>()
        // Only differently scaled, unborrowed cache history may give up a
        // resident slot for this seam. A published Java identity stays charged.
        if (ordinaryBytes + finalCrops > reserve && sheetUpperOutgoing.isNotEmpty()) {
            for ((key, raster) in sheetTiles) {
                if (key.scale == request.scale || key in required || borrowed.any { it.bitmap === raster.bitmap }) continue
                ordinaryBytes -= sheetTileCharge(raster)
                release.add(key)
                if (ordinaryBytes + finalCrops <= reserve) break
            }
        }
        if (ordinaryBytes + finalCrops > reserve) return null
        val kept = if (release.isEmpty()) sheetTiles.values else {
            val removed = release.toHashSet()
            sheetTiles.filterKeys { it !in removed }.values
        }
        val protectedBytes = ordinaryBytes + outsideOrdinaryPaintBytes(kept) + missing.sumOf { it.bytes }
        val limit = worksheetRetainedTransitionPixelLimit(sheetRegionBudget, protectedBytes)
        if (missing.any { it.tile.viewport.width.toLong() * it.tile.viewport.height > limit }) return null
        val patch = worksheetPrepareRequiredTilePatch(missing.map { it.tile }, context, limit).patch
        val keys = patch.tiles.mapTo(HashSet()) { it.key }
        return SheetWork(patch.viewport, appearance, patch.tiles, true, request, upper,
            upperCrops = missing.filter { it.tile.key in keys }, upperCacheTrim = release,
            upperSafeHeight = sheetUpperSafeHeight, upperFrozen = showFrozenPanes)
    }

    private fun upperSheetWorkStillOwned(work: SheetWork): Boolean =
        work.upper == null || work.upper == sheetUpperRequest && work.requested == sheetVisibleRequest &&
            work.upperSafeHeight == sheetUpperSafeHeight && work.upperFrozen == showFrozenPanes

    private fun publishSheetUpper(work: SheetWork, pixels: List<Pair<WorksheetTileKey, SheetRaster>>) {
        var transferred = false
        try {
            val request = requireNotNull(sheetVisibleRequest)
            val visible = sheetPlan(request)?.visible.orEmpty()
            val wanted = sheetUpperCrops(visible).mapTo(HashSet()) { it.tile.key }
            val next = LinkedHashMap<WorksheetTileKey, SheetRaster>()
            if (sheetUpperAppearance == work.appearance) next.putAll(sheetUpperTiles.filterKeys { it in wanted })
            for ((key, raster) in pixels) next[key] = raster
            sheetPaintBorrows.publish(pixels.map { it.second }, ::upperRasterCharge)
            transferred = true
            sheetUpperTiles = next
            sheetUpperAppearance = work.appearance
            refreshSheetUpper()
        } finally {
            if (!transferred) pixels.forEach { (_, raster) -> raster.bitmap.recycle() }
        }
    }

    private fun sheetRegionsCover(work: SheetWork, demand: SheetDemandPlan? = null): Boolean =
        currentSheetRegions(work.appearance) &&
            (demand?.visibleFor(work.viewport, work.appearance) ?: sheetPlan(work.viewport)?.visible)
                ?.all { cachedSheetTile(it) != null } == true

    /** True only after the complete published frame passed the ordered tile identity check. */
    private fun refreshSheetFrame(demand: SheetDemandPlan? = null): Boolean {
        val request = sheetVisibleRequest ?: sheetRequest ?: return false
        val appearance = effectiveSettings
        val visible = demand?.visibleFor(request, appearance) ?: sheetPlan(request)?.visible ?: return false
        val old = sheetFrame
        // Repeated covered demand must keep the published borrow, not rebuild an equal
        // region list/frame. Visit cache entries in the same order to preserve LRU touches;
        // a changed owner, appearance, tile, viewport or recycled bitmap takes the full path.
        if (old != null && old.viewport.sheet == request.sheet && old.viewport.scale == request.scale &&
            sheetFrameAppearance == appearance && currentSheetRegions(appearance) &&
            visible.isNotEmpty() && old.regions.size == visible.size &&
            visible.indices.all { cachedSheetTile(visible[it]) === old.regions[it] }) {
            sheetRegions = old.regions
            return true
        }
        val sources = visible.mapNotNull(::cachedSheetTile)
        if (sources.isEmpty() || !currentSheetRegions(appearance)) return false
        val covered = sources.size == visible.size
        if (!covered && old != null &&
            (old.viewport.scale != request.scale || sheetFrameAppearance != appearance)) return false
        val primary = sources.firstOrNull { it.bitmap === old?.bitmap } ?: sources.first()
        val frame = SheetFrame(primary.bitmap, primary.viewport, sources)
        sheetRegions = sources
        // Publish frame metadata before the notifying setter can resume a collector.
        sheetFrameAppearance = appearance
        if (frame != old) {
            sheetPaintBorrows.publish(frame.regions, ::sheetTileCharge)
            sheetFrame = frame
        }
        return false
    }

    private fun satisfyCachedSheet(work: SheetWork, demand: SheetDemandPlan? = null) {
        refreshSheetFrame(demand)
        markSheetSatisfied(work)
    }

    private fun markSheetSatisfied(work: SheetWork) {
        returnSheetTransitionHistoryToSteadyAllowance(work)
        renderedSheet = work
        pendingSheet = null
        sheetsLoading = false
    }

    private fun sheetRasterBytes(viewport: SheetViewport): Long = viewport.width.toLong() * viewport.height * 4L
    // A partial sheet-edge cell still consumes one grid slot. Charging its full slot keeps
    // a one-pixel-wide sheet from accumulating tens of thousands of per-frame draw entries.
    private fun sheetTileCharge(raster: SheetRaster): Long =
        maxOf(WORKSHEET_TILE_BYTES, raster.bitmap.allocationByteCount.toLong())

    private fun sheetRegionAllowance(viewport: SheetViewport, demand: SheetDemandPlan? = null): Long {
        val tiles = demand?.visibleFor(viewport, effectiveSettings) ?: sheetPlan(viewport)?.visible
        return sheetRegionAllowanceForVisibleTiles(viewport, tiles)
    }

    /** Reserve the unchanged original/themed/output envelope, including the temporary split
     * copies. Required visible pixels win; optional history/fringe uses only spare bytes. */
    private fun sheetRegionAllowanceForVisibleTiles(viewport: SheetViewport, tiles: List<WorksheetTile>?): Long {
        val visible = (tiles ?: return 0L).size * WORKSHEET_TILE_BYTES
        val ordinary = sheetRequest?.takeIf { it.sheet == viewport.sheet && it.scale == viewport.scale } ?: viewport
        val largestPatch = maxOf(512, ordinary.width).toLong() * maxOf(512, ordinary.height) * 4L
        return maxOf(visible, sheetRegionBudget - 3L * largestPatch)
    }

    private fun trimSheetRegions() {
        val request = sheetVisibleRequest ?: sheetRequest
        val keep = request?.let { sheetPlan(it)?.visible?.mapTo(HashSet()) { tile -> tile.key } }.orEmpty()
        // Keep lookup entries for pixels the published frame already owns. Dropping only
        // their keys cannot release those bitmaps, but forces a rerender on zoom reversal.
        // Retain existing entries only: never import a fallback from a different cache owner/theme.
        val held = sheetFrame?.regions?.toHashSet().orEmpty()
        sheetTiles.entries.removeAll { (key, raster) -> key !in keep && raster !in held }
        // A fallback absent from this cache remains separately charged during a transition.
        if (request != null && sheetRegionsCover(SheetWork(request, effectiveSettings))) refreshSheetFrame()
        sheetRegions = sheetFrame?.regions.orEmpty()
        renderedSheet = request?.let { SheetWork(it, effectiveSettings) }?.takeIf { sheetRegionsCover(it) }
        if (sheetUpperRequest != null) refreshSheetUpper()
    }

    private fun fallbackCharge(cache: Map<WorksheetTileKey, SheetRaster>, request: SheetViewport,
        appearance: ThemeSettings): Long {
        val ready = sheetFrame ?: return 0L
        if (ready.viewport.scale == request.scale && sheetFrameAppearance == appearance) return 0L
        val identities = java.util.IdentityHashMap<Bitmap, Boolean>()
        cache.values.forEach { identities[it.bitmap] = true }
        var bytes = 0L
        for (raster in ready.regions) if (identities.put(raster.bitmap, true) == null) bytes += sheetTileCharge(raster)
        return bytes
    }

    private fun trimSheetTileHistory(cache: MutableMap<WorksheetTileKey, SheetRaster>, allowance: Long,
        protected: (Map.Entry<WorksheetTileKey, SheetRaster>) -> Boolean) {
        var bytes = cache.entries.sumOf { if (protected(it)) 0L else sheetTileCharge(it.value) }
        val oldest = cache.entries.iterator()
        while (bytes > allowance && oldest.hasNext()) {
            val entry = oldest.next()
            if (protected(entry)) continue
            bytes -= sheetTileCharge(entry.value)
            oldest.remove() // The View or render thread may still borrow these GC-owned pixels.
        }
    }

    private fun returnSheetTransitionHistoryToSteadyAllowance(work: SheetWork) {
        if (!sheetHasBoundedTransitionHistory) return
        val visible = sheetPlan(work.requested)?.visible
        val requiredKeys = visible?.mapTo(HashSet()) { it.key }.orEmpty()
        val held = sheetFrame?.regions?.toHashSet().orEmpty()
        val keep: (Map.Entry<WorksheetTileKey, SheetRaster>) -> Boolean = { it.key in requiredKeys || it.value in held }
        val committed = sheetTiles.entries.sumOf { if (keep(it)) sheetTileCharge(it.value) else 0L } +
            fallbackCharge(sheetTiles, work.requested, work.appearance)
        val history = (sheetRegionAllowanceForVisibleTiles(work.requested, visible) - committed).coerceAtLeast(0L)
        trimSheetTileHistory(sheetTiles, history, keep)
        if (sheetUpperRequest != null) refreshSheetUpper()
        sheetHasBoundedTransitionHistory = false
    }

    private fun boundedSheetWorkStillOwned(work: SheetWork): Boolean {
        val transition = work.boundedTransition ?: return true
        return sheetFrame === transition.retained && sheetRequest == transition.ordinary &&
            transition.demand.visibleFor(work.requested, effectiveSettings) != null
    }

    private fun prepareSheetTransitionRaster(work: SheetWork, transition: SheetBoundedTransition) {
        val held = java.util.IdentityHashMap<Bitmap, Boolean>()
        sheetFrame?.regions?.forEach { held[it.bitmap] = true }
        val visible = if (currentSheetRegions(work.appearance))
            transition.demand.visible.mapTo(HashSet()) { it.key } else emptySet()
        val history = sheetRegionBudget - worksheetRequiredPatchReserve(work.viewport) - transition.protectedBytes
        // Make room before raster allocation. Preserve both generations' required entries.
        trimSheetTileHistory(sheetTiles, history) { it.key in visible || held.containsKey(it.value.bitmap) }
    }

    private fun patchWork(tiles: List<WorksheetTile>, request: SheetViewport,
        appearance: ThemeSettings, optional: Boolean): SheetWork {
        val geometry = requireNotNull(sheetGeometry).sheet
        val ordinary = sheetRequest ?: request
        val patch = worksheetFringePatch(tiles.first(), ordinary, geometry.width, geometry.height)
        val left = kotlin.math.round(patch.x * patch.scale).toLong()
        val top = kotlin.math.round(patch.y * patch.scale).toLong()
        val admitted = tiles.filter { it.pixelLeft >= left && it.pixelTop >= top &&
            it.pixelLeft + it.viewport.width <= left + patch.width &&
            it.pixelTop + it.viewport.height <= top + patch.height }
        return SheetWork(patch, appearance, admitted, optional, request)
    }

    /** Retained pixels may defer refinement during pinch, never uncovered visible demand.
     * Keep the exact-scale cache/finish oracle separate from this conservative draw proof. */
    private fun deferSheetZoomRefinement(appearance: ThemeSettings): Boolean {
        if (!sheetZooming || selectionPreemptsPrefetch() || !currentSheetRegions(appearance) ||
            sheetFrameAppearance != appearance) return false
        val request = sheetVisibleRequest ?: return false
        val geometry = sheetGeometry?.takeIf { it.sheet.index == request.sheet } ?: return false
        val frame = sheetFrame ?: return false
        if (frame.viewport.sheet != request.sheet || frame.viewport.scale == request.scale || frame.regions.isEmpty()) return false
        if (frame.regions.any { it.bitmap.isRecycled || it.bitmap.width != it.viewport.width ||
                it.bitmap.height != it.viewport.height }) return false
        return worksheetPaneRequests(geometry, request, showFrozenPanes, sheetSafePaneHeight).all { pane ->
            worksheetRetainedRegionsCover(pane, frame.regions.size) { frame.regions[it].viewport }
        }
    }

    /** Replan after every completion. A finite one-ring frontier can never stay ahead of
     * newer visible demand, and it never restarts a healthy native workbook for a pan. */
    private fun nextSheetWork(appearance: ThemeSettings, demand: SheetDemandPlan? = null,
        preparedRequired: WorksheetPreparedRequiredPatch? = null, checkZoomDeferral: Boolean = true,
        savePreparedRequired: ((WorksheetPreparedRequiredPatch) -> Unit)? = null): SheetWork? {
        val request = sheetVisibleRequest ?: sheetRequest ?: return null
        val visible = demand?.visibleFor(request, appearance) ?: sheetPlan(request)?.visible ?: return null
        val compatible = currentSheetRegions(appearance)
        val retained = sheetFrame?.takeIf { it.viewport.scale != request.scale || sheetFrameAppearance != appearance }
        var targetBytes = visible.size * WORKSHEET_TILE_BYTES
        val missing = if (!compatible) visible else {
            var required: ArrayList<WorksheetTile>? = null
            for (tile in visible) {
                val cached = cachedSheetTile(tile)
                if (cached != null) {
                    if (retained != null || sheetUpperAccounting)
                        targetBytes += sheetTileCharge(cached) - WORKSHEET_TILE_BYTES
                    continue
                }
                val batch = required ?: ArrayList<WorksheetTile>().also { required = it }
                batch.add(tile)
            }
            required.orEmpty()
        }
        if (missing.isNotEmpty()) {
            if (checkZoomDeferral && deferSheetZoomRefinement(appearance)) return null
            var transition: SheetBoundedTransition? = null
            var pixelLimit = Long.MAX_VALUE
            val protectedFrame = retained ?: sheetFrame?.takeIf { sheetUpperAccounting }
            if (protectedFrame != null || sheetUpperAccounting) {
                // A sheet switch retires the old ordinary frame before the new
                // geometry arrives. It does not retire detached painted pixels.
                val held = protectedFrame?.regions.orEmpty()
                val guarded = ArrayList<SheetRaster>(visible.size + held.size)
                if (compatible) for (tile in visible) cachedSheetTile(tile)?.let(guarded::add)
                val seen = java.util.IdentityHashMap<Bitmap, Boolean>()
                guarded.forEach { seen[it.bitmap] = true }
                val retainedBytes = held.sumOf {
                    if (seen.put(it.bitmap, true) == null) sheetTileCharge(it) else 0L
                }
                guarded.addAll(held)
                val outside = outsideOrdinaryPaintBytes(guarded)
                val protectedBytes = retainedBytes + targetBytes + outside
                if (outside > 0 || (protectedFrame != null &&
                        protectedBytes > sheetRegionAllowanceForVisibleTiles(request, visible))) {
                    pixelLimit = worksheetRetainedTransitionPixelLimit(sheetRegionBudget, protectedBytes)
                    if (missing.any { it.viewport.width.toLong() * it.viewport.height > pixelLimit }) {
                        // An armed picture remains committed. A cap that cannot
                        // fit even the smallest admitted ordinary tile cannot
                        // safely advance demand or move the painted frozen band.
                        if (outside > 0 && sheetUpperRequest != null) return null
                        throw IllegalArgumentException("Worksheet transition exceeds the pixel memory budget")
                    }
                    val transitionDemand = SheetDemandPlan(request, requireNotNull(sheetGeometry), documentId,
                        sheetSelectionRevision, sheetGeneration, appearance, showFrozenPanes, sheetSafePaneHeight, visible)
                    transition = SheetBoundedTransition(transitionDemand, sheetRequest, protectedFrame, protectedBytes, outside)
                }
            }
            val required = worksheetPrepareRequiredTilePatch(missing, sheetRequest ?: request, pixelLimit, preparedRequired)
            savePreparedRequired?.invoke(required)
            return SheetWork(required.patch.viewport, appearance, required.patch.tiles, requested = request,
                boundedTransition = transition)
        }
        satisfyCachedSheet(SheetWork(request, appearance), demand)
        if (sheetPrefetchBlocked || selectionPreemptsPrefetch()) return null
        if (!sheetZooming) upperWork(appearance, request, visible)?.let { return it }
        val resident = sheetTiles.values.sumOf(::sheetTileCharge) + outsideOrdinaryPaintBytes(sheetTiles.values)
        val spare = (sheetRegionAllowance(request, demand) - resident).coerceAtLeast(0L)
        if (spare < WORKSHEET_TILE_BYTES || sheetUpperOutgoing.isNotEmpty()) return null
        if (sheetMotionX == 0.0 && sheetMotionY == 0.0) return null
        val fringe = sheetFringe(request, spare, demand)
        if (fringe.isEmpty()) return null
        return patchWork(fringe, request, appearance, optional = true)
    }

    /** Every tile is an integer crop of the unchanged native whole-patch theme result.
     * No tile-local classifier, sampling tier, or paper-grain reset is introduced here. */
    private fun publishSheetTiles(pixels: List<Pair<WorksheetTile, Bitmap>>, work: SheetWork) {
        traceReaderStage("AllDoc.sheet.publishTiles") {
            var transferred = false
            try {
                // Build the replacement before touching a published cache. Allocation failure may
                // release only these newly rendered pixels, never a View's existing borrows.
                val next = java.util.LinkedHashMap<WorksheetTileKey, SheetRaster>(16, .75f, true)
                if (currentSheetRegions(work.appearance)) next.putAll(sheetTiles)
                for ((tile, bitmap) in pixels) if (next[tile.key]?.viewport != tile.viewport)
                    next[tile.key] = SheetRaster(bitmap, tile.viewport)
                val request = sheetVisibleRequest ?: sheetRequest ?: work.requested
                val plannedVisible = sheetPlan(request)?.visible
                val visible = plannedVisible.orEmpty()
                val protected = visible.mapTo(HashSet()) { it.key }
                val steadyAllowance = sheetRegionAllowanceForVisibleTiles(request, plannedVisible)
                val allowance = if (work.boundedTransition == null) steadyAllowance
                    else sheetRegionBudget - worksheetRequiredPatchReserve(work.viewport) -
                        work.boundedTransition.outsideBytes
                val fallback = fallbackCharge(next, request, work.appearance)
                var bytes = next.values.sumOf(::sheetTileCharge) + fallback
                val old = sheetFrame
                val holding = old != null && (old.viewport.scale != request.scale || sheetFrameAppearance != work.appearance)
                val held = if (holding) java.util.IdentityHashMap<Bitmap, Boolean>().also { identities ->
                    old!!.regions.forEach { identities[it.bitmap] = true }
                } else null
                val oldest = next.entries.iterator()
                while (bytes > allowance && oldest.hasNext()) {
                    val entry = oldest.next()
                    if (entry.key in protected || held?.containsKey(entry.value.bitmap) == true) continue
                    bytes -= sheetTileCharge(entry.value)
                    oldest.remove() // Published images remain borrowed and GC-owned.
                }
                val protectedBytes = next.entries.sumOf { entry ->
                    if (entry.key in protected || held?.containsKey(entry.value.bitmap) == true)
                        sheetTileCharge(entry.value) else 0L
                }
                require(protectedBytes + fallback <= allowance) {
                    "Worksheet zoom exceeds the pixel memory budget"
                }
                val regions = visible.mapNotNull { tile -> next[tile.key]?.takeIf { it.viewport == tile.viewport } }
                val primary = regions.firstOrNull { it.bitmap === sheetFrame?.bitmap } ?: regions.firstOrNull()
                // A complete collection already touched every required key in order.
                // On partial coverage, keep the original prefix touches before the first miss.
                val covered = regions.size == visible.size || visible.all { next[it.key]?.viewport == it.viewport }
                val ready = primary?.let { SheetFrame(it.bitmap, it.viewport, regions) }
                val boundedHistory = work.boundedTransition != null || sheetHasBoundedTransitionHistory
                if (covered && boundedHistory) {
                    // The old frame stays alive through publication. Its cache entries can now
                    // compete as ordinary history before the next steady-state raster request.
                    val history = (steadyAllowance - regions.sumOf(::sheetTileCharge)).coerceAtLeast(0L)
                    trimSheetTileHistory(next, history) { it.key in protected }
                }
                // A zoom must not replace its ready frame with a partially supplied new scale.
                // First-open/same-scale progress may publish without discarding accepted pixels.
                val frame = if (covered || !holding) ready ?: sheetFrame else sheetFrame
                val rendered = if (covered) SheetWork(request, work.appearance) else null
                transferred = true
                sheetHasBoundedTransitionHistory = boundedHistory && !covered
                sheetTiles = next
                sheetRegions = frame?.regions.orEmpty()
                sheetRegionAppearance = work.appearance
                sheetRegionDocument = documentId
                sheetRegionSelection = sheetSelectionRevision
                // Retained old pixels keep their old appearance; new pixels publish both
                // identities coherently before sheetFrame notifies immediate observers.
                if (frame === ready) sheetFrameAppearance = work.appearance
                if (frame != null) sheetPaintBorrows.publish(frame.regions, ::sheetTileCharge)
                sheetFrame = frame
                renderedSheet = rendered
                if (covered) { pendingSheet = null; sheetsLoading = false }
                if (sheetUpperRequest != null) refreshSheetUpper()
            } finally {
                if (!transferred) pixels.forEach { (_, bitmap) -> bitmap.recycle() }
            }
        }
    }

    /** One active render and the newest pending viewport; panning never restarts a busy worker. */
    private fun startSheetRender(demand: SheetDemandPlan? = null, reusedFrame: Boolean = false) {
        if (!sheetMode || !foreground || !readerVisible || exportBlocksReading || preparingPrint || sheetsError != null) return
        // Reuse one visible plan for covered wakes that did not arrive through viewport admission.
        // Keep the incompatible-cache short circuit and all demand identity checks unchanged.
        val visibleDemand = timeWorksheetStage("AllDoc.sheet.startCoverage") {
            val visibleDemand = demand ?: if (currentSheetRegions(effectiveSettings)) snapshotSheetDemand() else null
            (sheetVisibleRequest ?: sheetRequest)?.let { request ->
                val work = SheetWork(request, effectiveSettings)
                if (reusedFrame && demand?.visibleFor(request, work.appearance) != null) {
                    markSheetSatisfied(work)
                } else if (sheetRegionsCover(work, visibleDemand)) {
                    satisfyCachedSheet(work, visibleDemand)
                } else pendingSheet = work.takeIf { it != renderedSheet }
            }
            if (pendingSheet != null || sheetGeometry?.sheet?.index != sheetPosition.sheet) sheetCoverWake?.complete(Unit)
            visibleDemand
        }
        if (sheetRendering.running || timeWorksheetStage("AllDoc.sheet.startZoomDeferral") {
                deferSheetZoomRefinement(effectiveSettings)
            }) return
        var preparedRequired: WorksheetPreparedRequiredPatch? = null
        val awaitingScratch = sheetRasterScratch.isLocked
        // An older split can be cancelled but still own pixels. Defer pricing
        // and all allocation until its cleanup has completed on the worker.
        val tileWork = if (awaitingScratch) null else try {
            // The synchronous guard above already ruled out zoom deferral for this demand.
            timeWorksheetStage("AllDoc.sheet.initialPlanning") {
                nextSheetWork(effectiveSettings, visibleDemand, checkZoomDeferral = false) { preparedRequired = it }
            }
        } catch (failure: IllegalArgumentException) {
            sheetsError = message(failure)
            sheetsLoading = false
            return
        }
        if (!awaitingScratch && workbook != null && sheetGeometry?.sheet?.index == sheetPosition.sheet &&
            tileWork == null && pendingSheet == null &&
            (previewSaved || documentHash == null || sheetFrame == null || selectionPreemptsPrefetch())) return
        var preparedDemand = visibleDemand
        val owner = current?.borrow() ?: return
        val version = documentId
        val generation = sheetGeneration
        sheetResident = true
        sheetsLoading = pendingSheet != null || workbook == null || sheetGeometry?.sheet?.index != sheetPosition.sheet
        sheetRendering.start { signal ->
            var ownsScratch = false
            try {
                val pause = sheetPause
                // Only the undispatched first pass can reuse geometry from synchronous admission.
                if (pause?.isCompleted == false || sheetRasterScratch.isLocked) {
                    preparedRequired = null
                    preparedDemand = null
                }
                pause?.await()
                sheetRasterScratch.lock()
                ownsScratch = true
                signal.throwIfCanceled()
                val native = owner.session.nativeSheetRaster
                while (version == documentId && generation == sheetGeneration && sheetMode && foreground && readerVisible && !exportBlocksReading && !preparingPrint) {
                    if (workbook == null) {
                        preparedRequired = null
                        preparedDemand = null
                        val value = withContext(Dispatchers.IO) { owner.session.workbook(signal) }
                            ?: throw java.io.IOException("Worksheet view unavailable")
                        signal.throwIfCanceled()
                        if (version != documentId || generation != sheetGeneration) break
                        workbook = value
                        if (value.sheets.none { it.index == sheetPosition.sheet }) sheetPosition = SheetPosition(value.activeSheet)
                        info = info?.let { it.copy(warnings = (it.warnings + value.warnings).distinct()) }
                    }
                    val selected = sheetPosition.sheet
                    if (sheetGeometry?.sheet?.index != selected) {
                        preparedRequired = null
                        preparedDemand = null
                        val geometryRevision = sheetSelectionRevision
                        val geometry = try {
                            withContext(Dispatchers.IO) { owner.session.sheetGeometry(selected, signal) }
                                ?: throw java.io.IOException("Worksheet geometry unavailable")
                        } catch (failure: OutOfMemoryError) {
                            // Obsolete geometry must not install a terminal error on the newest sheet.
                            // Current geometry and cancelled/replaced workers keep their existing handling.
                            if (!signal.isCanceled && kotlinx.coroutines.currentCoroutineContext().isActive &&
                                version == documentId && generation == sheetGeneration &&
                                geometryRevision != sheetSelectionRevision) continue
                            throw failure
                        } catch (failure: Exception) {
                            if (!cancelled(failure, signal) && geometryRevision != sheetSelectionRevision) continue
                            throw failure
                        }
                        signal.throwIfCanceled()
                        if (version != documentId || generation != sheetGeneration) break
                        if (geometryRevision != sheetSelectionRevision) continue
                        check(geometry.sheet.index == selected) { "Worksheet changed" }
                        sheetGeometry = geometry
                        updateSheetPosition(sheetPosition, version)
                    }
                    val prepared = preparedRequired
                    val firstDemand = preparedDemand
                    preparedRequired = null
                    preparedDemand = null
                    // The existing synchronous observer owns only this call; never carry it across await/IO.
                    val work = timeWorksheetStage("AllDoc.sheet.coroutineReplanning") {
                        nextSheetWork(effectiveSettings, demand = firstDemand, preparedRequired = prepared)
                    }
                    if (work == null) {
                        if (deferSheetZoomRefinement(effectiveSettings) || pendingSheet != null ||
                            sheetUpperOutgoing.isNotEmpty()) break
                        // Native original passes already supply a cover. Semantic reader passes
                        // defer a genuine ORIGINAL cover until visible and adjacent work is ready.
                        if (native?.supportsOriginalSheetCapture(effectiveSettings) == true) break
                        if (selectionPreemptsPrefetch()) break // Visible grid work may finish; covers wait for input.
                        val hash = documentHash
                        val coverViewport = sheetRequest ?: sheetFrame?.viewport
                        if (!previewSaved && hash != null && coverViewport != null) {
                            sheetsLoading = false
                            val wake = CompletableDeferred<Unit>()
                            sheetCoverWake = wake
                            try {
                                // A visible request wakes the idle worker immediately; only the
                                // optional cover waits for the quiet interval.
                                kotlinx.coroutines.withTimeoutOrNull(sheetCoverDelay) { wake.await() }
                            } finally {
                                if (sheetCoverWake === wake) sheetCoverWake = null
                            }
                            if (pendingSheet != null || selected != sheetPosition.sheet) continue
                            if (selectionPreemptsPrefetch() || deferSheetZoomRefinement(effectiveSettings) ||
                                sheetUpperOutgoing.isNotEmpty()) break
                            // Suspension may admit covered motion without missing visible pixels.
                            // Reuse the real bounded planner before admitting optional ORIGINAL work.
                            if (nextSheetWork(effectiveSettings) != null) continue
                            previewSaved = true
                            sheetCovering = true
                            try {
                                withContext(Dispatchers.IO) {
                                    val cover = DocumentPreviews.nativeSheet(owner.session, signal, viewport = coverViewport)
                                    try { previews.savePage(DocumentPreviews.key(hash, owner.session.info.mimeType, owner.fontGeneration), cover.image, android.graphics.Color.TRANSPARENT, cover.regions, cover.shadow,
                                        fontDependency = PreviewFontDependency.from(owner.session)) }
                                    finally { cover.recycle() }
                                }
                            } catch (_: OutOfMemoryError) { /* The visible grid remains usable without a cover. */ }
                            catch (failure: Exception) { if (cancelled(failure, signal)) throw failure }
                            finally { if (version == documentId && generation == sheetGeneration) sheetCovering = false }
                            continue
                        }
                        break
                    }
                    val workRevision = sheetSelectionRevision
                    pendingSheet = null
                    sheetsLoading = !work.optional
                    if (version != documentId || generation != sheetGeneration) break
                    if (workRevision != sheetSelectionRevision || selected != sheetPosition.sheet ||
                        work.viewport.sheet != selected || work.appearance != effectiveSettings ||
                        work.requested != (sheetVisibleRequest ?: sheetRequest) ||
                        (work.upper == null && sheetRegionsCover(work)) ||
                        !upperSheetWorkStillOwned(work) || (work.upper != null && sheetZooming)) continue
                    val transition = work.boundedTransition
                    if (transition == null) returnSheetTransitionHistoryToSteadyAllowance(work)
                    else {
                        // The loading notification can synchronously redirect the pending viewport.
                        if (!boundedSheetWorkStillOwned(work)) continue
                        prepareSheetTransitionRaster(work, transition)
                    }
                    if (work.upper != null) {
                        // Trim may have changed the resident and live identity sets.
                        // Reprice against the same selected patch before committing.
                        val current = sheetPlan(work.requested)?.visible ?: continue
                        val repriced = upperWork(work.appearance, work.requested, current) ?: continue
                        if (repriced != work) continue
                        for (key in work.upperCacheTrim) sheetTiles.remove(key)
                    }
                    if (version != documentId || generation != sheetGeneration || workRevision != sheetSelectionRevision ||
                        work.appearance != effectiveSettings || work.requested != (sheetVisibleRequest ?: sheetRequest)) continue
                    var image: Bitmap? = null
                    var upperPixels: List<Pair<WorksheetTileKey, SheetRaster>>? = null
                    var rawTiles: WorksheetPatchPixels.RawTiles? = null
                    var tilePixels: List<Pair<WorksheetTile, Bitmap>>? = null
                    var cover: DocumentPreviews.Companion.Cached? = null
                    var preparedCover: DocumentPreviews.PreparedPage? = null
                    var deferredOriginal: Bitmap? = null // Alias only; image owns and releases it.
                    var deferredRegions: List<RasterRegion>? = null
                    val coverHash = documentHash.takeIf {
                        work.upper == null && !previewSaved && native?.supportsOriginalSheetCapture(work.appearance) == true
                    }
                    val admission = when {
                        native == null -> null
                        work.optional -> SheetRenderAdmission(work.tiles.mapTo(HashSet()) { it.key })
                        else -> SheetRenderAdmission(emptySet<WorksheetTileKey>()) {
                            val latest = sheetVisibleRequest
                            latest != null && latest.sheet == work.viewport.sheet && latest.scale != work.viewport.scale
                        }
                    }
                    optionalSheetAdmission = admission?.takeUnless { it.isRequired }
                    val timing = if (app.smallthingz.alldoc.BuildConfig.DEBUG &&
                        app.smallthingz.alldoc.BuildConfig.READER_TIMING && native != null)
                        worksheetRequestTiming?.reserve(work.optional) else null
                    try {
                        withContext(Dispatchers.IO) {
                            timing?.mark(WorksheetStage.IO_ENTER)
                            try {
                                if (native != null) {
                                    val admitted = worksheetTileCrops(work.viewport, work.tiles, signal)
                                    val onOriginal: ((Bitmap, List<RasterRegion>?, SheetOriginalLifetime) -> Unit)? =
                                        if (coverHash == null) null else { original, regions, lifetime ->
                                            try {
                                                if (!work.optional && work.tiles.size > 1 && work.appearance.mode == ReadingMode.ORIGINAL &&
                                                    lifetime == SheetOriginalLifetime.RETURNED_UNCHANGED) {
                                                    // The bounded metadata copy happens while the callback borrow is valid.
                                                    // Do not read these pixels later unless successful return owns this object.
                                                    deferredRegions = RasterRegion.snapshot(regions)
                                                    deferredOriginal = original
                                                } else cover = sheetCoverCapture(original, regions, signal)
                                            } catch (_: OutOfMemoryError) { /* Visible pixels do not depend on an optional thumbnail. */ }
                                            catch (failure: Exception) { if (cancelled(failure, signal)) throw failure }
                                        }
                                    fun renderPatch() {
                                        val tile = admitted.singleOrNull()
                                        val whole = tile != null && tile.left == 0 && tile.top == 0 &&
                                            tile.right == work.viewport.width && tile.bottom == work.viewport.height
                                        val result = if (work.upper == null && onOriginal == null && !whole)
                                            native.renderSheetPatch(work.viewport, work.appearance, signal, admitted, admission)
                                            else null
                                        when (result) {
                                            is WorksheetPatchPixels.Full -> image = result.bitmap
                                            is WorksheetPatchPixels.RawTiles -> rawTiles = result
                                            null -> image = native.renderSheetWithOriginalLifetime(work.viewport, work.appearance, signal,
                                                admitted, onOriginal, admission)
                                        }
                                        // A transient/misidentified callback is never read after return.
                                        if (deferredOriginal !== image) {
                                            deferredOriginal = null
                                            deferredRegions = null
                                        }
                                    }
                                    if (app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING) {
                                        WorksheetRequestTiming.capture(timing) { renderPatch() }
                                    } else renderPatch()
                                } else image = owner.session.renderSheet(work.viewport, work.appearance, signal)
                                signal.throwIfCanceled()
                            } finally { timing?.mark(WorksheetStage.IO_EXIT) }
                        }
                        timing?.mark(WorksheetStage.MAIN_RESUME)
                        signal.throwIfCanceled()
                        // Recheck on Main before allocating tile copies. An obsolete zoom/owner
                        // cannot publish this patch; release it and replan the newest demand.
                        if (version != documentId || generation != sheetGeneration || !sheetMode || !foreground || !readerVisible ||
                            selected != sheetPosition.sheet || workRevision != sheetSelectionRevision || work.appearance != effectiveSettings ||
                            work.viewport.scale != (sheetVisibleRequest ?: sheetRequest)?.scale ||
                            !boundedSheetWorkStillOwned(work) || !upperSheetWorkStillOwned(work)) continue
                        timing?.mark(WorksheetStage.SPLIT_QUEUED)
                        withContext(Dispatchers.IO) {
                            timing?.mark(WorksheetStage.SPLIT_ENTER)
                            try {
                                val packet = rawTiles
                                if (work.upper != null) {
                                    upperPixels = splitWorksheetUpper(requireNotNull(image), work.viewport, work.upperCrops, signal)
                                } else {
                                    tilePixels = if (packet == null)
                                        splitWorksheetPatch(requireNotNull(image), work.viewport, work.tiles, signal)
                                    else packet.copyTiles { work.tiles.zip(it) }
                                }
                            } finally { timing?.mark(WorksheetStage.SPLIT_END) }
                        }
                        timing?.mark(WorksheetStage.SPLIT_RESUME)
                        signal.throwIfCanceled()
                        if (version == documentId && generation == sheetGeneration && sheetMode && foreground && readerVisible &&
                            selected == sheetPosition.sheet && workRevision == sheetSelectionRevision && work.appearance == effectiveSettings &&
                            work.viewport.scale == (sheetVisibleRequest ?: sheetRequest)?.scale &&
                            boundedSheetWorkStillOwned(work) && upperSheetWorkStillOwned(work)) {
                            if (work.upper != null) {
                                val completedUpper = requireNotNull(upperPixels)
                                upperPixels = null
                                publishSheetUpper(work, completedUpper)
                                timing?.finish(WorksheetOutcome.COMPLETE)
                                continue
                            }
                            val completed = requireNotNull(tilePixels)
                            // Publication accepts ownership even if building its replacement fails.
                            if (completed.any { it.second === image }) image = null
                            tilePixels = null
                            timing?.mark(WorksheetStage.PUBLISH_START)
                            publishSheetTiles(completed, work)
                            timing?.mark(WorksheetStage.PUBLISH_END)
                            timing?.publish(completed) { it.second }
                            timing?.finish(WorksheetOutcome.COMPLETE)
                            discoverMetadata()
                            fun coverOwnerIsCurrent(): Boolean = current === owner && version == documentId &&
                                generation == sheetGeneration && sheetMode && foreground && readerVisible &&
                                !exportBlocksReading && !preparingPrint && selected == sheetPosition.sheet &&
                                workRevision == sheetSelectionRevision && work.appearance == effectiveSettings &&
                                documentHash == coverHash
                            if (coverHash != null && coverOwnerIsCurrent()) {
                                // Multi-tile splits leave image owned by this iteration. If publication
                                // transferred it instead, image is null and no borrowed frame is read here.
                                val ownedOriginal = deferredOriginal?.takeIf { it === image }
                                if (ownedOriginal != null) {
                                    try {
                                        withContext(Dispatchers.IO) {
                                            signal.throwIfCanceled()
                                            // Assign inside IO so prompt cancellation cannot lose the owned copy.
                                            cover = sheetCoverCapture(ownedOriginal, deferredRegions, signal)
                                        }
                                    } catch (_: OutOfMemoryError) { /* The published worksheet remains usable. */ }
                                    catch (failure: Exception) { if (cancelled(failure, signal)) throw failure }
                                }
                                // The early Main check avoids unnecessary copies; only admission commits.
                                val captured = cover
                                if (captured != null && coverOwnerIsCurrent()) {
                                    try {
                                        withContext(Dispatchers.IO) {
                                            signal.throwIfCanceled()
                                            // Assign before returning: prompt cancellation still reaches finally cleanup.
                                            preparedCover = sheetCoverPrepare(previews,
                                                DocumentPreviews.key(coverHash, owner.session.info.mimeType, owner.fontGeneration),
                                                captured, PreviewFontDependency.from(owner.session))
                                        }
                                        // No suspension/copy after this point. Sheet switches need the revision
                                        // check even when they deliberately keep the current worker signal alive.
                                        preparedCover?.admit(
                                            isCurrent = { !signal.isCanceled && coverOwnerIsCurrent() },
                                            onAdmitted = { previewSaved = true })
                                    } catch (_: OutOfMemoryError) { /* The published worksheet remains usable. */ }
                                    catch (failure: Exception) { if (cancelled(failure, signal)) throw failure }
                                }
                            }
                        }
                    } catch (_: SheetRenderSuperseded) {
                        timing?.finishSuperseded()
                        // The decoded optional original was released; replan on the same worker.
                        continue
                    } catch (failure: OutOfMemoryError) {
                        timing?.finish(WorksheetOutcome.FAILED)
                        if (version == documentId && generation == sheetGeneration && workRevision == sheetSelectionRevision)
                            trimSheetRegions()
                        // Like ordinary render failures, an obsolete request's OOM must not
                        // install a terminal error on the newer viewport or sheet selection.
                        if (!signal.isCanceled && version == documentId && generation == sheetGeneration &&
                            (selected != sheetPosition.sheet || workRevision != sheetSelectionRevision ||
                                work.requested != (sheetVisibleRequest ?: sheetRequest) || work.appearance != effectiveSettings)) continue
                        if (work.optional) { sheetPrefetchBlocked = true; continue }
                        throw failure
                    } catch (failure: Exception) {
                        timing?.finish(if (cancelled(failure, signal)) WorksheetOutcome.CANCELLED else WorksheetOutcome.FAILED)
                        if (!cancelled(failure, signal)) {
                            if (work.optional) { sheetPrefetchBlocked = true; continue }
                            if (selected != sheetPosition.sheet || workRevision != sheetSelectionRevision ||
                                work.requested != (sheetVisibleRequest ?: sheetRequest) || work.appearance != effectiveSettings) continue
                        }
                        throw failure
                    } finally {
                        timing?.finish(WorksheetOutcome.STALE)
                        if (optionalSheetAdmission === admission) optionalSheetAdmission = null
                        try {
                            tilePixels?.forEach { (_, bitmap) -> if (bitmap !== image) bitmap.recycle() }
                            upperPixels?.forEach { (_, raster) -> raster.bitmap.recycle() }
                        } finally {
                            try { rawTiles?.close() } finally {
                                try { preparedCover?.close() } finally {
                                    try { image?.recycle() } finally { cover?.recycle() }
                                }
                            }
                        }
                    }
                }
            } catch (failure: Exception) {
                if (!cancelled(failure, signal) && version == documentId && generation == sheetGeneration) {
                    trimSheetRegions()
                    sheetsError = message(failure)
                }
            } finally {
                try {
                    if (version == documentId && generation == sheetGeneration) sheetsLoading = false
                } finally {
                    try { owner.release() } finally {
                        if (ownsScratch) sheetRasterScratch.unlock()
                    }
                }
            }
        }
    }

    /** Cancellation is immediate; child shutdown and session monitors are worker-only. */
    private fun pauseSheets(retireZoom: Boolean = true) {
        if (retireZoom) sheetZooming = false
        if (!foreground || !readerVisible || !sheetMode) {
            sheetUpperReady = null
            sheetUpperOutgoing = emptyList()
            sheetUpperTiles.clear()
            sheetUpperAppearance = null
        }
        sheetGeneration++
        sheetVisibleTiles.clear()
        trimSheetRegions()
        sheetRendering.cancel()
        printLayout.cancel()
        preparingPrint = false
        pendingSheet = null
        if (sheetCovering) { previewSaved = false; sheetCoverDelay = 1_000 }
        sheetCovering = false
        sheetsLoading = false
        if (!sheetResident) return
        sheetResident = false
        val owner = current?.borrow() ?: return
        val done = CompletableDeferred<Unit>()
        sheetPause = done
        CloseWorker.execute {
            try { runCatching { owner.session.pauseSheets() } }
            finally { owner.release(); done.complete(Unit) }
        }
    }

    private fun rememberAspect(index: Int, value: Float) {
        if (!value.isFinite() || value <= 0f || pageAspects[index] == value) return
        val next = LinkedHashMap(pageAspects)
        next.remove(index)
        next[index] = value
        if (next.size > 256) {
            val visible = pageOrder().toSet()
            next.remove(next.keys.first { it !in visible })
        }
        pageAspects = next
    }

    private fun stopTextExtraction() {
        textGeneration++
        extracting.cancel()
        textLoading = false
    }

    fun loadText(identity: Long = documentId) {
        if (identity != documentId || !foreground || !readerVisible || error != null || text != null || textLoading ||
            info?.let { !it.windowedText && (it.textAvailable || it.reflowable) } != true) return
        val owner = current?.borrow() ?: return
        val version = documentId
        val generation = ++textGeneration
        pauseMetadata()
        textLoading = true
        extracting.start { signal ->
            try {
                val (result, rich, eagerCover) = withContext(Dispatchers.IO) {
                    val rich = owner.session.markdown(signal)
                    val hasDiagrams = rich?.blocks?.any { block ->
                        signal.throwIfCanceled()
                        block.renderedFenceEngine() != null
                    } == true
                    Triple(rich?.plainText ?: owner.session.bodyText(signal), rich, !hasDiagrams)
                }
                signal.throwIfCanceled()
                if (version == documentId && generation == textGeneration && foreground && readerVisible) {
                    markdown = rich
                    text = result
                    textLoading = false // Optional cover work must not hold the readable flow behind a loader.
                    val previewHash = documentHash
                    // Diagram covers share the offline engine with the visible reader.
                    // Keep existing covers; missing ones recover through Home's visible-only
                    // preview queue instead of rendering every diagram ahead of the reader.
                    if (rich != null && previewHash != null && eagerCover) {
                        try {
                            withContext(Dispatchers.IO) {
                                val previewKey = DocumentPreviews.key(previewHash, owner.session.info.mimeType, owner.fontGeneration)
                                val fontDependency = PreviewFontDependency.from(owner.session)
                                if (previewKey.isNotEmpty() && !previews.hasPageCover(previewKey, DocumentPreviews.WIDTH, signal, fontDependency)) {
                                    renderLock.withLock {
                                        val preview = DocumentPreviews.nativePageCover(owner.session, 0, signal)
                                        try { previews.savePage(previewKey, preview.image, android.graphics.Color.TRANSPARENT, preview.regions, preview.shadow, fontDependency) }
                                        finally { preview.recycle() }
                                    }
                                }
                            }
                        } catch (_: OutOfMemoryError) { /* Long documents can keep the format-icon fallback. */ }
                        catch (failure: Exception) { if (cancelled(failure, signal)) throw failure }
                    } else if (rich == null) {
                        try { previewHash?.let { previews.saveText(DocumentPreviews.key(it, owner.session.info.mimeType, owner.fontGeneration), result,
                            fontDependency = PreviewFontDependency.from(owner.session)) } }
                        catch (_: OutOfMemoryError) { /* The readable text is already available. */ }
                    }
                }
            } catch (failure: Exception) {
                if (!cancelled(failure, signal) && version == documentId && generation == textGeneration &&
                    foreground && readerVisible) error = message(failure)
            } finally {
                if (version == documentId && generation == textGeneration) {
                    textLoading = false
                    if (text != null || bitmap != null) discoverMetadata()
                }
                owner.release()
            }
        }
    }

    fun cancelShareAction(): () -> Unit {
        val request = shareCancellation
        return { request?.cancel() }
    }

    /** Activity lifecycle owns this request; rotation/cancellation cannot deliver a stale chooser. */
    suspend fun shareOriginal(identity: Long = documentId, launch: (android.content.Intent) -> Unit) {
        if (identity != documentId || !canShare) return
        val owner = current?.borrow() ?: return
        val original = owner.original ?: run { owner.release(); return }
        sharing = true
        var ticket: app.smallthingz.alldoc.sources.OriginalShares.Ticket? = null
        var handedOff = false
        val signal = CancellationSignal()
        shareCancellation = signal
        fun currentRequest() = identity == documentId && current === owner && readerVisible && !loading
        try {
            // Assign ownership inside IO: cancellation can discard withContext's return value.
            withContext(Dispatchers.IO) {
                val copying = kotlinx.coroutines.currentCoroutineContext()
                ticket = app.smallthingz.alldoc.sources.OriginalShares.prepare(getApplication(), original, signal) { copying.ensureActive() }
            }
            if (!currentRequest()) return
            signal.throwIfCanceled()
            withContext(Dispatchers.IO) {
                signal.throwIfCanceled()
                app.smallthingz.alldoc.sources.OriginalShares.claim(requireNotNull(ticket))
            }
            if (!currentRequest()) return
            signal.throwIfCanceled()
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            // Unknown dispatch failure may already have granted the URI. Preserve that outcome.
            handedOff = true
            try { launch(requireNotNull(ticket).intent()) }
            catch (failure: android.content.ActivityNotFoundException) { handedOff = false; throw failure }
            catch (failure: SecurityException) { handedOff = false; throw failure }
            catch (failure: CancellationException) { handedOff = false; throw failure }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            if (!signal.isCanceled) {
                if (currentRequest()) error = "Couldn’t share the original file."
                android.util.Log.w("AllDoc", "Original share failed", failure)
            }
        } finally {
            signal.cancel()
            var cleanupFailure: Exception? = null
            try {
                withContext(NonCancellable + Dispatchers.IO) {
                    try { ticket?.let { app.smallthingz.alldoc.sources.OriginalShares.finish(it, handedOff) } }
                    catch (cleanup: Exception) {
                        cleanupFailure = cleanup
                        android.util.Log.w("AllDoc", "Original share cleanup failed", cleanup)
                    }
                }
                // Returning to a canceled Main caller may throw even after successful cleanup.
                // Let that cancellation propagate; only a failure inside finish is a cleanup error.
            } finally {
                try {
                    if (cleanupFailure != null && currentRequest()) error = "Couldn’t clean up the unused share."
                } finally {
                    owner.release()
                    if (shareCancellation === signal) { shareCancellation = null; sharing = false }
                }
            }
        }
    }

    enum class ExportKind(val mime: String, val extension: String) {
        TEXT("text/plain", "txt"), JSON("application/json", "json"), IMAGE("image/png", "png")
    }

    fun prepareExport(kind: ExportKind, identity: Long = documentId): String? {
        if (identity != documentId || !canExport) return null
        val sheet = if (kind == ExportKind.IMAGE && sheetMode) {
            val geometry = sheetGeometry?.takeIf { it.sheet.index == sheetPosition.sheet }
            val visible = geometry?.let {
                worksheetImageExport(it, sheetPosition, sheetVisibleSize, sheetDensity.toDouble(),
                    showFrozenPanes, sheetSafePaneHeight)
            }
            visible ?: run { notice = "Worksheet is loading."; return null }
        } else null
        val owner = current?.borrow() ?: return null
        pendingExport = Export(owner, identity, kind, page, effectiveSettings, currentTitle.ifBlank { "document" }.substringBeforeLast('.'), sheet)
        return pendingExport!!.name + when {
            sheet != null -> "-sheet-${sheet.viewport.sheet + 1}.png"
            kind == ExportKind.IMAGE -> "-page-${page + 1}.png"
            else -> ".${kind.extension}"
        }
    }

    fun discardPendingExport() {
        pendingExport?.owner?.release()
        pendingExport = null
    }

    fun export(destination: Uri?) {
        val request = pendingExport ?: run {
            if (destination != null) error = "Export unavailable. Choose the document again."
            return
        }
        pendingExport = null
        if (destination == null) { request.owner.release(); return }
        notice = null
        activeExport = request
        exporting = true
        if (!request.independentText) {
            selectionResume?.cancel(); selectionResume = null
            pausePageDetails()
            pauseSheets()
            // Native/image export retains its existing exclusive session work policy.
            renderWork?.let { attemptedPages.remove(it.page) }
            rendering.cancel()
            retireResidentSlide()
            if (markdown != null && text != null) stopTextExtraction()
            pauseMetadata()
        }
        val pausedSheet = if (request.independentText) null else sheetPause
        fun ownsReaderResult() = activeExport === request && request.owner === current && request.identity == documentId
        saving.start { signal ->
            try {
                pausedSheet?.await()
                withContext(Dispatchers.IO) {
                    val resolver = getApplication<Application>().contentResolver
                    resolver.openFileDescriptor(destination, "wt", signal)?.use { descriptor ->
                        val output = if (request.independentText) DescriptorOutput(descriptor, signal, limit = Long.MAX_VALUE, idleTimeout = true)
                            else DescriptorOutput(descriptor, signal)
                        when (request.kind) {
                            ExportKind.TEXT, ExportKind.JSON -> {
                                output.bufferedWriter(Charsets.UTF_8).use { writer ->
                                    if (request.kind == ExportKind.TEXT) request.owner.session.writeText(writer, signal)
                                    else request.owner.session.writeJson(writer, signal)
                                }
                            }
                            ExportKind.IMAGE -> {
                                val image = request.sheet?.let { it.render(request.owner.session, request.settings, signal) }
                                    ?: request.owner.session.renderPage(request.page, 1600, request.settings, signal)
                                try {
                                    signal.throwIfCanceled()
                                    check(image.compress(Bitmap.CompressFormat.PNG, 100, output)) { "Could not encode page." }
                                } finally { image.recycle() }
                            }
                        }
                        signal.throwIfCanceled()
                        output.flush()
                        descriptor.checkError()
                    } ?: error("Could not open the selected destination.")
                }
                if (ownsReaderResult()) {
                    notice = "Export saved."
                    exportResult = ExportResult(request.identity, destination, request.kind.mime)
                }
            } catch (failure: Exception) {
                if (!cancelled(failure, signal)) {
                    // Accepted output keeps its terminal owner when the reader opens another file.
                    if (activeExport === request) exportFailure = ExportFailure(request.name, message(failure))
                } else if (ownsReaderResult()) notice = "Export cancelled; the destination may be incomplete."
            } catch (_: OutOfMemoryError) {
                if (!signal.isCanceled) {
                    if (activeExport === request) exportFailure = ExportFailure(request.name, "Not enough memory.")
                } else if (ownsReaderResult()) notice = "Export cancelled; the destination may be incomplete."
            } finally {
                val ownsExport = activeExport === request
                if (ownsExport) {
                    activeExport = null
                    exporting = false
                }
                if (request.sheet != null && request.owner === current) {
                    sheetResident = true
                    if (!foreground || !readerVisible || !sheetMode) pauseSheets()
                }
                request.owner.release()
                if (ownsExport) {
                    if (text != null || bitmap != null) discoverMetadata()
                    startPageRender()
                }
            }
        }
    }

    /** A retained Cancel control may only affect the export which rendered it. */
    internal fun cancelExportAction(): () -> Unit {
        val request = activeExport
        return { if (request != null) cancelExport(request) }
    }

    private fun cancelExport(request: Export) {
        if (activeExport !== request) return
        if (request.independentText) {
            // Local file readers are independent. Retire only UI ownership now; the worker keeps
            // its lease until its provider/descriptor cleanup actually finishes.
            activeExport = null
            exporting = false
            if (request.owner === current && request.identity == documentId)
                notice = "Export cancelled; the destination may be incomplete."
        }
        saving.cancel()
    }
    fun retryOpening(identity: Long = documentId, expectedMessage: String? = error) {
        if (identity != documentId || !canRetryOpening || expectedMessage == null || error != expectedMessage) return
        passwordRetry?.let { retry(it) } ?: source?.let { open(it, mimeHint = sourceMimeHint) }
    }
    fun showError(message: String) { error = message }
    internal fun showError(presentation: ErrorPresentation) {
        if (errorPresentation === presentation) return
        errorRevision++
        errorPresentation = presentation
    }
    fun dismissError(identity: Long = documentId, expectedMessage: String? = error) {
        if (identity == documentId && error == expectedMessage) { error = null; passwordChallenge = null }
    }
    internal fun openExportResult(expected: ExportResult, open: (Uri, String) -> Unit): Boolean {
        if (exportResult !== expected || expected.documentId != documentId || !foreground) return false
        // Consume this completion before launching another Activity; retained actions cannot launch twice.
        notice = null
        try { open(expected.destination, expected.mime) }
        catch (_: android.content.ActivityNotFoundException) { notice = "Export saved. No app can open this file." }
        catch (_: SecurityException) { notice = "Export saved, but access to the saved file is unavailable." }
        return true
    }

    internal fun dismissExportResult(expected: ExportResult) {
        if (exportResult === expected) notice = null
    }

    fun dismissNotice(expectedMessage: String? = notice) { if (notice == expectedMessage) notice = null }

    private fun cancelWork() {
        fontUsageRevision++
        fontUsageReading.cancel()
        documentFontManager.bindDocument(null)
        fontRefreshRevision++
        fontRefreshing.cancel()
        documentFontsRefreshing = false
        shareCancellation?.cancel()
        pauseSelection(clear = true)
        pauseSheets()
        opening.cancel()
        rendering.cancel()
        pausePageDetails(clear = true)
        retireResidentSlide()
        stopTextExtraction()
        outlining.cancel()
        annotating.cancel()
        attemptedPages.clear()
        notesLoading = false
        contentsLoading = false
        pageLoading = false
        textLoading = false
    }

    override fun onCleared() {
        getApplication<Application>().unregisterComponentCallbacks(slideMemory)
        val retiredDiagramFonts = synchronized(diagramFontOwnership) {
            diagramFontsClosed = true
            cachedDiagramFonts.also { cachedDiagramFonts = null }
        }
        diagramFontPreparing.cancel()
        diagramPreparationOwner = null
        diagramPreparationGeneration = null
        retireDiagramFonts(retiredDiagramFonts)
        documentFontInteractions.clear()
        documentFontFallbackNotice = null
        fontRefreshDeferredForInteraction = false
        desiredDocumentFontAcquire = null
        documentFontManager.close()
        stopRecentCheck()
        library.close()
        previews.close()
        recentPreviews = emptyMap()
        recentPreviewKeys.clear()
        passwordRetry = null
        passwordChallenge = null
        flushDocumentState()
        cancelWork()
        activeExport = null
        exporting = false
        saving.cancel()
        discardPendingExport()
        current?.retire()
        current = null
        documentFontGeneration = null
    }

    private data class EditSourceAdmission(val sourceUri: String?, val importUri: String?,
        val ownedImportSourceUri: String?, val verifiedImportUri: String?, val restoredOriginUri: String?)

    private class Lease(val session: DocumentSession, val original: app.smallthingz.alldoc.sources.OriginalSnapshot? = null,
        val editSource: EditSourceAdmission? = null,
        val fontGeneration: String? = (session as? DocumentFontRefreshableSession)?.documentFontGeneration,
        val fontsUnavailable: Boolean = false) {
        private var references = 1
        @Synchronized fun borrow(): Lease? {
            if (references == 0) return null
            references++
            return this
        }
        fun release() {
            val close = synchronized(this) { --references == 0 }
            if (close) {
                // Engines can own native renderers; closing must not block the UI thread.
                CloseWorker.execute {
                    runCatching { session.close() }.onFailure {
                        android.util.Log.w("AllDoc", "Could not close a retired document session", it)
                    }
                }
            }
        }
        fun retire() = release()
    }
    private class Export(val owner: Lease, val identity: Long, val kind: ExportKind, val page: Int,
        val settings: ThemeSettings, val name: String, val sheet: WorksheetImageExport?) {
        val independentText = owner.session.info.windowedText && kind != ExportKind.IMAGE
    }
    private inner class Task(
        private val reportMemoryFailure: () -> Unit = { error = "Not enough memory." },
        private val settleFailure: () -> Unit,
    ) {
        private var job: Job? = null
        private var signal: CancellationSignal? = null
        val running get() = job?.isActive == true
        fun start(block: suspend (CancellationSignal) -> Unit) {
            val previousSignal = signal
            val previousJob = job
            val next = CancellationSignal()
            val identity = documentId
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                // Publish the actual Job before state notifications or cancellation callbacks.
                // UND still enters the caller's finally when the scope is already cancelled.
                signal = next
                job = coroutineContext[Job]
                try {
                    try { previousSignal?.cancel() } finally { previousJob?.cancel() }
                    block(next)
                }
                catch (failure: Exception) {
                    if (failure !is CancellationException && (next.isCanceled || !isActive))
                        throw CancellationException("Document work cancelled").apply { initCause(failure) }
                    throw failure
                }
                catch (_: OutOfMemoryError) {
                    if (isActive && signal === next && !next.isCanceled && identity == documentId) {
                        settleFailure()
                        reportMemoryFailure()
                    }
                }
            }
        }
        fun cancel() {
            val previousSignal = signal
            val previousJob = job
            // Retiring work can synchronously install a successor; do not clear/cancel it.
            signal = null
            job = null
            try { previousSignal?.cancel() } finally { previousJob?.cancel() }
        }
    }
    companion object {
        // Ordered across model lifetimes so rapid changes cannot persist an older selection last.
        private val StateWorker = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "alldoc-state").apply { isDaemon = true }
        }
        private val StateDispatcher = StateWorker.asCoroutineDispatcher()
        private val PendingWrites = LinkedHashMap<String, () -> Unit>()
        private val AppAppearanceWriteSequence = java.util.concurrent.atomic.AtomicLong()
        private var writeScheduled = false
        internal suspend fun <T> orderedStateRead(block: () -> T): T = withContext(StateDispatcher) {
            drainStateWrites()
            block()
        }
        internal fun enqueueStateWrite(key: String, action: () -> Unit) {
            synchronized(PendingWrites) {
                PendingWrites[key] = action
                if (!writeScheduled) {
                    writeScheduled = true
                    StateWorker.execute { drainStateWrites() }
                }
            }
        }
        // StateWorker is the only consumer; reads use this barrier before loading a hash.
        private fun drainStateWrites() {
            val batch = synchronized(PendingWrites) {
                PendingWrites.values.toList().also {
                    PendingWrites.clear()
                    writeScheduled = false
                }
            }
            batch.forEach { it() }
        }
        // One bounded SQLite connection per app process, accessed only on StateWorker.
        private var SharedStore: DocumentStore? = null
        private var SharedSources: DocumentSources? = null
        @Synchronized private fun sharedSources(application: Application): DocumentSources =
            SharedSources ?: DocumentSources(application).also { SharedSources = it }
        private val CloseWorker = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "alldoc-close").apply { isDaemon = true }
        }
        private fun cancelled(failure: Exception, signal: CancellationSignal) =
            signal.isCanceled || failure is CancellationException
        private fun message(failure: Exception) = failure.message?.takeIf { it.isNotBlank() }?.takeScalarSafe(500)
            ?: "Could not read this document."
    }
}

/** Optional system-trace slices only; no document content or persistent logging. */
internal inline fun <T> traceReaderStage(name: String, block: () -> T): T {
    return traceReaderUi(name, block)
}

private val readerTraceCookie = java.util.concurrent.atomic.AtomicInteger()

/** Async slices survive dispatcher switches; begin/end always pair, including cancellation. */
private suspend fun <T> traceReaderOperation(name: String, block: suspend () -> T): T {
    if (android.os.Build.VERSION.SDK_INT < 29 || !android.os.Trace.isEnabled()) return block()
    val cookie = readerTraceCookie.incrementAndGet()
    android.os.Trace.beginAsyncSection(name, cookie)
    try { return block() }
    finally { android.os.Trace.endAsyncSection(name, cookie) }
}

/** Compile-time opt-in before any new tracing lookup; the ordinary body remains inline. */
internal inline fun <T> traceFirstOpenStage(name: String, block: () -> T): T {
    if (!app.smallthingz.alldoc.BuildConfig.READER_TIMING) return block()
    return traceReaderStage(name, block)
}

/** Inline so the disabled path constructs no diagnostic suspend body. The caller may suspend;
 * only async sections span that suspension, paired in finally with one cookie. */
private inline fun <T> traceFirstOpenOperation(name: String, block: () -> T): T {
    if (!app.smallthingz.alldoc.BuildConfig.READER_TIMING) return block()
    if (android.os.Build.VERSION.SDK_INT < 29 || !android.os.Trace.isEnabled()) return block()
    val cookie = readerTraceCookie.incrementAndGet()
    android.os.Trace.beginAsyncSection(name, cookie)
    try { return block() }
    finally { android.os.Trace.endAsyncSection(name, cookie) }
}
