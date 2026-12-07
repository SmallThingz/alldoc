package app.smallthingz.alldoc.ui

import android.os.Looper
import java.io.Closeable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Observe the actual model, without navigation, write cancellation or leave authority.
 * All callers and the supplied scope belong to the original main-thread UI owner.
 */
internal class MarkdownDraftObservation(
    private val scope: CoroutineScope,
    private val model: MarkdownEditModel,
    private val current: () -> Boolean,
    private val publish: (Boolean) -> Boolean,
    private val retired: () -> Unit,
) : Closeable {
    private var closed = false
    private var job: Job? = null
    var failure: Throwable? = null
        private set
    val isOpen: Boolean get() = !closed && job?.isCompleted != true

    private fun owns(): Boolean = !closed && current() && !closed

    fun start() {
        check(Looper.myLooper() === Looper.getMainLooper())
        if (closed || job != null) return
        val next = scope.launch(start = CoroutineStart.LAZY) {
            try {
                model.state.filter { it.hydrated }.map { it.hasRecoverableDrafts }
                    .distinctUntilChanged().collect { available ->
                        if (!owns() || !publish(available) || !owns()) close()
                    }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (problem: Exception) { failure = problem }
            finally { close() }
        }
        job = next // own cancellation before the first synchronous state/caller callback
        next.start()
        if (!next.isActive) close()
    }

    override fun close() {
        check(Looper.myLooper() === Looper.getMainLooper())
        if (closed) return
        closed = true
        val old = job; job = null
        try { old?.cancel() } finally { retired() }
    }
}
