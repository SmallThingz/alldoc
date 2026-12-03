package app.smallthingz.alldoc.ui

import android.os.Looper
import android.os.Parcelable
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.coroutines.resume

internal data class NativeHomeSize(val width: Int, val height: Int) {
    companion object { val Zero = NativeHomeSize(0, 0) }
}

internal interface NativeHomeVisibleItem {
    val index: Int
    val topOffset: Int
}

internal data class NativeRecentItemInfo(
    override val index: Int,
    val key: Any,
    val offset: Int,
    val size: Int,
) : NativeHomeVisibleItem {
    override val topOffset: Int get() = offset
}
internal data class NativeRecentLayoutInfo(
    val viewportSize: NativeHomeSize = NativeHomeSize.Zero,
    val viewportStartOffset: Int = 0,
    val viewportEndOffset: Int = 0,
    val visibleItemsInfo: List<NativeRecentItemInfo> = emptyList(),
)
internal data class NativeLibraryItemInfo(
    override val index: Int,
    val key: Any,
    val leftOffset: Int,
    override val topOffset: Int,
    val width: Int,
    val height: Int,
) : NativeHomeVisibleItem
internal data class NativeLibraryLayoutInfo(
    val viewportSize: NativeHomeSize = NativeHomeSize.Zero,
    val viewportStartOffset: Int = 0,
    val viewportEndOffset: Int = 0,
    val visibleItemsInfo: List<NativeLibraryItemInfo> = emptyList(),
)

/** Viewport observations, rather than a second layout or scroll owner. */
internal abstract class NativeHomeScrollState(initialIndex: Int, initialOffset: Int) {
    private val _changes = MutableStateFlow(0L)
    val changes: StateFlow<Long> = _changes
    private val _isDragging = MutableStateFlow(false)
    val isDragging: StateFlow<Boolean> = _isDragging
    private var lastPublished: Publication? = null
    var isScrollInProgress = false
        private set
    var canScrollForward = false
        private set
    var canScrollBackward = false
        private set
    var firstVisibleItemIndex = initialIndex.coerceAtLeast(0)
        private set
    var firstVisibleItemScrollOffset = initialOffset
        private set
    internal val savedIndex: Int get() = pendingPosition?.takeIf { it.admit == null }?.index ?: firstVisibleItemIndex
    internal val savedOffset: Int get() = pendingPosition?.takeIf { it.admit == null }?.offset ?: firstVisibleItemScrollOffset

    private var owner: RecyclerView? = null
    private var keyAt: (Int) -> Any? = { null }
    private var observedAdapter: RecyclerView.Adapter<*>? = null
    private class Position(val index: Int, val offset: Int, val admit: (() -> Boolean)? = null,
        val savedGrid: (() -> Parcelable?)? = null)
    private var pendingPosition: Position? = Position(firstVisibleItemIndex, firstVisibleItemScrollOffset)
    private var canAppend = false
    private var pendingSeekCount = -1
    private var scheduled = false
    private var settling: Settle? = null
    private var mutation = 0L

    private class Settle(
        val token: Long, val view: RecyclerView, val scroller: LinearSmoothScroller,
        val continuation: CancellableContinuation<Unit>,
    )

    private data class Publication(
        val isScrollInProgress: Boolean,
        val canScrollForward: Boolean,
        val canScrollBackward: Boolean,
        val firstIndex: Int,
        val firstOffset: Int,
        val layout: Any,
    )

