package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.os.CancellationSignal
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetRaster
import app.smallthingz.alldoc.engine.SheetViewport
import java.lang.ref.WeakReference
import java.util.IdentityHashMap
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToLong

/** A crop of an existing themed tile context, with a sampling pixel on each side.
 * The native work still uses the original grid-aligned, whole patch. */
internal data class WorksheetUpperCrop(val tile: WorksheetTile, val viewport: SheetViewport) {
    val bytes: Long get() = viewport.width.toLong() * viewport.height * 4L

    fun accepts(raster: SheetRaster): Boolean {
        val cached = raster.viewport
        if (raster.bitmap.isRecycled || cached.sheet != viewport.sheet || cached.scale != viewport.scale) return false
        val x = ((viewport.x - cached.x) * viewport.scale).roundToLong()
        val y = ((viewport.y - cached.y) * viewport.scale).roundToLong()
        return x >= 0 && y >= 0 && x + viewport.width <= cached.width && y + viewport.height <= cached.height
    }
}

internal fun worksheetUpperCrops(geometry: SheetGeometry, request: SheetViewport, safeHeight: Double?,
    ordinary: Set<WorksheetTileKey>, frozen: Boolean): List<WorksheetUpperCrop> {
    val panes = worksheetPaneRequests(geometry, request, frozen, safeHeight)
    val tiles = panes.flatMap { planWorksheetTiles(it, geometry.sheet.width, geometry.sheet.height).visible }
        .distinctBy { it.key }
    val result = ArrayList<WorksheetUpperCrop>()
    for (tile in tiles) {
        if (tile.key in ordinary) continue
        val scale = request.scale
        val right = tile.pixelLeft + tile.viewport.width
        val bottom = tile.pixelTop + tile.viewport.height
        var x0 = right
        var y0 = bottom
        var x1 = tile.pixelLeft
        var y1 = tile.pixelTop
        for (pane in panes) {
            val left = maxOf(tile.pixelLeft, floor(pane.x * scale).toLong() - 1)
            val top = maxOf(tile.pixelTop, floor(pane.y * scale).toLong() - 1)
            val endX = minOf(right, ceil(pane.x * scale + pane.width).toLong() + 1)
            val endY = minOf(bottom, ceil(pane.y * scale + pane.height).toLong() + 1)
            if (left < endX && top < endY) {
                x0 = minOf(x0, left); y0 = minOf(y0, top)
                x1 = maxOf(x1, endX); y1 = maxOf(y1, endY)
            }
        }
        if (x0 < x1 && y0 < y1) {
            result.add(WorksheetUpperCrop(tile, SheetViewport(request.sheet, x0 / scale, y0 / scale, scale,
                (x1 - x0).toInt(), (y1 - y0).toInt()).checked()))
        }
    }
    return result
}

internal fun splitWorksheetUpper(bitmap: Bitmap, patch: SheetViewport, crops: List<WorksheetUpperCrop>,
    signal: CancellationSignal): List<Pair<WorksheetTileKey, SheetRaster>> {
    require(bitmap.width == patch.width && bitmap.height == patch.height && bitmap.config == Bitmap.Config.ARGB_8888)
    val pixels = ArrayList<Pair<WorksheetTileKey, SheetRaster>>(crops.size)
    try {
        for ((tile, viewport) in crops) {
            signal.throwIfCanceled()
            val x = ((viewport.x - patch.x) * patch.scale).roundToLong().toInt()
            val y = ((viewport.y - patch.y) * patch.scale).roundToLong().toInt()
            require(viewport.scale == patch.scale && viewport.sheet == patch.sheet &&
                x >= 0 && y >= 0 && x + viewport.width <= patch.width && y + viewport.height <= patch.height)
            val output = if (x == 0 && y == 0 && viewport.width == bitmap.width && viewport.height == bitmap.height)
                requireNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, false))
            else Bitmap.createBitmap(bitmap, x, y, viewport.width, viewport.height)
            pixels.add(tile.key to SheetRaster(output, viewport))
            output.prepareToDraw()
        }
        signal.throwIfCanceled()
        return pixels
    } catch (failure: Throwable) {
        pixels.forEach { it.second.bitmap.recycle() }
        throw failure
    }
}

/** Heap-side accounting for immutable published raster objects, including those
 * no longer reachable through a cache key. A publication, draw or trim is not a
 * release signal. This ledger owns no strong bitmap references. */
internal class WorksheetPublishedBorrowLedger {
    private data class Charge(val bitmap: WeakReference<Bitmap>, val bytes: Long)
    private val charges = ArrayList<Charge>()

    fun publish(rasters: Collection<SheetRaster>, charge: (SheetRaster) -> Long) {
        val seen = liveIdentities()
        for (raster in rasters) {
            if (seen.put(raster.bitmap, true) == null)
                charges.add(Charge(WeakReference(raster.bitmap), charge(raster)))
        }
    }

    private fun liveIdentities(): IdentityHashMap<Bitmap, Boolean> {
        val live = IdentityHashMap<Bitmap, Boolean>()
        val iterator = charges.iterator()
        while (iterator.hasNext()) {
            val bitmap = iterator.next().bitmap.get()
            if (bitmap == null) iterator.remove() else live[bitmap] = true
        }
        return live
    }

    fun outsideBytes(resident: Collection<SheetRaster>): Long {
        val seen = IdentityHashMap<Bitmap, Boolean>()
        for (raster in resident) seen[raster.bitmap] = true
        var bytes = 0L
        val iterator = charges.iterator()
        while (iterator.hasNext()) {
            val charge = iterator.next()
            val bitmap = charge.bitmap.get()
            if (bitmap == null) iterator.remove() else if (seen.put(bitmap, true) == null) bytes += charge.bytes
        }
        return bytes
    }
}
