package app.smallthingz.alldoc.render

import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.engine.TextBox
import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.theme.ThemeSettings
import app.smallthingz.alldoc.theme.ReadingMode
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

/** Unexecuted source proposal. Synthetic protocol fixtures supply no rendering evidence. */
class WordReaderReceiptTest {
    private val owner = Any()
    private val state = DocRenderCore.ViewState(0, 7, "immutable-document")
    private val colors = DocRenderCore.WordReaderPalette(0xff091018.toInt(), 0xffeee6db.toInt())
    private val region = PageRegion(0f, 0f, 1f, 1f, 1, 1)
    // Exact fixture bytes shared through routing/kotlin-coverage/golden-spec.json.
    // PNG has complete chunks/CRCs; ZFT3 uses scalar-safe UTF-16 ranges for A + emoji.
    private fun hex(value: String): ByteArray = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val png = hex(
        "89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c4890000000d4944415478da63e01490f8" +
        "0f00018801318d6bbc170000000049454e44ae426082"
    )
    private val textGolden = hex(
        "5a465433010000000000000001000000010000000500000001000000020000000000000000000000030000000000003e" +
        "0000803e0000603f0000403f0100000000000000010000000000003e0000803e0000c03e0000403f0100000001000000" +
        "030000000000c03e0000803e0000603f0000403f0100000041f09f9880"
    )
    private val readerGolden = hex(
        "5744523101000000181009ffdbe6eeff5a46523401000000010000000100000000000000010000000600000046000000" +
        "010000007d0000000000003e0000803e0000603f0000403f676f6c64656e89504e470d0a1a0a0000000d494844520000" +
        "00010000000108060000001f15c4890000000d4944415478da63e01490f80f00018801318d6bbc170000000049454e44" +
        "ae4260825a46543301000000000000000100000001000000050000000100000002000000000000000000000003000000" +
        "0000003e0000803e0000603f0000403f0100000000000000010000000000003e0000803e0000c03e0000403f01000000" +
        "01000000030000000000c03e0000803e0000603f0000403f0100000041f09f9880"
    )

    private fun inner(detail: Boolean = false, error: String? = null): ByteArray {
        val note = error?.toByteArray(Charsets.UTF_8) ?: byteArrayOf()
        val data = if (error == null) png else byteArrayOf()
        return ByteBuffer.allocate((if (detail) 52 else 36) + note.size + data.size)
            .order(ByteOrder.LITTLE_ENDIAN).apply {
                put(if (detail) "ZFR3".toByteArray() else "ZFR2".toByteArray())
                // Match wire_parts(Err): all page fields zero and raster count -1.
                val successful = if (error == null) 1 else 0
                for (v in intArrayOf(successful, successful, successful, 0, successful,
                    note.size, data.size, if (error == null) 0 else -1)) putInt(v)
                if (detail) for (v in floatArrayOf(0f, 0f, 1f, 1f)) putFloat(v)
                put(note); put(data)
            }.array()
    }
    private fun envelope(body: ByteArray = inner(), applied: Boolean = true,
        palette: DocRenderCore.WordReaderPalette = colors): ByteArray =
        ByteBuffer.allocate(16 + body.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("WDR1".toByteArray()); putInt(if (applied) 1 else 0)
            putInt(palette.paper); putInt(palette.body); put(body)
        }.array()
    private fun base(applied: Boolean = true) = DocRenderCore.decodeWordDisplay(
        envelope(applied = applied), state, colors, owner, "fonts-A", exitCode = 0)

    @Test fun officeReaderCommandAdmissionPreservesWordModesAndLimitsSlidesToAdaptive() {
        val slide = OfficeReaderFormat.PPTX
        val word = OfficeReaderFormat.WORD
        for (mode in ReadingMode.entries) {
            val settings = ThemeSettings(mode)
            assertEquals(mode.name, mode != ReadingMode.ORIGINAL, word.admits(settings))
            assertEquals(mode.name, mode == ReadingMode.ADAPTIVE || mode == ReadingMode.ADAPTIVE_LIGHT,
                slide.admits(settings))
        }
        for (dark in listOf(true, false)) {
            assertTrue(slide.admits(ThemeSettings(ReadingMode.SYSTEM).resolved(dark)))
            val sepia = ThemeSettings(ReadingMode.SEPIA).resolved(dark)
            assertFalse(slide.admits(sepia))
            assertTrue(word.admits(sepia))
        }
    }

