package app.smallthingz.alldoc.pdf

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.engine.DocumentEngine
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.engine.pdfReaderDisplay
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PdfReaderDisplayTest {
    private val paper = 0xff330066.toInt()
    private val ink = 0xffccff99.toInt()
    private val original = ThemeSettings(ReadingMode.ORIGINAL)
    private val signal = CancellationSignal()

    private fun <T> withPdf(name: String, body: (DocumentSession, File) -> T): T {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        PdfDocument.configure(context)
        val file = File.createTempFile("pdf-reader-test-", ".pdf", context.cacheDir)
        try {
            inst.context.assets.open("pdf-reader/$name").use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            return DocumentEngine.openSnapshot(context, file, name, "application/pdf", signal).use { body(it, file) }
        } finally { file.delete() }
    }

    private fun compare(actual: Bitmap, captured: ((Bitmap, Bitmap) -> Unit)? = null, expected: () -> Bitmap) {
        try {
            val reference = expected()
            try {
                captured?.invoke(actual, reference) // Evidence is owned and saved before the pixel oracle.
                assertTrue("Page pixels differ", actual.sameAs(reference))
            }
            finally { reference.recycle() }
        } finally { actual.recycle() }
    }

    @Test(timeout = 20_000) fun nativeWorkerAndPlatformUseOneSourceForFullPageAndZoom() = withDeadline {
        withPdf("mixed.pdf") { session, file ->
            withPdf("mixed-reference.pdf") { reference, referenceFile ->
                val before = file.readBytes()
                val evidence = evidence("mixed", sha(before), sha(referenceFile.readBytes()))
                val renderer = requireNotNull(session.pdfReaderDisplay)
                val text = if (session.info.supportsPageText) {
                    requireNotNull(session.pageText(0, signal)).also {
                        assertTrue(it.text.contains("First") && it.text.contains("second"))
                        assertTrue(it.complete)
                        assertEquals(app.smallthingz.alldoc.engine.PageTextScope.WHOLE_PAGE, it.scope)
                        assertTrue(it.boxes.isEmpty())
                    }
                } else null
                // Centers of the fixture's two words on the original 128-point page.
                fun selectWords() = requireNotNull(session.selectPageText(0,
                    23f / 128, 77f / 128, 58f / 128, 77f / 128, signal)).also {
                    assertTrue(it.text.isNotBlank() && it.boxes.isNotEmpty())
                }
                val selected = if (session.info.supportsPointSelection) selectWords() else null
                // Read the baseline from a separate original so the post-render export
                // cannot pass by returning a native JSON result cached before painting.
                val exports = if (session.info.textAvailable) withPdf("mixed.pdf") { authored, _ ->
                    val plain = authored.text(signal)
                    val json = authored.json(signal)
                    assertTrue(plain.contains("First") && plain.contains("second"))
                    val blocks = org.json.JSONObject(json).getJSONArray("sections")
                        .getJSONObject(0).getJSONArray("blocks")
                    val words = (0 until blocks.length()).joinToString(" ") {
                        blocks.getJSONObject(it).getString("text")
                    }
                    assertTrue(words.contains("First") && words.contains("second"))
                    plain to json
                } else null
                val print = session.renderPrintPage(0, 256, signal)
                try {
                    val base = renderer.readerBase(0, 128, paper, ink, signal)
                    compare(base.bitmap, { actual, expected ->
                        evidence?.pair("base-128", actual, expected, base.source.applied)
                        assertTrue(base.source.applied)
                    }) { reference.renderPage(0, 128, original, signal) }
                    val upgraded = renderer.readerBase(0, 256, paper, ink, signal)
                    compare(upgraded.bitmap, { actual, expected ->
                        evidence?.pair("base-256", actual, expected, upgraded.source.applied)
                        assertSame(base.source.selection, upgraded.source.selection)
                    }) { reference.renderPage(0, 256, original, signal) }
                    for (side in listOf(64, 128, 256)) { // 1x, 2x and 4x relative to the retained 128px base.
                        val region = PageRegion(.25f, .25f, .75f, .75f, side, side)
                        compare(requireNotNull(renderer.readerDetail(base.source, region, signal)), { actual, expected ->
                            evidence?.pair("detail-${side / 64}x", actual, expected, base.source.applied, region)
                        }) {
                            requireNotNull(reference.renderRegion(0, region, original, signal))
                        }
                    }
                    assertThrows(OperationCanceledException::class.java) {
                        renderer.readerDetail(base.source, PageRegion(0f,0f,1f,1f,64,64),
                            CancellationSignal().apply { cancel() })
                    }
                    val after = session.renderPrintPage(0, 256, signal)
                    try { assertTrue(print.sameAs(after)) } finally { after.recycle() }
                    if (text != null) assertEquals(text, session.pageText(0, signal))
                    if (selected != null) assertEquals(selected, selectWords())
                    if (exports != null) {
                        assertEquals(exports.first, session.text(signal))
                        assertEquals(exports.second, session.json(signal))
                    }
                    assertArrayEquals(before, file.readBytes())
                } finally { print.recycle() }
            }
        }
    }

    @Test(timeout = 20_000) fun texturedPdfPaperPreservesInkImagesAndSourceAcrossBaseAndDetail() = withDeadline {
        withPdf("mixed.pdf") { session, file ->
            val before = file.readBytes()
            val reader = requireNotNull(session.pdfReaderDisplay)
            fun selectWords() = requireNotNull(session.selectPageText(0,
                23f / 128, 77f / 128, 58f / 128, 77f / 128, signal)).also {
                assertTrue("The fixture range must select authored text and boxes", it.text.isNotBlank() && it.boxes.isNotEmpty())
            }
            val selection = if (session.info.supportsPointSelection) selectWords() else null
            val flat = reader.readerBase(0, 256, paper, ink, signal)
            try {
                assertTrue(flat.source.applied)
                val full = reader.readerBase(0, 256, paper, ink, signal, roughness = 100)
                try {
                    assertTrue(full.source.applied)
                    assertEquals(100, full.source.roughness)
                    assertNotSame(flat.source.selection, full.source.selection)
                    // Top-left blank paper, away from the fixture's text and opaque image.
                    val plainPaper = flat.bitmap.getPixel(16, 16)
                    var changed = 0
                    for (y in 16 until 64) for (x in 16 until 64) {
                        assertEquals(plainPaper, flat.bitmap.getPixel(x, y))
                        if (full.bitmap.getPixel(x, y) != plainPaper) changed++
                    }
                    assertTrue(changed > 48 * 48 / 2)
                    // Interior strictly within the authored picture and solid ink rectangle.
                    for (y in 64 until 96) for (x in 160 until 192)
                        assertEquals(flat.bitmap.getPixel(x, y), full.bitmap.getPixel(x, y))
                    assertEquals(flat.bitmap.getPixel(32, 224), full.bitmap.getPixel(32, 224))

                    val small = reader.readerBase(0, 128, paper, ink, signal, roughness = 100)
                    try {
                        assertSame(full.source.selection, small.source.selection)
                        val region = PageRegion(.125f, .125f, .375f, .375f, 64, 64)
                        val detail = requireNotNull(reader.readerDetail(small.source, region, signal))
                        try {
                            for (y in 2 until 62) for (x in 2 until 62)
                                assertEquals(full.bitmap.getPixel(32 + x, 32 + y), detail.getPixel(x, y))
                        } finally { detail.recycle() }
                        assertThrows(OperationCanceledException::class.java) {
                            reader.readerDetail(small.source, region, CancellationSignal().apply { cancel() })
                        }
                    } finally { small.bitmap.recycle() }
                    val softer = reader.readerBase(0, 256, paper, ink, signal, roughness = 25)
                    try {
                        assertTrue(softer.source.applied)
                        assertEquals(25, softer.source.roughness)
                        assertNotSame(full.source.selection, softer.source.selection)
                        assertTrue((16 until 64).any { y -> (16 until 64).any { x ->
                            softer.bitmap.getPixel(x, y) != full.bitmap.getPixel(x, y)
                        } })
                    } finally { softer.bitmap.recycle() }
                } finally { full.bitmap.recycle() }
            } finally { flat.bitmap.recycle() }
            if (selection != null) assertEquals(selection, selectWords())
            assertArrayEquals(before, file.readBytes())
        }
        withPdf("scan.pdf") { session, file ->
            val before = file.readBytes()
            withPdf("scan.pdf") { authored, _ ->
                val reader = requireNotNull(session.pdfReaderDisplay)
                val base = reader.readerBase(0, 128, paper, ink, signal, roughness = 100)
                compare(base.bitmap, { _, reference ->
                    assertFalse(base.source.applied)
                    assertEquals(0, base.source.roughness)
                    assertScanPixels(reference)
                }) { authored.renderPage(0, 128, original, signal) }
                val region = PageRegion(.25f, .25f, .75f, .75f, 128, 128)
                compare(requireNotNull(reader.readerDetail(base.source, region, signal))) {
                    requireNotNull(authored.renderRegion(0, region, original, signal))
                }
            }
            assertArrayEquals(before, file.readBytes())
        }
    }

    @Test(timeout = 20_000) fun unavailableWorkerKeepsAuthoredPixelsAndRetriesTheSamePalette() = withDeadline {
        withPdf("mixed.pdf") { session, file ->
            val originalBytes = file.readBytes()
            val reader = requireNotNull(session.pdfReaderDisplay)
            val fallback = withPdfReaderWorkerUnavailable(File(file.parentFile, "${file.name}.missing-launcher")) {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                    assertThrows(PdfTextUnavailableException::class.java) {
                        NativePdfExports.readerPage(fd, file, 0, "330066", "ccff99", signal)
                    }
                }
                reader.readerBase(0, 128, paper, ink, signal)
            }
            compare(fallback.bitmap, { _, _ ->
                assertFalse(fallback.source.applied)
            }) { session.renderPage(0, 128, original, signal) }

            assertTrue(NativePdfExports.available())
            withPdf("mixed-reference.pdf") { reference, _ ->
                val retried = reader.readerBase(0, 128, paper, ink, signal)
                compare(retried.bitmap, { _, _ ->
                    assertTrue("Recovery must retry this document, page and palette", retried.source.applied)
                }) { reference.renderPage(0, 128, original, signal) }
            }
            assertArrayEquals(originalBytes, file.readBytes())
        }
    }

    @Test(timeout = 20_000) fun whitePictureBesideGlyphAdmitsDarkAndContrast() = withDeadline {
        checkWhitePicture(overlap = false)
    }

    @Test(timeout = 20_000) fun glyphOverWhitePictureKeepsAuthoredPageInDarkAndContrast() = withDeadline {
        checkWhitePicture(overlap = true)
    }

    private fun checkWhitePicture(overlap: Boolean) {
        val name = "white-picture-glyph.pdf"
        val page = if (overlap) 1 else 0
        withPdf(name) { session, file ->
            withPdf(name) { authored, _ ->
                val before = file.readBytes()
                val hash = sha(before)
                val pageCount = session.info.pageCount
                val canSelect = session.info.supportsPointSelection
                fun report(message: String) = android.util.Log.i("PdfPictureGlyph", "page=$page $message")
                report("fixture=$hash pages=$pageCount supportsPointSelection=$canSelect")
                assertEquals("f286b14d68f9983b3fc651d05907761411430d588a68583317b24800e5ead3c5", hash)
                assertEquals(4, pageCount)
                val reader = requireNotNull(session.pdfReaderDisplay)
                val evidence = evidence("white-picture-$page", hash, hash)
                val failures = mutableListOf<String>()
                // A point inside this single Helvetica H in top-left page coordinates.
                val hitX = 46f / 128
                val hitY = 74f / 128
                fun select(owner: DocumentSession, phase: String) = owner.selectPageText(
                    page, hitX, hitY, hitX, hitY, signal
                ).also { selected ->
                    report("$phase H hit=(46,74) selection=$selected")
                    if (selected == null || selected.text.trim() != "H" ||
                        selected.boxes.none { hitX in it.left..it.right && hitY in it.top..it.bottom }) {
                        failures += "$phase H selection=$selected"
                    }
                }

                fun compareFrame(frame: String, actual: Bitmap, left: Int, top: Int, side: Int, scale: Int,
                                 expectedInk: Int, expectedPaper: Int, applied: Boolean,
                                 region: PageRegion? = null, reference: () -> Bitmap?) {
                    try {
                        val expected = reference()
                        if (expected == null) {
                            report("$frame missing authored reference region=$region")
                            failures += "$frame missing authored reference"
                            return
                        }
                        try {
                            val equal = actual.sameAs(expected)
                            report("$frame applied=$applied actual=${actual.width}x${actual.height} " +
                                "reference=${expected.width}x${expected.height} equal=$equal")
                            evidence?.pair(frame, actual, expected, applied, region)
                            if (!equal) failures += "$frame pixels"
                            if (listOf(expected.width, expected.height, actual.width, actual.height).any { it != side * scale }) {
                                failures += "$frame dimensions"
                                return
                            }
                            // All coordinates below are in page points from the top left.
                            fun probe(x: Int, y: Int, wanted: Int) {
                                val px = (x - left) * scale
                                val py = (y - top) * scale
                                val ref = expected.getPixel(px, py)
                                val got = actual.getPixel(px, py)
                                val sample = "($x,$y) want=${Integer.toHexString(wanted)} ref=${Integer.toHexString(ref)} actual=${Integer.toHexString(got)}"
                                report("$frame $sample")
                                if (ref != wanted) failures += "$frame reference endpoint $sample"
                            }
                            val corner = left == 96
                            if (corner) probe(104, 24, Color.WHITE) else probe(88, 72, Color.WHITE)
                            if (corner || left == 0) probe(120, 8, expectedPaper)
                            if (!corner) {
                                probe(37, 74, if (overlap) Color.WHITE else expectedPaper)
                                val width = 16 * scale
                                val glyph = IntArray(width * 20 * scale)
                                val x = (39 - left) * scale
                                val y = (63 - top) * scale
                                expected.getPixels(glyph, 0, width, x, y, width, 20 * scale)
                                val at = glyph.indexOf(expectedInk)
                                if (at < 0) {
                                    val range = "${glyph.minOrNull()}..${glyph.maxOrNull()}"
                                    report("$frame missing reference H ink=${Integer.toHexString(expectedInk)} ARGB=$range")
                                    failures += "$frame reference H endpoint"
                                } else {
                                    val px = x + at % width
                                    val py = y + at / width
                                    report("$frame H at pixel ($px,$py) reference=${Integer.toHexString(expectedInk)} " +
                                        "actual=${Integer.toHexString(actual.getPixel(px, py))}")
                                }
                            }
                        } finally { expected.recycle() }
                    } finally { actual.recycle() }
                }
                compareFrame("authored-base", session.renderPage(page, 256, original, signal), 0, 0, 128, 2,
                    Color.BLACK, Color.WHITE, false) { authored.renderPage(page, 256, original, signal) }
                val selection = if (canSelect) select(authored, "authored") else null
                for ((index, glyphInk) in listOf(Color.rgb(238, 238, 238), Color.WHITE).withIndex()) {
                    // Pages 2 and 3 literally paint the separated Dark and Contrast controls.
                    val referencePage = if (overlap) page else 2 + index
                    val expectedInk = if (overlap) Color.BLACK else glyphInk
                    val expectedPaper = if (overlap) Color.WHITE else Color.BLACK
                    val label = if (index == 0) "dark" else "contrast"
                    val base = reader.readerBase(page, 256, Color.BLACK, glyphInk, signal)
                    if (base.source.applied == overlap) failures += "$label applied=${base.source.applied}"

                    compareFrame("$label-base", base.bitmap, 0, 0, 128, 2, expectedInk, expectedPaper, base.source.applied) {
                        authored.renderPage(referencePage, 256, original, signal)
                    }
                    for (zoom in listOf(2, 4)) {
                        val scale = 2 * zoom // Base is 2 px/pt on a 128-point page.
                        fun detail(left: Int, top: Int, side: Int, frame: String) {
                            val region = PageRegion(left / 128f, top / 128f, (left + side) / 128f,
                                (top + side) / 128f, side * scale, side * scale)
                            val tag = "$label-${zoom}x-$frame"
                            val actual = reader.readerDetail(base.source, region, signal)
                            if (actual == null) {
                                report("$tag missing detail applied=${base.source.applied} region=$region")
                                failures += "$tag missing detail"
                                return
                            }
                            compareFrame(tag, actual, left, top, side, scale, expectedInk, expectedPaper, base.source.applied, region) {
                                authored.renderRegion(referencePage, region, original, signal)
                            }
                        }
                        detail(32, 48, 64, "glyph")
                        detail(96, 0, 32, "corner")
                    }
                }
                compareFrame("original-print", session.renderPrintPage(page, 256, signal), 0, 0, 128, 2,
                    Color.BLACK, Color.WHITE, false) { authored.renderPrintPage(page, 256, signal) }
                if (canSelect && select(session, "after-reader") != selection) failures += "H selection changed"
                if (!before.contentEquals(file.readBytes())) failures += "source bytes changed"
                assertTrue(failures.joinToString(), failures.isEmpty())
            }
        }
    }

    @Test(timeout = 20_000)
    fun imageOnlyScanKeepsAuthoredBaseAndTwoAndFourTimesDetailsWithoutText() = withDeadline {
        withPdf("scan.pdf") { session, file ->
            withPdf("scan.pdf") { authored, _ ->
                val before = file.readBytes()
                val hash = sha(before)
                assertEquals("Exact existing native scan fixture",
                    "20a59fa2a34458cce43d01a961690a133363a9cd88bd8003121e33c9f0505ba1", hash)
                val evidence = evidence("scan", hash, hash)
                assertEquals(1, session.info.pageCount)
                assertTrue("PDF02 must retain text export, even for an empty image-only page", session.info.textAvailable)
                // Separate authored session avoids a before-paint export cache masking a regression.
                val exportedText = authored.text(signal)
                val exportedJson = authored.json(signal)
                assertNoOcrText(exportedText, exportedJson)
                val pageText = session.pageText(0, signal)
                if (session.info.supportsPageText) {
                    val text = requireNotNull(pageText)
                    assertTrue(text.complete && text.text.isBlank() && text.boxes.isEmpty())
                } else assertNull(pageText)
                fun selection() = if (session.info.supportsPointSelection)
                    session.selectPageText(0, .25f, .5f, .75f, .5f, signal) else null
                val selected = selection()
                assertTrue("No fabricated selectable scan text", selected == null ||
                    selected.text.isBlank() && selected.boxes.isEmpty())
                val printBefore = session.renderPrintPage(0, 256, signal)
                try {
                    val reader = requireNotNull(session.pdfReaderDisplay)
                    val base = reader.readerBase(0, 128, paper, ink, signal)
                    compare(base.bitmap, { actual, expected ->
                        evidence?.pair("base-128", actual, expected, base.source.applied)
                        assertFalse("A full-page image must keep authored paint", base.source.applied)
                        assertScanPixels(expected)
                    }) { authored.renderPage(0, 128, original, signal) }
                    for (scale in listOf(2, 4)) {
                        signal.throwIfCanceled()
                        // Half-page crop crosses all four image quadrants: never a blank-paper oracle.
                        val region = PageRegion(.25f, .25f, .75f, .75f, 64 * scale, 64 * scale)
                        compare(requireNotNull(reader.readerDetail(base.source, region, signal)), { actual, expected ->
                            evidence?.pair("detail-${scale}x", actual, expected, base.source.applied, region)
                            assertFalse(base.source.applied)
                            assertScanPixels(expected)
                        }) { requireNotNull(authored.renderRegion(0, region, original, signal)) }
                    }
                    val recoveryRegion = PageRegion(.25f, .25f, .75f, .75f, 128, 128)
                    assertThrows(OperationCanceledException::class.java) {
                        reader.readerDetail(base.source, recoveryRegion, CancellationSignal().apply { cancel() })?.recycle()
                    }
                    compare(requireNotNull(reader.readerDetail(base.source, recoveryRegion, signal))) {
                        requireNotNull(authored.renderRegion(0, recoveryRegion, original, signal))
                    }
                    val printAfter = session.renderPrintPage(0, 256, signal)
                    try {
                        evidence?.pair("print-after", printAfter, printBefore, false)
                        assertTrue("Reader fallback must not change authored print", printBefore.sameAs(printAfter))
                    } finally { printAfter.recycle() }
                    val textAfter = session.text(signal)
                    val jsonAfter = session.json(signal)
                    assertNoOcrText(textAfter, jsonAfter)
                    assertEquals(exportedText, textAfter)
                    assertEquals(exportedJson, jsonAfter)
                    assertEquals(pageText, session.pageText(0, signal))
                    assertEquals(selected, selection())
                    assertArrayEquals("The exact source PDF is preserved", before, file.readBytes())
                    signal.throwIfCanceled()
                } finally { printBefore.recycle() }
            }
        }
    }

    private fun assertNoOcrText(text: String, json: String) {
        // TXT intentionally includes a page header even when there is no source text.
        assertTrue("No invented TXT content", text.lineSequence().all { it.isBlank() || it == "--- Page 1 ---" })
        val document = JSONObject(json)
        assertFalse(document.getBoolean("truncated"))
        val sections = document.getJSONArray("sections")
        assertEquals(1, sections.length())
        val blocks = sections.getJSONObject(0).getJSONArray("blocks")
        for (index in 0 until blocks.length())
            assertTrue("No invented JSON text", blocks.getJSONObject(index).getString("text").isBlank())
    }

    private fun assertScanPixels(bitmap: Bitmap) {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        assertTrue("Decoded white image samples", pixels.any { Color.red(it) > 230 && Color.green(it) > 230 && Color.blue(it) > 230 })
        assertTrue("Decoded green image samples", pixels.any { Color.green(it) > Color.red(it) + 64 && Color.green(it) > Color.blue(it) + 64 })
        assertTrue("Decoded pink image samples", pixels.any { Color.red(it) > Color.green(it) + 128 && Color.blue(it) > Color.green(it) + 64 })
    }

    private fun withDeadline(block: () -> Unit) {
        val timer = Executors.newSingleThreadScheduledExecutor()
        try {
            timer.schedule({ signal.cancel() }, 18_000L, TimeUnit.MILLISECONDS)
            block()
            signal.throwIfCanceled()
        } finally {
            timer.shutdownNow()
            signal.cancel()
        }
    }

    private fun evidence(label: String, sourceHash: String, referenceHash: String): Evidence? {
        val nonce = InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce") ?: return null
        require(nonce.matches(Regex("[0-9a-fA-F]{8,64}"))) { "alldocEvidenceNonce must be 8–64 hexadecimal characters" }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.cacheDir, "pdf-reader-$label-$nonce")
        check(directory.mkdir()) { "Evidence directory must be fresh" }
        return Evidence(directory, context.packageName, sourceHash, referenceHash)
    }

    private class Evidence(val directory: File, val packageName: String, val sourceHash: String, val referenceHash: String) {
        fun pair(label: String, actual: Bitmap, expected: Bitmap, applied: Boolean, region: PageRegion? = null) {
            save("$label-expected", expected, false, referenceHash, region)
            save("$label-actual", actual, applied, sourceHash, region)
        }

        private fun save(label: String, bitmap: Bitmap, applied: Boolean, fixtureHash: String, region: PageRegion?) {
            val bytes = ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
            val file = File(directory, "$label.png")
            check(file.createNewFile())
            file.writeBytes(bytes)
            check(file.readBytes().contentEquals(bytes))
            val receipt = JSONObject().put("schema", 1).put("package", packageName)
                .put("path", "cache/${directory.name}/${file.name}").put("capture", label)
                .put("semanticApplied", applied).put("width", bitmap.width).put("height", bitmap.height)
                .put("bytes", bytes.size).put("sha256", sha(bytes)).put("fixtureSha256", fixtureHash)
            region?.let { receipt.put("region", JSONObject().put("left", it.left).put("top", it.top)
                .put("right", it.right).put("bottom", it.bottom).put("width", it.width).put("height", it.height)) }
            InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                putString("stream", "ALLDOC_PDF_READER_EVIDENCE $receipt\n")
            })
        }
    }

    private companion object {
        fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
    }

    @Test fun evictedBaseCannotReuseANewerDerivativeForTheSamePageAndPalette() {
        withPdf("mixed.pdf") { session, _ ->
            val renderer = requireNotNull(session.pdfReaderDisplay)
            fun source(background: Int) = renderer.readerBase(0, 128, background, ink, signal).let {
                try { assertTrue(it.source.applied); it.source } finally { it.bitmap.recycle() }
            }
            val first = source(paper)
            for (delta in 1..3) source(paper + delta)
            val crop = PageRegion(.25f, .25f, .75f, .75f, 64, 64)
            assertNull(renderer.readerDetail(first, crop, signal))
            val next = source(paper)
            assertNotSame(first.selection, next.selection)
            assertNull(renderer.readerDetail(first, crop, signal))
            requireNotNull(renderer.readerDetail(next, crop, signal)).recycle()
        }
    }

    @Test fun offscreenColoredArtKeepsBothBaseAndDetailAuthored() {
        withPdf("unsupported-offscreen.pdf") { session, file ->
            val before = file.readBytes()
            // Pair the cache policy tests with an actual worker-issued source-only proof.
            android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                val result = NativePdfExports.readerPage(fd, file, 0, "330066", "ccff99", signal)
                try { assertSame(NativePdfExports.ReaderPageResult.ProvenImmutableSourceReject, result) }
                finally { if (result is NativePdfExports.ReaderPageResult.Applied) result.descriptor.close() }
            }
            val renderer = requireNotNull(session.pdfReaderDisplay)
            val base = renderer.readerBase(0, 128, paper, ink, signal)
            assertFalse(base.source.applied)
            compare(base.bitmap) { session.renderPage(0, 128, original, signal) }
            for (background in listOf(0xff000000.toInt(), 0xff211e18.toInt(), paper)) {
                val next = renderer.readerBase(0, 128, background, ink, signal)
                assertFalse(next.source.applied)
                compare(next.bitmap) { session.renderPage(0, 128, original, signal) }
            }
            assertArrayEquals(before, file.readBytes())
            val crop = PageRegion(0f,.5f,.5f,1f,128,128)
            compare(requireNotNull(renderer.readerDetail(base.source, crop, signal))) {
                requireNotNull(session.renderRegion(0, crop, original, signal))
            }
        }
    }
}

/** Instrumentation-only fault used for one synchronous reader call in an owned test process. */
internal fun <T> withPdfReaderWorkerUnavailable(missingLauncher: File, block: () -> T): T =
    synchronized(NativePdfExports) {
        check(!missingLauncher.exists())
        val registration = NativePdfExports::class.java.getDeclaredField("module").apply { isAccessible = true }
        val installed = requireNotNull(registration.get(NativePdfExports))
        check(NativePdfExports.available())
        val type = installed.javaClass
        val executable = type.getDeclaredField("executable").apply { isAccessible = true }.get(installed) as File
        val cache = type.getDeclaredField("cache").apply { isAccessible = true }.get(installed) as File
        val unavailable = type.getDeclaredConstructor(File::class.java, File::class.java, File::class.java)
            .apply { isAccessible = true }.newInstance(executable, missingLauncher, cache)
        try {
            registration.set(NativePdfExports, unavailable)
            check(!NativePdfExports.available())
            block()
        } finally {
            registration.set(NativePdfExports, installed)
        }
    }
