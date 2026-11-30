package app.smallthingz.alldoc.pdf

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

class PdfColdPhaseProbeTest {
    private val stage = PdfColdStage.WAIT_FOR_CHILD
    private fun line(page: Int = 2, load: String = "0", eligibility: String = "0", output: String = "0") =
        "allpdf-cold-phases-v1 page=$page load_ns=$load eligibility_ns=$eligibility output_ns=$output"

    @Test fun waitIntervalsAllowEqualTicksAndRejectDuplicateSamples() {
        val probe = PdfColdPhaseProbe(2, 320)
        PdfColdPhaseProbe.capture(probe) {
            observePdfReaderBase(2, 320) {
                val foreign = Thread { probe.recordWait(0, 1, 2, 3) }
                foreign.start()
                foreign.join()
                assertEquals(0, probe.waitRecords)
                probe.recordWait(-10, -10, 4, 6)
                assertEquals(PdfColdPhaseProbe.WaitParts(0, 14, 2), probe.waitParts)
                probe.recordWait(0, 1, 2, 3)
                assertEquals(2, probe.waitRecords)
                assertNull(probe.waitParts)
            }
        }
    }

    @Test fun reversedWaitBoundariesCannotProduceValidParts() {
        for (ticks in listOf(listOf(2L, 1L, 3L, 4L), listOf(1L, 3L, 2L, 4L), listOf(1L, 2L, 4L, 3L))) {
            val probe = PdfColdPhaseProbe(2, 320)
            PdfColdPhaseProbe.capture(probe) {
                observePdfReaderBase(2, 320) {
                    probe.recordWait(ticks[0], ticks[1], ticks[2], ticks[3])
                    assertEquals(1, probe.waitRecords)
                    assertNull(probe.waitParts)
                }
            }
        }
    }

    @Test fun nestedCaptureRestoresActiveParentAndPreservesOriginalFailure() {
        val parent = PdfColdPhaseProbe(2, 320)
        val child = PdfColdPhaseProbe(3, 640)
        val failure = IllegalStateException("original")
        assertNull(PdfColdPhaseProbe.current())
        PdfColdPhaseProbe.capture(parent) {
            observePdfReaderBase(2, 320) {
                assertSame(parent, PdfColdPhaseProbe.active())
                val actual = runCatching {
                    PdfColdPhaseProbe.capture(child) {
                        observePdfReaderBase(3, 640) {
                            assertSame(child, PdfColdPhaseProbe.active())
                            throw failure
                        }
                    }
                }.exceptionOrNull()
                assertSame(failure, actual)
                assertSame(parent, PdfColdPhaseProbe.current())
                assertSame(parent, PdfColdPhaseProbe.active())
                assertTrue(child.admitted)
                assertFalse(child.completed)
                assertEquals(1, child.readerBaseCalls)
                parent.record(stage, 7, true)
            }
            assertNull(PdfColdPhaseProbe.active())
        }
        assertTrue(parent.completed)
        assertEquals(7L, requireNotNull(parent.elapsedNs(stage)).toLong())
        assertNull(PdfColdPhaseProbe.current())
    }

    @Test fun exceptionalOuterCallFinalizesAndRestoresThreadLocal() {
        val probe = PdfColdPhaseProbe(2, 320)
        val failure = IllegalArgumentException("original")
        val actual = runCatching {
            PdfColdPhaseProbe.capture(probe) {
                observePdfReaderBase(2, 320) {
                    probe.record(stage, 9, false)
                    throw failure
                }
            }
        }.exceptionOrNull()
        assertSame(failure, actual)
        assertTrue(probe.admitted)
        assertFalse(probe.completed)
        assertEquals(1, probe.readerBaseCalls)
        assertEquals(1, probe.attempts(stage))
        assertEquals(0, probe.completions(stage))
        assertNull(PdfColdPhaseProbe.current())
        assertNull(PdfColdPhaseProbe.active())
        assertTrue(runCatching { probe.leave(true) }.exceptionOrNull() is IllegalStateException)
    }

    @Test fun foreignProbeAndOtherThreadCannotAttributeStagesOrRecaptureOwnedSlot() {
        val owner = PdfColdPhaseProbe(2, 320)
        val foreign = PdfColdPhaseProbe(2, 320)
        PdfColdPhaseProbe.capture(owner) {
            observePdfReaderBase(2, 320) {
                foreign.record(stage, 99, true)
                foreign.recordNative(2, line())
                assertTrue(runCatching { foreign.enter(2, 320) }.exceptionOrNull() is IllegalStateException)
                val failure = AtomicReference<Throwable?>()
                val thread = Thread {
                    try {
                        assertNull(PdfColdPhaseProbe.current())
                        assertNull(PdfColdPhaseProbe.active())
                        owner.record(stage, 99, true)
                        owner.recordNative(2, line())
                        assertTrue(runCatching { owner.enter(2, 320) }.exceptionOrNull() is IllegalStateException)
                        assertTrue(runCatching { PdfColdPhaseProbe.capture(owner) { fail("reused slot") } }
                            .exceptionOrNull() is IllegalStateException)
                        assertNull(PdfColdPhaseProbe.current())
                    } catch (caught: Throwable) { failure.set(caught) }
                }.apply { isDaemon = true }
                thread.start(); thread.join(2_000)
                assertFalse("Pure probe worker must terminate", thread.isAlive)
                failure.get()?.let { throw it }
                assertSame(owner, PdfColdPhaseProbe.active())
                assertNull(owner.elapsedNs(stage))
                assertEquals(0, owner.nativeRecordsSeen)
                owner.record(stage, 4, true)
            }
        }
        assertNull(foreign.elapsedNs(stage))
        assertEquals(0, foreign.readerBaseCalls)
        assertEquals(0, foreign.nativeRecordsSeen)
        assertEquals(4L, requireNotNull(owner.elapsedNs(stage)).toLong())
    }