    @Test fun pptxFullAndDetailBindTheirCommandsAndWholeSlideDecision() {
        val format = OfficeReaderFormat.PPTX
        val stamp = WordReaderStamp("/deck", state, owner, "fonts-A", colors, format)
        val full = WordReaderCommand.Full(stamp, "/out", 1400)
        assertEquals(listOf("--pptx-reader-v1", "/deck", "/out", "1400", "0", "ff091018", "ffeee6db"),
            full.arguments())
        fun wire(detail: Boolean, applied: Boolean) =
            envelope(inner(detail), applied).also { it[0] = 'P'.code.toByte() }
        for (applied in listOf(true, false)) {
            val context = DocRenderCore.decodeWordDisplay(wire(false, applied), state, colors, owner, "fonts-A",
                exitCode = 0, format = format).context
            val base = WordReaderRetainedBase.bind(full, context)
            assertEquals(listOf("--pptx-reader-text-v3", "2", "/deck", "/text", "0"),
                base.slideTextArguments("/text", null))
            assertEquals(listOf("--pptx-reader-select-v3", "2", "/deck", "/selection", "0",
                "0.125", "0.25", "0.5", "0.75"),
                base.slideTextArguments("/selection", floatArrayOf(0.125f, 0.25f, 0.5f, 0.75f)))
            val command = WordReaderCommand.Detail(base, "/detail", region)
            if (!applied) {
                assertEquals(listOf("--pptx-reader-fallback-region-v3", "2", "/deck", "/detail", "0", "0.0", "0.0", "1.0", "1.0",
                    "1", "1"), command.arguments())
                fun authored(bytes: ByteArray, exit: Int = 0) =
                    DocRenderCore.decodeAuthoredSlideDetail(bytes, base, region, exit)
                val shadowReceipt = ByteBuffer.allocate(60 + 2 * png.size).order(ByteOrder.LITTLE_ENDIAN).apply {
                    put("ZFR6".toByteArray())
                    for (field in intArrayOf(1, 1, 1, 0, 1, 0, png.size, 0, 0, png.size)) putInt(field)
                    for (edge in floatArrayOf(0f, 0f, 1f, 1f)) putFloat(edge)
                    put(png); put(png)
                }.array()
                val shadowPage = authored(shadowReceipt)
                assertArrayEquals(png, shadowPage.copyBytes())
                assertArrayEquals(png, shadowPage.cachedShadowBytes())
                assertThrows(IOException::class.java) { authored(shadowReceipt.copyOf(shadowReceipt.size - 1)) }
                assertThrows(IOException::class.java) { authored(withInt(shadowReceipt, 40, Int.MAX_VALUE)) }
                val diagnostic = "Visual output exceeds shared shadow receipt budget"
                val rejected = inner(true, diagnostic)
                for (exit in listOf(0, 1)) {
                    val failure = assertThrows(IOException::class.java) { authored(rejected, exit) }
                    assertEquals(diagnostic, failure.message)
                }
                assertArrayEquals(png, authored(inner(true)).copyBytes())
                assertThrows(IOException::class.java) { authored(wire(true, false)) }
                assertThrows(IOException::class.java) { authored(withInt(inner(true), 20, 2)) }
                assertThrows(IOException::class.java) { authored(inner(true), 1) }
                assertThrows(InterruptedIOException::class.java) { authored(inner(true, "CANCELLED"), 1) }
                continue
            }
            assertEquals(listOf("--pptx-reader-region-v1", "/deck", "/detail", "0", "0.0", "0.0", "1.0", "1.0",
                "1", "1", "ff091018", "ffeee6db"), command.arguments())
            fun detail(wire: ByteArray) = DocRenderCore.decodeWordDisplay(wire, state, colors, owner, "fonts-A",
                region, context, exitCode = 0, format = format)
            assertEquals(applied, detail(wire(true, applied)).context.semanticApplied)
            assertThrows(IOException::class.java) { detail(wire(true, !applied)) }
            assertThrows(IOException::class.java) { detail(envelope(inner(true), applied)) }
            assertThrows(IllegalArgumentException::class.java) {
                WordReaderRetainedBase.bind(full, this.base(applied).context)
            }
        }
    }