    private val refreshFrame = Runnable {
        scheduled = false
        val view = owner
        if (view != null && view.isAttachedToWindow) {
            observeAdapter(view)
            applyPendingPosition(view)
            publish(view)
            finishSettleIfIdle(view)
            // No idle polling: only the native scroll being awaited owns frame callbacks.
            if (settling != null) schedule(view)
        }
    }
    private val observer = object : RecyclerView.AdapterDataObserver() {
        override fun onChanged() = changed()
        override fun onItemRangeChanged(positionStart: Int, itemCount: Int) = changed()
        override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) = changed()
        override fun onItemRangeInserted(positionStart: Int, itemCount: Int) = changed()
        override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) = changed()
        override fun onItemRangeMoved(fromPosition: Int, toPosition: Int, itemCount: Int) = changed()
        private fun changed() { owner?.let(::schedule) }
    }
    private val scrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
            if (owner !== recyclerView) return
            publish(recyclerView)
        }
        override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
            if (owner !== recyclerView) return
            if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                // An explicit drag owns the viewport even while a saved position is loading.
                pendingPosition = null
                pendingSeekCount = -1
                cancelSettle("A user drag replaced the requested scroll")
                _isDragging.value = true
            } else endDrag()
            publish(recyclerView)
            if (settling != null) schedule(recyclerView)
        }
    }
    private val layoutListener = View.OnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
        if (owner === view) {
            refresh()
            // View.layout clears isLayoutRequested only after these listeners return.
            // Reobserve this completed layout once, even when a native seek kept our bounds.
            // Reuse the coalesced owner callback; it never polls an idle collection.
            schedule(view as RecyclerView)
        }
    }
    private val attachmentListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            if (owner === view) schedule(view as RecyclerView)
        }
        override fun onViewDetachedFromWindow(view: View) {
            if (owner !== view) return
            cancelSettle("The collection detached")
            endDrag()
            view.removeCallbacks(refreshFrame)
            scheduled = false
            isScrollInProgress = false
            canScrollForward = false
            canScrollBackward = false
            clearLayout()
            notifyChanged()
        }
    }

    /** [keyAt] must read the adapter's displayed snapshot, not another asynchronous collection. */
    fun attach(view: RecyclerView, keyAt: (Int) -> Any?) {
        checkMainThread()
        if (owner !== view) {
            owner?.let(::detach)
            owner = view
            pendingPosition = pendingPosition ?: Position(firstVisibleItemIndex, firstVisibleItemScrollOffset)
            view.addOnScrollListener(scrollListener)
            view.addOnLayoutChangeListener(layoutListener)
            view.addOnAttachStateChangeListener(attachmentListener)
        }
        this.keyAt = keyAt
        observeAdapter(view)
        schedule(view)
    }

    fun detach(view: RecyclerView) {
        checkMainThread()
        if (owner !== view) return
        if (view.isAttachedToWindow) publish(view)
        cancelSettle("The collection owner retired")
        endDrag()
        view.stopScroll()
        view.removeOnScrollListener(scrollListener)
        view.removeOnLayoutChangeListener(layoutListener)
        view.removeOnAttachStateChangeListener(attachmentListener)
        view.removeCallbacks(refreshFrame)
        observedAdapter?.unregisterAdapterDataObserver(observer)
        observedAdapter = null
        scheduled = false
        owner = null
        keyAt = { null }
        isScrollInProgress = false
        canScrollForward = false
        canScrollBackward = false
        clearLayout()
        notifyChanged()
    }

    fun refresh() {
        checkMainThread()
        owner?.let { view ->
            observeAdapter(view)
            if (pendingPosition != null) schedule(view)
            publish(view)
        }
    }

    /** Paging callers keep an unloaded saved anchor pending until append reaches its end. */
    fun setCanAppend(value: Boolean) {
        checkMainThread()
        if (canAppend == value) return
        canAppend = value
        owner?.let(::schedule)
    }

    fun requestScrollToItem(index: Int, scrollOffset: Int = 0) {
        checkMainThread()
        require(index >= 0)
        cancelSettle("A newer position replaced the requested scroll")
        endDrag()
        owner?.stopScroll()
        pendingPosition = Position(index, scrollOffset)
        pendingSeekCount = -1
        owner?.let(::schedule)
    }

    /** A refresh may restore a loaded row only if its owner still admits it at the native handoff. */
    fun requestAutomaticScrollToItem(index: Int, scrollOffset: Int, savedGrid: (() -> Parcelable?)? = null, admit: () -> Boolean) {
        checkMainThread()
        require(index >= 0)
        if (pendingPosition != null) return
        val view = owner ?: return
        pendingPosition = Position(index, scrollOffset, admit, savedGrid)
        schedule(view)
    }

    suspend fun animateScrollToItem(index: Int, scrollOffset: Int = 0) {
        checkMainThread()
        require(index >= 0)
        val view = owner
        val count = view?.adapter?.itemCount ?: 0
        if (view == null || !view.isAttachedToWindow || count == 0) {
            requestScrollToItem(index, scrollOffset)
            return
        }
        cancelSettle("A newer animation replaced the requested scroll")
        endDrag()
        view.stopScroll()
        pendingPosition = null
        pendingSeekCount = -1
        val token = ++mutation
        val scroller = object : LinearSmoothScroller(view.context) {
            override fun getVerticalSnapPreference(): Int = SNAP_TO_START
            override fun calculateDyToMakeVisible(child: View, snapPreference: Int): Int =
                super.calculateDyToMakeVisible(child, snapPreference) - scrollOffset
        }.apply { targetPosition = index.coerceAtMost(count - 1) }
        suspendCancellableCoroutine { continuation ->
            settling = Settle(token, view, scroller, continuation)
            continuation.invokeOnCancellation {
                val cancel = Runnable {
                    if (settling?.token == token && owner === view) {
                        settling = null
                        view.stopScroll()
                        publish(view)
                    }
                }
                if (Looper.myLooper() == Looper.getMainLooper()) cancel.run() else view.post(cancel)
            }
            view.layoutManager?.startSmoothScroll(scroller)
            schedule(view)
        }
    }

    /** Explicit keyboard paging replaces saved seeks and any older awaited animation. */
    internal fun claimKeyboardViewport(view: RecyclerView) {
        checkMainThread()
        if (owner !== view) return
        pendingPosition = null
        pendingSeekCount = -1
        cancelSettle("A keyboard page replaced the requested scroll")
        endDrag()
    }

    suspend fun stopScroll() {
        checkMainThread()
        cancelSettle("The collection stopped")
        endDrag()
        owner?.let { it.stopScroll(); publish(it) }
    }

    protected abstract fun updateLayout(view: RecyclerView): NativeHomeVisibleItem?
    protected abstract fun clearLayout()
    protected abstract fun layoutSnapshot(): Any

    private fun notifyChanged() {
        val publication = Publication(isScrollInProgress, canScrollForward, canScrollBackward,
            firstVisibleItemIndex, firstVisibleItemScrollOffset, layoutSnapshot())
        if (publication == lastPublished) return
        lastPublished = publication
        _changes.value += 1
    }

    private fun observeAdapter(view: RecyclerView) {
        val adapter = view.adapter
        if (observedAdapter === adapter) return
        observedAdapter?.unregisterAdapterDataObserver(observer)
        observedAdapter = adapter
        adapter?.registerAdapterDataObserver(observer)
    }

    private fun schedule(view: RecyclerView) {
        if (owner !== view || scheduled || !view.isAttachedToWindow) return
        scheduled = true
        view.postOnAnimation(refreshFrame)
    }

    private fun applyPendingPosition(view: RecyclerView) {
        val position = pendingPosition ?: return
        val count = view.adapter?.itemCount ?: 0
        if (view.isComputingLayout) return
        val admit = position.admit
        if (admit != null) {
            pendingPosition = null
            if (!admit() || position.index >= count) return
        } else if (count == 0) return
        val awaitingMore = position.index >= count && canAppend
        // Seeking the loaded tail asks Paging for its next window. Do it once per window,
        // not once per layout/frame while that request is unresolved.
        if (awaitingMore && pendingSeekCount == count) return
        val index = position.index.coerceAtMost(count - 1)
        val offset = if (awaitingMore) 0 else -position.offset
        when (val manager = view.layoutManager) {
            is LinearLayoutManager -> manager.scrollToPositionWithOffset(index, offset)
            is StaggeredGridLayoutManager -> {
                val saved = position.savedGrid?.invoke()
                if (saved == null) manager.scrollToPositionWithOffset(index, offset)
                else manager.onRestoreInstanceState(saved)
            }
            else -> return
        }
        pendingSeekCount = if (awaitingMore) count else -1
        if (!awaitingMore) pendingPosition = null
    }

    private fun publish(view: RecyclerView) {
        if (owner !== view || !view.isAttachedToWindow) return
        val first = updateLayout(view)
        isScrollInProgress = view.scrollState != RecyclerView.SCROLL_STATE_IDLE
        canScrollBackward = view.canScrollVertically(-1)
        canScrollForward = view.canScrollVertically(1)
        if (pendingPosition == null && !view.isLayoutRequested && first != null) {
            firstVisibleItemIndex = first.index
            firstVisibleItemScrollOffset = (-first.topOffset).coerceAtLeast(0)
        }
        notifyChanged()
    }

    protected inline fun <Item : NativeHomeVisibleItem> collectVisibleItems(
        view: RecyclerView,
        createItem: (Int, Any, View) -> Item,
    ): List<Item> {
        val count = view.adapter?.itemCount ?: 0
        val childCount = view.childCount
        val items = ArrayList<Item>(childCount)
        var previousPosition = -1
        var needsSort = false
        for (childIndex in 0 until childCount) {
            val child = view.getChildAt(childIndex)
            val position = view.getChildAdapterPosition(child)
            if (position !in 0 until count || child.bottom <= 0 || child.top >= view.height ||
                child.width <= 0 || child.height <= 0) continue
            val key = keyAt(position) ?: continue
            if (position < previousPosition) needsSort = true
            previousPosition = position
            items.add(createItem(position, key, child))
        }
        // Sort only this new snapshot, keeping equal positions in child order.
        if (needsSort) items.sortWith { first, second -> first.index.compareTo(second.index) }
        return items
    }

    private fun finishSettleIfIdle(view: RecyclerView) {
        val current = settling ?: return
        if (current.view !== view || current.scroller.isRunning || view.isLayoutRequested ||
            view.scrollState != RecyclerView.SCROLL_STATE_IDLE) return
        settling = null
        if (current.continuation.isActive) current.continuation.resume(Unit)
    }

    private fun cancelSettle(reason: String) {
        val previous = settling ?: return
        settling = null
        previous.continuation.cancel(CancellationException(reason))
    }

    private fun endDrag() { _isDragging.value = false }

    private fun checkMainThread() = check(Looper.myLooper() == Looper.getMainLooper()) {
        "Collection viewport belongs to the main thread"
    }
}

