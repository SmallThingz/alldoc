package app.smallthingz.alldoc.ui

import androidx.paging.LoadState
import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.paging.PagingData
import androidx.paging.map
import app.smallthingz.alldoc.state.LibraryCatalog
import app.smallthingz.alldoc.state.LibraryDocument
import app.smallthingz.alldoc.state.LibraryPage
import app.smallthingz.alldoc.state.LibraryQuery
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class LibraryPaging(read: suspend (Int, Int, () -> Unit) -> LibraryPage) :
    LibraryPageSource<LibraryDocument>(read, { rows, _ -> rows }) {
    constructor(read: (Int, Int) -> LibraryPage) : this({ offset, limit, _ -> read(offset, limit) })
    constructor(catalog: LibraryCatalog, query: LibraryQuery = LibraryQuery()) : this({ offset, limit, check ->
        catalog.readPage(offset, limit, query, check)
    })
}

internal class FolderDocumentPaging(private val prefix: String, query: LibraryQuery,
    read: suspend (Int, Int, () -> Unit) -> LibraryPage) : LibraryPageSource<LibraryEntry>(
    read, { rows, _ -> rows.map { LibraryEntry.Document(it, "${prefix}document:${it.id}") } },
    emptyRefreshItem = { LibraryEntry.EmptyResult(query, "${prefix}empty") },
) {
    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, LibraryEntry> = when (val result = super.load(params)) {
        is LoadResult.Error -> LoadResult.Error(FolderDocumentLoadFailure(prefix, result.throwable))
        else -> result
    }
}

internal class FolderDocumentLoadFailure(val prefix: String, cause: Throwable) : Exception(cause)

/** Paging can still report the previous folder request's load states after a new filter is requested. */
internal class FolderDocumentPresentation(val prefix: String, snapshot: List<LibraryEntry>) {
    private val current = snapshot.filter { it.key.startsWith(prefix) }
    val documents = if (current.singleOrNull() is LibraryEntry.EmptyResult) emptyList() else current

    fun loadState(reported: LoadState?, pending: LoadState): LoadState = when {
        reported is LoadState.Error -> if ((reported.error as? FolderDocumentLoadFailure)?.prefix == prefix) reported else pending
        current.isEmpty() -> pending
        else -> reported ?: pending
    }
}

internal const val LIBRARY_INITIAL_LOAD_SIZE = 48

internal const val LIBRARY_WINDOW_SIZE = 144

internal data class LibraryBrowseTarget(val documentId: Long, val sourcePosition: Int,
    val initialKey: Int = (sourcePosition - LIBRARY_INITIAL_LOAD_SIZE / 2).coerceAtLeast(0),
    val loadSize: Int = LIBRARY_INITIAL_LOAD_SIZE) {
    fun contains(position: Int): Boolean = position.toLong() - initialKey in 0L until loadSize.toLong()
}

/** The look-up belongs to one temporary return to the unfiltered text query. */
internal class LibraryBrowseReturn(val target: LibraryBrowseTarget) {
    private enum class Outcome { WAITING, FOUND, MISSING, RETIRED }
    private val outcome = java.util.concurrent.atomic.AtomicReference(Outcome.WAITING)
    val found: Boolean get() = outcome.get() == Outcome.FOUND
    fun seeks(index: Int): Boolean = outcome.get() != Outcome.RETIRED && index == target.initialKey
    fun locate(found: Boolean) {
        outcome.updateAndGet { if (it == Outcome.RETIRED) it else if (found) Outcome.FOUND else Outcome.MISSING }
    }
    fun retire() { outcome.set(Outcome.RETIRED) }
}

/** Keys are absolute boundaries: the start for refresh/append, the exclusive end for prepend. */
internal open class LibraryPageSource<T : Any>(
    private val read: suspend (Int, Int, () -> Unit) -> LibraryPage,
    private val project: (List<LibraryDocument>, Int) -> List<T>,
    private val browseReturn: LibraryBrowseReturn? = null,
    private val emptyRefreshItem: (() -> T)? = null,
) : PagingSource<Int, T>() {
    private val generation = AtomicLong(-1L)
    private fun accepts(page: LibraryPage): Boolean {
        generation.compareAndSet(-1L, page.generation)
        return generation.get() == page.generation
    }

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, T> = withContext(Dispatchers.IO) {
        try {
            val context = currentCoroutineContext()
            val check = { context.ensureActive() }
            val boundary = (params.key ?: 0).coerceAtLeast(0)
            val requested = params.loadSize.coerceIn(1, MAX_LOAD)
            val prepend = params is LoadParams.Prepend
            var offset = if (prepend) (boundary - requested).coerceAtLeast(0) else boundary
            val limit = if (prepend) boundary - offset else requested
            if (limit == 0) return@withContext LoadResult.Page(emptyList(), null, 0, itemsBefore = 0)
            var page = read(offset, limit, check)
            if (!accepts(page)) return@withContext LoadResult.Invalid()
            val returning = browseReturn?.takeIf { params is LoadParams.Refresh && it.seeks(offset) }
            // A deleted or moved document can invalidate the old window. Check this one page
            // for the stable ID and use the ordinary opening page if it is no longer here.
            val missing = returning != null && page.rows.none { it.id == returning.target.documentId }
            if (params is LoadParams.Refresh && (page.rows.isEmpty() || missing) && offset > 0) {
                offset = 0
                page = read(offset, limit, check)
                if (!accepts(page)) return@withContext LoadResult.Invalid()
            }
            returning?.locate(!missing)
            // Publish the terminal proof only after a successful refresh of the first page.
            if (params is LoadParams.Refresh && offset == 0 && page.rows.isEmpty() && emptyRefreshItem != null)
                return@withContext LoadResult.Page(listOf(emptyRefreshItem()), null, null, itemsBefore = 0)
            val rows = project(page.rows, offset)
            LoadResult.Page(rows, if (offset == 0) null else offset,
                if (rows.size < limit) null else offset + rows.size, itemsBefore = offset)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: ConcurrentModificationException) {
            LoadResult.Invalid()
        } catch (failure: Exception) {
            LoadResult.Error(failure)
        }
    }

    override fun getRefreshKey(state: PagingState<Int, T>): Int? {
        val item = state.anchorPosition?.let(state::closestItemToPosition) ?: return null
        for (page in state.pages) {
            val index = page.data.indexOf(item)
            if (index >= 0) return (page.itemsBefore.coerceAtLeast(0) + index -
                state.config.initialLoadSize.coerceAtMost(MAX_LOAD) / 2).coerceAtLeast(0)
        }
        return null
    }

    private companion object { const val MAX_LOAD = 200 }
}

internal sealed interface LibraryEntry {
    val key: String
    /** Only a completed empty Library presentation can settle its query's empty UI. */
    data class EmptyResult(val query: LibraryQuery, override val key: String) : LibraryEntry
    data class Document(val value: LibraryDocument, override val key: String = "document:${value.id}",
        val browseRow: LibraryBrowseRow? = null) : LibraryEntry
}

internal data class LibraryBrowseRow(val sourcePosition: Int, val query: LibraryQuery, val request: LibraryBrowseReturn?)

internal fun PagingData<LibraryDocument>.libraryEntries(prefix: String): PagingData<LibraryEntry> =
    map { LibraryEntry.Document(it, "$prefix:document:${it.id}") }
