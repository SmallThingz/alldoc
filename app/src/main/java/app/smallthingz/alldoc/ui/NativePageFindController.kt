package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.core.takeScalarSafe
import app.smallthingz.alldoc.engine.NativePageSearchResult
import app.smallthingz.alldoc.engine.PageSearchBounds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.coroutines.coroutineContext

internal data class NativePageFindState(
    val query: String = "",
    val matchCount: String = "",
    val enabled: Boolean = false,
    val scanUnavailable: Boolean = false,
    val locateUnavailable: Boolean = false,
    val textFallbackAvailable: Boolean = false,
    val page: Int? = null,
    val boxes: List<PageSearchBounds> = emptyList(),
    val revision: Long = 0,
    val reveal: Boolean = true,
    val geometryRevision: Long = 0,
) {
    val unavailable get() = scanUnavailable || locateUnavailable
    val count get() = if (unavailable) "Unavailable" else matchCount

    fun scanResult(count: String, enabled: Boolean, failed: Boolean) =
        copy(matchCount = count, enabled = enabled, scanUnavailable = failed)

    fun locationFailed() = copy(locateUnavailable = true)

    fun located(page: Int, boxes: List<PageSearchBounds>, reveal: Boolean, geometry: Long = 0) =
        copy(locateUnavailable = false, page = page, boxes = boxes, revision = revision + 1, reveal = reveal, geometryRevision = geometry)
}

internal data class NativePageFindPosition(val query: String, val ordinal: Int)

