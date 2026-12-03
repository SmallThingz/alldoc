package app.smallthingz.alldoc.engine

import app.smallthingz.alldoc.pdf.PageSize
import java.lang.ref.WeakReference

/** Successful saved-image decode facts; no pixels are retained and no file is read by a match. */
internal class SavedImageRaster<T : Any> private constructor(
    image: T,
    private val sourceWidth: Int,
    private val sourceHeight: Int,
    private val width: Int,
    private val height: Int,
) {
    private val image = WeakReference(image)

    fun matches(candidate: T, actualWidth: Int, actualHeight: Int, requestedWidth: Int): Boolean {
        if (image.get() !== candidate || actualWidth != width || actualHeight != height ||
            requestedWidth !in 1..PageSize.MAX_WIDTH) return false
        val target = PageSize.fit(sourceWidth, sourceHeight, minOf(requestedWidth, sourceWidth))
        return target.width == width && target.height == height
    }

    companion object {
        fun <T : Any> atCeiling(image: T, sourceWidth: Int, sourceHeight: Int,
            actualWidth: Int, actualHeight: Int): SavedImageRaster<T>? {
            val ceiling = PageSize.fit(sourceWidth, sourceHeight, minOf(PageSize.MAX_WIDTH, sourceWidth))
            if (actualWidth != ceiling.width || actualHeight != ceiling.height) return null
            return SavedImageRaster(image, sourceWidth, sourceHeight, actualWidth, actualHeight)
        }
    }
}
