package app.smallthingz.alldoc.ui

import android.app.Application
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.editing.MarkdownCopyAttempt
import app.smallthingz.alldoc.editing.MarkdownCopyState
import app.smallthingz.alldoc.editing.MarkdownDraft
import app.smallthingz.alldoc.editing.MarkdownDraftInspection
import app.smallthingz.alldoc.editing.MarkdownInspectedDraft
import app.smallthingz.alldoc.editing.MarkdownReadOnlyDraft
import app.smallthingz.alldoc.editing.MarkdownDraftStore
import app.smallthingz.alldoc.editing.MarkdownEditSource
import app.smallthingz.alldoc.editing.MarkdownSourceIdentity
import app.smallthingz.alldoc.editing.MarkdownSourceCodec
import app.smallthingz.alldoc.editing.MarkdownStoredDraftSummary
import app.smallthingz.alldoc.ipc.DescriptorOutput
import app.smallthingz.alldoc.state.TextPosition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

internal data class MarkdownDraftSummary(val id: String, val name: String, val revision: Long,
    val copiedRevision: Long?, val recoveryMessage: String?, val updatedAtMillis: Long? = null)
internal data class MarkdownSaveCopyLaunch(val requestId: String, val name: String)
/** Immutable saved text for one external edit return; it grants no URI or Save-copy authority. */
internal class MarkdownEditResultSnapshot internal constructor(
    internal val owner: MarkdownEditModel, internal val editVersion: Long, internal val authority: Long,
    val draftId: String, val editorAdmission: Long, val revision: Long,
    val source: MarkdownSourceIdentity, val codec: MarkdownSourceCodec, val text: String)
internal class MarkdownReloadRequest internal constructor(val draftId: String,
    internal val admission: Long, internal val editVersion: Long, internal val navigation: Long)
internal data class MarkdownReturnedPicker(val requestId: String, val destination: Uri?)
internal class MarkdownRetirePickerRequest internal constructor(
    internal val result: MarkdownReturnedPicker, internal val authority: Long, internal val navigation: Long)
internal data class MarkdownRetiredPickerResult(val requestId: String, val destination: Uri?,
    val recordedState: MarkdownCopyState)
internal data class MarkdownEditState(
    val draft: MarkdownDraft? = null,
    val editorAdmission: Long = 0L,
    val text: String = "",
    val drafts: List<MarkdownDraftSummary> = emptyList(),
    val hydrated: Boolean = false,
    val writesReady: Boolean = false,
    val recoveryChecking: Boolean = false,
    val recoveryInspection: MarkdownDraftInspection? = null,
    val recoveryDraft: MarkdownReadOnlyDraft? = null,
    val recoveryListing: Boolean = false,
    val returnedPicker: MarkdownReturnedPicker? = null,
    val retiringReturnedPicker: Boolean = false,
    val retiredPickerResult: MarkdownRetiredPickerResult? = null,
    val recoveryError: String? = null,
    val draftsUnavailable: Boolean = false,
    val loading: Boolean = false,
    val checkpointing: Boolean = false,
    val preparingCopy: Boolean = false,
    val pendingCopy: MarkdownCopyAttempt? = null,
    val writingCopy: Boolean = false,
    val copyReceiptPending: Boolean = false,
    val canReloadSavedDraft: Boolean = false,
    val previewVisible: Boolean = false,
    val previewLoading: Boolean = false,
    val preview: MarkdownDocument? = null,
    val previewKey: Long = 0L,
    val error: String? = null,
    val notice: String? = null,
    val draftChoiceRequired: Boolean = false,
    val draftChoices: List<MarkdownDraftSummary> = emptyList(),
) {
    val dirty: Boolean get() = draft != null && text != draft.text
    val readOnly: Boolean get() = !writesReady || recoveryDraft != null
    val displayedText: String get() = recoveryDraft?.text ?: text
    val displayedName: String? get() = if (recoveryListing) null else recoveryDraft?.pin?.source?.name ?: draft?.source?.name
    val showingDocument: Boolean get() = !recoveryListing && (recoveryDraft != null || draft != null)
    val listedDrafts: List<MarkdownDraftSummary> get() = if (draftChoiceRequired) draftChoices else drafts
    val draftCount: Int get() = drafts.size
    val hasRecoverableDrafts: Boolean get() = drafts.isNotEmpty() || draft != null || draftsUnavailable
}

internal enum class MarkdownTextViewportKind { SOURCE, PREVIEW }
internal sealed class MarkdownTextViewportIdentity {
    data class Live(val draftId: String, val admission: Long, val editVersion: Long) : MarkdownTextViewportIdentity()
    data class Inspected(val draftId: String, val revision: Long, val recordSha256: String) : MarkdownTextViewportIdentity()
}
/** A unique presentation owner; matching ticket numbers alone cannot admit a retired route. */
internal class MarkdownTextViewportBinding internal constructor(val requestKey: Long,
    val kind: MarkdownTextViewportKind, internal val identity: MarkdownTextViewportIdentity)

