package app.smallthingz.alldoc.editing

import app.smallthingz.alldoc.core.DocumentReadPolicy
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

internal class MarkdownEditException(message: String, cause: Throwable? = null) : IOException(message, cause)
internal enum class MarkdownNewline { LF, CRLF }
internal data class MarkdownDecodedSource(val codec: MarkdownSourceCodec, val text: String)

/** LF is the editing representation; encoding preserves the original uniform newline policy. */
internal data class MarkdownSourceCodec(val bom: Boolean, val newline: MarkdownNewline) {
    /** No encoded allocation and no partial acceptance of oversized or malformed replacements. */
    fun encodedByteCount(text: CharSequence): Int = countCharacters(text.length) { text[it] }

    /** Counts prefix + replacement + suffix without creating the candidate editor buffer. */
    fun encodedReplacementByteCount(dest: CharSequence, dstart: Int, dend: Int,
        source: CharSequence, start: Int, end: Int): Int {
        if (dstart !in 0..dest.length || dend !in dstart..dest.length ||
            start !in 0..source.length || end !in start..source.length)
            throw MarkdownEditException("The text replacement range changed before it could be accepted.")
        val inserted = end - start
        val length = dest.length.toLong() - (dend - dstart) + inserted
        if (length > TEXT_LIMIT)
            throw MarkdownEditException("This edit would exceed the complete-source limit of 512 KiB. No text was replaced.")
        return countCharacters(length.toInt()) { index ->
            when {
                index < dstart -> dest[index]
                index - dstart < inserted -> source[start + index - dstart]
                else -> dest[dend + index - dstart - inserted]
            }
        }
    }

    private inline fun countCharacters(length: Int, charAt: (Int) -> Char): Int {
        var bytes = if (bom) 3 else 0
        var index = 0
        while (index < length) {
            val character = charAt(index++)
            bytes += when {
                character == '\r' -> throw MarkdownEditException("This replacement contains a carriage return. The editor accepts LF line breaks.")
                character == '\u0000' -> throw MarkdownEditException("NUL characters are not supported by this Markdown editor.")
                character == '\n' -> if (newline == MarkdownNewline.CRLF) 2 else 1
                character.code < 0x80 -> 1
                character.code < 0x800 -> 2
                character.isHighSurrogate() -> {
                    if (index >= length || !charAt(index).isLowSurrogate())
                        throw MarkdownEditException("This replacement contains an incomplete Unicode character.")
                    index++
                    4
                }
                character.isLowSurrogate() -> throw MarkdownEditException("This replacement contains an incomplete Unicode character.")
                else -> 3
            }
            if (bytes > TEXT_LIMIT)
                throw MarkdownEditException("This edit would exceed the complete-source limit of 512 KiB. No text was replaced.")
        }
        return bytes
    }

    fun encode(text: String): ByteArray {
        val size = encodedByteCount(text)
        val encoded = (if (newline == MarkdownNewline.CRLF) text.replace("\n", "\r\n") else text).toByteArray(Charsets.UTF_8)
        return if (bom) ByteArray(size).also {
            it[0] = 0xef.toByte(); it[1] = 0xbb.toByte(); it[2] = 0xbf.toByte()
            encoded.copyInto(it, 3)
        } else encoded
    }

    /** Decode bytes whose BOM and newline policy were recorded when the draft was admitted. */
    fun decodeRecorded(bytes: ByteArray): String {
        if (bytes.size > TEXT_LIMIT)
            throw MarkdownEditException("The recorded Markdown payload exceeds the complete-source limit of 512 KiB.")
        if (bom && !bytes.hasUtf8Bom())
            throw MarkdownEditException("The recorded Markdown payload is missing its UTF-8 BOM.")
        val decoded = decodeUtf8(bytes, if (bom) 3 else 0)
        val text = if (newline == MarkdownNewline.CRLF) decoded.replace("\r\n", "\n") else decoded
        if (!encode(text).contentEquals(bytes))
            throw MarkdownEditException("The recorded Markdown payload does not match its newline policy.")
        return text
    }

    companion object {
        const val TEXT_LIMIT = DocumentReadPolicy.TEXT_LIMIT

        private fun ByteArray.hasUtf8Bom() = size >= 3 &&
            this[0] == 0xef.toByte() && this[1] == 0xbb.toByte() && this[2] == 0xbf.toByte()

        private fun decodeUtf8(bytes: ByteArray, offset: Int): String = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset)).toString()
        } catch (failure: CharacterCodingException) {
            throw MarkdownEditException("This document is not valid UTF-8 and is read-only in this editor. No source bytes were changed.", failure)
        }

        fun decode(bytes: ByteArray): MarkdownDecodedSource {
            if (bytes.size > TEXT_LIMIT)
                throw MarkdownEditException("This document exceeds the complete-source limit of 512 KiB and is read-only in this editor.")
            fun starts(vararg prefix: Int) = bytes.size >= prefix.size && prefix.indices.all { (bytes[it].toInt() and 0xff) == prefix[it] }
            if (starts(0xff, 0xfe) || starts(0xfe, 0xff) || starts(0x00, 0x00, 0xfe, 0xff))
                throw MarkdownEditException("UTF-16 and UTF-32 documents are read-only in this editor. The original encoding will not be converted.")
            val bom = bytes.hasUtf8Bom()
            val decoded = decodeUtf8(bytes, if (bom) 3 else 0)
            if ('\u0000' in decoded)
                throw MarkdownEditException("This document contains NUL characters and may use another encoding. It is read-only in this editor.")
            var lf = false
            var crlf = false
            var index = 0
            while (index < decoded.length) {
                when (decoded[index++]) {
                    '\r' -> {
                        if (index >= decoded.length || decoded[index] != '\n')
                            throw MarkdownEditException("Documents with lone CR line endings are read-only in this editor. Their line endings will not be converted.")
                        crlf = true
                        index++
                    }
                    '\n' -> lf = true
                }
            }
            if (lf && crlf)
                throw MarkdownEditException("Documents with mixed line endings are read-only in this editor. Their line endings will not be converted.")
            val codec = MarkdownSourceCodec(bom, if (crlf) MarkdownNewline.CRLF else MarkdownNewline.LF)
            val text = if (crlf) decoded.replace("\r\n", "\n") else decoded
            check(codec.encode(text).contentEquals(bytes)) { "The Markdown codec did not preserve the source bytes" }
            return MarkdownDecodedSource(codec, text)
        }

        fun hash(bytes: ByteArray): String {
            val digits = "0123456789abcdef"
            return buildString(64) {
                for (byte in MessageDigest.getInstance("SHA-256").digest(bytes)) {
                    val value = byte.toInt() and 0xff
                    append(digits[value ushr 4]); append(digits[value and 15])
                }
            }
        }
    }
}
