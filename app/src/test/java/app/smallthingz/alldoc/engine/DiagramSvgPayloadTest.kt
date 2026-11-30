package app.smallthingz.alldoc.engine

import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiagramSvgPayloadTest {
    @get:Rule val scratch = TemporaryFolder()

    @Test fun diagramSourceAdmissionKeepsTheInclusiveUtf8ByteLimit() {
        val limit = DiagramRenderer.MAX_SOURCE_BYTES
        val threeByte = "中".repeat(limit / 3)
        val pair = "\uD83D\uDE03"
        for (source in listOf("", "abc", "a".repeat(limit), "a".repeat(limit + 1),
                threeByte, threeByte + "a", threeByte + "ab", pair.repeat(limit / 4),
                pair.repeat(limit / 4) + "a", "\uD800", "a".repeat(limit - 1) + "\uD800")) {
            assertEquals(source.toByteArray(Charsets.UTF_8).size > limit,
                DiagramRenderer.exceedsSourceByteLimit(source))
        }
        assertThrows(IOException::class.java) { NativeDiagramOutput.sourceBytes("\uD800") }
    }

    @Test fun independentRasterInputsKeepTheValidatedBytesAfterFileReplacement() {
        val text = "\uFEFF<svg>" + "a".repeat(8184) + "\uD83D\uDE03\u4E2D\r\n</svg>"
        val bytes = text.toByteArray(Charsets.UTF_8)
        val file = scratch.newFile().apply { writeBytes(bytes) }
        val svg = DiagramSvgPayload.read(file, bytes.size, text.length) {}
        file.writeText("replaced")
        assertEquals(text.length, svg.utf16Units)
        val first = svg.openStream()
        assertEquals(bytes[0].toInt() and 255, first.read())
        val second = svg.openStream().readBytes()
        assertArrayEquals(bytes, second)
        second.fill(0)
        assertArrayEquals(bytes.copyOfRange(1, bytes.size), first.readBytes())
        assertArrayEquals(bytes, svg.openStream().readBytes())
    }

    @Test fun strictDecodeStillRejectsMalformedTruncatedBlankAndOversizedInput() {
        val file = scratch.newFile()
        fun rejected(bytes: ByteArray, byteLimit: Int = 40, unitLimit: Int = 40) {
            file.writeBytes(bytes)
            assertThrows(IOException::class.java) { DiagramSvgPayload.read(file, byteLimit, unitLimit) {} }
        }
        rejected(byteArrayOf(65, -64, -81))
        rejected(byteArrayOf(65, -16, -97))
        rejected(byteArrayOf())
        rejected(" \t\u00A0\u2003".toByteArray())
        val supplementary = "\uD83D\uDE03".toByteArray()
        rejected(supplementary, byteLimit = 3)
        rejected(supplementary, unitLimit = 1)
        assertEquals(2, DiagramSvgPayload.read(file, 4, 2) {}.utf16Units)
        for (delta in listOf(-1L, 1L)) {
            val changed = object : File(file.path) { override fun length() = super.length() + delta }
            assertThrows(IOException::class.java) { DiagramSvgPayload.read(changed, 5, 4) {} }
        }
    }

    @Test fun cancellationDuringChunkedDecodePropagates() {
        val file = scratch.newFile().apply { writeText("x".repeat(16384)) }
        var checks = 0
        assertThrows(InterruptedIOException::class.java) {
            DiagramSvgPayload.read(file, 16384, 16384) {
                if (++checks == 5) throw InterruptedIOException("cancelled during decode")
            }
        }
        assertEquals(5, checks)
    }

    @Test fun cacheChargesTheGreaterOfOriginalUtf16EstimateAndWireSize() {
        for ((text, charge) in listOf("ABC" to 6L, "\u4E2D\u4E2D" to 6L, "\uD83D\uDE03" to 4L)) {
            val key = DiagramSvgCache.Key("s", "mermaid", "config", "renderer")
            val svg = DiagramSvgPayload.fromString(text)
            val value = ReusableDiagramSvg(svg, 1f, 1f, DiagramTextDescription.Available("x"))
            assertEquals(charge, svg.retentionCharge)
            assertTrue(DiagramSvgCache<String>(charge + 4).eligible(key, value))
            assertFalse(DiagramSvgCache<String>(charge + 3).eligible(key, value))
        }
    }
}
