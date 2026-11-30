package app.smallthingz.alldoc.engine

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

/** Worker-only page boundaries. Source coverage lives on disk, not in a resident list or paragraph. */
internal class PlainTextIndex private constructor(
    private val offsets: File,
    val pageCount: Int,
    val length: Long,
) : Closeable {
    data class Range(val start: Long, val end: Long)
    private val closed = AtomicBoolean(false)

    private fun ready(check: () -> Unit) {
        check()
        if (closed.get()) throw IOException("Text page index is closed.")
    }

    fun pageRange(index: Int, check: () -> Unit = {}): Range {
        require(index in 0 until pageCount) { "Invalid text page." }
        ready(check)
        RandomAccessFile(offsets, "r").use { input ->
            verifyLength(input)
            input.seek(index.toLong() * Long.SIZE_BYTES)
            val start = input.readLong()
            val end = input.readLong()
            if (start < 0L || end < start || end > length || start == end && length != 0L)
                throw IOException("Text page index is invalid.")
            ready(check)
            return Range(start, end)
        }
    }

    /** A boundary belongs to the following page; EOF belongs to the final (possibly empty) page. */
    fun pageAt(offset: Long, check: () -> Unit = {}): Int {
        require(offset in 0L..length) { "Text offset is outside the document." }
        ready(check)
        if (offset == length) return pageCount - 1
        RandomAccessFile(offsets, "r").use { input ->
            verifyLength(input)
            var low = 0
            var high = pageCount
            while (low + 1 < high) {
                ready(check)
                val middle = low + (high - low) / 2
                input.seek(middle.toLong() * Long.SIZE_BYTES)
                val start = input.readLong()
                if (start !in 0L..length) throw IOException("Text page index is invalid.")
                if (start <= offset) low = middle else high = middle
            }
            ready(check)
            return low
        }
    }

    private fun verifyLength(input: RandomAccessFile) {
        if (input.length() != (pageCount.toLong() + 1L) * Long.SIZE_BYTES)
            throw IOException("Text page index length changed.")
    }

    override fun close() {
        closed.set(true)
        if (!offsets.delete() && offsets.exists()) throw IOException("Could not remove temporary text page index.")
    }

    companion object {
        const val PAGE_CHARS = 2048
        const val PAGE_BREAKS = 32
        const val MAX_GRAPHEME_CHARS = 8192
        // The following scalar proves a boundary; an artificial probe end must not become a page break.
        private const val PROBE_CHARS = MAX_GRAPHEME_CHARS + 2
        private const val NATURAL_BREAK_LOOKBACK = 256

        private fun floorBoundary(boundaries: IntArray, offset: Int): Int {
            val index = boundaries.binarySearch(offset)
            return if (index >= 0) boundaries[index] else boundaries[(-index - 2).coerceAtLeast(0)]
        }

        /** Keep a nearby source line whole, otherwise a word; long tokens retain bounded paging. */
        private fun naturalBoundary(text: String, boundaries: IntArray, target: Int): Int {
            val earliest = maxOf(1, target - NATURAL_BREAK_LOOKBACK)
            var whitespace = 0
            for (end in target downTo earliest) {
                val previous = text[end - 1]
                if (!Character.isWhitespace(previous) || floorBoundary(boundaries, end) != end) continue
                if (previous == '\r' || previous == '\n' || previous == '\u2028' || previous == '\u2029') return end
                if (whitespace == 0) whitespace = end
            }
            return whitespace.takeIf { it > 0 } ?: target
        }

        fun create(store: WindowedTextStore, directory: File, check: () -> Unit = {}): PlainTextIndex {
            require(directory.isDirectory) { "Text index directory is unavailable." }
            check()
            val file = Files.createTempFile(directory.toPath(), "alldoc-text-pages-", ".index").toFile()
            try {
                var pages = 0
                DataOutputStream(BufferedOutputStream(file.outputStream())).use { output ->
                    output.writeLong(0L)
                    var start = 0L
                    if (store.length == 0L) {
                        // Empty text remains one readable, empty page, not a failed load.
                        store.readRange(0, 0, check)
                        output.writeLong(0L)
                        pages = 1
                    }
                    while (start < store.length) {
                        check()
                        val probe = store.readProbe(start, PROBE_CHARS, check)
                        val text = probe.text
                        var target = minOf(PAGE_CHARS, text.length)
                        var breaks = 0
                        var at = 0
                        while (at < target) {
                            val char = text[at++]
                            if (char == '\r') {
                                if (at < text.length && text[at] == '\n') at++
                                breaks++
                            } else if (char == '\n' || char == '\u2028' || char == '\u2029') breaks++
                            if (breaks == PAGE_BREAKS) { target = at; break }
                        }
                        // Only floor queries <= target and the first complete cluster are needed.
                        val boundaries = TextGraphemes.pageBoundaries(text, target)
                        var count = floorBoundary(boundaries, target)
                        if (count == 0) {
                            // One unusually long grapheme may exceed the ordinary page target,
                            // but it must have a proven end within the explicit layout bound.
                            count = boundaries.getOrNull(1) ?: 0
                            if (count == 0 || count > MAX_GRAPHEME_CHARS ||
                                count == text.length && probe.end < store.length)
                                throw IOException("A text grapheme exceeds the 8,192-character layout limit.")
                        }
                        if (count <= PAGE_CHARS && start + count < store.length) {
                            count = naturalBoundary(text, boundaries, count)
                        }
                        check()
                        if (pages == Int.MAX_VALUE) throw IOException("This document has too many text pages.")
                        start = Math.addExact(start, count.toLong())
                        output.writeLong(start)
                        pages++
                    }
                    check()
                }
                check()
                if (file.length() != (pages.toLong() + 1L) * Long.SIZE_BYTES)
                    throw IOException("Text page index is incomplete.")
                return PlainTextIndex(file, pages, store.length)
            } catch (failure: Throwable) {
                if (!file.delete() && file.exists())
                    failure.addSuppressed(IOException("Could not remove partial text page index."))
                throw failure
            }
        }
    }
}
