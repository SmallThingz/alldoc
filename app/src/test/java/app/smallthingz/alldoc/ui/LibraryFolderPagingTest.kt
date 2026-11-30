package app.smallthingz.alldoc.ui

import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.paging.LoadState
import androidx.paging.Pager
import androidx.paging.PagingDataEvent
import androidx.paging.PagingDataPresenter
import app.smallthingz.alldoc.state.LibraryFolderEntry
import app.smallthingz.alldoc.state.LibraryFolderKey
import app.smallthingz.alldoc.state.LibraryFolderPage
import app.smallthingz.alldoc.state.LibraryFolderPath
import app.smallthingz.alldoc.state.LibraryFolderSegment
import app.smallthingz.alldoc.state.LibraryFolderSnapshot
import app.smallthingz.alldoc.state.LibraryHierarchyState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test

class LibraryFolderPagingTest {
    private val snapshot = LibraryFolderSnapshot("grant", 7, "root", null, LibraryHierarchyState.CURRENT)
    private val path = LibraryFolderPath(snapshot, listOf(LibraryFolderSegment("root", null)))
    private fun rows(count: Int) = List(count) { index ->
        LibraryFolderEntry(LibraryFolderKey("grant", "root", "opaque-$index"), "Folder $index", snapshot.generation)
    }

    @Test fun childPagesPreserveAbsoluteBoundariesAndTheRetainedRowAnchor() = runBlocking {
        val entries = rows(240)
        val requests = mutableListOf<Pair<Int, Int>>()
        val source = LibraryFolderPaging(path, "children-1:") { offset, limit, check ->
            check(); requests += offset to limit
            LibraryFolderPage(snapshot, true, entries.drop(offset).take(limit), offset + limit < entries.size)
        }
        suspend fun load(params: PagingSource.LoadParams<Int>) = source.load(params) as PagingSource.LoadResult.Page<Int, FolderChildEntry>
        val middle = load(PagingSource.LoadParams.Refresh(48, 48, false))
        val before = load(PagingSource.LoadParams.Prepend(requireNotNull(middle.prevKey), 48, false))
        val after = load(PagingSource.LoadParams.Append(requireNotNull(middle.nextKey), 24, false))
        assertEquals(entries.take(120), (before.data + middle.data + after.data).map { it.folder })
        assertNull(before.prevKey); assertEquals(120, after.nextKey)
        val state = PagingState(listOf(middle, after), 30, PagingConfig(pageSize = 48, initialLoadSize = 48, enablePlaceholders = false), 0)
        val key = requireNotNull(source.getRefreshKey(state))
        val refreshed = load(PagingSource.LoadParams.Refresh(key, 48, false))
        assertTrue(refreshed.data.any { it.folder?.key == entries[78].key })
        assertTrue(requests.all { it.second <= 200 })
        val deepAnchor = load(PagingSource.LoadParams.Refresh(149, 48, false))
        assertEquals("The exact indexed seed is present in the first recreated parent page", entries[149].key, deepAnchor.data.first().folder?.key)
        val tail = load(PagingSource.LoadParams.Refresh(220, 48, false))
        assertEquals(entries.drop(220), tail.data.map { it.folder }); assertNull(tail.nextKey)
    }

    @Test fun staleSnapshotsAndMissingParentsReturnAnErrorInsteadOfAnInvalidationLoopOrEmptySuccess() = runBlocking {
        val entry = rows(1).single()
        for (page in listOf(
            LibraryFolderPage(null, false, emptyList(), false),
            LibraryFolderPage(snapshot, false, emptyList(), false),
            LibraryFolderPage(snapshot.copy(generation = 8), true, listOf(entry.copy(snapshotGeneration = 8)), false),
            LibraryFolderPage(snapshot, true, listOf(entry.copy(key = entry.key.copy(parentUri = "other"))), false),
        )) {
            var reads = 0
            val source = LibraryFolderPaging(path, "children-1:") { _, _, _ -> reads++; page }
            val result = source.load(PagingSource.LoadParams.Refresh(null, 48, false))
            assertTrue(result is PagingSource.LoadResult.Error)
            val failure = (result as PagingSource.LoadResult.Error<Int, FolderChildEntry>).throwable as FolderChildLoadFailure
            assertEquals("children-1:", failure.prefix)
            assertTrue(failure.cause is ConcurrentModificationException)
            assertEquals(1, reads)
        }
        val previous = LibraryFolderPaging(path, "children-1:") { _, _, _ ->
            LibraryFolderPage(snapshot.copy(state = LibraryHierarchyState.PREVIOUS_COMPLETE), true, listOf(entry), false)
        }
        val retained = previous.load(PagingSource.LoadParams.Refresh(null, 48, false)) as PagingSource.LoadResult.Page<Int, FolderChildEntry>
        assertEquals(listOf(entry), retained.data.map { it.folder })
    }

