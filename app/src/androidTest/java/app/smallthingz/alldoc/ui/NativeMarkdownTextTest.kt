package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.LeadingMarginSpan
import android.text.style.ClickableSpan
import android.text.style.StyleSpan
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.core.MarkdownBlock
import app.smallthingz.alldoc.core.MarkdownKind
import app.smallthingz.alldoc.core.MarkdownSpan
import app.smallthingz.alldoc.core.MarkdownText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeMarkdownTextTest {
    @Test fun preservesFragmentOffsetsAndRejectsActiveLinks() {
        val block = MarkdownBlock(MarkdownKind.PARAGRAPH, MarkdownText("abc", listOf(
            MarkdownSpan(-2, 2, bold = true, link = "https://example.com"),
            MarkdownSpan(2, 20, link = "javascript:alert(1)"),
        )), 0)
        val text = nativeMarkdownText(block, "abc", 0xff000000.toInt()) { }
        assertEquals("abc", text.toString())
        val bold = text.getSpans(0, text.length, StyleSpan::class.java).single()
        assertEquals(0, text.getSpanStart(bold))
        assertEquals(2, text.getSpanEnd(bold))
        val links = text.getSpans(0, text.length, ClickableSpan::class.java)
        assertEquals(1, links.size)
        assertTrue(text.getSpanEnd(links.single()) <= text.length)
    }

    @Test fun quoteRuleKeepsRecoveredDpGeometryWhileTextZooms() {
        val block = MarkdownBlock(MarkdownKind.QUOTE, MarkdownText("Quoted"), 0)
        for (textSize in listOf(16f, 64f)) {
            val text = nativeMarkdownText(block, "Quoted", Color.BLACK, textSizePx = textSize, density = 2f) { }
            assertEquals("Quoted", text.toString())
            val margin = text.getSpans(0, text.length, LeadingMarginSpan::class.java).single()
            assertEquals("Quote indentation is 14dp, independent of text zoom", 28, margin.getLeadingMargin(true))
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                this.textSize = textSize
                strokeWidth = 9f
            }
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, 128).setIncludePad(false).build()
            val image = Bitmap.createBitmap(128, 40, Bitmap.Config.ARGB_8888)
            try {
                margin.drawLeadingMargin(Canvas(image), paint, 12, 1, 0, 20, 32, text, 0, text.length, true, layout)
                val painted = (0 until image.width).filter { Color.alpha(image.getPixel(it, 16)) > 0 }
                assertEquals("The actual quote stroke is 2dp at both text sizes", 4, painted.size)
                assertEquals(71, Color.alpha(image.getPixel(12, 16)))
                assertEquals("A quote span restores shared paint opacity", 255, paint.alpha)
                assertEquals("A quote span restores shared paint stroke width", 9f, paint.strokeWidth, 0f)
            } finally { image.recycle() }
        }
    }

    @Test fun listGutterAndNestingKeepDpSpacingWhileTextZooms() {
        val canonical = "item  "
        val block = MarkdownBlock(MarkdownKind.LIST_ITEM, MarkdownText(canonical), 0,
            level = 2, marker = ".")
        for (density in listOf(1f, 2f)) for (textSize in listOf(16f, 32f)) {
            val markerWidth = Paint().apply { this.textSize = textSize }.measureText(block.markerContext)
            assertTrue("The narrow marker exercises the minimum gutter", markerWidth + 8f * density < 28f * density)
            val text = nativeMarkdownText(block, canonical, Color.BLACK, textSizePx = textSize, density = density) { }
            assertEquals(canonical, text.toString())
            val margin = text.getSpans(0, text.length, LeadingMarginSpan::class.java).single()
            val expected = (52f * density).toInt() // 28dp gutter plus two 12dp nesting levels.
            assertEquals(expected, margin.getLeadingMargin(true))
            assertEquals("Wrapped lines align with the same item body", expected, margin.getLeadingMargin(false))
        }
    }

    @Test fun listMarkerContextGrowsWithTextAndRespectsAvailableBodyWidth() {
        val canonical = "numbered item"
        val block = MarkdownBlock(MarkdownKind.LIST_ITEM, MarkdownText(canonical), 0,
            level = 1, marker = "1.", markerContext = "8888888888.")
        val density = 1.5f
        var previousMargin = 0
        for (textSize in listOf(16f, 32f)) {
            val markerWidth = Paint().apply { this.textSize = textSize }.measureText(block.markerContext)
            assertTrue("The wide marker context exercises measured expansion", markerWidth + 8f * density > 28f * density)
            val text = nativeMarkdownText(block, canonical, Color.BLACK, textSizePx = textSize, density = density) { }
            assertEquals(canonical, text.toString())
            val margin = text.getSpans(0, text.length, LeadingMarginSpan::class.java).single().getLeadingMargin(true)
            assertEquals("Only marker width scales; gap and nesting remain 8dp plus 12dp",
                markerWidth + 20f * density, margin.toFloat(), 1f)
            assertTrue("The larger marker reserves more room", margin > previousMargin)
            previousMargin = margin
            val clamped = nativeMarkdownText(block, canonical, Color.BLACK, textSizePx = textSize,
                maxLeadingMarginPx = 37, density = density) { }
            assertEquals(canonical, clamped.toString())
            val constrained = clamped.getSpans(0, clamped.length, LeadingMarginSpan::class.java).single()
            assertEquals("Narrow viewports retain room for the body", 37, constrained.getLeadingMargin(true))
            assertEquals(37, constrained.getLeadingMargin(false))
        }
    }

    @Test fun rtlListMarkerKeepsFixedNestingAndDoesNotRepeatOnWrappedLines() {
        val canonical = "item"
        val block = MarkdownBlock(MarkdownKind.LIST_ITEM, MarkdownText(canonical), 0,
            level = 2, marker = ".")
        for (textSize in listOf(16f, 32f)) {
            val text = nativeMarkdownText(block, canonical, Color.BLACK, textSizePx = textSize, density = 1f) { }
            val margin = text.getSpans(0, text.length, LeadingMarginSpan::class.java).single()
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; this.textSize = textSize }
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, 192).setIncludePad(false).build()
            val actual = Bitmap.createBitmap(192, 96, Bitmap.Config.ARGB_8888)
            val expected = Bitmap.createBitmap(192, 96, Bitmap.Config.ARGB_8888)
            try {
                margin.drawLeadingMargin(Canvas(actual), paint, 160, -1, 0, 64, 96,
                    text, 0, text.length, true, layout)
                Canvas(expected).drawText(block.marker, 160f - 24f - paint.measureText(block.marker), 64f, paint)
                val actualPixels = IntArray(actual.width * actual.height)
                val expectedPixels = IntArray(expected.width * expected.height)
                actual.getPixels(actualPixels, 0, actual.width, 0, 0, actual.width, actual.height)
                expected.getPixels(expectedPixels, 0, expected.width, 0, 0, expected.width, expected.height)
                assertTrue("The marker must actually paint", actualPixels.any { Color.alpha(it) > 0 })
                assertTrue("RTL places the marker inside the fixed 24dp nesting inset", actualPixels.contentEquals(expectedPixels))
                actual.eraseColor(Color.TRANSPARENT)
                margin.drawLeadingMargin(Canvas(actual), paint, 160, -1, 0, 64, 96,
                    text, 0, text.length, false, layout)
                actual.getPixels(actualPixels, 0, actual.width, 0, 0, actual.width, actual.height)
                assertTrue("Wrapped lines do not repeat the list marker", actualPixels.all { Color.alpha(it) == 0 })
                assertEquals(canonical, text.toString())
            } finally { actual.recycle(); expected.recycle() }
        }
    }

}
