package smallthingz.ui.alldoc

import android.graphics.Canvas
import android.graphics.Rect
import android.text.StaticLayout
import android.view.View
import smallthingz.ui.components.NativeForegroundGrain
import smallthingz.ui.controls.ControlPalette

/**
 * Generated, plain AllDoc Loading page/Page unavailable labels only. No authored
 * text, spans, selection, cursor, background or compound artwork enters this draw.
 * Keep native shaping/ellipsis/paint and the original horizontal clip (including
 * bidi/italic overhang). Cache a native caption-height mask, never a page layer.
 */
class AllDocPageStatusTextPainter {
    private val foreground = NativeForegroundGrain()
    private var cachedLayout: StaticLayout? = null
    private val captionBounds = Rect()
    private val lineBounds = Rect()
    private val glyphBounds = Rect()
    private val clipBounds = Rect()

    fun bind(palette: ControlPalette?) = foreground.bind(palette)

    private fun measureCaption(layout: StaticLayout) {
        // The owning PageView retires this layout before changing typography.
        // Color-only palette/document-paper changes do not invalidate its geometry.
        captionBounds.set(0, 0, layout.width, layout.height)
        val text = layout.text.toString() // Includes the native Ellipsizer's displayed characters.
        for (line in 0 until layout.lineCount) {
            val baseline = layout.getLineBounds(line, lineBounds)
            captionBounds.top = minOf(captionBounds.top, lineBounds.top)
            captionBounds.bottom = maxOf(captionBounds.bottom, lineBounds.bottom)
            val start = layout.getLineStart(line)
            val end = layout.getLineEnd(line).coerceAtMost(text.length)
            if (end > start) {
                // Native glyph ink, including fallback and ellipsis; advance widths
                // alone are not an ink bound. Horizontal clipping stays unchanged.
                layout.paint.getTextBounds(text, start, end, glyphBounds)
                if (!glyphBounds.isEmpty) {
                    captionBounds.top = minOf(captionBounds.top, baseline + glyphBounds.top - 2)
                    captionBounds.bottom = maxOf(captionBounds.bottom, baseline + glyphBounds.bottom + 2)
                }
            }
        }
        cachedLayout = layout
    }

    fun draw(canvas: Canvas, view: View, layout: StaticLayout) {
        if (cachedLayout !== layout) measureCaption(layout)
        if (!canvas.getClipBounds(clipBounds)) { layout.draw(canvas); return }
        // Keep the caller's complete finite horizontal clip: native fallback/bidi
        // ink must not be clipped to a line's measured advance. Only empty vertical
        // pane space is removed from the shared mask's allocation extent.
        clipBounds.top = maxOf(clipBounds.top, captionBounds.top)
        clipBounds.bottom = minOf(clipBounds.bottom, captionBounds.bottom)
        if (clipBounds.isEmpty) { layout.draw(canvas); return }
        val checkpoint = canvas.save()
        try {
            canvas.clipRect(clipBounds)
            foreground.drawControlLabelArtwork(canvas, view) { layout.draw(canvas) }
        } finally { canvas.restoreToCount(checkpoint) }
    }
}
