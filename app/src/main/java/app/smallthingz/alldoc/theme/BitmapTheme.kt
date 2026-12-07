package app.smallthingz.alldoc.theme

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.CancellationSignal
import app.smallthingz.alldoc.engine.PageRegion

// Retained for vector ink contexts.
internal const val GANTT_TASK_INK = -0xdfdfe0 // #202020

/** Flattened page pixels are already composited. All bitmap entry points preserve the input. */
@Suppress("UNUSED_PARAMETER")
object BitmapTheme {
    fun prepareContext(bitmap: Bitmap, settings: ThemeSettings, signal: CancellationSignal,
        rasterRegions: List<RasterRegion>? = null): RegionThemeContext =
        prepareContext(bitmap, settings, signal, rasterRegions, null)

    internal fun prepareContext(bitmap: Bitmap, settings: ThemeSettings, signal: CancellationSignal,
        rasterRegions: List<RasterRegion>?, backdropTrace: BackdropRegions.Trace?, inferPdfPanel: Boolean = false): RegionThemeContext {
        signal.throwIfCanceled()
        // A bounded coordinate grid carries only the same KEEP decision at every location.
        // Derive its dimensions without reading or resampling the source.
        val scale = minOf(1.0, 512.0 / maxOf(bitmap.width, bitmap.height))
        val width = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
        val columns = (width + 63) / 64
        val rows = (height + 63) / 64
        val treatments = Array(columns * rows) { PixelTheme.Tile.KEEP }
        return RegionThemeContext(settings, width, height, null, null, false, null, null, treatments, null)
    }

    /** Returns the same caller-owned bitmap after checking cancellation. */
    fun apply(bitmap: Bitmap, settings: ThemeSettings, signal: CancellationSignal, rasterRegions: List<RasterRegion>? = null,
        context: RegionThemeContext? = null, region: PageRegion? = null, shadow: Bitmap? = null, pdfCover: Boolean = false): Bitmap =
        applyChecked(bitmap, settings, signal, context, region, shadow)

    internal fun applyDiagram(bitmap: Bitmap, settings: ThemeSettings, signal: CancellationSignal,
        ganttTaskInk: Boolean): Bitmap = passThrough(bitmap, signal)

    internal fun applyCapturingExactVectorContext(bitmap: Bitmap, settings: ThemeSettings,
        signal: CancellationSignal, ganttTaskInk: Boolean = false): Pair<Bitmap, RegionThemeContext?> =
        passThrough(bitmap, signal) to null

    internal fun applyCapturingExactVectorContextForComparison(bitmap: Bitmap, settings: ThemeSettings,
        signal: CancellationSignal, parallelRows: Boolean, observer: RowWorkerObserver? = null,
        ganttTaskInk: Boolean = false): Pair<Bitmap, RegionThemeContext?> =
        passThrough(bitmap, signal) to null

    internal fun applyAdmitted(bitmap: Bitmap, settings: ThemeSettings, signal: CancellationSignal,
        rasterRegions: List<RasterRegion>?, admitted: List<Rect>): Bitmap {
        require(admitted.isNotEmpty() && admitted.all {
            it.left >= 0 && it.top >= 0 && it.right <= bitmap.width && it.bottom <= bitmap.height &&
                it.left < it.right && it.top < it.bottom
        }) { "Invalid admitted theme rectangles" }
        for (i in admitted.indices) for (j in 0 until i) {
            require(!Rect.intersects(admitted[i], admitted[j])) { "Admitted theme rectangles overlap" }
        }
        return passThrough(bitmap, signal)
    }

    internal fun applySerial(bitmap: Bitmap, settings: ThemeSettings, signal: CancellationSignal,
        rasterRegions: List<RasterRegion>? = null, context: RegionThemeContext? = null, region: PageRegion? = null,
        shadow: Bitmap? = null): Bitmap = applyChecked(bitmap, settings, signal, context, region, shadow)

    internal interface RowWorkerObserver {
        fun entered()
        fun stopped() {}
    }

    internal fun applyForComparison(bitmap: Bitmap, settings: ThemeSettings, signal: CancellationSignal,
        rasterRegions: List<RasterRegion>? = null, context: RegionThemeContext? = null, region: PageRegion? = null,
        observer: RowWorkerObserver, shadow: Bitmap? = null): Bitmap =
        applyChecked(bitmap, settings, signal, context, region, shadow)

    private fun applyChecked(bitmap: Bitmap, settings: ThemeSettings, signal: CancellationSignal,
        context: RegionThemeContext?, region: PageRegion?, shadow: Bitmap?): Bitmap {
        signal.throwIfCanceled()
        require(context == null || context.settings == settings) { "Theme context belongs to different settings" }
        require(region == null || region.width == bitmap.width && region.height == bitmap.height)
        if (settings.mode != ReadingMode.ORIGINAL) {
            require(shadow == null || shadow.config == Bitmap.Config.ALPHA_8 &&
                shadow.width == bitmap.width && shadow.height == bitmap.height) {
                "Shadow coverage must match the page"
            }
        }
        return bitmap
    }

    private fun passThrough(bitmap: Bitmap, signal: CancellationSignal): Bitmap {
        signal.throwIfCanceled()
        return bitmap
    }
}

/** Consumes one owned raster; borrowed BitmapTheme entry points above never consume it. */
internal fun themed(source: Bitmap, settings: ThemeSettings, signal: CancellationSignal, rasterRegions: List<RasterRegion>? = null,
    context: RegionThemeContext? = null, region: PageRegion? = null, shadow: Bitmap? = null,
    admitted: List<android.graphics.Rect>? = null): Bitmap {
    try {
        val result = if (admitted == null) BitmapTheme.apply(source, settings, signal, rasterRegions, context, region, shadow)
            else {
                require(context == null && region == null && shadow == null) { "Admitted pixels require whole-parent sheet context" }
                BitmapTheme.applyAdmitted(source, settings, signal, rasterRegions, admitted)
            }
        if (result !== source) source.recycle()
        return result
    } catch (failure: Throwable) { source.recycle(); throw failure }
}
