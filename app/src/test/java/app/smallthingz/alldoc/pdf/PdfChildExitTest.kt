package app.smallthingz.alldoc.pdf

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Pure event/checkpoint contracts: no process, Android runtime, sleep or wall-clock oracle. */
class PdfChildExitTest {
    @Test fun alreadyCompletedExitReturnsExactStatusAfterFinalAdmissionCheck() {
        var admitted = false
        val result = awaitPdfChildExit(exit({ 137 }), untouched(), untouched(),
            check = { admitted = true }, checkOutputSizes = { error("No pending-child checkpoint") })
        assertTrue(admitted)
        assertEquals(137, result)
    }

    @Test fun alreadyCompletedExitCannotBypassCancellationOrExpiredDeadline() {
        for (failure in listOf(InterruptedIOException("cancelled"), IOException("deadline"))) {
            val actual = runCatching {
                awaitPdfChildExit(exit({ 0 }), untouched(), untouched(), { throw failure },
                    { error("No pending-child checkpoint") })
            }.exceptionOrNull()
            assertSame(failure, actual)
        }
    }

    @Test fun pipeEofDoesNotProveChildExitAndPendingChecksRunBeforeExactStatus() {
        var checkpointAdmitted = false
        var stdoutChecked = false
        var stderrChecked = false
        var sizeChecked = false
        var terminalDelivered = false
        var finalAdmitted = false
        val child = exit(
            { throw TimeoutException() },
            {
                assertTrue(checkpointAdmitted)
                assertTrue(stdoutChecked && stderrChecked && sizeChecked)
                terminalDelivered = true
                7
            },
        )
        val stdout = pipe { assertTrue(checkpointAdmitted); stdoutChecked = true }
        val stderr = pipe { assertTrue(checkpointAdmitted); stderrChecked = true }
        val result = awaitPdfChildExit(child, stdout, stderr,
            check = { if (terminalDelivered) finalAdmitted = true else checkpointAdmitted = true },
            checkOutputSizes = { assertTrue(stdoutChecked && stderrChecked); sizeChecked = true })
        assertEquals(7, result)
        assertTrue(finalAdmitted)
    }

    @Test fun timeoutCancellationTakesPrecedenceOverPipeAndSizeChecks() {
        val cancellation = InterruptedIOException("owned cancellation")
        val actual = runCatching {
            awaitPdfChildExit(exit({ throw TimeoutException() }), untouched(), untouched(),
                { throw cancellation }, { error("Cancelled checkpoint cannot inspect outputs") })
        }.exceptionOrNull()
        assertSame(cancellation, actual)
    }

    @Test fun laterTimeoutRechecksDeadlineWithoutInventingSuccessfulExit() {
        var now = 0L
        val deadline = 10L
        val expired = IOException("expired")
        var firstSizesValidated = false
        val child = exit(
            { throw TimeoutException() },
            { assertTrue(firstSizesValidated); now = deadline; throw TimeoutException() },
        )
        val actual = runCatching {
            awaitPdfChildExit(child, pendingPipe(), pendingPipe(),
                { if (now >= deadline) throw expired },
                { assertTrue(now < deadline); firstSizesValidated = true })
        }.exceptionOrNull()
        assertSame(expired, actual)
    }

    @Test fun eitherCompletedPipeFailurePropagatesOriginalExecutionException() {
        for (stderrFails in listOf(false, true)) {
            val failure = ExecutionException(IOException(if (stderrFails) "stderr" else "stdout"))
            val broken = pipe { throw failure }
            val stdout = if (stderrFails) pipe { Unit } else broken
            val stderr = if (stderrFails) broken else untouched()
            var admitted = false
            val actual = runCatching {
                awaitPdfChildExit(exit({ throw TimeoutException() }), stdout, stderr,
                    { admitted = true }, { error("Pipe failure must prevent further output admission") })
            }.exceptionOrNull()
            assertTrue(admitted)
            assertSame(failure, actual)
        }
    }

    @Test fun outputLimitFailurePropagatesBeforeAnotherExitWait() {
        val oversized = IOException("owned PDF output exceeds limit")
        val actual = runCatching {
            awaitPdfChildExit(exit({ throw TimeoutException() }), pipe { Unit }, pipe { Unit },
                {}, { throw oversized })
        }.exceptionOrNull()
        assertSame(oversized, actual)
    }

    @Test fun unfinishedPipesAreNotJoinedInsidePendingChildCheckpoint() {
        var sizesValidated = false
        val result = awaitPdfChildExit(
            exit({ throw TimeoutException() }, { assertTrue(sizesValidated); 0 }),
            pendingPipe(), pendingPipe(), {}, { sizesValidated = true })
        assertEquals(0, result)
        assertTrue(sizesValidated)
    }

    @Test fun exitWaitInterruptionAndFailurePropagateWithoutCancellationOrTranslation() {
        for (failure in listOf(InterruptedException("caller interrupted"), ExecutionException(IOException("wait failed")))) {
            val actual = runCatching {
                awaitPdfChildExit(exit({ throw failure }), untouched(), untouched(),
                    { error("No completion or timeout was observed") },
                    { error("No timeout checkpoint") })
            }.exceptionOrNull()
            assertSame(failure, actual)
        }
    }

    private fun exit(vararg outcomes: () -> Int): Future<Int> {
        val pending = java.util.ArrayDeque<() -> Int>().apply { outcomes.forEach { addLast(it) } }
        return object : StrictFuture<Int>() {
            override fun get(timeout: Long, unit: TimeUnit): Int {
                // Bound is the existing cancellation/output-check cadence, not a latency claim.
                val nanos = unit.toNanos(timeout)
                assertTrue("Exit wait must remain finite and bounded", nanos in 1L..TimeUnit.MILLISECONDS.toNanos(20))
                check(pending.isNotEmpty()) { "Wait continued after the scripted failure or terminal event" }
                return pending.removeFirst().invoke()
            }
        }
    }

    private fun pipe(read: () -> Unit): Future<Unit> = object : StrictFuture<Unit>() {
        override fun isDone() = true
        override fun get() = read()
    }

    private fun pendingPipe(): Future<Unit> = object : StrictFuture<Unit>() {
        override fun isDone() = false
    }

    private fun untouched(): Future<Unit> = object : StrictFuture<Unit>() {}

    private abstract class StrictFuture<T> : Future<T> {
        override fun cancel(mayInterruptIfRunning: Boolean): Boolean = error("Helper must not take task cleanup ownership")
        override fun isCancelled(): Boolean = error("Unexpected cancellation lookup")
        override fun isDone(): Boolean = error("Unexpected completion lookup")
        override fun get(): T = error("Unexpected blocking pipe join")
        override fun get(timeout: Long, unit: TimeUnit): T = error("Unexpected timed pipe join")
    }
}
