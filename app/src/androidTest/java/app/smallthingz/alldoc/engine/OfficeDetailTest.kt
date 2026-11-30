package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.core.Document
import app.smallthingz.alldoc.core.DocumentParser
import app.smallthingz.alldoc.ipc.documentState
import app.smallthingz.alldoc.fonts.DocumentFontInspector
import app.smallthingz.alldoc.fonts.DocumentFontStore
import app.smallthingz.alldoc.render.DocRenderCore
import app.smallthingz.alldoc.sources.DocumentSources
import app.smallthingz.alldoc.sources.OwnedHeadlessGuard
import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import app.smallthingz.alldoc.ui.ReaderPersistenceTest
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OfficeDetailTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val original = ThemeSettings(ReadingMode.ORIGINAL)

    @Test fun wordLayoutBootstrapDefersAuthoredPixelsAndKeepsSelectionAndPaletteBinding() {
        DocRenderCore.configure(context)
        val root = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "word-bootstrap-").toFile()
        val source = File(root, "bootstrap.docx")
        val parked = File(root, "parked.docx")
        val fonts = DocumentFontStore(File(root, "fonts"), DocumentFontInspector { _, _ ->
            error("Empty font inventory")
        }, java.util.concurrent.Executor { it.run() })
        val signal = CancellationSignal()
        try {
            instrumentation.context.assets.open("office/sample.docx").use { input ->
                source.outputStream().use { input.copyTo(it) }
            }
            val sourceHash = MessageDigest.getInstance("SHA-256").digest(source.readBytes())
            val mime = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            OfficeSession.open(source, source.name, mime, Document("DOCX"), signal, fonts = fonts.acquire {}).use { control ->
                OfficeSession.open(source, source.name, mime, Document("DOCX"), signal, fonts = fonts.acquire {},
                    wordLayoutOnly = true).use { candidate ->
                    val controlFit = requireNotNull((control as DocumentFontPageRenderingSession).wordFitRenderer)
                    val candidateFit = requireNotNull((candidate as DocumentFontPageRenderingSession).wordFitRenderer)
                    val word = candidateFit as WordDisplayRenderer
                    val controlWord = controlFit as WordDisplayRenderer
                    assertEquals(control.info, candidate.info)
                    assertTrue(source.renameTo(parked))
                    try {
                        assertEquals(controlFit.fitPageAspect(0, signal), candidateFit.fitPageAspect(0, signal), 0f)
                        assertEquals(requireNotNull(control.pageText(0, signal)), candidate.pageText(0, signal))
                        val selection = requireNotNull(control.selectPageText(0, 0f, 0f, 1f, 1f, signal))
                        assertEquals(selection, candidate.selectPageText(0, 0f, 0f, 1f, 1f, signal))
                        controlFit.renderFitPage(0, 360, original, signal).bitmap.recycle()
                        assertThrows(java.io.IOException::class.java) {
                            candidateFit.renderFitPage(0, 360, original, signal)
                        }
                        assertThrows(OperationCanceledException::class.java) {
                            candidate.pageText(0, CancellationSignal().apply { cancel() })
                        }
                    } finally { assertTrue(parked.renameTo(source)) }

                    val generation = (candidate as DocumentFontRefreshableSession).documentFontGeneration
                    for ((index, mode) in listOf(ReadingMode.ADAPTIVE, ReadingMode.HIGH_CONTRAST).withIndex()) {
                        val theme = ThemeSettings(mode)
                        val expected = controlWord.readerBase(0, 360, theme, index.toLong(), true, signal)
                        try {
                            val actual = word.readerBase(0, 360, theme, index.toLong(), true, signal)
                            try {
                                assertTrue(expected.bitmap.sameAs(actual.bitmap))
                                val expectedBase = requireNotNull(expected.wordBase)
                                val actualBase = requireNotNull(actual.wordBase)
                                assertEquals(expectedBase.context.semanticApplied, actualBase.context.semanticApplied)
                                assertEquals(expectedBase.context.palette, actualBase.context.palette)
                                assertEquals(expectedBase.full.side, actualBase.full.side)
                                assertEquals(index.toLong(), actualBase.full.stamp.state.generation)
                                assertEquals(generation, actualBase.full.stamp.fontGeneration)
                                assertEquals(generation, requireNotNull(actual.fontUsage).generation)
                            } finally { actual.bitmap.recycle() }
                        } finally { expected.bitmap.recycle() }
                    }
                    val authored = controlFit.renderFitPage(0, 360, original, signal).bitmap
                    try {
                        val actual = candidateFit.renderFitPage(0, 360, original, signal).bitmap
                        try { assertTrue(authored.sameAs(actual)) } finally { actual.recycle() }
                    } finally { authored.recycle() }
                    val expected = control.renderPrintPageWithText(0, 360, false, signal)
                    try {
                        val actual = candidate.renderPrintPageWithText(0, 360, false, signal)
                        try {
                            assertTrue(expected.bitmap.sameAs(actual.bitmap))
                            assertEquals(expected.text?.fonts?.map { it.cids }, actual.text?.fonts?.map { it.cids })
                        } finally { actual.bitmap.recycle() }
                    } finally { expected.bitmap.recycle() }
                    assertEquals(control.text(signal), candidate.text(signal))
                    assertEquals(control.json(signal), candidate.json(signal))
                    assertArrayEquals(sourceHash, MessageDigest.getInstance("SHA-256").digest(source.readBytes()))
                }
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun wordLayoutBootstrapRequiresTheAdmittedSnapshotHash() {
        val scoped = ReaderPersistenceTest.ScopedContext(context)
        val root = scoped.root
        val source = File(root, "bootstrap.docx")
        val fonts = DocumentFontStore(File(root, "fonts"), DocumentFontInspector { _, _ ->
            error("Empty font inventory")
        }, java.util.concurrent.Executor { it.run() })
        val signal = CancellationSignal()
        try {
            instrumentation.context.assets.open("office/sample.docx").use { input ->
                source.outputStream().use { input.copyTo(it) }
            }
            val hash = MessageDigest.getInstance("SHA-256").digest(source.readBytes()).toHexString()
            DocumentSources(scoped).use { sources ->
                for (hint in listOf(hash, "0".repeat(64))) {
                    sources.openWithFonts(android.net.Uri.fromFile(source), null, signal, { fonts.acquire {} },
                        wordLayoutOnlyForHash = hint).use { prepared ->
                        assertEquals(hash, prepared.hash)
                        val fit = requireNotNull((prepared.session as DocumentFontPageRenderingSession).wordFitRenderer)
                        val admitted = requireNotNull(prepared.snapshotFile)
                        val parked = File(root, "parked-snapshot")
                        assertTrue(admitted.renameTo(parked))
                        try {
                            assertTrue(fit.fitPageAspect(0, signal) > 0f)
                            if (hint == hash) {
                                assertThrows(java.io.IOException::class.java) {
                                    fit.renderFitPage(0, 360, original, signal)
                                }
                            } else {
                                fit.renderFitPage(0, 360, original, signal).bitmap.recycle()
                            }
                        } finally { assertTrue(parked.renameTo(admitted)) }
                    }
                }
            }
        } finally {
            try { DocRenderCore.configure(context) } finally { scoped.clear() }
        }
    }

    @Test fun wordReaderKeepsItsWholePageDecisionAndAuthoredPrintAcrossFontSessionReplacement() {
        val evidence = wordReaderEvidenceDirectory()
        DocRenderCore.configure(context)
        val root = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "word-reader-").toFile()
        val store = DocumentFontStore(File(root, "fonts"), DocumentFontInspector { _, _ ->
            error("Empty font inventory")
        }, java.util.concurrent.Executor { it.run() })
        val dark = ThemeSettings(ReadingMode.ADAPTIVE)
        val signal = CancellationSignal()
        val crop = PageRegion(.5f, .5f, .75f, .75f, 64, 64)
        try {
            for (plain in listOf(true, false)) {
                val file = File(root, "word-$plain.docx")
                val color = if (plain) "000000" else "0066CC"
                val xml = """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>
                    <w:p><w:r><w:rPr><w:rFonts w:ascii="Source Sans 3" w:hAnsi="Source Sans 3"/>
                    <w:color w:val="$color"/></w:rPr><w:t>Reader selection</w:t></w:r></w:p>
                    <w:sectPr><w:pgSz w:w="12240" w:h="15840"/></w:sectPr></w:body></w:document>"""
                java.util.zip.ZipInputStream(instrumentation.context.assets.open("office/sample.docx")).use { input ->
                    java.util.zip.ZipOutputStream(file.outputStream()).use { output ->
                        while (true) {
                            val entry = input.nextEntry ?: break
                            output.putNextEntry(java.util.zip.ZipEntry(entry.name))
                            if (entry.name == "word/document.xml") output.write(xml.toByteArray()) else input.copyTo(output)
                            output.closeEntry()
                        }
                    }
                }
                val fonts = store.acquire {}
                val fontGeneration = fonts.generation
                OfficeSession.open(file, file.name, "application/octet-stream", Document("DOCX"), signal,
                    fonts = fonts).use { session ->
                    val word = (session as DocumentFontPageRenderingSession).wordFitRenderer as WordDisplayRenderer
                    val text = requireNotNull(session.pageText(0, signal))
                    assertTrue(text.text.contains("Reader selection"))
                    val before = session.renderPrintPageWithText(0, 360, false, signal)
                    try {
                        val full = word.readerBase(0, 360, dark, 17L, true, signal)
                        try {
                            assertEquals(fontGeneration, requireNotNull(full.fontUsage).generation)
                            val base = requireNotNull(full.wordBase)
                            val evidenceCase = if (plain) "plain-semantic" else "colored-fallback"
                            evidence?.let { saveWordReaderEvidence(it, "$evidenceCase-full", full.bitmap, base.context.semanticApplied) }
                            assertEquals(plain, base.context.semanticApplied)
                            assertEquals(17L, base.full.stamp.state.generation)
                            val paper = if (plain) app.smallthingz.alldoc.theme.DocumentColors.palette(dark).background else Color.WHITE
                            assertEquals(paper, full.bitmap.getPixel(4, 4))
                            val detail = word.readerDetail(base, crop, signal)
                            try {
                                evidence?.let { saveWordReaderEvidence(it, "$evidenceCase-detail", detail, base.context.semanticApplied) }
                                assertEquals(paper, detail.getPixel(32, 32))
                            } finally { detail.recycle() }
                            assertThrows(OperationCanceledException::class.java) {
                                word.readerDetail(base, crop, CancellationSignal().apply { cancel() })
                            }
                            (session as DocumentFontRefreshableSession).prepareFontRefresh(store.acquire {}, signal).use { next ->
                                val fresh = (next.session as DocumentFontPageRenderingSession).wordFitRenderer as WordDisplayRenderer
                                // Same font digest still names a different session and source owner.
                                assertThrows(IllegalArgumentException::class.java) { fresh.readerDetail(base, crop, signal) }
                            }
                        } finally { full.bitmap.recycle() }
                        val after = session.renderPrintPageWithText(0, 360, false, signal)
                        try {
                            assertTrue(before.bitmap.sameAs(after.bitmap))
                            assertEquals(before.text?.fonts?.map { it.cids }, after.text?.fonts?.map { it.cids })
                        } finally { after.bitmap.recycle() }
                        assertEquals(text, session.pageText(0, signal))
                    } finally { before.bitmap.recycle() }
                }
            }
        } finally { root.deleteRecursively() }
    }

    private fun wordReaderEvidenceDirectory(): File? {
        val nonce = InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce") ?: return null
        require(nonce.matches(Regex("[0-9a-fA-F]{8,64}"))) { "alldocEvidenceNonce must be 8–64 hexadecimal characters" }
        val directory = File(instrumentation.targetContext.cacheDir, "word-reader-evidence-$nonce")
        check(directory.mkdir()) { "Word reader evidence directory must be fresh" }
        return directory
    }

    private fun saveWordReaderEvidence(directory: File, label: String, bitmap: Bitmap, semanticApplied: Boolean) {
        val bytes = ByteArrayOutputStream().use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) { "PNG evidence encoding failed" }
            output.toByteArray()
        }
        val file = File(directory, "$label.png")
        check(file.createNewFile()) { "Word reader evidence must not overwrite a capture" }
        try {
            file.outputStream().use { it.write(bytes) }
            check(file.readBytes().contentEquals(bytes)) { "PNG evidence changed after close" }
        } catch (failure: Throwable) {
            file.delete()
            throw failure
        }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        val receipt = JSONObject()
            .put("schema", 1)
            .put("package", instrumentation.targetContext.packageName)
            .put("path", "cache/${directory.name}/${file.name}")
            .put("capture", label)
            .put("semanticApplied", semanticApplied)
            .put("width", bitmap.width).put("height", bitmap.height)
            .put("bytes", bytes.size).put("sha256", hash)
        instrumentation.sendStatus(2, Bundle().apply {
            putString("stream", "ALLDOC_WORD_READER_EVIDENCE $receipt\n")
        })
    }

    @Test(timeout = 120_000) fun mixedSlideKeepsAuthoredPixelsAtBaseAndAcrossDisjointZoomCrops() {
        DocRenderCore.configure(context)
        assertNotNull("Requires the packaged slide worker", DocRenderCore.retainedSlideModule)
        val signal = CancellationSignal()
        val source = File.createTempFile("mixed-slide-", ".pptx", context.cacheDir)
        var handedToEngine = false
        try {
            instrumentation.context.assets.open("office/guide-with-picture.pptx").use { input ->
                source.outputStream().use { input.copyTo(it) }
            }
            val hash = MessageDigest.getInstance("SHA-256").digest(source.readBytes())
            assertEquals("4af87be4f6871c6aecc64eb261f569c1589b48dda255d1dbe51a7d39602da738", hash.toHexString())
            handedToEngine = true
            DocumentEngine.openSnapshot(context, source, source.name,
                "application/vnd.openxmlformats-officedocument.presentationml.presentation", signal).use { session ->
                val reader = requireNotNull((session as DocumentFontPageRenderingSession).officeDisplayRenderer)
                val adaptive = reader.readerBase(0, 1400, ThemeSettings(ReadingMode.ADAPTIVE), 1L, false, signal)
                val red = Color.rgb(232, 41, 11)
                val blue = Color.rgb(8, 98, 206)
                fun checkPixels(label: String, actual: Bitmap, authored: Bitmap, titleOnly: Boolean) {
                    assertTrue("$label differs from Original", authored.sameAs(actual))
                    val pixels = IntArray(actual.width * actual.height)
                    actual.getPixels(pixels, 0, actual.width, 0, 0, actual.width, actual.height)
                    if (titleOnly) {
                        assertTrue("$label missing authored title", pixels.count { it == Color.rgb(35, 93, 117) } > 64)
                        assertFalse("$label includes checkerboard", pixels.any { it == red || it == blue })
                    } else {
                        assertTrue("$label missing red squares", pixels.count { it == red } > 64)
                        assertTrue("$label missing blue squares", pixels.count { it == blue } > 64)
                    }
                }
                try {
                    val base = requireNotNull(adaptive.wordBase)
                    assertFalse(base.context.semanticApplied)
                    assertNull(base.retained)
                    val authored = session.renderPage(0, 1400, original, signal)
                    try { checkPixels("base", adaptive.bitmap, authored, false) } finally { authored.recycle() }
                    val title = PageRegion(.041f, .11f, .291f, .31f, 720, 324)
                    val picture = PageRegion(.74f, .75f, .87f, .97f, 375, 356)
                    for (region in listOf(title, picture)) {
                        val tile = reader.readerDetail(base, region, signal)
                        try {
                            val reference = requireNotNull(session.renderRegion(0, region, original, signal))
                            try { checkPixels("crop $region", tile, reference, region == title) }
                            finally { reference.recycle() }
                        } finally { tile.recycle() }
                    }
                    assertArrayEquals(hash, MessageDigest.getInstance("SHA-256").digest(source.readBytes()))
                } finally { adaptive.bitmap.recycle() }
            }
        } finally { if (!handedToEngine) source.delete() }
    }

    @Test fun preferredSlideFontReportUsesTheOwnedRasterCacheWithoutChangingLatestObservation() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.OFFICE_DETAIL_CACHE)
        DocRenderCore.configure(context)
        val root = File.createTempFile("office-font-observation-", ".fixture", context.cacheDir)
        check(root.delete() && root.mkdir())
        try {
            val file = File(root, "sample.pptx")
            instrumentation.context.assets.open("office/sample.pptx").use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            val store = DocumentFontStore(File(root, "fonts"), DocumentFontInspector { _, _ ->
                error("The empty font inventory must not inspect a font body")
            }, java.util.concurrent.Executor { it.run() })
            val snapshot = store.acquire {}
            val generation = snapshot.generation
            val signal = CancellationSignal()
            // The real owning wrapper must forward the preferred-page overload to OfficeSession.
            DocumentEngine.openSnapshot(context, file, "sample.pptx",
                "application/vnd.openxmlformats-officedocument.presentationml.presentation", signal,
                fonts = snapshot).use { session ->
                val reporter = session as DocumentFontReportingSession
                val renderer = session as DocumentFontPageRenderingSession
                assertTrue("The owned fixture must contain two real slides", session.info.pageCount >= 2)
                val first = renderer.renderPageWithFontUsage(0, 320, original, signal).let { rendered ->
                    try { requireNotNull(rendered.fontUsage) } finally { rendered.bitmap.recycle() }
                }
                assertSame(first, reporter.documentFontUsage(signal))
                assertEquals(generation, first.generation)
                assertEquals(0, first.page)
                val second = renderer.renderPageWithFontUsage(1, 320, original, signal).let { rendered ->
                    try { requireNotNull(rendered.fontUsage) } finally { rendered.bitmap.recycle() }
                }
                assertSame(second, reporter.documentFontUsage(signal))
                assertEquals(generation, second.generation)
                assertEquals(1, second.page)
                assertSame("A preferred cached slide must reuse its existing observation", first,
                    reporter.documentFontUsage(0, signal))
                assertSame("Reading an observation must not replace the renderer's latest report", second,
                    reporter.documentFontUsage(signal))
                assertSame(second, reporter.documentFontUsage(1, signal))
                assertSame("An uncached preference keeps the actual observed page; it is not a render request", second,
                    reporter.documentFontUsage(session.info.pageCount, signal))
                assertThrows(OperationCanceledException::class.java) {
                    reporter.documentFontUsage(0, CancellationSignal().apply { cancel() })
                }
                assertSame(second, reporter.documentFontUsage(signal))
            }
            assertFalse("The owning wrapper must retire its adopted source", file.exists())
        } finally { root.deleteRecursively() }
    }


    @Test fun pptxAuthoredRasterCopiesRemainIndependentAcrossRepeatAndRevisit() {
        DocRenderCore.configure(context)
        val file = File.createTempFile("pptx-authored-copy-", ".fixture", context.cacheDir)
        try {
            instrumentation.context.assets.open("office/sample.pptx").use { input -> file.outputStream().use { input.copyTo(it) } }
            // Same four phases twice: a ONE-slot cache yields two copy-outs and six copy-ins, not six hits.
            repeat(2) {
                OfficeSession.open(file, "sample.pptx", "application/octet-stream", Document("PPTX"), CancellationSignal()).use { session ->
                    val concrete = session as OfficeSession
                    val slotField = OfficeSession::class.java.getDeclaredField("authoredRaster").apply { isAccessible = true }
                    val geometryField = OfficeSession::class.java.getDeclaredField("pageRasters").apply { isAccessible = true }
                    val pagesField = OfficeSession::class.java.getDeclaredField("pages").apply { isAccessible = true }
                    fun privateBitmap(): Bitmap? = slotField.get(concrete)?.let { slot ->
                        slot.javaClass.getDeclaredField("bitmap").apply { isAccessible = true }.get(slot) as Bitmap
                    }
                    val printBefore = OfficePageStageProbe()
                    OfficePageStageProbe.capture(printBefore) { session.renderPrintPage(0, 320, CancellationSignal()) }.recycle()
                    assertTrue(printBefore.calls[0].finalHit)
                    assertTrue(printBefore.calls[0].decodeCompleted)
                    assertFalse(printBefore.calls[0].authoredRasterStored)
                    assertFalse(printBefore.calls[0].copyInAttempted)
                    assertNull("Print must not populate the optional authored slot", privateBitmap())
                    val returned = mutableListOf<Bitmap>()
                    val calls = mutableListOf<OfficePageStageProbe.Call>()
                    var control: Bitmap? = null
                    var firstGeometry: Any? = null
                    var firstFontUsage: app.smallthingz.alldoc.fonts.DocumentFontUsage? = null
                    try {
                        for ((step, page) in listOf(0, 0, 1, 0).withIndex()) {
                            val probe = OfficePageStageProbe()
                            val rendered = OfficePageStageProbe.capture(probe) {
                                (session as DocumentFontPageRenderingSession).renderPageWithFontUsage(page, 320, original, CancellationSignal())
                            }
                            returned += rendered.bitmap
                            assertEquals(1, probe.count); assertEquals(0, probe.dropped)
                            val call = probe.calls[0]; calls += call
                            assertEquals(OfficePageStageProbe.SUCCESS, call.status)
                            assertEquals(step == 1, call.authoredRasterHit)
                            assertEquals(step != 1, call.authoredRasterStored)
                            assertEquals(step != 1, call.copyInAttempted)
                            assertEquals(step != 1, call.copyInCompleted)
                            assertEquals(step == 1, call.copyOutAttempted)
                            assertEquals(step == 1, call.copyOutCompleted)
                            assertEquals(step != 1, call.decodeCompleted)
                            val private = requireNotNull(privateBitmap())
                            assertNotSame(rendered.bitmap, private)
                            assertTrue(private.sameAs(rendered.bitmap))
                            assertEquals(rendered.bitmap.config, private.config)
                            assertEquals(rendered.bitmap.isMutable, private.isMutable)
                            assertEquals(rendered.bitmap.density, private.density)
                            assertEquals(rendered.bitmap.colorSpace, private.colorSpace)
                            assertEquals(rendered.bitmap.hasAlpha(), private.hasAlpha())
                            assertEquals(rendered.bitmap.isPremultiplied, private.isPremultiplied)
                            val geometry = (geometryField.get(concrete) as Map<*, *>)[page]
                            if (step == 0) {
                                control = requireNotNull(rendered.bitmap.copy(requireNotNull(rendered.bitmap.config), rendered.bitmap.isMutable))
                                control!!.density = rendered.bitmap.density
                                firstGeometry = geometry; firstFontUsage = rendered.fontUsage
                            }
                            if (step == 1) {
                                assertSame("Reuse must publish the saved decode geometry", firstGeometry, geometry)
                                assertSame("Font usage belongs to the exact encoded receipt", firstFontUsage, rendered.fontUsage)
                            }
                            if (page == 0) assertTrue(requireNotNull(control).sameAs(rendered.bitmap))
                            val pages = pagesField.get(concrete) as Map<*, *>
                            val encoded = pages.values.sumOf { receipt ->
                                (receipt!!.javaClass.getDeclaredField("page").apply { isAccessible = true }.get(receipt) as DocRenderCore.RenderedPage).encodedBytes().toLong()
                            }
                            assertTrue(encoded + private.allocationByteCount <= 4L * 1024 * 1024)
                            // Destroy/mutate the caller's copy. Neither the cache nor the independent control may change.
                            if (rendered.bitmap.isMutable) rendered.bitmap.eraseColor(Color.MAGENTA)
                            rendered.bitmap.recycle()
                            assertFalse(private.isRecycled)
                            if (page == 0) assertTrue(requireNotNull(control).sameAs(private))
                        }
                        assertEquals(1, calls.count { it.authoredRasterHit })
                        assertEquals(3, calls.count { it.copyInCompleted })
                        val private = requireNotNull(privateBitmap())
                        val beforePrint = (pagesField.get(concrete) as Map<*, *>).toMap()
                        for (withText in listOf(false, true)) {
                            val printProbe = OfficePageStageProbe()
                            val printed = OfficePageStageProbe.capture(printProbe) {
                                if (withText) session.renderPrintPageWithText(0, 320, false, CancellationSignal()).bitmap
                                else session.renderPrintPage(0, 320, CancellationSignal())
                            }
                            try { assertTrue(requireNotNull(control).sameAs(printed)) } finally { printed.recycle() }
                            assertTrue(printProbe.calls[0].finalHit)
                            assertTrue(printProbe.calls[0].decodeCompleted)
                            assertFalse(printProbe.calls[0].authoredRasterHit)
                            assertFalse(printProbe.calls[0].authoredRasterStored)
                            assertFalse(printProbe.calls[0].copyInAttempted)
                            assertFalse(printProbe.calls[0].copyOutAttempted)
                            assertSame("Print must not consume or replace the private slot", private, privateBitmap())
                            assertEquals(beforePrint, pagesField.get(concrete))
                        }
                        val last = session.renderPage(0, 320, original, CancellationSignal())
                        returned += last
                        session.close()
                        assertTrue("Closing releases the private slot", private.isRecycled)
                        assertFalse("Closing must not recycle a returned bitmap", last.isRecycled)
                        assertTrue(requireNotNull(control).sameAs(last))
                    } finally {
                        returned.filterNot { it.isRecycled }.forEach { it.recycle() }
                        control?.recycle()
                    }
                }
            }
        } finally { file.delete() }
    }

    @Test fun pptxAuthoredRasterWidthReceiptFailureAndCancellationKeepCorrectOwnership() {
        DocRenderCore.configure(context)
        val file = File.createTempFile("pptx-authored-identity-", ".fixture", context.cacheDir)
        try {
            instrumentation.context.assets.open("office/sample.pptx").use { input -> file.outputStream().use { input.copyTo(it) } }
            OfficeSession(file, "sample.pptx", "application/octet-stream", Document("PPTX"), CancellationSignal()).use { session ->
                @Suppress("UNCHECKED_CAST")
                val pages = OfficeSession::class.java.getDeclaredField("pages").apply { isAccessible = true }.get(session) as MutableMap<Int, Any>
                val slotField = OfficeSession::class.java.getDeclaredField("authoredRaster").apply { isAccessible = true }
                fun stored(): Bitmap {
                    val slot = requireNotNull(slotField.get(session))
                    return slot.javaClass.getDeclaredField("bitmap").apply { isAccessible = true }.get(slot) as Bitmap
                }
                fun render(width: Int): OfficePageStageProbe.Call {
                    val probe = OfficePageStageProbe()
                    OfficePageStageProbe.capture(probe) { session.renderPage(0, width, original, CancellationSignal()) }.recycle()
                    return probe.calls[0]
                }
                assertTrue(render(320).authoredRasterStored)
                val first = stored()
                val cancelled = OfficePageStageProbe()
                assertThrows(OperationCanceledException::class.java) {
                    OfficePageStageProbe.capture(cancelled) {
                        session.renderPage(0, 320, original, CancellationSignal().apply { cancel() })
                    }
                }
                assertEquals(OfficePageStageProbe.CANCELLED, cancelled.calls[0].status)
                assertFalse(cancelled.calls[0].copyOutAttempted)
                assertSame(first, stored()); assertFalse(first.isRecycled)
                assertTrue(render(320).authoredRasterHit)
                val differentWidth = render(319)
                assertFalse(differentWidth.authoredRasterHit); assertTrue(differentWidth.decodeCompleted)
                assertTrue(first.isRecycled)
                val receipt = requireNotNull(pages[0])
                val page = receipt.javaClass.getDeclaredField("page").apply { isAccessible = true }.get(receipt) as DocRenderCore.RenderedPage
                val side = receipt.javaClass.getDeclaredField("side").apply { isAccessible = true }.getInt(receipt)
                val constructor = receipt.javaClass.getDeclaredConstructor(Int::class.javaPrimitiveType, DocRenderCore.RenderedPage::class.java).apply { isAccessible = true }
                val previous = stored()
                pages[0] = constructor.newInstance(side, page) // Equal values, distinct exact receipt identity.
                assertFalse(render(319).authoredRasterHit)
                assertTrue(previous.isRecycled)
                val invalidated = stored()
                val badNote = "Rejected private-copy failure note"
                val invalid = DocRenderCore.RenderedPage(page.format, page.width, page.height, page.page,
                    page.pageCount, badNote, byteArrayOf(1, 2, 3), page.state, page.rasterRegions, page.pageText)
                pages[0] = constructor.newInstance(side, invalid)
                val failure = OfficePageStageProbe()
                assertThrows(java.io.IOException::class.java) {
                    OfficePageStageProbe.capture(failure) { session.renderPage(0, 319, original, CancellationSignal()) }
                }
                assertTrue(invalidated.isRecycled)
                assertNull(slotField.get(session))
                assertEquals(OfficePageStageProbe.FAILED, failure.calls[0].status)
                assertFalse(failure.calls[0].authoredRasterHit)
                assertFalse(failure.calls[0].authoredRasterStored)
                assertFalse(session.info.warnings.any { badNote in it })
            }
        } finally { file.delete() }
    }

    @Test fun pptxAuthoredRasterAdmissionCannotDisplaceEncodedReceipts() {
        DocRenderCore.configure(context)
        val file = File.createTempFile("pptx-authored-budget-", ".fixture", context.cacheDir)
        try {
            instrumentation.context.assets.open("office/sample.pptx").use { input -> file.outputStream().use { input.copyTo(it) } }
            OfficeSession(file, "sample.pptx", "application/octet-stream", Document("PPTX"), CancellationSignal()).use { session ->
                @Suppress("UNCHECKED_CAST")
                val pages = OfficeSession::class.java.getDeclaredField("pages").apply { isAccessible = true }.get(session) as MutableMap<Int, Any>
                val slotField = OfficeSession::class.java.getDeclaredField("authoredRaster").apply { isAccessible = true }
                session.renderPage(0, 320, original, CancellationSignal()).recycle()
                val slot = requireNotNull(slotField.get(session))
                val private = slot.javaClass.getDeclaredField("bitmap").apply { isAccessible = true }.get(slot) as Bitmap
                val receipt = requireNotNull(pages[0])
                val page = receipt.javaClass.getDeclaredField("page").apply { isAccessible = true }.get(receipt) as DocRenderCore.RenderedPage
                val remember = OfficeSession::class.java.getDeclaredMethod("remember", Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType, DocRenderCore.RenderedPage::class.java).apply { isAccessible = true }
                val unsupported = Bitmap.createBitmap(8, 8, Bitmap.Config.RGB_565)
                try {
                    val copy = OfficeSession::class.java.getDeclaredMethod("copyAuthoredRaster", Bitmap::class.java,
                        CancellationSignal::class.java, OfficePageStageProbe.Call::class.java,
                        Boolean::class.javaPrimitiveType).apply { isAccessible = true }
                    val observation = OfficePageStageProbe.Call()
                    assertNull(copy.invoke(session, unsupported, CancellationSignal(), observation, false))
                    assertFalse(observation.copyOutAttempted)
                    assertFalse("Unsupported input remains caller-owned", unsupported.isRecycled)
                } finally { unsupported.recycle() }
                // An ordinary encoded insertion retires only the optional private bitmap first.
                val filling = DocRenderCore.RenderedPage(page.format, page.width, page.height, 1, page.pageCount,
                    page.note, ByteArray(4 * 1024 * 1024 - page.encodedBytes()), page.state, page.rasterRegions, page.pageText)
                remember.invoke(session, 1, 1400, filling)
                assertTrue(private.isRecycled); assertNull(slotField.get(session))
                val encodedBefore = pages.toMap()
                val probe = OfficePageStageProbe()
                val output = OfficePageStageProbe.capture(probe) { session.renderPage(0, 320, original, CancellationSignal()) }
                try {
                    assertTrue(probe.calls[0].decodeCompleted)
                    assertFalse(probe.calls[0].copyInAttempted)
                    assertFalse(probe.calls[0].authoredRasterStored)
                    assertNull(slotField.get(session))
                    assertEquals("Pixels cannot evict required encoded state", encodedBefore, pages)
                    assertEquals(320, output.width)
                    session.close()
                    assertFalse(output.isRecycled)
                } finally { output.recycle() }
            }
        } finally { file.delete() }
    }

    @Test fun pptxAuthoredRasterPostCopyCancellationAndFailureReleaseOnlyTheUnpublishedCopy() {
        DocRenderCore.configure(context)
        val file = File.createTempFile("pptx-authored-copy-failure-", ".fixture", context.cacheDir)
        try {
            instrumentation.context.assets.open("office/sample.pptx").use { input -> file.outputStream().use { input.copyTo(it) } }
            var failureMode = 0
            var observed: Bitmap? = null
            val themeInputs = mutableListOf<Int>()
            val injected = java.io.IOException("Post-copy completion failure")
            val session = object : OfficeSession(file, "sample.pptx", "application/octet-stream", Document("PPTX"), CancellationSignal()) {
                override fun themePage(index: Int, bitmap: Bitmap, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
                    val authored = super.themePage(index, bitmap, settings, signal)
                    val result = if (authored.isMutable) authored
                        else requireNotNull(authored.copy(requireNotNull(authored.config), true))
                    try {
                        if (result !== authored) {
                            result.density = authored.density
                            authored.recycle() // The replacement theme owns its consumed input.
                        }
                        themeInputs += result.getPixel(0, 0)
                        val mask = if (settings.mode == ReadingMode.ADAPTIVE) 0x00ff0000 else if (settings.paper) 0x0000ff00 else 0
                        result.setPixel(0, 0, result.getPixel(0, 0) xor mask)
                        if (failureMode != 0) observed = result
                        if (failureMode == 1) signal.cancel()
                        if (failureMode == 2) throw injected
                        return result
                    } catch (failure: Throwable) {
                        // Before return, only this hook can dispose of a newly allocated replacement.
                        if (result !== authored && !result.isRecycled) result.recycle()
                        throw failure
                    }
                }
            }
            session.use {
                // First admission applies a real pixel mutation, in place when supported or through an owned replacement.
                session.renderPage(0, 320, original.copy(mode = ReadingMode.ADAPTIVE), CancellationSignal()).recycle()
                val slotField = OfficeSession::class.java.getDeclaredField("authoredRaster").apply { isAccessible = true }
                val slot = requireNotNull(slotField.get(session))
                val private = slot.javaClass.getDeclaredField("bitmap").apply { isAccessible = true }.get(slot) as Bitmap
                val authoredPixel = themeInputs.single()
                assertEquals("The private snapshot must predate in-place theming", authoredPixel, private.getPixel(0, 0))
                for (settings in listOf(original, original.copy(mode = ReadingMode.ADAPTIVE), original.copy(paper = true), original)) {
                    val probe = OfficePageStageProbe()
                    val output = OfficePageStageProbe.capture(probe) { session.renderPage(0, 320, settings, CancellationSignal()) }
                    try {
                        val mask = if (settings.mode == ReadingMode.ADAPTIVE) 0x00ff0000 else if (settings.paper) 0x0000ff00 else 0
                        assertEquals("Each theme sees original pixels exactly once", authoredPixel, themeInputs.last())
                        assertEquals(authoredPixel xor mask, output.getPixel(0, 0))
                        assertEquals(authoredPixel, private.getPixel(0, 0))
                        assertTrue(probe.calls[0].authoredRasterHit)
                        assertFalse(probe.calls[0].decodeAttempted)
                    } finally { output.recycle() }
                }
                for (mode in listOf(1, 2)) {
                    failureMode = mode
                    val probe = OfficePageStageProbe()
                    val expected = if (mode == 1) OperationCanceledException::class.java else java.io.IOException::class.java
                    val actual = assertThrows(expected) {
                        OfficePageStageProbe.capture(probe) { session.renderPage(0, 320, original, CancellationSignal()) }
                    }
                    if (mode == 2) assertSame(injected, actual)
                    val copy = requireNotNull(observed)
                    assertNotSame(private, copy)
                    assertTrue("Failed publication releases its own copy", copy.isRecycled)
                    assertFalse(private.isRecycled)
                    assertSame(slot, slotField.get(session))
                    assertTrue(probe.calls[0].authoredRasterHit)
                    assertTrue(probe.calls[0].copyOutCompleted)
                    assertFalse(probe.calls[0].decodeAttempted)
                    assertEquals(if (mode == 1) OfficePageStageProbe.CANCELLED else OfficePageStageProbe.FAILED, probe.calls[0].status)
                    failureMode = 0
                    session.renderPage(0, 320, original, CancellationSignal()).let { good ->
                        try { assertTrue(private.sameAs(good)) } finally { good.recycle() }
                    }
                }
                // A miss prepares a private copy BEFORE the virtual theme; failed completion must not publish it.
                for (mode in listOf(1, 2)) {
                    failureMode = mode
                    val probe = OfficePageStageProbe()
                    val expected = if (mode == 1) OperationCanceledException::class.java else java.io.IOException::class.java
                    val actual = assertThrows(expected) {
                        OfficePageStageProbe.capture(probe) { session.renderPage(0, 318 + mode, original, CancellationSignal()) }
                    }
                    if (mode == 2) assertSame(injected, actual)
                    assertTrue(probe.calls[0].decodeCompleted)
                    assertTrue(probe.calls[0].copyInCompleted)
                    assertFalse(probe.calls[0].authoredRasterStored)
                    assertNull("Failed pre-theme candidate remains unpublished", slotField.get(session))
                    assertTrue(requireNotNull(observed).isRecycled)
                    assertTrue(private.isRecycled)
                }
            }
        } finally { file.delete() }
    }

    @Test fun failedBitmapThenSuccessfulPagePublishesOnlyTheSuccessfulNote() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.OFFICE_WARNING_COMPLETION)
        DocRenderCore.configure(context)
        val file = File.createTempFile("office-note-completion-", ".fixture", context.cacheDir)
        try {
            instrumentation.context.assets.open("office/sample.pptx").use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            OfficeSession(file, "sample.pptx", "application/octet-stream", Document("PPTX"), CancellationSignal()).use { session ->
                @Suppress("UNCHECKED_CAST")
                val cache = OfficeSession::class.java.getDeclaredField("pages").apply { isAccessible = true }
                    .get(session) as MutableMap<Int, Any>
                val cached = requireNotNull(cache[0])
                val source = cached.javaClass.getDeclaredField("page").apply { isAccessible = true }
                    .get(cached) as DocRenderCore.RenderedPage
                val constructor = cached.javaClass.getDeclaredConstructor(Int::class.javaPrimitiveType,
                    DocRenderCore.RenderedPage::class.java).apply { isAccessible = true }
                fun receipt(note: String, bytes: ByteArray): Any {
                    val page = DocRenderCore.RenderedPage(source.format, source.width, source.height, source.page,
                        source.pageCount, note, bytes, source.state, source.rasterRegions, source.pageText)
                    return constructor.newInstance(DocRenderCore.SIDE_LIMIT, page)
                }
                val failed = "Authored failed-decode note"
                val accepted = "Authored successfully decoded note"
                val before = session.info
                cache[0] = receipt(failed, byteArrayOf(1, 2, 3))
                assertThrows(java.io.IOException::class.java) {
                    session.renderPage(0, minOf(720, source.width), original, CancellationSignal())
                }
                assertEquals(before, session.info)
                cache[0] = receipt(accepted, source.copyBytes())
                repeat(2) {
                    val image = session.renderPage(0, minOf(720, source.width), original, CancellationSignal())
                    image.recycle()
                }
                assertFalse(session.info.warnings.any { failed in it })
                assertEquals(1, session.info.warnings.count { it == accepted })
            }
        } finally { file.delete() }
    }

    @Test fun xlsxVisualMetadataKeepsExportWarningsOutOfPageAndWorksheetStates() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.OFFICE_WARNING_SCOPE)
        DocRenderCore.configure(context)
        val file = File.createTempFile("office-warning-scope-", ".fixture", context.cacheDir)
        try {
            instrumentation.context.assets.open("office/sample.xlsx").use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            val signal = CancellationSignal()
            val document = DocumentParser.parseDocument(file, "sample.xlsx") { signal.isCanceled }
            val exportWarning = "Text and JSON exports show stored cell values without spreadsheet number formats or charts; formulas are not recalculated."
            assertTrue("Fixture must exercise the actual parser warning", document.warnings.contains(exportWarning))
            OfficeSession(file, "sample.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                document, signal).use { session ->
                assertTrue("The real workbook must retain semantic text", session.info.textAvailable)
                assertFalse("Native worksheet print pages do not provide page-text metadata", session.info.supportsPageText)
                val workbookWarnings = requireNotNull(session.workbook(signal)).warnings
                assertTrue("The visual renderer must retain its own limitations", workbookWarnings.isNotEmpty())
                for (preview in listOf(true, false)) {
                    val state = documentState(session, preview, signal)
                    assertFalse("Resolving print pagination must not advertise unsupported page text", session.info.supportsPageText)
                    assertEquals(if (preview) "worksheet" else "page", state.getString("view"))
                    val warnings = state.getStringArrayList("warnings").orEmpty()
                    assertFalse("Visual metadata must not promote extraction-only notes", warnings.contains(exportWarning))
                    assertTrue("Saved-value/renderer limitations must survive", warnings.contains(workbookWarnings.first()))
                    assertEquals("TEXT_STRUCTURE", state.getString("textFidelity"))
                    assertTrue("Text clients must receive semantic omissions separately",
                        state.getStringArrayList("textWarnings").orEmpty().contains(exportWarning))
                }
                assertTrue("The unsupported text request must address a real print page", session.info.pageCount > 0)
                assertNull("Native XLSX page metadata is unsupported, not an empty text page", session.pageText(0, signal))
                assertEquals("TEXT_STRUCTURE", session.textInfo.fidelity)
                assertTrue(session.textInfo.warnings.containsAll(document.warnings))
                assertEquals("Text content must retain its existing export contract", document.toPlainText(), session.text(signal))
                val warnings = JSONObject(session.json(signal)).getJSONArray("warnings")
                assertEquals(document.warnings, List(warnings.length()) { warnings.getString(it) })
            }
            TextSession("fallback.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                document, signal).use { fallback ->
                assertTrue("A semantic fallback must retain its actual rendering limitations",
                    fallback.info.warnings.containsAll(document.warnings))
                assertEquals(fallback.info, fallback.textInfo)
                assertTrue("The same workbook's semantic fallback still provides page text", fallback.info.supportsPageText)
                assertTrue(fallback.info.textAvailable)
                val pages = (0 until fallback.pageCount(signal)).map { fallback.pageText(it, signal) }
                assertEquals("Fallback page text must preserve all stored workbook text", document.toPlainText(),
                    pages.joinToString("") { it.text })
                assertTrue("Fallback page text must retain actual selection geometry",
                    pages.all { it.complete && it.scope == PageTextScope.MEASURED } && pages.any { it.boxes.isNotEmpty() })
            }
        } finally { file.delete() }
    }

    @Test fun wordFitDimensionsSurviveRasterEvictionWithoutCrossingSessionOrCancel() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.WORD_FIT_DIMENSIONS)
        DocRenderCore.configure(context)
        val root = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "word-fit-dimensions-").toFile()
        val file = File(root, "four-pages.docx")
        val parked = File(root, "four-pages.parked")
        val store = DocumentFontStore(File(root, "fonts"), DocumentFontInspector { _, _ ->
            error("Empty font inventory")
        }, java.util.concurrent.Executor { it.run() })
        val signal = CancellationSignal()
        try {
            val body = (0..3).joinToString("") { index ->
                val pageBreak = if (index == 0) "" else "<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>"
                """$pageBreak<w:p><w:r><w:rPr><w:rFonts w:ascii="Source Sans 3" w:hAnsi="Source Sans 3"/>
                    <w:color w:val="000000"/></w:rPr><w:t>Reference dimensions page $index</w:t></w:r></w:p>"""
            }
            val xml = """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>
                $body<w:sectPr><w:pgSz w:w="12240" w:h="15840"/>
                <w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr></w:body></w:document>"""
            java.util.zip.ZipInputStream(instrumentation.context.assets.open("office/sample.docx")).use { input ->
                java.util.zip.ZipOutputStream(file.outputStream()).use { output ->
                    while (true) {
                        val entry = input.nextEntry ?: break
                        output.putNextEntry(java.util.zip.ZipEntry(entry.name))
                        if (entry.name == "word/document.xml") output.write(xml.toByteArray()) else input.copyTo(output)
                        output.closeEntry()
                    }
                }
            }
            val sourceHash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
            val sizesField = OfficeSession::class.java.getDeclaredField("wordBaseSizes").apply { isAccessible = true }
            val pagesField = OfficeSession::class.java.getDeclaredField("pages").apply { isAccessible = true }
            lateinit var oldFit: WordFitPageRenderer
            lateinit var oldSizes: Map<*, *>
            OfficeSession.open(file, file.name, "application/octet-stream", Document("DOCX"), signal,
                fonts = store.acquire {}).use { session ->
                assertEquals(4, session.info.pageCount)
                val fit = requireNotNull((session as DocumentFontPageRenderingSession).wordFitRenderer)
                oldFit = fit
                oldSizes = sizesField.get(session) as Map<*, *>
                val pages = pagesField.get(session) as Map<*, *>
                val firstSize = requireNotNull(oldSizes[0])
                val firstAspect = fit.fitPageAspect(0, signal)
                for (index in 1..3) assertTrue(fit.fitPageAspect(index, signal) > 0f)
                assertFalse("Fixture must evict page 0's encoded raster", pages.containsKey(0))
                assertTrue("Encoded raster retention stays at three pages", pages.size <= 3)
                // A parked private fixture is a native-read oracle used by the existing cache test below.
                // Do not substitute a missing file for a real source in production.
                assertTrue(file.renameTo(parked))
                try {
                    repeat(3) { assertEquals("Known fit dimensions must not start a native read", firstAspect,
                        fit.fitPageAspect(0, signal), 0f) }
                    assertSame(firstSize, oldSizes[0])
                    assertFalse("A metadata hit must not repopulate the encoded raster cache", pages.containsKey(0))
                    assertThrows(OperationCanceledException::class.java) {
                        fit.fitPageAspect(0, CancellationSignal().apply { cancel() })
                    }
                    assertThrows(IllegalArgumentException::class.java) { fit.fitPageAspect(4, signal) }
                    assertThrows(java.io.IOException::class.java) {
                        fit.renderFitPage(0, 360, original, signal)
                    }
                    assertThrows(java.io.IOException::class.java) {
                        (fit as WordDisplayRenderer).readerBase(0, 360, ThemeSettings(ReadingMode.ADAPTIVE), 77L, true, signal)
                    }
                } finally { assertTrue("Restore the private source before further rendering", parked.renameTo(file)) }

                val semantic = (fit as WordDisplayRenderer).readerBase(0, 360, ThemeSettings(ReadingMode.ADAPTIVE), 77L, true, signal)
                try {
                    val base = requireNotNull(semantic.wordBase)
                    assertTrue("Dimensions must not substitute an authored raster for semantic eligibility", base.context.semanticApplied)
                    assertEquals(file.absolutePath, base.full.stamp.inputPath)
                    assertEquals((session as DocumentFontRefreshableSession).documentFontGeneration, base.full.stamp.fontGeneration)
                    assertEquals(77L, base.full.stamp.state.generation)
                } finally { semantic.bitmap.recycle() }
                (session as DocumentFontRefreshableSession).prepareFontRefresh(store.acquire {}, signal).use { replacement ->
                    val freshFit = requireNotNull((replacement.session as DocumentFontPageRenderingSession).wordFitRenderer)
                    val freshSizes = sizesField.get(replacement.session) as Map<*, *>
                    assertNotSame(oldSizes, freshSizes)
                    assertEquals("A replacement initializes only its own page 0 dimensions", setOf(0), freshSizes.keys)
                    assertTrue(file.renameTo(parked))
                    try {
                        assertEquals(firstAspect, freshFit.fitPageAspect(0, signal), 0f)
                        assertThrows(java.io.IOException::class.java) { freshFit.fitPageAspect(1, signal) }
                        assertTrue("The old owner still has its separately accepted dimensions", fit.fitPageAspect(1, signal) > 0f)
                    } finally { assertTrue(parked.renameTo(file)) }
                }
                assertTrue(oldSizes.size <= DocRenderCore.PAGE_LIMIT)
            }
            assertTrue("Close releases all retained reference dimensions", oldSizes.isEmpty())
            assertThrows(IllegalStateException::class.java) { oldFit.fitPageAspect(0, signal) }
            assertEquals(sourceHash, MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString())
        } finally {
            if (parked.exists() && !file.exists()) parked.renameTo(file)
            root.deleteRecursively()
        }
    }

    @Test fun wordMixedPageAspectSurvivesFitEvictionZoomAndReaderPaletteChanges() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.WORD_MIXED_PAGE_ASPECT)
        DocRenderCore.configure(context)
        val root = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "word-mixed-aspect-").toFile()
        val file = File(root, "mixed-pages.docx")
        val store = DocumentFontStore(File(root, "fonts"), DocumentFontInspector { _, _ ->
            error("Empty font inventory")
        }, java.util.concurrent.Executor { it.run() })
        val signal = CancellationSignal()
        try {
            fun section(landscape: Boolean): String {
                val width = if (landscape) 15840 else 12240
                val height = if (landscape) 12240 else 15840
                return """<w:sectPr><w:type w:val="nextPage"/><w:pgSz w:w="$width" w:h="$height"/>
                    <w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr>"""
            }
            val body = (0..3).joinToString("") { index ->
                val properties = if (index < 3) "<w:pPr>${section(index == 1)}</w:pPr>" else ""
                """<w:p>$properties<w:r><w:rPr><w:rFonts w:ascii="Source Sans 3" w:hAnsi="Source Sans 3"/>
                    <w:color w:val="000000"/></w:rPr><w:t>Mixed reference page $index</w:t></w:r></w:p>"""
            }
            val xml = """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>
                $body${section(false)}</w:body></w:document>"""
            java.util.zip.ZipInputStream(instrumentation.context.assets.open("office/sample.docx")).use { input ->
                java.util.zip.ZipOutputStream(file.outputStream()).use { output ->
                    while (true) {
                        val entry = input.nextEntry ?: break
                        output.putNextEntry(java.util.zip.ZipEntry(entry.name))
                        if (entry.name == "word/document.xml") output.write(xml.toByteArray()) else input.copyTo(output)
                        output.closeEntry()
                    }
                }
            }
            val sourceHash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
            try {
                OfficeSession.open(file, file.name, "application/octet-stream", Document("DOCX"), signal,
                    fonts = store.acquire {}).use { session ->
                    assertEquals("Four sections must produce four genuinely sized pages", 4, session.info.pageCount)
                    val fit = requireNotNull((session as DocumentFontPageRenderingSession).wordFitRenderer)
                    val reader = fit as WordDisplayRenderer
                    val sizes = OfficeSession::class.java.getDeclaredField("wordBaseSizes")
                        .apply { isAccessible = true }.get(session) as Map<*, *>
                    val pages = OfficeSession::class.java.getDeclaredField("pages")
                        .apply { isAccessible = true }.get(session) as Map<*, *>
                    val portrait = fit.fitPageAspect(0, signal)
                    val landscape = fit.fitPageAspect(1, signal)
                    assertTrue("First page must be portrait", portrait > 1f)
                    assertTrue("Non-first page must actually be landscape", landscape < 1f)
                    val reference = requireNotNull(sizes[1]) as android.util.Size
                    assertEquals(reference.height.toFloat() / reference.width, landscape, 0f)
                    for (index in 2..3) fit.fitPageAspect(index, signal)
                    // Metadata-only page 0 lookup would not advance the raster LRU; render its authored pixels.
                    fit.renderFitPage(0, 360, original, signal).bitmap.recycle()
                    assertFalse("Non-first page's authored raster must be evicted", pages.containsKey(1))
                    assertEquals(landscape, fit.fitPageAspect(1, signal), 0f)
                    assertFalse("Warm fit lookup must remain metadata-only", pages.containsKey(1))

                    // Reproduce fit then non-fit source calls while changing the reader palette as well.
                    for ((mode, width) in listOf(ReadingMode.ADAPTIVE to 360, ReadingMode.INVERT to 1600)) {
                        val settings = ThemeSettings(mode)
                        val isFit = width == 360
                        if (!isFit) {
                            // ReaderModel asks pageAspect before requesting the non-fit raster.
                            assertEquals("Zoom must not substitute page 0's aspect", landscape,
                                session.pageAspect(1, signal), 0f)
                            assertTrue("Zoom must cross the reference raster tier", width > reference.width)
                        }
                        val rendered = reader.readerBase(1, width, settings, width.toLong(), isFit, signal)
                        try {
                            val retained = requireNotNull(rendered.wordBase)
                            val colors = app.smallthingz.alldoc.theme.DocumentColors.palette(settings)
                            assertEquals(DocRenderCore.WordReaderPalette(colors.background, colors.foreground),
                                retained.context.palette)
                            assertEquals(1, retained.full.stamp.state.page)
                            assertEquals(width.toLong(), retained.full.stamp.state.generation)
                            assertTrue("Rendered content must retain landscape geometry",
                                rendered.bitmap.width > rendered.bitmap.height)
                            assertFalse("Reader raster must not populate the authored cache", pages.containsKey(1))
                            assertSame("Palette/tier must not replace the authored reference", reference, sizes[1])
                            assertEquals("Reference layout must survive semantic fit/zoom", landscape,
                                session.pageAspect(1, signal), 0f)
                        } finally { rendered.bitmap.recycle() }
                    }
                    // A cached higher authored tier must also defer to the stable reference aspect.
                    fit.renderFitPage(1, 1600, original, signal).bitmap.recycle()
                    val cached = requireNotNull(pages[1])
                    assertEquals(DocRenderCore.SIDE_LIMIT, cached.javaClass.getDeclaredField("side")
                        .apply { isAccessible = true }.getInt(cached))
                    assertSame(reference, sizes[1])
                    assertEquals(landscape, session.pageAspect(1, signal), 0f)
                    assertEquals(landscape, fit.fitPageAspect(1, signal), 0f)
                }
            } finally {
                assertEquals("Source bytes must remain unchanged", sourceHash,
                    MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString())
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun officeDetailRerendersNativelyAndReusesItsBoundedCache() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.OFFICE_DETAIL_CACHE)
        DocRenderCore.configure(context)
        for (name in listOf("sample.docx", "sample.pptx", "sample.xlsx")) {
            val file = File.createTempFile("office-detail-", ".fixture", context.cacheDir)
            try {
                instrumentation.context.assets.open("office/$name").use { input -> file.outputStream().use { input.copyTo(it) } }
                OfficeSession(file, name, "application/octet-stream", Document(name.substringAfterLast('.'), warnings = listOf("Text and structure preview; page layout, drawings and embedded objects are omitted.", "Semantic export warning")), CancellationSignal()).use { session ->
                    assertEquals("VISUAL_BEST_EFFORT", session.info.fidelity)
                    assertFalse(session.info.warnings.any { it.startsWith("Text and structure preview;") })
                    assertFalse(session.info.warnings.contains("Semantic export warning"))
                    assertTrue(session.textInfo.warnings.contains("Semantic export warning"))
                    val cache = OfficeSession::class.java.getDeclaredField("pages").apply { isAccessible = true }.get(session) as Map<*, *>
                    if (name.endsWith(".xlsx")) {
                        assertTrue(session.info.supportsSheets)
                        assertEquals("Opening a workbook must not paginate its print area", 0, session.info.pageCount)
                        assertTrue(cache.isEmpty())
                        assertFalse(requireNotNull(session.workbook(CancellationSignal())).sheets.isEmpty())
                        assertThrows(OperationCanceledException::class.java) {
                            session.printInfo(CancellationSignal().apply { cancel() })
                        }
                        assertEquals(0, session.info.pageCount)
                    }
                    val count = session.printInfo(CancellationSignal()).pageCount
                    assertTrue(count > 0)
                    val initial = requireNotNull(cache[0])
                    assertEquals(1400, initial.javaClass.getDeclaredField("side").apply { isAccessible = true }.getInt(initial))
                    val firstPage = initial.javaClass.getDeclaredField("page").apply { isAccessible = true }.get(initial) as DocRenderCore.RenderedPage
                    assertTrue("Renderer fidelity notice must be retained", firstPage.note.isNotBlank())
                    assertTrue(session.info.warnings.contains(firstPage.note))
                    assertTrue(documentState(session, false, CancellationSignal()).getStringArrayList("warnings")
                        .orEmpty().contains(firstPage.note))
                    val baseWidth = minOf(1080, firstPage.width)
                    // A request covered by actual cached pixels must not launch another native read.
                    val parked = File(file.parentFile, file.name + ".parked")
                    assertFalse(parked.exists())
                    assertTrue(file.renameTo(parked))
                    val base = try { session.renderPage(0, baseWidth, original, CancellationSignal()) }
                        finally { assertTrue("Restore the owned fixture", parked.renameTo(file)) }
                    try {
                        assertSame("Covered widths reuse the native base receipt", initial, cache[0])
                        assertEquals(baseWidth, base.width)
                        val viewport = session.renderPage(0, 1080, original, CancellationSignal())
                        try {
                            assertEquals("Portrait pages need enough pixels at fit width", 1080, viewport.width)
                            if (firstPage.width < 1080) assertNotSame("A short portrait base must refine", initial, cache[0])
                            else assertSame("Landscape fit pages keep their warm base", initial, cache[0])
                        } finally { viewport.recycle() }
                        val detail = session.renderPage(0, 2160, original, CancellationSignal())
                        try {
                            assertNotSame("2160 detail must replace the native base receipt", initial, cache[0])
                            val upgraded = requireNotNull(cache[0])
                            assertEquals(DocRenderCore.SIDE_LIMIT, upgraded.javaClass.getDeclaredField("side").apply { isAccessible = true }.getInt(upgraded))
                            assertTrue("$name detail remained at the base resolution", detail.width > 1400)
                            assertTrue(detail.width > base.width && detail.height > base.height)
                            assertTrue(detail.width.toLong() * detail.height <= 8_000_000)
                            val enlarged = Bitmap.createScaledBitmap(base, detail.width, detail.height, true)
                            try { assertFalse("$name detail merely enlarged the base bitmap", enlarged.sameAs(detail)) }
                            finally { enlarged.recycle() }
                        } finally { detail.recycle() }
                    } finally { base.recycle() }
                    val cached = requireNotNull(cache[0])
                    val repeated = session.renderPage(0, 2160, original, CancellationSignal())
                    repeated.recycle()
                    assertSame("Same detail must reuse encoded output", cached, cache[0])
                    val smaller = session.renderPage(0, 320, original, CancellationSignal())
                    smaller.recycle()
                    assertSame("Smaller requests must reuse the detail tier", cached, cache[0])
                    assertTrue(cache.size <= 3)
                    assertTrue(cache.values.sumOf { entry ->
                        (entry!!.javaClass.getDeclaredField("page").apply { isAccessible = true }.get(entry) as DocRenderCore.RenderedPage).encodedBytes()
                    } <= 4 * 1024 * 1024)
                    assertEquals(count, session.info.pageCount)
                    assertThrows(OperationCanceledException::class.java) {
                        session.renderPage(0, 2400, original, CancellationSignal().apply { cancel() })
                    }
                    assertSame("Cancelled refinement must retain the usable cache", cached, cache[0])
                }
            } finally { file.delete() }
        }
    }

    @Test(timeout = 20_000) fun nativeWorkbookCopiesTheExactSavedCellRange() {
        val deadline = SystemClock.elapsedRealtime() + 18_000L
        val signal = CancellationSignal()
        val timer = Executors.newSingleThreadScheduledExecutor()
        try {
            timer.schedule({ signal.cancel() }, (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            DocRenderCore.configure(context)
            val file = File.createTempFile("office-selection-", ".fixture", context.cacheDir)
            try {
                instrumentation.context.assets.open("office/sample.xlsx").use { input ->
                    file.outputStream().use { input.copyTo(it) }
                }
                signal.throwIfCanceled()
                OfficeSession(file, "sample.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    Document("XLSX"), signal).use { session ->
                    val sheet = requireNotNull(session.workbook(signal)).sheets.single()
                    assertEquals("Costs", sheet.name)
                    assertTrue(requireNotNull(session.sheetGeometry(sheet.index, signal)).merges.isEmpty())
                    assertEquals("Item\tAmount\nReader\t42\nRenderer\t7\n",
                        session.sheetText(SheetCellRange(sheet.index, 0, 0, 2, 1), signal))
                    assertEquals("42\n", session.sheetText(SheetCellRange(sheet.index, 1, 1), signal))
                    assertEquals("Selection extraction must not initialize print pages", 0, session.info.pageCount)
                }
            } finally { file.delete() }
            signal.throwIfCanceled()
            check(SystemClock.elapsedRealtime() < deadline) { "Native workbook copy fixture deadline expired" }
        } finally {
            timer.shutdownNow()
            signal.cancel()
        }
    }

    @Test fun sparseWorkbookOpensWithoutLayingOutItsLargePrintArea() {
        DocRenderCore.configure(context)
        val file = File.createTempFile("office-sparse-", ".fixture", context.cacheDir)
        try {
            java.util.zip.ZipInputStream(instrumentation.context.assets.open("office/sample.xlsx")).use { input ->
                java.util.zip.ZipOutputStream(file.outputStream()).use { output ->
                    while (true) {
                        val entry = input.nextEntry ?: break
                        output.putNextEntry(java.util.zip.ZipEntry(entry.name))
                        if (entry.name == "xl/worksheets/sheet1.xml") {
                            output.write(("<worksheet xmlns='http://schemas.openxmlformats.org/spreadsheetml/2006/main'>" +
                                "<dimension ref='A1:AZ12000'/><sheetData><row r='1'><c r='A1' t='inlineStr'><is><t>Start</t></is></c></row>" +
                                "<row r='12000'><c r='AZ12000'><v>42</v></c></row></sheetData></worksheet>").toByteArray())
                        } else input.copyTo(output)
                        output.closeEntry(); input.closeEntry()
                    }
                }
            }
            OfficeSession(file, "sparse.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                Document("XLSX"), CancellationSignal()).use { session ->
                assertEquals(0, session.info.pageCount)
                val workbook = requireNotNull(session.workbook(CancellationSignal()))
                val first = workbook.sheets.first()
                val geometry = requireNotNull(session.sheetGeometry(first.index, CancellationSignal()))
                assertTrue(geometry.sheet.rowCount >= 12000)
                assertTrue(geometry.sheet.columnCount >= 52)
                val viewport = SheetViewport(first.index, 0.0, 0.0, 1.0, 720, 720)
                val image = session.renderSheet(viewport, original, CancellationSignal())
                try { assertEquals(720, image.width); assertEquals(720, image.height) }
                finally { image.recycle() }
                assertEquals("Grid rendering must not initialize print pages", 0, session.info.pageCount)
                val cache = OfficeSession::class.java.getDeclaredField("pages").apply { isAccessible = true }.get(session) as Map<*, *>
                assertTrue(cache.isEmpty())
            }
        } finally { file.delete() }
    }

    @Test fun officeRegionsRasterizeTheRequestedContentWithoutReplacingFullPageState() {
        DocRenderCore.configure(context)
        for (name in listOf("sample.docx", "sample.pptx", "sample.xlsx")) {
            val file = File.createTempFile("office-region-", ".fixture", context.cacheDir)
            try {
                instrumentation.context.assets.open("office/$name").use { input -> file.outputStream().use { input.copyTo(it) } }
                OfficeSession(file, name, "application/octet-stream", Document(name.substringAfterLast('.')), CancellationSignal()).use { session ->
                    val pages = session.printInfo(CancellationSignal()).pageCount
                    val aspect = session.pageAspect(0, CancellationSignal())
                    val cache = OfficeSession::class.java.getDeclaredField("pages").apply { isAccessible = true }.get(session) as Map<*, *>
                    val full = requireNotNull(cache[0])
                    val fullHints = session.rasterRegions(0, CancellationSignal())
                    val region = PageRegion(.05f, .05f, .25f, .25f, 800, (800 * aspect).roundToInt())
                    val detail = requireNotNull(session.renderRegion(0, region, original, CancellationSignal()))
                    try {
                        assertEquals(region.width, detail.width)
                        assertEquals(region.height, detail.height)
                        assertTrue(detail.allocationByteCount <= PageRegion.MAX_PIXELS * 4)
                        val other = requireNotNull(session.renderRegion(0,
                            region.copy(left = .55f, top = .55f, right = .75f, bottom = .75f), original, CancellationSignal()))
                        try { assertFalse("$name must render the selected region, not a cached full page", detail.sameAs(other)) }
                        finally { other.recycle() }
                    } finally { detail.recycle() }
                    assertEquals(pages, session.pageCount(CancellationSignal()))
                    assertEquals(aspect, session.pageAspect(0, CancellationSignal()))
                    assertEquals(fullHints, session.rasterRegions(0, CancellationSignal()))
                    assertSame("Viewport output cannot replace the full-page cache", full, cache[0])
                    assertThrows(OperationCanceledException::class.java) {
                        session.renderRegion(0, region, original, CancellationSignal().apply { cancel() })
                    }
                    assertSame(full, cache[0])
                    if (name.endsWith(".pptx")) {
                        val settings = ThemeSettings(ReadingMode.ADAPTIVE)
                        for (width in listOf(320, 640)) {
                            val baseline = session.renderPage(0, width, original, CancellationSignal())
                            try {
                                val appeared = session.renderPage(0, width, settings, CancellationSignal())
                                try { assertTrue("Page pixels at width $width", baseline.sameAs(appeared)) }
                                finally { appeared.recycle() }
                            } finally { baseline.recycle() }
                            assertNull(session.pageThemeContext(0, settings, CancellationSignal()))
                        }
                        val source = session.renderPage(0, 320, original, CancellationSignal())
                        val cachedSource = cache[0]
                        val parked = File(file.parentFile, file.name + ".parked")
                        try {
                            assertFalse(parked.exists())
                            assertTrue(file.renameTo(parked))
                            try {
                                assertSame(source, session.themePage(0, source, settings, CancellationSignal()))
                                assertFalse(source.isRecycled)
                                assertNull(session.pageThemeContext(0, settings, CancellationSignal()))
                            } finally { assertTrue("Restore the owned fixture", parked.renameTo(file)) }
                        } finally { source.recycle() }
                        assertSame("Appearance cannot replace the full-page receipt", cachedSource, cache[0])
                        assertEquals(fullHints, session.rasterRegions(0, CancellationSignal()))
                        val cancelled = session.renderPage(0, 320, original, CancellationSignal())
                        val cachedBeforeCancel = cache[0]
                        assertThrows(OperationCanceledException::class.java) {
                            session.themePage(0, cancelled, settings, CancellationSignal().apply { cancel() })
                        }
                        assertTrue("Cancelled theming releases its adopted bitmap", cancelled.isRecycled)
                        assertSame(cachedBeforeCancel, cache[0])
                        session.renderPage(1, 320, settings, CancellationSignal()).recycle()
                        assertNull(session.pageThemeContext(0, settings, CancellationSignal()))
                        assertNull(session.pageThemeContext(1, settings, CancellationSignal()))
                        val cachedPages = cache.toMap()
                        for (viewport in listOf(region, region.copy(width = region.width / 2, height = region.height / 2))) {
                            val baseline = requireNotNull(session.renderRegion(0, viewport, original, CancellationSignal()))
                            try {
                                for (appearance in listOf(settings, ThemeSettings(ReadingMode.INVERT))) {
                                    val appeared = requireNotNull(session.renderRegionWithContext(0, viewport, appearance,
                                        CancellationSignal(), null))
                                    try {
                                        assertEquals(viewport.width, appeared.width)
                                        assertEquals(viewport.height, appeared.height)
                                        assertTrue("Detail pixels at width ${viewport.width} with $appearance", baseline.sameAs(appeared))
                                    } finally { appeared.recycle() }
                                }
                            } finally { baseline.recycle() }
                        }
                        assertEquals("Detail cannot replace either full-page receipt", cachedPages, cache)
                        assertNull(session.pageThemeContext(1, settings, CancellationSignal()))
                    }
                }
            } finally { file.delete() }
        }
    }

    @Test fun noteMetadataTracksLazyPrintResolutionWithoutLosingItsCapabilities() {
        var calls = 0
        val delegate = object : DocumentSession {
            override var info = DocumentInfo("Workbook", "application/octet-stream", "XLSX", 0, true,
                "VISUAL_BEST_EFFORT", supportsSheets = true)
            override fun pageCount(signal: CancellationSignal): Int {
                signal.throwIfCanceled(); calls++
                info = info.copy(pageCount = 7, warnings = listOf("Print layout warning"))
                return 7
            }
            override fun text(signal: CancellationSignal) = ""
            override fun json(signal: CancellationSignal) = "{}"
            override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap = error("Not needed")
            override fun close() = Unit
        }
        withDocumentNotes(delegate, File(context.cacheDir, "metadata-only.xlsx")).use { session ->
            assertEquals(0, session.info.pageCount)
            assertEquals(0, calls)
            val print = session.printInfo(CancellationSignal())
            assertEquals(7, print.pageCount)
            assertTrue(print.supportsNotes && print.supportsSheets)
            assertEquals(listOf("Print layout warning"), print.warnings)
            assertEquals(print, session.info)
            assertEquals(1, calls)
        }
    }

    @Test fun embeddedDocumentPreviewUsesAvailableSourceDetailWithoutUpscaling() {
        val file = File.createTempFile("embedded-preview-", ".jpg", context.cacheDir)
        try {
            val source = Bitmap.createBitmap(2400, 1600, Bitmap.Config.ARGB_8888)
            try {
                source.eraseColor(Color.WHITE)
                val canvas = Canvas(source)
                val ink = Paint().apply { color = Color.BLACK; strokeWidth = 2f }
                for (x in 0 until source.width step 9) canvas.drawLine(x.toFloat(), 0f, x.toFloat(), source.height.toFloat(), ink)
                file.outputStream().use { assertTrue(source.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
            } finally { source.recycle() }
            ImageSession(file, "Saved Keynote preview", "image/jpeg", CancellationSignal()).use { session ->
                assertNull("No decode solely to discover hints", session.rasterRegions(0, CancellationSignal()))
                for ((requested, expected) in listOf(1000 to 1000, 2000 to 2000, 4096 to 2400)) {
                    val image = session.renderPage(0, requested, original, CancellationSignal())
                    try {
                        assertEquals(expected, image.width)
                        assertFalse(image.hasAlpha())
                        assertEquals(listOf(RasterRegion(0f, 0f, 1f, 1f)), session.rasterRegions(0, CancellationSignal()))
                        assertTrue(image.width.toLong() * image.height <= 8_000_000)
                    } finally { image.recycle() }
                }
                val parked = File(file.parentFile, file.name + ".parked")
                assertFalse(parked.exists())
                assertTrue(file.renameTo(parked))
                try {
                    assertEquals("Hints reuse decoded opacity without reopening the preview",
                        listOf(RasterRegion(0f, 0f, 1f, 1f)), session.rasterRegions(0, CancellationSignal()))
                    assertThrows(OperationCanceledException::class.java) {
                        session.rasterRegions(0, CancellationSignal().apply { cancel() })
                    }
                } finally { assertTrue("Restore the owned fixture", parked.renameTo(file)) }
                assertThrows(OperationCanceledException::class.java) {
                    session.renderPage(0, 2000, original, CancellationSignal().apply { cancel() })
                }
            }
        } finally { file.delete() }
    }

    @Test fun transparentEmbeddedPreviewDoesNotClaimAnOpaqueRasterFootprint() {
        val file = File.createTempFile("embedded-alpha-", ".png", context.cacheDir)
        try {
            val source = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888)
            try {
                source.eraseColor(Color.TRANSPARENT)
                Canvas(source).drawRect(4f, 4f, 28f, 20f, Paint().apply { color = Color.WHITE })
                file.outputStream().use { assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { source.recycle() }
            ImageSession(file, "Saved transparent preview", "image/png", CancellationSignal()).use { session ->
                assertNull(session.rasterRegions(0, CancellationSignal()))
                val image = session.renderPage(0, 32, original, CancellationSignal())
                try {
                    assertTrue(image.hasAlpha())
                    assertEquals(0, Color.alpha(image.getPixel(0, 0)))
                    assertEquals(Color.WHITE, image.getPixel(16, 12))
                    assertNull("Opacity is uncertain, so AUTO must retain its unknown-input path",
                        session.rasterRegions(0, CancellationSignal()))
                } finally { image.recycle() }
            }
        } finally { file.delete() }
    }
}
