package app.smallthingz.alldoc.render

import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

class RenderSlotTest {
    @Test fun waitingRendererAcquiresReleasedSlot() {
        val slot = Semaphore(0, true)
        val entered = CountDownLatch(1)
        val result = FutureTask {
            acquireRenderSlot(slot) { entered.countDown() }
            slot.availablePermits()
        }
        val thread = Thread(result)
        thread.start()
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            slot.release()
            assertEquals(0, result.get(2, TimeUnit.SECONDS).toInt())
        } finally { thread.interrupt(); thread.join(2000) }
    }

    @Test fun cancellationStopsWaitWithoutConsumingFuturePermit() {
        val slot = Semaphore(0, true)
        val entered = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)
        val result = FutureTask {
            try {
                acquireRenderSlot(slot) {
                    entered.countDown()
                    if (cancelled.get()) throw InterruptedIOException("cancelled")
                }
                false
            } catch (_: InterruptedIOException) { true }
        }
        val thread = Thread(result)
        thread.start()
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            cancelled.set(true)
            assertTrue(result.get(2, TimeUnit.SECONDS))
            slot.release()
            assertEquals(1, slot.availablePermits())
        } finally { thread.interrupt(); thread.join(2000) }
    }

    @Test fun retirementAttemptsEveryCleanupAndKeepsTheOriginalFailure() {
        val child = OwnedProcess()
        val primary = java.io.IOException("Owned render failure")
        val failures = linkedMapOf<String, Throwable>(
            "destroy" to IllegalStateException("Owned destroy failure"),
            "force" to IllegalStateException("Owned force failure"),
            "stdout" to java.io.IOException("Owned stdout close failure"),
            "stderr" to java.io.IOException("Owned stderr close failure"),
            "stdin" to java.io.IOException("Owned stdin close failure"),
        )
        child.failures.putAll(failures)
        var eventsAtWait: List<String> = emptyList()
        var retiredBeforeWait = true
        var suppressedAtWait = -1
        child.waitBehavior = {
            retiredBeforeWait = it.retired
            suppressedAtWait = primary.suppressed.size
            eventsAtWait = it.events.toList()
            it.retired = true
            0
        }
        assertSame(primary, retireRenderChild(child, primary))
        assertFalse(retiredBeforeWait)
        assertEquals("Diagnostic suppression waits for terminal proof", 0, suppressedAtWait)
        assertEquals(listOf("destroy", "force", "stdout", "stderr", "stdin", "wait"), eventsAtWait)
        assertTrue(child.retired)
        assertEquals(failures.values.toList(), primary.suppressed.toList())
        assertEquals(1, child.waits)
    }

    @Test fun retirementRestoresInterruptionOnlyAfterConfirmedExit() {
        assertFalse(Thread.currentThread().isInterrupted)
        val child = OwnedProcess()
        val failure = java.io.IOException("Owned force failure")
        child.failures["force"] = failure
        val interruptedAtWait = ArrayList<Boolean>()
        child.waitBehavior = {
            interruptedAtWait += Thread.currentThread().isInterrupted
            if (it.waits == 1) throw InterruptedException("Owned retirement interruption")
            it.retired = true
            0
        }
        try {
            Thread.currentThread().interrupt()
            assertSame(failure, retireRenderChild(child))
            assertTrue(child.retired)
            assertEquals(2, child.waits)
            assertEquals(listOf(false, false), interruptedAtWait)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
    }

    @Test fun failedWaitAndExitLookupNeverCountAsRetirement() {
        val child = OwnedProcess()
        val waitFailure = IllegalStateException("Owned first wait failure")
        val repeatedWaitFailure = IllegalStateException("Owned repeated wait failure")
        val lookupFailure = IllegalStateException("Owned exit lookup failure")
        val retiredAtWait = ArrayList<Boolean>()
        val retiredAtExit = ArrayList<Boolean>()
        child.waitBehavior = {
            retiredAtWait += it.retired
            when (it.waits) {
                1 -> throw waitFailure
                2 -> throw repeatedWaitFailure
                else -> { it.retired = true; 0 }
            }
        }
        child.exitBehavior = {
            retiredAtExit += it.retired
            if (it.exits == 1) throw lookupFailure
            throw IllegalThreadStateException("Owned child is still running")
        }
        assertSame(waitFailure, retireRenderChild(child))
        assertTrue(child.retired)
        assertEquals(3, child.waits)
        assertEquals(2, child.exits)
        assertEquals(listOf(false, false, false), retiredAtWait)
        assertEquals(listOf(false, false), retiredAtExit)
        assertEquals(listOf(lookupFailure), waitFailure.suppressed.toList())
    }

    @Test fun successfulExitValueConfirmsRetirementAfterWaitObservationFailure() {
        val child = OwnedProcess()
        val waitFailure = IllegalStateException("Owned terminal wait observation failure")
        child.waitBehavior = { it.retired = true; throw waitFailure }
        assertSame(waitFailure, retireRenderChild(child))
        assertTrue(child.retired)
        assertEquals(1, child.waits)
        assertEquals(1, child.exits)
    }

    private class OwnedProcess : Process() {
        val events = ArrayList<String>()
        val failures = LinkedHashMap<String, Throwable>()
        var retired = false
        var waits = 0
        var exits = 0
        var waitBehavior: (OwnedProcess) -> Int = { it.retired = true; 0 }
        var exitBehavior: (OwnedProcess) -> Int = {
            if (!it.retired) throw IllegalThreadStateException("Owned child is still running")
            0
        }
        private fun action(name: String) {
            events += name
            failures[name]?.let { throw it }
        }
        private val output = object : java.io.OutputStream() {
            override fun write(value: Int) = Unit
            override fun close() { action("stdin") }
        }
        private val input = object : java.io.InputStream() {
            override fun read(): Int = -1
            override fun close() { action("stdout") }
        }
        private val error = object : java.io.InputStream() {
            override fun read(): Int = -1
            override fun close() { action("stderr") }
        }
        override fun getOutputStream(): java.io.OutputStream = output
        override fun getInputStream(): java.io.InputStream = input
        override fun getErrorStream(): java.io.InputStream = error
        override fun destroy() { action("destroy") }
        override fun destroyForcibly(): Process { action("force"); return this }
        override fun waitFor(): Int { events += "wait"; waits++; return waitBehavior(this) }
        override fun exitValue(): Int { events += "exit"; exits++; return exitBehavior(this) }
    }
}