    @Test fun cancellationPropagatesAndAnEmptyCommittedTailRestartsAtTheSameSnapshotOrigin() = runBlocking {
        val cancelled = LibraryFolderPaging(path, "children-1:") { _, _, _ -> throw CancellationException("Superseded folder") }
        try { cancelled.load(PagingSource.LoadParams.Refresh(null, 48, false)); fail("Cancellation became an error row") }
        catch (_: CancellationException) { }
        val entries = rows(2)
        val requested = mutableListOf<Int>()
        val shorter = LibraryFolderPaging(path, "children-1:") { offset, _, check ->
            check(); requested += offset
            LibraryFolderPage(snapshot, true, if (offset == 0) entries else emptyList(), false)
        }
        val result = shorter.load(PagingSource.LoadParams.Refresh(100, 48, false)) as PagingSource.LoadResult.Page<Int, FolderChildEntry>
        assertEquals(listOf(100, 0), requested)
        assertEquals(entries, result.data.map { it.folder })
        assertNull(result.prevKey); assertNull(result.nextKey)
    }

    @Test fun childPresentationRejectsEarlierVisitsIncludingReturnToTheSamePath() = runBlocking {
        val other = path.copy(segments = path.segments + LibraryFolderSegment("branch", "Branch"))
        val visits = listOf("children-1:" to path, "children-2:" to other, "children-3:" to path)
        val complete = LoadState.NotLoading(true)
        val refresh = PagingSource.LoadParams.Refresh<Int>(null, 48, false)
        suspend fun page(prefix: String, location: LibraryFolderPath, empty: Boolean): List<FolderChildEntry> {
            val entries = if (empty) emptyList() else rows(1).map { it.copy(key = it.key.copy(parentUri = location.segments.last().uri)) }
            val source = LibraryFolderPaging(location, prefix) { _, _, _ -> LibraryFolderPage(snapshot, true, entries, false) }
            return (source.load(refresh) as PagingSource.LoadResult.Page<Int, FolderChildEntry>).data
        }
        suspend fun error(prefix: String, location: LibraryFolderPath): LoadState.Error {
            val cause = java.io.IOException("catalog unavailable")
            val source = LibraryFolderPaging(location, prefix) { _, _, _ -> throw cause }
            val failure = (source.load(refresh) as PagingSource.LoadResult.Error<Int, FolderChildEntry>).throwable as FolderChildLoadFailure
            assertSame(cause, failure.cause)
            return LoadState.Error(failure)
        }
        for (index in 1..visits.lastIndex) {
            val (prefix, location) = visits[index]
            for ((oldPrefix, oldLocation) in visits.take(index)) for (empty in listOf(false, true)) {
                val waiting = FolderChildPresentation(prefix, page(oldPrefix, oldLocation, empty))
                assertTrue(waiting.folders.isEmpty())
                assertEquals(LoadState.Loading, waiting.loadState(complete, LoadState.Loading))
                assertEquals(LoadState.Loading, waiting.loadState(error(oldPrefix, oldLocation), LoadState.Loading))
                assertEquals(LoadState.Loading, waiting.loadState(LoadState.Error(Exception("unscoped")), LoadState.Loading))
                assertEquals(complete, waiting.loadState(error(oldPrefix, oldLocation), complete))
                val currentError = error(prefix, location)
                assertSame(currentError, waiting.loadState(currentError, LoadState.Loading))
            }
            val current = FolderChildPresentation(prefix, page(prefix, location, false))
            assertEquals(1, current.folders.size)
            assertEquals(complete, current.loadState(complete, LoadState.Loading))
        }
    }

