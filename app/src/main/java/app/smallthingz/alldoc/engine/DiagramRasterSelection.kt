package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.os.CancellationSignal
import kotlin.math.ceil
import kotlin.math.floor
import com.caverock.androidsvg.PreserveAspectRatio
import com.caverock.androidsvg.SVG

/** The selected labels describe only this bitmap; callers publish the pair together. */
internal data class DiagramSelectionRaster(val bitmap: Bitmap, val labels: PageText?)

/** Call with the SVG and actual pixel dimensions used to paint the returned raster. */
internal fun diagramLabelsForRaster(document: SVG, geometry: DiagramTextGeometry,
    width: Int, height: Int, clearedClip: LabelClipProbe? = null, mathViewport: MeasuredMathFit? = null): PageText? {
    val page = geometry.pageText ?: return null
    val transform = rasterFit(document, geometry, width, height, mathViewport) ?: return null
    if (geometry.order == DiagramTextGeometry.Order.FLOW_MATH_ORDER &&
        clearedClip?.confirms(document, geometry, width, height) != true) return null
    geometry.minVectorGap?.let { gap ->
        if (clearedClip?.confirms(document, geometry, width, height) != true &&
            !transform.clearsVectorGap(requireNotNull(geometry.viewBox), width, height, gap)) return null
    }
    fun project(bound: TextBox): TextBox? {
        val source = DiagramRect(bound.left, bound.top, bound.right, bound.bottom)
        val rect = transform.imageBounds(source) ?: return null
        return bound.copy(left = rect.left, top = rect.top, right = rect.right, bottom = rect.bottom)
    }
    val words = page.boxes.map { project(it) ?: return null }
    val glyphs = page.glyphs.map { project(it) ?: return null }
    val complete = page.complete || geometry.completeMinVectorGap?.let { gap ->
        transform.clearsVectorGap(requireNotNull(geometry.viewBox), width, height, gap)
    } == true
    return page.copy(boxes = words, glyphs = glyphs, complete = complete)
}

private fun DiagramRasterFit.clearsVectorGap(box: DiagramTextViewBox, width: Int, height: Int, gap: Double): Boolean {
    val whole = imageBounds(DiagramRect(0f, 0f, 1f, 1f)) ?: return false
    val factor = minOf(whole.width * width / box.width, whole.height * height / box.height)
    val pixels = factor * gap
    return pixels.isFinite() && pixels > 2.0
}

/** Bound before the renderer replaces the root's width/height with the target pixel size.
 * Both validated SVG headers repeat the exact viewBox extent tokens as unitless root dimensions. */
internal class MeasuredMathFit(private val document: SVG, private val owner: DiagramSvgPayload.MathViewport,
    private val width: Int, private val height: Int) {
    private val transform: DiagramRasterFit? = run {
        if (owner.requiresCompleteCss && !document.hasCompleteSimpleDocumentStyleSheet()) return@run null
        val box = owner.geometry.viewBox ?: return@run null
        val actual = document.documentViewBox ?: return@run null
        val w = document.documentWidth
        val h = document.documentHeight
        if (actual.left != box.minX || actual.top != box.minY || actual.right != actual.left + w ||
            actual.bottom != actual.top + h ||
            (document.documentPreserveAspectRatio ?: PreserveAspectRatio.LETTERBOX) != PreserveAspectRatio.LETTERBOX) return@run null
        DiagramRasterFit.forMathViewport(owner.width, owner.height, w, h, width, height, actual.left, actual.top)
    }

    fun forGeometry(doc: SVG, geometry: DiagramTextGeometry, w: Int, h: Int): DiagramRasterFit? = transform.takeIf {
        document === doc && width == w && height == h &&
            (geometry === owner.geometry || geometry === owner.geometry.classViewport?.geometry)
    }
}

