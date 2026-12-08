package app.smallthingz.alldoc.engine

import app.smallthingz.alldoc.BuildConfig
import java.util.concurrent.CancellationException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import app.smallthingz.alldoc.engine.WorksheetRequestTiming.Stage
import app.smallthingz.alldoc.engine.WorksheetRequestTiming.Outcome

class WorksheetRequestTimingTest {
    @Test fun variantExposesOnlyOptedInDebugLeases() {
        if (!BuildConfig.DEBUG) assertFalse(BuildConfig.READER_TIMING)
        val token = requireNotNull(WorksheetRequestTiming(true).reserve(false))
        WorksheetRequestTiming.capture(token) {
            assertSame(token, WorksheetRequestTiming.leased())
            assertSame(if (BuildConfig.DEBUG && BuildConfig.READER_TIMING) token else null,
                WorksheetRequestTiming.current())
        }
        assertNull(WorksheetRequestTiming.current())
    }

    @Test fun disabledObservationAndNullCaptureDoNotReadAClockOrReserveARequest() {
        var reads = 0
        val timing = WorksheetRequestTiming(false, { reads++; 1L })
        assertNull(timing.reserve(false))
        val expected = Any()
        assertSame(expected, WorksheetRequestTiming.capture(null) { expected })
        assertEquals(0, reads)
        assertTrue(timing.snapshot().records.isEmpty())
    }

    @Test fun validatedEncodingIsBoundedFrozenWithOutcomeAndAbsentForUnsentRequests() {
        var reads = 0
        val timing = WorksheetRequestTiming(true, { ++reads; 1L }, capacity = 3)
        val unsent = requireNotNull(timing.reserve(false))
        unsent.superseded(true); unsent.finishSuperseded()
        val png = requireNotNull(timing.reserve(false))
        val raw = requireNotNull(timing.reserve(true))
        val before = reads
        png.rasterEncoding(WorksheetRequestTiming.RasterEncoding.PNG)
        raw.rasterEncoding(WorksheetRequestTiming.RasterEncoding.RGBA_OPAQUE)
        assertEquals("Encoding adds no clock read", before, reads)
        png.finish(Outcome.COMPLETE)
        png.rasterEncoding(WorksheetRequestTiming.RasterEncoding.RGBA_OPAQUE)
        raw.finish(Outcome.SUPERSEDED_AFTER_REPLY)
        val snapshot = timing.snapshot()
        assertEquals(listOf(null, WorksheetRequestTiming.RasterEncoding.PNG, WorksheetRequestTiming.RasterEncoding.RGBA_OPAQUE),
            snapshot.records.map { it.rasterEncoding })
        assertFalse(snapshot.failed)
        assertNull(timing.reserve(false))
        assertEquals(1, timing.snapshot().droppedRequests)
        timing.close()
        raw.rasterEncoding(WorksheetRequestTiming.RasterEncoding.PNG)
        assertEquals(snapshot.records.map { it.rasterEncoding }, timing.snapshot().records.map { it.rasterEncoding })
    }

    @Test fun nestedAndNullLeasesRestoreExactOwnerAfterOriginalCancellation() {
        val timing = WorksheetRequestTiming(true, { 1L })
        val first = requireNotNull(timing.reserve(false))
        val second = requireNotNull(timing.reserve(false))
        val cancellation = CancellationException("original")
        assertNull(WorksheetRequestTiming.leased())
        WorksheetRequestTiming.capture(first) {
            assertSame(first, WorksheetRequestTiming.leased())
            WorksheetRequestTiming.capture(null) { assertNull(WorksheetRequestTiming.leased()) }
            assertSame(first, WorksheetRequestTiming.leased())
            val caught = assertThrows(CancellationException::class.java) {
                WorksheetRequestTiming.capture(second) {
                    assertSame(second, WorksheetRequestTiming.leased())
                    throw cancellation
                }
            }
            assertSame(cancellation, caught)
            assertSame(first, WorksheetRequestTiming.leased())
        }
        assertNull(WorksheetRequestTiming.leased())
    }

