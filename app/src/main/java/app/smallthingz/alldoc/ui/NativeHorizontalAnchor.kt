package app.smallthingz.alldoc.ui

import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristic
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.view.View
import app.smallthingz.alldoc.state.TextPosition
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/** Uses the visual left edge of the glyph so RTL and LTR share a physical coordinate. */
internal object NativeHorizontalAnchor {
    /** Match a plain TextView's resolved paragraph direction without measuring an attached View. */
    fun direction(textDirection: Int, layoutDirection: Int): TextDirectionHeuristic = when (textDirection) {
        View.TEXT_DIRECTION_ANY_RTL -> TextDirectionHeuristics.ANYRTL_LTR
        View.TEXT_DIRECTION_LTR -> TextDirectionHeuristics.LTR
        View.TEXT_DIRECTION_RTL -> TextDirectionHeuristics.RTL
        View.TEXT_DIRECTION_LOCALE -> TextDirectionHeuristics.LOCALE
        View.TEXT_DIRECTION_FIRST_STRONG_LTR -> TextDirectionHeuristics.FIRSTSTRONG_LTR
        View.TEXT_DIRECTION_FIRST_STRONG_RTL -> TextDirectionHeuristics.FIRSTSTRONG_RTL
        else -> if (layoutDirection == View.LAYOUT_DIRECTION_RTL) TextDirectionHeuristics.FIRSTSTRONG_RTL
            else TextDirectionHeuristics.FIRSTSTRONG_LTR
    }

    /** Only the bounded anchored fragment is laid out; width is the shared block's content width. */
    fun layout(text: CharSequence, paint: TextPaint, width: Int, direction: TextDirectionHeuristic,
        breakStrategy: Int, hyphenationFrequency: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, width.coerceIn(1, 8192))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL).setTextDirection(direction).setIncludePad(false)
            .setBreakStrategy(breakStrategy).setHyphenationFrequency(hyphenationFrequency).build()

    private fun glyph(layout: Layout, source: Int): Pair<Float, Float> {
        val at = source.coerceIn(0, layout.text.length)
        val next = (at + 1).coerceAtMost(layout.text.length)
        val a = layout.getPrimaryHorizontal(at)
        val b = layout.getPrimaryHorizontal(next)
        return min(a, b) to abs(b - a).coerceAtLeast(1f)
    }

    fun capture(layout: Layout, start: Int, x: Float, sourceLine: Int, base: TextPosition): TextPosition {
        if (layout.text.isEmpty()) return base
        val line = layout.getLineForOffset(sourceLine.coerceIn(0, layout.text.length))
        val offset = layout.getOffsetForHorizontal(line, x).coerceIn(0, layout.text.length - 1)
        val (left, width) = glyph(layout, offset)
        return base.copy(horizontalOffset = start + offset, horizontalFraction = (x - left) / width)
    }

    fun restore(layout: Layout, start: Int, position: TextPosition): Int? {
        val offset = position.horizontalOffset - start
        if (offset !in 0 until layout.text.length) return null
        val (left, width) = glyph(layout, offset)
        return (left + position.horizontalFraction * width).roundToInt().coerceAtLeast(0)
    }
}
