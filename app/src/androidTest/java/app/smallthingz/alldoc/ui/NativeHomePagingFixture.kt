package app.smallthingz.alldoc.ui

import android.graphics.Color
import androidx.lifecycle.lifecycleScope
import androidx.paging.AsyncPagingDataDiffer
import androidx.paging.CombinedLoadStates
import androidx.paging.LoadState
import androidx.paging.PagingData
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListUpdateCallback
import app.smallthingz.alldoc.ReaderTestActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Owned native home with real Paging load/retry behavior for UI regression tests. */
internal class NativeHomePagingFixture(
    activity: ReaderTestActivity,
    pages: Flow<PagingData<LibraryEntry>>,
    initial: NativeReaderHomeState = NativeReaderHomeState(colors = NativeHomeColors(
        Color.BLACK, Color.DKGRAY, Color.BLUE, Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)),
) {
    val home = NativeReaderHome(activity)
    private var state = initial
    private var loads: CombinedLoadStates? = null
    private var disposed = false
    private var pending = false
    private val bind = Runnable { pending = false; if (!disposed) render() }
    private val differ = AsyncPagingDataDiffer(
        diffCallback = object : DiffUtil.ItemCallback<LibraryEntry>() {
            override fun areItemsTheSame(oldItem: LibraryEntry, newItem: LibraryEntry) = oldItem.key == newItem.key
            override fun areContentsTheSame(oldItem: LibraryEntry, newItem: LibraryEntry) = oldItem == newItem
        },
        updateCallback = object : ListUpdateCallback {
            override fun onInserted(position: Int, count: Int) = schedule()
            override fun onRemoved(position: Int, count: Int) = schedule()
            override fun onMoved(fromPosition: Int, toPosition: Int) = schedule()
            override fun onChanged(position: Int, count: Int, payload: Any?) = schedule()
        },
    )
    private val job: Job

    init {
        home.onRetry = differ::retry
        home.onRefresh = differ::refresh
        home.onPagingAccess = { if (it in 0 until differ.itemCount) differ.getItem(it) }
        differ.addLoadStateListener { loads = it; schedule() }
        job = activity.lifecycleScope.launch { pages.collectLatest { differ.submitData(it) } }
        render()
    }

    fun update(value: NativeReaderHomeState) { state = value; render() }
    fun refresh() = differ.refresh()
    fun retry() = differ.retry()
    private fun render() {
        val idle = LoadState.NotLoading(false)
        home.render(state.copy(entries = differ.snapshot().items,
            refresh = loads?.refresh ?: idle, append = loads?.append ?: idle, prepend = loads?.prepend ?: idle))
    }
    private fun schedule() {
        if (!disposed && !pending) { pending = true; home.postOnAnimation(bind) }
    }
    fun release() { disposed = true; job.cancel(); home.removeCallbacks(bind); home.release() }
}