    @Test fun workerThreadUsesExplicitTokenAndDoesNotInheritOrLeakAnotherFixture() {
        val timing = WorksheetRequestTiming(true)
        val first = requireNotNull(timing.reserve(false))
        val second = requireNotNull(timing.reserve(true))
        val later = requireNotNull(WorksheetRequestTiming(true).reserve(false))
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        fun onWorker(token: WorksheetRequestTiming.Token): Int {
            val task = FutureTask {
                assertNull(WorksheetRequestTiming.leased())
                val id = WorksheetRequestTiming.capture(token) {
                    assertSame(token, WorksheetRequestTiming.leased())
                    WorksheetRequestTiming.capture(null) { assertNull(WorksheetRequestTiming.leased()) }
                    token.id
                }
                assertNull(WorksheetRequestTiming.leased())
                id
            }
            executor.execute(task)
            return task.get(2, TimeUnit.SECONDS)
        }
        try {
            WorksheetRequestTiming.capture(first) {
                assertEquals(1, onWorker(first))
                assertEquals(2, onWorker(second))
                assertEquals(1, onWorker(later))
                assertSame(first, WorksheetRequestTiming.leased())
            }
        } finally { executor.shutdownNow(); assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS)) }
    }

    @Test fun firstLeaseAllocationFailurePreservesBodyAndNextFixtureOnSameThread() {
        val bad = WorksheetRequestTiming(true, newLeaseState = { throw OutOfMemoryError("observer allocation") })
        val broken = requireNotNull(bad.reserve(false))
        val next = requireNotNull(WorksheetRequestTiming(true).reserve(false))
        val failure = CancellationException("original application cancellation")
        val suppressed = IllegalArgumentException("existing suppressed")
        failure.addSuppressed(suppressed)
        val task = FutureTask {
            assertSame(failure, assertThrows(CancellationException::class.java) {
                WorksheetRequestTiming.capture(broken) {
                    assertNull(WorksheetRequestTiming.leased())
                    throw failure
                }
            })
            assertArrayEquals(arrayOf(suppressed), failure.suppressed)
            WorksheetRequestTiming.capture(next) {
                assertSame(next, WorksheetRequestTiming.leased())
                // Nested capture never allocates or invokes broken's throwing factory.
                WorksheetRequestTiming.capture(broken) { assertSame(broken, WorksheetRequestTiming.leased()) }
                assertSame(next, WorksheetRequestTiming.leased())
            }
            assertNull(WorksheetRequestTiming.leased())
            true
        }
        val thread = Thread(task)
        thread.start()
        try { assertTrue(task.get(2, TimeUnit.SECONDS)) }
        finally { thread.interrupt(); thread.join(2000) }
        assertTrue(bad.snapshot().failed)
    }

    @Test fun clockFailureCannotReplaceBodyResultOrItsOriginalFailure() {
        var failClock = false
        val timing = WorksheetRequestTiming(true, { if (failClock) error("observer only") else 1L })
        val token = requireNotNull(timing.reserve(false))
        failClock = true
        val expected = Any()
        assertSame(expected, WorksheetRequestTiming.capture(token) { token.mark(Stage.IO_ENTER); expected })
        val failure = IllegalStateException("application failure")
        assertSame(failure, assertThrows(IllegalStateException::class.java) {
            WorksheetRequestTiming.capture(token) { token.mark(Stage.IO_EXIT); throw failure }
        })
        assertTrue(timing.snapshot().failed)
        assertNull(WorksheetRequestTiming.leased())
    }

    @Test fun skippedRequestsKeepMissingStagesAndDistinctOutcomes() {
        var now = 0L
        val timing = WorksheetRequestTiming(true, { ++now })
        val unsent = requireNotNull(timing.reserve(false))
        unsent.superseded(true); unsent.finishSuperseded()
        val drained = requireNotNull(timing.reserve(false))
        drained.mark(Stage.EXCHANGE_START); drained.mark(Stage.EXCHANGE_END)
        drained.mark(Stage.BOUNDS_START); drained.mark(Stage.BOUNDS_END)
        drained.superseded(false); drained.finishSuperseded()
        val optional = requireNotNull(timing.reserve(true))
        optional.mark(Stage.DECODE_START); optional.mark(Stage.DECODE_END); optional.finishSuperseded()
        val rows = timing.snapshot().records
        assertEquals(listOf(1, 2, 3), rows.map { it.id })
        assertEquals(listOf(Outcome.SUPERSEDED_BEFORE_WRITE, Outcome.SUPERSEDED_AFTER_REPLY,
            Outcome.SUPERSEDED_AFTER_DECODE), rows.map { it.outcome })
        assertEquals(WorksheetRequestTiming.UNSET, rows[0].times[Stage.EXCHANGE_START.ordinal])
        assertEquals(WorksheetRequestTiming.UNSET, rows[1].times[Stage.DECODE_START.ordinal])
    }

    @Test fun endpointNeedsEveryLiveContributorPublishedBeforeCommit() {
        var now = 100L
        val timing = WorksheetRequestTiming(true, { now += 10; now })
        val left = Any(); val right = Any()
        fun publish(value: Any): Int {
            val token = requireNotNull(timing.reserve(false))
            token.mark(Stage.PUBLISH_START); token.mark(Stage.PUBLISH_END)
            token.publish(listOf(value)) { it }; token.finish(Outcome.COMPLETE)
            return token.id
        }
        val ids = listOf(publish(left), publish(right))
        val joined = timing.contributors(listOf(left, right, left), now + 10) { true }
        assertTrue(joined.complete)
        assertEquals(ids, joined.ids)
        assertEquals(now, joined.lastPublicationNs)
        val partial = timing.contributors(listOf(left, Any()), now + 10) { true }
        assertFalse(partial.complete)
        assertEquals(listOf(ids.first()), partial.ids)
        assertNull(partial.lastPublicationNs)
        assertFalse(timing.contributors(listOf(left, right), now + 10) { it !== right }.complete)
        assertFalse(timing.contributors(listOf(left, right), now - 1) { true }.complete)
        timing.close()
        assertFalse(timing.contributors(listOf(left, right), now + 10) { true }.complete)
        assertNull(timing.reserve(false))
    }

    @Test fun boundedRequestOrContributorOverflowNeverClaimsACompleteJoin() {
        val timing = WorksheetRequestTiming(true, { 1L }, capacity = 1, contributorCapacity = 1)
        val token = requireNotNull(timing.reserve(false))
        val first = Any(); val second = Any()
        token.mark(Stage.PUBLISH_END)
        token.publish(listOf(first, second)) { it }
        token.finish(Outcome.COMPLETE)
        assertFalse(timing.contributors(listOf(first), 2L) { true }.complete)
        assertNull(timing.reserve(false))
        assertEquals(1, timing.snapshot().droppedRequests)
        assertEquals(1, timing.snapshot().droppedContributors)
        assertEquals(2, timing.snapshot().dropped)
        assertEquals(1, timing.snapshot().records.size)
    }

    @Test fun completionIsNotReplacedByLaterCleanupAndSnapshotDoesNotExposeMutableTicks() {
        val timing = WorksheetRequestTiming(true, { 123L })
        val token = requireNotNull(timing.reserve(false))
        token.finish(Outcome.COMPLETE)
        token.finish(Outcome.CANCELLED)
        val first = timing.snapshot()
        first.records.single().times[0] = -1
        assertEquals(123L, timing.snapshot().records.single().times[0])
        assertEquals(Outcome.COMPLETE, timing.snapshot().records.single().outcome)
    }
    @Test fun unfinishedPublicationCountsButUnsentAndEarlyCancellationDoNotInventMissingStages() {
        val timing = WorksheetRequestTiming(true, { 1L })
        requireNotNull(timing.reserve(false)).finish(Outcome.CANCELLED)
        requireNotNull(timing.reserve(false)).apply { superseded(true); finishSuperseded() }
        assertEquals(0, timing.snapshot().incompleteStages)
        requireNotNull(timing.reserve(false)).apply { mark(Stage.PUBLISH_START); finish(Outcome.FAILED) }
        assertEquals(1, timing.snapshot().incompleteStages)
    }

}
