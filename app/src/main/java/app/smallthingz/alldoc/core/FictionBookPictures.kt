package app.smallthingz.alldoc.core

import org.xml.sax.Attributes
import java.nio.ByteBuffer
import java.util.Base64

/** FB2 resources stay inside the existing bounded XML snapshot; never resolve external hrefs. */
internal class FictionBookPictures(private val cancel: () -> Boolean) {
    private data class Reference(val block: Int, val offset: Int, val id: String?)
    private data class Binary(val mime: String?, val encoded: String)
    private val references = ArrayList<Reference>()
    private val binaries = HashMap<String, Binary>()
    private val duplicateIds = HashSet<String>()
    private var binaryId: String? = null
    private var binaryMime: String? = null
    private var binary: StringBuilder? = null
    private var omitted = false
    private var unsupportedAttachment = false

    fun start(path: List<String>, attributes: Attributes?, inBody: Boolean, block: Int, offset: Int) {
        if (path.size == 2 && path.last() == "binary") {
            binaryId = attributes?.getValue("id")
            binaryMime = attributes?.getValue("content-type")
            binary = StringBuilder()
        }
        val cover = path == listOf("FictionBook", "description", "title-info", "coverpage", "image")
        if (path.last() == "image" && (inBody || cover)) {
            val href = attributes?.getValue("http://www.w3.org/1999/xlink", "href")
                ?: attributes?.getValue("href")
            val id = href?.takeIf { it.startsWith('#') && it.length > 1 }?.substring(1)
            if (references.size == 8) omitted = true
            else references += Reference(if (cover) 0 else block, if (cover) 0 else offset, id)
        }
    }

    fun characters(chars: CharArray, start: Int, length: Int) {
        DocumentParser.check(cancel)
        binary?.append(chars, start, length)
    }

    fun end(path: List<String>) {
        if (path.size != 2 || path.last() != "binary") return
        binaryId?.takeIf { it.isNotEmpty() }?.let { id ->
            val value = Binary(binaryMime, binary.toString())
            if (binaries.putIfAbsent(id, value) != null) duplicateIds += id
            if (binaryMime !in setOf("image/png", "image/jpeg")) unsupportedAttachment = true
        }
        binary = null; binaryId = null; binaryMime = null
    }

    fun attach(document: Document): Document {
        var bytesLeft = 512 * 1024
        var pixelsLeft = 1024 * 1024
        val decoded = HashMap<String, ReflowEncodedImage?>()
        val pictures = ArrayList<ReflowPicture>()
        for (reference in references.sortedWith(compareBy({ it.block }, { it.offset }))) {
            DocumentParser.check(cancel)
            val id = reference.id
            val resource = id?.takeUnless { it in duplicateIds }?.let(binaries::get)
            val blocks = document.sections.single().blocks
            val block = blocks.getOrNull(reference.block)
            val validOffset = reference.block in 0..blocks.size &&
                reference.offset in 0..(block?.text?.length ?: 0) &&
                !(reference.offset > 0 && reference.offset < (block?.text?.length ?: 0) &&
                    block!!.text[reference.offset - 1].isHighSurrogate() && block.text[reference.offset].isLowSurrogate())
            if (id == null || resource == null || !validOffset) { omitted = true; continue }
            if (!decoded.containsKey(id)) {
                val image = decode(resource)
                decoded[id] = image?.takeIf { it.bytes.size <= bytesLeft && it.width * it.height <= pixelsLeft }
                decoded[id]?.let { bytesLeft -= it.bytes.size; pixelsLeft -= it.width * it.height }
            }
            val image = decoded[id]
            if (image == null) omitted = true
            else pictures += ReflowPicture(0, reference.block, 0, image, reference.offset)
        }
        val warnings = document.warnings + listOfNotNull(
            "Some FictionBook pictures are missing, unsupported or exceed the image limits.".takeIf { omitted },
            "Non-image FictionBook binary attachments are not displayed.".takeIf { unsupportedAttachment },
        )
        return document.copy(reflowPictures = pictures, warnings = warnings)
    }

    private fun decode(resource: Binary): ReflowEncodedImage? {
        val kind = when (resource.mime) {
            "image/png" -> ReflowImageKind.PNG
            "image/jpeg" -> ReflowImageKind.JPEG
            else -> return null
        }
        // Ignore XML whitespace only, not arbitrary corrupt base64 characters.
        val compact = buildString {
            resource.encoded.forEachIndexed { index, char ->
                if (index % 4096 == 0) DocumentParser.check(cancel)
                if (char !in " \r\n\t") append(char)
            }
        }
        if (compact.length > ((128 * 1024 + 2) / 3) * 4) return null
        val bytes = try { Base64.getDecoder().decode(compact) } catch (_: IllegalArgumentException) { return null }
        if (bytes.size !in 4..128 * 1024) return null
        val dimensions = if (kind == ReflowImageKind.PNG) pngDimensions(bytes) else jpegDimensions(bytes)
        val (width, height) = dimensions ?: return null
        if (width !in 1..1024 || height !in 1..1024) return null
        // Decode validity, exact dimensions, JPEG orientation and sRGB conversion are
        // independently checked by the existing TextSession picture decoder.
        return ReflowEncodedImage(kind, width, height, bytes)
    }

    private fun pngDimensions(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 45) return null
        val input = ByteBuffer.wrap(bytes)
        if (input.int != 0x89504e47.toInt() || input.int != 0x0d0a1a0a ||
            input.int != 13 || input.int != 0x49484452) return null
        return input.int to input.int
    }

    private fun jpegDimensions(bytes: ByteArray): Pair<Int, Int>? {
        fun at(index: Int) = bytes[index].toInt() and 255
        fun word(index: Int) = at(index) * 256 + at(index + 1)
        if (at(0) != 255 || at(1) != 216 || at(bytes.size - 2) != 255 || at(bytes.lastIndex) != 217) return null
        var p = 2
        while (p < bytes.size - 2) {
            DocumentParser.check(cancel)
            if (at(p++) != 255) return null
            while (p < bytes.size && at(p) == 255) p++
            if (p >= bytes.size) return null
            val marker = at(p++)
            if (marker in setOf(0, 216, 217, 218)) return null
            if (marker == 1 || marker in 208..215) continue
            if (p + 2 > bytes.size) return null
            val length = word(p)
            if (length < 2 || length > bytes.size - p) return null
            if (marker in setOf(192, 193, 194)) {
                if (length < 8 || at(p + 2) != 8 || length != 8 + 3 * at(p + 7)) return null
                return word(p + 5) to word(p + 3)
            }
            p += length
        }
        return null
    }
}
