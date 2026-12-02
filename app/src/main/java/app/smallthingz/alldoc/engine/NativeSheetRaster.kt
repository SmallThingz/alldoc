package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.CancellationSignal
import java.io.Closeable
import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.theme.ThemeSettings

/** An owned patch. Tiled replies keep the validated bytes through the reader's publication guard. */
internal sealed interface WorksheetPatchPixels : Closeable {
    class Full(val bitmap: Bitmap) : WorksheetPatchPixels {
        override fun close() = bitmap.recycle()
    }

    interface RawTiles : WorksheetPatchPixels {
        /** Pass the ordered tile images to the consumer, then transfer ownership on success. */
        fun <T> copyTiles(consume: (List<Bitmap>) -> T): T
    }
}

/** Only this explicit promise permits retaining a callback reference until render returns.
 * RETURNED_UNCHANGED means that successful return owns this exact bitmap, with its original
 * pixels unchanged. Region metadata is still callback-borrowed and must be snapshotted there.
 * A throw transfers nothing. All existing providers default to CALLBACK_ONLY. */
internal enum class SheetOriginalLifetime { CALLBACK_ONLY, RETURNED_UNCHANGED }

/** Borrowed from a retained session; the callback may use original pixels only until it returns. */
internal interface NativeSheetRaster {
    /** False directs optional covers to the existing deferred ORIGINAL-preview path. */
    fun supportsOriginalSheetCapture(settings: ThemeSettings): Boolean = true
    fun renderSheetWithOriginal(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal,
        admitted: List<Rect>?, onOriginal: ((Bitmap, List<RasterRegion>?) -> Unit)?,
        admission: SheetRenderAdmission<*>? = null): Bitmap

    /** Compatibility bridge: an old callback cannot imply ownership, even by object identity. */
    fun renderSheetWithOriginalLifetime(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal,
        admitted: List<Rect>?, onOriginal: ((Bitmap, List<RasterRegion>?, SheetOriginalLifetime) -> Unit)?,
        admission: SheetRenderAdmission<*>? = null): Bitmap =
        renderSheetWithOriginal(viewport, settings, signal, admitted,
            onOriginal?.let { capture -> { bitmap, regions ->
                capture(bitmap, regions, SheetOriginalLifetime.CALLBACK_ONLY)
            } }, admission)

    /** Null means this provider did no work. A PNG reply returns a full bitmap. */
    fun renderSheetPatch(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal,
        crops: List<Rect>, admission: SheetRenderAdmission<*>?): WorksheetPatchPixels? = null
}

/** A wrapper can expose this provider while its delegate has no native worksheet renderer. */
internal interface NativeSheetRasterSource {
    val nativeSheetRaster: NativeSheetRaster?
}

internal val DocumentSession.nativeSheetRaster: NativeSheetRaster?
    get() = (this as? NativeSheetRasterSource)?.nativeSheetRaster
