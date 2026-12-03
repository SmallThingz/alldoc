package app.smallthingz.alldoc.engine

import app.smallthingz.alldoc.BuildConfig
import java.lang.ref.WeakReference

/** One main-thread owned page/epoch/generation. Scalars only; no clock, sink or pixel ownership. */
internal class PageBaseObservation(val document: Long, val generation: Long, val page: Int,
    private val capacity: Int = 128) {
    enum class Kind { CONTEXT, RETENTION, MEMO, MAP_WRITE, REUSE, REQUEST, PUBLICATION_REJECTED }
    enum class Reason {
        CONTEXT_FITS, REQUIRED_CURRENT_CONTEXT, CONTEXT_CAPACITY, CONTEXT_NOT_PRIORITIZED,
        CANDIDATE_ABSENT, SELECTION_RESULT, SELECTED, FIRST_OVER_BUDGET, CAPACITY, HISTORY_LIMIT, NOT_IN_HISTORY,
        MEMO_FIXED_POINT, FIXED_POINT, MAP_REPLACEMENT, CONTEXT_CLEAR, RETRY_SET, RETRY_CONSUMED,
        FAILED_BASE, ABSENT_BASE, FORCED_BUDGET_DOWNGRADE, REJECTED_PREFETCH_FIXED_POINT, MISSING_CONTEXT, OVER_BUDGET, FIT_MATCH, FIT_MISMATCH,
        BUDGET_SUFFICIENT, WIDTH_SUFFICIENT, SAME_RASTER, WIDTH_UPGRADE, PDF_EQUIVALENT,
        PDF_UPGRADE, ADMITTED_ABSENT, ADMITTED_RETAINED, CANDIDATE_REJECTED, HISTORY_PROTECTED, NEIGHBOR_PROTECTED,
        VISIBLE_PROTECTED
    }
    data class Base(val wrapper: Int, val bitmap: Int, val context: Int,
        val baseBytes: Long, val contextBytes: Long)
    data class Event(val sequence: Int, val kind: Kind, val reason: Reason,
        val before: Base? = null, val after: Base? = null,
        val budget: Long? = null, val charged: Long? = null, val remaining: Long? = null,
        val result: Boolean? = null, val width: Int? = null,
        val wanted: List<Int> = emptyList(), val history: List<Int> = emptyList(),
        val order: List<Int> = emptyList(), val pose: List<Int> = emptyList(), val triggerPage: Int? = null)
    data class Snapshot(val document: Long, val generation: Long, val page: Int,
        val events: List<Event>, val overflow: Boolean, val failed: Boolean,
        val scopeChanged: Boolean, val closed: Boolean, val writeInProgress: Boolean) {
        val complete: Boolean get() = !overflow && !failed && !scopeChanged && !writeInProgress
    }
    private val records = ArrayList<Event>()
    private val identities = ArrayList<WeakReference<Any>>()
    private var overflow = false
    private var failed = false
    private var scopeChanged = false
    private var closed = false
    internal var considered = false
    internal var writeInProgress = false
    init { require(page >= 0 && capacity in 1..128) }

    fun matching(document: Long, generation: Long, index: Int = page): PageBaseObservation? {
        if (closed || failed || overflow || scopeChanged) return null
        if (this.document != document || this.generation != generation) { scopeChanged = true; return null }
        if (index != page) return null
        if (records.size == capacity) { overflow = true; return null }
        return this
    }
    /** Catch observation failures only: never wrap selection, render or publication work here. */
    internal fun <T> capture(block: () -> T): T? {
        if (closed || failed || overflow || scopeChanged) return null
        return try { block() } catch (_: Exception) { failed = true; null }
        catch (_: OutOfMemoryError) { failed = true; null }
    }
    private fun identity(value: Any?): Int {
        if (value == null) return 0
        for (index in identities.indices) if (identities[index].get() === value) return index + 1
        check(identities.size < 384) // Never reuse serials, even when an old weak reference clears.
        identities.add(WeakReference(value)); return identities.size
    }
    internal fun base(wrapper: Any?, bitmap: Any?, context: Any?, bytes: Long, contextBytes: Long): Base? =
        if (wrapper == null) null else Base(identity(wrapper), identity(bitmap), identity(context), bytes, contextBytes)
    internal fun add(kind: Kind, reason: Reason, before: Base? = null, after: Base? = null,
        budget: Long? = null, charged: Long? = null, remaining: Long? = null,
        result: Boolean? = null, width: Int? = null, wanted: List<Int> = emptyList(),
        history: List<Int> = emptyList(), order: List<Int> = emptyList(), pose: List<Int> = emptyList(), triggerPage: Int? = null) {
        if (records.size == capacity) { overflow = true; return }
        check(wanted.size <= 256 && history.size <= 268 && order.size <= 268 && pose.size <= 8)
        records.add(Event(records.size + 1, kind, reason, before, after, budget, charged, remaining,
            result, width, wanted.toList(), history.toList(), order.toList(), pose.toList(), triggerPage))
    }
    // Called at the model transition itself; snapshots must not rely on a later lookup.
    internal fun invalidateScope() { if (!closed) scopeChanged = true }
    fun snapshot() = Snapshot(document, generation, page, records.toList(), overflow, failed, scopeChanged, closed, writeInProgress)
    fun close() { closed = true; identities.clear() }
}

/** Compile-time gated before observer lookup/capture/lambda execution; no release clock or observer work. */
internal inline fun observePageBase(probe: PageBaseObservation?, crossinline block: (PageBaseObservation) -> Unit) {
    if (BuildConfig.DEBUG && BuildConfig.READER_TIMING) probe?.capture { block(probe) }
}