internal class NativeRecentScrollState(initialIndex: Int = 0, initialOffset: Int = 0) :
    NativeHomeScrollState(initialIndex, initialOffset) {
    var layoutInfo = NativeRecentLayoutInfo()
        private set
    override fun updateLayout(view: RecyclerView): NativeRecentItemInfo? {
        val items = collectVisibleItems(view) { position, key, child ->
            NativeRecentItemInfo(position, key, child.top - view.paddingTop, child.height)
        }
        layoutInfo = NativeRecentLayoutInfo(
            NativeHomeSize(view.width, view.height), -view.paddingTop, view.height - view.paddingTop, items,
        )
        return items.firstOrNull()
    }
    override fun clearLayout() { layoutInfo = NativeRecentLayoutInfo() }
    override fun layoutSnapshot(): Any = layoutInfo
}

internal class NativeLibraryScrollState(initialIndex: Int = 0, initialOffset: Int = 0) :
    NativeHomeScrollState(initialIndex, initialOffset) {
    var layoutInfo = NativeLibraryLayoutInfo()
        private set
    override fun updateLayout(view: RecyclerView): NativeLibraryItemInfo? {
        val items = collectVisibleItems(view) { position, key, child ->
            NativeLibraryItemInfo(
                position, key, child.left - view.paddingLeft, child.top - view.paddingTop,
                child.width, child.height,
            )
        }
        layoutInfo = NativeLibraryLayoutInfo(
            NativeHomeSize(view.width, view.height), -view.paddingTop, view.height - view.paddingTop, items,
        )
        return items.firstOrNull()
    }
    override fun clearLayout() { layoutInfo = NativeLibraryLayoutInfo() }
    override fun layoutSnapshot(): Any = layoutInfo
}