    @Test fun onlyCommittedEmptyChildRefreshSettlesItsRequest() = runBlocking {
        val prefix = "children-4:"
        val reads = mutableListOf<Int>()
        fun source() = LibraryFolderPaging(path, prefix) { offset, _, _ ->
            reads += offset
            LibraryFolderPage(snapshot, true, emptyList(), false)
        }
        val (state, entries) = coroutineScope {
            val presenter = object : PagingDataPresenter<FolderChildEntry>(Dispatchers.Unconfined) {
                override suspend fun presentPagingDataEvent(event: PagingDataEvent<FolderChildEntry>) = Unit
            }
            val collector = launch {
                Pager(PagingConfig(pageSize = 48, enablePlaceholders = false), initialKey = 96) { source() }
                    .flow.collectLatest { presenter.collectFrom(it) }
            }
            try {
                val states = presenter.loadStateFlow.filterNotNull().first { it.refresh !is LoadState.Loading }
                states.refresh to presenter.snapshot().items
            } finally { collector.cancelAndJoin() }
        }
        assertEquals(listOf(96, 0), reads)
        assertTrue(state is LoadState.NotLoading)
        assertEquals(listOf(FolderChildEntry(prefix, null)), entries)
        val committed = FolderChildPresentation(prefix, entries)
        assertTrue(committed.folders.isEmpty())
        assertSame(state, committed.loadState(state, LoadState.Loading))
        assertEquals(LoadState.Loading, FolderChildPresentation("children-5:", entries).loadState(state, LoadState.Loading))
        val emptySource = source()
        for (params in listOf(PagingSource.LoadParams.Append(48, 48, false), PagingSource.LoadParams.Prepend(48, 48, false))) {
            val page = emptySource.load(params) as PagingSource.LoadResult.Page<Int, FolderChildEntry>
            assertTrue("Only refresh inserts the empty marker", page.data.isEmpty())
        }
        val emptyPage = emptySource.load(PagingSource.LoadParams.Refresh(null, 48, false)) as PagingSource.LoadResult.Page<Int, FolderChildEntry>
        assertNull(emptySource.getRefreshKey(PagingState(listOf(emptyPage), 0, PagingConfig(48), 0)))
    }

    @Test fun childRetryRejectsOldRenderedRequestAndNoLongerFailedEdges() = runBlocking {
        val idle = LoadState.NotLoading(true)
        val requests = listOf<PagingSource.LoadParams<Int>>(PagingSource.LoadParams.Refresh(null, 48, false),
            PagingSource.LoadParams.Append(48, 48, false), PagingSource.LoadParams.Prepend(48, 48, false))
        for ((index, edge) in listOf("refresh", "append", "prepend").withIndex()) {
            suspend fun error(prefix: String): LoadState.Error {
                val source = LibraryFolderPaging(path, prefix) { _, _, _ -> throw java.io.IOException("failed") }
                return LoadState.Error((source.load(requests[index]) as PagingSource.LoadResult.Error<Int, FolderChildEntry>).throwable)
            }
            val old = error("children-1:")
            val current = error("children-3:") // Same root, path and hierarchy generation; a different visit.
            val oldKey = requireNotNull(folderChildRetryKey(edge, old))
            val currentKey = requireNotNull(folderChildRetryKey(edge, current))
            val states = MutableList<LoadState>(3) { idle }
            states[index] = current
            assertFalse(folderChildRetryCurrent(oldKey, states[0], states[1], states[2]))
            assertTrue(folderChildRetryCurrent(currentKey, states[0], states[1], states[2]))
            for (replacement in listOf(LoadState.Loading, idle, LoadState.Error(Exception("unscoped")))) {
                states[index] = replacement
                assertFalse(folderChildRetryCurrent(currentKey, states[0], states[1], states[2]))
            }
        }
    }
}
