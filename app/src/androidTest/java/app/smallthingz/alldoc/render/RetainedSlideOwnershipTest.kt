package app.smallthingz.alldoc.render

import android.os.CancellationSignal
import android.os.OperationCanceledException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.fonts.DocumentFontStore
import app.smallthingz.alldoc.fonts.DocumentFontInspector
import app.smallthingz.alldoc.engine.OwnedDocumentInput
import app.smallthingz.alldoc.engine.PageRegion
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class RetainedSlideOwnershipTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val region = PageRegion(0f, 0f, 1f, .375f, 1279, 270)
    private fun deadline() = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)

    /** Test decoration of the real process. Its next response read and terminal wait can be gated independently. */
    private class ReadGate(private val child: Process, val scratch: File) : Process() {
        @Volatile var armed = false
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        @Volatile var failRead = false
        @Volatile var stallReap = false
        val reaping = CountDownLatch(1)
        val releaseReap = CountDownLatch(1)
        private val stdout = object : FilterInputStream(child.inputStream) {
            private fun gate() {
                if (!armed) return
                entered.countDown()
                try {
                    if (!resume.await(10, TimeUnit.SECONDS)) throw IOException("Test read gate timed out")
                    if (failRead) throw IOException("Injected broken response")
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("Test response interrupted")
                }
            }
            override fun read(): Int { gate(); return super.read() }
            override fun read(b: ByteArray, off: Int, len: Int): Int { gate(); return super.read(b, off, len) }
        }
        override fun getInputStream(): InputStream = stdout
        override fun getErrorStream() = child.errorStream
        val writesStarted = java.util.concurrent.atomic.AtomicInteger()
        private val stdin = object : java.io.FilterOutputStream(child.outputStream) {
            override fun write(bytes: ByteArray, off: Int, len: Int) {
                writesStarted.incrementAndGet()
                out.write(bytes, off, len)
            }

            override fun write(value: Int) {
                writesStarted.incrementAndGet()
                out.write(value)
            }
        }
        override fun getOutputStream(): java.io.OutputStream = stdin
        override fun isAlive() = child.isAlive
        override fun waitFor(): Int {
            if (stallReap) {
                reaping.countDown()
                releaseReap.await()
            }
            return child.waitFor()
        }
        override fun waitFor(timeout: Long, unit: TimeUnit) = child.waitFor(timeout, unit)
        override fun exitValue() = child.exitValue()
        override fun destroy() { child.destroy(); resume.countDown() }
        override fun destroyForcibly(): Process { child.destroyForcibly(); resume.countDown(); return this }
    }

    private inner class Fixture(managed: Boolean = false) : java.io.Closeable {
        val dir = Files.createTempDirectory(context.cacheDir.toPath(), "pps-owner-").toFile()
        private fun asset(name: String): File = File(dir, name).also { file ->
            context.assets.open("examples/office/" + name).use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
        }
        val input = OwnedDocumentInput(asset("office-guide.pptx"))
        val workbook = asset("office-guide.xlsx")
        val module = DocRenderCore.moduleFor(context)
        val children = CopyOnWriteArrayList<ReadGate>()
        val fonts = if (managed) DocumentFontStore(File(dir, "fonts"), DocumentFontInspector { _, _ ->
            error("Empty inventory")
        }, java.util.concurrent.Executor { it.run() }).acquire {} else null
        private var released = false
        fun releaseCallerHandles() {
            if (released) return
            released = true
            input.release()
            fonts?.close()
        }
        private val stamp = WordReaderStamp(input.file.absolutePath, DocRenderCore.ViewState(0, 1L, input.file.absolutePath),
            Any(), fonts?.generation ?: RetainedSlideProcess.EMPTY_GENERATION,
            DocRenderCore.WordReaderPalette(0xff091018.toInt(), 0xffeee6db.toInt()), OfficeReaderFormat.PPTX)
        val owner = RetainedSlideProcess(module, input, fonts, stamp) { builder ->
            ReadGate(builder.start(), requireNotNull(builder.directory())).also { children.add(it) }
        }
        fun full() = requireNotNull(owner.full(1279, CancellationSignal(), deadline()))
        override fun close() {
            try { owner.close() } finally {
                try {
                    assertTrue("owner close must observe child death", children.none { it.isAlive })
                    assertEquals(1, RenderProcess.SLOT.availablePermits())
                } finally {
                    releaseCallerHandles()
                    try { assertFalse("snapshot still leased after close", input.file.exists()) }
                    finally { dir.deleteRecursively() }
                }
            }
        }
    }

    @Test(timeout = 100_000) fun workbookThenTrimRetiresTheExactChildAndOldTokenCannotRetarget() {
        Fixture().use { f ->
            val first = f.full()
            val firstChild = f.children.single()
            assertTrue(firstChild.isAlive)
            assertEquals(1, RenderProcess.SLOT.availablePermits())
            WorkbookProcess(f.module, f.workbook).use { competing ->
                assertTrue(competing.workbook(CancellationSignal()).sheets.isNotEmpty())
                assertFalse("PPTX must exit before workbook result", firstChild.isAlive)
                val replacement = f.full()
                assertNotSame(first, replacement)
                assertEquals(2, f.children.size)
                val latest = f.children.last()
                assertTrue(latest.isAlive)
                val stale = runCatching { f.owner.detail(first, region, CancellationSignal(), deadline()) }
                assertTrue("old worker identity produced a tile", stale.exceptionOrNull() is RetainedSlideProcess.BaseUnavailable)
                assertEquals(2, f.children.size)
                val tile = f.owner.detail(replacement, region, CancellationSignal(), deadline())
                assertEquals(1279, tile.width)
                assertEquals(270, tile.height)
                RetainedSlideProcess.trim()
                assertFalse(latest.isAlive)
                assertEquals(1, RenderProcess.SLOT.availablePermits())
                assertTrue(competing.workbook(CancellationSignal()).sheets.isNotEmpty())
            }
        }
    }

    @Test(timeout = 100_000) fun managedFrameReportsMatchFreshWorkersAndLeasesOutliveCallerHandles() {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "pps-fonts-").toFile()
        val file = File(root, "office-guide.pptx")
        val source = OwnedDocumentInput(file)
        val fonts = DocumentFontStore(File(root, "fonts"), DocumentFontInspector { _, _ ->
            error("An empty managed inventory does not inspect a font file")
        }, java.util.concurrent.Executor { it.run() }).acquire {}
        var callerReleased = false
        try {
            context.assets.open("examples/office/office-guide.pptx").use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            DocRenderCore.configure(context)
            val stamp = WordReaderStamp(file.absolutePath, DocRenderCore.ViewState(0, 9L, file.absolutePath),
                Any(), fonts.generation, DocRenderCore.WordReaderPalette(0xff091018.toInt(), 0xffeee6db.toInt()),
                OfficeReaderFormat.PPTX)
            val (cold, coldBase) = DocRenderCore.renderWordReader(stamp, 1279, null, null, fonts, DocRenderCore.Check { false })
            val (coldTile, _) = DocRenderCore.renderWordReader(stamp, 0, region, coldBase, fonts, DocRenderCore.Check { false })
            assertTrue(coldBase.context.semanticApplied)
            assertTrue(requireNotNull(cold.fontUsage).observations.isNotEmpty())
            val child = RetainedSlideProcess(DocRenderCore.moduleFor(context), source, fonts, stamp)
            child.use { owner ->
                val full = requireNotNull(owner.full(1279, CancellationSignal(), deadline()))
                assertEquals(cold.fontUsage, full.page.fontUsage)
                source.release()
                fonts.close()
                callerReleased = true
                assertTrue(file.isFile && fonts.manifest.isFile)
                repeat(2) {
                    val warm = owner.detail(full, region, CancellationSignal(), deadline())
                    assertEquals(requireNotNull(coldTile.fontUsage), warm.fontUsage)
                    val expectedBytes = coldTile.copyBytes()
                    val actualBytes = warm.copyBytes()
                    val expected = requireNotNull(android.graphics.BitmapFactory.decodeByteArray(expectedBytes, 0, expectedBytes.size))
                    try {
                        val actual = requireNotNull(android.graphics.BitmapFactory.decodeByteArray(actualBytes, 0, actualBytes.size))
                        try { assertTrue("warm tile pixels", expected.sameAs(actual)) } finally { actual.recycle() }
                    } finally { expected.recycle() }
                }
            }
            assertFalse(file.exists())
            assertFalse(fonts.directory.exists())
        } finally {
            if (!callerReleased) { source.release(); fonts.close() }
            root.deleteRecursively()
        }
    }

    @Test(timeout = 75_000) fun cancelDuringDetailReadProducesNoResultAndReapsBeforeNextExchange() {
        Fixture().use { f ->
            val base = f.full()
            val child = f.children.single()
            child.armed = true
            child.stallReap = true
            val pool = Executors.newSingleThreadExecutor()
            val signal = CancellationSignal()
            try {
                val result = pool.submit(Callable {
                    runCatching { f.owner.detail(base, region, signal, deadline()) }
                })
                assertTrue("Did not reach detail response", child.entered.await(5, TimeUnit.SECONDS))
                signal.cancel()
                assertTrue(child.reaping.await(5, TimeUnit.SECONDS))
                val error = result.get(2, TimeUnit.SECONDS).exceptionOrNull()
                assertTrue("Cancellation must not return a page or decline: " + error,
                    error is OperationCanceledException || error is InterruptedIOException)
                assertEquals(0, RenderProcess.SLOT.availablePermits())
                child.releaseReap.countDown()
                assertTrue(RenderProcess.SLOT.tryAcquire(5, TimeUnit.SECONDS))
                try { assertFalse(child.isAlive) } finally { RenderProcess.SLOT.release() }
                assertEquals(1, RenderProcess.SLOT.availablePermits())
                assertEquals(1, f.children.size)
                assertNotSame(base, f.full())
                assertEquals(2, f.children.size)
            } finally {
                child.releaseReap.countDown()
                child.resume.countDown()
                signal.cancel()
                pool.shutdownNow()
            }
        }
    }

    @Test(timeout = 75_000) fun cancelledCallerReturnsWhileReaperKeepsPermitAndLastLeases() =
        checkStalledReap(cancel = true)

    @Test(timeout = 75_000) fun deadlineReturnsWhileReaperKeepsPermitAndLastLeases() =
        checkStalledReap(cancel = false)

    private fun checkStalledReap(cancel: Boolean) {
        Fixture(managed = true).use { f ->
            val base = f.full()
            val child = f.children.single()
            val fonts = requireNotNull(f.fonts)
            val signal = CancellationSignal()
            val caller = Executors.newSingleThreadExecutor()
            try {
                child.armed = true
                child.stallReap = true
                child.failRead = true
                f.releaseCallerHandles()
                val until = if (cancel) deadline() else System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
                val result = caller.submit(Callable {
                    runCatching { f.owner.detail(base, region, signal, until) }
                })
                assertTrue(child.entered.await(2, TimeUnit.SECONDS))
                child.resume.countDown()
                assertTrue("Transaction must reach terminal wait", child.reaping.await(2, TimeUnit.SECONDS))
                assertFalse("Caller completed before cancellation or deadline", result.isDone)
                if (cancel) signal.cancel()
                val error = result.get(if (cancel) 2L else 5L, TimeUnit.SECONDS).exceptionOrNull()
                if (cancel) {
                    assertTrue(error is OperationCanceledException || error is InterruptedIOException)
                } else {
                    assertTrue(error is IOException && error.message == "Slide worker timed out")
                    assertTrue(System.nanoTime() >= until)
                }
                assertEquals(1L, child.releaseReap.count)
                assertEquals(0, RenderProcess.SLOT.availablePermits())
                assertTrue(f.input.file.isFile)
                assertTrue(fonts.manifest.isFile)
                child.releaseReap.countDown()
                assertTrue(RenderProcess.SLOT.tryAcquire(5, TimeUnit.SECONDS))
                try {
                    assertFalse(child.isAlive)
                    assertFalse(f.input.file.exists())
                    assertFalse(fonts.directory.exists())
                    assertEquals(1, f.children.size)
                } finally { RenderProcess.SLOT.release() }
            } finally {
                child.releaseReap.countDown()
                child.resume.countDown()
                signal.cancel()
                caller.shutdownNow()
            }
        }
    }

    @Test(timeout = 75_000) fun alreadyExitedResidentRequiresNewFullBeforeDetail() {
        Fixture().use { f ->
            val old = f.full()
            val first = f.children.single()
            val writes = first.writesStarted.get()
            first.destroyForcibly()
            assertTrue(first.waitFor(3, TimeUnit.SECONDS))
            // Prove the host still holds this exact dead worker when detail is requested.
            val resident = RetainedSlideProcess::class.java.getDeclaredField("resident")
                .apply { isAccessible = true }.get(null)
            val worker = requireNotNull(resident)
            assertSame(first, worker.javaClass.getDeclaredField("child").apply { isAccessible = true }.get(worker))
            assertThrows(RetainedSlideProcess.BaseUnavailable::class.java) {
                f.owner.detail(old, region, CancellationSignal(), deadline())
            }
            assertEquals(1, f.children.size)
            assertEquals("No detail write against the dead child", writes, first.writesStarted.get())
            val replacement = f.full()
            assertNotSame(old, replacement)
            assertEquals(2, f.children.size)
            assertEquals(region.width, f.owner.detail(replacement, region, CancellationSignal(), deadline()).width)
        }
    }

    @Test(timeout = 75_000) fun replacementDeadlineCannotLaunchAfterIncumbentReap() {
        Fixture(managed = true).use { original ->
            Fixture().use { replacement ->
                original.full()
                val old = original.children.single()
                val fonts = requireNotNull(original.fonts)
                original.releaseCallerHandles()
                old.stallReap = true
                val caller = Executors.newSingleThreadExecutor()
                try {
                    val result = caller.submit(Callable {
                        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
                        runCatching { replacement.owner.full(1279, CancellationSignal(), until) }
                    })
                    assertTrue(old.reaping.await(2, TimeUnit.SECONDS))
                    assertFalse(result.isDone)
                    val error = result.get(5, TimeUnit.SECONDS).exceptionOrNull()
                    assertTrue(error is IOException && error.message == "Slide worker timed out")
                    assertTrue(replacement.children.isEmpty())
                    assertEquals(0, RenderProcess.SLOT.availablePermits())
                    assertTrue(old.scratch.isDirectory && original.input.file.isFile && fonts.manifest.isFile)
                    old.releaseReap.countDown()
                    assertTrue(RenderProcess.SLOT.tryAcquire(5, TimeUnit.SECONDS))
                    try {
                        assertFalse(old.isAlive)
                        assertFalse(old.scratch.exists())
                        assertFalse(original.input.file.exists())
                        assertFalse(fonts.directory.exists())
                        assertTrue("Abandoned request launched after reap", replacement.children.isEmpty())
                    } finally { RenderProcess.SLOT.release() }
                    replacement.full()
                    assertEquals(1, replacement.children.size)
                } finally {
                    old.releaseReap.countDown()
                    caller.shutdownNow()
                }
            }
        }
    }

    @Test(timeout = 45_000) fun queuedCancelCannotLaunchOrReleaseTheCompetingPermit() {
        Fixture().use { f ->
            val signal = CancellationSignal()
            val pool = Executors.newSingleThreadExecutor()
            assertTrue(RenderProcess.SLOT.tryAcquire(5, TimeUnit.SECONDS))
            try {
                val entered = CountDownLatch(1)
                val result = pool.submit(Callable {
                    entered.countDown()
                    runCatching { f.owner.full(1279, signal, deadline()) }
                })
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                val stop = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                var queued = RenderProcess.SLOT.hasQueuedThreads()
                while (!queued && System.nanoTime() < stop) {
                    Thread.sleep(1)
                    queued = RenderProcess.SLOT.hasQueuedThreads()
                }
                assertTrue(queued)
                signal.cancel()
                val error = result.get(5, TimeUnit.SECONDS).exceptionOrNull()
                assertTrue(error is OperationCanceledException || error is InterruptedIOException)
                assertTrue(f.children.isEmpty())
                assertEquals(0, RenderProcess.SLOT.availablePermits())
            } finally {
                RenderProcess.SLOT.release()
                signal.cancel()
                pool.shutdownNow()
            }
        }
    }
}