/** Owns source drafts independently of the reader. Save copy never writes to a source URI. */
internal class MarkdownEditModel private constructor(application: Application,
    private val store: MarkdownDraftStore, val externalResultOnly: Boolean) : AndroidViewModel(application) {
    constructor(application: Application) : this(application,
        MarkdownDraftStore(File(application.filesDir, "markdown-drafts")), false)
    /** The caller owns admission and an isolated app-private session directory. */
    constructor(application: Application, isolatedStore: MarkdownDraftStore) : this(application, isolatedStore, true)
    private val externalResultScopeJob = if (externalResultOnly) viewModelScope.coroutineContext[Job] else null
    private val storeMutex = Mutex()
    private val checkpointMutex = Mutex()
    private data class PendingCheckpoint(val id: String, val revision: Long, val text: String, val observedFailure: Exception? = null)
    private var failedCheckpoint: PendingCheckpoint? = null
    private var checkpointError: String? = null
    private var reloadRequest: MarkdownReloadRequest? = null
    private val mutable = MutableStateFlow(MarkdownEditState())
    val state: StateFlow<MarkdownEditState> = mutable.asStateFlow()
    // The editing session survives Activity recreation; no view or callback is retained here.
    private val documentFontOwner = Any()
    private var documentFontIdentity: Long? = null
    private var documentFontAdmissionCaptured = false
    private var documentFontAdmission = -1L
    /** Standalone draft presentation must not steal a retained reader font owner. */
    internal val hasDocumentFontInteraction: Boolean get() = documentFontIdentity != null

    internal fun bindDocumentFontInteraction(retainedInStack: Boolean, active: Boolean,
        identity: Long?, onChange: (Any, Boolean, Long) -> Unit) {
        val current = state.value
        if (!retainedInStack || current.draft == null && !current.loading) {
            endDocumentFontInteraction(onChange)
            return
        }
        if (documentFontIdentity != null && documentFontIdentity != identity) releaseDocumentFontInteraction(onChange)
        // A displaced or standalone edit cannot silently claim a newer reader document.
        if ((!documentFontAdmissionCaptured || documentFontAdmission != current.editorAdmission) &&
            (active || documentFontIdentity != null)) {
            documentFontAdmissionCaptured = true
            documentFontAdmission = current.editorAdmission
            if (documentFontIdentity == null && identity != null) {
                documentFontIdentity = identity
                onChange(documentFontOwner, true, identity)
            }
        }
    }

    internal fun endDocumentFontInteraction(onChange: (Any, Boolean, Long) -> Unit) {
        documentFontAdmissionCaptured = false
        documentFontAdmission = -1L
        releaseDocumentFontInteraction(onChange)
    }

    private fun releaseDocumentFontInteraction(onChange: (Any, Boolean, Long) -> Unit) {
        val identity = documentFontIdentity ?: return
        documentFontIdentity = null
        onChange(documentFontOwner, false, identity)
    }
    private var navigation = 0L
    private var navigationWork: Job? = null
    private class PendingDraft(val request: Long, val id: String)
    private var pendingDraft: PendingDraft? = null

    /** Only the current app-private draft navigation may survive another save while loading.
     * This is restoration metadata, never an input capability or leave/admission proof.
     */
    internal fun restorableDraftId(): String? = mutable.value.draft?.id ?:
        pendingDraft?.takeIf { it.request == navigation && navigationWork?.isActive == true }?.id
    @Volatile private var authorityEpoch = 0L
    private var recoveryEpoch = 0L
    private class RecoveryRequired : IOException("Draft recovery must finish before editing or saving a copy.")
    private var editVersion = 0L
    private val editHistory = MarkdownEditHistory()
    private var historyField: Any? = null
    private var historyAnchor: EditorHistoryAnchor? = null
    private var historyReplay: EditorHistoryReplay? = null
    private data class EditorHistoryContinuation(val draft: MarkdownDraft,
        val owner: MarkdownEditHistory.Owner, val version: Long)
    internal class EditorHistoryAnchor internal constructor(internal val field: Any,
        internal val owner: MarkdownEditHistory.Owner, internal val beforeVersion: Long,
        internal val beforeLength: Int, internal var lastVersion: Long)
    internal class EditorHistoryReplay internal constructor(internal val field: Any,
        internal val owner: MarkdownEditHistory.Owner,
        internal val ticket: MarkdownEditHistory.ReplayTicket) {
        internal var proof: MarkdownEditHistory.ReplayProof? = null
        internal var validationAttempted = false
        val start: Int get() = ticket.start
        val removed: String get() = ticket.removed
        val inserted: String get() = ticket.inserted
        val selection: MarkdownEditHistory.Selection get() = ticket.selection
    }
    private data class SavedTextViewport(val identity: MarkdownTextViewportIdentity, val position: TextPosition)
    private var sourceViewport: SavedTextViewport? = null
    private var previewViewport: SavedTextViewport? = null
    private var textViewportBinding: MarkdownTextViewportBinding? = null
    private var checkpoint: Job? = null
    private data class AcceptedCheckpoint(val id: String, val revision: Long, val text: String,
        val admission: Long, val authority: Long, val editVersion: Long)
    private var acceptedCheckpoint: AcceptedCheckpoint? = null
    private var checkpointOwner: Job? = null
    private var checkpointClosed = false
    private var checkpointStopped = false
    private var checkpointFallbackShown = false
    private var checkpointFallbackIntent: AcceptedCheckpoint? = null
    private var closedEditorCommitReported = false
    private var previewWork: Job? = null
    private var inspectedDraftWork: Job? = null
    private var output: Job? = null
    private var lastOutputJob: Job? = null
    private var outputSignal: CancellationSignal? = null
    private var outputRequest: String? = null
    private var userCancelledOutput: String? = null
    private data class CopyReceipt(val requestId: String, val result: MarkdownCopyState, val message: String?)
    private var unrecordedCopy: CopyReceipt? = null
    private var recordingReceipt = false
    private var pickerRetirement: MarkdownRetirePickerRequest? = null

    init { viewModelScope.launch { refreshDrafts() } }

    // A committed mutation must return its receipt even if its initiating UI is cancelled.
    private suspend fun <T> stored(action: () -> T): T = withContext(NonCancellable) {
        storeMutex.withLock { withContext(Dispatchers.IO) { action() } }
    }

    // Inspection owns no mutation receipt: obsolete work must remain cancellable in the queue and IO.
    private suspend fun <T> inspected(action: (checkCancelled: () -> Unit) -> T): T =
        storeMutex.withLock {
            withContext(Dispatchers.IO) {
                val worker = currentCoroutineContext()
                worker.ensureActive()
                action { worker.ensureActive() }.also { worker.ensureActive() }
            }
        }

    private fun retireInspectedDraftRead() {
        inspectedDraftWork?.cancel()
        inspectedDraftWork = null
    }

    // Recheck after queueing: an inspection pin never authorizes a normal store operation.
    private suspend fun <T> writableStored(epoch: Long = authorityEpoch, action: () -> T): T {
        try {
            return stored {
                if (!mutable.value.writesReady || epoch != authorityEpoch) throw RecoveryRequired()
                action()
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            if (failure !is RecoveryRequired) {
                try { refreshDrafts() }
                catch (cancelled: CancellationException) {
                    // Cancellation of the later read must not erase an independent store failure.
                    throw CancellationException(cancelled.message).also {
                        it.initCause(cancelled)
                        it.addSuppressed(failure)
                    }
                }
            }
            throw failure
        }
    }

    private fun requireWritable(): Boolean {
        if (mutable.value.writesReady && mutable.value.recoveryDraft == null) return true
        reportInputFailure("Editing and Save copy are paused. Retry draft recovery; your current text is preserved.")
        return false
    }

    fun retryRecovery() { viewModelScope.launch { refreshDrafts() } }

    /** This changes presentation only. A live editor buffer remains owned and unchanged. */
    fun showRecoveryDrafts() {
        ++navigation
        retireInspectedDraftRead()
        previewWork?.cancel()
        mutable.value = mutable.value.copy(recoveryListing = true, recoveryDraft = null,
            previewVisible = false, preview = null, previewLoading = false, loading = false,
            previewKey = mutable.value.previewKey + 1)
    }

    fun showRetainedText() {
        if (mutable.value.draft == null) return
        ++navigation
        retireInspectedDraftRead()
        previewWork?.cancel()
        mutable.value = mutable.value.copy(recoveryListing = false, recoveryDraft = null,
            previewVisible = false, preview = null, previewLoading = false, loading = false,
            previewKey = mutable.value.previewKey + 1)
    }

    fun openInspectedDraft(pin: MarkdownInspectedDraft) {
        if (mutable.value.recoveryInspection?.drafts?.contains(pin) != true) return
        val epoch = recoveryEpoch
        val request = ++navigation
        retireInspectedDraftRead()
        previewWork?.cancel()
        mutable.value = mutable.value.copy(loading = true, previewLoading = false)
        inspectedDraftWork = viewModelScope.launch {
            try {
                val recovered = inspected { checkCancelled -> store.readInspectedDraft(pin, checkCancelled) }
                if (epoch != recoveryEpoch || request != navigation ||
                    mutable.value.recoveryInspection?.drafts?.contains(pin) != true) return@launch
                mutable.value = mutable.value.copy(recoveryDraft = recovered, recoveryListing = false,
                    previewVisible = false, preview = null, previewLoading = false, loading = false,
                    previewKey = mutable.value.previewKey + 1, error = null)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (epoch == recoveryEpoch && request == navigation)
                    fail("This saved draft could not be verified; the previous text is preserved", failure)
            } finally {
                // A newer recovery check retires publication, but this still owns its loading flag
                // unless another navigation request has taken over.
                if (request == navigation) mutable.value = mutable.value.copy(loading = false)
            }
        }
    }

    fun resumeReturnedPicker() {
        if (externalResultOnly) return
        val result = mutable.value.returnedPicker ?: return
        if (!mutable.value.writesReady) return
        acceptSaveCopy(result.requestId, result.destination)
    }

    private fun copyReceiptOutstanding(): Boolean = mutable.value.copyReceiptPending || unrecordedCopy != null || recordingReceipt
    private fun copyRecoveryOutstanding(): Boolean = copyReceiptOutstanding() ||
        mutable.value.returnedPicker != null || mutable.value.retiringReturnedPicker

    fun prepareReturnedPickerRetirement(): MarkdownRetirePickerRequest? {
        if (externalResultOnly) return null
        val current = mutable.value
        val result = current.returnedPicker ?: return null
        if (!current.writesReady || current.retiringReturnedPicker || current.preparingCopy ||
            current.writingCopy || output != null || current.copyReceiptPending || unrecordedCopy != null || recordingReceipt) return null
        return MarkdownRetirePickerRequest(result, authorityEpoch, navigation).also { pickerRetirement = it }
    }

    fun cancelReturnedPickerRetirement(request: MarkdownRetirePickerRequest) {
        if (externalResultOnly) return
        if (pickerRetirement === request) pickerRetirement = null
    }

    private fun ownsPickerRetirement(request: MarkdownRetirePickerRequest): Boolean {
        val current = mutable.value
        return pickerRetirement === request && current.returnedPicker === request.result &&
            current.writesReady && request.authority == authorityEpoch && request.navigation == navigation &&
            !current.preparingCopy && !current.writingCopy && output == null &&
            !current.copyReceiptPending && unrecordedCopy == null && !recordingReceipt
    }

    private data class RetiredPickerProof(val draft: MarkdownDraft?, val pending: MarkdownCopyAttempt?, val reason: String?)
    private fun retired(attempt: app.smallthingz.alldoc.editing.MarkdownCopySummary): Boolean = when (attempt.state) {
        MarkdownCopyState.COMPLETED, MarkdownCopyState.FAILED, MarkdownCopyState.CANCELLED -> true
        MarkdownCopyState.UNKNOWN -> attempt.uncertaintyAcknowledged
        else -> false
    }

    /** Explicitly dismisses a returned result; it never opens, deletes or writes its destination. */
    suspend fun retireReturnedPicker(request: MarkdownRetirePickerRequest): Boolean {
        if (externalResultOnly) return false
        if (mutable.value.retiringReturnedPicker || !ownsPickerRetirement(request)) return false
        mutable.value = mutable.value.copy(retiringReturnedPicker = true)
        return try {
            // Queueing is cancellable. Once admitted, normal strict recovery may publish a receipt;
            // preserve that existing owner instead of treating it as nonmutating inspection.
            val proof = storeMutex.withLock {
                currentCoroutineContext().ensureActive()
                if (!ownsPickerRetirement(request)) return@withLock null
                withContext(NonCancellable + Dispatchers.IO) {
                    if (!ownsPickerRetirement(request)) return@withContext null
                    val catalog = store.list()
                    val pending = store.pendingCopy()
                    val matches = catalog.filter { it.attempt?.requestId == request.result.requestId }
                    val match = matches.singleOrNull()
                    when {
                        match == null -> RetiredPickerProof(null, pending,
                            "The earlier request could not be verified. Its returned result is still retained; no file was opened.")
                        pending?.requestId == request.result.requestId || !retired(requireNotNull(match.attempt)) ->
                            RetiredPickerProof(null, pending,
                                "This request still needs its existing save or review action. Its returned result was not dismissed.")
                        else -> {
                            val current = store.load(match.id)
                            val attempt = current.attempt
                            if (attempt?.requestId != request.result.requestId || !retired(requireNotNull(attempt).summary()))
                                RetiredPickerProof(null, pending, "The earlier request changed during verification. Its returned result is still retained.")
                            else RetiredPickerProof(current, pending, null)
                        }
                    }
                }
            } ?: return false
            currentCoroutineContext().ensureActive()
            if (!ownsPickerRetirement(request)) return false
            val saved = proof.draft
            if (saved == null) {
                mutable.value = mutable.value.copy(error = proof.reason)
                return false
            }
            applySavedMetadata(saved)
            mutable.value = mutable.value.copy(returnedPicker = null, pendingCopy = proof.pending,
                retiredPickerResult = MarkdownRetiredPickerResult(request.result.requestId,
                    request.result.destination, requireNotNull(saved.attempt).state), error = null,
                notice = "Returned picker result dismissed. Any selected file was left untouched; the recorded copy outcome is unchanged.")
            true
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            if (ownsPickerRetirement(request)) {
                fail("Couldn’t verify the earlier request; its returned result is preserved", failure)
                refreshDrafts()
            }
            false
        } finally {
            if (pickerRetirement === request) pickerRetirement = null
            mutable.value = mutable.value.copy(retiringReturnedPicker = false)
        }
    }

    private fun launchNavigation(block: suspend CoroutineScope.() -> Unit) {
        val work = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY, block = block)
        navigationWork = work
        work.invokeOnCompletion { if (navigationWork === work) navigationWork = null }
        work.start()
    }

    internal suspend fun prepareExternalOpen(): Boolean {
        while (true) {
            val pending = navigationWork
            pending?.join()
            state.first { it.hydrated && !it.loading && !it.recoveryChecking }
            // A hydration waiter can install the actual draft admission before it completes.
            if (navigationWork !== pending) continue
            val before = mutable.value
            if (!before.hydrated || before.loading || before.recoveryChecking) continue
            val request = navigation
            val epoch = authorityEpoch
            requestCheckpoint()
            val saved = flushForLeave()
            currentCoroutineContext().ensureActive()
            val after = mutable.value
            return saved && navigationWork === pending && request == navigation && epoch == authorityEpoch &&
                !after.loading && !after.recoveryChecking && after.draft?.id == before.draft?.id &&
                after.editorAdmission == before.editorAdmission
        }
    }

    fun begin(source: suspend () -> MarkdownEditSource?) {
        if (!mutable.value.hydrated) {
            val waiting = ++navigation
            launchNavigation {
                state.first { it.hydrated && !it.recoveryChecking }
                if (waiting == navigation) begin(source)
            }
            return
        }
        if (!requireWritable()) return
        val epoch = authorityEpoch
        val request = ++navigation
        retireInspectedDraftRead()
        launchNavigation {
            if (!flushForLeave() || request != navigation || !requireWritable()) return@launchNavigation
            previewWork?.cancel()
            val continuation = prepareEditorHistoryReadmission()
            mutable.value = mutable.value.copy(draft = null, text = "", previewVisible = false,
                preview = null, previewLoading = false, loading = true, error = null, notice = null,
                draftChoiceRequired = false, draftChoices = emptyList())
            try {
                val admitted = source() ?: throw IOException("This document is no longer available for editing.")
                currentCoroutineContext().ensureActive()
                if (request != navigation) return@launchNavigation
                val draft = writableStored(epoch) { store.create(admitted) }
                if (request != navigation || epoch != authorityEpoch || !mutable.value.writesReady) return@launchNavigation
                val admission = mutable.value.editorAdmission + 1L
                val retained = adopt(draft, continuation)
                val current = mutable.value
                if (request != navigation || epoch != authorityEpoch || !current.writesReady ||
                    current.editorAdmission != admission || current.draft?.id != draft.id) return@launchNavigation
                // A verified continuation already owns this saved draft. Re-entering recovery
                // here would revoke its freshly transferred history; only its summary is due.
                if (retained) updateSummary(draft) else refreshDrafts()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (request == navigation) {
                if (failure is app.smallthingz.alldoc.editing.MarkdownDraftChoiceRequired) {
                    if (mutable.value.writesReady)
                        mutable.value = mutable.value.copy(draftChoiceRequired = true,
                            draftChoices = failure.matchingDrafts.map(::summary), error = null,
                            notice = "Choose a saved draft to continue.")
                } else fail("Couldn’t start editing", failure)
            } }
            catch (_: OutOfMemoryError) { if (request == navigation) memoryFailure() }
            finally { if (request == navigation) {
                if (mutable.value.draft == null) resetEditorHistory(null, 0)
                mutable.value = mutable.value.copy(loading = false)
            } }
        }
    }

    fun openDraft(id: String) {
        if (!mutable.value.hydrated) {
            val waiting = ++navigation
            val pending = PendingDraft(waiting, id)
            pendingDraft = pending
            launchNavigation {
                try {
                    state.first { it.hydrated && !it.recoveryChecking }
                    if (waiting == navigation) openDraft(id)
                } finally { if (pendingDraft === pending) pendingDraft = null }
            }
            return
        }
        if (!mutable.value.writesReady) {
            mutable.value.recoveryInspection?.drafts?.find { it.id == id }?.let(::openInspectedDraft)
            return
        }
        val epoch = authorityEpoch
        val request = ++navigation
        val pending = PendingDraft(request, id)
        pendingDraft = pending
        retireInspectedDraftRead()
        launchNavigation {
            try {
                if (!flushForLeave() || request != navigation) return@launchNavigation
                previewWork?.cancel()
                val continuation = prepareEditorHistoryReadmission()
                mutable.value = mutable.value.copy(draft = null, text = "", previewVisible = false,
                    preview = null, previewLoading = false, loading = true, error = null, notice = null,
                    draftChoiceRequired = false, draftChoices = emptyList())
                try {
                    val draft = writableStored(epoch) { store.load(id) }
                    if (request == navigation && epoch == authorityEpoch && mutable.value.writesReady) adopt(draft, continuation)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    // A failure observer may synchronously save Activity state. Retire this
                    // target before reporting it, without clearing a reentrant replacement.
                    if (pendingDraft === pending) pendingDraft = null
                    if (request == navigation) fail("Couldn’t open this draft", failure)
                }
                finally {
                    if (pendingDraft === pending) pendingDraft = null
                    if (request == navigation) {
                        if (mutable.value.draft == null) resetEditorHistory(null, 0)
                        mutable.value = mutable.value.copy(loading = false)
                    }
                }
            } finally { if (pendingDraft === pending) pendingDraft = null }
        }
    }

    fun showDrafts() {
        if (!mutable.value.writesReady || mutable.value.recoveryDraft != null) { showRecoveryDrafts(); return }
        val request = ++navigation
        retireInspectedDraftRead()
        launchNavigation {
            if (!flushForLeave() || request != navigation) return@launchNavigation
            previewWork?.cancel()
            resetEditorHistory(null, 0)
            mutable.value = mutable.value.copy(draft = null, text = "", previewVisible = false,
                preview = null, previewLoading = false, loading = false, error = null, notice = null, draftChoiceRequired = false, draftChoices = emptyList())
            refreshDrafts()
        }
    }

    private fun adopt(draft: MarkdownDraft, continuation: EditorHistoryContinuation? = null): Boolean {
        if (externalResultOnly) check(draft.attempt == null && draft.lastCopiedRevision == null &&
            draft.lastUncertainCopy == null) { "This external editing session contains an unexpected copy record." }
        // A validated new editor admission retires the old failed tail; it does not retry that tail.
        acceptedCheckpoint = null
        checkpointStopped = false
        previewWork?.cancel()
        editVersion++
        val nextOwner = MarkdownEditHistory.Owner(draft.id, mutable.value.editorAdmission + 1)
        val retained = continuation?.let {
            it.draft.id == draft.id && it.draft.source == draft.source && it.draft.codec == draft.codec &&
                it.draft.revision == draft.revision && it.draft.text == draft.text &&
                editHistory.readmit(it.owner, it.version, nextOwner, editVersion, draft.text.length)
        } == true
        if (!retained) resetEditorHistory(nextOwner, draft.text.length)
        historyField = null
        mutable.value = mutable.value.copy(draft = draft, text = draft.text, loading = false,
            recoveryDraft = null, recoveryListing = false,
            editorAdmission = mutable.value.editorAdmission + 1,
            canReloadSavedDraft = false,
            checkpointing = false, previewVisible = false, preview = null, previewLoading = false,
            previewKey = mutable.value.previewKey + 1, error = null, draftChoiceRequired = false, draftChoices = emptyList(),
            notice = draft.attempt?.takeIf { it.state == MarkdownCopyState.UNKNOWN }?.message)
        return retained
    }

    fun updateText(text: String) {
        val current = mutable.value
        if (!current.writesReady || current.recoveryDraft != null || current.recoveryListing ||
            current.draft == null || current.text == text) return
        // Clear availability before publishing an untracked mutation to immediate collectors.
        resetEditorHistory()
        applyEditorText(text)
        resetEditorHistory()
    }

    private fun applyEditorText(text: String) {
        if (!mutable.value.writesReady || mutable.value.recoveryDraft != null || mutable.value.recoveryListing ||
            mutable.value.draft == null || mutable.value.text == text) return
        editVersion++
        val current = mutable.value
        mutable.value = current.copy(text = text, notice = null,
            preview = if (current.previewVisible) null else current.preview,
            previewLoading = current.previewVisible || current.previewLoading)
        scheduleCheckpoint()
        if (mutable.value.previewVisible) showPreview(true)
    }
    /** Retained IME input needs the same live admission; closed editors cannot accept or save new input. */
    fun retainEditorCommit(draftId: String, admission: Long, text: String) {
        val current = mutable.value
        if (current.draft?.id != draftId || current.editorAdmission != admission || current.text == text) return
        if (checkpointClosed) {
            // Do not replace accepted text or its mutation receipt after the final handoff closed.
            reportClosedEditorCommit()
            return
        }
        if (current.writesReady && !current.readOnly && !current.recoveryListing) {
            val beforeVersion = editVersion
            val trackedReplay = historyReplay?.let { it.owner == historyOwner() && it.ticket.expectedVersion == beforeVersion } == true
            val trackedAnchor = historyAnchor?.let { it.owner == historyOwner() && it.lastVersion == beforeVersion } == true
            if (!trackedReplay && !trackedAnchor) resetEditorHistory()
            applyEditorText(text)
            if (mutable.value.text == text && editVersion != beforeVersion) {
                val anchor = historyAnchor
                when {
                    historyReplay?.let { it.owner == historyOwner() && it.ticket.expectedVersion == beforeVersion } == true -> Unit
                    anchor != null && anchor.owner == historyOwner() && anchor.lastVersion == beforeVersion -> anchor.lastVersion = editVersion
                    else -> resetEditorHistory()
                }
            }
            return
        }
        // The field was admitted before recovery; only that exact editor can preserve its accepted text.
        editVersion++
        val refreshPreview = current.recoveryDraft == null && current.previewVisible
        resetEditorHistory(textLength = text.length)
        mutable.value = current.copy(text = text, previewKey = current.previewKey + if (current.recoveryDraft == null) 1 else 0,
            preview = if (refreshPreview) null else current.preview,
            previewLoading = refreshPreview || current.previewLoading,
            notice = "The last input from your editor is retained here. Retry recovery before leaving.")
        if (refreshPreview) showPreview(true)
    }

    fun reportInputFailure(message: String) { mutable.value = mutable.value.copy(notice = message) }

    private fun historyOwner(): MarkdownEditHistory.Owner? = mutable.value.draft?.let {
        MarkdownEditHistory.Owner(it.id, mutable.value.editorAdmission)
    }

    private fun historyWritable(): Boolean = !checkpointClosed && mutable.value.writesReady &&
        !mutable.value.readOnly && !mutable.value.recoveryListing && !mutable.value.loading && mutable.value.draft != null

    private fun resetEditorHistory(owner: MarkdownEditHistory.Owner? = historyOwner(),
        textLength: Int = mutable.value.text.length) {
        historyAnchor = null; historyReplay?.proof = null; historyReplay = null
        editHistory.reset(owner, editVersion, textLength)
    }

    private fun prepareEditorHistoryReadmission(): EditorHistoryContinuation? {
        val current = mutable.value
        // The flush has settled checkpoint revisions; never carry an unresolved input/replay.
        val continuation = if (historyWritable() && !current.dirty &&
            historyAnchor == null && historyReplay == null) {
            try { EditorHistoryContinuation(requireNotNull(current.draft), requireNotNull(historyOwner()), editVersion) }
            catch (_: OutOfMemoryError) { null }
        } else null
        historyField = null
        if (continuation == null) resetEditorHistory(null, 0) else editHistory.boundary()
        return continuation
    }

    val canUndoEditorHistory: Boolean get() = historyField != null && historyWritable() &&
        historyAnchor == null && historyReplay == null && editHistory.canUndo
    val canRedoEditorHistory: Boolean get() = historyField != null && historyWritable() &&
        historyAnchor == null && historyReplay == null && editHistory.canRedo

    fun bindEditorHistoryField(field: Any, draftId: String, admission: Long) {
        if (historyOwner() != MarkdownEditHistory.Owner(draftId, admission)) return
        if (historyField === field) return
        if (historyAnchor != null || historyReplay != null) resetEditorHistory()
        historyField = field
        editHistory.boundary()
    }

    fun releaseEditorHistoryField(field: Any) {
        if (historyField !== field) return
        if (historyAnchor != null || historyReplay != null) resetEditorHistory()
        historyField = null
        editHistory.boundary()
    }

    fun editorHistoryBoundary(field: Any) {
        if (historyField === field) editHistory.boundary()
    }

    fun beginEditorHistoryMutation(field: Any): EditorHistoryAnchor? {
        if (historyField !== field || !historyWritable() || historyReplay != null) return null
        if (historyAnchor != null) resetEditorHistory()
        return EditorHistoryAnchor(field, requireNotNull(historyOwner()), editVersion,
            mutable.value.text.length, editVersion).also { historyAnchor = it }
    }

    fun finishEditorHistoryMutation(anchor: EditorHistoryAnchor, start: Int, removed: String,
        inserted: String, beforeSelection: MarkdownEditHistory.Selection,
        afterSelection: MarkdownEditHistory.Selection, merge: MarkdownEditHistory.Merge) {
        if (historyAnchor !== anchor || historyField !== anchor.field || historyOwner() != anchor.owner) return
        historyAnchor = null
        val current = mutable.value
        try {
            val expectedLength = anchor.beforeLength.toLong() - removed.length + inserted.length
            if (!historyWritable() || anchor.lastVersion != editVersion || expectedLength != current.text.length.toLong() ||
                start < 0 || start.toLong() + inserted.length > current.text.length ||
                !current.text.regionMatches(start, inserted, 0, inserted.length)) {
                resetEditorHistory()
                return
            }
            val result = editHistory.recordAccepted(MarkdownEditHistory.AcceptedEdit(anchor.owner,
                anchor.beforeVersion, editVersion, anchor.beforeLength, start, removed, inserted,
                beforeSelection, afterSelection, merge))
            if (result == MarkdownEditHistory.RecordResult.RESET)
                reportInputFailure("Undo history was cleared. Your current text is preserved.")
        } catch (_: OutOfMemoryError) {
            resetEditorHistory()
            reportInputFailure("Not enough memory for Undo. Your current text is preserved.")
        } catch (_: IllegalArgumentException) {
            resetEditorHistory()
            reportInputFailure("Undo history changed. Your current text is preserved.")
        }
    }

    fun invalidateEditorHistory(field: Any, anchor: Any?, message: String) {
        if (historyField !== field || anchor != null && historyAnchor !== anchor) return
        resetEditorHistory()
        reportInputFailure(message)
    }

    fun prepareEditorHistoryReplay(field: Any, direction: MarkdownEditHistory.Direction): EditorHistoryReplay? {
        if (historyField !== field || !historyWritable() || historyAnchor != null || historyReplay != null) return null
        val owner = historyOwner() ?: return null
        return try {
            editHistory.prepareReplay(owner, editVersion, mutable.value.text, direction)?.let {
                EditorHistoryReplay(field, owner, it).also { replay -> historyReplay = replay }
            }
        } catch (_: OutOfMemoryError) {
            resetEditorHistory()
            reportInputFailure("Not enough memory for Undo. Your current text is preserved.")
            null
        }
    }

    /** Validate once against the already-owned immutable model string, before restoring selection. */
    fun validateEditorHistoryReplay(field: Any, replay: EditorHistoryReplay, actualText: String): Boolean {
        if (historyField !== field || historyReplay !== replay || historyOwner() != replay.owner ||
            !historyWritable() || mutable.value.text != actualText) return false
        if (!replay.validationAttempted) {
            replay.validationAttempted = true
            try {
                replay.proof = editHistory.validateReplayResult(replay.ticket, replay.owner, editVersion, mutable.value.text)
            } catch (_: OutOfMemoryError) {
                resetEditorHistory()
                reportInputFailure("Not enough memory to finish Undo. Your current text is preserved.")
            }
        }
        return replay.proof?.acceptedText === mutable.value.text && historyReplay === replay &&
            editVersion == replay.ticket.expectedVersion + 1L
    }

    fun finishEditorHistoryReplay(field: Any, replay: EditorHistoryReplay, actualText: String,
        selection: MarkdownEditHistory.Selection): Boolean {
        if (historyField !== field || historyReplay !== replay || historyOwner() != replay.owner) return false
        if (!historyWritable() || mutable.value.text != actualText) {
            resetEditorHistory()
            reportInputFailure("Undo could not finish. Your current text is preserved.")
            return false
        }
        if (!replay.validationAttempted) validateEditorHistoryReplay(field, replay, actualText)
        if (historyReplay !== replay) return false
        historyReplay = null
        // Completion consumes the canonical string identity and the prior exact-result proof; no rescan.
        val accepted = editHistory.completeReplay(replay.ticket, replay.owner, editVersion, mutable.value.text, selection, replay.proof)
        replay.proof = null
        if (!accepted) reportInputFailure("Undo could not finish. Your current text is preserved.")
        return accepted
    }

    fun abandonEditorHistoryReplay(field: Any, replay: EditorHistoryReplay) {
        if (historyField !== field || historyReplay !== replay) return
        historyReplay = null; replay.proof = null
        if (editVersion == replay.ticket.expectedVersion) editHistory.abandonReplay(replay.ticket)
        else resetEditorHistory()
        reportInputFailure("Undo could not finish. Your current text is preserved.")
    }

    private fun scheduleCheckpoint() {
        checkpoint?.cancel()
        // An older writer can make currently clean Undo text dirty when its receipt arrives.
        if (checkpointClosed || checkpointStopped || !mutable.value.writesReady ||
            !mutable.value.dirty && !mutable.value.checkpointing) return
        checkpoint = viewModelScope.launch { delay(300); persistCurrent() }
    }

    val canRetryStoppedCheckpoint: Boolean
        get() {
            val failure = failedCheckpoint ?: return false
            val current = mutable.value
            val draft = current.draft ?: return false
            return checkpointStopped && failure.observedFailure is MarkdownDraftStore.CheckpointNotPublishedException &&
                draft.id == failure.id && draft.revision == failure.revision &&
                current.writesReady && !current.readOnly && !current.recoveryListing && !current.loading
        }

    suspend fun retryCheckpoint() {
        if (!canRetryStoppedCheckpoint) {
            flushForLeave()
        } else if (checkpointOwner == null) {
            requestCheckpoint(requireNotNull(failedCheckpoint))
        }
    }

    fun requestCheckpoint() = requestCheckpoint(retry = null)

    private fun requestCheckpoint(retry: PendingCheckpoint?) {
        checkpoint?.cancel(); checkpoint = null
        if (checkpointClosed) return
        val current = mutable.value
        val draft = current.draft ?: return
        if (current.readOnly || current.recoveryListing ||
            retry == null && !current.dirty && !current.checkpointing) return
        val requested = AcceptedCheckpoint(draft.id, draft.revision, current.text,
            current.editorAdmission, authorityEpoch, editVersion)
        acceptedCheckpoint = requested
        if (checkpointOwner != null || checkpointStopped && retry == null) return
        // One finite owner accepts before the UI callback returns. It owns no idle scope.
        val owner = SupervisorJob()
        checkpointOwner = owner
        CoroutineScope(owner + Dispatchers.Main.immediate).launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try {
                var explicitRetry = retry
                while (acceptedCheckpoint != null && (!checkpointStopped || explicitRetry != null)) {
                    val settled = checkpointMutex.withLock {
                        // Select after queue admission so later accepted edits coalesce behind an older write.
                        val accepted = acceptedCheckpoint ?: return@withLock true
                        acceptedCheckpoint = null
                        try {
                            val ownsRetry = explicitRetry == null ||
                                accepted.authority == requested.authority && accepted.admission == requested.admission
                            val saved = ownsRetry && persistCheckpoint(accepted, explicitRetry)
                            saved.also { success ->
                                if (!success) {
                                    if (acceptedCheckpoint == null) acceptedCheckpoint = accepted
                                    checkpointStopped = true
                                    reportUnsavedCheckpoint()
                                } else if (explicitRetry != null && acceptedCheckpoint == null && mutable.value.dirty) {
                                    scheduleCheckpoint()
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            if (acceptedCheckpoint == null) acceptedCheckpoint = accepted
                            checkpointStopped = true
                            reportUnsavedCheckpoint()
                            throw cancelled
                        }
                    }
                    explicitRetry = null
                    if (!settled) break
                }
            } finally {
                if (checkpointOwner === owner) checkpointOwner = null
                owner.complete()
                if (checkpointClosed && mutable.value.dirty) reportUnsavedCheckpoint()
            }
        }
    }

    private fun reportUnsavedCheckpoint(intent: AcceptedCheckpoint? = acceptedCheckpoint) {
        if (checkpointFallbackShown && checkpointFallbackIntent == intent) return
        try {
            android.widget.Toast.makeText(getApplication<Application>(),
                "The latest draft changes may be unsaved. Reopen Drafts to review recovery.",
                android.widget.Toast.LENGTH_LONG).show()
            checkpointFallbackShown = true
            checkpointFallbackIntent = intent
        } catch (failure: Exception) {
            android.util.Log.e("AllDoc", "Could not display the unsaved draft warning", failure)
        }
    }

    private fun reportClosedEditorCommit() {
        val message = "The editor has closed. The last keyboard input was not accepted or saved."
        mutable.value = mutable.value.copy(notice = message)
        if (closedEditorCommitReported) return
        try {
            android.widget.Toast.makeText(getApplication<Application>(), message,
                android.widget.Toast.LENGTH_LONG).show()
            closedEditorCommitReported = true
        } catch (failure: Exception) {
            android.util.Log.e("AllDoc", "Could not display the closed editor warning", failure)
        }
    }

    private fun pauseAcceptedCheckpoint() {
        ++authorityEpoch
        mutable.value = mutable.value.copy(writesReady = false, recoveryChecking = false)
    }

    private suspend fun persistCurrent(): Boolean = checkpointMutex.withLock { persistCheckpoint() }

    /** Called only with checkpointMutex held. Accepted tickets never acquire fresh authority. */
    private suspend fun persistCheckpoint(accepted: AcceptedCheckpoint? = null, retry: PendingCheckpoint? = null): Boolean {
        val before = mutable.value
        if (retry != null && (failedCheckpoint !== retry || !canRetryStoppedCheckpoint)) return false
        if (accepted != null && (before.draft?.id != accepted.id || before.editorAdmission != accepted.admission)) return true
        if (!before.writesReady) return !before.dirty
        val epoch = accepted?.authority ?: authorityEpoch
        if (accepted != null && (before.readOnly || before.recoveryListing || epoch != authorityEpoch)) {
            reportInputFailure("The final draft save is paused because recovery changed. Your current text is still here.")
            return false
        }
        val draft = before.draft ?: return true
        val revision = accepted?.revision ?: draft.revision
        val text = accepted?.text ?: before.text
        val admission = accepted?.admission ?: before.editorAdmission
        val version = accepted?.editVersion ?: editVersion
        if (retry == null && text == draft.text && revision == draft.revision) return true
        mutable.value = before.copy(checkpointing = true)
        return try {
            fun commit(): MarkdownDraft {
                if (accepted != null && (!mutable.value.writesReady || mutable.value.readOnly || mutable.value.recoveryListing ||
                    epoch != authorityEpoch || mutable.value.draft?.id != draft.id || mutable.value.editorAdmission != admission))
                    throw RecoveryRequired()
                // A definite unpublished retry still needs a successful compare against the original revision.
                val uncertain = failedCheckpoint?.takeIf { retry == null && it.id == draft.id && it.revision == revision }
                val recovered = uncertain?.let {
                    // Reconcile an uncertain publication only when its exact submitted bytes are present.
                    // A different independent edit never authorizes overwriting our stale live text.
                    store.load(draft.id).takeIf { actual -> actual.revision > it.revision && actual.text == it.text }
                }
                return store.checkpoint(draft.id, recovered?.revision ?: revision, text)
            }
            // Accepted work owns only the mutation/receipt. Failure inspection belongs to the UI below.
            val saved = if (accepted == null) writableStored(epoch, ::commit) else stored(::commit)
            failedCheckpoint = null
            acceptedCheckpoint?.takeIf { it.id == draft.id && it.admission == admission && it.authority == epoch && it.revision == revision }?.let {
                acceptedCheckpoint = if (it.editVersion <= version) null else it.copy(revision = saved.revision)
            }
            checkpointStopped = false
            if (mutable.value.draft?.id == draft.id && mutable.value.editorAdmission == admission) {
                val currentError = mutable.value.error
                mutable.value = mutable.value.copy(draft = saved, checkpointing = false,
                    canReloadSavedDraft = false,
                    error = currentError.takeUnless { checkpointError != null && it === checkpointError })
            }
            checkpointError = null
            updateSummary(saved)
            true
        } catch (cancelled: CancellationException) {
            // Preserve the exact submitted revision if a mutation receipt was interrupted. A cancelled
            // fallback inspection is not a corrupt draft or a new user-visible checkpoint failure.
            failedCheckpoint = PendingCheckpoint(draft.id, revision, text,
                cancelled.suppressed.filterIsInstance<Exception>().firstOrNull { it !is CancellationException })
            if (mutable.value.draft?.id == draft.id && mutable.value.editorAdmission == admission)
                mutable.value = mutable.value.copy(checkpointing = false)
            if (accepted != null) pauseAcceptedCheckpoint()
            throw cancelled
        } catch (failure: Exception) {
            if (retry != null && failure is RecoveryRequired) {
                if (mutable.value.draft?.id == draft.id && mutable.value.editorAdmission == admission)
                    mutable.value = mutable.value.copy(checkpointing = false)
                return false
            }
            failedCheckpoint = PendingCheckpoint(draft.id, revision, text, failure)
            if (mutable.value.draft?.id == draft.id && mutable.value.editorAdmission == admission) {
                mutable.value = mutable.value.copy(checkpointing = false, canReloadSavedDraft = true)
                fail("Draft changes haven’t been saved on this device", failure)
                checkpointError = mutable.value.error
            }
            if (accepted != null && failure !is RecoveryRequired) {
                pauseAcceptedCheckpoint() // Revoke synchronously even if the UI job can no longer start.
                if (!checkpointClosed) checkpoint = viewModelScope.launch { refreshDrafts() }
            }
            false
        } catch (_: OutOfMemoryError) {
            failedCheckpoint = PendingCheckpoint(draft.id, revision, text)
            mutable.value = mutable.value.copy(checkpointing = false, canReloadSavedDraft = true)
            memoryFailure()
            checkpointError = mutable.value.error
            if (accepted != null) pauseAcceptedCheckpoint()
            false
        }
    }

    suspend fun flushForLeave(): Boolean {
        checkpoint?.cancel(); checkpoint = null
        val before = mutable.value
        val needsDrain = before.dirty || before.checkpointing || checkpointOwner != null || acceptedCheckpoint != null
        if (!needsDrain) return true
        val epoch = authorityEpoch
        do {
            // Even currently clean Undo text can become dirty when an older writer settles.
            val persisted = checkpointMutex.withLock {
                // A failed writer/recovery cannot lend fresh authority to this pending navigation.
                if (epoch != authorityEpoch || checkpointStopped || !mutable.value.writesReady) false
                else persistCheckpoint()
            }
            if (!persisted) {
                reportInputFailure("Your current text is still here. Review draft recovery before leaving.")
                return false
            }
        } while (mutable.value.dirty)
        return true
    }

    /** Ordinary Back identity. Check destination across IME settlement, then also
     * text/version across the asynchronous save and queued UI result. Capturing this
     * does not authorize leaving, saving, or consuming any external request. */
    internal class BackIdentity internal constructor(
        private val owner: MarkdownEditModel, private val field: Any?,
        private val draft: String?, private val admission: Long,
        private val navigation: Long, private val authority: Long,
        private val version: Long, private val text: String,
    ) {
        internal fun sameDestination(other: BackIdentity): Boolean = owner === other.owner &&
            field === other.field && draft == other.draft && admission == other.admission &&
            navigation == other.navigation && authority == other.authority
        internal fun sameContent(other: BackIdentity): Boolean = sameDestination(other) &&
            version == other.version && text === other.text
    }
    internal fun backIdentity(): BackIdentity = mutable.value.let {
        BackIdentity(this, historyField, it.draft?.id, it.editorAdmission, navigation,
            authorityEpoch, editVersion, it.text)
    }
    internal fun backDestinationCurrent(proof: BackIdentity): Boolean = proof.sameDestination(backIdentity())
    internal fun backContentCurrent(proof: BackIdentity): Boolean = proof.sameContent(backIdentity())

    /** Identity of the actual mounted editor, not a URI, a drawn frame or a save request. */
    internal class ManagedLeaveIdentity internal constructor(
        internal val owner: MarkdownEditModel, internal val field: Any,
        internal val draft: String, internal val admission: Long, internal val navigation: Long,
        internal val authority: Long, internal val version: Long, internal val text: String,
    ) {
        internal fun sameDestination(other: ManagedLeaveIdentity): Boolean = owner === other.owner &&
            field === other.field && draft == other.draft && admission == other.admission &&
            navigation == other.navigation && authority == other.authority
    }

    internal fun managedLeaveIdentity(field: Any): ManagedLeaveIdentity? {
        val s = mutable.value
        val draft = s.draft ?: return null
        if (externalResultOnly || checkpointClosed || checkpointStopped || !s.hydrated ||
            !s.writesReady || s.readOnly || s.loading || s.recoveryChecking || s.recoveryListing ||
            navigationWork != null || historyField !== field || historyReplay != null ||
            s.preparingCopy || s.pendingCopy != null || s.writingCopy || s.retiringReturnedPicker ||
            s.returnedPicker != null || copyRecoveryOutstanding() || output != null ||
            pickerRetirement != null || draft.attempt?.let {
                it.state == MarkdownCopyState.AWAITING_PICKER || it.state == MarkdownCopyState.WRITING ||
                    it.state == MarkdownCopyState.UNKNOWN && !it.uncertaintyAcknowledged
            } == true) return null
        return ManagedLeaveIdentity(this, field, draft.id, s.editorAdmission, navigation,
            authorityEpoch, editVersion, s.text)
    }

    internal fun managedLeaveCurrent(proof: ManagedLeaveIdentity): Boolean {
        val now = managedLeaveIdentity(proof.field) ?: return false
        return proof.sameDestination(now) && proof.version == now.version && proof.text === now.text
    }

    internal fun managedCheckpointDrained(proof: ManagedLeaveIdentity): Boolean =
        managedLeaveCurrent(proof) && !mutable.value.dirty && !mutable.value.checkpointing &&
            checkpointOwner == null && acceptedCheckpoint == null && failedCheckpoint == null &&
            historyAnchor == null && historyReplay == null

    internal suspend fun settleManagedLeave(proof: ManagedLeaveIdentity, current: () -> Boolean): Boolean {
        if (!current() || !managedLeaveCurrent(proof) || !current()) return false
        // The accepted writer owns its separate finite SupervisorJob. Cancellation of this
        // UI waiter never cancels that writer or treats an uncertain publication as empty.
        requestCheckpoint()
        checkpointOwner?.join()
        currentCoroutineContext().ensureActive()
        if (!current() || !managedLeaveCurrent(proof) || !current() || !flushForLeave()) return false
        currentCoroutineContext().ensureActive()
        return current() && managedCheckpointDrained(proof) && current()
    }

    /** Call on Main after input retirement and a successful flushForLeave(). */
    fun resultSnapshot(expectedDraftId: String, expectedAdmission: Long): MarkdownEditResultSnapshot? {
        val current = mutable.value
        val draft = current.draft ?: return null
        if (!resultReady(current) || draft.id != expectedDraftId || current.editorAdmission != expectedAdmission)
            return null
        return MarkdownEditResultSnapshot(this, editVersion, authorityEpoch, draft.id,
            current.editorAdmission, draft.revision, draft.source, draft.codec, current.text)
    }

    /** Recheck on Main immediately before publication, and again before delivering its result. */
    fun ownsResultSnapshot(snapshot: MarkdownEditResultSnapshot): Boolean {
        val current = mutable.value
        val draft = current.draft ?: return false
        return snapshot.owner === this && resultReady(current) && snapshot.editVersion == editVersion &&
            snapshot.authority == authorityEpoch && snapshot.draftId == draft.id &&
            snapshot.editorAdmission == current.editorAdmission && snapshot.revision == draft.revision &&
            snapshot.source == draft.source && snapshot.codec == draft.codec && snapshot.text === current.text
    }

    private fun resultReady(current: MarkdownEditState): Boolean = externalResultOnly && !checkpointClosed &&
        !checkpointStopped && current.writesReady && !current.loading && !current.recoveryChecking &&
        !current.readOnly && !current.recoveryListing && !current.dirty && !current.checkpointing &&
        current.draft != null && current.draft.attempt == null && current.draft.lastCopiedRevision == null &&
        current.draft.lastUncertainCopy == null && acceptedCheckpoint == null && failedCheckpoint == null &&
        historyField == null && historyAnchor == null && historyReplay == null && current.pendingCopy == null &&
        !current.preparingCopy && !current.writingCopy && !copyRecoveryOutstanding() && output == null

    fun reportResultFailure(failure: Exception) {
        if (externalResultOnly) fail(getApplication<Application>().getString(R.string.markdown_edit_result_return_failed_heading), failure)
    }

    /** The request owner calls this after clearing this isolated model, before releasing its lease. */
    suspend fun awaitExternalResultWorkers() {
        check(externalResultOnly && checkpointClosed)
        requireNotNull(externalResultScopeJob).join()
        checkpointOwner?.join()
        checkpointMutex.withLock { }
        storeMutex.withLock { }
    }

    fun prepareReloadSavedDraft(): MarkdownReloadRequest? {
        val current = mutable.value
        val draft = current.draft ?: return null
        if (!current.writesReady || current.readOnly || !current.canReloadSavedDraft) return null
        return MarkdownReloadRequest(draft.id, current.editorAdmission, editVersion, navigation)
            .also { reloadRequest = it }
    }

    fun cancelReloadSavedDraft(request: MarkdownReloadRequest) {
        if (reloadRequest === request) reloadRequest = null
    }

    private fun ownsReload(request: MarkdownReloadRequest): Boolean {
        val current = mutable.value
        return current.writesReady && !current.readOnly && current.draft?.id == request.draftId && current.editorAdmission == request.admission &&
            editVersion == request.editVersion && navigation == request.navigation && current.canReloadSavedDraft
    }

    /** Confirmation discards only the captured local edit. Loading never writes to the saved draft. */
    suspend fun reloadSavedDraft(request: MarkdownReloadRequest): Boolean {
        if (reloadRequest !== request || !ownsReload(request)) {
            reportInputFailure("The local edit changed after confirmation opened. Nothing was discarded.")
            return false
        }
        reloadRequest = null
        checkpoint?.cancel(); checkpoint = null
        return checkpointMutex.withLock {
            if (!ownsReload(request)) {
                reportInputFailure("The local edit changed after confirmation opened. Nothing was discarded.")
                return@withLock false
            }
            try {
                val saved = writableStored { store.load(request.draftId) }
                currentCoroutineContext().ensureActive()
                if (!ownsReload(request)) {
                    reportInputFailure("The local edit changed while the saved draft loaded. Nothing was discarded.")
                    return@withLock false
                }
                failedCheckpoint = null; checkpointError = null
                adopt(saved)
                updateSummary(saved)
                mutable.value = mutable.value.copy(notice = "Reloaded the saved draft. The confirmed local changes were discarded.")
                true
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                fail("Couldn’t reload the saved draft; your local text is preserved", failure)
                false
            } catch (_: OutOfMemoryError) { memoryFailure(); false }
        }
    }

    private fun textViewportIdentity(): MarkdownTextViewportIdentity? {
        val current = mutable.value
        if (!current.showingDocument) return null
        current.recoveryDraft?.pin?.let {
            return MarkdownTextViewportIdentity.Inspected(it.id, it.revision, it.recordSha256)
        }
        return current.draft?.let { MarkdownTextViewportIdentity.Live(it.id, current.editorAdmission, editVersion) }
    }

    private fun textViewportKind(): MarkdownTextViewportKind? = when {
        !mutable.value.showingDocument -> null
        mutable.value.previewVisible -> MarkdownTextViewportKind.PREVIEW
        mutable.value.readOnly -> MarkdownTextViewportKind.SOURCE
        else -> null
    }

    private fun textViewportReady(): Boolean {
        val current = mutable.value
        return !current.loading && (!current.previewVisible || !current.previewLoading && current.preview != null)
    }

    /** Lookup never publishes a position or changes draft/copy authority. Slots retain no source text. */
    fun textViewportPosition(kind: MarkdownTextViewportKind): TextPosition {
        val saved = if (kind == MarkdownTextViewportKind.SOURCE) sourceViewport else previewViewport
        return saved?.takeIf { it.identity == textViewportIdentity() }?.position ?: TextPosition()
    }

    fun bindTextViewport(requestKey: Long, kind: MarkdownTextViewportKind): MarkdownTextViewportBinding? {
        if (requestKey != mutable.value.previewKey || kind != textViewportKind() || !textViewportReady()) return null
        val identity = textViewportIdentity() ?: return null
        return MarkdownTextViewportBinding(requestKey, kind, identity).also { textViewportBinding = it }
    }

    fun ownsTextViewport(binding: MarkdownTextViewportBinding): Boolean = textViewportBinding === binding &&
        binding.requestKey == mutable.value.previewKey && binding.kind == textViewportKind() &&
        binding.identity == textViewportIdentity() && textViewportReady()

    fun rememberTextViewport(binding: MarkdownTextViewportBinding, position: TextPosition) {
        if (!ownsTextViewport(binding)) return
        val saved = SavedTextViewport(binding.identity, position.normalized())
        if (binding.kind == MarkdownTextViewportKind.SOURCE) sourceViewport = saved else previewViewport = saved
    }

    fun releaseTextViewport(binding: MarkdownTextViewportBinding) {
        if (textViewportBinding === binding) textViewportBinding = null
    }

    fun showPreview(show: Boolean) {
        editHistory.boundary()
        previewWork?.cancel()
        val current = mutable.value
        if (!current.showingDocument) return
        val displayedDraft = current.recoveryDraft
        val draftId = current.draft?.id
        val request = navigation
        if (!show) {
            mutable.value = mutable.value.copy(previewVisible = false, previewLoading = false, preview = null,
                previewKey = mutable.value.previewKey + 1)
            return
        }
        val text = mutable.value.displayedText
        val revision = editVersion
        val key = mutable.value.previewKey + 1
        mutable.value = mutable.value.copy(previewVisible = true, previewLoading = true,
            preview = null, previewKey = key, error = null)
        previewWork = viewModelScope.launch {
            try {
                val rendered = withContext(Dispatchers.Default) {
                    val worker = currentCoroutineContext()
                    MarkdownDocument.parse(text, truncated = false) { !worker.isActive }
                }
                if (mutable.value.draft?.id == draftId && mutable.value.recoveryDraft === displayedDraft &&
                    request == navigation && (displayedDraft != null || editVersion == revision) && mutable.value.previewKey == key)
                    mutable.value = mutable.value.copy(preview = rendered, previewLoading = false,
                        notice = rendered.warnings.takeIf { it.isNotEmpty() }?.joinToString("\n"))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (mutable.value.previewKey == key) {
                    mutable.value = mutable.value.copy(previewLoading = false)
                    fail("Preview unavailable; your source is preserved", failure)
                }
            } catch (_: OutOfMemoryError) {
                if (mutable.value.previewKey == key) {
                    mutable.value = mutable.value.copy(previewLoading = false); memoryFailure()
                }
            }
        }
    }

    suspend fun prepareSaveCopy(draftId: String): MarkdownSaveCopyLaunch? {
        if (externalResultOnly) return null
        if (!requireWritable()) return null
        val epoch = authorityEpoch
        if (mutable.value.preparingCopy || mutable.value.writingCopy || mutable.value.pendingCopy != null || copyRecoveryOutstanding()) {
            if (copyRecoveryOutstanding()) reportInputFailure("Resolve the previous copy receipt or returned picker result before saving another copy.")
            return null
        }
        mutable.value = mutable.value.copy(preparingCopy = true, error = null, notice = null)
        return try {
            if (!flushForLeave()) return null
            val draft = mutable.value.draft?.takeIf { it.id == draftId } ?: return null
            val attempt = writableStored(epoch) {
                if (copyRecoveryOutstanding()) null else store.beginCopy(draft.id, draft.revision)
            } ?: run {
                reportInputFailure("Resolve the previous copy receipt or returned picker result before saving another copy.")
                return null
            }
            mutable.value = mutable.value.copy(pendingCopy = attempt)
            MarkdownSaveCopyLaunch(attempt.requestId, attempt.name)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { fail("Couldn’t prepare this copy; your draft is preserved", failure); null }
        finally { mutable.value = mutable.value.copy(preparingCopy = false) }
    }

    fun cancelPendingPicker(requestId: String, reason: String) {
        if (externalResultOnly) return
        if (!mutable.value.writesReady || mutable.value.returnedPicker?.requestId == requestId) return
        val epoch = authorityEpoch
        viewModelScope.launch {
            try {
                val pending = writableStored(epoch) { store.pendingCopy() }
                if (pending?.requestId != requestId || pending.state != MarkdownCopyState.AWAITING_PICKER) return@launch
                val draft = writableStored(epoch) {
                    if (mutable.value.returnedPicker?.requestId == requestId) return@writableStored null
                    val current = store.pendingCopy()
                    if (current?.requestId != requestId || current.state != MarkdownCopyState.AWAITING_PICKER) null
                    else store.cancelPicker(requestId)
                } ?: return@launch
                applySavedMetadata(draft)
                mutable.value = mutable.value.copy(pendingCopy = null, notice = reason)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { fail("Couldn’t settle the file picker", failure) }
        }
    }

    fun acceptSaveCopy(requestId: String, destination: Uri?) {
        if (externalResultOnly) return
        if (output != null) return
        val known = mutable.value.pendingCopy ?: return
        if (known.requestId != requestId || known.state != MarkdownCopyState.AWAITING_PICKER) return
        val held = mutable.value.returnedPicker
        if (held != null && held.requestId != requestId) return
        mutable.value = mutable.value.copy(returnedPicker = held ?: MarkdownReturnedPicker(requestId, destination))
        if (!mutable.value.writesReady) {
            reportInputFailure("The file picker returned while draft recovery is paused. Its result is retained here; no copy write was started.")
            return
        }
        if (copyReceiptOutstanding()) {
            reportInputFailure("Recover the previous copy receipt before continuing. The returned picker result is retained; no file was opened.")
            return
        }
        val result = requireNotNull(mutable.value.returnedPicker)
        val epoch = authorityEpoch
        output = viewModelScope.launch {
            var attempt: MarkdownCopyAttempt? = null
            var terminal = MarkdownCopyState.UNKNOWN
            var message: String? = null
            val signal = CancellationSignal()
            try {
                val admitted = writableStored(epoch) {
                    if (copyReceiptOutstanding()) return@writableStored null
                    val pending = store.pendingCopy()
                    if (pending?.requestId != requestId || pending.state != MarkdownCopyState.AWAITING_PICKER)
                        return@writableStored null
                    val source = result.destination?.let { store.load(pending.draftId).source }
                    if (!mutable.value.writesReady || epoch != authorityEpoch) throw RecoveryRequired()
                    attempt = pending
                    if (result.destination == null) pending to null
                    else {
                        val original = requireNotNull(source)
                        if (result.destination.toString() == original.sourceUri || result.destination.toString() == original.importUri)
                            throw IOException("Choose a new file. The original document cannot be overwritten from this editor.")
                        try { store.markWriting(pending.requestId, result.destination.toString()) to original }
                        catch (failure: Exception) {
                            // An ordinary cancellation may already have retired this exact request.
                            // Never replace its recorded terminal outcome with a new FAILED receipt.
                            try {
                                val observed = store.load(pending.draftId).attempt
                                if (observed?.requestId == requestId && observed.state != MarkdownCopyState.AWAITING_PICKER &&
                                    observed.state != MarkdownCopyState.WRITING) attempt = null
                            } catch (observation: Exception) { failure.addSuppressed(observation) }
                            throw failure
                        }
                    }
                }
                if (admitted == null) {
                    mutable.value = mutable.value.copy(error = if (copyReceiptOutstanding())
                        "Recover the previous copy receipt before continuing. The returned picker result is retained; no file was opened."
                        else "The returned picker no longer matches a pending copy. Its result is retained for review; no file was opened.")
                    return@launch
                }
                attempt = admitted.first
                if (result.destination == null) {
                    terminal = MarkdownCopyState.CANCELLED
                    message = "Save copy cancelled. Your draft is preserved."
                    return@launch
                }
                val source = requireNotNull(admitted.second)
                outputRequest = admitted.first.requestId; outputSignal = signal; userCancelledOutput = null
                mutable.value = mutable.value.copy(pendingCopy = attempt, returnedPicker = null, writingCopy = true, error = null, notice = null)
                writeNewCopy(requireNotNull(attempt), source, requireNotNull(result.destination), signal)
                terminal = MarkdownCopyState.COMPLETED
                message = "Copy saved. The original document is unchanged."
            } catch (cancelled: CancellationException) {
                terminal = if (userCancelledOutput == requestId) MarkdownCopyState.CANCELLED else MarkdownCopyState.UNKNOWN
                message = if (terminal == MarkdownCopyState.CANCELLED)
                    "Save copy cancelled; the new file may be incomplete. Your draft is preserved."
                else "Save copy was interrupted. Its outcome is unknown; review the new file. Your draft is preserved."
            } catch (failure: Exception) {
                terminal = if (failure is android.os.OperationCanceledException) {
                    if (userCancelledOutput == requestId) MarkdownCopyState.CANCELLED else MarkdownCopyState.UNKNOWN
                } else MarkdownCopyState.FAILED
                // A concurrent cancel must never replace an independent provider/I/O failure.
                message = "Couldn’t save this copy; the new file may be incomplete. Your draft is preserved.\n${failure.stackTraceToString()}"
                if (attempt == null) mutable.value = mutable.value.copy(error = message)
            } catch (_: OutOfMemoryError) {
                terminal = MarkdownCopyState.FAILED
                message = "Not enough memory to save this copy. Your draft is preserved; the new file may be incomplete."
                if (attempt == null) mutable.value = mutable.value.copy(error = message)
            } finally {
                signal.cancel()
                attempt?.let { owned ->
                    mutable.value = mutable.value.copy(returnedPicker = null)
                    try {
                        val saved = stored { store.finishCopy(owned.requestId, terminal, message) }
                        applySavedMetadata(saved)
                        val recorded = unrecordedCopy
                        if (recorded?.requestId == owned.requestId && unrecordedCopy === recorded) unrecordedCopy = null
                        mutable.value = mutable.value.copy(pendingCopy = saved.attempt?.takeIf {
                            it.state == MarkdownCopyState.UNKNOWN && !it.uncertaintyAcknowledged
                        }, notice = message,
                            copyReceiptPending = unrecordedCopy != null,
                            error = message.takeIf { terminal == MarkdownCopyState.FAILED || terminal == MarkdownCopyState.UNKNOWN })
                    } catch (failure: Exception) {
                        unrecordedCopy = CopyReceipt(owned.requestId, terminal, message)
                        mutable.value = mutable.value.copy(copyReceiptPending = true)
                        fail("Copy outcome couldn’t be recorded; keep your draft and review the new file before retrying", failure)
                    }
                }
                outputSignal = null; outputRequest = null; userCancelledOutput = null; output = null
                mutable.value = mutable.value.copy(writingCopy = false)
            }
        }
        lastOutputJob = output
    }

    fun reportPickerUncertain(requestId: String, reason: String) {
        if (externalResultOnly) return
        if (mutable.value.pendingCopy?.requestId != requestId) return
        val message = "$reason\nThe file picker outcome is uncertain. Your draft is preserved; no automatic retry was started."
        mutable.value = mutable.value.copy(error = message)
        if (!mutable.value.writesReady) return
        val epoch = authorityEpoch
        viewModelScope.launch {
            try {
                val saved = writableStored(epoch) { store.markPickerUncertain(requestId, message) }
                applySavedMetadata(saved)
                if (mutable.value.pendingCopy?.requestId == requestId)
                    mutable.value = mutable.value.copy(pendingCopy = saved.attempt)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { fail("Couldn’t record the uncertain file picker outcome", failure) }
        }
    }

    fun acknowledgeUncertain(requestId: String) {
        if (externalResultOnly) return
        if (!mutable.value.writesReady) return
        val epoch = authorityEpoch
        viewModelScope.launch {
            try {
                val saved = writableStored(epoch) { store.acknowledgeUncertain(requestId) }
                applySavedMetadata(saved)
                mutable.value = mutable.value.copy(error = null,
                    pendingCopy = mutable.value.pendingCopy.takeUnless { it?.requestId == requestId },
                    notice = "Previous copy marked reviewed. Your draft is preserved; saving another copy is a separate action.")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { fail("Couldn’t record your review of the previous copy", failure) }
        }
    }

    private data class CopyDestination(val id: String, val name: String, val mime: String, val flags: Long)

    fun retryCopyReceipt() {
        if (externalResultOnly) return
        if (!mutable.value.writesReady) return
        val epoch = authorityEpoch
        val receipt = unrecordedCopy ?: return
        if (recordingReceipt) return
        recordingReceipt = true
        viewModelScope.launch {
            try {
                val saved = writableStored(epoch) { store.finishCopy(receipt.requestId, receipt.result, receipt.message) }
                if (unrecordedCopy === receipt) {
                    unrecordedCopy = null
                    applySavedMetadata(saved)
                    mutable.value = mutable.value.copy(copyReceiptPending = false,
                        pendingCopy = saved.attempt?.takeIf {
                            it.state == MarkdownCopyState.UNKNOWN && !it.uncertaintyAcknowledged
                        },
                        error = receipt.message.takeIf { receipt.result == MarkdownCopyState.FAILED || receipt.result == MarkdownCopyState.UNKNOWN },
                        notice = receipt.message)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { fail("Copy outcome still couldn’t be recorded; your draft is preserved", failure) }
            finally { recordingReceipt = false }
        }
    }

    /** The exact CREATE_DOCUMENT result supplies provenance; these checks admit only a still-empty document. */
    private suspend fun writeNewCopy(attempt: MarkdownCopyAttempt, source: MarkdownSourceIdentity,
        destination: Uri, signal: CancellationSignal) = withContext(Dispatchers.IO) {
        val context = getApplication<Application>()
        val resolver = context.contentResolver
        if (destination.scheme != "content" || !DocumentsContract.isDocumentUri(context, destination))
            throw IOException("This destination cannot be used for Save copy. Choose a folder on your device and save a new copy. Your draft is preserved; no file was written.")
        val id = DocumentsContract.getDocumentId(destination)
        listOfNotNull(source.sourceUri, source.importUri).forEach { original ->
            val uri = Uri.parse(original)
            if (uri == destination || uri.authority == destination.authority &&
                DocumentsContract.isDocumentUri(context, uri) && DocumentsContract.getDocumentId(uri) == id)
                throw IOException("The selected destination identifies the original document. No file was written.")
        }
        fun observe(): CopyDestination {
            signal.throwIfCanceled()
            val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_FLAGS)
            return resolver.query(destination, columns, null, null, null, signal)?.use { cursor ->
                if (!cursor.moveToFirst() || cursor.isNull(0) || cursor.isNull(1) || cursor.isNull(2) ||
                    cursor.isNull(3) || cursor.isNull(4))
                    throw IOException("This destination could not confirm a new empty file. Choose a folder on your device and save a new copy. Your draft is preserved; no file was written.")
                val observed = CopyDestination(cursor.getString(0), cursor.getString(1), cursor.getString(2), cursor.getLong(4))
                if (observed.id != id || observed.name.isBlank() || observed.mime == DocumentsContract.Document.MIME_TYPE_DIR ||
                    observed.flags and DocumentsContract.Document.FLAG_SUPPORTS_WRITE.toLong() == 0L ||
                    cursor.getLong(3) != 0L || cursor.moveToNext())
                    throw IOException("Choose a new empty file in a folder on your device. Your draft is preserved; no file was written.")
                observed
            } ?: throw IOException("This destination could not verify the new file. Choose a folder on your device and save a new copy. Your draft is preserved; no file was written.")
        }
        val expected = observe()
        // rw never requests truncation. Unknown/nonregular handles and changed objects remain untouched.
        resolver.openFileDescriptor(destination, "rw", signal)?.use { descriptor ->
            val opened = Os.fstat(descriptor.fileDescriptor)
            if (!OsConstants.S_ISREG(opened.st_mode) || opened.st_size != 0L)
                throw IOException("This destination cannot safely create this copy. Choose a folder on your device and save a new copy. Your draft is preserved; no file was written.")
            if (observe() != expected) throw IOException("The new file changed before saving. No file was written.")
            val ready = Os.fstat(descriptor.fileDescriptor)
            if (ready.st_dev != opened.st_dev || ready.st_ino != opened.st_ino || ready.st_size != 0L ||
                !OsConstants.S_ISREG(ready.st_mode))
                throw IOException("The new file changed before saving. No file was written.")
            Os.lseek(descriptor.fileDescriptor, 0, OsConstants.SEEK_SET)
            signal.throwIfCanceled()
            val stream = DescriptorOutput(descriptor, signal)
            stream.write(attempt.bytes)
            stream.flush()
            signal.throwIfCanceled()
            descriptor.checkError()
        } ?: throw IOException("Could not open the new file. No file was written.")
    }

    fun cancelCopy(requestId: String) {
        if (externalResultOnly) return
        if (outputRequest != requestId) return
        userCancelledOutput = requestId
        outputSignal?.cancel(); output?.cancel()
    }

    private suspend fun refreshDrafts() {
        val epoch = ++recoveryEpoch
        val admission = ++authorityEpoch
        resetEditorHistory()
        try {
            refreshDraftsAttempt(epoch, admission)
        } catch (_: OutOfMemoryError) {
            // A noncancellable store receipt can return after its caller has been cancelled.
            try { currentCoroutineContext().ensureActive() }
            catch (cancelled: CancellationException) {
                if (epoch == recoveryEpoch && admission == authorityEpoch)
                    mutable.value = mutable.value.copy(recoveryChecking = false)
                throw cancelled
            }
            if (epoch == recoveryEpoch && admission == authorityEpoch)
                mutable.value = mutable.value.copy(hydrated = true, draftsUnavailable = true,
                    writesReady = false, recoveryChecking = false,
                    recoveryError = "Not enough memory to load saved drafts. Your current text is preserved. Retry recovery when memory is available.")
        }
    }

    private suspend fun refreshDraftsAttempt(epoch: Long, admission: Long) {
        // Pending checkpoints recheck this epoch; do not cancel the caller if it owns a failed checkpoint.
        mutable.value = mutable.value.copy(writesReady = false, recoveryChecking = true,
            draftChoiceRequired = false, draftChoices = emptyList(), notice = mutable.value.notice.takeUnless { mutable.value.draftChoiceRequired })
        try {
            val (drafts, pending) = stored {
                val drafts = store.list()
                if (externalResultOnly) {
                    check(drafts.none { it.attempt != null || it.lastCopiedRevision != null || it.lastUncertainCopy != null }) {
                        "This external editing session contains an unexpected copy record."
                    }
                    drafts to null
                } else drafts to store.pendingCopy()
            }
            if (epoch != recoveryEpoch || admission != authorityEpoch) return
            mutable.value = mutable.value.copy(drafts = drafts.map(::summary), pendingCopy = pending,
                hydrated = true, draftsUnavailable = false, writesReady = true, recoveryChecking = false,
                recoveryError = null)
        } catch (cancelled: CancellationException) {
            if (epoch == recoveryEpoch && admission == authorityEpoch)
                mutable.value = mutable.value.copy(recoveryChecking = false)
            throw cancelled
        }
        catch (failure: Exception) {
            if (epoch != recoveryEpoch || admission != authorityEpoch) return
            mutable.value = mutable.value.copy(hydrated = true, draftsUnavailable = true,
                writesReady = false, recoveryChecking = true,
                recoveryError = "Some saved drafts could not be recovered. Editing and Save copy are paused.\n${failure.stackTraceToString()}")
            try {
                val inspection = inspected { checkCancelled -> store.inspectCommitted(checkCancelled) }
                if (epoch != recoveryEpoch || admission != authorityEpoch) return
                mutable.value = mutable.value.copy(recoveryInspection = inspection,
                    recoveryListing = mutable.value.recoveryListing || !mutable.value.showingDocument,
                    recoveryChecking = false)
            } catch (cancelled: CancellationException) {
                if (epoch == recoveryEpoch && admission == authorityEpoch)
                    mutable.value = mutable.value.copy(recoveryChecking = false)
                throw cancelled
            }
            catch (inspectionFailure: Exception) {
                if (epoch == recoveryEpoch && admission == authorityEpoch)
                    mutable.value = mutable.value.copy(recoveryInspection = null, recoveryChecking = false,
                        recoveryError = "Saved drafts could not be inspected. Your current text is preserved.\n${failure.stackTraceToString()}\nInspection: ${inspectionFailure.stackTraceToString()}")
            }
        }
    }
    private fun summary(draft: MarkdownDraft) = MarkdownDraftSummary(draft.id, draft.source.name,
        draft.revision, draft.lastCopiedRevision,
        draft.attempt?.takeIf { it.state == MarkdownCopyState.UNKNOWN || it.state == MarkdownCopyState.FAILED }?.message)
    private fun summary(draft: MarkdownStoredDraftSummary) = MarkdownDraftSummary(draft.id, draft.source.name,
        draft.revision, draft.lastCopiedRevision,
        draft.attempt?.takeIf { it.state == MarkdownCopyState.UNKNOWN || it.state == MarkdownCopyState.FAILED }?.message,
        draft.updatedAtMillis)
    private fun updateSummary(draft: MarkdownDraft) {
        val old = mutable.value.drafts
        val entry = summary(draft)
        mutable.value = mutable.value.copy(drafts = if (old.any { it.id == draft.id })
            old.map { if (it.id == draft.id) entry else it } else listOf(entry) + old,
            draftChoices = mutable.value.draftChoices.map { if (it.id == draft.id) entry else it })
    }
    private fun applySavedMetadata(draft: MarkdownDraft) {
        val current = mutable.value.draft
        // A copy receipt cannot authorize rebasing unsaved text onto another writer's checkpoint.
        if (current?.id == draft.id) mutable.value = mutable.value.copy(draft = current.copy(
            attempt = draft.attempt, lastCopiedRevision = draft.lastCopiedRevision,
            lastUncertainCopy = draft.lastUncertainCopy))
        updateSummary(draft)
    }
    private fun fail(context: String, failure: Exception) {
        mutable.value = mutable.value.copy(error = "$context.\n${failure.stackTraceToString()}",
            draftChoiceRequired = false, draftChoices = emptyList(), notice = mutable.value.notice.takeUnless { mutable.value.draftChoiceRequired })
    }
    private fun memoryFailure() {
        mutable.value = mutable.value.copy(error = "Not enough memory. Your last saved draft and the original document are preserved.",
            draftChoiceRequired = false, draftChoices = emptyList(), notice = mutable.value.notice.takeUnless { mutable.value.draftChoiceRequired })
    }
    override fun onCleared() {
        requestCheckpoint()
        checkpointClosed = true
        resetEditorHistory()
        historyField = null
        if (checkpointOwner == null && mutable.value.dirty) reportUnsavedCheckpoint()
        retireInspectedDraftRead()
        outputSignal?.cancel(); previewWork?.cancel()
        // Do not retire a writer from its cancellation request: descriptor/receipt cleanup must finish first.
        lastOutputJob?.invokeOnCompletion {
            unrecordedCopy?.requestId?.let { request ->
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { store.abandonWriter(request) }
            }
        }
        super.onCleared()
    }
}
