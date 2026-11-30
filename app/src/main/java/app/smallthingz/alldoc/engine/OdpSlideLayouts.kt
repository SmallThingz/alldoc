package app.smallthingz.alldoc.engine

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.CancellationSignal
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import app.smallthingz.alldoc.core.Document
import app.smallthingz.alldoc.pdf.PageSize
import kotlin.math.roundToInt

/** One immutable page coordinate system for canvas drawing, region redraw and selection. */
internal class OdpSlideLayouts private constructor(val width: Int, val height: Int, private val rows: List<Row>) {
    private class Row(val x: Int, val y: Int, val layout: StaticLayout, val rgb: Int)

    fun draw(canvas: Canvas, foreground: Int, original: Boolean, signal: CancellationSignal) {
        for (row in rows) {
            signal.throwIfCanceled()
            val saved = canvas.save()
            try {
                canvas.translate(row.x.toFloat(), row.y.toFloat())
                canvas.clipRect(0, 0, row.layout.width, row.layout.height)
                row.layout.paint.color = if (original && row.rgb >= 0) row.rgb or -0x1000000 else foreground
                row.layout.draw(canvas)
            } finally { canvas.restoreToCount(saved) }
        }
    }

    fun pageText(signal: CancellationSignal): PageText {
        val text = StringBuilder()
        val boxes = ArrayList<TextBox>()
        val glyphs = ArrayList<TextBox>()
        var complete = true
        for ((i, row) in rows.withIndex()) {
            signal.throwIfCanceled()
            val layout = row.layout
            val local = staticLayoutPageText(layout, layout.width, layout.height, 0, 0, layout.height, signal)
            val start = text.length + if (i == 0) 0 else 1
            if (start + local.text.length > PageText.MAX_CHARACTERS || boxes.size + local.boxes.size > PageText.MAX_BOXES) {
                complete = false
                break
            }
            if (i != 0) text.append('\n')
            text.append(local.text)
            fun place(box: TextBox) = box.copy(start = start + box.start, end = start + box.end,
                left = (row.x + box.left * layout.width) / width, right = (row.x + box.right * layout.width) / width,
                top = (row.y + box.top * layout.height) / height, bottom = (row.y + box.bottom * layout.height) / height)
            for (box in local.boxes) boxes += place(box)
            for (glyph in local.glyphs) {
                if (glyphs.size == PageText.MAX_GLYPHS) break
                glyphs += place(glyph)
            }
            if (!local.complete) { complete = false; break }
        }
        signal.throwIfCanceled()
        return PageText(text.toString(), boxes, complete, glyphs)
    }

    companion object {
        fun prepare(document: Document, signal: CancellationSignal): List<OdpSlideLayouts>? {
            if (document.format != "ODP" || document.truncated || document.sections.isEmpty() ||
                document.sections.any { it.placement == null }) return null
            val pages = ArrayList<OdpSlideLayouts>(document.sections.size)
            for (section in document.sections) {
                signal.throwIfCanceled()
                val slide = requireNotNull(section.placement)
                // Shape at four layout units per point where possible. Bound both axes by
                // the same maximum edge used by the existing page renderer.
                val scale = minOf(0.004, PageSize.MAX_EDGE.toDouble() / maxOf(slide.width, slide.height))
                fun px(millipoints: Int) = (millipoints * scale).roundToInt()
                val width = px(slide.width)
                val height = px(slide.height)
                if (width <= 0 || height <= 0) return null
                val rows = ArrayList<Row>(section.blocks.size)
                for (frame in slide.frames) {
                    val x = px(frame.x)
                    var y = px(frame.y)
                    val lineWidth = px(frame.x + frame.width) - x
                    val bottom = px(frame.y + frame.height)
                    if (lineWidth <= 0) return null
                    for (i in frame.firstBlock until frame.firstBlock + frame.count) {
                        signal.throwIfCanceled()
                        val style = slide.styles[i]
                        val fontSize = (style.size * scale).toFloat()
                        if (fontSize < 1f || fontSize > bottom - y) return null
                        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                            textSize = fontSize
                            typeface = Typeface.create("sans-serif", if (style.bold) Typeface.BOLD else Typeface.NORMAL)
                        }
                        val text = section.blocks[i].text
                        val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, lineWidth)
                            .setIncludePad(false).setAlignment(Layout.Alignment.ALIGN_NORMAL).build()
                        if (layout.height <= 0 || layout.height > bottom - y) return null
                        for (line in 0 until layout.lineCount) {
                            if (line % 128 == 0) signal.throwIfCanceled()
                            if (layout.getLineLeft(line) < 0 || layout.getLineRight(line) > lineWidth) return null
                        }
                        rows += Row(x, y, layout, style.rgb)
                        y += layout.height
                    }
                }
                pages += OdpSlideLayouts(width, height, rows)
            }
            signal.throwIfCanceled()
            return pages
        }
    }
}
