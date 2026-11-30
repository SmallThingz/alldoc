package app.smallthingz.alldoc.ui

import android.graphics.Typeface
import android.graphics.Canvas
import android.graphics.Paint
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.style.BackgroundColorSpan
import android.text.style.ClickableSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.LeadingMarginSpan
import android.view.View
import app.smallthingz.alldoc.core.MarkdownBlock
import app.smallthingz.alldoc.core.MarkdownKind

/** Styles a bounded visible fragment without changing its source-coordinate text. */
internal fun nativeMarkdownText(
    block: MarkdownBlock?,
    visible: String,
    ink: Int,
    textSizePx: Float = 16f,
    maxLeadingMarginPx: Int = Int.MAX_VALUE,
    density: Float = 1f,
    onLink: (String) -> Unit,
): SpannableString {
    val result = SpannableString(visible)
    fun apply(span: Any, start: Int, end: Int) {
        if (start < end) result.setSpan(span, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    block?.content?.spans?.forEach { span ->
        val start = span.start.coerceIn(0, visible.length)
        val end = span.end.coerceIn(start, visible.length)
        if (span.bold) apply(StyleSpan(Typeface.BOLD), start, end)
        if (span.italic) apply(StyleSpan(Typeface.ITALIC), start, end)
        if (span.strike) apply(StrikethroughSpan(), start, end)
        if (span.code) {
            apply(TypefaceSpan("monospace"), start, end)
            apply(BackgroundColorSpan((ink and 0x00ffffff) or 0x1a000000), start, end)
        }
        span.link?.takeIf { it.startsWith("https://", true) || it.startsWith("http://", true) ||
            it.startsWith("mailto:", true) }?.let { target ->
            apply(object : ClickableSpan() {
                override fun onClick(widget: View) = onLink(target)
                override fun updateDrawState(ds: TextPaint) {
                    ds.color = ink
                    ds.isUnderlineText = true
                }
            }, start, end)
        }
    }
    if (block?.kind == MarkdownKind.TABLE) {
        if (block.tableCells.isNotEmpty()) {
            block.tableCells.filter { it.header }.forEach { cell ->
                val start = (cell.start - block.start).coerceIn(0, visible.length)
                val end = (cell.end - block.start).coerceIn(start, visible.length)
                apply(StyleSpan(Typeface.BOLD), start, end)
            }
        } else if (block.level == 1) {
            apply(StyleSpan(Typeface.BOLD), 0, visible.indexOf('\n').let { if (it < 0) visible.length else it })
        }
    }
    if (block?.kind == MarkdownKind.LIST_ITEM && visible.isNotEmpty()) {
        apply(MarkdownListMargin(block.marker, block.markerContext, block.level, textSizePx, maxLeadingMarginPx, density), 0, visible.length)
    } else if (block?.kind == MarkdownKind.QUOTE && visible.isNotEmpty()) {
        apply(MarkdownQuoteMargin(density), 0, visible.length)
    }
    return result
}

private class MarkdownListMargin(private val marker: String, context: String, level: Int, textSizePx: Float,
    maxMargin: Int, density: Float) : LeadingMarginSpan {
    // Text zoom grows the measured marker; authored gutter and nesting spacing stay in dp.
    private val indentation = level.coerceIn(0, 8) * 12f * density
    private val margin = (maxOf(28f * density,
        Paint().apply { textSize = textSizePx }.measureText(context) + 8f * density) + indentation)
        .toInt().coerceIn(1, maxMargin.coerceAtLeast(1))
    override fun getLeadingMargin(first: Boolean): Int = margin
    override fun drawLeadingMargin(canvas: Canvas, paint: Paint, x: Int, dir: Int, top: Int, baseline: Int,
        bottom: Int, text: CharSequence, start: Int, end: Int, first: Boolean, layout: Layout) {
        if (first && marker.isNotEmpty()) {
            val markerWidth = paint.measureText(marker)
            val inset = minOf(indentation, (margin - markerWidth).coerceAtLeast(0f))
            val start = x + dir * inset - if (dir < 0) markerWidth else 0f
            canvas.drawText(marker, start, baseline.toFloat(), paint)
        }
    }
}

private class MarkdownQuoteMargin(density: Float) : LeadingMarginSpan {
    private val margin = (14f * density + .5f).toInt().coerceAtLeast(1)
    private val ruleWidth = (2f * density).coerceAtLeast(1f)
    override fun getLeadingMargin(first: Boolean) = margin
    override fun drawLeadingMargin(canvas: Canvas, paint: Paint, x: Int, dir: Int, top: Int, baseline: Int,
        bottom: Int, text: CharSequence, start: Int, end: Int, first: Boolean, layout: Layout) {
        val oldAlpha = paint.alpha
        val oldWidth = paint.strokeWidth
        paint.alpha = oldAlpha * 28 / 100
        paint.strokeWidth = ruleWidth
        canvas.drawLine(x.toFloat(), top.toFloat(), x.toFloat(), bottom.toFloat(), paint)
        paint.alpha = oldAlpha
        paint.strokeWidth = oldWidth
    }
}