    @Test fun wrongPageOrWidthConsumesSlotWithoutAttribution() {
        for ((page, width) in listOf(3 to 320, 2 to 640)) {
            val probe = PdfColdPhaseProbe(2, 320)
            PdfColdPhaseProbe.capture(probe) {
                observePdfReaderBase(page, width) {
                    assertNull(PdfColdPhaseProbe.active())
                    probe.record(stage, 7, true)
                    probe.recordNative(2, line())
                }
                observePdfReaderBase(2, 320) { assertNull(PdfColdPhaseProbe.active()) }
            }
            assertFalse(probe.admitted)
            assertFalse(probe.completed)
            assertEquals(2, probe.readerBaseCalls)
            assertNull(probe.elapsedNs(stage))
            assertEquals(0, probe.nativeRecordsSeen)
        }
    }

    @Test fun nestedAndRepeatedEntriesAreCountedWithoutMixingTimingOrReusingSlot() {
        val probe = PdfColdPhaseProbe(2, 320)
        PdfColdPhaseProbe.capture(probe) {
            observePdfReaderBase(2, 320) {
                probe.record(stage, 3, true)
                observePdfReaderBase(2, 320) {
                    assertNull(PdfColdPhaseProbe.active())
                    probe.record(stage, 100, true)
                    probe.recordNative(2, line())
                }
                assertNull(PdfColdPhaseProbe.active())
                probe.record(stage, 100, true)
            }
            observePdfReaderBase(2, 320) { probe.record(stage, 100, true) }
        }
        assertTrue(probe.admitted)
        assertFalse(probe.completed)
        assertEquals(3, probe.readerBaseCalls)
        assertEquals(1, probe.attempts(stage))
        assertEquals(3L, requireNotNull(probe.elapsedNs(stage)).toLong())
        assertEquals(0, probe.nativeRecordsSeen)
        assertTrue(runCatching { PdfColdPhaseProbe.capture(probe) { fail("reused slot") } }
            .exceptionOrNull() is IllegalStateException)
        assertNull(PdfColdPhaseProbe.current())
    }

    @Test fun absentZeroAndFailedStageRemainDistinctAndValidBoundaryIsAccepted() {
        val probe = PdfColdPhaseProbe(2, 320)
        PdfColdPhaseProbe.capture(probe) {
            observePdfReaderBase(2, 320) {
                assertNull(probe.elapsedNs(stage))
                assertNull(probe.nativePhases)
                probe.recordNative(2, null)
                assertEquals(0, probe.nativeRecordsSeen)
                probe.record(stage, 0, false)
                assertEquals(0L, requireNotNull(probe.elapsedNs(stage)).toLong())
                assertEquals(1, probe.attempts(stage))
                assertEquals(0, probe.completions(stage))
                probe.record(stage, 5, true)
                probe.recordNative(2, line(eligibility = "15000000000"))
            }
        }
        assertTrue(probe.completed)
        assertEquals(2, probe.attempts(stage))
        assertEquals(1, probe.completions(stage))
        assertEquals(5L, requireNotNull(probe.elapsedNs(stage)).toLong())
        assertNull(probe.elapsedNs(PdfColdStage.DRAW_AUTHORED))
        assertEquals(PdfColdPhaseProbe.NativePhases(2, 0, 15_000_000_000L, 0), probe.nativePhases)
    }

    @Test fun invalidNativeRecordsStayMissingAndCannotBeRepairedBySecondRecord() {
        val invalid = listOf(
            3 to line(), 2 to line(page = 3), 2 to "", 2 to " ${line()}", 2 to "${line()}\n",
            2 to line(load = "-1"), 2 to line(load = "+1"), 2 to line(load = "1.0"),
            2 to line(load = "15000000001"), 2 to line(eligibility = "15000000001"),
            2 to line(output = "15000000001"), 2 to line(load = "9223372036854775808"),
            2 to line().replace("page=2", "page=2147483648"),
            2 to line().replace(" output_ns=0", ""), 2 to "${line()} extra=0",
            2 to line(load = "0".repeat(PdfColdPhaseProbe.MAX_RECORD_CHARS))
        )
        for ((requestPage, text) in invalid) {
            val probe = PdfColdPhaseProbe(2, 320)
            PdfColdPhaseProbe.capture(probe) {
                observePdfReaderBase(2, 320) {
                    probe.recordNative(requestPage, text)
                    assertEquals(1, probe.nativeRecordsSeen)
                    assertNull("Rejected native text must remain missing: $text", probe.nativePhases)
                    probe.recordNative(2, line())
                    assertEquals(2, probe.nativeRecordsSeen)
                    assertNull(probe.nativePhases)
                }
            }
        }
    }

    @Test fun duplicateNativeRecordIsCountedWithoutOverwritingFirstOrAcceptingLateWrites() {
        val probe = PdfColdPhaseProbe(2, 320)
        PdfColdPhaseProbe.capture(probe) {
            observePdfReaderBase(2, 320) {
                probe.recordNative(2, line(load = "7"))
                probe.recordNative(2, line(load = "99"))
                assertEquals(2, probe.nativeRecordsSeen)
                assertEquals(PdfColdPhaseProbe.NativePhases(2, 7, 0, 0), probe.nativePhases)
            }
            probe.recordNative(2, line(load = "100"))
            probe.record(stage, 100, true)
        }
        assertEquals(2, probe.nativeRecordsSeen)
        assertNull(probe.elapsedNs(stage))
        assertEquals(PdfColdPhaseProbe.NativePhases(2, 7, 0, 0), probe.nativePhases)
    }
}
