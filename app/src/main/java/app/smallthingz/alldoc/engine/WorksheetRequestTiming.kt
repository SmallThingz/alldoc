package app.smallthingz.alldoc.engine

import app.smallthingz.alldoc.BuildConfig
import java.lang.ref.WeakReference

/** Test-owned, finite observation. Never owns pixels, a worker, document data or a listener. */
internal class WorksheetRequestTiming(
    private val enabled: Boolean,
    private val clock: () -> Long = System::nanoTime,
    capacity: Int = 128,
    contributorCapacity: Int = 1024,
    private val newLeaseState: () -> LeaseState = ::LeaseState,
) {
    enum class Stage {
        SELECTED, IO_ENTER, PERMIT_START, PERMIT_ACQUIRED, MONITOR_ENTER, WORKER_START, WORKER_READY,
        EXCHANGE_START, EXCHANGE_END, BOUNDS_START, BOUNDS_END, DECODE_START, DECODE_END, IO_EXIT,
        MAIN_RESUME, SPLIT_QUEUED, SPLIT_ENTER, SPLIT_END, SPLIT_RESUME, PUBLISH_START, PUBLISH_END,
    }
    enum class Outcome { COMPLETE, SUPERSEDED_BEFORE_WRITE, SUPERSEDED_AFTER_REPLY, SUPERSEDED_AFTER_DECODE, CANCELLED, FAILED, STALE }
    enum class RasterEncoding { PNG, RGBA_OPAQUE }
    data class Record(val id: Int, val optional: Boolean, val times: LongArray, val outcome: Outcome?,
        val rasterEncoding: RasterEncoding? = null)
    data class Snapshot(val records: List<Record>, val droppedRequests: Int, val droppedContributors: Int,
        val incompleteStages: Int, val failed: Boolean, val closed: Boolean) {
        val dropped: Int get() = droppedRequests + droppedContributors
    }
    data class Contributors(val ids: List<Int>, val lastPublicationNs: Long?, val complete: Boolean)

    private val requests = arrayOfNulls<Token>(capacity.also { require(it in 1..128) })
    private val pixels = arrayOfNulls<WeakReference<Any>>(contributorCapacity.also { require(it in 1..1024) })
    private val pixelOwners = IntArray(pixels.size)
    private var count = 0
    private var droppedRequests = 0
    private var droppedContributors = 0
    private var failed = false
    private var closed = false

    /** All mutations absorb observation failures; they never catch the application's body. */
    private inline fun observe(block: () -> Unit) {
        synchronized(this) {
            if (!enabled || closed || failed) return
            try { block() } catch (_: Exception) { failed = true } catch (_: OutOfMemoryError) { failed = true }
        }
    }

    fun reserve(optional: Boolean): Token? {
        var result: Token? = null
        observe {
            if (count == requests.size) { droppedRequests++; return@observe }
            val token = Token(count + 1, optional)
            token.times[Stage.SELECTED.ordinal] = clock()
            requests[count++] = token
            result = token
        }
        return result
    }

    inner class Token internal constructor(val id: Int, val optional: Boolean) {
        internal val times = LongArray(Stage.entries.size) { UNSET }
        internal var outcome: Outcome? = null
        internal var encoding: RasterEncoding? = null
        private var superseded: Outcome? = null
        internal fun makeLeaseState() = newLeaseState()
        internal fun observationFailed() { synchronized(this@WorksheetRequestTiming) { failed = true } }

        fun mark(stage: Stage) = observe {
            if (outcome != null) return@observe
            check(times[stage.ordinal] == UNSET)
            val now = clock()
            check(times.all { it == UNSET || it <= now })
            times[stage.ordinal] = now
        }
        /** Validated reply encoding, not the requested preference; null means no validated reply. */
        fun rasterEncoding(value: RasterEncoding) = observe {
            if (outcome != null) return@observe
            check(encoding == null)
            encoding = value
        }
        fun superseded(beforeWrite: Boolean) = observe {
            superseded = if (beforeWrite) Outcome.SUPERSEDED_BEFORE_WRITE else Outcome.SUPERSEDED_AFTER_REPLY
        }
        fun finishSuperseded() = observe {
            if (outcome == null) outcome = superseded ?: if (times[Stage.DECODE_END.ordinal] != UNSET)
                Outcome.SUPERSEDED_AFTER_DECODE else Outcome.STALE
        }
        fun finish(value: Outcome) = observe { if (outcome == null) outcome = value }

        /** Called after successful publication. A bounded weak ledger cannot prolong pixel life. */
        fun <T> publish(values: Iterable<T>, identity: (T) -> Any) = observe {
            check(times[Stage.PUBLISH_END.ordinal] != UNSET)
            for (entry in values) {
                val value = identity(entry)
                val existing = pixels.indexOfFirst { it?.get() === value }
                val slot = if (existing >= 0) existing else pixels.indexOfFirst { it?.get() == null }
                if (slot < 0) { droppedContributors++; continue }
                pixels[slot] = WeakReference(value)
                pixelOwners[slot] = id
            }
        }
    }

    @Synchronized fun contributors(values: List<Any>, committedNs: Long, alive: (Any) -> Boolean): Contributors {
        if (!enabled || closed || failed || values.isEmpty()) return Contributors(emptyList(), null, false)
        return try {
            val ids = mutableSetOf<Int>()
            var latest: Long? = null
            var complete = droppedRequests == 0 && droppedContributors == 0
            for (value in values) {
                if (!alive(value)) { complete = false; continue }
                val slot = pixels.indexOfFirst { it?.get() === value }
                if (slot < 0) { complete = false; continue }
                val token = requests[pixelOwners[slot] - 1]
                if (token == null) { complete = false; continue }
                ids.add(token.id)
                val at = token.times[Stage.PUBLISH_END.ordinal]
                if (token.outcome != Outcome.COMPLETE || at == UNSET || at > committedNs) {
                    complete = false; continue
                }
                latest = latest?.let { maxOf(it, at) } ?: at
            }
            Contributors(ids.sorted(), if (complete) latest else null, complete)
        } catch (_: Exception) { failed = true; Contributors(emptyList(), null, false) }
          catch (_: OutOfMemoryError) { failed = true; Contributors(emptyList(), null, false) }
    }

    @Synchronized fun close() { closed = true }
    @Synchronized fun snapshot(): Snapshot {
        val records = requests.take(count).map {
            val token = requireNotNull(it)
            Record(token.id, token.optional, token.times.copyOf(), token.outcome, token.encoding)
        }
        val pairs = listOf(Stage.IO_ENTER to Stage.IO_EXIT, Stage.WORKER_START to Stage.WORKER_READY,
            Stage.EXCHANGE_START to Stage.EXCHANGE_END, Stage.BOUNDS_START to Stage.BOUNDS_END,
            Stage.DECODE_START to Stage.DECODE_END, Stage.SPLIT_ENTER to Stage.SPLIT_END,
            Stage.PUBLISH_START to Stage.PUBLISH_END)
        val incomplete = records.sumOf { row ->
            pairs.count { (start, end) -> row.times[start.ordinal] != UNSET && row.times[end.ordinal] == UNSET } +
                (if (row.outcome == null) 1 else 0)
        }
        return Snapshot(records, droppedRequests, droppedContributors, incomplete, failed, closed)
    }

    @PublishedApi internal class LeaseState {
        var token: Token? = null
    }

    companion object {
        const val UNSET = Long.MIN_VALUE
        // A lease carries just one fixture-owned token over synchronous worker calls, never a collector.
        private val lease = ThreadLocal<LeaseState?>()
        fun current(): Token? = if (BuildConfig.DEBUG && BuildConfig.READER_TIMING) leased() else null
        internal fun leased(): Token? = try { lease.get()?.token } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }

        /** Caller guards the release path. Null capture masks an outer observed request. */
        inline fun <T> capture(token: Token?, block: () -> T): T {
            val state = state(token) ?: return block()
            val previous = state.token
            state.token = token
            try { return block() } finally { state.token = previous }
        }

        // Only first use of an otherwise unleased thread allocates or calls ThreadLocal.set.
        // Nested installation/restoration are plain reference assignments and cannot invoke a hook.
        @PublishedApi internal fun state(token: Token?): LeaseState? = try {
            lease.get() ?: token?.makeLeaseState()?.also { lease.set(it) }
        } catch (_: Exception) { token?.observationFailed(); null }
          catch (_: OutOfMemoryError) { token?.observationFailed(); null }
    }
}
