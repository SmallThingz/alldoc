package app.smallthingz.alldoc.pdf

import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.sources.OwnedHeadlessGuard
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import org.junit.Assert.*
import org.junit.Test

class PdfReaderDerivativesTest {
    @Test fun backscrollReopensUnlinkedBackingWithoutWorkerAndInvalidatesOldToken() = withOwnedHarness("backscrollReopensUnlinkedBackingWithoutWorkerAndInvalidatesOldToken") { h ->
        val first = h.base(key(0))
        h.base(key(1))
        val neighbor = h.base(key(2))
        val next = h.base(key(3))
        assertFalse(first.renderer.fd.fileDescriptor.valid())
        assertTrue(h.backings[0].fileDescriptor.valid())
        assertNull(h.cache.rendererFor(key(0), first.selection))

        val returned = h.base(key(0))
        assertEquals("Reopen must read from offset zero on the unlinked file", marker(key(0)), returned.renderer.marker)
        assertEquals(4, h.workerCalls)
        assertEquals(5, h.opens)
        assertEquals(3, h.peakLive)
        assertNotSame(first.selection, returned.selection)
        assertNull(h.cache.rendererFor(key(0), first.selection))
        assertSame(returned, h.base(key(0)))
        assertSame(returned.renderer, h.cache.rendererFor(key(0), returned.selection))

        assertSame(neighbor.renderer, h.cache.rendererFor(key(2), neighbor.selection))
        assertSame(next.renderer, h.cache.rendererFor(key(3), next.selection))
        // The retired token must not protect the replacement renderer for the same key.
        assertNull(h.cache.rendererFor(key(0), first.selection))
        h.base(key(4))
        assertTrue("A valid detail hit must refresh renderer recency", neighbor.renderer.fd.fileDescriptor.valid())
        assertTrue(next.renderer.fd.fileDescriptor.valid())
        assertFalse("A stale token must not refresh a different live renderer", returned.renderer.fd.fileDescriptor.valid())
        assertEquals(5, h.workerCalls)
        assertEquals(6, h.opens)
        assertEquals(3, h.peakLive)
    }

    @Test fun thirteenthBackingEvictsLeastRecentAndCloseDrainsBothTiers() = withOwnedHarness("thirteenthBackingEvictsLeastRecentAndCloseDrainsBothTiers") { h ->
        h.base(key(0))
        val stale = h.base(key(1))
        for (page in 2..11) h.base(key(page))
        assertEquals(12, h.workerCalls)
        assertTrue(h.backings.all { it.fileDescriptor.valid() })

        h.base(key(0)) // Reopen and refresh its access order before admitting page 12.
        assertFalse(stale.renderer.fd.fileDescriptor.valid())
        assertNull(h.cache.rendererFor(key(1), stale.selection))
        h.base(key(12))
        assertEquals(13, h.workerCalls)
        assertTrue(h.backings[0].fileDescriptor.valid())
        assertFalse("A rejected detail token must not refresh a dormant backing", h.backings[1].fileDescriptor.valid())
        assertEquals(12, h.backings.count { it.fileDescriptor.valid() })
        h.base(key(2))
        assertEquals("The next genuine revisit must reuse its surviving backing", 13, h.workerCalls)
        h.base(key(1))
        assertEquals(14, h.workerCalls)
        assertEquals(3, h.peakLive)

        h.lastOpened!!.failAfterClose = true
        assertThrows(IOException::class.java) { h.cache.close() }
        assertTrue(h.backings.none { it.fileDescriptor.valid() })
        assertTrue(h.openedFds.none { it.fileDescriptor.valid() })
        assertEquals(0, h.live)
        h.cache.close()
        val closed = assertThrows(IllegalStateException::class.java) { h.base(key(0)) }
        assertEquals("PDF derivatives are closed", closed.message)
    }

    @Test fun oneByteBudgetCountsEachBackingOnceAndEvictsBeforeAnotherOpen() = withOwnedHarness("oneByteBudgetCountsEachBackingOnceAndEvictsBeforeAnotherOpen") { h ->
        val first = h.base(key(0), bytes = 8L * 1024 * 1024)
        h.base(key(1), bytes = 8L * 1024 * 1024)
        // Two live copies still occupy only 16 MiB of file backing.
        assertTrue(h.backings.all { it.fileDescriptor.valid() })
        h.base(key(2))
        assertFalse(h.backings[0].fileDescriptor.valid())
        assertNull(h.cache.rendererFor(key(0), first.selection))
        assertTrue(h.backings[1].fileDescriptor.valid())
        assertEquals(2, h.live)

        assertThrows(IllegalArgumentException::class.java) { h.base(key(3), bytes = 16L * 1024 * 1024 + 1) }
        assertFalse(h.backings.last().fileDescriptor.valid())
        h.base(key(3))
        assertEquals(5, h.workerCalls)
        assertEquals(3, h.peakLive)
    }

