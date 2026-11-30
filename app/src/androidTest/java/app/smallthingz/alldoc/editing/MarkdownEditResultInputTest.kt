package app.smallthingz.alldoc.editing

import android.os.CancellationSignal
import android.os.OperationCanceledException
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class MarkdownEditResultInputTest {
    @Test fun normalReadPreservesBytesAndCloseDetachesCancellation() {
        val closes = AtomicInteger()
        val signal = CancellationSignal()
        val raw = object : ByteArrayInputStream(byteArrayOf(1, 2, 3)) {
            override fun close() { closes.incrementAndGet(); super.close() }
        }
        val input = MarkdownEditResultEntry.withInputCancellation(raw, signal)
        assertEquals(1, input.read())
        val target = ByteArray(4) { 9 }
        assertEquals(2, input.read(target, 1, 2))
        assertArrayEquals(byteArrayOf(9, 2, 3, 9), target)
        assertEquals(-1, input.read())
        input.close()
        signal.cancel()
        input.close()
        assertEquals(1, closes.get())
        assertThrows(OperationCanceledException::class.java) { input.read() }
    }

    @Test fun cancellationBeforeRegistrationClosesInputWithoutReading() {
        val closes = AtomicInteger()
        val reads = AtomicInteger()
        val signal = CancellationSignal().apply { cancel() }
        val raw = object : InputStream() {
            override fun read(): Int { reads.incrementAndGet(); return 1 }
            override fun close() { closes.incrementAndGet() }
        }
        assertThrows(OperationCanceledException::class.java) {
            MarkdownEditResultEntry.withInputCancellation(raw, signal)
        }
        assertEquals(0, reads.get())
        assertEquals(1, closes.get())
    }

    @Test fun cancellationAfterRawReadPreventsReturningItsByte() {
        val closes = AtomicInteger()
        val signal = CancellationSignal()
        val raw = object : InputStream() {
            override fun read(): Int { signal.cancel(); return 42 }
            override fun close() { closes.incrementAndGet() }
        }
        val input = MarkdownEditResultEntry.withInputCancellation(raw, signal)
        assertThrows(OperationCanceledException::class.java) { input.read() }
        input.close()
        assertEquals(1, closes.get())
    }

    @Test fun offThreadCancellationClosesAndUnblocksAnAcceptedRead() {
        val entered = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val closes = AtomicInteger()
        val signal = CancellationSignal()
        val raw = object : InputStream() {
            override fun read(): Int {
                entered.countDown()
                if (!closed.await(5, SECONDS)) throw IOException("Fixture close timed out")
                throw IOException("Fixture input closed")
            }
            override fun close() { closes.incrementAndGet(); closed.countDown() }
        }
        val input = MarkdownEditResultEntry.withInputCancellation(raw, signal)
        val read = FutureTask<Int> { input.read(ByteArray(1), 0, 1) }
        val reader = Thread(read, "AllDoc-result-input-fixture").apply { isDaemon = true; start() }
        var cancellationFinished = false
        try {
            assertTrue("Reader did not enter", entered.await(5, SECONDS))
            val cancellation = FutureTask<Unit> { signal.cancel() }
            Thread(cancellation, "AllDoc-result-cancel-fixture").apply { isDaemon = true; start() }
            cancellation.get(5, SECONDS)
            cancellationFinished = true
            assertEquals(1, closes.get())
            val failure = assertThrows(ExecutionException::class.java) { read.get(5, SECONDS) }
            assertTrue(failure.cause is OperationCanceledException)
        } finally {
            closed.countDown()
            reader.join(1000)
            if (cancellationFinished) input.close()
        }
        assertFalse("Reader did not settle", reader.isAlive)
        assertEquals(1, closes.get())
    }
}
