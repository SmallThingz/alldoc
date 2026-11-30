package app.smallthingz.alldoc.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.regex.Pattern
import org.junit.Assert.assertArrayEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Compare with the device's regex engine; no Activity, files or display input. */
@RunWith(AndroidJUnit4::class)
class TextGraphemesPlatformTest {
    @Test fun asciiBoundariesAndMixedUnicodeMatchThePlatformGraphemeEngine() {
        val pattern = Pattern.compile("\\X")
        fun check(text: String) {
            val matcher = pattern.matcher(text)
            val expected = ArrayList<Int>().apply { add(0) }
            while (matcher.find()) expected.add(matcher.end())
            assertArrayEquals(expected.toIntArray(), TextGraphemes(text).boundaries)
        }
        check("")
        for (first in 0..127) for (second in 0..127)
            check(charArrayOf(first.toChar(), second.toChar()).concatToString())
        check(("0123456789abcdef".repeat(4) + "\n").repeat(127).take(8194))
        check("\r\n\r\r\n\nA\r\n")
        for (boundary in listOf(2048, 8194, 16384)) for (shift in listOf(-1, 0))
            check("a".repeat(boundary + shift) + "\r\nZ")
        for (text in listOf("a\u0301b", "\r\nA\u0308", "\ud83d\udc69\u200d\ud83d\udcbb",
            "\ud83c\uddfa\ud83c\uddf8", "\u1100\u1161\u11a8", "\u0915\u094d\u0937", "\u0600A", "A\u0085B")) check(text)
    }

    @Test fun pageBoundaryPrefixMatchesFullPlatformContextAtUnicodeCuts() {
        val pattern = Pattern.compile("\\X")
        for (cluster in listOf("\r\n", "🙂", "e\u0301", "👩‍💻", "🇨🇦", "\u0600a", "\u0915\u094d\u0937")) {
            val text = "a".repeat(2047) + cluster + "z".repeat(4000) + "中文"
            val matcher = pattern.matcher(text)
            val full = ArrayList<Int>().apply { add(0) }
            while (matcher.find()) full.add(matcher.end())
            for (target in listOf(0, 1, 2047, 2048, 2049, text.length)) {
                val end = full.indexOfFirst { it >= target }
                assertArrayEquals(full.take(end + 1).toIntArray(), TextGraphemes.pageBoundaries(text, target))
            }
            assertArrayEquals(full.toIntArray(), TextGraphemes(text).boundaries)
        }
        val text = "a" + "\u0301".repeat(8191) + "tail"
        assertArrayEquals(intArrayOf(0, 8192), TextGraphemes.pageBoundaries(text, 2048))
    }
}
