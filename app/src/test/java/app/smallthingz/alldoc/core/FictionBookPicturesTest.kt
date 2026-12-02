package app.smallthingz.alldoc.core

import java.io.File
import java.nio.ByteBuffer
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class FictionBookPicturesTest {
    private val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j1ioAAAAASUVORK5CYII=")
    private fun binary(id: String = "paint", bytes: ByteArray = png, mime: String = "image/png") =
        "<binary id='$id' content-type='$mime'>${Base64.getEncoder().encodeToString(bytes)}</binary>"
    private fun parse(body: String, resources: String = binary(), description: String = ""): Document {
        val file = File.createTempFile("alldoc-fb2-picture-", ".fb2", File("build/tmp/core-tests").also { it.mkdirs() })
        return try {
            file.writeText("<FictionBook xmlns:l='http://www.w3.org/1999/xlink'>$description<body><section>$body</section></body>$resources</FictionBook>")
            DocumentParser.parse(file)
        } finally { file.delete() }
    }

    @Test fun forwardResourcesCoverInlineAndTrailingImagesPreserveSemanticTextAndIdentity() {
        val body = "<title><p>Title</p></title><p>A😀<image l:href='#paint'/>B</p><image l:href='#paint'/>"
        val description = "<description><title-info><coverpage><image l:href='#paint'/></coverpage></title-info></description>"
        val document = parse(body, description = description)
        assertEquals("Title\nA😀B", document.toPlainText())
        assertEquals(listOf(0, 1, 2), document.reflowPictures.map { it.beforeBlock })
        assertEquals(listOf(0, 3, 0), document.reflowPictures.map { it.offsetInBlock })
        val image = document.reflowPictures.first().image
        assertTrue(document.reflowPictures.all { it.image === image })
        assertArrayEquals(png, image.bytes)
        assertEquals(ReflowImageKind.PNG, image.kind)
        assertTrue(document.warnings.isEmpty())
        val withoutImages = parse(body.replace("<image l:href='#paint'/>", ""), resources = "")
        assertEquals(withoutImages.toPlainText(), document.toPlainText())
        assertEquals(withoutImages.toJson(), document.toJson())
    }

    @Test fun missingExternalDuplicateAndMalformedResourcesWarnWithoutDroppingText() {
        for ((href, resources) in listOf(
            "#missing" to binary(), "https://example.invalid/p.png" to binary(),
            "#paint" to (binary() + binary()),
            "#paint" to "<binary id='paint' content-type='image/png'>@@@</binary>",
            "#paint" to binary(mime = "application/octet-stream"),
            "#paint" to binary(mime = "image/jpeg"),
        )) {
            val document = parse("<p>Before</p><image l:href='$href'/><p>After</p>", resources)
            assertEquals("Before\nAfter", document.toPlainText())
            assertTrue(document.reflowPictures.isEmpty())
            assertTrue(document.warnings.any { it.startsWith("Some FictionBook pictures") })
        }
    }

    @Test fun whitespaceBase64AndExistingReflowLimitsAreExplicit() {
        val encoded = Base64.getEncoder().encodeToString(png).chunked(12).joinToString(" \n\t")
        val resource = "<binary id='paint' content-type='image/png'>$encoded</binary>"
        assertArrayEquals(png, parse("<image l:href='#paint'/>", resource).reflowPictures.single().image.bytes)
        val many = parse("<image l:href='#paint'/>".repeat(9) + "<p>Kept</p>")
        assertEquals(8, many.reflowPictures.size)
        assertEquals("Kept", many.toPlainText())
        assertTrue(many.warnings.isNotEmpty())
        val oversizedHeader = png.copyOf().also { ByteBuffer.wrap(it).putInt(16, 1025) }
        val oversized = parse("<image l:href='#paint'/><p>Kept</p>", binary(bytes = oversizedHeader))
        assertTrue(oversized.reflowPictures.isEmpty())
        assertTrue(oversized.warnings.isNotEmpty())
    }

    @Test fun pictureAtStartOfFirstDiscardedParagraphCannotBecomeATrailingPicture() {
        val document = parse("<p>Kept</p>".repeat(4096) + "<p><image l:href='#paint'/>Dropped</p>")
        assertTrue(document.truncated)
        assertEquals(4096, document.sections.single().blocks.size)
        assertTrue(document.reflowPictures.isEmpty())
        assertTrue(document.warnings.any { it.startsWith("Some FictionBook pictures") })
        assertFalse(document.toPlainText().contains("Dropped"))
    }

    @Test fun pictureAfterDiscardedParagraphCannotMoveToTheRetainedExcerptEnd() {
        val document = parse("<p>Kept</p>".repeat(4096) + "<p>Dropped</p><image l:href='#paint'/>")
        assertTrue(document.truncated)
        assertEquals(4096, document.sections.single().blocks.size)
        assertTrue(document.reflowPictures.isEmpty())
        assertTrue(document.warnings.any { it.startsWith("Some FictionBook pictures") })
    }

    @Test fun genuineTerminalPictureBeforeAnyDiscardedBlockRemainsAtItsAuthoredBoundary() {
        for (suffix in listOf("", "<p>Dropped later</p>")) {
            val document = parse("<p>Kept</p>".repeat(4096) + "<image l:href='#paint'/>" + suffix)
            assertEquals(suffix.isNotEmpty(), document.truncated)
            assertEquals(4096, document.sections.single().blocks.size)
            val picture = document.reflowPictures.single()
            assertEquals(4096, picture.beforeBlock)
            assertEquals(0, picture.offsetInBlock)
            assertArrayEquals(png, picture.image.bytes)
            assertTrue(document.warnings.isEmpty())
        }
    }

    @Test fun jpegFrameDimensionsAreMetadataOnlyAndTruncatedSegmentsDecline() {
        // Deliberately header-only: this proves admission dimensions, not decoder/pixel validity.
        val header = byteArrayOf(-1, -40, -1, -64, 0, 11, 8, 0, 2, 0, 3, 1, 1, 17, 0, -1, -39)
        val document = parse("<image l:href='#paint'/>", binary(bytes = header, mime = "image/jpeg"))
        assertEquals(3, document.reflowPictures.single().image.width)
        assertEquals(2, document.reflowPictures.single().image.height)
        val broken = header.copyOf().also { it[5] = 127 }
        assertTrue(parse("<image l:href='#paint'/>", binary(bytes = broken, mime = "image/jpeg")).reflowPictures.isEmpty())
    }
}
