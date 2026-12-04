package app.smallthingz.alldoc.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Path
import smallthingz.ui.alldoc.AllDocSelectionHandlePainter
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.controls.ControlPalette

/** Row drawing glue only: source endpoints, spans, shaping and touch stay with the reader. */
internal class ReaderSelectionText(context: Context, palette: ControlPalette, style: NativeTextStyle) :
    NativeText(context, palette, style) {
    private val selectionPainter = AllDocSelectionHandlePainter()
    private val selectionPath = Path()
    private var rangeStart = 0
    private var rangeEnd = 0

    fun bindSelectionPalette(palette: ControlPalette) {
        selectionPainter.bind(palette)
    }

    fun setSelectionGrainRange(start: Int, end: Int) {
        if (rangeStart == start && rangeEnd == end) return
        rangeStart = start
        rangeEnd = end
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val placed = layout
        if (placed == null || rangeStart !in 0 until rangeEnd || rangeEnd > placed.text.length) {
            super.onDraw(canvas)
            return
        }
        selectionPath.reset()
        placed.getSelectionPath(rangeStart, rangeEnd, selectionPath)
        // The incoming View canvas already includes own-scroll translation. Keep the same
        // content coordinates as TextView.onDraw; add only padding and vertical placement.
        selectionPath.offset(compoundPaddingLeft.toFloat(),
            (baseline - placed.getLineBaseline(0)).toFloat())
        selectionPainter.drawSelectedText(canvas, this, selectionPath) { super.onDraw(canvas) }
    }
}
