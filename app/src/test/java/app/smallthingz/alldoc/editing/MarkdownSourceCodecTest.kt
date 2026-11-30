package app.smallthingz.alldoc.editing

import org.junit.Assert.*
import org.junit.Test

class MarkdownSourceCodecTest {
    private val bom = byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte())

    @Test fun unchangedUnicodeSourceRoundTripsItsExactBytesAndLineEndings() {
        val normalized = "# Café 🪷\n\n```mermaid\ngraph TD\n  A[東京] --> B[Done]\n```\n"
        for (newline in MarkdownNewline.entries) {
            for (hasBom in listOf(false, true)) {
                val rawText = if (newline == MarkdownNewline.CRLF) normalized.replace("\n", "\r\n") else normalized
                val bytes = (if (hasBom) bom else byteArrayOf()) + rawText.toByteArray(Charsets.UTF_8)
                val decoded = MarkdownSourceCodec.decode(bytes)

                assertEquals(normalized, decoded.text)
                assertEquals(MarkdownSourceCodec(hasBom, newline), decoded.codec)
                assertEquals(bytes.size, decoded.codec.encodedByteCount(decoded.text))
                assertArrayEquals(bytes, decoded.codec.encode(decoded.text))
            }
        }
    }

    @Test fun emptySourceAndTrailingNewlineRemainDistinct() {
        for (bytes in listOf(byteArrayOf(), bom, "\n".toByteArray(), "\r\n".toByteArray(),
            "No final newline".toByteArray(), "A\n\n".toByteArray())) {
            val decoded = MarkdownSourceCodec.decode(bytes)
            assertArrayEquals(bytes, decoded.codec.encode(decoded.text))
        }
    }

    @Test fun editsPreserveBomAndCrLfWithoutChangingCanonicalEditorText() {
        val decoded = MarkdownSourceCodec.decode(bom + "# Before\r\n".toByteArray())
        val changed = "# After\n\nA new paragraph 🌿"
        val encoded = decoded.codec.encode(changed)

        assertArrayEquals(bom + changed.replace("\n", "\r\n").toByteArray(Charsets.UTF_8), encoded)
        assertEquals(changed, MarkdownSourceCodec.decode(encoded).text)
    }

    @Test fun malformedUtf8NeverSilentlyReplacesSourceCharacters() {
        val malformed = listOf(
            byteArrayOf(0x80.toByte()),
            byteArrayOf(0xc0.toByte(), 0xaf.toByte()),
            byteArrayOf(0xe2.toByte(), 0x82.toByte()),
            byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte()),
            byteArrayOf(0xf4.toByte(), 0x90.toByte(), 0x80.toByte(), 0x80.toByte()),
            byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0x41, 0x00),
            byteArrayOf(0xfe.toByte(), 0xff.toByte(), 0x00, 0x41),
            byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0x00, 0x00, 0x41, 0x00, 0x00, 0x00),
            byteArrayOf(0x00, 0x00, 0xfe.toByte(), 0xff.toByte(), 0x00, 0x00, 0x00, 0x41),
        )
        for (bytes in malformed) rejected { MarkdownSourceCodec.decode(bytes) }
    }

    @Test fun mixedAndBareCarriageReturnLineEndingsRequireAnExplicitSourceDecision() {
        for (source in listOf("A\nB\r\n", "A\r\nB\n", "A\rB", "A\r")) {
            rejected { MarkdownSourceCodec.decode(source.toByteArray()) }
        }
    }

    @Test fun invalidEditorSurrogatesAreRejectedInsteadOfSavedAsReplacementBytes() {
        val codec = MarkdownSourceCodec(false, MarkdownNewline.LF)
        for (source in listOf("\uD800", "\uDC00", "before\uD800after")) {
            rejected { codec.encode(source) }
        }
    }

    @Test fun unsupportedSourceAndEditorControlsAreRefusedWithoutSilentConversion() {
        rejected { MarkdownSourceCodec.decode("before\u0000after".toByteArray()) }
        val codec = MarkdownSourceCodec(false, MarkdownNewline.LF)
        rejected { codec.encode("before\u0000after") }
        rejected { codec.encode("before\rafter") }
    }

    @Test fun sourceLimitIsMeasuredInRawBytesIncludingBom() {
        val limit = MarkdownSourceCodec.TEXT_LIMIT
        val exact = ByteArray(limit) { 'a'.code.toByte() }
        assertEquals(limit, MarkdownSourceCodec.decode(exact).text.length)
        rejected { MarkdownSourceCodec.decode(exact + byteArrayOf('b'.code.toByte())) }

        val exactWithBom = bom + ByteArray(limit - bom.size) { 'x'.code.toByte() }
        val decoded = MarkdownSourceCodec.decode(exactWithBom)
        assertArrayEquals(exactWithBom, decoded.codec.encode(decoded.text))
        rejected { decoded.codec.encode(decoded.text + "x") }
    }

    @Test fun outputLimitCountsUtf8AndRestoredCrLfExpansion() {
        val limit = MarkdownSourceCodec.TEXT_LIMIT
        val unicode = "🪷".repeat(limit / 4)
        val lf = MarkdownSourceCodec(false, MarkdownNewline.LF)
        assertEquals(limit, lf.encodedByteCount(unicode))
        assertEquals(limit, lf.encode(unicode).size)
        rejected { lf.encode(unicode + "a") }

        val crlf = MarkdownSourceCodec(false, MarkdownNewline.CRLF)
        val normalized = "\n".repeat(limit / 2)
        assertEquals(limit, crlf.encodedByteCount(normalized))
        assertEquals(limit, crlf.encode(normalized).size)
        rejected { crlf.encode(normalized + "a") }
    }

    @Test fun replacementCountUsesOnlyTheSelectedSourceSubstringAndRetainedDestination() {
        val destination = "prefix old suffix\n"
        val source = "ignored[🪷\nCafé]ignored"
        val start = source.indexOf('[') + 1
        val end = source.indexOf(']')
        for (newline in MarkdownNewline.entries) {
            for (bom in listOf(false, true)) {
                val codec = MarkdownSourceCodec(bom, newline)
                assertReplacementCount(codec, destination, 7, 10, source, start, end)
                assertReplacementCount(codec, destination, 0, 0, source, start, end)
                assertReplacementCount(codec, destination, destination.length, destination.length, source, start, end)
                assertReplacementCount(codec, destination, 0, destination.length, source, start, end)
            }
        }
    }

    @Test fun replacementCountRecognizesSurrogatePairsAcrossAllSegmentSeams() {
        val codec = MarkdownSourceCodec(false, MarkdownNewline.LF)
        assertReplacementCount(codec, "a\uD83Dx", 2, 3, "!\uDE00?", 1, 2)
        assertReplacementCount(codec, "x\uDE00b", 0, 1, "!\uD83D?", 1, 2)
        assertReplacementCount(codec, "a\uD83Dx\uDE00b", 2, 3, "", 0, 0)
    }

    @Test fun replacementCountRejectsBrokenPairsAndChangedRanges() {
        val codec = MarkdownSourceCodec(false, MarkdownNewline.LF)
        val destination = "a\uD83D\uDE00b"
        rejected { codec.encodedReplacementByteCount(destination, 1, 2, "", 0, 0) }
        rejected { codec.encodedReplacementByteCount(destination, 2, 3, "", 0, 0) }
        rejected { codec.encodedReplacementByteCount(destination, 2, 2, "x", 0, 1) }
        rejected { codec.encodedReplacementByteCount(destination, 1, 3, "\uD83D\uDE00", 0, 1) }
        rejected { codec.encodedReplacementByteCount(destination, -1, 1, "x", 0, 1) }
        rejected { codec.encodedReplacementByteCount(destination, 2, 1, "x", 0, 1) }
        rejected { codec.encodedReplacementByteCount(destination, 0, 0, "x", 0, 2) }
    }

    @Test fun replacementCountIncludesBomAndCrLfAndRejectsCombinedLengthBeforeReading() {
        val codec = MarkdownSourceCodec(true, MarkdownNewline.CRLF)
        val limit = MarkdownSourceCodec.TEXT_LIMIT
        val destination = "\n".repeat((limit - 4) / 2) + "x"
        assertEquals(limit, codec.encodedReplacementByteCount(destination, destination.lastIndex,
            destination.length, "y", 0, 1))
        rejected { codec.encodedReplacementByteCount(destination, 0, 0, "a", 0, 1) }
        rejected { codec.encodedReplacementByteCount(destination, destination.lastIndex,
            destination.length, "🪷", 0, 2) }

        val huge = object : CharSequence {
            override val length = Int.MAX_VALUE
            override fun get(index: Int): Char = error("An oversized replacement must be refused before reading characters")
            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = error("No candidate substring is needed")
        }
        rejected { codec.encodedReplacementByteCount(huge, 0, 0, "a", 0, 1) }
    }

    private fun assertReplacementCount(codec: MarkdownSourceCodec, destination: String, dstart: Int, dend: Int,
        source: String, start: Int, end: Int) {
        val candidate = destination.substring(0, dstart) + source.substring(start, end) + destination.substring(dend)
        assertEquals(codec.encode(candidate).size,
            codec.encodedReplacementByteCount(destination, dstart, dend, source, start, end))
    }

    private fun rejected(action: () -> Unit) {
        val failure = assertThrows(MarkdownEditException::class.java) { action() }
        assertFalse("Editing refusal must explain why the source cannot be preserved", failure.message.isNullOrBlank())
    }
}
