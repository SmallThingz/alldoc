package app.smallthingz.alldoc.core

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.Charset
import java.util.concurrent.CancellationException
import org.jsoup.nodes.Element

/** Common bounded text rules; no file dispatch or native importer dependency. */
internal object DocumentReadPolicy {
    const val INPUT_LIMIT = 16 * 1024 * 1024
    const val TEXT_LIMIT = 512 * 1024

    fun check(cancel: () -> Boolean) {
        if (Thread.currentThread().isInterrupted || cancel()) throw CancellationException("Document read cancelled")
    }

    fun removeHiddenSubtrees(root: Element, cancel: () -> Boolean) {
        // Static text retains searchable until-found content, but not ordinary hidden subtrees.
        for (element in root.select("[hidden]")) {
            check(cancel)
            val value = element.attr("hidden")
            if (!(value.equals("until-found", ignoreCase = true) && value.all { it <= '\u007f' })) element.remove()
        }
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean = size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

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
}