    @Test fun externalSessionsKeepNoDormantDescriptor() = withOwnedHarness("externalSessionsKeepNoDormantDescriptor", immutable = false) { h ->
        val first = h.base(key(0))
        assertSame(h.backings[0], first.renderer.fd)
        for (page in 1..3) h.base(key(page))
        assertFalse(h.backings[0].fileDescriptor.valid())
        assertNull(h.cache.rendererFor(key(0), first.selection))
        h.base(key(0))
        assertEquals(5, h.workerCalls)
        assertEquals(3, h.peakLive)
    }

    @Test fun pagePaperInkAndOwnerDoNotShareLiveSelections() = withOwnedHarness("pagePaperInkAndOwnerDoNotShareLiveSelections") { first ->
        Harness().use { second ->
            val original = key(0, paper = 10, ink = 20)
            val differentPaper = key(0, paper = 11, ink = 20)
            val differentInk = key(0, paper = 10, ink = 21)
            val one = first.base(original)
            val two = first.base(differentPaper)
            val three = first.base(differentInk)
            val otherOwner = second.base(original)
            assertEquals(3, first.workerCalls)
            assertEquals(1, second.workerCalls)
            assertEquals(marker(differentPaper), two.renderer.marker)
            assertEquals(marker(differentInk), three.renderer.marker)
            assertNull(first.cache.rendererFor(differentPaper, one.selection))
            assertNull(first.cache.rendererFor(differentInk, one.selection))
            assertNull(second.cache.rendererFor(original, one.selection))
            assertSame(otherOwner.renderer, second.cache.rendererFor(original, otherOwner.selection))
        }
    }

    @Test fun cancellationBeforeAndDuringColdAdmissionClosesUnpublishedDescriptors() = withOwnedHarness("cancellationBeforeAndDuringColdAdmissionClosesUnpublishedDescriptors") { h ->
        val key = key(0)
        val before = CancellationSignal().apply { cancel() }
        assertThrows(OperationCanceledException::class.java) { h.acquire(key, before) }
        assertEquals(0, h.workerCalls)

        val finishingWorker = CancellationSignal()
        assertThrows(OperationCanceledException::class.java) {
            h.acquire(key, finishingWorker, produce = {
                h.backing(key).also { finishingWorker.cancel() }
            })
        }
        assertFalse(h.backings.single().fileDescriptor.valid())
        assertEquals(0, h.opens)

        val finishingOpen = CancellationSignal()
        assertThrows(OperationCanceledException::class.java) {
            h.acquire(key, finishingOpen, open = { fd ->
                h.open(fd).also { finishingOpen.cancel() }
            })
        }
        assertFalse(h.backings.last().fileDescriptor.valid())
        assertFalse(h.openedFds.single().fileDescriptor.valid())
        assertEquals(0, h.live)
        h.base(key)
        assertEquals(3, h.workerCalls)

        Harness().use { full ->
            val first = full.base(key)
            for (page in 1..11) full.base(key(page))
            assertFalse(first.renderer.fd.fileDescriptor.valid())
            val firstBacking = full.backings.first()
            assertTrue(firstBacking.fileDescriptor.valid())

            val cancelledReplacement = CancellationSignal()
            val replacement = key(12)
            assertThrows(OperationCanceledException::class.java) {
                full.acquire(replacement, cancelledReplacement, open = { fd ->
                    full.open(fd).also { cancelledReplacement.cancel() }
                })
            }
            assertFalse(full.cache.hasEntry(replacement))
            assertFalse(full.backings.last().fileDescriptor.valid())
            assertFalse(full.openedFds.last().fileDescriptor.valid())
            assertTrue("A cancelled replacement must keep the oldest validated backing", firstBacking.fileDescriptor.valid())
            assertEquals(12, full.backings.count { it.fileDescriptor.valid() })

            val revisited = full.base(key)
            assertEquals(marker(key), revisited.renderer.marker)
            assertNotSame(first.selection, revisited.selection)
            assertEquals("The revisit must reopen the backing without the worker", 13, full.workerCalls)
            assertEquals(14, full.opens)
            assertEquals(3, full.peakLive)
        }
    }

