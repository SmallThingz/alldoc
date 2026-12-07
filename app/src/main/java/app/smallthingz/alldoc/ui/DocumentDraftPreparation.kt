package app.smallthingz.alldoc.ui

import android.os.Looper
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppAppearanceStore
import java.io.Closeable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Finite preparation for a genuine standalone-drafts action. No view, new model,
 * default palette or document-font owner is created here. Ready is not leave authority. */
internal class DocumentDraftPreparation(
    private val scope: CoroutineScope,
    private val model: MarkdownEditModel,
    private val store: AppAppearanceStore,
    private val current: () -> Boolean,
    private val publish: (Boolean) -> Boolean,
) : Closeable {
    private var job: Job? = null
    private var closed = false
    var appearance: AppAppearance? = null
        private set
    var failure: Exception? = null
        private set
    val isOpen: Boolean get() = !closed
    private fun owns(): Boolean {
        if (closed) return false
        val valid = try { current() } catch (problem: Exception) {
            val previous = failure
            if (previous == null) failure = problem else if (previous !== problem) previous.addSuppressed(problem)
            close()
            return false
        }
        return valid && !closed
    }
    fun start() {
        check(Looper.myLooper() === Looper.getMainLooper())
        if (closed || job != null) return
        val work = scope.launch(start = CoroutineStart.LAZY) {
            var signaled = false
            try {
                if (!owns()) return@launch
                val actual = withContext(Dispatchers.IO) { store.readAppearance() }
                model.state.first { it.hydrated && !it.loading && !it.recoveryChecking }
                if (!owns()) return@launch
                check(!model.hasDocumentFontInteraction) { "A reader still owns this editor's document fonts." }
                appearance = actual // publish real state before the original result-only wake
                signaled = true
                if (!publish(true) || !owns()) close()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (problem: Exception) {
                appearance = null
                failure = problem
                if (signaled || !owns()) close()
                else {
                    try { if (!publish(false) || !owns()) close() }
                    catch (delivery: Exception) { if (delivery !== problem) problem.addSuppressed(delivery); close() }
                }
            } finally {
                if (appearance == null && failure == null) close()
            }
        }
        job = work // cancellation is owned before any synchronous callback
        work.start()
    }
    override fun close() {
        check(Looper.myLooper() === Looper.getMainLooper())
        if (closed) return
        closed = true
        appearance = null
        job?.cancel() // this waiter only; never the model's accepted checkpoint/writer
    }
}
