package app.smallthingz.alldoc.core

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.Charset
import java.util.concurrent.CancellationException
import java.util.zip.ZipFile
import javax.xml.parsers.SAXParserFactory
import org.jsoup.nodes.Element
import org.xml.sax.Attributes
import org.xml.sax.SAXException
import org.xml.sax.InputSource
import java.io.StringReader
import org.xml.sax.helpers.DefaultHandler

object DocumentParser {
    const val INPUT_LIMIT = 16 * 1024 * 1024
    const val TEXT_LIMIT = 512 * 1024
    const val DIAGRAM_SOURCE_LIMIT = 64 * 1024
    private const val BLOCK_LIMIT = 4096

    fun parse(file: File, name: String = file.name, mime: String? = null, cancel: () -> Boolean = { false }): Document {
        check(cancel)
        val detected = DocumentProbe.file(file, cancel)
        val hint = DocumentProbe.openingName(name, mime, detected)
            ?: throw IOException("This file type is not supported.")
        return parseDocument(file, hint, displayName = name, cancel = cancel)
    }

    /** The engine already inspected this snapshot; do not scan its archive a second time. */
    internal fun parseDocument(file: File, name: String, displayName: String = name, cancel: () -> Boolean): Document {
        check(cancel)
        // Internal signature routes only: native validation determines the supported document type.
        if (name == "document.cfb" || name == "document.zip")
            return NativeDocuments.preview(read(file, INPUT_LIMIT, cancel), name, NativeDocuments.Cancellation { cancel() })
        val format = DocumentFormats.find(name) ?: throw IOException("This file type is not supported.")
        if (format.id == "iwork") return iwork(file, cancel)
        if (format.id == "pdf") throw IOException("PDF requires the page reader.")
        if (DocumentFormats.isNative(name))
            return NativeDocuments.preview(read(file, INPUT_LIMIT, cancel), name, NativeDocuments.Cancellation { cancel() })
        if (format.id == "mermaid" || format.id == "graphviz") {
            if (file.length() > DIAGRAM_SOURCE_LIMIT)
                throw IOException("This diagram exceeds the 64 KiB source limit.")
            val source = decode(read(file, DIAGRAM_SOURCE_LIMIT, cancel), false)
            check(cancel)
            if (source.toByteArray(Charsets.UTF_8).size > DIAGRAM_SOURCE_LIMIT)
                throw IOException("This diagram exceeds the 64 KiB source limit.")
            val engine = if (format.id == "graphviz") "dot" else "mermaid"
            return Document(format.id, "SOURCE_TEXT", sections = listOf(Section("", blocks = listOf(Block("code", source)))),
                markdown = MarkdownDocument.diagram(source, engine))
        }
        val bytes = read(file, TEXT_LIMIT + 4, cancel, excerpt = true)
        val truncated = file.length() > bytes.size || bytes.size > TEXT_LIMIT
        val text = decode(bytes, truncated)
        check(cancel)
        return when (format.id) {
            "markdown" -> MarkdownDocument.parse(text, truncated, cancel).toDocument()
            TexSource.FORMAT -> TexSource.document(text, truncated, bytes.size <= TexSource.PREVIEW_INPUT_LIMIT, cancel)
            "fictionbook" -> fictionBook(text, truncated, cancel)
            else -> throw IOException("This file type is not supported.")
        }
    }

    internal fun texPreview(file: File, cancel: () -> Boolean): Document? {
        check(cancel)
        if (file.length() > TexSource.PREVIEW_INPUT_LIMIT) return null
        val bytes = read(file, TexSource.PREVIEW_INPUT_LIMIT + 1, cancel, excerpt = true)
        if (bytes.size > TexSource.PREVIEW_INPUT_LIMIT) return null
        val document = TexSource.document(decode(bytes, false), truncated = false, allowPreviews = true, cancel = cancel)
        return document.takeIf { TexSource.isPreview(it.fidelity) }
    }

    internal fun check(cancel: () -> Boolean) {
        if (Thread.currentThread().isInterrupted || cancel()) throw CancellationException("Document read cancelled")
    }

