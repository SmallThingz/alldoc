package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.CancellationSignal
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.state.SheetPosition
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlin.math.roundToInt

/** Integer destination offsets and the matching source raster at the export scale. */
internal data class WorksheetExportPart(val left: Int, val top: Int, val source: SheetViewport)

internal class WorksheetImageExport(val viewport: SheetViewport, val parts: List<WorksheetExportPart>) {
    fun render(session: DocumentSession, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
        signal.throwIfCanceled()
        parts.singleOrNull()?.let { return session.renderSheet(it.source, settings, signal) }

        val output = Bitmap.createBitmap(viewport.width, viewport.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(output)
            val destination = Rect()
            for ((left, top, source) in parts) {
                signal.throwIfCanceled()
                val bitmap = session.renderSheet(source, settings, signal)
                try {
                    signal.throwIfCanceled()
                    check(bitmap.width == source.width && bitmap.height == source.height) { "Worksheet export size changed" }
                    destination.set(left, top, left + source.width, top + source.height)
                    // Equal pixel rectangles bypass density scaling. Destinations never overlap.
                    canvas.drawBitmap(bitmap, null, destination, null)
                } finally { bitmap.recycle() }
            }
            signal.throwIfCanceled()
            return output
        } catch (failure: Throwable) {
            output.recycle()
            throw failure
        }
    }
}

/** Resolve all geometry before opening the destination picker. The plan owns no view or raster. */
internal fun worksheetImageExport(geometry: SheetGeometry, position: SheetPosition, body: WorksheetSize,
    density: Double, frozen: Boolean, safePaneHeight: Double?): WorksheetImageExport? {
    if (body.width <= 0f || body.height <= 0f || density <= 0.0 || !density.isFinite()) return null
    val display = worksheetTransform(position, geometry.sheet.width, geometry.sheet.height,
        body.width.toDouble(), body.height.toDouble(), density, 0.0, 0.0, 0.0, 0.0, 1f)
    val viewport = worksheetVisibleViewport(display, body.pixelSize(), density) ?: return null
    val displayScale = worksheetScale(display.zoom, density)
    val width = body.width / displayScale
    val height = body.height / displayScale
    val panes = worksheetPanes(geometry, display.x, display.y, width, height, frozen,
        minOf(height, safePaneHeight ?: height))
    val scrolling = panes.first()
    val pinnedColumns = display.x != 0.0 && (scrolling.left * viewport.scale).roundToInt() > 0
    val pinnedRows = display.y != 0.0 && (scrolling.top * viewport.scale).roundToInt() > 0
    if (!pinnedColumns && !pinnedRows)
        return WorksheetImageExport(viewport, listOf(WorksheetExportPart(0, 0, viewport)))

    val parts = mutableListOf<WorksheetExportPart>()
    // The existing 2800-edge cap leaves at least 160,000 spare pixels even for a square PNG.
    val sparePixels = SheetViewport.MAX_PIXELS - viewport.width.toLong() * viewport.height
    for (pane in panes) {
        // Round a shared internal edge once in output coordinates. Only the outer edges
        // absorb the PNG's ceiling. Sample from the rounded origin to preserve pixel phase.
        val left = (pane.left * viewport.scale).roundToInt()
        val top = (pane.top * viewport.scale).roundToInt()
        val right = if (pane.right == width) viewport.width else (pane.right * viewport.scale).roundToInt()
        val bottom = if (pane.bottom == height) viewport.height else (pane.bottom * viewport.scale).roundToInt()
        val columns = right - left
        if (columns == 0 || top == bottom) continue
        val bandHeight = (sparePixels / columns).toInt()
        check(bandHeight > 0)
        var row = top
        while (row < bottom) {
            val rows = minOf(bandHeight, bottom - row)
            val source = viewport.copy(x = pane.x + left / viewport.scale, y = pane.y + row / viewport.scale,
                width = columns, height = rows).checked()
            parts.add(WorksheetExportPart(left, row, source))
            row += rows
        }
    }
    return WorksheetImageExport(viewport, parts)
}
