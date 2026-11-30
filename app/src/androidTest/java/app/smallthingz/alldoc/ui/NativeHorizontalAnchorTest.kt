package app.smallthingz.alldoc.ui

import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import app.smallthingz.alldoc.state.TextPosition
import org.junit.Assert.*
import org.junit.Test

class NativeHorizontalAnchorTest {
    @Test fun visualGlyphPositionTracksRtlWidthButDoesNotShiftForLtr() {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 24f; typeface = Typeface.MONOSPACE }
        var previous = TextPosition()
        for ((text, rtl) in listOf("אבגדהוזח" to true, "abcdefgh" to false)) {
            fun layout(width: Int): StaticLayout = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setTextDirection(if (rtl) TextDirectionHeuristics.RTL else TextDirectionHeuristics.LTR)
                .setIncludePad(false).build()
            val narrow = layout(400)
            val wide = layout(600)
            val glyph = 3
            val a = narrow.getPrimaryHorizontal(glyph)
            val b = narrow.getPrimaryHorizontal(glyph + 1)
            val x = minOf(a, b) + kotlin.math.abs(a - b) * .25f
            val saved = NativeHorizontalAnchor.capture(narrow, 100, x, glyph, previous)
            val restored = requireNotNull(NativeHorizontalAnchor.restore(wide, 100, saved))
            assertEquals("Width change must track paragraph direction", if (rtl) 200f else 0f, restored - x, 1.5f)
            assertEquals(x, requireNotNull(NativeHorizontalAnchor.restore(narrow, 100, saved)).toFloat(), 1f)
            assertNull(NativeHorizontalAnchor.restore(wide, 100, saved.copy(horizontalOffset = 99)))
            previous = saved
        }
    }
}