private fun rasterFit(document: SVG, geometry: DiagramTextGeometry, width: Int, height: Int,
    measured: MeasuredMathFit? = null): DiagramRasterFit? {
    val box = geometry.viewBox ?: return null
    val actual = document.documentViewBox ?: return null
    if (measured != null) return measured.forGeometry(document, geometry, width, height)
    if (actual.left != box.minX || actual.top != box.minY ||
        actual.right != box.minX + box.width || actual.bottom != box.minY + box.height) return null
    val root = DiagramRasterFit.exactViewBox(box.minX, box.minY, box.width, box.height) ?: return null
    val positioning = document.documentPreserveAspectRatio ?: PreserveAspectRatio.LETTERBOX
    val alignment = positioning.alignment ?: return null
    val fit = when {
        positioning == PreserveAspectRatio.STRETCH -> DiagramAspectFit.STRETCH
        positioning.scale == PreserveAspectRatio.Scale.slice -> DiagramAspectFit.SLICE
        else -> DiagramAspectFit.MEET
    }
    val x = when (alignment) {
        PreserveAspectRatio.Alignment.xMinYMin, PreserveAspectRatio.Alignment.xMinYMid,
        PreserveAspectRatio.Alignment.xMinYMax -> 0f
        PreserveAspectRatio.Alignment.xMaxYMin, PreserveAspectRatio.Alignment.xMaxYMid,
        PreserveAspectRatio.Alignment.xMaxYMax -> 1f
        else -> .5f
    }
    val y = when (alignment) {
        PreserveAspectRatio.Alignment.xMinYMin, PreserveAspectRatio.Alignment.xMidYMin,
        PreserveAspectRatio.Alignment.xMaxYMin -> 0f
        PreserveAspectRatio.Alignment.xMinYMax, PreserveAspectRatio.Alignment.xMidYMax,
        PreserveAspectRatio.Alignment.xMaxYMax -> 1f
        else -> .5f
    }
    if (fit == DiagramAspectFit.SLICE) return null
    return DiagramRasterFit.create(root, width, height, fit, x, y)
}

/** Consumed only by the fresh selected software bitmap which reported these hard viewport clips. */
internal class LabelClipProbe private constructor(private val document: SVG, private val geometry: DiagramTextGeometry,
    private val width: Int, private val height: Int, private val signal: CancellationSignal,
    private val fit: DiagramRasterFit) : SVG.LabelClipProbe {
    private val seen = HashSet<String>()
    private var valid = true

    override fun reject() { valid = false }

    override fun inspect(owner: String, matrix: Matrix, clip: android.graphics.Rect) {
        signal.throwIfCanceled()
        if (!valid) return
        val row = geometry.viewportClip?.checks?.get(owner)
        if (row == null || !seen.add(owner)) { valid = false; return }
        val box = requireNotNull(geometry.viewBox)
        val local = floatArrayOf(0f, 0f, (row.ink.left-row.origin.x)*box.width, (row.ink.top-row.origin.y)*box.height,
            (row.ink.right-row.origin.x)*box.width, (row.ink.bottom-row.origin.y)*box.height)
        val points = floatArrayOf(row.origin.x, row.origin.y, row.ink.left, row.ink.top, row.ink.right, row.ink.bottom)
        val m = FloatArray(9).also(matrix::getValues)
        if (m[0] <= 0f || m[4] <= 0f || m[1] != 0f || m[3] != 0f || m[6] != 0f || m[7] != 0f || m[8] != 1f) { valid = false; return }
        val inner = row.local
        if (inner != null) {
            local[2] = inner.left; local[3] = inner.top
            local[4] = inner.right; local[5] = inner.bottom
        }
        matrix.mapPoints(local)
        val reserve = maxOf(width, height) / 16384f
        for (index in (if (inner == null) 0 else 2)..4 step 2) {
            val at = fit.imagePoint(DiagramPoint(box.minX + points[index]*box.width, box.minY + points[index+1]*box.height))
            if (!local[index].isFinite() || !local[index+1].isFinite() ||
                kotlin.math.abs(local[index]-at.x*width) > reserve || kotlin.math.abs(local[index+1]-at.y*height) > reserve) {
                valid = false; return
            }
        }
        valid = clip.left <= floor(local[2]-reserve) && clip.top <= floor(local[3]-reserve) &&
            clip.right >= ceil(local[4]+reserve) && clip.bottom >= ceil(local[5]+reserve)
    }

    fun confirms(doc: SVG, value: DiagramTextGeometry, w: Int, h: Int) = valid && document === doc &&
        geometry === value && width == w && height == h && seen.size == geometry.viewportClip?.checks?.size

    companion object {
        fun create(doc: SVG, geometry: DiagramTextGeometry?, width: Int, height: Int, signal: CancellationSignal,
            measured: MeasuredMathFit? = null): LabelClipProbe? {
            val candidate = geometry?.viewportClip ?: return null
            val box = geometry.viewBox ?: return null
            val fit = rasterFit(doc, geometry, width, height, measured) ?: return null
            if (geometry.minVectorGap?.let { fit.clearsVectorGap(box, width, height, it) } == true ||
                !fit.clearsVectorGap(box, width, height, candidate.gap)) return null
            return LabelClipProbe(doc, geometry, width, height, signal, fit)
        }
    }
}

/** Inspects only the already produced shadow bitmap during this one selected software raster. */
internal class ClassRasterProbe private constructor(private val rows: List<Row>, private val signal: CancellationSignal, private val timed: Boolean) : SVG.ClassShadowProbe {
    private class Row(val owner: String, val ink: RectF, var seen: Boolean = false)
    private var valid = true
    private var inspectedTexels = 0L
    private var remainingMaskBytes = 8L * 1024 * 1024
    private var scratch: java.nio.ByteBuffer? = null
    val cleared: Boolean get() = valid && rows.all { it.seen }