    @Test fun wordBootstrapPreservesSelectionAndRejectsMixedOrUnboundReceipts() {
        val note = "golden".toByteArray(Charsets.UTF_8)
        val wire = ByteBuffer.allocate(32 + note.size + textGolden.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("WMB1".toByteArray(Charsets.US_ASCII))
            for (field in intArrayOf(1, 1082, 1400, 1, note.size, textGolden.size, 0)) putInt(field)
            put(note)
            put(textGolden)
        }.array()
        val layout = DocRenderCore.decodeWordBootstrap(wire, 0)
        assertEquals(1082, layout.width)
        assertEquals(1400, layout.height)
        assertEquals(1, layout.pageCount)
        assertEquals("golden", layout.note)
        assertEquals(DocRenderCore.decodeText(textGolden, 0, 1), layout.text)

        fun withInt(offset: Int, value: Int) = wire.copyOf().also {
            ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, value)
        }
        for (bad in listOf(wire.copyOf(wire.size + 1), wire.copyOf(31), readerGolden,
            withInt(8, 0), withInt(12, 1401), withInt(16, 2), withInt(28, 1),
            withInt(32 + note.size + 8, 1), wire.copyOf().apply { this[32] = 0xff.toByte() })) {
            assertThrows(IOException::class.java) { DocRenderCore.decodeWordBootstrap(bad, 0) }
        }
        assertThrows(IOException::class.java) { DocRenderCore.decodeWordBootstrap(wire, 1) }
        assertThrows(IOException::class.java) { DocRenderCore.decode(wire, state) }

