package app.smallthingz.alldoc.ui

import android.util.Log
import app.smallthingz.alldoc.core.takeScalarSafe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class NativeWholeTextFindState(
    val query: String = "", val count: String = "", val enabled: Boolean = false,
    val unavailable: Boolean = false, val highlight: ReaderPageSearchHighlight? = null,
    val failureDetails: String? = null,
)
internal data class NativeWholeTextFindPosition(val query: String, val ordinal: Long)

/** Keeps only the selected match and one page's geometry; the session owns the disk index. */
internal class NativeWholeTextFindController(
    private val scope: CoroutineScope, private val model: ReaderModel, private val identity: Long,
    private val allowed: () -> Boolean,
) : AutoCloseable {
    private val mutableState = MutableStateFlow(NativeWholeTextFindState())
    val state: StateFlow<NativeWholeTextFindState> = mutableState
    private var query = ""
    private var active = false
    private var ordinal = 0L
    private var total = 0L
    private var selectedOrdinal = 0L
    private var generation = 0L
    private var request: Job? = null
    private var closed = false
    private var suppressRestoredNavigation = false

    fun savePosition(): NativeWholeTextFindPosition = NativeWholeTextFindPosition(query, if (total > 0L) selectedOrdinal else ordinal)
    fun restorePosition(position: NativeWholeTextFindPosition) {
        if (closed) return
        query = position.query.takeScalarSafe(128)
        ordinal = position.ordinal.coerceAtLeast(0L)
        suppressRestoredNavigation = true
        if (active) runSearch()
    }

    fun search(query: String, active: Boolean) {
        if (closed) return
        val normalized = query.takeScalarSafe(128)
        if (this.query == normalized && this.active == active) return
        if (this.query != normalized) {
            ordinal = 0
            suppressRestoredNavigation = false
        } else if (this.active && !active && normalized.isNotEmpty()) {
            if (total > 0L) ordinal = selectedOrdinal
            suppressRestoredNavigation = true
        }
        this.query = normalized
        this.active = active
        runSearch()
    }
    fun retry() { if (!closed && active && allowed()) runSearch() }
    fun step(delta: Int) {
        if (closed || !active || !allowed() || total <= 0L) return
        val step = Math.floorMod(delta.toLong(), total)
        ordinal = if (selectedOrdinal >= total - step) selectedOrdinal - (total - step) else selectedOrdinal + step
        suppressRestoredNavigation = false
        runSearch()
    }
    private fun runSearch() {
        request?.cancel()
        val token = ++generation
        total = 0L
        mutableState.value = NativeWholeTextFindState(query = query,
            count = if (active && query.isNotEmpty()) "Searching…" else "")
        if (!active || query.isEmpty()) return
        val requested = query
        val requestedOrdinal = ordinal
        request = scope.launch {
            var stage = "Searching the complete document"
            try {
                val matches = model.findWholeText(requested, requestedOrdinal, identity)
                    ?: throw IllegalStateException("Complete text search returned no result; the reader or session is unavailable.")
                ensureActive()
                val selected = matches.selected
                val highlight = if (selected == null) null else {
                    stage = "Reading the selected match page"
                    val geometry = model.slideGeometryRevision(selected.page)
                    val text = model.readPageSearchText(selected.page, identity)
                        ?: throw IllegalStateException("The selected match page returned no text; the reader or page is unavailable.")
                    check(text.complete) { "Search page is incomplete" }
                    stage = "Locating the selected match on its page"
                    val boxes = withContext(Dispatchers.Default) {
                        pageSearchHighlight(text, PageSearchHit(selected.page, selected.start, selected.end)) { ensureActive() }
                    }
                    // Zero-width or line-break-only matches are still valid navigation targets.
                    ReaderPageSearchHighlight(selected.page, boxes.map { it.searchBounds() }, token, geometryRevision = geometry)
                }
                ensureActive()
                if (token != generation || !active) return@launch
                total = matches.totalCount
                selectedOrdinal = matches.selectedOrdinal
                // Consume restoration before callbacks; a newer restore cannot be cleared by this result.
                val navigate = selected != null && !suppressRestoredNavigation
                suppressRestoredNavigation = false
                if (navigate) {
                    stage = "Opening the matched page"
                    model.goToPage(requireNotNull(selected).page, identity)
                }
                ensureActive()
                if (token != generation || !active || closed || model.documentId != identity) return@launch
                // Fine geometry now belongs to the navigation revision already established above.
                mutableState.value = NativeWholeTextFindState(query = requested,
                    count = if (total == 0L) "No matches" else "${selectedOrdinal + 1} / $total",
                    enabled = total > 0L, highlight = if (navigate) highlight else highlight?.copy(reveal = false))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                ensureActive()
                if (token == generation && active) {
                    Log.w("AllDoc", "Could not search complete text", failure)
                    mutableState.value = NativeWholeTextFindState(query = requested, count = "Unavailable", unavailable = true,
                        failureDetails = "$stage.\n\n${failure.stackTraceToString()}")
                }
            }
        }
    }
    override fun close() { closed = true; active = false; generation++; request?.cancel() }
}
