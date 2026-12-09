package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.state.LibraryPage
import java.io.Closeable
import java.util.function.IntPredicate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** One request on the receiving window. Only its own completed page may signal the Shell. */
internal class LibraryPageRead(internal val owner: CoroutineScope, ready: IntPredicate, read: suspend () -> LibraryPage) : Closeable {
    private var closed = false
    private var page: LibraryPage? = null
    private val job: Job = owner.launch {
        val result = try {
            try { read() } catch (_: ConcurrentModificationException) {
                // Stock rejects a page spanning catalog generations. Restart this live query once.
                ensureActive()
                read()
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        ensureActive()
        if (!closed) {
            page = result
            if (!ready.test(result?.rows?.size ?: -1)) page = null
        }
    }

    fun generation(): Long = checkNotNull(page).generation

    fun documentId(index: Int): Long = checkNotNull(page).rows[index].id

    fun selected(generation: Long, index: Int, documentId: Long) =
        page?.takeIf { !closed && it.generation == generation }?.rows?.getOrNull(index)?.takeIf { it.id == documentId }

    fun label(index: Int): String {
        val row = checkNotNull(page).rows[index]
        val title = row.displayTitle
        val alias = if (row.title == title) "" else "Matched: ${row.title}"
        val subtitle = resolveHomeDocumentFormat(title, row.mimeType, row.hash).compactSubtitle(title, alias)
        return if (subtitle.isEmpty()) title else "$title · $subtitle"
    }

    fun accessibilityName(index: Int): String {
        val row = checkNotNull(page).rows[index]
        val format = resolveHomeDocumentFormat(row.displayTitle, row.mimeType, row.hash)
        return buildString {
            append(row.displayTitle).append(", ").append(format.spoken)
            // The compact button has one accessible name; keep the matched location audible.
            if (row.title != row.displayTitle) append(", Matched: ").append(row.title)
        }
    }

    override fun close() {
        closed = true
        page = null
        job.cancel()
    }
}