        val cancelled = "CANCELLED".toByteArray(Charsets.US_ASCII)
        val failure = ByteBuffer.allocate(32 + cancelled.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("WMB1".toByteArray(Charsets.US_ASCII))
            for (field in intArrayOf(0, 0, 0, 0, cancelled.size, 0, 0)) putInt(field)
            put(cancelled)
        }.array()
        assertThrows(InterruptedIOException::class.java) { DocRenderCore.decodeWordBootstrap(failure, 1) }
        assertThrows(IOException::class.java) { DocRenderCore.decodeWordBootstrap(failure, 0) }
    }

    @Test fun outerBudgetAllowsSixteenEnvelopeBytesAndEnforcesTheInnerLimit() {
        val max = DocRenderCore.OUTPUT_LIMIT + DocRenderCore.RECEIPT_OVERHEAD + 16
        fun malformed(length: Int): IOException {
            val wire = ByteArray(length)
            envelope().copyInto(wire, endIndex = 16)
            return assertThrows(IOException::class.java) {
                DocRenderCore.decodeWordDisplay(wire, state, colors, owner, "fonts-A", exitCode = 0)
            }
        }
        assertEquals("Unsupported visual receipt version", malformed(max).message)
        assertEquals("Unsupported reader paint receipt", malformed(max + 1).message)
    }

    @Test fun readerCannotOverrideAuthoredExportOrAnotherWorkerOperation() {
        fun reject(text: Boolean = false, selection: FloatArray? = null, baseline: java.io.File? = null,
            inspect: Boolean = false, print: Boolean = false) {
            assertThrows(IllegalArgumentException::class.java) {
                RenderProcess.runCompleted(null, null, java.io.File("owned.docx"), 1, 0, 512, null,
                    textOnly = text, selection = selection, inspectFont = inspect, baselineDirectory = baseline,
                    printWidth = if (print) 360 else 0, onPrintText = if (print) ({ _: ByteArray -> Unit }) else null,
                    readerCommand = { error("Conflicting operation reached the reader command") })
            }
        }
        reject(text = true)
        reject(selection = floatArrayOf(0f, 0f, 1f, 1f))
        reject(inspect = true)
        reject(baseline = java.io.File("baseline"))
        reject(print = true)
    }

    @Test fun originalReceiptsCannotBeMistakenForSemanticOutputOrViceVersa() {
        val authored = inner()
        val reader = envelope(authored)
        assertArrayEquals(png, DocRenderCore.decode(authored, state).copyBytes())
        assertArrayEquals(png, base().page.copyBytes())
        assertThrows(IOException::class.java) { DocRenderCore.decode(reader, state) }
        assertThrows(IOException::class.java) {
            DocRenderCore.decodeWordDisplay(authored, state, colors, owner, "fonts-A", exitCode = 0)
        }
    }

    @Test fun detailMustRetainTheBasesDecisionInBothDirections() {
        for (applied in listOf(false, true)) {
            val retained = base(applied)
            val matching = DocRenderCore.decodeWordDisplay(envelope(inner(true), applied),
                state, colors, owner, "fonts-A", region, retained.context, exitCode = 0)
            assertEquals(applied, matching.context.semanticApplied)
            assertArrayEquals(png, matching.page.copyBytes())
            assertThrows(IOException::class.java) {
                DocRenderCore.decodeWordDisplay(envelope(inner(true), !applied),
                    state, colors, owner, "fonts-A", region, retained.context, exitCode = 0)
            }
        }
    }

    @Test fun changedOwnerSourceGenerationPageFontsOrPaletteCannotReuseBasePolicy() {
        val retained = base().context
        val otherColors = DocRenderCore.WordReaderPalette(-1, 0xff000000.toInt())
        fun rejected(s: DocRenderCore.ViewState = state, o: Any = owner,
            fonts: String = "fonts-A", palette: DocRenderCore.WordReaderPalette = colors) {
            assertThrows(IOException::class.java) {
                DocRenderCore.decodeWordDisplay(envelope(inner(true), palette = palette),
                    s, palette, o, fonts, region, retained, exitCode = 0)
            }
        }
        rejected(o = Any())
        rejected(s = DocRenderCore.ViewState(0, 7, "different-document"))
        rejected(s = DocRenderCore.ViewState(0, 8, "immutable-document"))
        rejected(s = DocRenderCore.ViewState(1, 7, "immutable-document"))
        rejected(fonts = "fonts-B")
        rejected(palette = otherColors)
        assertThrows(IOException::class.java) {
            DocRenderCore.decodeWordDisplay(envelope(inner(true)), state, colors, owner, "fonts-A", region, exitCode = 0)
        }
    }

    @Test fun unsupportedVersionAndPaletteNeverBecomeAnOriginalFallback() {
        for (wire in listOf(envelope().apply { this[3] = '2'.code.toByte() },
            envelope().apply { ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).putInt(4, 2) },
            envelope(palette = DocRenderCore.WordReaderPalette(-1, 0xff000000.toInt())),
            envelope().copyOf(20))) {
            assertThrows(IOException::class.java) {
                DocRenderCore.decodeWordDisplay(wire, state, colors, owner, "fonts-A", exitCode = 0)
            }
        }
    }

    @Test fun cancellationRemainsCancellationEvenWhenBaseWasSemantic() {
        assertThrows(InterruptedIOException::class.java) {
            DocRenderCore.decodeWordDisplay(envelope(inner(true, "CANCELLED"), false),
                state, colors, owner, "fonts-A", region, base().context, exitCode = 1)
        }
    }

    private val crop = PageRegion(.125f, .25f, .875f, .75f, 1, 1)
    private val goldenRegion = RasterRegion(.125f, .25f, .875f, .75f)

    /** Native wire_parts ordering; version 6 has zero text length, as native regions do. */
    private fun versioned(version: Int): ByteArray {
        require(version in 2..6)
        val detail = version == 3 || version == 6
        val hasShadow = version >= 5
        val text = if (version == 4 || version == 5) textGolden else byteArrayOf()
        val note = "golden".toByteArray(Charsets.UTF_8)
        val headerBytes = when (version) { 3 -> 52; 4 -> 40; 5 -> 44; 6 -> 60; else -> 36 }
        val shadow = if (hasShadow) png else byteArrayOf()
        return ByteBuffer.allocate(headerBytes + 16 + note.size + png.size + text.size + shadow.size)
            .order(ByteOrder.LITTLE_ENDIAN).apply {
                put("ZFR$version".toByteArray(Charsets.US_ASCII))
                for (v in intArrayOf(1, 1, 1, 0, 1, note.size, png.size, 1)) putInt(v)
                if (version >= 4) putInt(text.size)
                if (hasShadow) putInt(shadow.size)
                if (detail) for (v in floatArrayOf(crop.left, crop.top, crop.right, crop.bottom)) putFloat(v)
                for (v in floatArrayOf(.125f, .25f, .875f, .75f)) putFloat(v)
                put(note); put(png); put(text); put(shadow)
            }.array()
    }

    private fun reader(body: ByteArray, detail: Boolean = false, applied: Boolean = true) =
        DocRenderCore.decodeWordDisplay(envelope(body, applied), state, colors, owner, "fonts-A",
            if (detail) crop else null, if (detail) base(applied).context else null, exitCode = 0)

    private fun withInt(body: ByteArray, offset: Int, value: Int): ByteArray = body.clone().apply {
        ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, value)
    }

    private fun rejects(body: ByteArray, message: String, detail: Boolean = false) {
        val failure = assertThrows(IOException::class.java) { reader(body, detail) }
        assertEquals(message, failure.message)
    }

    @Test fun sharedZfr4GoldenRetainsTextGeometryAndPngAtReaderOffset() {
        assertArrayEquals(readerGolden, envelope(versioned(4)))
        val expectedWords = listOf(TextBox(0, 3, .125f, .25f, .875f, .75f, resolvedRtl = false))
        val expectedGlyphs = listOf(
            TextBox(0, 1, .125f, .25f, .375f, .75f, resolvedRtl = false),
            TextBox(1, 3, .375f, .25f, .875f, .75f, resolvedRtl = false))
        // The receipt preserves both semantic and authored-fallback decisions exactly.
        for (applied in listOf(false, true)) {
            val result = reader(versioned(4), applied = applied)
            assertEquals(colors, result.context.palette)
            assertEquals(applied, result.context.semanticApplied)
            assertEquals("golden", result.page.note)
            assertArrayEquals(png, result.page.copyBytes())
            assertEquals(listOf(goldenRegion), result.page.rasterRegions)
            val text = requireNotNull(result.page.pageText)
            assertEquals("A\uD83D\uDE00", text.text)
            assertTrue(text.complete)
            assertEquals(expectedWords, text.boxes)
            assertEquals(expectedGlyphs, text.glyphs)
        }
        val textOffset = 40 + 16 + "golden".length + png.size
        rejects(withInt(versioned(4), textOffset + 12, 2), "Page text does not match the visual page")
    }

    @Test fun ordinaryZfr2Through6RemainCompatibleWhileReaderRejectsShadowPayloads() {
        // Broader legacy rejection cases remain in DocRenderCoreTest:
        // bundledSelectionRetainsPngAndBindsItsPageCount and
        // regionReceiptsBindTheExactViewportAndKeepFullPageLimitsSeparate.
        for (version in 2..6) {
            val body = versioned(version)
            val detail = version == 3 || version == 6
            val ordinary = if (detail) DocRenderCore.decodeRegion(body, state, crop)
                else DocRenderCore.decode(body, state)
            assertEquals(1, ordinary.width)
            assertEquals(1, ordinary.height)
            assertEquals(0, ordinary.page)
            assertEquals(1, ordinary.pageCount)
            assertEquals("golden", ordinary.note)
            assertArrayEquals(png, ordinary.copyBytes())
            assertEquals(listOf(goldenRegion), ordinary.rasterRegions)
            if (version == 4 || version == 5) assertEquals("A\uD83D\uDE00", requireNotNull(ordinary.pageText).text)
            else assertNull(ordinary.pageText)
            if (version >= 5) {
                assertArrayEquals(png, ordinary.cachedShadowBytes())
                rejects(body, "Unsupported reader paint payload", detail)
            } else {
                assertNull(ordinary.cachedShadowBytes())
                val display = reader(body, detail).page
                assertArrayEquals(ordinary.copyBytes(), display.copyBytes())
                assertEquals(ordinary.pageText, display.pageText)
                assertEquals(ordinary.rasterRegions, display.rasterRegions)
            }
        }
    }

    @Test fun admittedEnvelopeRejectsTruncatedInnerHeaderFields() {
        // Explicit version-field boundaries. Every outer receipt is at least 48 bytes;
        // none of these cases can pass solely through the short-envelope check.
        val boundaries = listOf(
            2 to listOf(32, 35),                  // raster count
            3 to listOf(36, 40, 44, 48, 51),      // four region coordinates
            4 to listOf(36, 39),                  // text length
            5 to listOf(36, 40, 43),              // text/shadow lengths
            6 to listOf(36, 40, 44, 48, 52, 56, 59))
        for ((version, lengths) in boundaries) for (length in lengths) {
            assertTrue(16 + length >= 48)
            rejects(versioned(version).copyOf(length), "Invalid visual renderer receipt",
                version == 3 || version == 6)
        }
    }

    @Test fun ordinaryPdfDiscriminatorIsNotAdmittedAsReaderPng() {
        // Decoder discriminator fixture only; this does not claim a printable PDF.
        val data = "%PDF-1.7".toByteArray(Charsets.US_ASCII)
        val body = ByteBuffer.allocate(36 + data.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("ZFR2".toByteArray(Charsets.US_ASCII))
            for (v in intArrayOf(2, 1, 1, 0, 1, 0, data.size, 0)) putInt(v)
            put(data)
        }.array()
        assertEquals(DocRenderCore.RenderedPage.PDF, DocRenderCore.decode(body, state).format)
        rejects(body, "Unsupported reader paint payload")
    }

    @Test fun namedDeclaredLengthFailuresCannotShiftPngOrTextPayloads() {
        val full = versioned(4)
        // Negative note, excessive PNG length, and missing note/PNG bytes.
        for ((offset, value) in listOf(24 to -1, 28 to DocRenderCore.OUTPUT_LIMIT + 1,
            24 to 7, 28 to png.size + 1)) {
            rejects(withInt(full, offset, value), "Invalid visual receipt lengths")
        }
        rejects(withInt(full, 32, 65), "Invalid visual raster-region count")
        rejects(withInt(full, 32, 0), "Invalid visual receipt lengths")
        rejects(withInt(full, 36, 31), "Invalid bundled page text size")
        rejects(withInt(full, 36, textGolden.size + 1), "Invalid visual receipt lengths")
        rejects(full.copyOf(full.size - 1), "Invalid visual receipt lengths")
        rejects(full + byteArrayOf(0), "Invalid visual receipt lengths")
        rejects(withInt(versioned(5), 40, 32), "Invalid bundled shadow coverage size")
        rejects(withInt(versioned(5), 40, png.size + 1), "Invalid visual receipt lengths")
        val wrongPngDimensions = full.clone().apply {
            ByteBuffer.wrap(this).order(ByteOrder.BIG_ENDIAN).putInt(40 + 16 + 6 + 16, 2)
        }
        rejects(wrongPngDimensions, "Visual PNG dimensions differ from receipt")
    }

    @Test fun detailMustMatchRequestedCoordinatesDimensionsAndReceiptKind() {
        val detail = versioned(3)
        // Matching positive control reaches a nonzero fractional crop.
        assertArrayEquals(png, reader(detail, true).page.copyBytes())
        val changedLeft = detail.clone().apply {
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).putFloat(36, .25f)
        }
        rejects(changedLeft, "Visual receipt region changed", true)
        rejects(detail, "Visual receipt does not match the requested region")
        rejects(versioned(2), "Visual receipt does not match the requested region", true)
        val failure = assertThrows(IOException::class.java) {
            DocRenderCore.decodeWordDisplay(envelope(detail), state, colors, owner, "fonts-A",
                crop.copy(width = 2), base().context, exitCode = 0)
        }
        assertEquals("Visual receipt dimensions differ from the requested region", failure.message)
        rejects(withInt(versioned(4), 16, 1), "Invalid visual page metadata")
    }

    @Test fun nativeErrorMetadataPreservesCancellationAndOtherMessagesForBaseAndDetail() {
        val messages = listOf("CANCELLED", "Visual reader time limit", "Incomplete font snapshot arguments")
        for (exit in listOf(0, 1)) for (detail in listOf(false, true)) for (message in messages) {
            val body = inner(detail, message)
            // Native errors use zero width/height/page/pages, empty data and unknown regions.
            val header = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
            for (offset in listOf(4, 8, 12, 16, 20, 28)) assertEquals(0, header.getInt(offset))
            assertEquals(-1, header.getInt(32))
            val failure = assertThrows(IOException::class.java) {
                DocRenderCore.decodeWordDisplay(envelope(body, false), state, colors, owner, "fonts-A",
                    if (detail) region else null, if (detail) base(true).context else null, exitCode = exit)
            }
            if (message == "CANCELLED") {
                assertTrue(failure is InterruptedIOException)
                assertEquals("Visual preview cancelled", failure.message)
            } else {
                assertFalse(failure is InterruptedIOException)
                assertEquals(message, failure.message)
            }
        }
    }

    @Test fun missingIdentityOrMisplacedBaseContextCannotAdmitAReceipt() {
        fun rejected(wire: ByteArray? = envelope(), source: DocRenderCore.ViewState = state,
            fonts: String = "fonts-A", context: DocRenderCore.WordReaderContext? = null) {
            assertThrows(IOException::class.java) {
                DocRenderCore.decodeWordDisplay(wire, source, colors, owner, fonts, base = context, exitCode = 0)
            }
        }
        rejected(wire = null)
        rejected(source = DocRenderCore.ViewState(0, 7, ""))
        rejected(fonts = "")
        rejected(context = base().context)
    }

    @Test fun failedProcessCannotPublishAnAppliedOrAuthoredFallbackPage() {
        for (detail in listOf(false, true)) for (applied in listOf(false, true)) {
            val failure = assertThrows(IOException::class.java) {
                DocRenderCore.decodeWordDisplay(envelope(versioned(if (detail) 3 else 4), applied),
                    state, colors, owner, "fonts-A", if (detail) crop else null,
                    if (detail) base(applied).context else null, exitCode = 1)
            }
            assertEquals("Reader returned a page after a failed process", failure.message)
        }
    }

    @Test fun usageWriterAndLauncherFailuresCannotPublishEvenAValidReceipt() {
        for (exit in listOf(2, 3, 125, 137, -1)) {
            val failure = assertThrows(IOException::class.java) {
                DocRenderCore.decodeWordDisplay(readerGolden, state, colors, owner, "fonts-A", exitCode = exit)
            }
            assertEquals(if (exit == 125) "Native process memory limit unavailable"
                else "Visual renderer failed safely (exit $exit)", failure.message)
        }
    }

    @Test fun detailMustRetainBasePaginationForBothPaintPolicies() {
        for (applied in listOf(false, true)) for (count in listOf(1, 2, DocRenderCore.PAGE_LIMIT)) {
            // A valid page-zero receipt may independently advertise any of these counts.
            // Only the bound detail must keep its own retained base's count.
            val full = withInt(inner(), 20, count)
            val retained = DocRenderCore.decodeWordDisplay(envelope(full, applied),
                state, colors, owner, "fonts-A", exitCode = 0)
            val detail = withInt(inner(true), 20, count)
            val matching = DocRenderCore.decodeWordDisplay(envelope(detail, applied),
                state, colors, owner, "fonts-A", region, retained.context, exitCode = 0)
            assertEquals(count, matching.page.pageCount)
            assertEquals(count, matching.context.pageCount)
            val changed = withInt(detail, 20, if (count == 1) 2 else 1)
            // It remains a valid ordinary receipt; only reader base/detail identity rejects it.
            assertEquals(if (count == 1) 2 else 1,
                DocRenderCore.decodeRegion(changed, state, region).pageCount)
            val failure = assertThrows(IOException::class.java) {
                DocRenderCore.decodeWordDisplay(envelope(changed, applied),
                    state, colors, owner, "fonts-A", region, retained.context, exitCode = 0)
            }
            assertEquals("Reader detail changed the retained page count", failure.message)
            assertArrayEquals(png, retained.page.copyBytes())
            assertEquals(count, retained.context.pageCount)
        }
    }
}
