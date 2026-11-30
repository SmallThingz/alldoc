package app.smallthingz.alldoc.engine

import java.util.regex.Pattern
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class TextGraphemesTest {
    private val reference = Pattern.compile("\\X")

    private fun assertReference(text: String) {
        val expected = ArrayList<Int>().apply { add(0) }
        val matcher = reference.matcher(text)
        while (matcher.find()) expected.add(matcher.end())
        val actual = TextGraphemes(text)
        assertArrayEquals("UTF-16 boundaries for ${text.toCharArray().map { it.code }}",
            expected.toIntArray(), actual.boundaries)
        for (offset in 0..text.length) {
            assertEquals("floor($offset)", expected.last { it <= offset }, actual.floor(offset))
            assertEquals("ceiling($offset)", expected.first { it >= offset }, actual.ceiling(offset))
        }
    }

    @Test fun everyAsciiPairKeepsReferenceBoundariesIncludingAllControls() {
        assertReference("")
        for (first in 0..127) {
            assertReference(first.toChar().toString())
            for (second in 0..127) assertReference(charArrayOf(first.toChar(), second.toChar()).concatToString())
        }
        val all = (0..127).map(Int::toChar).joinToString("")
        assertReference(all)
        assertReference(all.reversed())
    }

    @Test fun repeatedCrLfAndControlTransitionsKeepAtomicPairsAndExactOffsets() {
        val values = charArrayOf('a', '\r', '\n', '\t', '\u0000', '\u000c', '\u007f')
        for (a in values) for (b in values) for (c in values) for (d in values)
            assertReference(charArrayOf(a, b, c, d).concatToString())
        val text = "A\r\nB\rC\nD"
        assertArrayEquals(intArrayOf(0, 1, 3, 4, 5, 6, 7, 8), TextGraphemes(text).boundaries)
    }

    @Test fun pageProbeSizedAsciiRetainsTheOriginalEnumeration() {
        val line = "0123456789abcdef".repeat(4) + "\n"
        for (ending in listOf("", "\r", "\r\n", "\n\r")) {
            val text = line.repeat(127).take(8192) + ending
            val matcher = reference.matcher(text)
            val expected = ArrayList<Int>().apply { add(0) }
            while (matcher.find()) expected.add(matcher.end())
            assertArrayEquals(expected.toIntArray(), TextGraphemes(text).boundaries)
        }
    }

    @Test fun crLfStraddlingPageProbeAndStoreWindowEdgesKeepsBothNavigationDirections() {
        for (boundary in listOf(2048, 8194, 16384)) for (shift in listOf(-1, 0)) {
            val start = boundary + shift
            val text = "a".repeat(start) + "\r\nZ"
            val matcher = reference.matcher(text)
            val expected = ArrayList<Int>().apply { add(0) }
            while (matcher.find()) expected.add(matcher.end())
            val actual = TextGraphemes(text)
            assertArrayEquals(expected.toIntArray(), actual.boundaries)
            assertEquals(start, actual.floor(start + 1))
            assertEquals(start + 2, actual.ceiling(start + 1))
            assertEquals(start, actual.floor(start))
            assertEquals(start + 2, actual.ceiling(start + 2))
        }
    }

    @Test fun anyNonAsciiKeepsCompleteUnicodeContextInsteadOfSplittingTheAsciiPrefix() {
        for (text in listOf(
            "a\u0301b", "\r\nA\u0308\r\n", "a\u200d\ud83d\udc69", "\ud83d\udc69\u200d\ud83d\udcbb",
            "\ud83c\uddfa\ud83c\uddf8", "\u1100\u1161\u11a8", "\u0915\u094d\u0937", "A\u0085B", "A\u2028B", "\u0600A",
            "ASCII " + "e\u0301" + " tail", "ASCII prefix" + "\u0301"
        )) assertReference(text)
    }
}
