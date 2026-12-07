package app.smallthingz.alldoc.ui

import android.content.ActivityNotFoundException
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.CancellationException
import java.io.Closeable

/** The same durable Save-copy protocol for stock and receiving-Activity editors.
 * AndroidX owns result keys/buffering; the original model owns every write and receipt.
 * Registration/restoration never launches a picker. Call save only from a genuine action.
 */
internal class MarkdownCopyPicker(private val registry: ActivityResultRegistry,
    private val model: MarkdownEditModel, private val resumed: () -> Boolean) : Closeable {
    private val launchers = LinkedHashMap<String, ActivityResultLauncher<String>>()
    private var closed = false

    fun observe(state: MarkdownEditState) {
        if (closed || !state.hydrated) return
        val requestId = state.pendingCopy?.requestId
        launchers.keys.filter { it != requestId }.forEach { launchers.remove(it)?.unregister() }
        requestId?.let(::picker)
    }

    private fun picker(requestId: String): ActivityResultLauncher<String> =
        launchers.getOrPut(requestId) {
            registry.register("alldoc-markdown-copy-$requestId",
                ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
                if (!closed) model.acceptSaveCopy(requestId, uri)
            }
        }

    suspend fun save(draftId: String, current: () -> Boolean = { true }) {
        if (closed || !current()) return
        val request = model.prepareSaveCopy(draftId) ?: return
        if (closed || !current() || !resumed()) {
            model.cancelPendingPicker(request.requestId,
                "The copy picker wasn't opened. Return to the draft to save a copy.")
            return
        }
        try {
            val launcher = picker(request.requestId)
            // Register can deliver a retained result synchronously. Do not launch again
            // if it consumed this request or caused the mounted caller to change.
            if (closed || !current() || !resumed() ||
                model.state.value.let { it.pendingCopy?.requestId != request.requestId ||
                    it.returnedPicker != null || it.writingCopy }) {
                model.cancelPendingPicker(request.requestId,
                    "The copy picker wasn't opened. Return to the draft to save a copy.")
                return
            }
            launcher.launch(request.name)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: ActivityNotFoundException) {
            model.cancelPendingPicker(request.requestId, "No file picker is available. Your draft is preserved.")
        } catch (_: SecurityException) {
            model.cancelPendingPicker(request.requestId, "The file picker could not be opened. Your draft is preserved.")
        } catch (_: Exception) {
            model.reportPickerUncertain(request.requestId,
                "The copy picker outcome is uncertain. Your draft is preserved.")
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        launchers.values.forEach { it.unregister() }
        launchers.clear()
    }
}
