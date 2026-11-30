package app.smallthingz.alldoc.engine

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.FileInputStream
import java.io.Writer
import java.io.InputStreamReader
import java.io.PushbackInputStream
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

/** Worker-only immutable UTF-16 spool. Window size bounds rendering, never source coverage. */
internal class WindowedTextStore private constructor(
    private val spool: File,
    val length: Long,
    val charsetName: String,
) : Closeable {
    data class Window(val start: Long, val end: Long, val total: Long, val text: String)
    data class Match(val start: Long, val end: Long)
    /** selectedOrdinal is one-based, or zero when there are no matches. */
    data class SearchResult(val totalCount: Long, val selected: Match?, val selectedOrdinal: Long)

    private val closed = AtomicBoolean(false)
    private fun checkOpen(check: () -> Unit) {
        check()
        if (closed.get()) throw IOException("Text reader is closed.")
    }

    /** Includes the anchor and preserves surrogate pairs/CRLF at either window boundary. */
    fun readWindow(anchor: Long, endAnchor: Long? = null, check: () -> Unit = {}): Window {
        checkOpen(check)
        val position = anchor.coerceIn(0L, length)
        var start = (position / WINDOW_CHARS) * WINDOW_CHARS
        if (start == length && length > 0L) start = ((length - 1L) / WINDOW_CHARS) * WINDOW_CHARS
        var end = start + minOf(WINDOW_CHARS.toLong(), length - start)
        endAnchor?.let { requested ->
            require(requested >= position && requested - position <= 256L) { "Selected range exceeds a search result." }
            end = maxOf(end, requested.coerceAtMost(length))
        }
        RandomAccessFile(spool, "r").use { file ->
            fun charAt(index: Long): Char {
                file.seek(Math.multiplyExact(index, 2L))
                return file.readChar()
            }
            if (start > 0L && start < length && joined(charAt(start - 1), charAt(start))) start--
            if (end > 0L && end < length && joined(charAt(end - 1), charAt(end))) end++
            val chars = CharArray((end - start).toInt())
            val bytes = ByteArray(chars.size * 2)
            file.seek(Math.multiplyExact(start, 2L))
            checkOpen(check)
            file.readFully(bytes)
            for (index in chars.indices) {
                if (index and 1023 == 0) checkOpen(check)
                chars[index] = (((bytes[index * 2].toInt() and 0xff) shl 8) or
                    (bytes[index * 2 + 1].toInt() and 0xff)).toChar()
            }
            checkOpen(check)
            return Window(start, end, length, String(chars))
        }
    }

    /** Exact UTF-16 range; no nominal-window rebasing. Callers retain scalar-aligned anchors. */
    fun readRange(start: Long, end: Long, check: () -> Unit = {}): String {
        require(start >= 0L && end >= start && end <= length && end - start <= MAX_RANGE_CHARS) {
            "Text range is outside the document or exceeds its layout window."
        }
        checkOpen(check)
        RandomAccessFile(spool, "r").use { file ->
            require(scalarBoundary(file, start) && scalarBoundary(file, end)) { "Text range splits a Unicode scalar." }
            return readUnits(file, start, end, check)
        }
    }

    /** A page-index probe starts at an established boundary and never ends inside a surrogate pair. */
    internal fun readProbe(start: Long, maximum: Int, check: () -> Unit = {}): Window {
        require(start in 0L..length && maximum in 1..MAX_RANGE_CHARS)
        checkOpen(check)
        var end = start + minOf(maximum.toLong(), length - start)
        RandomAccessFile(spool, "r").use { file ->
            require(scalarBoundary(file, start)) { "Text probe starts inside a Unicode scalar." }
            if (!scalarBoundary(file, end)) end--
            return Window(start, end, length, readUnits(file, start, end, check))
        }
    }

    private fun scalarBoundary(file: RandomAccessFile, offset: Long): Boolean {
        if (offset == 0L || offset == length) return true
        file.seek(Math.multiplyExact(offset - 1L, 2L))
        return !(Character.isHighSurrogate(file.readChar()) && Character.isLowSurrogate(file.readChar()))
    }

    private fun readUnits(file: RandomAccessFile, start: Long, end: Long, check: () -> Unit): String {
        val bytes = ByteArray(Math.toIntExact((end - start) * 2L))
        val chars = CharArray(bytes.size / 2)
        file.seek(Math.multiplyExact(start, 2L))
        checkOpen(check)
        file.readFully(bytes)
        for (index in chars.indices) {
            if (index and 1023 == 0) checkOpen(check)
            chars[index] = (((bytes[index * 2].toInt() and 255) shl 8) or
                (bytes[index * 2 + 1].toInt() and 255)).toChar()
        }
        checkOpen(check)
        return String(chars)
    }

    /** Sequential code units for worker-only indexing/search; callers close their independent reader. */
    internal fun openCodeUnits(start: Long = 0L, check: () -> Unit = {}): CodeUnitReader {
        require(start in 0L..length) { "Text cursor is outside the document." }
        checkOpen(check)
        val input = FileInputStream(spool)
        try {
            input.channel.position(Math.multiplyExact(start, 2L))
            checkOpen(check)
            return CodeUnitReader(BufferedInputStream(input), start, length, closed) { checkOpen(check) }
        } catch (failure: Throwable) {
            try { input.close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
            throw failure
        }
    }

    internal class CodeUnitReader internal constructor(
        private val input: InputStream, start: Long, private val length: Long,
        private val sourceClosed: AtomicBoolean, private val verify: () -> Unit,
    ) : Closeable {
        var position: Long = start
            private set
        private var closed = false
        fun read(): Int {
            if (closed) throw IOException("Text cursor is closed.")
            if (sourceClosed.get()) throw IOException("Text reader is closed.")
            if (position and 1023L == 0L) verify()
            val high = input.read()
            if (high < 0) {
                verify()
                if (position != length) throw IOException("Text snapshot length changed.")
                return -1
            }
            val low = input.read()
            if (low < 0 || position >= length) throw IOException("Text snapshot is incomplete or changed.")
            position++
            return (high shl 8) or low
        }
        override fun close() { if (!closed) { closed = true; input.close() } }
    }

    /** Streams the complete decoded source; does not flush or close the caller-owned writer. */
    fun writeText(writer: Writer, check: () -> Unit = {}) {
        openCodeUnits(check = check).use { input ->
            val chars = CharArray(8192)
            var count = 0
            while (true) {
                val value = input.read()
                if (value < 0) break
                chars[count++] = value.toChar()
                if (count == chars.size) {
                    checkOpen(check); writer.write(chars, 0, count); count = 0
                }
            }
            if (count > 0) { checkOpen(check); writer.write(chars, 0, count) }
        }
        checkOpen(check)
    }

    /**
     * Full-spool non-overlapping literal search; retains only count and selected match.
     * Forward chooses start >= anchor; backward chooses start < anchor. Both wrap.
     * Whole-word boundaries use Unicode letters, numbers, combining marks and underscore.
     * No regex/window-local search is substituted for this whole-file contract.
     */
    fun search(query: String, matchCase: Boolean, wholeWord: Boolean, anchor: Long,
               forward: Boolean, check: () -> Unit = {}): SearchResult {
        require(query.length <= 256) { "Search is limited to 256 characters." }
        checkOpen(check)
        if (query.isEmpty()) return SearchResult(0, null, 0)
        val pattern = CharArray(query.length) { fold(query[it], matchCase) }
        val prefix = IntArray(pattern.size)
        for (index in 1 until pattern.size) {
            var size = prefix[index - 1]
            while (size > 0 && pattern[index] != pattern[size]) size = prefix[size - 1]
            if (pattern[index] == pattern[size]) size++
            prefix[index] = size
        }
        val ring = CharArray(query.length + 2)
        val firstWord = word(query.codePointAt(0))
        val lastWord = word(query.codePointBefore(query.length))
        val wanted = anchor.coerceIn(0L, length)
        var count = 0L
        var selected: Match? = null
        var selectedOrdinal = 0L
        var first: Match? = null
        var last: Match? = null
        var matched = 0
        var position = 0L
        BufferedInputStream(spool.inputStream()).use { input ->
            fun next(): Int {
                val high = input.read()
                if (high < 0) return -1
                val low = input.read()
                if (low < 0) throw IOException("Text snapshot is incomplete.")
                return (high shl 8) or low
            }
            var current = next()
            var following = next()
            while (current >= 0) {
                if (position and 1023L == 0L) checkOpen(check)
                val original = current.toChar()
                ring[(position % ring.size).toInt()] = original
                val value = fold(original, matchCase)
                while (matched > 0 && value != pattern[matched]) matched = prefix[matched - 1]
                if (value == pattern[matched]) matched++
                val nextAfterFollowing: Int
                if (matched == pattern.size) {
                    val start = position + 1L - pattern.size
                    fun beforeWord(): Boolean {
                        if (start == 0L) return false
                        val before = ring[((start - 1) % ring.size).toInt()]
                        val codePoint = if (Character.isLowSurrogate(before) && start >= 2L) {
                            val high = ring[((start - 2) % ring.size).toInt()]
                            if (Character.isHighSurrogate(high)) Character.toCodePoint(high, before) else before.code
                        } else before.code
                        return word(codePoint)
                    }
                    // One extra lookahead is needed only to classify a supplementary code point.
                    nextAfterFollowing = next()
                    val afterCodePoint = if (following >= 0 && Character.isHighSurrogate(following.toChar()) &&
                        nextAfterFollowing >= 0 && Character.isLowSurrogate(nextAfterFollowing.toChar()))
                        Character.toCodePoint(following.toChar(), nextAfterFollowing.toChar()) else following
                    val accepted = !wholeWord || (beforeWord() != firstWord && lastWord != word(afterCodePoint))
                    if (accepted) {
                        count = Math.addExact(count, 1L)
                        val range = Match(start, position + 1L)
                        if (first == null) first = range
                        last = range
                        if ((forward && selected == null && start >= wanted) || (!forward && start < wanted)) {
                            selected = range; selectedOrdinal = count
                        }
                        matched = 0
                    } else matched = prefix[matched - 1]
                } else nextAfterFollowing = next()
                current = following
                following = nextAfterFollowing
                position++
            }
        }
        checkOpen(check)
        if (position != length) throw IOException("Text snapshot length changed.")
        if (selected == null && count > 0L) {
            selected = if (forward) first else last
            selectedOrdinal = if (forward) 1L else count
        }
        return SearchResult(count, selected, selectedOrdinal)
    }

    /** Run off main; callers must retire in-flight readers before relinquishing ownership. */
    override fun close() {
        closed.set(true)
        // A transient deletion failure must remain retryable after reads are retired.
        if (!spool.delete() && spool.exists()) throw IOException("Could not remove temporary text snapshot.")
    }

    companion object {
        const val WINDOW_CHARS = 16 * 1024
        const val MAX_RANGE_CHARS = 32 * 1024
        private fun joined(left: Char, right: Char): Boolean =
            Character.isHighSurrogate(left) && Character.isLowSurrogate(right) || left == '\r' && right == '\n'
        private fun fold(value: Char, matchCase: Boolean): Char = if (matchCase) value
            else Character.toLowerCase(Character.toUpperCase(value))
        private fun word(codePoint: Int): Boolean = codePoint >= 0 && (codePoint == '_'.code ||
            Character.isLetterOrDigit(codePoint) || when (Character.getType(codePoint)) {
                Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(),
                Character.ENCLOSING_MARK.toInt() -> true
                else -> false
            })

        /** Consumes/closes input. Strict decoding; partial spool is deleted on failure/cancellation. */
        fun create(input: InputStream, directory: File, check: () -> Unit = {},
                   onProgress: (bytesRead: Long) -> Unit = {}): WindowedTextStore {
            var temporary: File? = null
            try {
                val result = input.use { supplied ->
                    check()
                    require(directory.isDirectory) { "Text snapshot directory is unavailable." }
                    val file = Files.createTempFile(directory.toPath(), "alldoc-full-text-", ".utf16").toFile()
                    temporary = file
                    var bytesRead = 0L
                    var lastProgress = 0L
                    onProgress(0L)
                    val counted = object : FilterInputStream(supplied) {
                        private fun advanced(size: Int) {
                            if (size > 0) {
                                bytesRead = Math.addExact(bytesRead, size.toLong())
                                if (bytesRead - lastProgress >= 65536L) {
                                    check(); onProgress(bytesRead); lastProgress = bytesRead
                                }
                            }
                        }
                        override fun read(): Int = supplied.read().also { if (it >= 0) advanced(1) }
                        override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                            supplied.read(bytes, offset, length).also(::advanced)
                    }
                    val buffered = PushbackInputStream(BufferedInputStream(counted), 4)
                    val header = ByteArray(4)
                    var read = 0
                    while (read < header.size) {
                        check()
                        val value = buffered.read()
                        if (value < 0) break
                        header[read++] = value.toByte()
                    }
                    val charset: Charset
                    val bom: Int
                    when {
                        read >= 4 && header[0] == 0xff.toByte() && header[1] == 0xfe.toByte() && header[2] == 0.toByte() && header[3] == 0.toByte() -> {
                            charset = Charset.forName("UTF-32LE"); bom = 4
                        }
                        read >= 4 && header[0] == 0.toByte() && header[1] == 0.toByte() && header[2] == 0xfe.toByte() && header[3] == 0xff.toByte() -> {
                            charset = Charset.forName("UTF-32BE"); bom = 4
                        }
                        read >= 3 && header[0] == 0xef.toByte() && header[1] == 0xbb.toByte() && header[2] == 0xbf.toByte() -> {
                            charset = StandardCharsets.UTF_8; bom = 3
                        }
                        read >= 2 && header[0] == 0xff.toByte() && header[1] == 0xfe.toByte() -> {
                            charset = StandardCharsets.UTF_16LE; bom = 2
                        }
                        read >= 2 && header[0] == 0xfe.toByte() && header[1] == 0xff.toByte() -> {
                            charset = StandardCharsets.UTF_16BE; bom = 2
                        }
                        else -> { charset = StandardCharsets.UTF_8; bom = 0 }
                    }
                    if (read > bom) buffered.unread(header, bom, read - bom)
                    val decoder = charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                    var count = 0L
                    InputStreamReader(buffered, decoder).use { reader ->
                        BufferedOutputStream(file.outputStream()).use { output ->
                            val chars = CharArray(8192)
                            val bytes = ByteArray(chars.size * 2)
                            while (true) {
                                check()
                                val size = reader.read(chars)
                                if (size < 0) break
                                for (index in 0 until size) {
                                    val c = chars[index]
                                    if ((c.code < 32 && c !in "\n\r\t\u000c") || c.code in 0x7f..0x9f)
                                        throw IOException("Binary or unsupported text encoding.")
                                    bytes[index * 2] = (c.code ushr 8).toByte()
                                    bytes[index * 2 + 1] = c.code.toByte()
                                }
                                output.write(bytes, 0, size * 2)
                                count = Math.addExact(count, size.toLong())
                            }
                        }
                    }
                    check()
                    if (file.length() != Math.multiplyExact(count, 2L)) throw IOException("Text snapshot is incomplete.")
                    onProgress(bytesRead)
                    WindowedTextStore(file, count, charset.name())
                }
                temporary = null
                return result
            } catch (failure: Throwable) {
                temporary?.let { file ->
                    if (!file.delete() && file.exists()) failure.addSuppressed(IOException("Could not remove partial text snapshot."))
                }
                throw failure
            }
        }
    }
}