/** One document's search owner. The host must pause it when the reader is not resumed. */
internal class NativePageFindController(
    private val model: ReaderModel,
    private val scope: CoroutineScope,
    private val identity: Long,
    private val allowed: () -> Boolean,
) : AutoCloseable {
    private val mutable = MutableStateFlow(NativePageFindState())
    val state: StateFlow<NativePageFindState> = mutable
    private var scan: Job? = null
    private var locate: Job? = null
    private var generation = 0L
    private var hits = emptyList<PageSearchLocation>()
    private var index = 0
    // An unwrapped ordinal can name a hit beyond the scanned prefix or before its first hit.
    private var pendingIndex: Long? = null
    private var finished = false
    private var truncated = false
    private var active = false
    private var nativeSearch = false
    private var closed = false
    private var restoring: NativePageFindPosition? = null

    fun update(query: String, active: Boolean) {
        if (closed) return
        val normalized = query.takeScalarSafe(128)
        if (this.active == active && mutable.value.query == normalized) {
            val shown = mutable.value
            if (active && shown.page != null && shown.geometryRevision != model.slideGeometryRevision(shown.page))
                locate(generation, hits.getOrNull(index), navigate = false, reveal = shown.reveal)
            return
        }
        if (mutable.value.query != normalized) {
            if (restoring?.query != normalized) restoring = null
        } else if (this.active && !active && normalized.isNotBlank()) {
            restoring = savePosition()
        }
        this.active = active
        restart(normalized)
    }

    fun retry() { if (!closed) restart(mutable.value.query) }

    fun savePosition(): NativePageFindPosition =
        restoring ?: NativePageFindPosition(mutable.value.query, index)

    /** Restore before update(); reconstruction highlights the match without moving the viewport. */
    fun restorePosition(position: NativePageFindPosition?) {
        if (closed) return
        restoring = position?.takeIf { it.query.isNotBlank() && it.ordinal >= 0 }?.let {
            it.copy(query = it.query.takeScalarSafe(128), ordinal = it.ordinal.coerceAtMost(NativePageSearchResult.MAX_MATCHES - 1))
        }
    }

    private fun restart(query: String) {
        generation++
        val current = generation
        scan?.cancel()
        locate?.cancel()
        hits = emptyList()
        index = 0
        pendingIndex = null
        finished = false
        truncated = false
        nativeSearch = model.info?.nativePageSearch == true
        mutable.value = NativePageFindState(query = query,
            textFallbackAvailable = nativeSearch && model.info?.let { it.textAvailable && !it.windowedText } == true,
            matchCount = if (active && query.isNotBlank()) "Searching…" else "")
        if (!active || query.isBlank()) return
        val info = model.info ?: return
        if (info.windowedText) {
            mutable.value = mutable.value.copy(scanUnavailable = true)
            return
        }
        val pageCount = info.pageCount
        scan = scope.launch {
            val foundHits = ArrayList<PageSearchLocation>()
            try {
                for (page in 0 until pageCount) {
                    coroutineContext.ensureActive()
                    val before = foundHits.size
                    if (nativeSearch) {
                        val found = model.readNativePageSearch(page, query, NativePageSearchResult.MAX_MATCHES - foundHits.size, null, identity)
                            ?: throw IllegalStateException("Page search is unavailable")
                        coroutineContext.ensureActive()
                        foundHits.addAll(found.matches.map { NativePageSearchHit(page, it) })
                        truncated = found.truncated
                    } else {
                        val text = model.readPageSearchText(page, identity)
                        val found = withContext(Dispatchers.Default) {
                            val context = coroutineContext
                            pageSearchHits(page, text, query, NativePageSearchResult.MAX_MATCHES - foundHits.size) { context.ensureActive() }
                        }
                        coroutineContext.ensureActive()
                        if (found.geometryUnavailable) {
                            finished = true
                            publish(current, foundHits, unavailable = true)
                            return@launch
                        }
                        foundHits.addAll(found.hits)
                    }
                    if (foundHits.size != before) publish(current, foundHits)
                    if (foundHits.size >= NativePageSearchResult.MAX_MATCHES) {
                        truncated = truncated || page + 1 < pageCount
                        break
                    }
                    yield()
                }
                finished = true
                publish(current, foundHits)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                coroutineContext.ensureActive()
                android.util.Log.w("AllDoc", "Could not search page geometry", failure)
                finished = true
                publish(current, foundHits, unavailable = true)
            }
        }
    }

    private fun publish(current: Long, found: List<PageSearchLocation>, unavailable: Boolean = false) {
        if (closed || !active || generation != current) return
        val previous = hits.getOrNull(index)
        hits = found.toList()
        val restore = restoring?.takeIf { it.query == mutable.value.query }
        if (restore != null) {
            if (hits.size <= restore.ordinal && !finished && !unavailable) {
                mutable.value = mutable.value.scanResult("Searching…", enabled = false, failed = false)
                return
            }
            index = restore.ordinal.coerceAtMost((hits.size - 1).coerceAtLeast(0))
            restoring = null
        }
        index = index.coerceAtMost((hits.size - 1).coerceAtLeast(0))
        val stepped = pendingIndex?.let { !unavailable && allowed() && selectStep(it, wrap = finished) } == true
        if (finished) pendingIndex = null
        val selected = hits.getOrNull(index)
        val count = when {
            selected == null && !finished -> "Searching…"
            selected == null -> if (nativeSearch) "No page matches" else "No matches"
            else -> selectedCount()
        }
        mutable.value = mutable.value.scanResult(count, hits.isNotEmpty(), failed = unavailable)
        if (stepped || restore != null || selected != previous || selected != null && locate == null)
            locate(current, selected, navigate = restore == null)
    }

    fun step(delta: Int) {
        if (closed || !active || !allowed() || restoring != null || hits.isEmpty()) return
        val pending = pendingIndex
        val target = (pending ?: index.toLong()) + delta
        if (pending != null && target == index.toLong()) {
            pendingIndex = null
            return
        }
        if (!selectStep(target, wrap = finished && !mutable.value.scanUnavailable)) {
            if (!finished) pendingIndex = target
            return
        }
        mutable.value = mutable.value.copy(matchCount = selectedCount())
        locate(generation, hits[index])
    }

    private fun selectStep(target: Long, wrap: Boolean): Boolean {
        if (hits.isEmpty() || !wrap && target !in 0L until hits.size.toLong()) return false
        index = Math.floorMod(target, hits.size.toLong()).toInt()
        pendingIndex = null
        return true
    }

    private fun selectedCount() =
        "${index + 1} / ${hits.size}${if (!finished || truncated || hits.size == NativePageSearchResult.MAX_MATCHES) "+" else ""}"

    private fun locate(current: Long, hit: PageSearchLocation?, navigate: Boolean = true, reveal: Boolean = navigate) {
        locate?.cancel()
        mutable.value = mutable.value.copy(page = null, boxes = emptyList())
        if (hit == null) { locate = null; return }
        val query = mutable.value.query
        locate = scope.launch {
            try {
                val geometry = model.slideGeometryRevision(hit.page)
                val boxes = when (hit) {
                    is NativePageSearchHit -> model.readNativePageSearch(hit.page, query, NativePageSearchResult.MAX_MATCHES, hit.id, identity)
                        ?.selectedBounds ?: throw IllegalStateException("Page match is unavailable")
                    is PageSearchHit -> {
                        val text = model.readPageSearchText(hit.page, identity)
                        withContext(Dispatchers.Default) {
                            val context = coroutineContext
                            pageSearchHighlight(text, hit) { context.ensureActive() }.map { it.searchBounds() }
                        }
                    }
                }
                coroutineContext.ensureActive()
                if (closed || !active || generation != current || hits.getOrNull(index) != hit) return@launch
                if (geometry != model.slideGeometryRevision(hit.page)) {
                    locate(current, hit, navigate, reveal)
                    return@launch
                }
                if (boxes.isEmpty()) {
                    mutable.value = mutable.value.locationFailed()
                } else {
                    if (navigate) model.goToPage(hit.page, identity)
                    coroutineContext.ensureActive()
                    if (closed || !active || generation != current || hits.getOrNull(index) != hit ||
                        model.documentId != identity) return@launch
                    // Fine geometry belongs to the navigation revision already established above.
                    if (geometry != model.slideGeometryRevision(hit.page)) {
                        locate(current, hit, navigate = false, reveal = reveal)
                        return@launch
                    }
                    mutable.value = mutable.value.located(hit.page, boxes, reveal = reveal, geometry = geometry)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                coroutineContext.ensureActive()
                if (generation == current && active && !closed) {
                    android.util.Log.w("AllDoc", "Could not locate page match", failure)
                    mutable.value = mutable.value.locationFailed()
                }
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        generation++
        scan?.cancel()
        locate?.cancel()
        hits = emptyList()
        pendingIndex = null
    }
}
