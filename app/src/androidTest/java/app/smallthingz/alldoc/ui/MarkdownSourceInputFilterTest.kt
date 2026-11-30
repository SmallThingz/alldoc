package app.smallthingz.alldoc.ui

import android.text.SpannableStringBuilder
import android.text.Selection
import android.text.Spanned
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.editing.MarkdownNewline
import app.smallthingz.alldoc.editing.MarkdownSourceCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MarkdownSourceInputFilterTest {
    @Test fun impossibleLazyPasteIsRejectedBeforeReadingAnyCharacters() {
        var reads = 0
        var materializations = 0
        val incoming = object : CharSequence {
            override val length = MarkdownSourceCodec.TEXT_LIMIT * 2 + 1
            override fun get(index: Int): Char { reads++; error("Oversized paste must not be scanned") }
            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
                materializations++; error("Oversized paste must not be materialized")
            }
            override fun toString(): String { materializations++; error("Oversized paste must not be materialized") }
        }
        val original = SpannableStringBuilder("keep")
        var rejected = false
        val filter = MarkdownSourceInputFilter({ MarkdownSourceCodec(false, MarkdownNewline.LF) }) { rejected = true }
        val replacement = filter.filter(incoming, 0, incoming.length, original, 0, original.length)
        assertTrue(rejected)
        assertEquals("keep", replacement.toString())
        assertEquals("keep", original.toString())
        assertEquals(0, reads)
        assertEquals(0, materializations)
    }

    @Test fun oversizedReplacementPreservesWholeSelectionAndItsSpan() {
        val original = SpannableStringBuilder("keep this source")
        val marker = Any()
        original.setSpan(marker, 5, 9, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE or Spanned.SPAN_COMPOSING)
        Selection.setSelection(original, 5, 9)
        var rejected = false
        original.filters = arrayOf(MarkdownSourceInputFilter({ MarkdownSourceCodec(false, MarkdownNewline.LF) }) {
            rejected = true
        })
        original.replace(0, original.length, "x".repeat(MarkdownSourceCodec.TEXT_LIMIT + 1))
        assertTrue(rejected)
        assertEquals("keep this source", original.toString())
        assertEquals(5, original.getSpanStart(marker))
        assertEquals(9, original.getSpanEnd(marker))
        assertTrue(original.getSpanFlags(marker) and Spanned.SPAN_COMPOSING != 0)
        assertEquals(5, Selection.getSelectionStart(original))
        assertEquals(9, Selection.getSelectionEnd(original))
    }

    @Test fun bomAndCrLfExpansionCountTowardWholeInsertionAdmission() {
        val codec = MarkdownSourceCodec(true, MarkdownNewline.CRLF)
        val original = SpannableStringBuilder("a".repeat(MarkdownSourceCodec.TEXT_LIMIT - 4))
        var rejected = false
        original.filters = arrayOf(MarkdownSourceInputFilter({ codec }) { rejected = true })
        original.append('\n')
        assertTrue("A newline encodes as two bytes after the BOM", rejected)
        assertEquals(MarkdownSourceCodec.TEXT_LIMIT - 4, original.length)
        rejected = false
        original.append('b')
        assertFalse(rejected)
        assertEquals(MarkdownSourceCodec.TEXT_LIMIT, codec.encodedByteCount(original))
    }

    @Test fun completeUnicodeReplacementIsAcceptedAndMalformedReplacementIsNotPartial() {
        val original = SpannableStringBuilder("before")
        var rejected = false
        original.filters = arrayOf(MarkdownSourceInputFilter({ MarkdownSourceCodec(false, MarkdownNewline.LF) }) {
            rejected = true
        })
        original.replace(0, original.length, "A\uD83D\uDE00Z")
        assertFalse(rejected)
        assertEquals("A\uD83D\uDE00Z", original.toString())
        original.replace(1, 3, "\uD83D")
        assertTrue(rejected)
        assertEquals("A\uD83D\uDE00Z", original.toString())
    }

    @Test fun pastedCrLfIsNormalizedOnlyInsideInsertionAndKeepsComposingSpan() {
        val codec = MarkdownSourceCodec(false, MarkdownNewline.CRLF)
        val original = SpannableStringBuilder("left--right")
        val insertion = SpannableStringBuilder("x\r\ny")
        val composing = Any()
        insertion.setSpan(composing, 0, insertion.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE or Spanned.SPAN_COMPOSING)
        original.filters = arrayOf(MarkdownSourceInputFilter({ codec }) { error(it) })
        original.replace(4, 6, insertion)
        assertEquals("leftx\nyright", original.toString())
        assertEquals("x\r\ny", insertion.toString())
        assertEquals(4, original.getSpanStart(composing))
        assertEquals(7, original.getSpanEnd(composing))
        assertTrue(original.getSpanFlags(composing) and Spanned.SPAN_COMPOSING != 0)
        assertEquals("leftx\r\nyright", String(codec.encode(original.toString()), Charsets.UTF_8))
    }
}