    private var callbackNanos = 0L
    fun report(timing: DiagramTiming?) {
        timing?.classShadowInspection(callbackNanos, 8L*1024*1024 - remainingMaskBytes, inspectedTexels, cleared)
    }

    override fun inspect(nodeId: String, alpha: Bitmap, bitmapToDevice: Matrix) {
        if (!timed) { inspectAlpha(nodeId, alpha, bitmapToDevice); return }
        val start = android.os.SystemClock.elapsedRealtimeNanos()
        try { inspectAlpha(nodeId, alpha, bitmapToDevice) }
        finally { callbackNanos += android.os.SystemClock.elapsedRealtimeNanos() - start }
    }

    private fun inspectAlpha(nodeId: String, alpha: Bitmap, bitmapToDevice: Matrix) {
        if (!valid) return
        val relevant = rows.filter { it.owner == nodeId }
        if (relevant.isEmpty()) return
        signal.throwIfCanceled()
        val inverse = Matrix()
        if (!bitmapToDevice.rectStaysRect() || !bitmapToDevice.invert(inverse) || alpha.config != Bitmap.Config.ALPHA_8) {
            valid = false
            return
        }
        val areas = ArrayList<android.graphics.Rect>(relevant.size)
        var requested = 0L
        for (row in relevant) {
            if (row.seen) { valid = false; return }
            row.seen = true
            val area = RectF(row.ink)
            // Ink can touch one extra device pixel. Bilinear bitmap sampling can draw
            // from an adjacent source texel on either side of the mapped rectangle.
            area.inset(-1f, -1f)
            inverse.mapRect(area)
            if (!area.left.isFinite() || !area.top.isFinite() || !area.right.isFinite() || !area.bottom.isFinite()) {
                valid = false
                return
            }
            val x0 = floor(area.left.toDouble() - 1).coerceIn(0.0, alpha.width.toDouble()).toInt()
            val x1 = ceil(area.right.toDouble() + 1).coerceIn(0.0, alpha.width.toDouble()).toInt()
            val y0 = floor(area.top.toDouble() - 1).coerceIn(0.0, alpha.height.toDouble()).toInt()
            val y1 = ceil(area.bottom.toDouble() + 1).coerceIn(0.0, alpha.height.toDouble()).toInt()
            if (x1 == x0 || y1 == y0) continue
            requested += (x1-x0).toLong()*(y1-y0)
            if (requested > 524_288L - inspectedTexels) { valid = false; return }
            areas.add(android.graphics.Rect(x0, y0, x1, y1))
        }
        if (areas.isEmpty()) return
        val byteCount = alpha.byteCount
        val stride = alpha.rowBytes
        if (stride < alpha.width || stride.toLong()*alpha.height != byteCount.toLong() ||
            byteCount !in 1..4*1024*1024 || byteCount > remainingMaskBytes) { valid = false; return }
        val buffer = try {
            val bytes = scratch?.takeIf { it.capacity() >= byteCount } ?: java.nio.ByteBuffer.allocate(byteCount).also { scratch = it }
            bytes.clear()
            alpha.copyPixelsToBuffer(bytes)
            bytes
        } catch (_: OutOfMemoryError) { valid = false; return }
          catch (_: IllegalStateException) { valid = false; return }
        if (buffer.position() != byteCount) { valid = false; return }
        remainingMaskBytes -= byteCount
        val bytes = buffer.array()
        for (area in areas) {
            val x0 = area.left
            val x1 = area.right
            for (y in area.top until area.bottom) {
                signal.throwIfCanceled()
                val origin = y*stride
                for (x in x0 until x1) if (bytes[origin+x] != 0.toByte()) {
                    inspectedTexels += x-x0+1
                    valid = false
                    return
                }
                inspectedTexels += x1-x0
            }
        }
    }

    companion object {
        fun create(document: SVG, classViewport: DiagramTextGeometry.ClassViewport,
            width: Int, height: Int, signal: CancellationSignal, timed: Boolean,
            measured: MeasuredMathFit? = null): ClassRasterProbe? {
            val geometry = classViewport.geometry
            val box = geometry.viewBox ?: return null
            val fit = rasterFit(document, geometry, width, height, measured) ?: return null
            if (!fit.clearsVectorGap(box, width, height, classViewport.minVectorGap)) return null
            val rows = classViewport.checks.map { check ->
                val r = fit.imageBounds(check.bounds) ?: return null
                Row(check.owner, RectF(r.left*width, r.top*height, r.right*width, r.bottom*height))
            }
            return ClassRasterProbe(rows, signal, timed)
        }
    }
}
