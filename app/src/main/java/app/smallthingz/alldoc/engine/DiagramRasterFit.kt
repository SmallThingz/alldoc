package app.smallthingz.alldoc.engine

/** Coordinates are bound to one raster, and y increases downward in all three spaces. */
internal data class DiagramPoint(val x: Float, val y: Float)
internal data class DiagramRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    init {
        require(left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() &&
            right > left && bottom > top && (right - left).isFinite() && (bottom - top).isFinite())
    }
    val width get() = right - left
    val height get() = bottom - top
    fun contains(point: DiagramPoint): Boolean = point.x in left..right && point.y in top..bottom
}
internal enum class DiagramAspectFit { MEET, SLICE, STRETCH }

internal class DiagramRasterFit private constructor(
    private val root: DiagramTextViewBox,
    private val scaleX: Float,
    private val scaleY: Float,
    private val offsetX: Float,
    private val offsetY: Float,
    private val relativeExtentUncertainty: Double = 0.0,
) {
    /** Map an actual (unnormalized) SVG root coordinate to the raster. Clipping happens at presentation. */
    fun imagePoint(point: DiagramPoint) = DiagramPoint(
        ((point.x - root.minX) / root.width) * scaleX + offsetX,
        ((point.y - root.minY) / root.height) * scaleY + offsetY,
    )

    fun conservativeVectorScale(scale: Float): Double = scale / (1.0 + relativeExtentUncertainty)

    /** Map a display hit to the native sidecar's normalized root. Empty letterbox and outside hits miss. */
    fun hit(point: DiagramPoint, image: DiagramRect): DiagramPoint? {
        if (!image.contains(point)) return null
        val x = ((point.x - image.left) / image.width - offsetX) / scaleX
        val y = ((point.y - image.top) / image.height - offsetY) / scaleY
        return if (x in 0f..1f && y in 0f..1f) DiagramPoint(x, y) else null
    }

    /** Map a sidecar rectangle to visible normalized image bounds. Fully cropped marks have no box. */
    fun imageBounds(bounds: DiagramRect): DiagramRect? {
        val left = (bounds.left * scaleX + offsetX).coerceIn(0f, 1f)
        val top = (bounds.top * scaleY + offsetY).coerceIn(0f, 1f)
        val right = (bounds.right * scaleX + offsetX).coerceIn(0f, 1f)
        val bottom = (bounds.bottom * scaleY + offsetY).coerceIn(0f, 1f)
        return if (left < right && top < bottom) DiagramRect(left, top, right, bottom) else null
    }

    fun displayBounds(bounds: DiagramRect, image: DiagramRect): DiagramRect? = imageBounds(bounds)?.let {
        DiagramRect(image.left + it.left * image.width, image.top + it.top * image.height,
            image.left + it.right * image.width, image.top + it.bottom * image.height)
    }

    companion object {
        /** Keep the measured extents when SVG endpoint rounding has a bounded effect on the fit. */
        fun forViewBox(root: DiagramTextViewBox, right: Float, bottom: Float, pixelWidth: Int, pixelHeight: Int,
            fit: DiagramAspectFit, alignX: Float = .5f, alignY: Float = .5f): DiagramRasterFit? {
            if (fit == DiagramAspectFit.SLICE || !right.isFinite() || !bottom.isFinite() ||
                right <= root.minX || bottom <= root.minY ||
                right != root.minX + root.width || bottom != root.minY + root.height) return null
            val uncertainty = maxOf(endpointUncertainty(root.minX, root.width, right),
                endpointUncertainty(root.minY, root.height, bottom))
            // Extent and meet scale can move in the same direction. With relative extent
            // uncertainty u, the combined displacement is bounded by 2u/(1-u) raster lengths.
            // Compare the bound with one eighth of a pixel without dividing by 1-u.
            if (uncertainty * (16.0 * maxOf(pixelWidth, pixelHeight) + 1.0) > 1.0) return null
            return create(root, pixelWidth, pixelHeight, fit, alignX, alignY, uncertainty)
        }

        private fun endpointUncertainty(origin: Float, extent: Float, end: Float): Double {
            if (origin + Math.nextDown(extent) != end && origin + Math.nextUp(extent) != end) return 0.0
            // Two extents that round to the same endpoint can differ by at most one endpoint ULP.
            return Math.ulp(end).toDouble() / extent
        }

        /** A rounded endpoint cannot recover an SVG extent which the painter used directly. */
        fun exactViewBox(minX: Float, minY: Float, width: Float, height: Float): DiagramRect? {
            val right = minX + width
            val bottom = minY + height
            if (right - minX != width || bottom - minY != height) return null
            return try { DiagramRect(minX, minY, right, bottom) } catch (_: IllegalArgumentException) { null }
        }

        /** Native bounds are normalized in measured units. AndroidSVG paints the same root tokens
         * with its own Float parser; keep its letterbox and map native units into that actual fit. */
        fun forMathViewport(measuredWidth: Double, measuredHeight: Double, paintedWidth: Float, paintedHeight: Float,
            pixelWidth: Int, pixelHeight: Int, minX: Float = 0f, minY: Float = 0f): DiagramRasterFit? {
            val painted = exactViewBox(minX, minY, paintedWidth, paintedHeight) ?: return null
            val measured = exactViewBox(minX, minY, measuredWidth.toFloat(), measuredHeight.toFloat()) ?: return null
            val fit = create(painted, pixelWidth, pixelHeight, DiagramAspectFit.MEET, .5f, .5f)
            val x = (fit.scaleX * (measuredWidth / paintedWidth)).toFloat()
            val y = (fit.scaleY * (measuredHeight / paintedHeight)).toFloat()
            if (!x.isFinite() || !y.isFinite() || x <= 0f || y <= 0f) return null
            return DiagramRasterFit(DiagramTextViewBox(measured.left, measured.top, measured.width, measured.height),
                x, y, fit.offsetX, fit.offsetY)
        }

        fun create(root: DiagramRect, pixelWidth: Int, pixelHeight: Int,
            fit: DiagramAspectFit, alignX: Float = .5f, alignY: Float = .5f): DiagramRasterFit =
            create(DiagramTextViewBox(root.left, root.top, root.width, root.height), pixelWidth, pixelHeight, fit, alignX, alignY)

        private fun create(root: DiagramTextViewBox, pixelWidth: Int, pixelHeight: Int,
            fit: DiagramAspectFit, alignX: Float, alignY: Float, uncertainty: Double = 0.0): DiagramRasterFit {
            require(pixelWidth > 0 && pixelHeight > 0 && alignX in 0f..1f && alignY in 0f..1f)
            if (fit == DiagramAspectFit.STRETCH) return DiagramRasterFit(root, 1f, 1f, 0f, 0f, uncertainty)
            val x = pixelWidth / root.width
            val y = pixelHeight / root.height
            val scale = if (fit == DiagramAspectFit.SLICE) maxOf(x, y) else minOf(x, y)
            val scaleX = root.width * scale / pixelWidth
            val scaleY = root.height * scale / pixelHeight
            val offsetX = (1f - scaleX) * alignX
            val offsetY = (1f - scaleY) * alignY
            require(scaleX.isFinite() && scaleX > 0f && scaleY.isFinite() && scaleY > 0f)
            return DiagramRasterFit(root, scaleX, scaleY, offsetX, offsetY, uncertainty)
        }
    }
}
