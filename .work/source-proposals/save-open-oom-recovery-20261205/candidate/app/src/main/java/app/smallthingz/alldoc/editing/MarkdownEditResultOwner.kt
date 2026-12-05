package app.smallthingz.alldoc.editing

import android.app.Application
import android.os.CancellationSignal
import android.os.Looper
import android.os.OperationCanceledException
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import app.smallthingz.alldoc.api.MarkdownEditWire as Wire
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppAppearanceStore
import app.smallthingz.alldoc.ui.MarkdownEditModel
import app.smallthingz.alldoc.ui.ReaderModel
import app.smallthingz.alldoc.ui.MarkdownEditResultSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Retains one request lease and editor across recreation; no Activity or View is retained. */
internal class MarkdownEditResultOwner internal constructor(
    application: Application,
    private val openSession: (MarkdownEditTransferRecords.Binding, CancellationSignal) -> MarkdownEditTransferIo.Session,
) : AndroidViewModel(application) {
    constructor(application: Application) : this(application, { binding, signal ->
        MarkdownEditTransferIo(File(application.filesDir, "markdown-edit-results")).open(binding) {
            MarkdownEditResultEntry.openInput(application, binding, signal)
        }
    })

    sealed interface Phase {
        data object Admission : Phase
        data object Opening : Phase
        data class Editing(val model: MarkdownEditModel, val requestId: String, val draftId: String) : Phase
        data object Publishing : Phase
        data class ResultReady(val result: Wire.Result, val snapshot: MarkdownEditResultSnapshot?) : Phase
        data class Failed(val failure: Exception) : Phase
        data object Closing : Phase
        data class Terminal(val result: Wire.Result?) : Phase
    }

    private val mutable = MutableStateFlow<Phase>(Phase.Admission)
    val state = mutable.asStateFlow()
    var appAppearance: AppAppearance = AppAppearance()
        private set
    val theme get() = appAppearance.theme
    private val lifetime = SupervisorJob()
    private val scope = CoroutineScope(lifetime + Dispatchers.Main.immediate)
    private val editorStore = ViewModelStore()
    private var editor: MarkdownEditModel? = null
    private var editorCleared = false
    private var session: MarkdownEditTransferIo.Session? = null
    private var binding: MarkdownEditTransferRecords.Binding? = null
    private var bindingBytes: ByteArray? = null
    private var attachment: Any? = null
    private var admittedAttachment: Any? = null
    private var backPendingAdmission = false
    private var operation: Deferred<Unit>? = null
    private var closing: Job? = null
    private val inputSignal = CancellationSignal()
    private var shutdown = false
    private var publicationAccepted = false
    private var publicationAttachment: Any? = null
    private var publishedResult: Wire.Result? = null
    private var lastFailure: Exception? = null
    private var ownInputCancellation = false
    private var delivered = false

    fun attach(): Any {
        main()
        check(!shutdown && !delivered)
        backPendingAdmission = false
        return Any().also { attachment = it; admittedAttachment = null }
    }

    fun detach(token: Any) {
        main()
        if (attachment === token) {
            attachment = null
            admittedAttachment = null
            backPendingAdmission = false
        }
    }

    fun isAdmitted(token: Any): Boolean = attachment === token && admittedAttachment === token && !shutdown

    /** Activity-owned admission supplies only immutable caller/request data, never a closure over Activity. */
    suspend fun admit(token: Any, incoming: MarkdownEditTransferRecords.Binding): Boolean {
        main()
        val encoded = withContext(Dispatchers.IO) { MarkdownEditTransferRecords.encodeBinding(incoming) }
        if (attachment !== token || shutdown || delivered) return false
        val existing = bindingBytes
        if (existing != null && !existing.contentEquals(encoded)) {
            backPendingAdmission = false
            throw IOException("The recreated editor belongs to a different request or caller.")
        }
        admittedAttachment = token
        if (existing == null) {
            binding = incoming
            bindingBytes = encoded
            mutable.value = Phase.Opening
            operation = scope.async {
                try {
                    val opened = withContext(NonCancellable + Dispatchers.IO) { openSession(incoming, inputSignal) }
                    session = opened
                    if (shutdown) return@async
                    appAppearance = ReaderModel.orderedStateRead { AppAppearanceStore(getApplication()).readAppearance() }
                    val published = withContext(NonCancellable + Dispatchers.IO) { opened.published() }
                    if (published != null) {
                        publishedResult = published
                        closeLease()
                        if (!shutdown && closing == null) mutable.value = Phase.ResultReady(published, null)
                    } else {
                        if (closing != null) return@async
                        if (shutdown) return@async
                        val model = ViewModelProvider(editorStore, object : ViewModelProvider.Factory {
                            @Suppress("UNCHECKED_CAST")
                            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                                require(modelClass == MarkdownEditModel::class.java)
                                return MarkdownEditModel(getApplication(), opened.draftStore) as T
                            }
                        })[MarkdownEditModel::class.java]
                        editor = model
                        mutable.value = Phase.Editing(model, incoming.request.identity.requestId, opened.draft.id)
                    }
                } catch (failure: Exception) {
                    val cancelledInput = session == null && closing != null && inputSignal.isCanceled &&
                        failure is OperationCanceledException
                    lastFailure = failure
                    closeAfterFailure(failure)
                    // The opener rejects retained return files before invoking cancellable input.
                    // An independent I/O or close failure must remain an error, even after Back.
                    ownInputCancellation = cancelledInput && failure.suppressed.isEmpty()
                    if (!shutdown && closing == null) mutable.value = Phase.Failed(failure)
                } catch (failure: OutOfMemoryError) {
                    // No caller awaits this retained opener; settle its state and session here.
                    val retainedFailure = IOException("Not enough memory to open the editor. Its retained files were preserved.", failure)
                    lastFailure = retainedFailure
                    closeAfterFailure(retainedFailure)
                    // Back may already be waiting for this worker; this is not input cancellation.
                    ownInputCancellation = false
                    if (!shutdown && closing == null) mutable.value = Phase.Failed(retainedFailure)
                }
            }
        }
        if (backPendingAdmission) {
            backPendingAdmission = false
            cancel(token)
        }
        return true
    }

    /** The owner job survives cancellation of the route awaiting it. */
    suspend fun publish(token: Any, snapshot: MarkdownEditResultSnapshot): Boolean {
        main()
        val editing = mutable.value as? Phase.Editing ?: return false
        val opened = session ?: return false
        if (!isAdmitted(token) || publicationAccepted || !editing.model.ownsResultSnapshot(snapshot)) return false
        publicationAccepted = true
        publicationAttachment = token
        mutable.value = Phase.Publishing
        val work = scope.async {
            try {
                if (!editing.model.ownsResultSnapshot(snapshot)) throw IOException("The saved editor changed before Return.")
                val result = withContext(NonCancellable + Dispatchers.IO) {
                    val bytes = snapshot.codec.encode(snapshot.text)
                    opened.publish(snapshot.draftId, snapshot.revision, snapshot.codec, bytes)
                }
                publishedResult = result
                // The durable result is preserved even if its original view went away during I/O.
                val stillOwned = editing.model.ownsResultSnapshot(snapshot)
                // A still-owned snapshot has retired input and no pending/accepted checkpoint.
                // If that invariant changed, stop the editor and drain it before releasing custody.
                if (!stillOwned) drainEditor()
                closeLease()
                if (!shutdown) mutable.value = Phase.ResultReady(result, snapshot.takeIf { stillOwned })
            } catch (failure: Exception) {
                lastFailure = failure
                closeAfterFailure(failure)
                if (!shutdown) mutable.value = Phase.Failed(failure)
            } catch (failure: OutOfMemoryError) {
                // The route can survive this error; retire the retained publication owner too.
                // Keep acceptance and all staged files so recovery cannot publish different edits.
                val retainedFailure = IOException("Not enough memory to return edits. Your saved draft is preserved.", failure)
                lastFailure = retainedFailure
                closeAfterFailure(retainedFailure)
                if (!shutdown) mutable.value = Phase.Failed(retainedFailure)
            }
        }
        operation = work
        work.await()
        val ready = mutable.value as? Phase.ResultReady ?: return false
        return isAdmitted(token) && ready.snapshot === snapshot && editing.model.ownsResultSnapshot(snapshot)
    }

    /** Used only by the original Return callback; a different attachment cannot deliver it. */
    fun takePublished(token: Any): Wire.Result? {
        main()
        val ready = mutable.value as? Phase.ResultReady ?: return null
        val snapshot = ready.snapshot ?: return null
        if (!isAdmitted(token) || publicationAttachment !== token || session != null ||
            !snapshot.owner.ownsResultSnapshot(snapshot)) return null
        return take(token, ready.result)
    }

    /** Explicit Return on the reconciliation surface; never called by Back or recreation. */
    fun takeReconciled(token: Any): Wire.Result? {
        main()
        val ready = mutable.value as? Phase.ResultReady ?: return null
        if (session != null) return null
        return take(token, ready.result)
    }

    private fun take(token: Any, result: Wire.Result): Wire.Result? {
        if (!isAdmitted(token) || delivered) return null
        delivered = true
        return result
    }

    /** Back during recreation waits for re-admission. False means there is no retained request yet. */
    fun handleBack(token: Any): Boolean {
        main()
        if (attachment !== token || shutdown || delivered) return true
        if (isAdmitted(token)) {
            cancel(token)
        } else {
            if (binding == null) return false
            backPendingAdmission = true
        }
        return true
    }

    /** Header Back already retired input and flushed. */
    fun cancel(token: Any) {
        main()
        if (!isAdmitted(token) || delivered || closing != null) return
        val before = mutable.value
        if (before is Phase.Publishing) return
        mutable.value = Phase.Closing
        closing = scope.launch {
            val signalFailure = signalCancellation()
            try {
                operation?.join()
                val model = editor
                if (before is Phase.Editing && model != null && !model.flushForLeave()) {
                    signalFailure?.let(model::reportResultFailure)
                    closing = null
                    mutable.value = before
                    return@launch
                }
                drainEditor()
                closeLease()
                if (signalFailure != null) throw signalFailure
                val request = binding?.request
                val result = when {
                    publishedResult is Wire.Error -> publishedResult
                    request == null -> null
                    publicationAccepted || publishedResult != null -> terminalResult(request,
                        Wire.ErrorCode.PUBLICATION_FAILED, "Edits remain retained; no edited result was returned.")
                    lastFailure != null && !ownInputCancellation || before is Phase.Failed -> terminalResult(request, Wire.ErrorCode.UNSUPPORTED_INPUT,
                        "The editing request could not be opened. Its retained files were preserved.")
                    else -> terminalResult(request)
                }
                mutable.value = Phase.Terminal(result)
            } catch (failure: Exception) {
                if (signalFailure != null && signalFailure !== failure) failure.addSuppressed(signalFailure)
                lastFailure = failure
                mutable.value = Phase.Failed(failure)
                closing = null
            }
        }
    }

    fun takeTerminal(token: Any): Wire.Result? {
        main()
        val terminal = mutable.value as? Phase.Terminal ?: return null
        if (!isAdmitted(token) || delivered) return null
        delivered = true
        return terminal.result
    }

    private suspend fun drainEditor() {
        val model = editor ?: return
        if (!editorCleared) { editorCleared = true; editorStore.clear() }
        model.awaitExternalResultWorkers()
    }

    private fun terminalResult(request: Wire.Request, code: Wire.ErrorCode? = null, message: String? = null): Wire.Result {
        val fields = linkedMapOf<String, Any>("version" to Wire.VERSION,
            "requestId" to request.identity.requestId, "sourceToken" to request.identity.sourceToken,
            "inputSha256" to request.identity.inputSha256, "outcome" to if (code == null) "Cancelled" else "Error")
        if (code != null) { fields["code"] = code.name; fields["message"] = requireNotNull(message) }
        return Wire.parseResult(request, fields, if (code == null) Wire.RESULT_CANCELED else Wire.RESULT_ERROR, null)
    }

    private suspend fun closeLease() {
        val opened = session ?: return
        withContext(NonCancellable + Dispatchers.IO) { opened.close() }
        session = null
    }

    private suspend fun closeAfterFailure(failure: Exception) {
        try {
            drainEditor()
            closeLease()
        } catch (closingFailure: Exception) { failure.addSuppressed(closingFailure) }
    }

    private suspend fun signalCancellation(): Exception? = try {
        withContext(Dispatchers.IO) { inputSignal.cancel() }
        null
    } catch (failure: Exception) {
        failure
    }

    override fun onCleared() {
        main()
        shutdown = true
        attachment = null
        admittedAttachment = null
        // Do not cancel accepted I/O or release its lease while a worker still owns it.
        scope.launch {
            val signalFailure = signalCancellation()
            try {
                closing?.join()
                operation?.join()
                drainEditor()
                closeLease()
                if (signalFailure != null) throw signalFailure
            } catch (failure: Exception) {
                if (signalFailure != null && signalFailure !== failure) failure.addSuppressed(signalFailure)
                android.util.Log.e("AllDoc", "Could not finish the retained edit session", failure)
            } finally { lifetime.cancel() }
        }
        super.onCleared()
    }

    private fun main() { check(Looper.myLooper() == Looper.getMainLooper()) }
}
