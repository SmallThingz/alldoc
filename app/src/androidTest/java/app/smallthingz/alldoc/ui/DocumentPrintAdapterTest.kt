package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import android.graphics.pdf.PdfRenderer
import android.os.CancellationSignal
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.AllDocLayoutResultCallback
import android.print.AllDocWriteResultCallback
import android.print.PrintDocumentInfo
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.engine.MarkdownSession
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.ContinuousPageLimitException
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DocumentPrintAdapterTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val attributes = PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A4)
        .setResolution(PrintAttributes.Resolution("test", "Test", 300, 300))
        .setMinMargins(PrintAttributes.Margins.NO_MARGINS).setColorMode(PrintAttributes.COLOR_MODE_COLOR).build()

    @androidx.test.filters.SdkSuppress(minSdkVersion = 35)
    @Test fun openedWordDocumentPrintsAnAuthoredWordSelectableAtItsPrintedPosition() {
        val context = instrumentation.targetContext
        app.smallthingz.alldoc.render.DocRenderCore.configure(context)
        val docx = File.createTempFile("word-print-", ".docx", context.cacheDir)
        val pdf = File.createTempFile("word-print-", ".pdf", context.cacheDir)
        try {
            val xml = """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:rPr><w:rFonts w:ascii="Source Sans 3" w:hAnsi="Source Sans 3"/></w:rPr><w:t>Reader guide</w:t></w:r></w:p></w:body></w:document>"""
            java.util.zip.ZipInputStream(instrumentation.context.assets.open("office/sample.docx")).use { input ->
                java.util.zip.ZipOutputStream(docx.outputStream()).use { output ->
                    while (true) {
                        val entry = input.nextEntry ?: break
                        output.putNextEntry(java.util.zip.ZipEntry(entry.name))
                        if (entry.name == "word/document.xml") output.write(xml.toByteArray()) else input.copyTo(output)
                        output.closeEntry()
                    }
                }
            }
            app.smallthingz.alldoc.engine.DocumentEngine.open(context,
                ParcelFileDescriptor.open(docx, ParcelFileDescriptor.MODE_READ_ONLY), "fixture.docx",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document", CancellationSignal()).use { session ->
                val released = CountDownLatch(1)
                val adapter = DocumentPrintAdapter(session, "Word print", { released.countDown() })
                try {
                    layout(adapter, 1)
                    val done = CountDownLatch(1)
                    val success = AtomicInteger()
                    instrumentation.runOnMainSync {
                        adapter.onWrite(arrayOf(PageRange(0, 0)), ParcelFileDescriptor.open(pdf,
                            ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE),
                            CancellationSignal(), object : AllDocWriteResultCallback() {
                                override fun onWriteFinished(pages: Array<out PageRange>) { success.incrementAndGet(); done.countDown() }
                                override fun onWriteFailed(error: CharSequence?) { done.countDown() }
                                override fun onWriteCancelled() { done.countDown() }
                            })
                    }
                    assertTrue(done.await(20, TimeUnit.SECONDS)); assertEquals(1, success.get())
                    PdfRenderer(ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY)).use { renderer ->
                        renderer.openPage(0).use { page ->
                            assertTrue(page.textContents.any { "Reader" in it.text })
                            val box = page.searchText("Reader").single().bounds.first()
                            val point = android.graphics.pdf.models.selection.SelectionBoundary(
                                android.graphics.Point(box.centerX().toInt(), box.centerY().toInt()))
                            val selected = requireNotNull(page.selectContent(point, point))
                            assertEquals("Reader", selected.selectedTextContents.joinToString("") { it.text }.trim())
                        }
                    }
                } finally {
                    instrumentation.runOnMainSync { adapter.onFinish(); adapter.abort() }
                    assertTrue(released.await(5, TimeUnit.SECONDS))
                }
            }
        } finally { docx.delete(); pdf.delete() }
    }

    @Test fun selectedPagesProduceReadablePdfWithOriginalColorsAndWhiteAlpha() {
        val rendered = mutableListOf<Int>()
        val recycled = mutableListOf<Bitmap>()
        val session = object : StubSession() {
            override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
                assertNotSame(Looper.getMainLooper(), Looper.myLooper())
                assertEquals(ReadingMode.ORIGINAL, settings.mode)
                assertEquals(1600, width)
                rendered.add(index)
                return Bitmap.createBitmap(32, 64, Bitmap.Config.ARGB_8888).also { bitmap ->
                    bitmap.eraseColor(if (index == 1) Color.RED else Color.BLUE)
                    for (y in 0..15) for (x in 0..31) bitmap.setPixel(x, y, Color.TRANSPARENT)
                    recycled.add(bitmap)
                }
            }
        }
        val releases = AtomicInteger()
        val released = CountDownLatch(1)
        val adapter = DocumentPrintAdapter(session, "Test ) /Title (", { releases.incrementAndGet(); released.countDown() })
        val file = File.createTempFile("print-test-", ".pdf", instrumentation.targetContext.cacheDir)
        try {
            layout(adapter)
            val result = CountDownLatch(1)
            val failure = AtomicReference<String?>()
            val ranges = AtomicReference<Array<out PageRange>?>()
            instrumentation.runOnMainSync {
                adapter.onWrite(arrayOf(PageRange(3, 3), PageRange(1, 1), PageRange(1, 1)),
                    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE),
                    CancellationSignal(), object : AllDocWriteResultCallback() {
                        override fun onWriteFinished(pages: Array<out PageRange>) { ranges.set(pages); result.countDown() }
                        override fun onWriteFailed(error: CharSequence?) { failure.set(error?.toString()); result.countDown() }
                        override fun onWriteCancelled() { failure.set("Cancelled"); result.countDown() }
                    })
            }
            assertTrue(result.await(15, TimeUnit.SECONDS))
            assertNull(failure.get())
            assertEquals(listOf(1, 3), rendered)
            assertArrayEquals(arrayOf(PageRange(1, 1), PageRange(3, 3)), ranges.get())
            assertTrue(recycled.all { it.isRecycled })
            PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)).use { pdf ->
                assertEquals(2, pdf.pageCount)
                for (index in 0 until pdf.pageCount) pdf.openPage(index).use { page ->
                    val output = Bitmap.createBitmap(200, 282, Bitmap.Config.ARGB_8888)
                    try {
                        output.eraseColor(Color.WHITE)
                        page.render(output, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        assertEquals(Color.WHITE, output.getPixel(100, 40))
                        assertEquals(if (index == 0) Color.RED else Color.BLUE, output.getPixel(100, 200))
                    } finally { output.recycle() }
                }
            }
        } finally {
            instrumentation.runOnMainSync { adapter.onFinish(); adapter.abort() }
            assertTrue(released.await(5, TimeUnit.SECONDS))
            assertEquals(1, releases.get())
            file.delete()
        }
    }

    @Test fun finishCancelsActivePrintBeforeReleasingItsSession() {
        val entered = CountDownLatch(1)
        val leave = CountDownLatch(1)
        val release = CountDownLatch(1)
        val releases = AtomicInteger()
        val callbacks = AtomicInteger()
        val cancelled = CountDownLatch(1)
        val session = object : StubSession() {
            override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
                entered.countDown()
                check(leave.await(10, TimeUnit.SECONDS))
                signal.throwIfCanceled()
                error("Canceled printing kept rendering")
            }
        }
        val adapter = DocumentPrintAdapter(session, "Cancellation", { releases.incrementAndGet(); release.countDown() })
        val file = File.createTempFile("print-cancel-", ".pdf", instrumentation.targetContext.cacheDir)
        try {
            layout(adapter)
            instrumentation.runOnMainSync {
                adapter.onWrite(arrayOf(PageRange.ALL_PAGES),
                    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE),
                    CancellationSignal(), object : AllDocWriteResultCallback() {
                        override fun onWriteCancelled() { callbacks.incrementAndGet(); cancelled.countDown() }
                        override fun onWriteFinished(pages: Array<out PageRange>) { callbacks.addAndGet(100); cancelled.countDown() }
                        override fun onWriteFailed(error: CharSequence?) { callbacks.addAndGet(100); cancelled.countDown() }
                    })
            }
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            instrumentation.runOnMainSync { adapter.onFinish(); adapter.abort() }
            assertEquals(1L, release.count)
            leave.countDown()
            assertTrue(cancelled.await(5, TimeUnit.SECONDS))
            assertTrue(release.await(5, TimeUnit.SECONDS))
            assertEquals(1, callbacks.get())
            assertEquals(1, releases.get())
        } finally { leave.countDown(); instrumentation.runOnMainSync { adapter.abort() }; file.delete() }
    }


    @Test fun abortDrainsQueuedWriteCleanupOnTheWorker() {
        val entered = CountDownLatch(1)
        val leave = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val released = CountDownLatch(1)
        val releases = AtomicInteger()
        val callbacks = AtomicInteger()
        val closes = AtomicInteger()
        val closeThread = AtomicReference<Thread>()
        val failure = AtomicReference<String?>()
        val adapter = DocumentPrintAdapter(StubSession(), "Queued cancellation", { releases.incrementAndGet(); released.countDown() })
        val file = File.createTempFile("print-queued-", ".pdf", instrumentation.targetContext.cacheDir)
        val destination = object : ParcelFileDescriptor(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY)) {
            override fun close() {
                closes.incrementAndGet()
                closeThread.set(Thread.currentThread())
                super.close()
            }
        }
        try {
            layout(adapter)
            // Hold the worker at a scheduling fence without overlapping framework write calls.
            val field = DocumentPrintAdapter::class.java.getDeclaredField("worker").apply { isAccessible = true }
            (field.get(adapter) as ThreadPoolExecutor).execute {
                entered.countDown()
                check(leave.await(10, TimeUnit.SECONDS))
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            instrumentation.runOnMainSync {
                adapter.onWrite(arrayOf(PageRange(0, 0)), destination, CancellationSignal(), object : AllDocWriteResultCallback() {
                    override fun onWriteCancelled() { callbacks.incrementAndGet(); completed.countDown() }
                    override fun onWriteFinished(pages: Array<out PageRange>) { failure.set("Unexpected success"); completed.countDown() }
                    override fun onWriteFailed(error: CharSequence?) { failure.set(error?.toString() ?: "Failed"); completed.countDown() }
                })
                adapter.abort()
            }
            assertEquals("Queued cleanup waits for its worker", 0, closes.get())
            assertEquals(1L, released.count)
            leave.countDown()
            assertTrue(completed.await(5, TimeUnit.SECONDS))
            assertTrue(released.await(5, TimeUnit.SECONDS))
            assertNull(failure.get())
            assertEquals(1, callbacks.get())
            assertEquals(1, closes.get())
            assertNotSame(Looper.getMainLooper().thread, closeThread.get())
            assertFalse(destination.fileDescriptor.valid())
            assertEquals(1, releases.get())
        } finally {
            leave.countDown()
            instrumentation.runOnMainSync { adapter.abort() }
            released.await(5, TimeUnit.SECONDS)
            if (destination.fileDescriptor.valid()) destination.close()
            file.delete()
        }
    }

    @Test fun refusedAndRemovedWritesCloseOffMainBeforeTheirTerminalCallbacks() {
        for (branch in listOf("removed", "finished", "rejected")) {
            val entered = CountDownLatch(1)
            val leave = CountDownLatch(1)
            val completed = CountDownLatch(1)
            val replacementDone = CountDownLatch(1)
            val released = CountDownLatch(1)
            val closes = AtomicInteger()
            val callbacks = AtomicInteger()
            val releases = AtomicInteger()
            val replacementCallbacks = AtomicInteger()
            val sequence = AtomicInteger()
            val closeOrder = AtomicInteger()
            val terminalOrder = AtomicInteger()
            val releaseOrder = AtomicInteger()
            val closedAtTerminal = AtomicReference<Boolean>()
            val closeThread = AtomicReference<Thread>()
            val callbackThread = AtomicReference<Thread>()
            val outcome = AtomicReference<String>()
            val replacementOutcome = AtomicReference<String>()
            val file = File.createTempFile("print-refused-", ".pdf", instrumentation.targetContext.cacheDir)
            val destination = object : ParcelFileDescriptor(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY)) {
                override fun close() {
                    closes.incrementAndGet()
                    closeThread.set(Thread.currentThread())
                    try { super.close() } finally { closeOrder.set(sequence.incrementAndGet()) }
                }
            }
            val adapter = DocumentPrintAdapter(StubSession(), "Completion $branch", {
                releases.incrementAndGet(); releaseOrder.set(sequence.incrementAndGet()); released.countDown()
            })
            fun terminal(value: String) {
                outcome.set(value); callbacks.incrementAndGet()
                callbackThread.set(Thread.currentThread())
                closedAtTerminal.set(!destination.fileDescriptor.valid())
                terminalOrder.set(sequence.incrementAndGet()); completed.countDown()
            }
            val callback = object : AllDocWriteResultCallback() {
                override fun onWriteCancelled() = terminal("cancelled")
                override fun onWriteFinished(pages: Array<out PageRange>) = terminal("finished")
                override fun onWriteFailed(error: CharSequence?) = terminal("failed: $error")
            }
            var failure: Throwable? = null
            try {
                layout(adapter)
                val field = DocumentPrintAdapter::class.java.getDeclaredField("worker").apply { isAccessible = true }
                val worker = field.get(adapter) as ThreadPoolExecutor
                if (branch == "removed") {
                    worker.execute { entered.countDown(); leave.await() }
                    entered.await()
                } else if (branch == "finished") {
                    instrumentation.runOnMainSync { adapter.onFinish() }
                    released.await()
                } else worker.shutdown()
                instrumentation.runOnMainSync {
                    adapter.onWrite(arrayOf(PageRange(0, 0)), destination, CancellationSignal(), callback)
                    if (branch == "removed") {
                        // Defensive replacement stress; ordinary framework callbacks are serialized.
                        adapter.onLayout(attributes, attributes, CancellationSignal(), object : AllDocLayoutResultCallback() {
                            private fun complete(value: String) {
                                replacementOutcome.set(value); replacementCallbacks.incrementAndGet(); replacementDone.countDown()
                            }
                            override fun onLayoutCancelled() = complete("cancelled")
                            override fun onLayoutFinished(info: PrintDocumentInfo, changed: Boolean) = complete("finished")
                            override fun onLayoutFailed(error: CharSequence?) = complete("failed: $error")
                        }, null)
                    }
                }
                completed.await()
                assertEquals(if (branch == "rejected") "failed: Couldn’t print this document." else "cancelled", outcome.get())
                assertEquals(1, callbacks.get()); assertEquals(1, closes.get())
                assertEquals(true, closedAtTerminal.get())
                assertFalse(destination.fileDescriptor.valid())
                assertNotSame(Looper.getMainLooper().thread, closeThread.get())
                assertSame(Looper.getMainLooper().thread, callbackThread.get())
                assertTrue(closeOrder.get() < terminalOrder.get())
                if (branch == "removed") {
                    assertEquals("Independent completion must finish while the render worker remains fenced", 1L, leave.count)
                    assertEquals(1L, replacementDone.count)
                }
                if (branch != "finished") assertEquals(0, releases.get())
                instrumentation.runOnMainSync { adapter.onFinish() }
                leave.countDown()
                if (branch == "removed") {
                    replacementDone.await()
                    assertEquals("cancelled", replacementOutcome.get())
                    assertEquals(1, replacementCallbacks.get())
                }
                released.await()
                assertEquals(1, releases.get())
                if (branch == "finished") assertTrue(releaseOrder.get() < closeOrder.get())
                else assertTrue(terminalOrder.get() < releaseOrder.get())
            } catch (caught: Throwable) { failure = caught }
            finally {
                leave.countDown()
                fun cleanup(action: () -> Unit) {
                    try { action() } catch (caught: Throwable) {
                        val first = failure
                        if (first == null) failure = caught else if (first !== caught) first.addSuppressed(caught)
                    }
                }
                cleanup { instrumentation.runOnMainSync { adapter.abort() } }
                cleanup { released.await() }
                cleanup { if (destination.fileDescriptor.valid()) destination.close() }
                cleanup { if (file.exists()) check(file.delete()) }
            }
            failure?.let { throw it }
        }
    }

    @Test fun primaryPrintFailureSurvivesDestinationCleanupFailure() {
        val primary = ContinuousPageLimitException()
        val closeFailure = IOException("Synthetic destination close failure")
        val completed = CountDownLatch(1)
        val released = CountDownLatch(1)
        val closes = AtomicInteger()
        val callbacks = AtomicInteger()
        val releases = AtomicInteger()
        val sequence = AtomicInteger()
        val closeOrder = AtomicInteger()
        val terminalOrder = AtomicInteger()
        val releaseOrder = AtomicInteger()
        val closeThread = AtomicReference<Thread>()
        val callbackThread = AtomicReference<Thread>()
        val closedAtTerminal = AtomicReference<Boolean>()
        val outcome = AtomicReference<String>()
        val session = object : StubSession() {
            override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap = throw primary
        }
        val file = File.createTempFile("print-primary-", ".pdf", instrumentation.targetContext.cacheDir)
        val destination = object : ParcelFileDescriptor(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY)) {
            override fun close() {
                closes.incrementAndGet(); closeThread.set(Thread.currentThread())
                super.close()
                closeOrder.set(sequence.incrementAndGet())
                throw closeFailure
            }
        }
        val adapter = DocumentPrintAdapter(session, "Primary failure", {
            releases.incrementAndGet(); releaseOrder.set(sequence.incrementAndGet()); released.countDown()
        })
        fun terminal(value: String) {
            outcome.set(value); callbacks.incrementAndGet()
            callbackThread.set(Thread.currentThread())
            closedAtTerminal.set(!destination.fileDescriptor.valid())
            terminalOrder.set(sequence.incrementAndGet()); completed.countDown()
        }
        var failure: Throwable? = null
        try {
            layout(adapter)
            instrumentation.runOnMainSync {
                adapter.onWrite(arrayOf(PageRange(0, 0)), destination, CancellationSignal(), object : AllDocWriteResultCallback() {
                    override fun onWriteFailed(error: CharSequence?) = terminal(error?.toString().orEmpty())
                    override fun onWriteFinished(pages: Array<out PageRange>) = terminal("Unexpected success")
                    override fun onWriteCancelled() = terminal("Unexpected cancellation")
                })
            }
            completed.await()
            assertEquals(primary.message, outcome.get())
            assertArrayEquals(arrayOf<Throwable>(closeFailure), primary.suppressed)
            assertEquals(1, closes.get()); assertEquals(1, callbacks.get())
            assertEquals(true, closedAtTerminal.get())
            assertNotSame(Looper.getMainLooper().thread, closeThread.get())
            assertSame(Looper.getMainLooper().thread, callbackThread.get())
            assertTrue(closeOrder.get() < terminalOrder.get())
            assertEquals(0, releases.get())
            instrumentation.runOnMainSync { adapter.onFinish() }
            released.await()
            assertEquals(1, releases.get())
            assertTrue(terminalOrder.get() < releaseOrder.get())
        } catch (caught: Throwable) { failure = caught }
        finally {
            fun cleanup(action: () -> Unit) {
                try { action() } catch (caught: Throwable) {
                    val first = failure
                    if (first == null) failure = caught else if (first !== caught) first.addSuppressed(caught)
                }
            }
            cleanup { instrumentation.runOnMainSync { adapter.abort() } }
            cleanup { released.await() }
            cleanup { if (destination.fileDescriptor.valid()) destination.close() }
            cleanup { if (file.exists()) check(file.delete()) }
        }
        failure?.let { throw it }
    }

    @Test fun finishCancelsCompletionAlreadyPostedToTheMainQueue() {
        val entered = CountDownLatch(1)
        val drained = CountDownLatch(1)
        val done = CountDownLatch(1)
        val release = CountDownLatch(1)
        val callbacks = AtomicInteger()
        val session = object : StubSession() {
            override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
                entered.countDown()
                return Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            }
        }
        val adapter = DocumentPrintAdapter(session, "Queued completion", { release.countDown() })
        val file = File.createTempFile("print-main-", ".pdf", instrumentation.targetContext.cacheDir)
        try {
            layout(adapter)
            instrumentation.runOnMainSync {
                adapter.onWrite(arrayOf(PageRange(0, 0)),
                    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE),
                    CancellationSignal(), object : AllDocWriteResultCallback() {
                        override fun onWriteCancelled() { callbacks.incrementAndGet(); done.countDown() }
                        override fun onWriteFinished(pages: Array<out PageRange>) { callbacks.addAndGet(100); done.countDown() }
                        override fun onWriteFailed(error: CharSequence?) { callbacks.addAndGet(100); done.countDown() }
                    })
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                // Queue a fence behind the writer while main delivery is deliberately blocked.
                val field = DocumentPrintAdapter::class.java.getDeclaredField("worker").apply { isAccessible = true }
                (field.get(adapter) as ThreadPoolExecutor).execute { drained.countDown() }
                assertTrue(drained.await(5, TimeUnit.SECONDS))
                adapter.abort()
                assertEquals(1L, release.count)
            }
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertTrue(release.await(5, TimeUnit.SECONDS))
            assertEquals(1, callbacks.get())
        } finally { instrumentation.runOnMainSync { adapter.abort() }; file.delete() }
    }

    @Test fun cancelledLayoutAlreadyQueuedForMainKeepsTheAcceptedLayout() {
        val entered = CountDownLatch(1)
        val drained = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val released = CountDownLatch(1)
        val outcomes = mutableListOf<String>()
        val replacementSignal = CancellationSignal()
        val session = object : StubSession() {
            override fun printInfo(signal: CancellationSignal): DocumentInfo {
                if (signal === replacementSignal) entered.countDown()
                return super.printInfo(signal)
            }
        }
        val adapter = DocumentPrintAdapter(session, "Queued layout", { released.countDown() })
        val layoutField = DocumentPrintAdapter::class.java.getDeclaredField("layout").apply { isAccessible = true }
        val workerField = DocumentPrintAdapter::class.java.getDeclaredField("worker").apply { isAccessible = true }
        val worker = workerField.get(adapter) as ThreadPoolExecutor
        val nextAttributes = PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.NA_LETTER)
            .setColorMode(PrintAttributes.COLOR_MODE_MONOCHROME).build()
        try {
            layout(adapter)
            val acceptedLayout = requireNotNull(layoutField.get(adapter))
            instrumentation.runOnMainSync {
                adapter.onLayout(attributes, nextAttributes, replacementSignal, object : AllDocLayoutResultCallback() {
                    private fun complete(outcome: String) {
                        outcomes.add(outcome)
                        completed.countDown()
                    }

                    override fun onLayoutCancelled() = complete("cancelled")
                    override fun onLayoutFinished(info: PrintDocumentInfo, changed: Boolean) = complete("finished")
                    override fun onLayoutFailed(error: CharSequence?) = complete("failed")
                }, null)
                assertTrue("Replacement layout did not leave the worker queue", entered.await(5, TimeUnit.SECONDS))
                // The single worker posts delivery before reaching this fence. Main is still blocked here.
                worker.execute { drained.countDown() }
                assertTrue(drained.await(5, TimeUnit.SECONDS))
                replacementSignal.cancel()
            }
            assertTrue(completed.await(5, TimeUnit.SECONDS))
            instrumentation.runOnMainSync {
                assertEquals(listOf("cancelled"), outcomes)
                assertSame(acceptedLayout, layoutField.get(adapter))
            }
        } finally {
            instrumentation.runOnMainSync { adapter.abort() }
            assertTrue(released.await(5, TimeUnit.SECONDS))
        }
    }

    @Test fun cancellationUnblocksAnUnreadOutputPipe() {
        val released = CountDownLatch(1)
        val callbacks = AtomicInteger()
        val done = CountDownLatch(1)
        val signal = CancellationSignal()
        val session = object : StubSession() {
            override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
                val random = java.util.Random(17)
                val pixels = IntArray(512 * 512) { random.nextInt() or 0xff000000.toInt() }
                return Bitmap.createBitmap(pixels, 512, 512, Bitmap.Config.ARGB_8888)
            }
        }
        val adapter = DocumentPrintAdapter(session, "Pipe", { released.countDown() })
        val pipe = ParcelFileDescriptor.createPipe()
        try {
            layout(adapter)
            instrumentation.runOnMainSync {
                adapter.onWrite(arrayOf(PageRange(0, 0)), pipe[1], signal, object : AllDocWriteResultCallback() {
                    override fun onWriteCancelled() { callbacks.incrementAndGet(); done.countDown() }
                    override fun onWriteFinished(pages: Array<out PageRange>) { callbacks.addAndGet(100); done.countDown() }
                    override fun onWriteFailed(error: CharSequence?) { callbacks.addAndGet(100); done.countDown() }
                })
            }
            val poll = StructPollfd().apply { fd = pipe[0].fileDescriptor; events = OsConstants.POLLIN.toShort() }
            assertTrue("Print writer did not reach the pipe", Os.poll(arrayOf(poll), 10_000) > 0)
            assertFalse(done.await(150, TimeUnit.MILLISECONDS))
            signal.cancel()
            assertTrue("Cancellation remained blocked on output", done.await(5, TimeUnit.SECONDS))
            assertEquals(1, callbacks.get())
        } finally {
            signal.cancel()
            instrumentation.runOnMainSync { adapter.abort() }
            assertTrue(released.await(5, TimeUnit.SECONDS))
            pipe[0].close()
            pipe[1].close()
        }
    }

    @Test fun oversizedMarkdownReportsItsPrintLimitWhileOtherFailuresStayPrivate() {
        val flow = MarkdownDocument.parse((1..2000).joinToString("\n\n") {
            "Paragraph $it: continuous Markdown remains available without artificial page breaks."
        })
        val glyph = "👩‍💻"
        val native = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 20f; typeface = Typeface.MONOSPACE }
        assertTrue("fixture exceeds every dense 32-column allocation", native.measureText(glyph) > 19f)
        val header = List(32) { "MMMM" }.joinToString(" | ", "| ", " |")
        val divider = List(32) { "---" }.joinToString(" | ", "| ", " |")
        val row = List(32) { glyph }.joinToString(" | ", "| ", " |")
        val table = MarkdownDocument.parse("$header\n$divider\n$row")
        assertFalse(table.truncated)
        val sessions = listOf(
            MarkdownSession("dense-table.md", "text/markdown", table.toDocument(), CancellationSignal()) to
                "This table exceeds its image layout limit. Export text or JSON instead.",
            MarkdownSession("long.md", "text/markdown", flow.toDocument(), CancellationSignal()) to
                "This continuous document is too tall for one image or printed page. Export text or JSON instead.",
            object : StubSession() {
                override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
                    throw IOException("Private provider path and renderer implementation details")
                override fun close() { }
            } to "Couldn’t print this document.",
        )
        for ((session, expected) in sessions) session.use {
            val releases = AtomicInteger()
            val released = CountDownLatch(1)
            val adapter = DocumentPrintAdapter(session, "Print fixture", { releases.incrementAndGet(); released.countDown() })
            val file = File.createTempFile("print-limit-", ".pdf", instrumentation.targetContext.cacheDir)
            try {
                layout(adapter, session.info.pageCount)
                val done = CountDownLatch(1)
                val callbacks = AtomicInteger()
                val failure = AtomicReference<String?>()
                val destination = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE)
                instrumentation.runOnMainSync {
                    adapter.onWrite(arrayOf(PageRange(0, 0)), destination, CancellationSignal(), object : AllDocWriteResultCallback() {
                        override fun onWriteFailed(error: CharSequence?) { failure.set(error?.toString()); callbacks.incrementAndGet(); done.countDown() }
                        override fun onWriteFinished(pages: Array<out PageRange>) { failure.set("Unexpected success"); callbacks.incrementAndGet(); done.countDown() }
                        override fun onWriteCancelled() { failure.set("Unexpected cancellation"); callbacks.incrementAndGet(); done.countDown() }
                    })
                }
                assertTrue(done.await(15, TimeUnit.SECONDS))
                assertEquals(expected, failure.get())
                assertEquals(1, callbacks.get())
                assertFalse("Failed print closes its owned output", destination.fileDescriptor.valid())
                assertEquals("Print session remains borrowed until finish", 0, releases.get())
            } finally {
                instrumentation.runOnMainSync { adapter.onFinish(); adapter.abort() }
                assertTrue(released.await(5, TimeUnit.SECONDS))
                assertEquals(1, releases.get())
                file.delete()
            }
        }
    }

    @Test fun reliablePrintFailureAfterCompletePdfReportsOneFailure() {
        ReportedDestinationFailure { bytes ->
            val text = String(bytes, Charsets.US_ASCII)
            text.startsWith("%PDF-1.4\n") && text.endsWith("%%EOF\n")
        }.use { destination ->
            val released = CountDownLatch(1)
            val releases = AtomicInteger()
            val callbacks = AtomicInteger()
            val done = CountDownLatch(1)
            val outcome = AtomicReference<String?>()
            val session = object : StubSession() {
                override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
                    Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            }
            val adapter = DocumentPrintAdapter(session, "Reliable output", { releases.incrementAndGet(); released.countDown() })
            try {
                layout(adapter)
                instrumentation.runOnMainSync {
                    adapter.onWrite(arrayOf(PageRange(0, 0)), destination.output, CancellationSignal(), object : AllDocWriteResultCallback() {
                        override fun onWriteFailed(error: CharSequence?) { outcome.set(error?.toString()); callbacks.incrementAndGet(); done.countDown() }
                        override fun onWriteFinished(pages: Array<out PageRange>) { outcome.set("Unexpected success"); callbacks.incrementAndGet(); done.countDown() }
                        override fun onWriteCancelled() { outcome.set("Unexpected cancellation"); callbacks.incrementAndGet(); done.countDown() }
                    })
                }
                assertTrue(done.await(10, TimeUnit.SECONDS))
                assertEquals("Couldn’t print this document.", outcome.get())
                assertEquals(1, callbacks.get())
                assertEquals(1, destination.checks)
                assertTrue("PDF trailer must be flushed before the peer reports its failure", destination.completePayload)
                assertFalse(destination.output.fileDescriptor.valid())
            } finally {
                instrumentation.runOnMainSync { adapter.onFinish(); adapter.abort() }
                assertTrue(released.await(5, TimeUnit.SECONDS))
                assertEquals(1, releases.get())
            }
        }
    }

    @Test fun nullAdmissionReleasesAndNormalFinishDetachesNextAdapter() {
        app.smallthingz.alldoc.sources.OwnedHeadlessGuard.admitIfRequested(
            app.smallthingz.alldoc.sources.OwnedHeadlessGuard.PRINT_NULL_ADMISSION)
        val owner = printOwner()
        val declinedReleases = AtomicInteger()
        val declinedDone = CountDownLatch(1)
        val declined = DocumentPrintAdapter(StubSession(), "Declined", {
            declinedReleases.incrementAndGet(); declinedDone.countDown()
        })
        val normalReleases = AtomicInteger()
        val normalDone = CountDownLatch(1)
        val normal = DocumentPrintAdapter(StubSession(), "Accepted", {
            normalReleases.incrementAndGet(); normalDone.countDown()
        })
        try {
            instrumentation.runOnMainSync {
                assertFalse(declined.launch(owner.lifecycle) {
                    val job: android.print.PrintJob? = null
                    job != null
                })
            }
            assertTrue(declinedDone.await(5, TimeUnit.SECONDS))
            instrumentation.runOnMainSync {
                assertEquals(0, owner.lifecycle.observerCount)
                assertTrue(normal.launch(owner.lifecycle) { true })
                assertEquals(1, owner.lifecycle.observerCount)
                assertEquals(0, normalReleases.get())
            }
            layout(normal)
            instrumentation.runOnMainSync { normal.onFinish(); normal.onFinish(); declined.onFinish() }
            assertTrue(normalDone.await(5, TimeUnit.SECONDS))
            instrumentation.runOnMainSync {
                assertEquals(0, owner.lifecycle.observerCount)
                owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
            }
            assertEquals(1, declinedReleases.get())
            assertEquals(1, normalReleases.get())
        } finally { instrumentation.runOnMainSync { declined.abort(); normal.abort(); owner.destroy() } }
    }

    @Test fun thrownAdmissionPreservesFailureAndReleasesItsObserver() {
        app.smallthingz.alldoc.sources.OwnedHeadlessGuard.admitIfRequested(
            app.smallthingz.alldoc.sources.OwnedHeadlessGuard.PRINT_THROWN_ADMISSION)
        val owner = printOwner()
        val released = CountDownLatch(1)
        val releases = AtomicInteger()
        val adapter = DocumentPrintAdapter(StubSession(), "Failed admission", {
            releases.incrementAndGet(); released.countDown()
        })
        val failure = IllegalStateException("Synthetic print launch failure")
        try {
            instrumentation.runOnMainSync {
                assertSame(failure, runCatching { adapter.launch(owner.lifecycle) { throw failure } }.exceptionOrNull())
            }
            assertTrue(released.await(5, TimeUnit.SECONDS))
            instrumentation.runOnMainSync {
                assertEquals(0, owner.lifecycle.observerCount)
                owner.destroy()
                adapter.onFinish()
            }
            assertEquals(1, releases.get())
        } finally { instrumentation.runOnMainSync { adapter.abort(); owner.destroy() } }
    }

    @Test fun destroyedOwnerRejectsAdmissionWithoutCallingThePrintService() {
        app.smallthingz.alldoc.sources.OwnedHeadlessGuard.admitIfRequested(
            app.smallthingz.alldoc.sources.OwnedHeadlessGuard.PRINT_DESTROYED_OWNER)
        val owner = printOwner()
        val released = CountDownLatch(1)
        val releases = AtomicInteger()
        val starts = AtomicInteger()
        val adapter = DocumentPrintAdapter(StubSession(), "Destroyed owner", {
            releases.incrementAndGet(); released.countDown()
        })
        try {
            instrumentation.runOnMainSync {
                owner.destroy()
                assertFalse(adapter.launch(owner.lifecycle) { starts.incrementAndGet(); true })
            }
            assertTrue(released.await(5, TimeUnit.SECONDS))
            instrumentation.runOnMainSync {
                assertEquals(0, owner.lifecycle.observerCount)
                adapter.onFinish()
            }
            assertEquals(0, starts.get())
            assertEquals(1, releases.get())
        } finally { instrumentation.runOnMainSync { adapter.abort(); owner.destroy() } }
    }

    @Test fun ownerDestructionCancelsEveryAdapterAndDrainsActiveWorkBeforeRelease() {
        app.smallthingz.alldoc.sources.OwnedHeadlessGuard.admitIfRequested(
            app.smallthingz.alldoc.sources.OwnedHeadlessGuard.PRINT_OWNER_DRAIN)
        val owner = printOwner()
        val entered = CountDownLatch(1)
        val leave = CountDownLatch(1)
        val activeDone = CountDownLatch(1)
        val idleDone = CountDownLatch(1)
        val writeDone = CountDownLatch(1)
        val activeReleases = AtomicInteger()
        val idleReleases = AtomicInteger()
        val callbacks = AtomicInteger()
        val signal = CancellationSignal()
        val session = object : StubSession() {
            override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
                entered.countDown()
                check(leave.await(10, TimeUnit.SECONDS))
                signal.throwIfCanceled()
                error("Destroyed print owner kept rendering")
            }
        }
        val active = DocumentPrintAdapter(session, "Active owner", {
            activeReleases.incrementAndGet(); activeDone.countDown()
        })
        val idle = DocumentPrintAdapter(StubSession(), "Idle owner", {
            idleReleases.incrementAndGet(); idleDone.countDown()
        })
        val file = File.createTempFile("print-owner-", ".pdf", instrumentation.targetContext.cacheDir)
        val destination = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE)
        try {
            instrumentation.runOnMainSync {
                assertTrue(active.launch(owner.lifecycle) { true })
                assertTrue(idle.launch(owner.lifecycle) { true })
                assertEquals(2, owner.lifecycle.observerCount)
            }
            layout(active)
            instrumentation.runOnMainSync {
                active.onWrite(arrayOf(PageRange(0, 0)), destination, signal, object : AllDocWriteResultCallback() {
                    override fun onWriteCancelled() { callbacks.incrementAndGet(); writeDone.countDown() }
                    override fun onWriteFinished(pages: Array<out PageRange>) { callbacks.addAndGet(100); writeDone.countDown() }
                    override fun onWriteFailed(error: CharSequence?) { callbacks.addAndGet(100); writeDone.countDown() }
                })
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            instrumentation.runOnMainSync {
                owner.destroy()
                assertTrue(signal.isCanceled)
                assertEquals("Active work must retain its session", 0, activeReleases.get())
                active.onFinish() // A late framework finish cannot release the active borrow early.
                idle.onFinish()
            }
            assertTrue(idleDone.await(5, TimeUnit.SECONDS))
            assertEquals(1L, activeDone.count)
            leave.countDown()
            assertTrue(writeDone.await(5, TimeUnit.SECONDS))
            assertTrue(activeDone.await(5, TimeUnit.SECONDS))
            assertFalse(destination.fileDescriptor.valid())
            instrumentation.runOnMainSync {
                active.onFinish(); idle.onFinish()
                assertEquals(0, owner.lifecycle.observerCount)
            }
            assertEquals(1, callbacks.get())
            assertEquals(1, activeReleases.get())
            assertEquals(1, idleReleases.get())
        } finally {
            leave.countDown()
            instrumentation.runOnMainSync { owner.destroy(); active.abort(); idle.abort() }
            activeDone.await(5, TimeUnit.SECONDS)
            if (destination.fileDescriptor.valid()) destination.close()
            file.delete()
        }
    }

    private fun printOwner(): PrintOwner {
        lateinit var owner: PrintOwner
        instrumentation.runOnMainSync {
            owner = PrintOwner()
            owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        }
        return owner
    }

    private class PrintOwner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this)
        fun destroy() {
            if (lifecycle.currentState != Lifecycle.State.DESTROYED)
                lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        }
    }

    private fun layout(adapter: DocumentPrintAdapter, expectedPages: Int = 5) {
        val done = CountDownLatch(1)
        val error = AtomicReference<String?>()
        instrumentation.runOnMainSync {
            adapter.onLayout(null, attributes, CancellationSignal(), object : AllDocLayoutResultCallback() {
                override fun onLayoutFinished(info: PrintDocumentInfo, changed: Boolean) {
                    assertSame(Looper.getMainLooper(), Looper.myLooper())
                    assertEquals(expectedPages, info.pageCount)
                    done.countDown()
                }
                override fun onLayoutFailed(failure: CharSequence?) { error.set(failure?.toString()); done.countDown() }
                override fun onLayoutCancelled() { error.set("Cancelled"); done.countDown() }
            }, null)
        }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertNull(error.get())
    }

    private open class StubSession : DocumentSession {
        override val info = DocumentInfo("Print fixture", "text/markdown", "text", 5, true, "TEXT")
        override fun text(signal: CancellationSignal) = "Test"
        override fun json(signal: CancellationSignal) = "{}"
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap = error("Unexpected render")
        override fun close(): Unit = error("Borrowed sessions must be released by their owner")
    }
}
