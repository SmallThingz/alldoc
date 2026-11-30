package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.TextGraphemes
import org.junit.Assert.assertEquals
import org.junit.Test

class ReaderTextGraphemeCopyTest {
    @Test fun canonicalRangesCopyOneAuthoredGraphemeAndSpacesInEitherDirection() {
        val value = "office  e\u0301 😀 👩‍👩‍👧‍👦 🇦🇺 שלום"
        val boundaries = TextGraphemes(value).boundaries
        for (index in 0 until boundaries.lastIndex) {
            val from = boundaries[index]
            val until = boundaries[index + 1]
            for (reverse in listOf(false, true)) {
                val a = if (reverse) until else from
                val b = if (reverse) from else until
                assertEquals(value.substring(from, until), nativeSelectionCopy(value, a, b, value.length))
            }
        }
        assertEquals("e  e\u0301", nativeSelectionCopy(value, 5, 10, value.length))
    }
}
