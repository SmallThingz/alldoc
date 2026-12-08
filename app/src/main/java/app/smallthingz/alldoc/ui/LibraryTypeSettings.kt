package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.state.LibraryCategory
import app.smallthingz.alldoc.state.LibraryTypeStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** One screen's delivery lifetime over the original process-wide catalog writer. */
internal class LibraryTypeSettings(
    private val scope: CoroutineScope,
    private val open: () -> LibraryTypeStore,
    private val apply: (Set<LibraryCategory>) -> Unit,
    private val error: (String, Exception) -> Unit,
) {
    private var revision = 0L
    // Accessed only on ReaderStateQueue, including the read before each write.
    private var persisted = emptySet<LibraryCategory>()

    fun load(ready: () -> Unit) {
        val ticket = revision
        scope.launch {
            try {
                val saved = ReaderStateQueue.read { open().use { it.hiddenTypes().also { value -> persisted = value } } }
                if (ticket == revision) apply(saved)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (ticket == revision) error("Library settings couldn’t be loaded.", failure)
            } finally { if (scope.isActive) ready() }
        }
    }

    fun store(value: Set<LibraryCategory>) {
        if (!scope.isActive) return
        val ticket = ++revision
        val requested = value.toSet()
        ReaderStateQueue.write("library-hidden-types") {
            try {
                open().use { store ->
                    persisted = store.hiddenTypes()
                    store.setHiddenTypes(requested)
                    persisted = requested
                }
            } catch (failure: Exception) {
                val restored = persisted
                scope.launch {
                    if (ticket != revision) return@launch
                    apply(restored)
                    if (ticket == revision) error("Library settings couldn’t be saved.", failure)
                }
            }
        }
    }
}
