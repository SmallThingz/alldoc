package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.os.CancellationSignal
import android.os.OperationCanceledException
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.theme.BitmapTheme
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import org.junit.Assert.*
import org.junit.Test

class WorksheetTilePixelsTest {
    @Test fun themedPatchCropsExactlyAcrossClassificationAndPictureColors() {
        val original = Bitmap.createBitmap(1024, 1024, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(1024 * 1024) { index ->
            val x = index % 1024
            val y = index / 1024
            val block = (x / 64 + y / 64) % 4
            when (block) {
                0 -> Color.WHITE
                1 -> if ((x + y) % 9 == 0) Color.BLACK else Color.WHITE
                2 -> Color.rgb(x % 256, y % 256, (x + y) % 256)
                else -> Color.argb(128 + (x % 128), 30, y % 256, 150)
            }
        }
        original.setPixels(pixels, 0, 1024, 0, 0, 1024, 1024)
        val signal = CancellationSignal()
        val themed = BitmapTheme.apply(original, ThemeSettings(ReadingMode.ADAPTIVE, ImageTreatment.AUTO), signal)
        val viewport = SheetViewport(0, 0.0, 0.0, 1.0, 1024, 1024)
        val tiles = planWorksheetTiles(viewport, 1024.0, 1024.0).visible
        val outputs = splitWorksheetPatch(themed, viewport, tiles, signal)
        assertEquals(4, outputs.size)
        for ((tile, cropped) in outputs) {
            assertNotSame(themed, cropped)
            val width = tile.viewport.width
            val height = tile.viewport.height
            val expected = IntArray(width * height)
            val actual = IntArray(width * height)
            themed.getPixels(expected, 0, width, tile.pixelLeft.toInt(), tile.pixelTop.toInt(), width, height)
            cropped.getPixels(actual, 0, width, 0, 0, width, height)
            assertArrayEquals(expected, actual)
            cropped.recycle()
        }
        assertFalse(themed.isRecycled)
        if (themed !== original) themed.recycle()
        original.recycle()
    }

    @Test fun wholeTileAliasesSourceAndCancellationNeverRecyclesIt() {
        val viewport = SheetViewport(1, 0.0, 0.0, 1.0, 512, 512)
        val tile = planWorksheetTiles(viewport, 512.0, 512.0).visible.single()
        val bitmap = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        assertSame(bitmap, splitWorksheetPatch(bitmap, viewport, listOf(tile), CancellationSignal()).single().second)
        val cancelled = CancellationSignal().apply { cancel() }
        try {
            splitWorksheetPatch(bitmap, viewport, listOf(tile), cancelled)
            fail("cancelled split succeeded")
        } catch (_: OperationCanceledException) { }
        assertFalse(bitmap.isRecycled)
        bitmap.recycle()
    }

    @Test fun invalidLaterTileAndUnalignedPatchLeaveSourceIntact() {
        val viewport = SheetViewport(0, 0.0, 0.0, 1.0, 1024, 512)
        val bitmap = Bitmap.createBitmap(1024, 512, Bitmap.Config.ARGB_8888)
        val tiles = planWorksheetTiles(viewport, 1024.0, 512.0).visible
        val invalid = tiles[1].copy(pixelLeft = 1024)
        try {
            splitWorksheetPatch(bitmap, viewport, listOf(tiles[0], invalid), CancellationSignal())
            fail("invalid tile succeeded")
        } catch (_: IllegalArgumentException) { }
        val outside = planWorksheetTiles(viewport.copy(x = 1024.0, width = 512), 2048.0, 512.0).visible.single()
        try {
            splitWorksheetPatch(bitmap, viewport, listOf(tiles[0], outside), CancellationSignal())
            fail("out-of-bounds tile succeeded")
        } catch (_: IllegalArgumentException) { }
        try {
            splitWorksheetPatch(bitmap, viewport.copy(x = .25), tiles, CancellationSignal())
            fail("unaligned patch succeeded")
        } catch (_: IllegalArgumentException) { }
        assertFalse(bitmap.isRecycled)
        bitmap.recycle()
    }

    @Test fun largeFractionalCoordinatesUseGridPixelsWithoutOffByOne() {
        val request = SheetViewport(0, 999999000.125, 999999000.25, 7.3, 512, 512)
        val tile = planWorksheetTiles(request, 1e9, 1e9).visible.first()
        val bitmap = Bitmap.createBitmap(tile.viewport.width, tile.viewport.height, Bitmap.Config.ARGB_8888)
        assertSame(bitmap, splitWorksheetPatch(bitmap, tile.viewport, listOf(tile), CancellationSignal()).single().second)
        bitmap.recycle()
    }
}