    @Test fun cancelledReopenKeepsBackingButAnOpenErrorDropsItAndAllowsWorkerRetry() = withOwnedHarness("cancelledReopenKeepsBackingButAnOpenErrorDropsItAndAllowsWorkerRetry") { h ->
        val key = key(0)
        val first = h.base(key)
        for (page in 1..3) h.base(key(page))
        val cancelled = CancellationSignal()
        assertThrows(OperationCanceledException::class.java) {
            h.acquire(key, cancelled, open = { fd -> h.open(fd).also { cancelled.cancel() } })
        }
        assertTrue(h.backings[0].fileDescriptor.valid())
        assertFalse(h.openedFds.last().fileDescriptor.valid())
        assertNull(h.cache.rendererFor(key, first.selection))
        val retried = h.base(key)
        assertEquals(4, h.workerCalls)
        assertNotSame(first.selection, retried.selection)

        for (page in 4..6) h.base(key(page))
        assertThrows(IOException::class.java) {
            h.acquire(key, open = { fd ->
                fd.close()
                throw IOException("Invalid derivative")
            })
        }
        assertFalse(h.backings[0].fileDescriptor.valid())
        assertNull(h.cache.rendererFor(key, retried.selection))
        h.base(key)
        assertEquals(8, h.workerCalls)
        assertEquals(3, h.peakLive)
    }

    @Test fun unknownProducerFailureAndDiscardedRasterStayRetryable() = withOwnedHarness("unknownProducerFailureAndDiscardedRasterStayRetryable") { h ->
        val key = key(0)
        repeat(2) { assertNull(h.acquire(key, produce = { null })) }
        assertThrows(IOException::class.java) {
            h.acquire(key, produce = { throw IOException("Worker failed") })
        }
        val admitted = h.base(key)
        h.cache.discard(key)
        assertNull(h.cache.rendererFor(key, admitted.selection))
        assertFalse(admitted.renderer.fd.fileDescriptor.valid())
        assertFalse(h.backings.single().fileDescriptor.valid())
        h.base(key)
        assertEquals(5, h.workerCalls)
    }

    private fun withOwnedHarness(method: String, immutable: Boolean = true, body: (Harness) -> Unit) {
        OwnedHeadlessGuard.admitIfRequested(PdfReaderDerivativesTest::class.java.name + "#" + method)
        Harness(immutable).use(body)
    }

    private class Harness(immutable: Boolean = true) : Closeable {
        val cache = PdfReaderDerivatives<FakeRenderer>(immutable)
        val backings = mutableListOf<ParcelFileDescriptor>()
        val openedFds = mutableListOf<ParcelFileDescriptor>()
        var lastOpened: FakeRenderer? = null
        var workerCalls = 0
            private set
        var opens = 0
            private set
        var live = 0
            private set
        var peakLive = 0
            private set

        fun acquire(key: PdfReaderDerivativeKey, signal: CancellationSignal = CancellationSignal(),
            bytes: Long = 1, produce: () -> ParcelFileDescriptor? = { backing(key, bytes) },
            open: (ParcelFileDescriptor) -> FakeRenderer = this::open) =
            cache.acquire(key, signal, produce = { workerCalls++; produce() }, open = open)

        fun base(key: PdfReaderDerivativeKey, bytes: Long = 1) = requireNotNull(acquire(key, bytes = bytes))

        fun backing(key: PdfReaderDerivativeKey, bytes: Long = 1): ParcelFileDescriptor {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val file = File.createTempFile("pdf-derivative-cache-", ".pdf", context.cacheDir)
            try {
                RandomAccessFile(file, "rw").use { output ->
                    output.write(marker(key))
                    output.setLength(bytes)
                }
                val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                return fd.also { backings.add(it) }
            } finally { assertTrue(file.delete()) }
        }

        fun open(fd: ParcelFileDescriptor): FakeRenderer {
            try {
                val data = ByteArray(1)
                assertEquals(1, Os.read(fd.fileDescriptor, data, 0, 1))
                val renderer = FakeRenderer(fd, data[0].toInt() and 0xff) { live-- }
                live++
                peakLive = maxOf(peakLive, live)
                opens++
                openedFds += fd
                lastOpened = renderer
                return renderer
            } catch (failure: Throwable) {
                fd.close()
                throw failure
            }
        }

        override fun close() {
            cache.close()
            assertEquals(0, live)
            assertTrue(backings.none { it.fileDescriptor.valid() })
            assertTrue(openedFds.none { it.fileDescriptor.valid() })
        }
    }

    private class FakeRenderer(val fd: ParcelFileDescriptor, val marker: Int, private val onClose: () -> Unit) : Closeable {
        var failAfterClose = false
        override fun close() {
            assertTrue(fd.fileDescriptor.valid())
            fd.close()
            onClose()
            if (failAfterClose) throw IOException("Synthetic close failure")
        }
    }

    private companion object {
        fun key(page: Int, paper: Int = 0, ink: Int = 255) = PdfReaderDerivativeKey(page, paper, ink)
        fun marker(key: PdfReaderDerivativeKey) = (key.page + 3 * key.paper + 5 * key.ink) and 0xff
    }
}
