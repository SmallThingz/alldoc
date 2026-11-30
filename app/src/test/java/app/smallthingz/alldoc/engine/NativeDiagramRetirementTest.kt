package app.smallthingz.alldoc.engine

import app.smallthingz.alldoc.render.RenderProcess
import app.smallthingz.alldoc.render.acquireRenderSlot
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** No native process, decoder or Android runtime is launched by these ownership cases. */
class NativeDiagramRetirementTest {
    @Test fun failedWaiterStartJoinsExactChildThenAllowsOrdinaryRendererAdmission() {
        val child = ControlledProcess()
        val scratch = scratch()
        File(scratch, "owned").writeText("retain until exit")
        val startup = IllegalStateException("fixture waiter start failure")
        val adapter = adapter { throw startup }
        assertTrue(RenderProcess.SLOT.tryAcquire(2, TimeUnit.SECONDS))
        val result = FutureTask {
            val failure = invokeRetirement(adapter, child, scratch)
            failure to Thread.currentThread().isInterrupted
        }
        val worker = Thread(result, "alldoc-retirement-fixture").apply { isDaemon = true }
        try {
            worker.start()
            assertTrue("The current worker must inherit the exact join", child.waitEntered.await(2, TimeUnit.SECONDS))
            assertTrue(child.isAlive)
            assertFalse("A failed waiter start cannot finish while its child remains alive", result.isDone)
            assertTrue("Live child retains scratch", scratch.isDirectory)
            assertEquals(0, RenderProcess.SLOT.availablePermits())
            worker.interrupt()
            assertTrue(child.interrupted.await(2, TimeUnit.SECONDS))
            assertFalse(result.isDone)
            assertEquals(0, RenderProcess.SLOT.availablePermits())
            child.complete()
            val (failure, interruptionRestored) = result.get(2, TimeUnit.SECONDS)
            assertSame("Report the original waiter-start failure", startup, failure.cause)
            assertTrue("Cleanup restores the caller's interrupted status", interruptionRestored)
            assertFalse(scratch.exists())
            assertEquals("Retirement releases once", 1, RenderProcess.SLOT.availablePermits())
            // Use the common acquisition path, with no adapter-specific retry hook.
            acquireRenderSlot(RenderProcess.SLOT) { }
            try { assertEquals(0, RenderProcess.SLOT.availablePermits()) }
            finally { RenderProcess.SLOT.release() }
            assertEquals(1, RenderProcess.SLOT.availablePermits())
        } finally {
            child.complete()
            worker.join(2000)
            assertFalse("The owned fixture worker must finish", worker.isAlive)
            // Restore fixture isolation if the implementation under test failed before cleanup.
            if (RenderProcess.SLOT.availablePermits() == 0) RenderProcess.SLOT.release()
            scratch.deleteRecursively()
        }
    }

    @Test fun completedWaiterThenReportedStartFailureCannotReleaseTwice() {
        val child = ControlledProcess()
        val scratch = scratch()
        val startup = IllegalStateException("fixture completion followed by start failure")
        val adapter = adapter { work ->
            child.complete()
            work.run()
            throw startup
        }
        assertTrue(RenderProcess.SLOT.tryAcquire(2, TimeUnit.SECONDS))
        try {
            val failure = invokeRetirement(adapter, child, scratch)
            assertSame(startup, failure.cause)
            assertFalse(child.isAlive)
            assertFalse(scratch.exists())
            assertEquals("Waiter and fallback share one release identity", 1, RenderProcess.SLOT.availablePermits())
        } finally {
            child.complete()
            if (RenderProcess.SLOT.availablePermits() == 0) RenderProcess.SLOT.release()
            scratch.deleteRecursively()
        }
    }

    private fun adapter(start: (Runnable) -> Unit): NativeDiagramProcess = NativeDiagramProcess(
        RenderProcess.Module(File("build/not-executed-worker"), File("build/not-executed-launcher"), File("build")),
        DiagramBackendIdentity("fixture", "1", 1, 1), start,
    )

    private fun invokeRetirement(adapter: NativeDiagramProcess, child: Process, scratch: File): IOException {
        val retire = NativeDiagramProcess::class.java.getDeclaredMethod("retire", Process::class.java, File::class.java)
        retire.isAccessible = true
        try {
            retire.invoke(adapter, child, scratch)
            throw AssertionError("The failed waiter start must be reported")
        } catch (failure: InvocationTargetException) {
            return failure.cause as? IOException ?: throw AssertionError("Unexpected retirement failure", failure.cause)
        }
    }

    private fun scratch(): File {
        val parent = File("build/test-native-diagram-retirement").toPath()
        Files.createDirectories(parent)
        return Files.createTempDirectory(parent, "owned-").toFile()
    }

    private class ControlledProcess : Process() {
        val waitEntered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        private val terminal = CountDownLatch(1)
        private val output = ByteArrayOutputStream()
        private val input = ByteArrayInputStream(ByteArray(0))
        private val error = ByteArrayInputStream(ByteArray(0))
        fun complete() { terminal.countDown() }
        override fun isAlive(): Boolean = terminal.count != 0L
        override fun waitFor(): Int {
            waitEntered.countDown()
            try { terminal.await() }
            catch (failure: InterruptedException) { interrupted.countDown(); throw failure }
            return 0
        }
        override fun exitValue(): Int {
            if (isAlive) throw IllegalThreadStateException("fixture child is alive")
            return 0
        }
        override fun destroy() = Unit
        override fun destroyForcibly(): Process = this
        override fun getOutputStream() = output
        override fun getInputStream() = input
        override fun getErrorStream() = error
    }
}
