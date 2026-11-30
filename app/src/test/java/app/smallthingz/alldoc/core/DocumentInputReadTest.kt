package app.smallthingz.alldoc.core

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

/** Input admission remains private; exercise its byte/limit/cancellation contract without JNI. */
class DocumentInputReadTest {
    private val reader = DocumentParser::class.java.getDeclaredMethod("read", File::class.java,
        Int::class.javaPrimitiveType!!, Function0::class.java, Boolean::class.javaPrimitiveType!!).apply { isAccessible = true }

    private fun read(file: File, limit: Int, excerpt: Boolean = false, cancel: () -> Boolean = { false }): ByteArray =
        try { reader.invoke(DocumentParser, file, limit, cancel, excerpt) as ByteArray }
        catch (failure: InvocationTargetException) { throw failure.targetException }

    private fun payload(size: Int) = ByteArray(size) { (it * 37 % 251).toByte() }
    private fun withFile(bytes: ByteArray, action: (File) -> Unit) {
        val file = File.createTempFile("alldoc-input-read-", ".bin")
        try { file.writeBytes(bytes); action(file) } finally { file.delete() }
    }
    private inline fun <reified T : Throwable> failure(message: String? = null, action: () -> Unit) {
        try { action(); fail("Expected ${T::class.java.simpleName}") }
        catch (caught: Throwable) {
            if (caught !is T) throw caught
            if (message != null) assertEquals(message, caught.message)
        }
    }

    @Test fun exactLengthAndEofReturnTheSameBytesAcrossChunkBoundaries() {
        for (size in listOf(0, 1, 16_383, 16_384, 16_385, 65_537)) {
            val expected = payload(size)
            withFile(expected) { file ->
                assertArrayEquals(expected, read(file, 131_072))
                assertArrayEquals(expected, read(file, size, excerpt = true))
            }
        }
    }

    @Test fun shrinkingFileKeepsTheShortFinalReadWithoutZeroPadding() {
        val expected = payload(65_536)
        withFile(expected) { file ->
            var polls = 0
            val actual = read(file, 131_072) {
                if (++polls == 2) RandomAccessFile(file, "rw").use { it.setLength(20_013) }
                false
            }
            assertArrayEquals(expected.copyOf(20_013), actual)
        }
    }

    @Test fun boundedGrowthAfterTheLengthHintIsReadCompletely() {
        val expected = payload(57_123)
        withFile(expected.copyOf(32_768)) { file ->
            var polls = 0
            val actual = read(file, 65_536) {
                if (++polls == 2) file.appendBytes(expected.copyOfRange(32_768, expected.size))
                false
            }
            assertArrayEquals(expected, actual)
        }
    }

    @Test fun anInitiallyEmptyFileCanGrowWithinTheSameBound() {
        val expected = payload(31_000)
        withFile(byteArrayOf()) { file ->
            var polls = 0
            val actual = read(file, 65_536) {
                if (++polls == 1) file.writeBytes(expected)
                false
            }
            assertArrayEquals(expected, actual)
        }
    }

    @Test fun knownOversizeInputIsRejectedBeforeOpeningOrAllocatingItsContents() {
        withFile(byteArrayOf()) { file ->
            RandomAccessFile(file, "rw").use { it.setLength(DocumentParser.INPUT_LIMIT.toLong() + 1) }
            var polls = 0
            failure<IOException>("Document exceeds the 16 MiB input limit.") {
                read(file, DocumentParser.INPUT_LIMIT) { polls++; false }
            }
            assertEquals("The declared oversize check precedes input reads", 0, polls)
        }
    }

    @Test fun growthBeyondTheStrictLimitKeepsTheExistingFailure() {
        val contents = payload(49_153)
        withFile(contents.copyOf(32_768)) { file ->
            var polls = 0
            failure<IOException>("Document exceeds its input limit.") {
                read(file, 49_152) {
                    if (++polls == 2) file.appendBytes(contents.copyOfRange(32_768, contents.size))
                    false
                }
            }
        }
    }

    @Test fun excerptReadsKeepTheTextLookaheadAndReturnOnlyTheBoundedPrefix() {
        val limit = DocumentParser.TEXT_LIMIT + 4
        val expected = payload(limit + 19)
        withFile(expected) { file ->
            assertArrayEquals(expected.copyOf(limit), read(file, limit, excerpt = true))
        }
    }

    @Test fun cancellationIsPolledBetweenInputChunks() {
        withFile(payload(65_536)) { file ->
            var polls = 0
            failure<CancellationException>("Document read cancelled") {
                read(file, 65_536) { ++polls == 2 }
            }
            assertEquals(2, polls)
        }
    }

    @Test fun theFinalCancellationCheckIsPreservedAtAnExactLimit() {
        withFile(payload(16_384)) { file ->
            var polls = 0
            failure<CancellationException>("Document read cancelled") {
                read(file, 16_384) { ++polls == 2 }
            }
            assertEquals(2, polls)
        }
    }

    @Test fun strictFinalProbeRejectsGrowthAfterTheLastFullChunk() {
        withFile(payload(16_384)) { file ->
            var polls = 0
            failure<IOException>("Document exceeds its input limit.") {
                read(file, 16_384) {
                    if (++polls == 2) file.appendBytes(byteArrayOf(42))
                    false
                }
            }
        }
    }

    @Test fun threadInterruptionStillAbortsBeforeReading() {
        withFile(payload(32)) { file ->
            val previous = Thread.currentThread().isInterrupted
            Thread.currentThread().interrupt()
            try { failure<CancellationException>("Document read cancelled") { read(file, 32) } }
            finally { if (!previous) Thread.interrupted() }
        }
    }
}
