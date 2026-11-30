package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.os.CancellationSignal

/** Raster diagnostics preserve the enclosing session's ownership and return caller-owned bitmaps. */
internal interface OfficeRasterDiagnostics {
    fun pageShadow(index: Int, bitmap: Bitmap, signal: CancellationSignal): Bitmap?
    fun renderRegionRaster(index: Int, region: PageRegion, signal: CancellationSignal,
        withShadow: Boolean): OfficeSession.RegionRaster?
}
