package app.smallthingz.alldoc.ui

import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.paging.LoadState
import app.smallthingz.alldoc.state.LibraryFolderEntry
import app.smallthingz.alldoc.state.LibraryFolderPage
import app.smallthingz.alldoc.state.LibraryFolderPath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** A null folder marks a successfully committed empty refresh for this request. */
internal data class FolderChildEntry(val prefix: String, val folder: LibraryFolderEntry?)

internal class FolderChildLoadFailure(val prefix: String, cause: Throwable) : Exception(cause)

/** Retained differ rows/load states may still belong to an earlier visit to the same path. */
internal class FolderChildPresentation(val prefix: String, snapshot: List<FolderChildEntry>) {
    private val current = snapshot.filter { it.prefix == prefix }
    val folders = current.mapNotNull { it.folder }

    fun loadState(reported: LoadState?, pending: LoadState): LoadState = when {
        reported is LoadState.Error -> if ((reported.error as? FolderChildLoadFailure)?.prefix == prefix) reported else pending
        current.isEmpty() -> pending
        else -> reported ?: pending
    }
}

internal fun folderChildRetryKey(edge: String, state: LoadState): String? =
    ((state as? LoadState.Error)?.error as? FolderChildLoadFailure)?.let { "folder-children-$edge-error:${it.prefix}" }

internal fun folderChildRetryCurrent(key: String, refresh: LoadState, append: LoadState, prepend: LoadState): Boolean =
    key == folderChildRetryKey("refresh", refresh) || key == folderChildRetryKey("append", append) ||
        key == folderChildRetryKey("prepend", prepend)

/** Immediate child folders share a bounded pager, independent of document filters and sort. */
internal class LibraryFolderPaging(private val path: LibraryFolderPath, private val prefix: String,
    private val read: suspend (Int, Int, () -> Unit) -> LibraryFolderPage) : PagingSource<Int, FolderChildEntry>() {
    private fun accepts(page: LibraryFolderPage): Boolean = page.snapshot?.let { snapshot ->
        page.parentKnown && snapshot.rootUri == path.snapshot.rootUri && snapshot.generation == path.snapshot.generation &&
            page.rows.all { it.snapshotGeneration == snapshot.generation && it.key.rootUri == snapshot.rootUri &&
                it.key.parentUri == path.segments.last().uri }
    } ?: false

    private fun changed(): LoadResult<Int, FolderChildEntry> = failure(
        ConcurrentModificationException("The indexed folder changed. Refresh this location."))

    private fun failure(cause: Exception): LoadResult<Int, FolderChildEntry> = LoadResult.Error(FolderChildLoadFailure(prefix, cause))

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, FolderChildEntry> = withContext(Dispatchers.IO) {
        try {
            val context = currentCoroutineContext()
            val check = { context.ensureActive() }
            check()
            val boundary = (params.key ?: 0).coerceAtLeast(0)
            val requested = params.loadSize.coerceIn(1, 200)
            val prepend = params is LoadParams.Prepend
            var offset = if (prepend) (boundary - requested).coerceAtLeast(0) else boundary
            val limit = if (prepend) boundary - offset else requested
            if (limit == 0) return@withContext LoadResult.Page(emptyList(), null, 0, itemsBefore = 0)
            var page = read(offset, limit, check)
            check()
            if (!accepts(page)) return@withContext changed()
            if (params is LoadParams.Refresh && page.rows.isEmpty() && offset > 0) {
                offset = 0
                page = read(offset, limit, check)
                check()
                if (!accepts(page)) return@withContext changed()
            }
            val entries = page.rows.map { FolderChildEntry(prefix, it) }.ifEmpty {
                if (params is LoadParams.Refresh) listOf(FolderChildEntry(prefix, null)) else emptyList()
            }
            LoadResult.Page(entries, if (offset == 0) null else offset,
                if (page.hasMore) offset + page.rows.size else null, itemsBefore = offset)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: ConcurrentModificationException) { changed() }
        catch (caught: Exception) { failure(caught) }
    }

    override fun getRefreshKey(state: PagingState<Int, FolderChildEntry>): Int? {
        val item = state.anchorPosition?.let(state::closestItemToPosition)?.folder ?: return null
        for (page in state.pages) {
            val index = page.data.indexOfFirst { it.folder?.key == item.key }
            if (index >= 0) return (page.itemsBefore.coerceAtLeast(0) + index -
                state.config.initialLoadSize.coerceAtMost(200) / 2).coerceAtLeast(0)
        }
        return null
    }
}
