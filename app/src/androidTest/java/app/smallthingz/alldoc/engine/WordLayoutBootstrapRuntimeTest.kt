package app.smallthingz.alldoc.engine

import android.net.Uri
import android.os.CancellationSignal
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.text.TextUtils
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.core.Document
import app.smallthingz.alldoc.fonts.DocumentFontFamilyMatch
import app.smallthingz.alldoc.fonts.DocumentFontInspector
import app.smallthingz.alldoc.fonts.DocumentFontLimits
import app.smallthingz.alldoc.fonts.DocumentFontOrigin
import app.smallthingz.alldoc.fonts.DocumentFontOriginKind
import app.smallthingz.alldoc.fonts.DocumentFontStore
import app.smallthingz.alldoc.fonts.DocumentFontUsage
import app.smallthingz.alldoc.render.DocRenderCore
import app.smallthingz.alldoc.render.NativeDocumentFonts
import app.smallthingz.alldoc.render.RenderProcess
import app.smallthingz.alldoc.sources.OriginalSnapshot
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.DocumentMetadata
import app.smallthingz.alldoc.state.DocumentState
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import app.smallthingz.alldoc.ui.ReaderModel
import app.smallthingz.alldoc.ui.ReaderPersistenceTest
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WordLayoutBootstrapRuntimeTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val original = ThemeSettings(ReadingMode.ORIGINAL)

    @Test fun cancelledNativeBootstrapRetiresWorkerAndFontLeaseBeforeSameSourceRetry() {
        withRoot("word-bootstrap-cancel-") { root ->
            val source = File(root, "cancel.docx")
            writeWord(source, "Source Sans 3", "Bootstrap cancellation")
            val sourceHash = sha(source)
            val native = File(context.applicationInfo.nativeLibraryDir)
            val cache = File(root, "worker")
            val module = RenderProcess.Module(File(native, "liballrender.so"), File(native, "liballrun.so"),
                cache, packaged = true)
            val scratch = File(cache, "visual")
            val receipt = File(scratch, "receipt")
            val reportPipe = File(scratch, "fonts.json")
            val store = emptyStore(File(root, "font-store"))
            val stop = CancellationSignal()
            var reportReader: FileDescriptor? = null
            var staged: DocRenderCore.WordBootstrap? = null
            var publishedReports = 0

            try {
                store.acquire {}.use { fonts ->
                    val failure = assertThrows(InterruptedIOException::class.java) {
                        RenderProcess.runCompleted(module, null, source, 1, 0, 0, DocRenderCore.Check {
                            // The slot creates this exact directory before its last pre-launch poll.
                            if (reportReader == null && scratch.isDirectory) {
                                val reader = fillReportPipe(reportPipe)
                                reportReader = reader
                                assertTrue("The test writer is already closed", writerGone(reader))
                            }
                            val reader = reportReader
                            val bytes = receipt.length()
                            if (reader != null && bytes in 32L..DocRenderCore.WORD_BOOTSTRAP_LIMIT.toLong() &&
                                !writerGone(reader)) {
                                // Only the actual bootstrap worker can open the report for writing
                                // now. Its FIFO is full, so it is still live after writing WMB1.
                                staged = DocRenderCore.decodeWordBootstrap(receipt.readBytes(), 0)
                                fonts.close()
                                assertTrue("The worker still retains the font manifest", fonts.manifest.isFile)
                                stop.cancel()
                            }
                            stop.isCanceled
                        }, fonts = fonts, onFontReport = { publishedReports++ }, wordBootstrap = true)
                    }
                    assertEquals("Visual preview cancelled", failure.message)
                    assertTrue("Bootstrap cleanup failed: ${failure.suppressed.contentToString()}",
                        failure.suppressed.isEmpty())
                    assertTrue("Cancellation must follow a real worker receipt", stop.isCanceled)
                    assertTrue(requireNotNull(staged).text.text.contains("Bootstrap cancellation"))
                    assertEquals("An unpublished bootstrap supplies no font report", 0, publishedReports)
                    assertTrue("The worker no longer holds its writer", writerGone(requireNotNull(reportReader)))
                    assertFalse("The private worker scratch was retired", scratch.exists())
                    assertFalse("The worker's final font lease has closed", fonts.directory.exists())
                }
            } finally {
                reportReader?.let { Os.close(it) }
            }

            store.acquire {}.use { fonts ->
                var report: DocumentFontUsage? = null
                val retry = RenderProcess.runCompleted(module, null, source, 1, 0, 0,
                    DocRenderCore.Check { false }, fonts = fonts, onFontReport = {
                        report = NativeDocumentFonts.usage(it, fonts.generation, 0)
                    }, wordBootstrap = true)
                assertEquals(0, retry.exitCode)
                assertEquals(staged, DocRenderCore.decodeWordBootstrap(retry.wire, retry.exitCode))
                assertEquals(fonts.generation, requireNotNull(report).generation)
                assertFalse(scratch.exists())
            }
            assertEquals(sourceHash, sha(source))
        }
    }

    @Test fun immediateWordBootstrapFontUsageMatchesEagerForManagedFontAndFallback() {
        withRoot("word-bootstrap-fonts-") { root ->
            DocRenderCore.configure(context)
            val systemFonts = File("/system/fonts")
            // This device font can remain available to WordCraft without a managed import.
            val body = listOf("DroidSansMono.ttf", "NotoSansMono-Regular.ttf", "Roboto-Regular.ttf",
                "RobotoStatic-Regular.ttf").map { File(systemFonts, it) }.firstOrNull { it.isFile && it.canRead() }
                ?: error("No supported external font fixture on this Android image")
            val managedStore = DocumentFontStore(File(root, "managed"), DocRenderCore.documentFontInspector(context),
                Executor { it.run() })
            val installed = body.inputStream().use { input ->
                managedStore.install(input, DocumentFontOrigin("imported", "Owned bootstrap font", "", "", true),
                    DocumentFontLimits.FILE_BYTES, check = {}).installed.single()
            }
            val face = installed.faces.first { it.weight == 400 && !it.italic }
            assertEquals(sha(body), installed.sha256)
            val file = File(root, "font-observation.docx")
            writeWord(file, face.family, "Word primary font observation")
            val signal = CancellationSignal()

            fun immediate(source: File, store: DocumentFontStore, layoutOnly: Boolean): DocumentFontUsage {
                val fonts = store.acquire {}
                return OfficeSession.open(source, source.name, WORD_MIME, Document("DOCX"), signal,
                    fonts = fonts, wordLayoutOnly = layoutOnly).use { session ->
                    val usage = requireNotNull((session as DocumentFontReportingSession).documentFontUsage(0, signal))
                    assertEquals(fonts.generation, usage.generation)
                    assertEquals(0, usage.page)
                    assertFalse("Small fixture should have a complete usage report", usage.truncated)
                    usage
                }
            }

            val managedReport = immediate(file, managedStore, false)
            assertEquals(managedReport, immediate(file, managedStore, true))
            assertTrue("The requested external face must actually be selected", managedReport.observations.any {
                it.requestedFamily.equals(face.family, ignoreCase = true) &&
                    it.sha256 == installed.sha256 && it.origin == DocumentFontOriginKind.MANAGED &&
                    it.familyMatch == DocumentFontFamilyMatch.EXACT_NAME
            })

            val emptyInventory = emptyStore(File(root, "fallback"))
            val systemReport = immediate(file, emptyInventory, false)
            assertEquals(systemReport, immediate(file, emptyInventory, true))
            assertNotEquals(managedReport.generation, systemReport.generation)
            val systemRequest = systemReport.observations.filter {
                it.requestedFamily.equals(face.family, ignoreCase = true)
            }
            assertTrue("Expected an unmanaged observation for ${face.family}: ${systemReport.observations}",
                systemRequest.isNotEmpty() && systemRequest.none { it.origin == DocumentFontOriginKind.MANAGED })

            val missingFamily = "AllDoc WMB1 Missing Family 4C2A70B9"
            val missing = File(root, "missing-font-observation.docx")
            writeWord(missing, missingFamily, "Word missing font observation")
            val fallbackReport = immediate(missing, emptyInventory, false)
            assertEquals("Missing-family usage must agree between eager and WMB1",
                fallbackReport, immediate(missing, emptyInventory, true))
            assertEquals(systemReport.generation, fallbackReport.generation)
            assertTrue("Expected a real substitute for $missingFamily: ${fallbackReport.observations}",
                fallbackReport.observations.any {
                    it.requestedFamily.equals(missingFamily, ignoreCase = true) &&
                        !it.resolvedFamily.equals(missingFamily, ignoreCase = true) &&
                        it.familyMatch == DocumentFontFamilyMatch.SUBSTITUTE &&
                        (it.origin == DocumentFontOriginKind.UNKNOWN || it.origin == DocumentFontOriginKind.BUNDLED)
                })
        }
    }

    @Test fun cancelledReaderReopenDiscardsPreparedBootstrapAndCanRetrySameHash() {
        val armed = AtomicBoolean()
        val restoring = CountDownLatch(1)
        val releaseRestore = CountDownLatch(1)
        ReaderPersistenceTest().Fixture(storeClock = {
            if (armed.compareAndSet(true, false)) {
                restoring.countDown()
                check(releaseRestore.await(10, TimeUnit.SECONDS)) { "Reader restore gate was not released" }
            }
            System.currentTimeMillis()
        }).use { fixture ->
            val file = File(fixture.context.root, "cancel-reader.docx")
            val uri = Uri.fromFile(file)
            val marker = "Reader bootstrap cancellation"
            writeWord(file, "Source Sans 3", marker)
            val hash = sha(file)
            val themed = ThemeSettings(ReadingMode.ADAPTIVE)
            val current = ReaderModel::class.java.getDeclaredField("current").apply { isAccessible = true }
            val opening = ReaderModel::class.java.getDeclaredField("opening").apply { isAccessible = true }
            fixture.store.saveCopySettings(CopySettings(enabled = false))
            fixture.store.open(hash, DocumentMetadata(file.name, WORD_MIME, file.length(), uri.toString(), null),
                DocumentState(appearance = themed))
            fixture.launch(width = 360)
            fixture.await { it.compoundSettingsReady }
            fixture.stateBarrier()

            fun assertNoPublication(reader: ReaderModel) {
                assertNull("Cancelled bootstrap must never install a session", current.get(reader))
                assertNull(reader.info)
                assertNull(reader.documentHash)
                assertNull(reader.error)
                assertNull(reader.bitmap)
                assertTrue(reader.pageImages.isEmpty())
            }

            try {
                fixture.act { reader ->
                    armed.set(true)
                    reader.reopenDocument(hash, fallback = uri)
                }
                // For this quiescent, seeded reader, the next recency tick is store.open
                // inside restoreState. The actual qualifying bootstrap has returned by then.
                assertTrue("Public reopen did not reach restoration after bootstrap",
                    restoring.await(20, TimeUnit.SECONDS))
                val fontLeases = File(fixture.context.filesDir, "document-fonts/leases")
                val preparedLease = requireNotNull(fontLeases.listFiles()?.singleOrNull()) {
                    "Expected one font lease owned by this prepared Word session"
                }
                assertTrue(File(preparedLease, "manifest.tsv").isFile)
                lateinit var openingJob: Job
                fixture.act { reader ->
                    assertTrue(reader.loading)
                    assertNoPublication(reader)
                    val task = requireNotNull(opening.get(reader))
                    openingJob = task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as Job
                    reader.cancelLoading()
                    assertFalse(reader.loading)
                    assertTrue(reader.openingCancelled)
                    assertNoPublication(reader)
                }
                releaseRestore.countDown()
                runBlocking { withTimeout(10_000) { openingJob.join() } }
                assertTrue("The blocked open must be retired", openingJob.isCancelled)
                fixture.await { !preparedLease.exists() }
                fixture.act(::assertNoPublication)
                assertEquals(hash, sha(file))

                fixture.act { it.reopenDocument(hash, fallback = uri) }
                fixture.await { it.documentHash == hash && !it.loading && it.bitmap != null && !it.pageLoading }
                fixture.act { reader ->
                    assertFalse(reader.openingCancelled)
                    assertEquals(themed.mode, reader.effectiveSettings.mode)
                    assertEquals("VISUAL_BEST_EFFORT", reader.info?.fidelity)
                    val published = requireNotNull(reader.pageImages[0])
                    assertSame(reader.bitmap, published.bitmap)
                    val base = requireNotNull(published.wordBase)
                    assertEquals(0, base.full.stamp.state.page)
                    val colors = app.smallthingz.alldoc.theme.DocumentColors.palette(themed)
                    assertEquals(DocRenderCore.WordReaderPalette(colors.background, colors.foreground), base.context.palette)
                    assertTrue("The plain Word fixture must publish a semantic WDR1 raster", base.context.semanticApplied)
                }
            } finally {
                releaseRestore.countDown()
            }
        }
    }

    @Test fun actualReaderOpenAndReopenAdmitMetadataOnlyForTheMatchingSavedThemedSource() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val file = File(fixture.context.root, "reader-word.docx")
            val uri = Uri.fromFile(file)
            val firstText = "First ReaderModel Word source"
            val changedText = "Different ReaderModel Word source"
            writeWord(file, "Source Sans 3", firstText)
            val originalHash = sha(file)
            // Changing the source must force real admission of those new bytes.
            fixture.store.saveCopySettings(CopySettings(enabled = false))
            assertTrue(fixture.context.getSharedPreferences("reader", 0).edit()
                .putString("mode", ReadingMode.ADAPTIVE.name).commit())
            val current = ReaderModel::class.java.getDeclaredField("current").apply { isAccessible = true }

            fun inspect(hash: String, mode: ReadingMode, marker: String, layoutOnly: Boolean) {
                fixture.await { !it.loading && it.documentHash == hash && it.info != null }
                lateinit var session: DocumentSession
                lateinit var snapshot: OriginalSnapshot
                fixture.act { reader ->
                    assertEquals("VISUAL_BEST_EFFORT", reader.info?.fidelity)
                    assertEquals(mode, reader.effectiveSettings.mode)
                    assertNull("No display or cover raster can have populated the bootstrap cache", reader.bitmap)
                    assertTrue(reader.pageImages.isEmpty())
                    val owner = requireNotNull(current.get(reader))
                    session = owner.javaClass.getDeclaredField("session").apply { isAccessible = true }
                        .get(owner) as DocumentSession
                    snapshot = owner.javaClass.getDeclaredField("original").apply { isAccessible = true }
                        .get(owner) as OriginalSnapshot
                }
                assertEquals(hash, snapshot.hash)
                assertEquals(hash, sha(snapshot.file))
                assertBootstrapRasterState(session, snapshot.file, marker, layoutOnly)
            }

            fun readyWithoutRaster() {
                fixture.launch(width = 0)
                fixture.await { it.compoundSettingsReady }
            }

            fun reopen(mode: ReadingMode) {
                assertTrue(fixture.store.saveState(originalHash, DocumentState(appearance = ThemeSettings(mode))))
                fixture.act { it.reopenDocument(originalHash, fallback = uri) }
            }

            readyWithoutRaster()
            fixture.act { it.open(uri) }
            inspect(originalHash, ReadingMode.ADAPTIVE, firstText, layoutOnly = false)

            readyWithoutRaster()
            reopen(ReadingMode.ADAPTIVE)
            inspect(originalHash, ReadingMode.ADAPTIVE, firstText, layoutOnly = true)
            fixture.act { reader ->
                reader.requestVisiblePages(0..0)
                reader.setRenderWidth(360)
            }
            fixture.await { it.bitmap != null && !it.pageLoading }
            fixture.act { reader ->
                val base = requireNotNull(reader.pageImages[0]?.wordBase)
                assertEquals(0, base.full.stamp.state.page)
                val colors = app.smallthingz.alldoc.theme.DocumentColors.palette(reader.effectiveSettings)
                assertEquals(DocRenderCore.WordReaderPalette(colors.background, colors.foreground), base.context.palette)
            }

            readyWithoutRaster()
            reopen(ReadingMode.ORIGINAL)
            inspect(originalHash, ReadingMode.ORIGINAL, firstText, layoutOnly = false)

            readyWithoutRaster()
            writeWord(file, "Source Sans 3", changedText)
            val changedHash = sha(file)
            assertNotEquals(originalHash, changedHash)
            reopen(ReadingMode.ADAPTIVE)
            inspect(changedHash, ReadingMode.ADAPTIVE, changedText, layoutOnly = false)
        }
    }

    private fun assertBootstrapRasterState(session: DocumentSession, snapshot: File, marker: String, layoutOnly: Boolean) {
        val signal = CancellationSignal()
        val fit = requireNotNull((session as DocumentFontPageRenderingSession).wordFitRenderer)
        val parked = File(snapshot.parentFile, snapshot.name + ".parked")
        assertTrue(snapshot.renameTo(parked))
        try {
            assertTrue(fit.fitPageAspect(0, signal) > 0f)
            assertTrue(requireNotNull(session.pageText(0, signal)).text.contains(marker))
            // The ReaderModel has yet to request its first raster. Only the eager CLI left an authored PNG.
            if (layoutOnly) {
                val error = assertThrows(IOException::class.java) { fit.renderFitPage(0, 64, original, signal) }
                assertEquals("Visual input supports 1 byte through 16 MiB", error.message)
            } else {
                fit.renderFitPage(0, 64, original, signal).bitmap.recycle()
            }
        } finally {
            assertTrue("Restore the owned snapshot before retiring its session", parked.renameTo(snapshot))
        }
    }

    /** Existing private-FIFO pattern, filled so the real report writer cannot finish. */
    private fun fillReportPipe(file: File): FileDescriptor {
        Os.mkfifo(file.path, 0x180)
        val read = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK, 0)
        try {
            val write = Os.open(file.path, OsConstants.O_WRONLY or OsConstants.O_NONBLOCK, 0)
            try {
                val block = ByteArray(4096)
                for (size in listOf(block.size, 1)) {
                    var full = false
                    var bytes = 0
                    while (!full && bytes < 1024 * 1024) {
                        try {
                            val count = Os.write(write, block, 0, size)
                            check(count > 0)
                            bytes += count
                        } catch (failure: ErrnoException) {
                            if (failure.errno != OsConstants.EAGAIN) throw failure
                            full = true
                        }
                    }
                    check(full) { "Owned font report FIFO exceeded its fixture budget" }
                }
            } finally { Os.close(write) }
            return read
        } catch (failure: Throwable) {
            try { Os.close(read) } catch (close: Throwable) { failure.addSuppressed(close) }
            throw failure
        }
    }

    private fun writerGone(reader: FileDescriptor): Boolean {
        val poll = StructPollfd().apply { fd = reader; events = OsConstants.POLLIN.toShort() }
        check(Os.poll(arrayOf(poll), 0) == 1 && (poll.revents.toInt() and OsConstants.POLLIN) != 0) {
            "Expected the seeded bytes in the private report FIFO"
        }
        return (poll.revents.toInt() and OsConstants.POLLHUP) != 0
    }

    private fun emptyStore(root: File) = DocumentFontStore(root, DocumentFontInspector { _, _ ->
        error("Unexpected font inspection in the empty store")
    }, Executor { it.run() })

    private fun writeWord(file: File, family: String, text: String) {
        val escapedFamily = TextUtils.htmlEncode(family)
        val escapedText = TextUtils.htmlEncode(text)
        val xml = """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>
            <w:p><w:r><w:rPr><w:rFonts w:ascii="$escapedFamily" w:hAnsi="$escapedFamily"/>
            <w:color w:val="000000"/></w:rPr><w:t>$escapedText</w:t></w:r></w:p>
            <w:sectPr><w:pgSz w:w="12240" w:h="15840"/>
            <w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr>
            </w:body></w:document>""".trimIndent().toByteArray()
        var replaced = false
        ZipInputStream(instrumentation.context.assets.open("office/sample.docx")).use { input ->
            ZipOutputStream(file.outputStream()).use { output ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    output.putNextEntry(ZipEntry(entry.name))
                    if (entry.name == "word/document.xml") {
                        check(!replaced)
                        output.write(xml)
                        replaced = true
                    } else input.copyTo(output)
                    output.closeEntry()
                }
            }
        }
        check(replaced) { "Owned DOCX template lacks its main part" }
    }

    private fun sha(file: File): String = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()

    private fun withRoot(prefix: String, block: (File) -> Unit) {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), prefix).toFile()
        try { block(root) } finally { root.deleteRecursively() }
    }

    private companion object {
        const val WORD_MIME = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    }
}