    internal fun removeHiddenSubtrees(root: Element, cancel: () -> Boolean) {
        // Static text retains searchable until-found content, but not ordinary hidden subtrees.
        for (element in root.select("[hidden]")) {
            check(cancel)
            val value = element.attr("hidden")
            if (!(value.equals("until-found", ignoreCase = true) && value.all { it <= '\u007f' })) element.remove()
        }
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean = size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

    private fun read(file: File, limit: Int, cancel: () -> Boolean, excerpt: Boolean = false): ByteArray {
        val expected = file.length()
        if (!excerpt && expected > limit) throw IOException("Document exceeds the ${limit / (1024 * 1024)} MiB input limit.")
        return file.inputStream().use { input ->
            // Owned snapshots have a stable length: fill the final JNI input directly instead
            // of retaining a stream buffer and then copying the whole compressed document.
            // Treat length as a hint so other callers still accept bounded growth/shrinkage.
            var bytes = ByteArray(minOf(expected, limit.toLong()).toInt().coerceAtLeast(0))
            var used = 0
            while (used < limit) {
                check(cancel)
                if (used == bytes.size) {
                    val next = input.read()
                    if (next < 0) break
                    bytes = bytes.copyOf(minOf(limit, maxOf(16 * 1024, bytes.size * 2)))
                    bytes[used++] = next.toByte()
                    continue
                }
                val count = input.read(bytes, used, minOf(16 * 1024, bytes.size - used))
                if (count < 0) break
                used += count
            }
            check(cancel)
            if (!excerpt && input.read() != -1) throw IOException("Document exceeds its input limit.")
            if (used == bytes.size) bytes else bytes.copyOf(used)
        }
    }

    internal fun decode(bytes: ByteArray, truncated: Boolean): String {
        val (encoding, skip) = when {
            bytes.startsWith(byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0, 0)) -> "UTF-32LE" to 4
            bytes.startsWith(byteArrayOf(0, 0, 0xfe.toByte(), 0xff.toByte())) -> "UTF-32BE" to 4
            bytes.startsWith(byteArrayOf(0xff.toByte(), 0xfe.toByte())) -> "UTF-16LE" to 2
            bytes.startsWith(byteArrayOf(0xfe.toByte(), 0xff.toByte())) -> "UTF-16BE" to 2
            bytes.startsWith(byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte())) -> "UTF-8" to 3
            else -> "UTF-8" to 0
        }
        var end = minOf(bytes.size, TEXT_LIMIT)
        if (truncated) {
            if (encoding.startsWith("UTF-32")) end -= (end - skip) % 4
            else if (encoding.startsWith("UTF-16")) {
                end -= (end - skip) % 2
                if (end >= skip + 2) {
                    val a = bytes[end - 2].toInt() and 255; val b = bytes[end - 1].toInt() and 255
                    val last = if (encoding == "UTF-16LE") a or (b shl 8) else (a shl 8) or b
                    if (last in 0xd800..0xdbff) end -= 2
                }
            } else {
                // Retain only complete UTF-8 scalars at an excerpt boundary.
                var start = end
                while (start > skip && bytes[start - 1].toInt() and 0xc0 == 0x80) start--
                if (start > skip) {
                    val lead = bytes[start - 1].toInt() and 255
                    val width = when { lead < 0x80 -> 1; lead in 0xc2..0xdf -> 2; lead in 0xe0..0xef -> 3; lead in 0xf0..0xf4 -> 4; else -> 1 }
                    if (end - start + 1 < width) end = start - 1
                }
            }
        }
        val value = try {
            Charset.forName(encoding).newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes, skip, (end - skip).coerceAtLeast(0))).toString()
        } catch (error: java.nio.charset.CharacterCodingException) { throw IOException("This file is binary or uses an unsupported text encoding.", error) }
        if (value.any { it == '\u0000' } || value.count { it < ' ' && it !in "\n\r\t\u000c" } > value.length / 50)
            throw IOException("This file is binary; no document reader is available for it.")
        return value
    }

    private fun fictionBook(text: String, excerpt: Boolean, cancel: () -> Boolean): Document {
        if (excerpt) throw IOException("FictionBook exceeds the 512 KiB XML input limit.")
        if (text.contains("<!DOCTYPE") || text.contains("<!ENTITY")) throw IOException("FictionBook document types and entities are unsupported.")
        val blocks = ArrayList<Block>()
        val pictures = FictionBookPictures(cancel)
        val path = ArrayList<String>()
        val body = StringBuilder()
        var depth = 0; var capture = 0; var events = 0; var truncated = false
        var row = -1; var column = -1; var capturedKind = "paragraph"
        var bodyDepth = 0
        var sectionDepth = 0
        var titleDepth = 0
        var headingLevel = 0
        val capturedTags = setOf("p", "v", "subtitle", "td", "th")
        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        }
        val parser = factory.newSAXParser()
        parser.parse(InputSource(StringReader(text)), object : DefaultHandler() {
            override fun startElement(uri: String?, localName: String, qName: String?, attributes: Attributes?) {
                check(cancel)
                if (depth == 0 && localName != "FictionBook") throw SAXException("Not a FictionBook document")
                if (++depth > 64 || ++events > 100_000) throw SAXException("XML structure limit")
                path += localName
                // Description metadata includes revision history; only direct bodies are reading content.
                if (depth == 2 && localName == "body") bodyDepth = depth
                // The retained terminal boundary is valid only before any captured block
                // is discarded. Images in/after omitted prose must not migrate to that end.
                val pictureBlock = if (truncated || capture > 0 && blocks.size >= BLOCK_LIMIT) -1 else blocks.size
                pictures.start(path, attributes, bodyDepth > 0, pictureBlock, if (capture > 0) body.length else 0)
                if (bodyDepth == 0) return
                if (localName == "section") sectionDepth++
                if (localName == "title" && titleDepth == 0) titleDepth = depth
                if (localName == "tr") { row++; column = -1 }
                if (localName == "td" || localName == "th") column++
                if (localName in capturedTags) {
                    capture++
                    if (capture == 1) {
                        body.setLength(0)
                        val cell = localName == "td" || localName == "th"
                        headingLevel = when {
                            cell -> 0
                            localName == "subtitle" -> (sectionDepth + 2).coerceAtMost(6)
                            titleDepth > 0 -> (sectionDepth + 1).coerceAtMost(6)
                            else -> 0
                        }
                        capturedKind = if (cell) "cell" else if (headingLevel > 0) "heading" else "paragraph"
                    }
                }
            }
            override fun characters(chars: CharArray, start: Int, length: Int) {
                pictures.characters(chars, start, length)
                if (capture > 0 && body.length < TEXT_LIMIT) body.append(chars, start, minOf(length, TEXT_LIMIT - body.length))
            }
            override fun endElement(uri: String?, localName: String, qName: String?) {
                pictures.end(path)
                path.removeAt(path.lastIndex)
                if (bodyDepth > 0 && localName in capturedTags && --capture == 0) {
                    if (blocks.size < BLOCK_LIMIT) blocks += Block(capturedKind, body.toString(),
                        row = if (capturedKind == "cell") row.coerceAtLeast(0) else -1,
                        column = if (capturedKind == "cell") column.coerceAtLeast(0) else -1,
                        level = headingLevel) else truncated = true
                }
                if (bodyDepth > 0 && localName == "section") sectionDepth--
                if (depth == titleDepth) titleDepth = 0
                if (depth == bodyDepth) bodyDepth = 0
                depth--
            }
        })
        return pictures.attach(Document("fb2", truncated = truncated, sections = listOf(Section("", blocks = blocks))))
    }

    private val previewNames = setOf("QuickLook/Preview.pdf", "preview.jpg", "preview-web.jpg", "QuickLook/Thumbnail.jpg", "preview-micro.jpg")

    internal fun iwork(file: File, cancel: () -> Boolean, previewOutput: ((String) -> OutputStream)? = null): Document {
        check(cancel)
        if (file.length() > INPUT_LIMIT) throw IOException("iWork preview input exceeds 16 MiB.")
        return ZipFile(file).use { zip ->
            check(cancel)
            if (zip.size() > 4096) throw IOException("iWork package has too many entries.")
            val entries = zip.entries().asSequence().filter { it.name in previewNames }.map { it.name }.toList()
            if (previewOutput != null) copyPreview(zip, cancel, previewOutput)
            Document("iwork", "EMBEDDED_PREVIEW_ONLY", warnings = listOf(
                if (entries.isEmpty()) "This iWork package has no supported embedded preview. Export it as PDF or Office format."
                else "Only the saved embedded preview is available; iWork text and structure are not decoded."),
                sections = listOf(Section("Saved previews", blocks = entries.map { Block("metadata", it) })))
        }
    }

    private fun copyPreview(zip: ZipFile, cancel: () -> Boolean, openOutput: (String) -> OutputStream) {
        val entry = previewNames.firstNotNullOfOrNull { zip.getEntry(it) } ?: return
        if (entry.size !in 0L..INPUT_LIMIT.toLong()) throw IOException("Embedded preview exceeds input limits.")
        val checksum = java.util.zip.CRC32()
        var written = 0L
        zip.getInputStream(entry).use { input ->
            check(cancel)
            openOutput(entry.name).use { output ->
                val buffer = ByteArray(8192)
                while (true) {
                    check(cancel)
                    val count = input.read(buffer)
                    if (count < 0) break
                    written += count
                    if (written > INPUT_LIMIT) throw IOException("Embedded preview exceeds input limits.")
                    checksum.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                }
            }
        }
        check(cancel)
        if (written != entry.size || entry.crc != checksum.value) throw IOException("Corrupted embedded preview.")
    }
}
