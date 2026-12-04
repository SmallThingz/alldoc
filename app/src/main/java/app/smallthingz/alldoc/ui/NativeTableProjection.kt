package app.smallthingz.alldoc.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.text.Layout
import android.text.SpannableString
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ReplacementSpan
import app.smallthingz.alldoc.core.MarkdownBlock
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.core.MarkdownTableColumns
import app.smallthingz.alldoc.core.MarkdownTableLine
import app.smallthingz.alldoc.core.MarkdownTextProjection
import app.smallthingz.alldoc.core.forEachRoundedGap
import app.smallthingz.alldoc.core.projectMarkdownTable
import app.smallthingz.alldoc.state.TextPosition
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Native measurement and source mapping for one table fragment. Construct off the UI thread. */
internal class NativeTableProjection private constructor(
    val projection: MarkdownTextProjection,
    val display: SpannableString,
    val width: Int,
) {
    fun layout(paint: TextPaint): StaticLayout = StaticLayout.Builder.obtain(display, 0, display.length, paint, width.coerceAtLeast(1))
        .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false).build()

    /** The horizontal position is a source glyph plus a signed fraction of its advance. */
    fun capture(layout: Layout, x: Float, y: Float, base: TextPosition): TextPosition {
        val line = layout.getLineForVertical(y.toInt().coerceAtLeast(0))
        val displayOffset = layout.getOffsetForHorizontal(line, x).coerceIn(0, display.length)
        val source = projection.sourceBoundary(displayOffset)
        val glyph = projection.displayGlyph(source)
        val first = layout.getPrimaryHorizontal(glyph)
        val next = projection.displayGlyph((source + 1).coerceAtMost(projection.canonicalText.length))
        val second = layout.getPrimaryHorizontal(next)
        val left = minOf(first, second)
        val advance = kotlin.math.abs(second - first).coerceAtLeast(1f)
        return base.copy(horizontalOffset = projection.canonicalStart + source, horizontalFraction = (x - left) / advance)
    }

    fun restore(layout: Layout, position: TextPosition): Int? {
        val source = position.horizontalOffset - projection.canonicalStart
        if (source !in 0..projection.canonicalText.length) return null
        val glyph = projection.displayGlyph(source)
        val first = layout.getPrimaryHorizontal(glyph)
        val next = projection.displayGlyph((source + 1).coerceAtMost(projection.canonicalText.length))
        val second = layout.getPrimaryHorizontal(next)
        val left = minOf(first, second)
        val advance = kotlin.math.abs(second - first).coerceAtLeast(1f)
        return (left + position.horizontalFraction * advance).roundToInt().coerceAtLeast(0)
    }

    companion object {
        fun create(document: MarkdownDocument, block: MarkdownBlock, paint: TextPaint, maxWidth: Int,
            start: Int = block.start, end: Int = block.start + block.content.text.length,
            check: () -> Unit = {}): NativeTableProjection {
            val columns = measureColumns(document, block.horizontalGroupStart, paint, maxWidth, check)
            return project(document, block, paint, columns, start, end, check)
        }

        fun measureColumns(document: MarkdownDocument, groupStart: Int, paint: TextPaint, maxWidth: Int,
            check: () -> Unit = {}): MarkdownTableColumns {
            check()
            val limit = maxWidth.coerceIn(32, 8192)
            val preferred = FloatArray(32)
            var count = 0
            document.blocks.forEach { candidate ->
                check()
                if (candidate.horizontalGroupStart == groupStart) candidate.tableCells.forEach { cell ->
                    check()
                    require(cell.column in preferred.indices && cell.start in 0..cell.end && cell.end <= document.plainText.length)
                    count = maxOf(count, cell.column + 1)
                    val text = document.plainText.substring(cell.start, cell.end)
                    text.split('\n').forEach { line -> preferred[cell.column] = maxOf(preferred[cell.column], paint.measureText(line)) }
                }
            }
            require(count in 1..32)
            return MarkdownTableColumns.allocate(preferred.copyOf(count), limit,
                ceil(paint.measureText("  ")).toInt().coerceAtLeast(1), ceil(paint.measureText("M")).toInt().coerceAtLeast(1))
        }

        /** Columns must come from this document, authored group, paint and width limit. */
        fun project(document: MarkdownDocument, block: MarkdownBlock, paint: TextPaint, columns: MarkdownTableColumns,
            start: Int, end: Int, check: () -> Unit = {}): NativeTableProjection {
            check()
            require(start >= block.start && end <= block.start + block.content.text.length && start <= end)
            val canonical = document.plainText.substring(start, end)
            val projection = projectMarkdownTable(start, canonical, block.tableCells, columns, check) { pieceStart, pieceEnd, width ->
                val text = document.plainText.substring(pieceStart, pieceEnd)
                val measured = StaticLayout.Builder.obtain(text, 0, text.length, paint, width.coerceAtLeast(1)).setIncludePad(false).build()
                (0 until measured.lineCount).map { line ->
                    check()
                    val first = measured.getLineStart(line)
                    val last = measured.getLineEnd(line)
                    MarkdownTableLine(pieceStart + first, pieceStart + last, measured.getLineWidth(line))
                }.filter { it.start < it.end }
            }
            val display = SpannableString(projection.displayText)
            // The reader uses the full column allocation, so round cumulative gaps down by less than one pixel.
            projection.forEachRoundedGap(roundDown = true) { gap, width ->
                display.setSpan(Gap(width), gap.start, gap.end, 0)
            }
            return NativeTableProjection(projection, display, columns.totalWidth.coerceAtLeast(1))
        }
    }
}

private class Gap(private val width: Int) : ReplacementSpan() {
    override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int = width
    override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) = Unit
}
