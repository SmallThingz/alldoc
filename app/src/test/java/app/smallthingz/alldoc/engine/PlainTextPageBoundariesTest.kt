package app.smallthingz.alldoc.engine

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.regex.Pattern
import org.junit.Assert.*
import org.junit.Test

class PlainTextPageBoundariesTest {
    private val reference = Pattern.compile("\\X")

    private fun fullBoundaries(text: String): IntArray {
        val result = ArrayList<Int>().apply { add(0) }
        val matcher = reference.matcher(text)
        while (matcher.find()) result.add(matcher.end())
        return result.toIntArray()
    }

    private fun assertPrefix(text: String, target: Int) {
        val full = fullBoundaries(text)
        val end = full.indexOfFirst { it >= target }
        assertTrue(end >= 0)
        val actual = TextGraphemes.pageBoundaries(text, target)
        assertArrayEquals(full.copyOf(end + 1), actual)
        assertTrue(actual.size <= target + 1)
        for (offset in maxOf(0, target - 256)..target) {
            val found = actual.binarySearch(offset)
            val floor = if (found >= 0) actual[found] else actual[(-found - 2).coerceAtLeast(0)]
            assertEquals("Every natural-break floor query retains the full-context answer", full.last { it <= offset }, floor)
        }
        // The full API used by selection still enumerates the entire text.
        assertArrayEquals(full, TextGraphemes(text).boundaries)
    }

    @Test fun everyCutKeepsCompleteContextForCrLfSurrogatesCombiningAndUnicodeSequences() {
        for (text in listOf("", "abc", "a\r\nb\r\n", "a\u0301b", "🙂x", "👩‍👩‍👧‍👦z",
            "🇨🇦🇺🇸x", "\u0600ab", "\u1100\u1161\u11a8x", "\u0915\u094d\u0937x", "a\u200db")) {
            for (target in 0..text.length) assertPrefix(text, target)
        }
    }

    @Test fun mixedProbeStopsAfterNeededBoundaryWithoutTruncatingItsMatcherInput() {
        for (cluster in listOf("\r\n", "🙂", "e\u0301", "👩‍💻", "🇨🇦")) {
            val text = "a".repeat(2047) + cluster + "z".repeat(4000) + "中文"
            for (target in listOf(1, 2047, 2048, 2049, text.length)) assertPrefix(text, target)
            assertTrue(TextGraphemes.pageBoundaries(text, 2048).size < fullBoundaries(text).size)
        }
        // Non-ASCII only in future lookahead must not change current-page boundaries.
        assertPrefix("a".repeat(6000) + "e\u0301", 2048)
    }

    private fun directory(work: (File) -> Unit) {
        val parent = File("build/tmp/plain-text-page-boundary-tests").toPath()
        Files.createDirectories(parent)
        val root = Files.createTempDirectory(parent, "alldoc-boundaries-").toFile()
        try { work(root) } finally { root.deleteRecursively() }
    }

    private fun index(root: File, text: String, firstEnd: Long) {
        WindowedTextStore.create(ByteArrayInputStream(text.toByteArray()), root).use { store ->
            PlainTextIndex.create(store, root).use { pages ->
                assertEquals(firstEnd, pages.pageRange(0).end)
                val graphemes = fullBoundaries(text).toSet()
                var next = 0L
                val copied = StringBuilder()
                for (page in 0 until pages.pageCount) {
                    val range = pages.pageRange(page)
                    assertEquals(next, range.start)
                    assertTrue(range.end > range.start)
                    assertTrue(range.start.toInt() in graphemes)
                    assertTrue(range.end.toInt() in graphemes)
                    val slice = store.readRange(range.start, range.end)
                    assertEquals(text.substring(range.start.toInt(), range.end.toInt()), slice)
                    copied.append(slice)
                    assertEquals(page, pages.pageAt(range.start))
                    assertEquals(page, pages.pageAt(range.end - 1))
                    next = range.end
                }
                assertEquals(text.length.toLong(), next)
                assertEquals(text, copied.toString())
            }
        }
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun actualPagesRetainNaturalLineWordAndAtomicCutsWithExactSourceCopy() = directory { root ->
        for (cluster in listOf("\r\n", "🙂", "e\u0301", "👩‍💻", "🇨🇦"))
            index(root, "a".repeat(2047) + cluster + "z".repeat(2300), 2047L)
        index(root, "x".repeat(2000) + "\n" + "r".repeat(46) + "\u0301" + "tail".repeat(600), 2001L)
        index(root, "measured ".repeat(700) + "中文 tail", 2043L)
        val line = "中文 e\u0301 🙂\r\n"
        index(root, line.repeat(65), (line.length * 32).toLong())
    }

    @Test fun firstClusterBeyondTargetKeepsItsTrueEndAndExistingLayoutLimit() = directory { root ->
        for (length in listOf(4096, PlainTextIndex.MAX_GRAPHEME_CHARS)) {
            val text = "a" + "\u0301".repeat(length - 1) + "🙂tail"
            assertPrefix(text, 2048)
            index(root, text, length.toLong())
        }
        val text = "a" + "\u0301".repeat(PlainTextIndex.MAX_GRAPHEME_CHARS) + "tail"
        WindowedTextStore.create(ByteArrayInputStream(text.toByteArray()), root).use { store ->
            try { PlainTextIndex.create(store, root); fail("Oversized grapheme must remain an explicit failure") }
            catch (failure: IOException) { assertTrue(failure.message.orEmpty().contains("grapheme")) }
            assertEquals("Only the source spool remains after rejected indexing", 1, root.listFiles()!!.size)
            assertEquals("a", store.readRange(0, 1))
        }
        assertTrue(root.listFiles()!!.isEmpty())
    }
}
