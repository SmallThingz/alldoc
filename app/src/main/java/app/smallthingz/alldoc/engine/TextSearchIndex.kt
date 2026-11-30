package app.smallthingz.alldoc.engine

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

/** Worker-only literal search. Sparse checkpoints retain ordinals without retaining every match. */
internal class TextSearchIndex private constructor(
    private val store: WindowedTextStore,
    private val checkpoints: File,
    private val pattern: Pattern,
    val totalCount: Long,
    private val checkpointCount: Long,
) : Closeable {
    private val closed = AtomicBoolean(false)

    private fun checkOpen(check: () -> Unit) {
        check()
        if (closed.get()) throw IOException("Text search is closed.")
    }

    /** Cache equivalence uses exactly the matching engine's per-unit fold, without expansions. */
    fun matchesQuery(query: String): Boolean {
        checkOpen { }
        if (query.length != pattern.size) return false
        for (index in query.indices) if (fold(query[index]) != pattern.units[index]) return false
        return true
    }

    /** Zero-based ordinal. Navigation visits at most 256 matches and 64 Ki UTF-16 units plus the query. */
    fun matchAt(ordinal: Long, check: () -> Unit = {}): WindowedTextStore.Match {
        checkOpen(check)
        require(ordinal >= 0L && ordinal < totalCount) { "Invalid text match ordinal." }
        val expectedBytes = Math.multiplyExact(checkpointCount, CHECKPOINT_BYTES)
        val checkpoint = RandomAccessFile(checkpoints, "r").use { file ->
            if (file.length() != expectedBytes || checkpointCount == 0L)
                throw IOException("Text search index is incomplete.")
            var low = 0L
            var high = checkpointCount - 1L
            var selected: Checkpoint? = null
            while (low <= high) {
                checkOpen(check)
                val middle = low + (high - low) / 2L
                file.seek(Math.multiplyExact(middle, CHECKPOINT_BYTES))
                val candidate = Checkpoint(file.readLong(), file.readLong())
                if (candidate.ordinal < 0L || candidate.ordinal >= totalCount ||
                    candidate.start < 0L || candidate.start > store.length - pattern.size)
                    throw IOException("Text search checkpoint is invalid.")
                if (candidate.ordinal <= ordinal) {
                    selected = candidate
                    low = middle + 1L
                } else high = middle - 1L
            }
            selected ?: throw IOException("Text search checkpoint is missing.")
        }
        val start = checkpoint.start
        val target = ordinal - checkpoint.ordinal
        if (target >= CHECKPOINT_MATCHES) throw IOException("Text search checkpoint span is invalid.")
        val ownedCheck = { checkOpen(check) }
        store.openCodeUnits(start, ownedCheck).use { reader ->
            var matched = 0
            var found = 0L
            while (true) {
                if (reader.position - start >= CHECKPOINT_DISTANCE + pattern.size)
                    throw IOException("Text search checkpoint distance is invalid.")
                val unit = reader.read()
                if (unit < 0) break
                matched = pattern.advance(matched, unit.toChar())
                if (matched == pattern.size) {
                    val result = WindowedTextStore.Match(reader.position - pattern.size, reader.position)
                    if (found == 0L && result.start != start)
                        throw IOException("Text search checkpoint no longer names its match.")
                    if (found == target) {
                        checkOpen(check)
                        return result
                    }
                    found++
                    matched = 0 // Non-overlapping matches, including after a checkpoint boundary.
                }
            }
        }
        throw IOException("Text search index no longer matches its snapshot.")
    }

    /** Retire users before closing. A failed owned-file deletion remains retryable. */
    override fun close() {
        closed.set(true)
        if (!checkpoints.delete() && checkpoints.exists())
            throw IOException("Could not remove temporary text search index.")
    }

    private data class Checkpoint(val ordinal: Long, val start: Long)

    private class Pattern(query: String) {
        val units = CharArray(query.length) { fold(query[it]) }
        val size: Int get() = units.size
        private val prefix = IntArray(units.size).also { values ->
            for (index in 1 until units.size) {
                var length = values[index - 1]
                while (length > 0 && units[index] != units[length]) length = values[length - 1]
                if (units[index] == units[length]) length++
                values[index] = length
            }
        }

        fun advance(previous: Int, original: Char): Int {
            val value = fold(original)
            var matched = previous
            while (matched > 0 && value != units[matched]) matched = prefix[matched - 1]
            if (value == units[matched]) matched++
            return matched
        }
    }

    companion object {
        private const val CHECKPOINT_MATCHES = 256L
        private const val CHECKPOINT_DISTANCE = 64L * 1024L
        private const val CHECKPOINT_BYTES = 2L * java.lang.Long.BYTES
        private fun fold(value: Char): Char = Character.toLowerCase(Character.toUpperCase(value))

        /**
         * Scans the immutable store once. Checkpoints occur every 256 matches or after a 64 Ki-unit gap,
         * whichever comes first. Case-insensitive UTF-16 literal matches are non-overlapping;
         * no regex, whole-word or Unicode case-expansion behavior is claimed.
         * Owns only its checkpoint file, never the store. Failure removes partial output.
         */
        fun create(store: WindowedTextStore, query: String, directory: File,
            check: () -> Unit = {}): TextSearchIndex {
            require(query.length <= 256) { "Search is limited to 256 characters." }
            check()
            require(directory.isDirectory) { "Text search directory is unavailable." }
            val pattern = Pattern(query)
            var temporary: File? = null
            try {
                val file = Files.createTempFile(directory.toPath(), "alldoc-text-search-", ".index").toFile()
                temporary = file
                var count = 0L
                var checkpointCount = 0L
                var previousOrdinal = 0L
                var previousStart = 0L
                DataOutputStream(BufferedOutputStream(file.outputStream())).use { output ->
                    store.openCodeUnits(0L, check).use { reader ->
                        if (pattern.size > 0) {
                            var matched = 0
                            while (true) {
                                val unit = reader.read()
                                if (unit < 0) break
                                matched = pattern.advance(matched, unit.toChar())
                                if (matched == pattern.size) {
                                    val start = reader.position - pattern.size
                                    if (count == 0L || count - previousOrdinal >= CHECKPOINT_MATCHES ||
                                        start - previousStart >= CHECKPOINT_DISTANCE) {
                                        output.writeLong(count)
                                        output.writeLong(start)
                                        checkpointCount = Math.addExact(checkpointCount, 1L)
                                        previousOrdinal = count
                                        previousStart = start
                                    }
                                    count = Math.addExact(count, 1L)
                                    matched = 0
                                }
                            }
                            if (reader.position != store.length)
                                throw IOException("Text snapshot length changed while searching.")
                        }
                    }
                }
                check()
                val expectedBytes = Math.multiplyExact(checkpointCount, CHECKPOINT_BYTES)
                if (file.length() != expectedBytes) throw IOException("Text search index is incomplete.")
                return TextSearchIndex(store, file, pattern, count, checkpointCount).also { temporary = null }
            } catch (failure: Throwable) {
                temporary?.let { file ->
                    if (!file.delete() && file.exists())
                        failure.addSuppressed(IOException("Could not remove partial text search index."))
                }
                throw failure
            }
        }
    }
}
