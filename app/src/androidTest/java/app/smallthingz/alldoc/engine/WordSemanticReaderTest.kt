package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.core.Document
import app.smallthingz.alldoc.render.DocRenderCore
import app.smallthingz.alldoc.render.WordReaderStamp
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.ceil
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Each method is a separate physical-test window; no user documents or activity capture. */
@RunWith(AndroidJUnit4::class)
class WordSemanticReaderTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val original = ThemeSettings(ReadingMode.ORIGINAL)
    private val dark = ThemeSettings(ReadingMode.ADAPTIVE)
    private val green = Color.rgb(10, 200, 30)

    @Test fun plainWordKeepsSemanticGlyphInkAtTwoDetailScales() = checkWord(false)
    @Test fun mixedPictureKeepsAuthoredColorsAndOffPictureGlyphDecisionAtTwoDetailScales() = checkWord(true)

    private enum class HeadingPalette(val label: String, val heading: String, val body: String, val paper: String) {
        BLACK("black", "4C7B8E", "EEEEEE", "000000"),
        TINTED("tinted", "628B9D", "E8EAF0", "211E18");

        val headingInk = Color.parseColor("#" + heading)
        val bodyInk = Color.parseColor("#" + body)
        val paperInk = Color.parseColor("#" + paper)
    }

    @Test(timeout = 20_000) fun blackHeadingMatchesAuthoredControlAtBaseAndZoom() =
        checkHeading(HeadingPalette.BLACK, nativeOnly = false)

    @Test(timeout = 20_000) fun tintedHeadingMatchesAuthoredControlAtBaseAndZoom() =
        checkHeading(HeadingPalette.TINTED, nativeOnly = false)

    @Test(timeout = 20_000) fun blackHeadingHasExactNativeInkEndpoints() =
        checkHeading(HeadingPalette.BLACK, nativeOnly = true)

    @Test(timeout = 20_000) fun tintedHeadingHasExactNativeInkEndpoints() =
        checkHeading(HeadingPalette.TINTED, nativeOnly = true)

    private inline fun <T> Bitmap.owned(block: (Bitmap) -> T): T =
        try { block(this) } finally { recycle() }

    private inner class HeadingEvidence(
        val dir: File, val palette: HeadingPalette, val sourceHash: String, val controlHash: String,
    ) {
        val phases = mutableListOf<JSONObject>()

        fun record(phase: String, source: Bitmap, control: Bitmap, reader: Bitmap, applied: Boolean,
            fullSide: Int, region: PageRegion? = null) {
            save(dir, "$phase-source-authored", source, false, region, sourceHash)
            save(dir, "$phase-control-authored", control, false, region, controlHash)
            save(dir, "$phase-reader", reader, applied, region, sourceHash)
            val result = headingPixelDiagnostics(source, control, reader, palette.headingInk, palette.bodyInk,
                palette.paperInk, phase).put("palette", palette.label).put("semanticApplied", applied)
                .put("sourceSha256", sourceHash).put("controlSha256", controlHash)
                .put("readerFullSide", fullSide).put("directory", dir.name)
                .put("endpointScope", if (phase == "native") "native-grid" else "diagnostic-only")
            val expectedWidth = region?.width ?: if (phase == "native") 1082 else 612
            val expectedHeight = region?.height ?: if (phase == "native") 1400 else 791
            result.put("expectedWidth", expectedWidth).put("expectedHeight", expectedHeight)
                .put("expectedGrid", source.width == expectedWidth && source.height == expectedHeight)
            File(dir, "$phase-diagnostics.json").writeText(result.toString())
            instrumentation.sendStatus(2, Bundle().apply {
                putString("stream", "ALLDOC_WORD_HEADING_DIAGNOSTICS $result\n")
            })
            phases += result
        }

        fun verify(nativeOnly: Boolean) {
            val expected = if (nativeOnly) listOf("native") else listOf("native", "full", "2x", "4x")
            assertEquals(expected, phases.map { it.getString("phase") })
            for (result in phases) {
                val phase = result.getString("phase")
                val message = "${dir.name}/$phase-diagnostics.json"
                assertEquals(message, 1400, result.getInt("readerFullSide"))
                assertTrue(message, result.getBoolean("expectedGrid") && result.getBoolean("dimensionsMatch"))
                assertTrue("$message semantic admission", result.getBoolean("semanticApplied"))
                assertTrue("$message control ink and paper", result.getBoolean("controlHasInkAndPaper"))
                assertTrue("$message exact control/reader pixels", result.getBoolean("pixelsMatch"))
                if (phase == "native") assertTrue("$message solid endpoints", result.getBoolean("endpointsMatch"))
            }
        }
    }

    // Decode the producer PNG itself on all three paths. No density, sampling or display resize.
    private fun DocRenderCore.RenderedPage.nativeBitmap(): Bitmap {
        val bytes = cachedBytes()
        return requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
    }

    private fun recordNativeHeading(source: File, control: File, session: DocumentSession,
        settings: ThemeSettings, signal: CancellationSignal, evidence: HeadingEvidence) {
        val poll = DocRenderCore.Check { signal.isCanceled || Thread.currentThread().isInterrupted }
        fun state(file: File) = DocRenderCore.ViewState(0, 23L, file.absolutePath)
        fun authored(file: File) = DocRenderCore.renderFile(file, file.name, state(file), 1400, poll).nativeBitmap()
        val colors = DocumentColors.palette(settings)
        val generation = (session as DocumentFontRefreshableSession).documentFontGeneration
        val stamp = WordReaderStamp(source.absolutePath, state(source), session, generation,
            DocRenderCore.WordReaderPalette(colors.background, colors.foreground))
        authored(source).owned { original ->
            authored(control).owned { reference ->
                // All three requests use packaged fonts. This full reader command returns its raw page and receipt.
                val (page, base) = DocRenderCore.renderWordReader(stamp, 1400, null, null, null, poll)
                page.nativeBitmap().owned { reader ->
                    evidence.record("native", original, reference, reader, base.context.semanticApplied, base.full.side)
                }
            }
        }
    }

    private fun recordHeadingDisplay(session: DocumentSession, control: DocumentSession, word: WordDisplayRenderer,
        before: Bitmap, text: PageText, settings: ThemeSettings, signal: CancellationSignal, evidence: HeadingEvidence) {
        val rendered = word.readerBase(0, 612, settings, 23L, false, signal)
        rendered.bitmap.owned { reader ->
            val base = rendered.wordBase
            control.renderPrintPageWithText(0, 612, false, signal).bitmap.owned { reference ->
                evidence.record("full", before, reference, reader, base?.context?.semanticApplied == true,
                    base?.full?.side ?: -1)
            }
            val retained = requireNotNull(base) { "Missing retained base after native and full captures" }
            val words = listOf("Guide", "MMMM").map { label ->
                text.boxes.single { text.text.substring(it.start, it.end) == label }
            }
            val bounds = floatArrayOf((words.minOf { it.left } - 4f / 612).coerceAtLeast(0f),
                (words.minOf { it.top } - 4f / 792).coerceAtLeast(0f),
                (words.maxOf { it.right } + 4f / 612).coerceAtMost(1f),
                (words.maxOf { it.bottom } + 4f / 792).coerceAtMost(1f))
            for (scale in listOf(2, 4)) {
                val crop = region(bounds, scale)
                requireNotNull(session.renderRegion(0, crop, original, signal)).owned { authored ->
                    requireNotNull(control.renderRegion(0, crop, original, signal)).owned { reference ->
                        word.readerDetail(retained, crop, signal).owned { detail ->
                            evidence.record("${scale}x", authored, reference, detail, retained.context.semanticApplied,
                                retained.full.side, crop)
                        }
                    }
                }
            }
        }
    }

    private fun checkHeading(palette: HeadingPalette, nativeOnly: Boolean) {
        DocRenderCore.configure(context)
        val scope = if (nativeOnly) "native" else "display"
        val nonce = InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce")
            ?: UUID.randomUUID().toString().replace("-", "")
        val dir = requireNotNull(evidenceDirectory("heading-${palette.label}-$scope", nonce))
        val root = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "word-heading-").toFile()
        val signal = CancellationSignal()
        val timer = Handler(Looper.getMainLooper())
        val cancel = Runnable { signal.cancel() }
        try {
            check(timer.postDelayed(cancel, 18_000L))
            val source = File(root, "heading.docx")
            val control = File(root, "control.docx")
            fixture(source, mixed = false, heading = true)
            fixture(control, mixed = false, heading = true, control = palette)
            val evidence = HeadingEvidence(dir, palette, sha(source.readBytes()), sha(control.readBytes()))
            val settings = if (palette == HeadingPalette.BLACK) dark else dark.copy(paper = true, tint = true)
            OfficeSession.open(source, source.name, "application/octet-stream", Document("DOCX"), signal).use { session ->
                recordNativeHeading(source, control, session, settings, signal, evidence)
                if (!nativeOnly) {
                    val word = (session as DocumentFontPageRenderingSession).wordFitRenderer as WordDisplayRenderer
                    val text = requireNotNull(session.pageText(0, signal))
                    val before = session.renderPrintPageWithText(0, 612, false, signal)
                    before.bitmap.owned { originalPrint ->
                        OfficeSession.open(control, control.name, "application/octet-stream", Document("DOCX"), signal).use { reference ->
                            val controlText = reference.pageText(0, signal)
                            recordHeadingDisplay(session, reference, word, originalPrint, text, settings, signal, evidence)
                            assertEquals("Matched control text and geometry", text, controlText)
                        }
                        val after = session.renderPrintPageWithText(0, 612, false, signal)
                        after.bitmap.owned { print ->
                            assertTrue("Original print unchanged", originalPrint.sameAs(print))
                            assertEquals(before.text?.fonts?.map { it.cids }, after.text?.fonts?.map { it.cids })
                        }
                    }
                    assertEquals("Original page text and geometry unchanged", text, session.pageText(0, signal))
                }
            }
            assertEquals("Source unchanged", evidence.sourceHash, sha(source.readBytes()))
            assertEquals("Authored control unchanged", evidence.controlHash, sha(control.readBytes()))
            val actual = DocumentColors.palette(settings)
            assertEquals(palette.paperInk, actual.background)
            assertEquals(palette.bodyInk, actual.foreground)
            assertTrue(DocumentColors.contrast(palette.headingInk, actual.background) >= 4.5)
            signal.throwIfCanceled()
            evidence.verify(nativeOnly)
        } finally {
            timer.removeCallbacks(cancel)
            signal.cancel()
            root.deleteRecursively()
        }
    }

    @Test fun opaquePictureKeepsItsPixelsWhileOffPictureTextAdaptsAtTwoDetailScales() =
        checkWord(mixed = true, opaque = true)

    @Test(timeout = 20_000) fun inlinePicturePointSelectionCopiesOnlyRightWordAtUtf16Offset() {
        DocRenderCore.configure(context)
        val root = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "word-picture-selection-").toFile()
        try {
            val left = "Wi😀a\u0301"
            val rightStart = 23 // 16 prefix units, 6 left word units, and one space.
            for ((index, right) in listOf("RIGHT", " RIGHT").withIndex()) {
                val file = File(root, "inline-picture-$index.docx")
                fixture(file, mixed = true, opaque = true, pictureText = left to right)
                val state = DocRenderCore.ViewState(0, 0L, file.absolutePath)
                val page = requireNotNull(DocRenderCore.textFile(file, file.name, state, 1, null))
                assertTrue(page.complete)
                // Aim at the measured G even when the worker returned the fused pre-fix text.
                val rightAt = page.text.indexOf("RIGHT")
                assertTrue(rightAt >= 0)
                val hit = page.glyphs.single { it.start == rightAt + 2 && it.end == rightAt + 3 }
                val x = (hit.left + hit.right) * .5f
                val y = (hit.top + hit.bottom) * .5f
                val measured = DocRenderCore.selectionFile(file, file.name, state, 1, x, y, x, y, null)
                val selected = requireNotNull(measured.selection(x, y, x, y))
                assertEquals("RIGHT", selected.text)
                assertEquals(rightStart, selected.start.index)
                assertEquals(rightStart + "RIGHT".length, selected.end.index)
                assertEquals("MMMM reader ink\n$left RIGHT", page.text)
            }
        } finally { root.deleteRecursively() }
    }

    private fun checkWord(mixed: Boolean, opaque: Boolean = false) {
        val semantic = !mixed || opaque
        val case = if (opaque) "opaque-picture" else if (mixed) "mixed-picture" else "plain-semantic"
        val evidence = evidenceDirectory(case)
        DocRenderCore.configure(context)
        val root = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "word-zoom-fixture-").toFile()
        try {
            val file = File(root, "$case.docx")
            fixture(file, mixed, opaque = opaque)
            val sourceHash = sha(file.readBytes())
            val signal = CancellationSignal()
            OfficeSession.open(file, file.name, "application/octet-stream", Document("DOCX"), signal).use { session ->
                val word = (session as DocumentFontPageRenderingSession).wordFitRenderer as WordDisplayRenderer
                val text = requireNotNull(session.pageText(0, signal))
                val box = text.boxes.first { text.text.substring(it.start, it.end) == "MMMM" }
                val glyph = floatArrayOf((box.left - 8f / 612).coerceAtLeast(0f),
                    (box.top - 8f / 792).coerceAtLeast(0f), (box.right + 8f / 612).coerceAtMost(1f),
                    (box.bottom + 8f / 792).coerceAtMost(1f))
                val before = session.renderPrintPageWithText(0, 612, false, signal)
                try {
                    val full = word.readerBase(0, 612, dark, 23L, false, signal)
                    try {
                        val base = requireNotNull(full.wordBase)
                        assertEquals(semantic, base.context.semanticApplied)
                        if (!semantic) assertTrue("Mixed full page must stay authored", before.bitmap.sameAs(full.bitmap))
                        evidence?.let { save(it, "full", full.bitmap, base.context.semanticApplied, null, sourceHash) }
                        val picture = if (mixed) pictureBounds(before.bitmap) else null
                        if (picture != null) assertTrue("Picture must be wholly below the glyph crop", glyph[3] < picture[1])
                        for (scale in listOf(2, 4)) {
                            val glyphRegion = region(glyph, scale)
                            val authored = requireNotNull(session.renderRegion(0, glyphRegion, original, signal))
                            try {
                                val detail = word.readerDetail(base, glyphRegion, signal)
                                try {
                                    assertEquals(glyphRegion.width, detail.width)
                                    assertEquals(glyphRegion.height, detail.height)
                                    // Emit even if a following pixel assertion fails; retain failed evidence.
                                    evidence?.let {
                                        save(it, "glyph-${scale}x", detail, base.context.semanticApplied, glyphRegion, sourceHash)
                                        save(it, "glyph-${scale}x-authored", authored, false, glyphRegion, sourceHash)
                                    }
                                    assertGlyphPixels(authored, detail, semantic)
                                    if (!semantic) assertTrue("Off-picture glyph crop must remain authored", authored.sameAs(detail))
                                    assertEquals("Picture must not enter the text crop", 0, count(authored, green))
                                } finally { detail.recycle() }
                            } finally { authored.recycle() }
                            if (picture != null) {
                                val imageRegion = region(picture, scale)
                                val authoredImage = requireNotNull(session.renderRegion(0, imageRegion, original, signal))
                                try {
                                    val image = word.readerDetail(base, imageRegion, signal)
                                    try {
                                        evidence?.let {
                                            save(it, "picture-${scale}x", image, base.context.semanticApplied, imageRegion, sourceHash)
                                            save(it, "picture-${scale}x-authored", authoredImage, false, imageRegion, sourceHash)
                                        }
                                        if (opaque) {
                                            // Compare the central half of this image-only crop. Its outer
                                            // padding deliberately contains newly adapted page paper.
                                            for (y in image.height / 4 until image.height * 3 / 4)
                                                for (x in image.width / 4 until image.width * 3 / 4)
                                                    assertEquals(authoredImage.getPixel(x, y), image.getPixel(x, y))
                                        } else assertTrue("Image must retain its authored pixels including the white rim", authoredImage.sameAs(image))
                                        assertTrue("Fixture image green must survive", count(image, green) > 100)
                                        assertTrue("Fixture image white rim must survive", count(image, Color.WHITE) > 100)
                                        assertWhiteRim(image)
                                    } finally { image.recycle() }
                                } finally { authoredImage.recycle() }
                            }
                        }
                    } finally { full.bitmap.recycle() }
                    val after = session.renderPrintPageWithText(0, 612, false, signal)
                    try {
                        assertTrue("Authored print unchanged after reader detail", before.bitmap.sameAs(after.bitmap))
                        assertEquals(before.text?.fonts?.map { it.cids }, after.text?.fonts?.map { it.cids })
                    } finally { after.bitmap.recycle() }
                    assertEquals("Canonical selection geometry unchanged", text, session.pageText(0, signal))
                    assertEquals("Source fixture unchanged", sourceHash, sha(file.readBytes()))
                } finally { before.bitmap.recycle() }
            }
        } finally { root.deleteRecursively() }
    }

    private fun region(bounds: FloatArray, scale: Int) = PageRegion(bounds[0], bounds[1], bounds[2], bounds[3],
        ceil((bounds[2] - bounds[0]) * 612 * scale).toInt(), ceil((bounds[3] - bounds[1]) * 792 * scale).toInt())

    private fun assertGlyphPixels(authored: Bitmap, actual: Bitmap, semantic: Boolean) {
        assertEquals(authored.width, actual.width)
        assertEquals(authored.height, actual.height)
        val palette = DocumentColors.palette(dark)
        var ink = 0
        var paper = 0
        for (y in 1 until authored.height - 1) for (x in 1 until authored.width - 1) {
            val color = authored.getPixel(x, y)
            if (color != Color.BLACK && color != Color.WHITE) continue
            // Compare opaque interiors only, excluding scale-dependent antialiasing at glyph edges.
            if (!(y - 1..y + 1).all { yy -> (x - 1..x + 1).all { xx -> authored.getPixel(xx, yy) == color } }) continue
            val expected = if (!semantic) color else if (color == Color.BLACK) palette.foreground else palette.background
            assertEquals("Glyph/paper at $x,$y", expected, actual.getPixel(x, y))
            if (color == Color.BLACK) ink++ else paper++
        }
        assertTrue("Crop must contain substantial opaque glyph interiors, not just page background", ink > 100)
        assertTrue("Crop must include paper around and between glyphs", paper > 100)
    }

    private fun count(bitmap: Bitmap, color: Int): Int {
        var total = 0
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) if (bitmap.getPixel(x, y) == color) total++
        return total
    }

    private fun assertWhiteRim(bitmap: Bitmap) {
        var left = bitmap.width; var top = bitmap.height; var right = -1; var bottom = -1
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) if (bitmap.getPixel(x, y) == green) {
            left = minOf(left, x); top = minOf(top, y); right = maxOf(right, x); bottom = maxOf(bottom, y)
        }
        assertTrue(right > left && bottom > top)
        // Green spans 24/32 of the image. A step of 1/12 green width lies inside its 4/32 white rim.
        val step = ((right - left + 1) / 12).coerceAtLeast(1)
        assertTrue(left >= step && top >= step && right + step < bitmap.width && bottom + step < bitmap.height)
        assertEquals("Top authored white rim", Color.WHITE, bitmap.getPixel((left + right) / 2, top - step))
        assertEquals("Bottom authored white rim", Color.WHITE, bitmap.getPixel((left + right) / 2, bottom + step))
        assertEquals("Left authored white rim", Color.WHITE, bitmap.getPixel(left - step, (top + bottom) / 2))
        assertEquals("Right authored white rim", Color.WHITE, bitmap.getPixel(right + step, (top + bottom) / 2))
    }

    private fun pictureBounds(bitmap: Bitmap): FloatArray {
        var left = bitmap.width; var top = bitmap.height; var right = -1; var bottom = -1; var found = 0
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) if (bitmap.getPixel(x, y) == green) {
            left = minOf(left, x); top = minOf(top, y); right = maxOf(right, x); bottom = maxOf(bottom, y); found++
        }
        assertTrue("Authored fixture must visibly contain the picture", found > 100)
        // At the fixture's one-inch extent and 612px page width, the white rim is 9px.
        return floatArrayOf((left - 12).coerceAtLeast(0).toFloat() / bitmap.width,
            (top - 12).coerceAtLeast(0).toFloat() / bitmap.height,
            (right + 13).coerceAtMost(bitmap.width).toFloat() / bitmap.width,
            (bottom + 13).coerceAtMost(bitmap.height).toFloat() / bitmap.height)
    }

    /** Same opaque picture fixture for the real reader-window transition regression. */
    internal fun writeOpaquePictureWindowFixture(file: File) = fixture(file, mixed = true, opaque = true)

    private fun fixture(file: File, mixed: Boolean, heading: Boolean = false, opaque: Boolean = false,
        control: HeadingPalette? = null, pictureText: Pair<String, String>? = null) {
        // The control differs from the bold source only in authored page and run colors.
        val background = control?.let { """<w:background w:color="${it.paper}"/>""" }.orEmpty()
        val bodyWeight = if (heading) "<w:b/>" else ""
        val title = if (heading) """<w:p><w:r><w:rPr>
            <w:rFonts w:ascii="Source Sans 3" w:hAnsi="Source Sans 3"/><w:b/><w:sz w:val="60"/>
            <w:color w:val="${control?.heading ?: "235D75"}"/></w:rPr><w:t>Guide</w:t></w:r></w:p>""" else ""
        fun pictureTextRun(text: String?) =
            text?.let { """<w:r><w:t xml:space="preserve">$it</w:t></w:r>""" }.orEmpty()
        val picture = if (!mixed) "" else """<w:p><w:pPr><w:spacing w:before="1440"/></w:pPr>${pictureTextRun(pictureText?.first)}<w:r><w:drawing><wp:inline>
            <wp:extent cx="914400" cy="914400"/><wp:docPr id="30" name="Original picture"/>
            <a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/picture">
            <pic:pic><pic:nvPicPr><pic:cNvPr id="30" name="Original picture"/><pic:cNvPicPr/></pic:nvPicPr>
            <pic:blipFill><a:blip r:embed="rIdZoomPicture"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill>
            <pic:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="914400" cy="914400"/></a:xfrm>
            <a:prstGeom prst="rect"><a:avLst/></a:prstGeom></pic:spPr></pic:pic>
            </a:graphicData></a:graphic></wp:inline></w:drawing></w:r>${pictureTextRun(pictureText?.second)}</w:p>"""
        val xml = """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
            xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"
            xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing"
            xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"
            xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture">$background<w:body>$title
            <w:p><w:pPr><w:spacing w:before="0" w:after="0"/></w:pPr><w:r><w:rPr>
            <w:rFonts w:ascii="Source Sans 3" w:hAnsi="Source Sans 3"/><w:sz w:val="60"/>$bodyWeight
            <w:color w:val="${control?.body ?: "000000"}"/></w:rPr><w:t>MMMM reader ink</w:t></w:r></w:p>$picture
            <w:sectPr><w:pgSz w:w="12240" w:h="15840"/>
            <w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr></w:body></w:document>"""
        ZipOutputStream(file.outputStream()).use { output ->
            ZipInputStream(instrumentation.context.assets.open("office/sample.docx")).use { input ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    output.putNextEntry(ZipEntry(entry.name))
                    val data = input.readBytes()
                    val changed = when {
                        entry.name == "word/document.xml" -> xml.toByteArray()
                        mixed && entry.name == "word/_rels/document.xml.rels" -> data.toString(Charsets.UTF_8).replace("</Relationships>",
                            """<Relationship Id="rIdZoomPicture" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="media/zoom.png"/></Relationships>""").toByteArray()
                        mixed && entry.name == "[Content_Types].xml" -> data.toString(Charsets.UTF_8).replace("</Types>",
                            """<Override PartName="/word/media/zoom.png" ContentType="image/png"/></Types>""").toByteArray()
                        else -> data
                    }
                    output.write(changed); output.closeEntry()
                }
            }
            if (mixed) {
                val image = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
                try {
                    image.eraseColor(Color.WHITE)
                    // Keep this authored-fallback case distinct from the opaque inline picture case.
                    if (!opaque) image.setPixel(31, 31, Color.argb(254, 255, 255, 255))
                    for (y in 4 until 28) for (x in 4 until 28) image.setPixel(x, y, green)
                    output.putNextEntry(ZipEntry("word/media/zoom.png"))
                    check(image.compress(Bitmap.CompressFormat.PNG, 100, output))
                    output.closeEntry()
                } finally { image.recycle() }
            }
        }
    }

    private fun evidenceDirectory(case: String, nonce: String? = InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce")): File? {
        if (nonce == null) return null
        require(nonce.matches(Regex("[0-9a-fA-F]{8,64}"))) { "alldocEvidenceNonce must be 8–64 hexadecimal characters" }
        return File(context.cacheDir, "word-zoom-$case-$nonce").also { check(it.mkdir()) { "Evidence directory must be fresh" } }
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun save(directory: File, label: String, bitmap: Bitmap, semantic: Boolean, region: PageRegion?, sourceHash: String) {
        val bytes = ByteArrayOutputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)); it.toByteArray() }
        val file = File(directory, "$label.png")
        check(file.createNewFile())
        file.writeBytes(bytes)
        check(file.readBytes().contentEquals(bytes))
        val receipt = JSONObject().put("schema", 1).put("package", context.packageName)
            .put("path", "cache/${directory.name}/${file.name}").put("capture", label)
            .put("semanticApplied", semantic)
            .put("decisionSource", if (label.endsWith("-authored")) "authored" else if (region == null) "reader-full" else "retained-reader-base")
            .put("width", bitmap.width).put("height", bitmap.height)
            .put("bytes", bytes.size).put("sha256", sha(bytes)).put("fixtureSha256", sourceHash)
        region?.let { receipt.put("region", JSONObject().put("left", it.left).put("top", it.top)
            .put("right", it.right).put("bottom", it.bottom).put("width", it.width).put("height", it.height)) }
        instrumentation.sendStatus(2, Bundle().apply { putString("stream", "ALLDOC_WORD_ZOOM_EVIDENCE $receipt\n") })
    }
}
