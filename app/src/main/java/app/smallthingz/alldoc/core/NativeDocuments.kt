package app.smallthingz.alldoc.core

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.concurrent.CancellationException

/** Bounded semantic Office preview. All methods except supportsName belong on a worker. */
object NativeDocuments {
    const val MAX_INPUT_BYTES = 16 * 1024 * 1024
    private const val MAX_WIRE_BYTES = 2 * 1024 * 1024
    fun interface Cancellation { fun isCancelled(): Boolean }

    class PreviewException(@JvmField val code: String, message: String?) : IOException(message)

    private object Native {
        val AVAILABLE = try {
            System.loadLibrary("alldoc")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
    @JvmStatic fun isAvailable(): Boolean = Native.AVAILABLE

    /** The name is only a routing hint; the parser validates the content independently. */
    @JvmStatic fun supportsName(name: String?): Boolean = name != null && DocumentFormats.isNative(name)

    @JvmStatic @Throws(IOException::class)
    fun preview(input: ByteArray, nameHint: String?, cancellation: Cancellation?): Document {
        val hint = nameHint ?: ""
        val combined = Cancellation {
            Thread.currentThread().isInterrupted || cancellation?.isCancelled() == true
        }
        check(combined)
        if (input.size > MAX_INPUT_BYTES || hint.length > 512)
            throw PreviewException("LIMIT", "Document input exceeds preview limits")
        if (!isAvailable()) throw PreviewException("UNAVAILABLE", "Native document preview is unavailable")
        val wire = previewNative(input, hint, combined)
        check(combined)
        if (wire == null)
            throw PreviewException("MALFORMED", "Invalid document preview result")
        return decode(wire, combined)
    }

    internal fun decode(wire: ByteArray, combined: Cancellation): Document {
        if (wire.size > MAX_WIRE_BYTES) throw PreviewException("MALFORMED", "Invalid document preview result")
        try {
            DataInputStream(ByteArrayInputStream(wire)).use { stream ->
                val magic = stream.readInt()
                val typedImages = magic == 0x5a464437
                val hasPictures = magic == 0x5a464436 || typedImages
                val wireVersion = when (magic) {
                    0x5a464431 -> 1
                    0x5a464432 -> 2
                    0x5a464433 -> 3
                    0x5a464434 -> 4
                    0x5a464435 -> 5
                    0x5a464436, 0x5a464437 -> stream.readUnsignedByte().also {
                        if (it !in 1..3) throw IOException("Invalid reflow text schema")
                    }
                    else -> throw IOException("Invalid preview protocol")
                }
                if (stream.readUnsignedByte() != 0) {
                    val code = string(stream)
                    val message = string(stream)
                    if (code == "CANCELLED") throw CancellationException(message)
                    throw PreviewException(code, message)
                }
                val format = string(stream)
                if (wireVersion == 3 && format != "EPUB") throw IOException("Invalid preview direction format")
                val truncated = stream.readBoolean()
                if (wireVersion == 4 && (format != "ODP" || truncated)) throw IOException("Invalid positioned slide format")
                if (wireVersion == 5 && format != "ODT") throw IOException("Invalid ODT paragraph format")
                val warnings = ArrayList<String>()
                repeat(count(stream, 32)) { warnings.add(string(stream)) }
                val sections = ArrayList<Section>()
                val ns = count(stream, 64)
                var blocks = 0
                var textBytes = 0
                var styleBudget = 32768
                var directionBudget = 8192
                repeat(ns) {
                    check(combined)
                    val title = string(stream)
                    val kind = string(stream)
                    if (kind != "sheet" && kind != "slide" && kind != "document")
                        throw IOException("Unknown preview section")
                    val values = ArrayList<Block>()
                    val nb = count(stream, 4096)
                    blocks += nb
                    if (blocks > 4096) throw IOException("Too many preview blocks")
                    repeat(nb) {
                        val k = string(stream)
                        val t = string(stream)
                        val row = stream.readInt()
                        val column = stream.readInt()
                        val level = stream.readInt()
                        textBytes += t.toByteArray(StandardCharsets.UTF_8).size
                        if (textBytes > 512 * 1024 || level < 0 || level > 6 ||
                            (k != "paragraph" && k != "heading" && k != "cell") ||
                            (if (k == "cell") row < 0 || column < 0 else row != -1 || column != -1))
                            throw IOException("Invalid preview block")
                        val runCount = if (wireVersion in 2..3) count(stream, styleBudget) else 0
                        styleBudget -= runCount
                        val styles = if (runCount == 0) emptyList() else buildList {
                            var previousEnd = 0
                            repeat(runCount) {
                                val start = stream.readInt()
                                val end = stream.readInt()
                                val flags = stream.readUnsignedByte()
                                if (start < previousEnd || end <= start || end > t.length || flags !in 1..3 ||
                                    t[start].isLowSurrogate() || (end < t.length && t[end].isLowSurrogate()))
                                    throw IOException("Invalid preview style")
                                add(InlineTextStyle(start, end, flags and 1 != 0, flags and 2 != 0))
                                previousEnd = end
                            }
                        }
                        val direction = if (wireVersion == 3) {
                            val base = ParagraphDirection.entries.getOrNull(stream.readUnsignedByte())
                                ?: throw IOException("Invalid preview paragraph direction")
                            val directionCount = count(stream, directionBudget)
                            directionBudget -= directionCount
                            val runs = readDirectionRuns(stream, t, directionCount, combined)
                            if (base != ParagraphDirection.DEFAULT || runs.isNotEmpty()) BlockDirection(base, runs) else null
                        } else null
                        val breakFlag = if (wireVersion == 5) stream.readUnsignedByte() else 0
                        val rgb = if (wireVersion == 5) stream.readInt() else -1
                        if (breakFlag !in 0..1 || rgb !in -1..0xffffff ||
                            k == "cell" && (breakFlag != 0 || rgb != -1))
                            throw IOException("Invalid ODT paragraph style")
                        values.add(Block(k, t, row, column, level, styles, direction,
                            breakBeforePage = breakFlag == 1, textRgb = rgb.takeIf { it >= 0 }))
                    }
                    sections.add(Section(title, kind, values.toList()))
                }
                if (wireVersion == 4) {
                    if (sections.isEmpty()) throw IOException("Missing slide layout")
                    for (i in sections.indices) {
                        val section = sections[i]
                        if (section.kind != "slide" || section.blocks.any { it.kind != "paragraph" && it.kind != "heading" })
                            throw IOException("Invalid positioned slide body")
                        sections[i] = section.copy(placement = readOdpPlacement(stream, section.blocks.size, combined))
                    }
                }
                val pictures = if (hasPictures) readReflowPictures(stream, format, sections, typedImages, combined) else emptyList()
                if (stream.available() != 0) throw IOException("Trailing preview data")
                check(combined)
                return Document(format, "TEXT_STRUCTURE", truncated, warnings.toList(), sections.toList(), reflowPictures = pictures)
            }
        } catch (expected: PreviewException) {
            throw expected
        } catch (invalid: IOException) {
            throw PreviewException("MALFORMED", invalid.message)
        }
    }

    private fun readReflowPictures(stream: DataInputStream, format: String, sections: List<Section>,
        typed: Boolean, cancellation: Cancellation): List<ReflowPicture> {
        if (format != "EPUB" && format != "RTF") throw IOException("Invalid reflow picture format")
        val resources = count(stream, 8)
        if (resources == 0) throw IOException("Empty reflow picture table")
        var bytesLeft = 512 * 1024
        var pixelsLeft = 1024 * 1024
        val images = List(resources) {
            check(cancellation)
            val kind = if (typed) when (stream.readUnsignedByte()) {
                1 -> ReflowImageKind.PNG
                2 -> ReflowImageKind.JPEG
                else -> throw IOException("Invalid reflow image kind")
            } else ReflowImageKind.PNG
            var width = if (typed) stream.readInt() else 0
            var height = if (typed) stream.readInt() else 0
            val size = count(stream, minOf(bytesLeft, 128 * 1024))
            if (size < 4 || size > stream.available()) throw IOException("Invalid reflow picture length")
            val bytes = ByteArray(size).also(stream::readFully)
            if (kind == ReflowImageKind.PNG) {
                val header = ByteBuffer.wrap(bytes)
                if (size < 45 || header.int != 0x89504e47.toInt() || header.int != 0x0d0a1a0a ||
                    header.int != 13 || header.int != 0x49484452) throw IOException("Invalid reflow PNG header")
                val pngWidth = header.int
                val pngHeight = header.int
                if (typed && (width != pngWidth || height != pngHeight)) throw IOException("Reflow PNG dimensions differ")
                width = pngWidth
                height = pngHeight
            } else if (bytes[0] != 0xff.toByte() || bytes[1] != 0xd8.toByte() ||
                bytes[size - 2] != 0xff.toByte() || bytes.last() != 0xd9.toByte()) {
                throw IOException("Invalid reflow JPEG envelope")
            }
            if (width !in 1..1024 || height !in 1..1024 || width * height > pixelsLeft)
                throw IOException("Invalid reflow picture dimensions")
            bytesLeft -= size
            pixelsLeft -= width * height
            ReflowEncodedImage(kind, width, height, bytes)
        }
        if (typed && images.none { it.kind == ReflowImageKind.JPEG }) throw IOException("Missing reflow JPEG resource")
        val length = count(stream, 8)
        if (length < resources) throw IOException("Missing reflow picture placements")
        var previousSection = -1
        var previousBlock = 0
        val referenced = BooleanArray(resources)
        val placements = List(length) {
            check(cancellation)
            val section = count(stream, sections.lastIndex)
            val block = count(stream, sections[section].blocks.size)
            if (section < previousSection || section == previousSection && block < previousBlock)
                throw IOException("Invalid reflow picture order")
            previousSection = section
            previousBlock = block
            val displayWidth = count(stream, 4096)
            val resource = count(stream, images.lastIndex)
            referenced[resource] = true
            ReflowPicture(section, block, displayWidth, images[resource])
        }
        if (referenced.any { !it }) throw IOException("Unreferenced reflow image resource")
        return placements
    }

    private fun readOdpPlacement(stream: DataInputStream, blocks: Int, cancellation: Cancellation): OdpSlidePlacement {
        check(cancellation)
        val width = stream.readInt()
        val height = stream.readInt()
        if (width <= 0 || height <= 0) throw IOException("Invalid slide dimensions")
        var nextBlock = 0
        var previousBottom = 0
        val frames = buildList {
            repeat(count(stream, blocks)) {
                check(cancellation)
                val f = OdpTextFrame(stream.readInt(), stream.readInt(), stream.readInt(), stream.readInt(),
                    stream.readInt(), stream.readInt())
                if (f.x < 0 || f.y < previousBottom || f.width <= 0 || f.height <= 0 ||
                    f.x.toLong() + f.width > width || f.y.toLong() + f.height > height ||
                    f.firstBlock != nextBlock || f.count !in 1..(blocks - nextBlock)) throw IOException("Invalid slide text frame")
                previousBottom = f.y + f.height
                nextBlock += f.count
                add(f)
            }
        }
        if (nextBlock != blocks) throw IOException("Incomplete slide text frames")
        val styles = buildList {
            repeat(blocks) {
                check(cancellation)
                val size = stream.readInt()
                val flags = stream.readInt()
                val rgb = stream.readInt()
                if (size <= 0 || flags !in 0..1 || rgb !in -1..0xffffff) throw IOException("Invalid slide text style")
                add(OdpParagraphStyle(size, flags == 1, rgb))
            }
        }
        return OdpSlidePlacement(width, height, frames, styles)
    }

    private fun readDirectionRuns(stream: DataInputStream, text: String, count: Int,
        cancellation: Cancellation): List<DirectionRun> = buildList {
        val ends = ArrayDeque<Int>()
        var previousStart = -1
        repeat(count) { index ->
            if (index % 128 == 0) check(cancellation)
            val start = stream.readInt()
            val end = stream.readInt()
            val kind = InlineDirection.entries.getOrNull(stream.readUnsignedByte() - 1)
                ?: throw IOException("Invalid preview inline direction")
            if (start < 0 || start < previousStart || end <= start || end > text.length ||
                text[start].isLowSurrogate() || end < text.length && text[end].isLowSurrogate())
                throw IOException("Invalid preview direction range")
            while (ends.lastOrNull()?.let { start >= it } == true) ends.removeLast()
            if (ends.size >= 24 || ends.lastOrNull()?.let { end > it } == true)
                throw IOException("Crossing or excessive preview directions")
            ends.addLast(end)
            add(DirectionRun(start, end, kind))
            previousStart = start
        }
    }

    private fun count(stream: DataInputStream, max: Int): Int {
        val n = stream.readInt()
        if (n < 0 || n > max) throw IOException("Preview count exceeds bounds")
        return n
    }
    private fun string(stream: DataInputStream): String {
        val n = count(stream, 512 * 1024)
        if (n > stream.available()) throw IOException("Truncated preview string")
        val data = ByteArray(n)
        stream.readFully(data)
        return try {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString()
        } catch (malformed: CharacterCodingException) {
            throw IOException("Invalid preview Unicode", malformed)
        }
    }
    private fun check(cancellation: Cancellation) {
        if (cancellation.isCancelled()) throw CancellationException("Document preview cancelled")
    }
    @JvmStatic private external fun previewNative(
        input: ByteArray, nameHint: String, cancellation: Cancellation
    ): ByteArray?
}
