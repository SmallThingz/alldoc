package app.smallthingz.alldoc.engine

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.text.Bidi
import org.junit.Assert.*
import org.junit.Test

/** Narrow W2/W7 witnesses against the real JDK UBA, not a substitute Android layout. */
class PlainTextWeakContextTest {
    private fun tail(text: String, block: (String, PlainTextBidi.Prepared, Boolean) -> Unit) {
        val parent = File("build/tmp/plain-text-weak-context-tests").toPath()
        Files.createDirectories(parent)
        val root = Files.createTempDirectory(parent, "context-").toFile()
        try {
            WindowedTextStore.create(ByteArrayInputStream(text.toByteArray()), root).use { store ->
                PlainTextIndex.create(store, root).use { pages ->
                    PlainTextBidi.create(store, pages, root).use { directions ->
                        val range = pages.pageRange(1)
                        assertEquals(2048L, range.start)
                        val canonical = store.readRange(range.start, range.end)
                        val prepared = directions.prepare(1, range.start, canonical)
                        assertEquals(0, prepared.sourceOffsets.first())
                        assertEquals(canonical.length, prepared.sourceOffsets.last())
                        assertTrue(prepared.sourceOffsets.toList().zipWithNext().all { (a, b) -> a <= b })
                        val reconstructed = buildString {
                            for (at in prepared.text.indices) append(canonical,
                                prepared.sourceOffsets[at], prepared.sourceOffsets[at + 1])
                        }
                        assertEquals(canonical, reconstructed)
                        assertEquals(text, store.readRange(0, store.length))
                        block(canonical, prepared, directions.directionAt(range.start))
                    }
                }
            }
            assertTrue(root.listFiles()!!.isEmpty())
        } finally { root.deleteRecursively() }
    }

    private fun prefix(base: String, preceding: String) = base + "x".repeat(2045) + preceding + " "

    private fun assertReference(text: String, context: Char, rtl: Boolean) = tail(text) { canonical, prepared, actualRtl ->
        assertEquals(rtl, actualRtl)
        assertEquals(if (rtl) '\u200f' else '\u200e', prepared.text[0])
        assertEquals(context, prepared.text[1])
        assertArrayEquals(intArrayOf(0, 0, 0), prepared.sourceOffsets.copyOfRange(0, 3))
        // createLineBidi may normalize an all-even line to base 0/2, erasing original
        // numeric levels/base. Compare paragraph-resolved levels here; visual order has
        // a separate extracted-line assertion in the concrete Arabic witness below.
        val reference = Bidi(text, Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT)
        val actual = Bidi(prepared.text, Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT)
        assertEquals(reference.baseLevel, actual.baseLevel)
        for (at in prepared.text.indices) {
            val source = prepared.sourceOffsets[at]
            if (source == prepared.sourceOffsets[at + 1]) continue
            assertEquals("UTF-16 source=$source", reference.getLevelAt(2048 + source), actual.getLevelAt(at))
        }
    }

    @Test fun arabicBeforeCutPreservesTheOriginalNumericVisualOrder() {
        val text = prefix("A", "ا") + "12 34"
        assertReference(text, '\u061c', false)
        tail(text) { canonical, prepared, _ ->
            fun visual(bidi: Bidi, sourceToLayout: (Int) -> Int): String {
                val units: Array<Any> = Array(canonical.length) { canonical[it].toString() }
                val levels = ByteArray(canonical.length) { bidi.getLevelAt(sourceToLayout(it)).toByte() }
                Bidi.reorderVisually(levels, 0, units, 0, units.size)
                return units.joinToString("")
            }
            val reference = Bidi(text, Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT).createLineBidi(2048, text.length)
            val actual = Bidi(prepared.text, Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT)
            assertEquals("34 12", visual(reference) { it })
            assertEquals("34 12", visual(actual) { it + 2 })
        }
    }

    @Test fun rawArabicAndHebrewStrongContextsRemainDistinct() {
        // W2 runs before W3: R must not turn EN into AN, whereas AL must. W4's comma
        // between EN/AN makes that distinction observable in the resolved source levels.
        assertReference(prefix("A", "א") + "12,٣٤", '\u200f', false)
        assertReference(prefix("A", "ا") + "12,٣٤", '\u061c', false)
    }

    @Test fun w7LeftStrongDoesNotReplaceTheOriginalRightParagraphBase() {
        assertReference(prefix("א", "A") + "12 34", '\u200e', true)
    }

    @Test fun supplementaryEuropeanNumbersUseScalarDirectionAndKeepUtf16Mapping() {
        val digits = "𝟙𝟚 𝟛𝟜"
        assertEquals(Character.DIRECTIONALITY_EUROPEAN_NUMBER, Character.getDirectionality(digits.codePointAt(0)))
        assertReference(prefix("A", "ا") + digits, '\u061c', false)
    }

    @Test fun paragraphSeparatorResetsPrecedingStrongContext() {
        for (separator in listOf("\n", "\r", "\u2029")) {
            val text = "A" + "x".repeat(2045) + "ا" + separator + "12 34"
            tail(text) { canonical, prepared, rtl ->
                assertFalse(rtl)
                assertEquals("12 34", canonical)
                assertEquals("\u200e12 34", prepared.text)
            }
        }
    }

    @Test fun explicitControlsAnywhereInParagraphDisableTheShortcut() {
        // A balanced/empty earlier embedding does not leave an active scope at the cut.
        // A later isolate still disqualifies this page: eligibility cannot be prefix-only.
        val cases = listOf(
            "A\u202a\u202c" + "x".repeat(2043) + "ا " + "12 34",
            "A\u2067\u2069" + "x".repeat(2043) + "ا " + "12 34",
            prefix("A", "ا") + "12 34" + "x".repeat(2200) + "\u2066A\u2069",
            prefix("A", "ا") + "12 34\u202c",
        )
        for (text in cases) tail(text) { canonical, prepared, _ ->
            assertTrue(canonical.startsWith("12 34"))
            assertTrue(prepared.text.startsWith("\u200e12 34"))
            assertEquals(1, prepared.sourceOffsets.indexOfLast { it == 0 })
        }
    }

    @Test fun neutralLeadingContinuationRetainsTheDocumentedLimitedScope() {
        tail(prefix("A", "ا") + "(12) (34)") { canonical, prepared, _ ->
            assertEquals("\u200e" + canonical, prepared.text)
        }
    }
}
