package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import java.io.Closeable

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
