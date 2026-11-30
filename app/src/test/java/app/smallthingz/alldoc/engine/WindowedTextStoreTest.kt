package app.smallthingz.alldoc.engine

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class WindowedTextStoreTest {
    private fun directory(block: (File) -> Unit) {
        val parent = File("build/tmp/windowed-text-tests").toPath()
        Files.createDirectories(parent)
        val root = Files.createTempDirectory(parent, "alldoc-window-test-").toFile()
        try { block(root) } finally { root.deleteRecursively() }
    }
    private fun store(root: File, text: String): WindowedTextStore =
        WindowedTextStore.create(ByteArrayInputStream(text.toByteArray(StandardCharsets.UTF_8)), root)

    @Test fun bomDecodingPreservesUnicodeCrLfAndFinalCharacters() = directory { root ->
        val text = "Café e\u0301 λ 中文 🙂\r\nlast"
        val variants = listOf(
            byteArrayOf() to StandardCharsets.UTF_8,
            byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) to StandardCharsets.UTF_8,
            byteArrayOf(0xff.toByte(), 0xfe.toByte()) to StandardCharsets.UTF_16LE,
            byteArrayOf(0xfe.toByte(), 0xff.toByte()) to StandardCharsets.UTF_16BE,
        )
        for ((bom, charset) in variants) {
            WindowedTextStore.create(ByteArrayInputStream(bom + text.toByteArray(charset)), root).use { document ->
                assertEquals(text.length.toLong(), document.length)
                assertEquals(charset.name(), document.charsetName)
                assertEquals(text, document.readWindow(0).text)
            }
            assertTrue(root.listFiles()!!.isEmpty())
        }
    }

    @Test fun windowsPreserveSurrogatesAndCrLfWithoutMissingSourceOffsets() = directory { root ->
        val size = WindowedTextStore.WINDOW_CHARS
        for (join in listOf("🙂", "\r\n")) {
            val text = "x".repeat(size - 1) + join + "y".repeat(size + 7)
            store(root, text).use { document ->
                val first = document.readWindow(0)
                val second = document.readWindow(size.toLong())
                assertEquals(size + 1L, first.end)
                assertEquals(size - 1L, second.start)
                assertEquals(text.substring(first.start.toInt(), first.end.toInt()), first.text)
                assertEquals(text.substring(second.start.toInt(), second.end.toInt()), second.text)
                assertFalse(Character.isHighSurrogate(first.text.last()))
                assertFalse(Character.isLowSurrogate(second.text.first()))
                assertTrue(second.start <= first.end)
                val last = document.readWindow(Long.MAX_VALUE)
                assertEquals(text.length.toLong(), last.end)
                assertEquals(text.substring(last.start.toInt()), last.text)
                assertTrue(first.text.length <= size + 2)
                assertTrue(second.text.length <= size + 2)
            }
        }
    }

    @Test fun previousWindowAnchorDoesNotSkipBoundaryCorrectedPage() = directory { root ->
        val size = WindowedTextStore.WINDOW_CHARS
        store(root, "a".repeat(size * 2 - 1) + "🙂" + "b".repeat(size)).use { document ->
            val current = document.readWindow(size * 2L)
            assertEquals(size * 2L - 1L, current.start)
            val previous = document.readWindow((current.start - 1L).coerceAtLeast(0L))
            assertEquals(size.toLong(), previous.start)
            assertTrue(previous.end >= current.start)
        }
    }

    @Test fun searchFindsBoundaryAndTailMatchesWithCorrectOrdinalsAndWrap() = directory { root ->
        val size = WindowedTextStore.WINDOW_CHARS
        val text = "x".repeat(size - 2) + "needle" + "y".repeat(size + 100) + "needle"
        val first = text.indexOf("needle").toLong()
        val last = text.lastIndexOf("needle").toLong()
        store(root, text).use { document ->
            val initial = document.search("needle", true, false, 0, true)
            assertEquals(2L, initial.totalCount)
            assertEquals(WindowedTextStore.Match(first, first + 6), initial.selected)
            assertEquals(1L, initial.selectedOrdinal)
            val window = document.readWindow(first, first + 6)
            assertEquals("needle", window.text.substring((first - window.start).toInt(), (first + 6 - window.start).toInt()))
            val next = document.search("needle", true, false, first + 6, true)
            assertEquals(WindowedTextStore.Match(last, last + 6), next.selected)
            assertEquals(2L, next.selectedOrdinal)
            assertEquals(initial.selected, document.search("needle", true, false, document.length, true).selected)
            assertEquals(next.selected, document.search("needle", true, false, 0, false).selected)
            assertEquals(initial.selected, document.search("needle", true, false, last, false).selected)
        }
    }

    @Test fun literalSearchIsNonOverlappingAndCaseAndWordsAreExplicit() = directory { root ->
        store(root, "aaaaa CAT cat scatter cat_ cat2 cat\u0301 cat.").use { document ->
            assertEquals(2L, document.search("aa", true, false, 0, true).totalCount)
            assertEquals(6L, document.search("cat", true, false, 0, true).totalCount)
            assertEquals(7L, document.search("cat", false, false, 0, true).totalCount)
            assertEquals(2L, document.search("cat", true, true, 0, true).totalCount)
            assertEquals(3L, document.search("cat", false, true, 0, true).totalCount)
            assertEquals(0L, document.search("absent", false, false, 0, true).totalCount)
        }
    }

    @Test fun supplementaryWordNeighborsDoNotCreateFalseWholeWords() = directory { root ->
        // U+10400 is a Unicode letter represented by a surrogate pair.
        store(root, "𐐀cat cat𐐀 cat 🙂cat🙂").use { document ->
            val result = document.search("cat", true, true, 0, true)
            assertEquals(2L, result.totalCount)
            assertEquals(12L, result.selected!!.start)
        }
    }

    @Test fun malformedLateInputAndCloseFailureRemovePartialSnapshots() = directory { root ->
        val malformed = "good".repeat(90_000).toByteArray() + byteArrayOf(0xc3.toByte())
        try {
            WindowedTextStore.create(ByteArrayInputStream(malformed), root)
            fail("Malformed trailing input must not become a successful full document")
        } catch (_: IOException) { }
        assertTrue(root.listFiles()!!.isEmpty())
        val failingClose = object : ByteArrayInputStream("readable".toByteArray()) {
            override fun close() { throw IOException("owned input close failed") }
        }
        try {
            WindowedTextStore.create(failingClose, root)
            fail("Close failure must retire the prepared spool")
        } catch (_: IOException) { }
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun creationCancellationClosesInputAndDeletesPartialFile() = directory { root ->
        var closed = false
        val input = object : ByteArrayInputStream("a".repeat(300_000).toByteArray()) {
            override fun close() { closed = true; super.close() }
        }
        var checks = 0
        try {
            WindowedTextStore.create(input, root, check = {
                if (++checks > 8) throw InterruptedIOException("cancelled")
            })
            fail("Creation must observe cancellation")
        } catch (_: InterruptedIOException) { }
        assertTrue(closed)
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun cancelledSearchDoesNotInvalidateSnapshotAndProgressCountsInputBytes() = directory { root ->
        val text = "🙂 sample\n".repeat(40_000)
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        val progress = ArrayList<Long>()
        WindowedTextStore.create(ByteArrayInputStream(bytes), root, onProgress = { progress.add(it) }).use { document ->
            assertEquals(0L, progress.first())
            assertEquals(bytes.size.toLong(), progress.last())
            assertTrue(progress.zipWithNext().all { (a, b) -> a <= b })
            var checks = 0
            try {
                document.search("sample", true, false, 0, true, check = {
                    if (++checks > 3) throw InterruptedIOException("cancelled")
                })
                fail("Search must observe cancellation")
            } catch (_: InterruptedIOException) { }
            assertTrue(document.readWindow(0).text.startsWith("🙂 sample"))
            assertEquals(40_000L, document.search("sample", true, false, 0, true).totalCount)
        }
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun failedCleanupCanBeRetriedWithoutReopeningReads() = directory { root ->
        val document = store(root, "owned")
        val spool = root.listFiles()!!.single()
        assertTrue(spool.delete())
        assertTrue(spool.mkdir())
        val blocker = File(spool, "owned-test-blocker").apply { writeText("owned") }
        try { document.close(); fail("Nonempty owned directory must fail deletion") } catch (_: IOException) { }
        try { document.readWindow(0); fail("Failed cleanup must still retire reads") } catch (_: IOException) { }
        assertTrue(blocker.delete())
        document.close()
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun emptyAndClosedStoresHaveTruthfulOutcomes() = directory { root ->
        val document = store(root, "")
        assertEquals(WindowedTextStore.Window(0, 0, 0, ""), document.readWindow(0))
        assertEquals(WindowedTextStore.SearchResult(0, null, 0), document.search("", true, false, 0, true))
        document.close()
        document.close()
        try { document.readWindow(0); fail("Closed store must reject reads") } catch (_: IOException) { }
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun utf32BomPrecedesUtf16DetectionAndRejectsMalformedLateScalars() = directory { root ->
        val text = "First 🙂\r\n末尾"
        for ((name, bom) in listOf("UTF-32LE" to byteArrayOf(-1, -2, 0, 0),
            "UTF-32BE" to byteArrayOf(0, 0, -2, -1))) {
            val bytes = bom + text.toByteArray(java.nio.charset.Charset.forName(name))
            WindowedTextStore.create(ByteArrayInputStream(bytes), root).use { document ->
                assertEquals(name, document.charsetName)
                assertEquals(text, document.readRange(0, document.length))
            }
            val invalid = if (name.endsWith("LE")) byteArrayOf(0, 0, 0x11, 0) else byteArrayOf(0, 0x11, 0, 0)
            try {
                WindowedTextStore.create(ByteArrayInputStream(bytes + invalid), root)
                fail("Out-of-range UTF32 scalar must not become a successful document")
            } catch (_: IOException) { }
            assertTrue(root.listFiles()!!.isEmpty())
            try {
                WindowedTextStore.create(ByteArrayInputStream(bytes + byteArrayOf(1)), root)
                fail("Partial UTF32 scalar must fail")
            } catch (_: IOException) { }
            assertTrue(root.listFiles()!!.isEmpty())
        }
    }

    @Test fun exactRangesRetainTheirAnchorAndRejectInvalidScalarBoundaries() = directory { root ->
        val text = "x".repeat(WindowedTextStore.WINDOW_CHARS - 1) + "🙂\r\n" + "tail"
        store(root, text).use { document ->
            val start = WindowedTextStore.WINDOW_CHARS - 1L
            assertEquals("🙂\r\ntail", document.readRange(start, document.length))
            assertEquals("tail", document.readRange(start + 4, document.length))
            try { document.readRange(start + 1, document.length); fail("Split high/low pair") }
            catch (_: IllegalArgumentException) { }
            try { document.readRange(0, start + 1); fail("Split high/low pair") }
            catch (_: IllegalArgumentException) { }
            try { document.readRange(-1, 0); fail("Negative range") }
            catch (_: IllegalArgumentException) { }
            val probe = document.readProbe(start, 3)
            assertEquals("🙂\r", probe.text)
            assertEquals(start, probe.start)
        }
        store(root, "a".repeat(WindowedTextStore.MAX_RANGE_CHARS + 1)).use { document ->
            try { document.readRange(0, document.length); fail("Layout window is bounded") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun fullStreamExportIncludesTailBeyondPrefixAndDoesNotOwnTheWriter() = directory { root ->
        val text = "🙂 e\u0301\r\n".repeat(90_000) + "after-the-old-prefix"
        store(root, text).use { document ->
            var count = 0
            var closed = false
            var flushed = false
            var largest = 0
            val writer = object : java.io.Writer() {
                override fun write(chars: CharArray, offset: Int, length: Int) {
                    largest = maxOf(largest, length)
                    assertTrue(text.regionMatches(count, String(chars, offset, length), 0, length))
                    count += length
                }
                override fun close() { closed = true }
                override fun flush() { flushed = true }
            }
            document.writeText(writer)
            assertEquals(text.length, count)
            assertTrue(largest <= 8192)
            assertFalse(closed)
            assertFalse(flushed)
            assertEquals(1L, document.search("after-the-old-prefix", true, false, 0, true).totalCount)
            var checks = 0
            try {
                val sink = object : java.io.Writer() {
                    override fun write(chars: CharArray, offset: Int, length: Int) = Unit
                    override fun close() = Unit
                    override fun flush() = Unit
                }
                document.writeText(sink, check = { if (++checks > 4) throw InterruptedIOException("cancelled") })
                fail("Streaming export must observe cancellation")
            } catch (_: InterruptedIOException) { }
            assertEquals("🙂", document.readRange(0, 2))
        }
    }

    @Test fun codeUnitCursorsSeekExactlyAndRejectTheirOwnClosedOrRetiredSource() = directory { root ->
        val document = store(root, "ab🙂cd")
        document.openCodeUnits(4).use { cursor ->
            assertEquals(4L, cursor.position)
            assertEquals('c'.code, cursor.read())
            assertEquals(5L, cursor.position)
            assertEquals('d'.code, cursor.read())
            assertEquals(-1, cursor.read())
        }
        val closed = document.openCodeUnits()
        closed.close()
        try { closed.read(); fail("Closed cursor") } catch (_: IOException) { }
        val retired = document.openCodeUnits(4)
        document.close()
        try { retired.read(); fail("Retired source") } catch (_: IOException) { }
        retired.close()
        assertTrue(root.listFiles()!!.isEmpty())
    }

}
