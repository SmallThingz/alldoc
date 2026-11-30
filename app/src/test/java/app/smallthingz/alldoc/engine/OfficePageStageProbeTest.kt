package app.smallthingz.alldoc.engine

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

class OfficePageStageProbeTest {
    @Test fun scopeRestoresOnFailureWithoutReplacingOriginalAndDoesNotCrossThreads() {
        val parent = OfficePageStageProbe()
        val child = OfficePageStageProbe()
        val failure = IllegalStateException("original")
        assertNull(OfficePageStageProbe.current())
        OfficePageStageProbe.capture(parent) {
            val observed = AtomicReference<OfficePageStageProbe?>()
            val thread = Thread { observed.set(OfficePageStageProbe.current()) }
            thread.start(); thread.join()
            assertNull(observed.get())
            val actual = runCatching { OfficePageStageProbe.capture(child) { throw failure } }.exceptionOrNull()
            assertSame(failure, actual)
            assertSame(parent, OfficePageStageProbe.current())
        }
        assertNull(OfficePageStageProbe.current())
    }

    @Test fun overlappingAndOverflowCallsAreExplicitWithoutCorruptingAcceptedCall() {
        val probe = OfficePageStageProbe(1)
        val call = requireNotNull(probe.begin(2, 320, 10))
        assertNull(probe.begin(3, 640, 12))
        call.status = OfficePageStageProbe.FAILED
        probe.finish(call, 19)
        assertNull(probe.begin(4, 1280, 20))
        assertEquals(1, probe.count); assertEquals(2, probe.dropped)
        assertEquals(2, call.page); assertEquals(320, call.widthRequested)
        assertEquals(10L, call.startNs); assertEquals(19L, call.endNs)
        assertEquals(OfficePageStageProbe.FAILED, call.status)
    }

    @Test fun failedAndSuccessfulCallsKeepIndependentStageFlags() {
        val probe = OfficePageStageProbe(2)
        val failed = requireNotNull(probe.begin(0, 320, 1))
        failed.decodeAttempted = true; failed.decodeElapsedNs = 7
        failed.status = OfficePageStageProbe.CANCELLED
        probe.finish(failed, 11)
        val success = requireNotNull(probe.begin(1, 320, 12))
        success.status = OfficePageStageProbe.SUCCESS
        probe.finish(success, 20)
        assertFalse(failed.decodeCompleted)
        assertFalse(success.decodeAttempted); assertEquals(0L, success.decodeElapsedNs)
        assertFalse(success.scaleAttempted); assertEquals(0L, success.scaleElapsedNs)
        assertEquals(OfficePageStageProbe.CANCELLED, failed.status)
        assertEquals(0, probe.dropped)
    }
}
