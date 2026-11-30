package app.smallthingz.alldoc.engine

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataOutput
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Worker-only, disk-backed paragraph/FSI directions and bounded explicit-state page checkpoints.
 * UAX #9 P2/P3 and X1–X8: https://www.unicode.org/reports/tr9/tr9-52.html
 * This carries explicit formatting and paragraph base direction across artificial pages. It also
 * carries W2/W7 preceding-strong context for EN-leading continuations only when the entire
 * paragraph contains no explicit formatting/isolate controls (one uninterrupted isolating run).
 * UAX #9 HL5 permits artificial context for extracted text. General cross-cut weak/neutral/bracket
 * equivalence is not claimed. Canonical text and P2/P3 base direction are untouched.
 */
internal class PlainTextBidi private constructor(
    private val paragraphs: File,
    private val isolates: File,
    private val checkpoints: File,
    private val length: Long,
    private val pageCount: Int,
) : Closeable {
    data class Prepared(val text: String, val sourceOffsets: IntArray)
    private val closed = AtomicBoolean(false)
    private fun ready(check: () -> Unit) {
        check()
        if (closed.get()) throw IOException("Text direction index is closed.")
    }

    fun directionAt(offset: Long, check: () -> Unit = {}): Boolean {
        require(offset in 0L..length)
        ready(check)
        return RandomAccessFile(paragraphs, "r").use { direction(it, offset, PARAGRAPH_BYTES, false, Records(), check) == 1 }
    }

    fun prepare(page: Int, start: Long, canonical: String, check: () -> Unit = {}): Prepared {
        require(page in 0 until pageCount && start in 0L..length &&
            canonical.length <= PlainTextIndex.MAX_GRAPHEME_CHARS && canonical.length.toLong() <= length - start)
        ready(check)
        val records = Records()
        val state = RandomAccessFile(checkpoints, "r").use { input ->
            if (input.length() != pageCount.toLong() * STATE_BYTES) throw IOException("Text direction checkpoints changed.")
            input.seek(page.toLong() * STATE_BYTES)
            State.read(input, records)
        }
        // A page cannot contain more closing controls than UTF-16 units. A larger overflow
        // count cannot drain on this page, so N+1 replays retain every explicit-state transition.
        val prefix = state.prefix(canonical.length)
        val text = StringBuilder(canonical.length + prefix.length + 34)
        val offsets = IntArray(canonical.length * 2 + prefix.length + 3)
        fun synthetic(char: Char, source: Int) {
            text.append(char); offsets[text.length] = source
        }
        fun source(char: Char, end: Int) {
            text.append(char); offsets[text.length] = end
        }
        RandomAccessFile(paragraphs, "r").use { paras ->
            RandomAccessFile(isolates, "r").use { spans ->
                fun marker(offset: Int) = if (direction(paras, start + offset, PARAGRAPH_BYTES, false, records, check) == 1)
                    '\u200f' else '\u200e'
                synthetic(marker(0), 0)
                for (char in prefix) synthetic(char, 0)
                // Keep the paragraph marker first: this extra strong must not change P2/P3.
                state.numericContext(canonical)?.let { synthetic(it, 0) }
                var at = 0
                while (at < canonical.length) {
                    if (at and 1023 == 0) ready(check)
                    val point = canonical.codePointAt(at)
                    var size = Character.charCount(point)
                    if (paragraphBreak(point)) {
                        // Android native paragraphs are LF-delimited. Normalize only the layout
                        // copy; CRLF remains one atomic canonical range, and U+2028 is not B.
                        if (point == 13 && at + 1 < canonical.length && canonical[at + 1] == '\n') size++
                        source('\n', at + size)
                        if (at + size < canonical.length) synthetic(marker(at + size), at + size)
                    } else if (point == FSI) {
                        val resolved = if (direction(spans, start + at, ISOLATE_BYTES, true, records, check) == 1) RLI else LRI
                        source(resolved.toChar(), at + 1)
                    } else {
                        repeat(size) { unit -> source(canonical[at + unit], at + unit + 1) }
                    }
                    at += size
                }
            }
        }
        ready(check)
        return Prepared(text.toString(), offsets.copyOf(text.length + 1))
    }

    override fun close() {
        closed.set(true)
        var failure: IOException? = null
        for (file in listOf(checkpoints, isolates, paragraphs)) {
            if (!file.delete() && file.exists()) {
                val next = IOException("Could not remove temporary text direction index.")
                if (failure == null) failure = next else failure.addSuppressed(next)
            }
        }
        failure?.let { throw it }
    }

    /** Only valid scopes occupy RAM; arbitrary invalid nesting is represented by Long counters. */
    private class State(private var base: Int, private var controlFree: Boolean) {
        private var precedingStrong = -1
        fun numericContext(canonical: String): Char? {
            if (!controlFree || precedingStrong < 0 || canonical.isEmpty() ||
                Character.getDirectionality(canonical.codePointAt(0)) != Character.DIRECTIONALITY_EUROPEAN_NUMBER) return null
            return when (precedingStrong) { 0 -> '\u200e'; 1 -> '\u200f'; else -> '\u061c' }
        }
        fun observe(point: Int) {
            // Raw AL must survive until W2; collapsing it to R here loses EN -> AN.
            if (controlFree) rawStrong(point).takeIf { it >= 0 }?.let { precedingStrong = it }
        }
        private val openers = IntArray(MAX_DEPTH)
        private val levels = IntArray(MAX_DEPTH)
        private var size = 0
        private var validIsolates = 0
        private var overflowIsolates = 0L
        private var overflowEmbeddings = 0L
        fun prefix(pageUnits: Int): String = buildString {
            check(overflowIsolates == 0L && overflowEmbeddings == 0L || size > 0 && levels[size - 1] >= 124) {
                "Overflow direction scopes require the Unicode depth limit."
            }
            for (at in 0 until size) append(openers[at].toChar())
            // Nonzero overflow can begin only at level 124/125. Even pushes are then invalid.
            repeat(minOf(overflowEmbeddings, pageUnits.toLong() + 1).toInt()) { append(LRE.toChar()) }
            repeat(minOf(overflowIsolates, pageUnits.toLong() + 1).toInt()) { append(LRI.toChar()) }
        }
        fun reset(direction: Int, paragraphControlFree: Boolean) {
            require(direction in 0..1)
            base = direction; size = 0; validIsolates = 0
            controlFree = paragraphControlFree; precedingStrong = -1
            overflowIsolates = 0; overflowEmbeddings = 0
        }
        /** Tracks X1–X8 scope state. Returns the pushed/popped control, or zero for an ignored scope. */
        fun accept(point: Int): Int {
            when (point) {
                LRE, RLE, LRO, RLO, LRI, RLI -> {
                    val isolate = point == LRI || point == RLI
                    val rtl = point == RLE || point == RLO || point == RLI
                    val old = if (size == 0) base else levels[size - 1]
                    val level = if (rtl) (old + 1) or 1 else (old + 2) and -2
                    if (overflowIsolates == 0L && overflowEmbeddings == 0L && level <= MAX_DEPTH) {
                        openers[size] = point; levels[size] = level; size++
                        if (isolate) validIsolates++
                        return point
                    }
                    if (isolate) overflowIsolates = Math.addExact(overflowIsolates, 1L)
                    else if (overflowIsolates == 0L) overflowEmbeddings = Math.addExact(overflowEmbeddings, 1L)
                }
                PDI -> {
                    if (overflowIsolates > 0L) overflowIsolates--
                    else if (validIsolates > 0) {
                        overflowEmbeddings = 0
                        while (openers[size - 1] != LRI && openers[size - 1] != RLI) size--
                        size--; validIsolates--
                        return PDI
                    }
                }
                PDF -> {
                    if (overflowIsolates == 0L) {
                        if (overflowEmbeddings > 0L) overflowEmbeddings--
                        else if (size > 0 && openers[size - 1] != LRI && openers[size - 1] != RLI) {
                            size--
                            return PDF
                        }
                    }
                }
                else -> error("Unresolved or non-formatting direction control")
            }
            return 0
        }
        fun write(output: RandomAccessFile, records: Records) {
            val data = records.begin()
            data.putInt(base); data.putInt(size)
            data.putLong(overflowIsolates); data.putLong(overflowEmbeddings)
            data.putInt(if (controlFree) 1 else 0); data.putInt(precedingStrong)
            for (at in 0 until MAX_DEPTH) data.putChar((if (at < size) openers[at] else 0).toChar())
            records.write(output, STATE_BYTES)
        }

        companion object {
            fun read(input: RandomAccessFile, records: Records): State {
                val data = records.read(input, STATE_BYTES)
                val base = data.int
                val size = data.int
                val overflowIsolates = data.long
                val overflowEmbeddings = data.long
                if (base !in 0..1 || size !in 0..MAX_DEPTH || overflowIsolates < 0 || overflowEmbeddings < 0)
                    throw IOException("Text direction checkpoint is invalid.")
                val controlFree = data.int
                val precedingStrong = data.int
                if (controlFree !in 0..1 || precedingStrong !in -1..2 ||
                    controlFree == 0 && precedingStrong != -1 ||
                    controlFree == 1 && (size != 0 || overflowIsolates != 0L || overflowEmbeddings != 0L))
                    throw IOException("Text direction context is invalid.")
                val result = State(base, controlFree == 1)
                result.precedingStrong = precedingStrong
                repeat(MAX_DEPTH) { at ->
                    val point = data.char.code
                    if (at < size) {
                        if (point !in listOf(LRE, RLE, LRO, RLO, LRI, RLI) || result.accept(point) != point)
                            throw IOException("Text direction scope is invalid.")
                    } else if (point != 0) throw IOException("Text direction checkpoint padding changed.")
                }
                result.overflowIsolates = overflowIsolates
                result.overflowEmbeddings = overflowEmbeddings
                return result
            }
        }
    }

    /** One operation-owned buffer; disk records retain their exact big-endian format. */
    private class Records {
        private val bytes = ByteArray(STATE_BYTES.toInt())
        private val data = ByteBuffer.wrap(bytes)
        fun begin(): ByteBuffer = data.apply { clear() }
        fun read(input: RandomAccessFile, size: Long): ByteBuffer {
            input.readFully(bytes, 0, size.toInt())
            return begin().apply { limit(size.toInt()) }
        }
        fun write(output: DataOutput, size: Long) { output.write(bytes, 0, size.toInt()) }
    }

    companion object {
        private const val LRE = 0x202a
        private const val RLE = 0x202b
        private const val PDF = 0x202c
        private const val LRO = 0x202d
        private const val RLO = 0x202e
        private const val LRI = 0x2066
        private const val RLI = 0x2067
        private const val FSI = 0x2068
        private const val PDI = 0x2069
        private const val MAX_DEPTH = 125
        private const val STATE_BYTES = 32L + MAX_DEPTH * 2L
        private const val PARAGRAPH_BYTES = 16L // source offset, first-strong direction, explicit-control flag
        private const val ISOLATE_BYTES = 24L // source offset, first-strong direction, reserved, parent record
        private fun isFormatting(point: Int) = point in LRE..RLO || point in LRI..PDI
        private fun paragraphBreak(point: Int) = Character.getDirectionality(point) == Character.DIRECTIONALITY_PARAGRAPH_SEPARATOR
        private fun rawStrong(point: Int): Int = when (Character.getDirectionality(point)) {
            Character.DIRECTIONALITY_LEFT_TO_RIGHT -> 0
            Character.DIRECTIONALITY_RIGHT_TO_LEFT -> 1
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> 2
            else -> -1
        }
        private fun strong(point: Int): Int = when (Character.getDirectionality(point)) {
            Character.DIRECTIONALITY_LEFT_TO_RIGHT -> 0
            Character.DIRECTIONALITY_RIGHT_TO_LEFT, Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> 1
            else -> -1
        }
        private fun direction(input: RandomAccessFile, offset: Long, bytes: Long, exact: Boolean,
            records: Records, check: () -> Unit): Int {
            val count = input.length() / bytes
            if (input.length() % bytes != 0L || count == 0L) throw IOException("Text direction table is incomplete.")
            var low = 0L
            var high = count - 1
            var selected = -1L
            var selectedOffset = -1L
            var value = -2
            while (low <= high) {
                check()
                val middle = low + (high - low) / 2
                input.seek(middle * bytes)
                val data = records.read(input, bytes)
                val position = data.long
                if (position <= offset) {
                    selected = middle; selectedOffset = position; value = data.int
                    low = middle + 1
                } else high = middle - 1
            }
            if (selected < 0L) throw IOException("Text direction record is missing.")
            if (selectedOffset != offset && exact) throw IOException("Text isolate record is missing.")
            if (value !in -1..1) throw IOException("Text direction record is invalid.")
            return value.coerceAtLeast(0)
        }

        fun create(store: WindowedTextStore, pages: PlainTextIndex, directory: File,
            check: () -> Unit = {}): PlainTextBidi {
            val records = Records()
            val files = ArrayList<File>(3)
            fun temporary(kind: String): File {
                check()
                return Files.createTempFile(directory.toPath(), "alldoc-text-bidi-$kind-", ".index").toFile().also(files::add)
            }
            try {
                val paragraphs = temporary("paragraphs")
                val isolates = temporary("isolates")
                val checkpoints = temporary("pages")
                // P2/P3 plus FSI: raw isolate nesting lives in parent links on disk, not in a heap stack.
                paragraphs.outputStream().use { paragraphOutput ->
                    DataOutputStream(BufferedOutputStream(paragraphOutput, 8 * 1024)).use { paras ->
                        RandomAccessFile(isolates, "rw").use { spans ->
                            var paragraphStart = 0L
                            var paragraphDirection = -1
                            var parent = -1L
                            var currentDirection = -1
                            var paragraphExplicit = false
                            // Only scalar metadata waits for the paragraph's end, never its text.
                            fun writeParagraph() {
                                records.begin().putLong(paragraphStart).putInt(paragraphDirection)
                                    .putInt(if (paragraphExplicit) 1 else 0)
                                records.write(paras, PARAGRAPH_BYTES)
                            }
                            fun newParagraph(offset: Long) {
                                writeParagraph()
                                paragraphStart = offset
                                paragraphDirection = -1
                                parent = -1
                                currentDirection = -1
                                paragraphExplicit = false
                            }
                            scalars(store, check) { offset, point, end ->
                                // Decide eligibility over the whole paragraph, including controls after a cut.
                                // Even empty embeddings and unmatched controls disable this narrow shortcut.
                                if (isFormatting(point)) paragraphExplicit = true
                                when (point) {
                                    LRI, RLI, FSI -> {
                                        val record = spans.length()
                                        spans.seek(record)
                                        currentDirection = if (point == LRI) 0 else if (point == RLI) 1 else -1
                                        records.begin().putLong(offset).putInt(currentDirection).putInt(0).putLong(parent)
                                        records.write(spans, ISOLATE_BYTES)
                                        parent = record
                                    }
                                    PDI -> if (parent >= 0) {
                                        spans.seek(parent + 16); parent = spans.readLong()
                                        currentDirection = if (parent < 0) paragraphDirection else {
                                            spans.seek(parent + 8)
                                            spans.readInt()
                                        }
                                    }
                                    else -> if (paragraphBreak(point)) newParagraph(end) else {
                                        val direction = strong(point)
                                        if (direction >= 0 && currentDirection < 0) {
                                            if (parent < 0) paragraphDirection = direction else {
                                                spans.seek(parent + 8)
                                                spans.writeInt(direction)
                                            }
                                            currentDirection = direction
                                        }
                                    }
                                }
                            }
                            // Empty input and a trailing separator both retain their final empty record.
                            writeParagraph()
                        }
                    }
                }
                RandomAccessFile(paragraphs, "r").use { paras ->
                    RandomAccessFile(isolates, "r").use { spans ->
                        RandomAccessFile(checkpoints, "rw").use { output ->
                            var paragraphRecord = 0L
                            val state = State(0, false)
                            fun nextParagraph(offset: Long) {
                                check()
                                paras.seek(paragraphRecord)
                                val data = records.read(paras, PARAGRAPH_BYTES)
                                if (data.long != offset) throw IOException("Text paragraph record is missing.")
                                val value = data.int
                                if (value !in -1..1) throw IOException("Text paragraph direction is invalid.")
                                paragraphRecord += PARAGRAPH_BYTES
                                val explicit = data.int
                                if (explicit !in 0..1) throw IOException("Text paragraph context is invalid.")
                                state.reset(value.coerceAtLeast(0), explicit == 0)
                            }
                            nextParagraph(0)
                            var page = 0
                            var next = pages.pageRange(0, check).start
                            scalars(store, check) { offset, point, end ->
                                if (offset == next) {
                                    state.write(output, records)
                                    page++
                                    next = if (page < pages.pageCount) pages.pageRange(page, check).start else -1
                                }
                                if (point == FSI) state.accept(if (direction(spans, offset, ISOLATE_BYTES, true, records, check) == 1) RLI else LRI)
                                else if (isFormatting(point)) state.accept(point)
                                else if (paragraphBreak(point)) nextParagraph(end)
                                else state.observe(point)
                            }
                            if (store.length == 0L) state.write(output, records)
                            if (output.length() != pages.pageCount.toLong() * STATE_BYTES)
                                throw IOException("Text direction checkpoints are incomplete.")
                        }
                    }
                }
                check()
                return PlainTextBidi(paragraphs, isolates, checkpoints, store.length, pages.pageCount)
            } catch (failure: Throwable) {
                for (file in files) if (!file.delete() && file.exists())
                    failure.addSuppressed(IOException("Could not remove partial text direction index."))
                throw failure
            }
        }

        private inline fun scalars(store: WindowedTextStore, noinline check: () -> Unit, accept: (Long, Int, Long) -> Unit) {
            store.openCodeUnits(check = check).use { reader ->
                while (true) {
                    val offset = reader.position
                    val first = reader.read()
                    if (first < 0) break
                    val point = if (Character.isHighSurrogate(first.toChar())) {
                        val second = reader.read()
                        if (second < 0 || !Character.isLowSurrogate(second.toChar())) throw IOException("Text direction input splits a scalar.")
                        Character.toCodePoint(first.toChar(), second.toChar())
                    } else first
                    accept(offset, point, reader.position)
                }
            }
            check()
        }
    }
}
