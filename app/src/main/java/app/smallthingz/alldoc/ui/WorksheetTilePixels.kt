package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.CancellationSignal
import app.smallthingz.alldoc.engine.SheetViewport
import kotlin.math.abs
import kotlin.math.round

/** Verify grid coordinates before either raw row copies or bitmap crops use them. */
internal fun worksheetTileCrops(viewport: SheetViewport, tiles: List<WorksheetTile>, signal: CancellationSignal): List<Rect> =
    buildList(tiles.size) {
        forEachWorksheetTileCrop(viewport, tiles, signal) { tile, x, y ->
            add(Rect(x, y, x + tile.viewport.width, y + tile.viewport.height))
        }
    }

private inline fun forEachWorksheetTileCrop(viewport: SheetViewport, tiles: List<WorksheetTile>,
    signal: CancellationSignal, crop: (WorksheetTile, Int, Int) -> Unit) {
    viewport.checked()
    require(tiles.isNotEmpty()) { "No worksheet tiles in patch" }
    val patchLeft = alignedPixel(viewport.x, viewport.scale)
    val patchTop = alignedPixel(viewport.y, viewport.scale)
    require(patchLeft % WORKSHEET_TILE_EDGE == 0L && patchTop % WORKSHEET_TILE_EDGE == 0L) {
        "Worksheet patch is not tile aligned"
    }
    val seen = HashSet<WorksheetTileKey>()
    for (tile in tiles) {
        signal.throwIfCanceled()
        val geometry = tile.viewport.checked()
        require(tile.key.sheet == viewport.sheet && geometry.sheet == viewport.sheet &&
            tile.key.scale == viewport.scale && geometry.scale == viewport.scale &&
            tile.key.gridX >= 0 && tile.key.gridY >= 0 &&
            tile.key.gridX <= Long.MAX_VALUE / WORKSHEET_TILE_EDGE &&
            tile.key.gridY <= Long.MAX_VALUE / WORKSHEET_TILE_EDGE &&
            tile.pixelLeft == tile.key.gridX * WORKSHEET_TILE_EDGE &&
            tile.pixelTop == tile.key.gridY * WORKSHEET_TILE_EDGE &&
            alignedPixel(geometry.x, geometry.scale) == tile.pixelLeft &&
            alignedPixel(geometry.y, geometry.scale) == tile.pixelTop &&
            geometry.width <= WORKSHEET_TILE_EDGE && geometry.height <= WORKSHEET_TILE_EDGE &&
            seen.add(tile.key)) { "Invalid worksheet tile metadata" }
        val x = tile.pixelLeft - patchLeft
        val y = tile.pixelTop - patchTop
        require(x >= 0 && y >= 0 && x + geometry.width <= viewport.width &&
            y + geometry.height <= viewport.height) { "Worksheet tile exceeds patch" }
        crop(tile, x.toInt(), y.toInt())
    }
}

private fun alignedPixel(coordinate: Double, scale: Double): Long {
    val pixel = coordinate * scale
    val nearest = round(pixel)
    require(pixel.isFinite() && abs(pixel - nearest) <= maxOf(1e-7, Math.ulp(pixel) * 2)) {
        "Worksheet patch is not pixel aligned"
    }
    return nearest.toLong()
}

/** Crops a themed native patch without resampling. The caller retains ownership of the source. */
internal fun splitWorksheetPatch(
    bitmap: Bitmap,
    viewport: SheetViewport,
    tiles: List<WorksheetTile>,
    signal: CancellationSignal,
): List<Pair<WorksheetTile, Bitmap>> {
    traceReaderStage("AllDoc.sheet.splitTiles") {
        signal.throwIfCanceled()
        viewport.checked()
        require(!bitmap.isRecycled && bitmap.config != Bitmap.Config.HARDWARE &&
            bitmap.width == viewport.width && bitmap.height == viewport.height && tiles.isNotEmpty()) {
            "Invalid worksheet patch bitmap"
        }

        val result = ArrayList<Pair<WorksheetTile, Bitmap>>(tiles.size)
        try {
            forEachWorksheetTileCrop(viewport, tiles, signal) { tile, x, y ->
                val geometry = tile.viewport
                val whole = x == 0 && y == 0 && geometry.width == bitmap.width && geometry.height == bitmap.height
                val output = if (whole && tiles.size == 1) bitmap else if (whole) {
                    requireNotNull(bitmap.copy(requireNotNull(bitmap.config), false))
                } else Bitmap.createBitmap(bitmap, x, y, geometry.width, geometry.height)
                result.add(tile to output)
                output.prepareToDraw()
            }
            signal.throwIfCanceled()
            return result
        } catch (failure: Throwable) {
            result.forEach { (_, created) -> if (created !== bitmap && !created.isRecycled) created.recycle() }
            throw failure
        }
    }
}
