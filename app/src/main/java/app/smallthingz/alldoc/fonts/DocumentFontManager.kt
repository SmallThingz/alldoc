package app.smallthingz.alldoc.fonts

import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.SystemClock
import java.io.IOException
import java.net.UnknownHostException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Main-thread commands/state; transfers, parsing and registry access run only on I/O workers. */
internal class DocumentFontManager(
    context: Context,
    private val scope: CoroutineScope,
    private val store: DocumentFontStore,
    private val catalog: DocumentFontCatalog,
    private val onChange: () -> Unit,
    private val onGenerationChanged: (String) -> Unit,
    private val download: (String, CancellationSignal, (Long, Long) -> Unit) -> DocumentFontInventory =
        DocumentFontDownloader(catalog, store)::download,
) {
    private val application = context.applicationContext
    var state = DocumentFontSettingsState()
        private set
    private var active: Work? = null
    private var retry: WorkRequest? = null
    private var inventoryRevision = 0L
    private var documentReport: DocumentFontDocumentState? = null
    private var documentRequests: Map<String, DocumentFontRequest> = emptyMap()
    private var currentOffers: Map<String, CatalogFontOffer> = emptyMap()
    private var closed = false

    /** The owning reader accepts native reports only for its current document/session generation. */
    fun bindDocument(report: DocumentFontDocumentState?, requests: Map<String, DocumentFontRequest> = emptyMap()) {
        if (closed) return
        require(report != null || requests.isEmpty())
        require(report == null || requests.keys.all { id -> report.missingFaces.any { it.id == id } })
        documentReport = report
        documentRequests = requests.toMap()
        publish(state.copy(currentDocument = withCatalog(report)))
    }

    fun refresh() {
        if (closed || active != null) return
        val revision = ++inventoryRevision
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { store.inventory() } }
            if (closed || revision != inventoryRevision || active != null) return@launch
            result.fold(onSuccess = { acceptInventory(it) }, onFailure = {
                publish(state.copy(ready = true, error = "Document fonts could not be read. ${message(it)}"))
            })
        }
    }

    fun import(uri: Uri) = begin(WorkRequest.Import(uri))
    fun importUnavailable() {
        if (!closed) publish(state.copy(error = "No font file picker is available."))
    }
    fun remove(sha256: String) {
        if (state.inventory?.installed?.none { it.sha256 == sha256 } != false) return
        begin(WorkRequest.Remove(sha256))
    }
    fun downloadAvailable(snapshotId: String) {
        val report = state.currentDocument ?: return
        if (report.snapshotId != snapshotId || report.status != DocumentFontReportStatus.AVAILABLE) return
        if (equivalentDownloadRetry(state) != null) return
        val ids = report.missingFaces.mapNotNull { currentOffers[it.id]?.assetId }.distinct()
        if (ids.isNotEmpty()) begin(WorkRequest.Download(ids))
    }
    fun cancel(operationId: String) {
        val work = active ?: return
        if (work.id != operationId || work.request is WorkRequest.Remove) return
        work.signal.cancel()
        work.job?.cancel()
    }
    fun retry(operationId: String) {
        if (state.operation?.id != operationId || state.operation?.canRetry != true) return
        retry?.let(::begin)
    }
    fun close() {
        closed = true
        active?.signal?.cancel()
        active?.job?.cancel()
        active = null
    }

    private fun begin(request: WorkRequest) {
        if (closed || active != null) return
        ++inventoryRevision
        val work = Work(UUID.randomUUID().toString(), request)
        active = work
        retry = null
        val label = when (request) {
            is WorkRequest.Import -> "Importing document font"
            is WorkRequest.Remove -> "Removing installed font"
            is WorkRequest.Download -> "Downloading document fonts"
        }
        publish(state.copy(error = null, operation = DocumentFontOperationState(work.id, label, running = true,
            canCancel = request !is WorkRequest.Remove)))
        work.job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var failure: Throwable? = null
            try {
                withContext(Dispatchers.IO) {
                    when (request) {
                        is WorkRequest.Import -> {
                            val stream = application.contentResolver.openInputStream(request.uri)
                                ?: throw IOException("The selected font file is unavailable")
                            store.install(stream, DocumentFontOrigin("imported", "Imported font", "", "", true),
                                DocumentFontLimits.FILE_BYTES, check = { work.signal.throwIfCanceled() })
                        }
                        is WorkRequest.Remove -> store.remove(request.sha256)
                        is WorkRequest.Download -> {
                            val installed = store.inventory().installed.map { it.sha256 }.toSet()
                            val assets = request.assetIds.map { catalog.asset(it) ?: throw IOException("A selected font is no longer available") }
                                .filterNot { it.sha256 in installed }
                            val total = assets.sumOf { it.bytes }
                            var completed = 0L
                            var lastProgress = 0L
                            for (asset in assets) {
                                work.signal.throwIfCanceled()
                                download(asset.id, work.signal) { received, _ ->
                                    val now = SystemClock.elapsedRealtime()
                                    if (received == asset.bytes || now - lastProgress >= 100L) {
                                        lastProgress = now
                                        val current = completed + received
                                        scope.launch {
                                            if (!closed && active === work) publish(state.copy(operation =
                                                DocumentFontOperationState(work.id, label, true, current, total, canCancel = true)))
                                        }
                                    }
                                }
                                completed += asset.bytes
                            }
                        }
                    }
                }
            } catch (caught: Exception) {
                failure = caught
            } finally {
                // A canceled batch may already have installed earlier valid files. Publish that
                // actual inventory once, rather than losing it or repeatedly refreshing per face.
                withContext(NonCancellable) {
                    val (result, diagnostic) = withContext(Dispatchers.IO) {
                        val inventory = runCatching { store.inventory() }
                        inventory to (failure ?: inventory.exceptionOrNull())?.stackTraceToString()
                    }
                    if (!closed && active === work) {
                        active = null
                        val canceled = work.signal.isCanceled || failure is CancellationException
                        retry = if (failure != null || canceled) request else null
                        val operationName = when (request) {
                            is WorkRequest.Import -> "Font import"
                            is WorkRequest.Remove -> "Font removal"
                            is WorkRequest.Download -> "Font download"
                        }
                        val terminalLabel = when {
                            canceled -> "$operationName canceled"
                            failure != null -> "$operationName failed"
                            result.isFailure -> "Font list unavailable"
                            else -> "Document fonts updated"
                        }
                        val error = when {
                            canceled -> "Canceled. Any completed fonts remain installed."
                            request is WorkRequest.Download && failure is UnknownHostException ->
                                "Could not reach the font server. Check your connection, then retry."
                            failure != null -> "The operation did not finish. Try again or open Details."
                            result.isFailure -> "Font operation finished, but the installed list could not be read."
                            else -> null
                        }
                        publish(state.copy(operation = DocumentFontOperationState(work.id,
                            terminalLabel, running = false, canRetry = retry != null, error = error,
                            diagnostic = diagnostic.takeUnless { canceled })))
                        result.fold(onSuccess = { acceptInventory(it) }, onFailure = {
                            publish(state.copy(ready = true, error = "Document fonts could not be read. ${message(it)}"))
                        })
                    }
                }
            }
        }
    }

    private fun acceptInventory(inventory: DocumentFontInventory) {
        state = state.copy(ready = true, error = null, inventory = inventory)
        publish(state.copy(currentDocument = withCatalog(documentReport)))
        // The current session may still need this generation after an interrupted refresh.
        onGenerationChanged(inventory.generation)
    }
    private fun withCatalog(report: DocumentFontDocumentState?): DocumentFontDocumentState? {
        currentOffers = emptyMap()
        if (report == null || report.status != DocumentFontReportStatus.AVAILABLE) return report
        val installed = state.inventory?.installed?.map { it.sha256 }?.toSet().orEmpty()
        val offers = LinkedHashMap<String, CatalogFontOffer>()
        val faces = report.missingFaces.map { face ->
            val request = documentRequests[face.id]
            val offer = request?.let(catalog::offer)
            val asset = offer?.let { catalog.asset(it.assetId) }
            if (asset != null && asset.sha256 !in installed) offers[face.id] = requireNotNull(offer)
            face.copy(
                downloadMatch = if (asset == null || asset.sha256 in installed) null
                    else if (requireNotNull(offer).exact) DocumentFontMatch.EXACT else DocumentFontMatch.SUBSTITUTE,
                downloadFamily = asset?.face?.family,
                downloadStyle = asset?.face?.subfamily,
            )
        }
        currentOffers = offers
        return report.copy(missingFaces = faces)
    }
    private fun equivalentDownloadRetry(value: DocumentFontSettingsState): String? {
        val operation = value.operation?.takeIf { !it.running && it.canRetry } ?: return null
        val request = retry as? WorkRequest.Download ?: return null
        if (value.currentDocument?.status != DocumentFontReportStatus.AVAILABLE) return null
        val installed = value.inventory?.installed?.map { it.sha256 }?.toSet() ?: return null
        val remaining = request.assetIds.map { catalog.asset(it) ?: return null }
            .filterNot { it.sha256 in installed }.toSet()
        val offered = currentOffers.values.map { catalog.asset(it.assetId) ?: return null }
            .filterNot { it.sha256 in installed }.toSet()
        // Compare complete catalog identities, including provenance, rather than family labels
        // or a subset of a partially completed request. An empty action is never a replacement.
        return operation.id.takeIf { offered.isNotEmpty() && remaining == offered }
    }
    private fun publish(value: DocumentFontSettingsState) {
        state = value.copy(currentDocument = value.currentDocument?.copy(
            retryDownloadOperationId = equivalentDownloadRetry(value)))
        onChange()
    }
    private fun message(failure: Throwable) = failure.message?.take(240) ?: "Try again or import a local font file."
    private sealed interface WorkRequest {
        data class Import(val uri: Uri) : WorkRequest
        data class Remove(val sha256: String) : WorkRequest
        data class Download(val assetIds: List<String>) : WorkRequest
    }
    private class Work(val id: String, val request: WorkRequest) {
        val signal = CancellationSignal()
        var job: Job? = null
    }
}
