package smallthingz.ui.alldoc

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Matrix
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import smallthingz.ui.components.NativeForegroundGrain
import smallthingz.ui.controls.ControlPalette
import smallthingz.ui.graphics.ViewGrain
import smallthingz.ui.graphics.bindGrainLayer
import smallthingz.ui.controls.textSurfaceForeground
import smallthingz.ui.controls.textSurfaceRange
import smallthingz.ui.controls.srgbLuminance
import smallthingz.ui.graphics.noiseSurfaceRange
import kotlin.math.roundToInt

/** The opaque selection role owns selected ink, independently of document paper/zoom.
 * Qualify both ink and fill grain extrema with the common surface-range math. Translucent
 * custom roles retain caller ink: their unknown document underlay is not a contrast proof.
 */
fun allDocSelectionTextColor(palette: ControlPalette): Int {
    if (palette.selection ushr 24 != 255) return palette.content
    val alpha = ((palette.surfacePreset?.foregroundGrain ?: 0f) * 255f).roundToInt()
    val fill = noiseSurfaceRange(palette.selection, alpha)
    fun contrast(ink: Int): Double {
        if (ink ushr 24 != 255) return 1.0
        val range = noiseSurfaceRange(ink, alpha)
        val low = minOf(srgbLuminance((fill ushr 32).toInt()), srgbLuminance(fill.toInt()))
        val high = maxOf(srgbLuminance((fill ushr 32).toInt()), srgbLuminance(fill.toInt()))
        val inkLow = minOf(srgbLuminance((range ushr 32).toInt()), srgbLuminance(range.toInt()))
        val inkHigh = maxOf(srgbLuminance((range ushr 32).toInt()), srgbLuminance(range.toInt()))
        return when {
            inkHigh < low -> (low + .05) / (inkHigh + .05)
            inkLow > high -> (inkLow + .05) / (high + .05)
            else -> 1.0
        }
    }
    if (contrast(palette.content) >= 4.5) return palette.content
    return if (contrast(0xff000000.toInt()) >= contrast(0xffffffff.toInt()))
        0xff000000.toInt() else 0xffffffff.toInt()
}

/** App-owned selection artwork, with one painter per drawing View.
 * Document pixels, endpoint placement and hit targets stay with the reader.
 */
class AllDocSelectionHandlePainter internal constructor(
    private val overlayTextureFactory: () -> OverlayTexture
) {
    constructor() : this({ SharedOverlayTexture() })
    private val grain = NativeForegroundGrain()
    private val bounds = RectF()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rangeStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private var palette: ControlPalette? = null
    private var colorOwner: View? = null
    private var overlayOwner: View? = null
    private var overlayTexture: OverlayTexture? = null
    private var overlayBounds: OverlayBounds? = null
    private var drawingOverlay = false

    fun bind(value: ControlPalette) {
        val previous = palette
        palette = value
        grain.bind(value)
        if (previous != null && (previous.accent != value.accent || previous.content != value.content)) {
            colorOwner?.invalidate()
        }
        if (previous?.surfacePreset?.foregroundGrain != value.surfacePreset?.foregroundGrain) {
            overlayOwner?.invalidate()
        }
    }

    /** Preserve the platform drawable's alpha using the shared handle-artwork recipe. */
    fun drawArtwork(canvas: Canvas, owner: View, artwork: Drawable) =
        grain.drawHandleArtwork(canvas, owner, artwork)

    /** Grain the selection overlay with the app preset inside the caller's pane clip. */
    fun drawRangeSelection(canvas: Canvas, owner: View, bounds: RectF, density: Float,
                           paperColor: Int, selectionColor: Int) {
        fill.color = (selectionColor and 0x00ffffff) or 0x29000000
        grain.drawFilledRectArtwork(canvas, owner, bounds.left, bounds.top, bounds.right, bounds.bottom, fill)
        val saved = canvas.save()
        try {
            canvas.clipRect(bounds)
            rangeStroke.color = paperColor
            rangeStroke.strokeWidth = 4f * density
            grain.drawRoundOutlineArtwork(canvas, owner, bounds, 0f, rangeStroke)
        } finally {
            canvas.restoreToCount(saved)
        }
        rangeStroke.color = selectionColor
        rangeStroke.strokeWidth = 2f * density
        grain.drawRoundOutlineArtwork(canvas, owner, bounds, 0f, rangeStroke)
    }

    /**
     * Enter in View coordinates, before document transforms. [inkBounds] is lazy:
     * flat/pending frames draw native ink once without resolving bounds or a layer.
     * The pure [draw] callback may be replayed for disjoint ready-grain tiles; it
     * must paint only overlay ink, never document content or perform UI actions.
     */
    fun drawOverlay(canvas: Canvas, owner: View, inkBounds: () -> RectF, draw: (Canvas) -> Unit) {
        check(!drawingOverlay) { "Overlay painter is not reentrant" }
        drawingOverlay = true
        overlayOwner = owner
        try {
            val intensity = palette?.surfacePreset?.foregroundGrain ?: 0f
            if (intensity == 0f) {
                drawOverlayInk(canvas, draw)
                return
            }
            val texture = overlayTexture ?: overlayTextureFactory().also { overlayTexture = it }
            // The production adapter retains the shared readiness observer/invalidation.
            if (!texture.prepare(owner, intensity)) {
                drawOverlayInk(canvas, draw)
                return
            }
            val scratch = overlayBounds ?: OverlayBounds().also { overlayBounds = it }
            // Canvas matrix is sampled only on the ready path. Unsupported sampled parent
            // transforms retain native ink; document transforms belong inside draw().
            if (!scratch.readTransform(canvas)) {
                drawOverlayInk(canvas, draw)
                return
            }
            scratch.visible.set(inkBounds())
            val area = scratch.visible
            if (!area.left.isFinite() || !area.top.isFinite() || !area.right.isFinite() ||
                !area.bottom.isFinite() || area.isEmpty || !canvas.getClipBounds(scratch.clip)) {
                drawOverlayInk(canvas, draw)
                return
            }
            scratch.matrix.mapRect(area)
            // Two pixels in the sampled Canvas mapping, not two View units. This keeps
            // fractional native AA coverage when an admitted parent downscales the View.
            area.inset(-2f, -2f)
            scratch.mappedClip.set(scratch.clip)
            scratch.matrix.mapRect(scratch.mappedClip)
            if (!area.intersect(scratch.mappedClip) ||
                !area.left.isFinite() || !area.top.isFinite() || !area.right.isFinite() ||
                !area.bottom.isFinite() || kotlin.math.abs(area.left) > 65_536f ||
                kotlin.math.abs(area.top) > 65_536f || kotlin.math.abs(area.right) > 65_536f ||
                kotlin.math.abs(area.bottom) > 65_536f) {
                drawOverlayInk(canvas, draw)
                return
            }
            val left = kotlin.math.floor(area.left).toInt()
            val top = kotlin.math.floor(area.top).toInt()
            val right = kotlin.math.ceil(area.right).toInt()
            val bottom = kotlin.math.ceil(area.bottom).toInt()
            val width = right.toLong() - left
            val height = bottom.toLong() - top
            val columns = (width + 247L) / 248L
            val rows = (height + 247L) / 248L
            // Bound both the sampled footprint and full-callback replay count. Oversized
            // or degenerate mappings preserve native pixels without allocating a layer.
            if (width <= 0L || height <= 0L || width * height > 16_777_216L || columns * rows > 512L) {
                drawOverlayInk(canvas, draw)
                return
            }
            var y = top
            while (y < bottom) {
                val endY = minOf(y + 248, bottom)
                var x = left
                while (x < right) {
                    val endX = minOf(x + 248, right)
                    scratch.toView(scratch.core, x, y, endX, endY)
                    scratch.toView(scratch.raster, x - 2, y - 2, endX + 2, endY + 2)
                    val clip = canvas.save()
                    try {
                        // Only the exclusive pixel-aligned core owns output. Padded raster
                        // and grain bounds never enlarge that final clip or overlap its peer.
                        if (canvas.clipRect(scratch.core)) {
                            val layer = canvas.saveLayer(scratch.raster, null)
                            try {
                                drawOverlayInk(canvas, draw)
                                // The AA grain rectangle extends beyond all owned pixels.
                                // SRC_ATOP stays inside isolated ink; restore is source-over.
                                texture.draw(canvas, scratch.raster)
                            } finally { canvas.restoreToCount(layer) }
                        }
                    } finally { canvas.restoreToCount(clip) }
                    x = endX
                }
                y = endY
            }
        } finally { drawingOverlay = false }
    }

    /**
     * Rich reader text: execute the native draw exactly once, retaining every caller span.
     * Grain only the already placed selection path in View coordinates. Unlike drawOverlay,
     * this callback is never replayed: it may contain document glyphs and paragraph artwork.
     * Flat/pending/unsupported/oversized frames keep the complete native draw.
     */
    fun drawSelectedText(canvas: Canvas, owner: View, selection: Path, drawText: () -> Unit) {
        check(!drawingOverlay) { "Selection painter is not reentrant" }
        drawingOverlay = true
        overlayOwner = owner
        try {
            val intensity = palette?.surfacePreset?.foregroundGrain ?: 0f
            if (intensity == 0f || selection.isEmpty) { drawText(); return }
            val texture = overlayTexture ?: overlayTextureFactory().also { overlayTexture = it }
            if (!texture.prepare(owner, intensity)) { drawText(); return }
            val scratch = overlayBounds ?: OverlayBounds().also { overlayBounds = it }
            if (!scratch.readTransform(canvas) || !canvas.getClipBounds(scratch.clip)) { drawText(); return }
            scratch.visible.set(scratch.clip)
            scratch.mappedClip.set(scratch.visible)
            scratch.matrix.mapRect(scratch.mappedClip)
            val area = scratch.mappedClip
            val width = kotlin.math.ceil(area.right) - kotlin.math.floor(area.left)
            val height = kotlin.math.ceil(area.bottom) - kotlin.math.floor(area.top)
            if (!area.left.isFinite() || !area.top.isFinite() || !area.right.isFinite() ||
                !area.bottom.isFinite() || width <= 0f || height <= 0f ||
                width * height > 16_777_216f || kotlin.math.abs(area.left) > 65_536f ||
                kotlin.math.abs(area.top) > 65_536f || kotlin.math.abs(area.right) > 65_536f ||
                kotlin.math.abs(area.bottom) > 65_536f) { drawText(); return }
            val saved = canvas.saveLayer(scratch.visible, null)
            try {
                val contentSave = canvas.save()
                try { drawText() } finally { canvas.restoreToCount(contentSave) }
                if (canvas.clipPath(selection)) texture.draw(canvas, scratch.visible)
            } finally { canvas.restoreToCount(saved) }
        } finally { drawingOverlay = false }
    }

    private fun drawOverlayInk(canvas: Canvas, draw: (Canvas) -> Unit) {
        val saved = canvas.save()
        try { draw(canvas) } finally { canvas.restoreToCount(saved) }
    }

    private class OverlayBounds {
        val visible = RectF()
        val mappedClip = RectF()
        val core = RectF()
        val raster = RectF()
        val clip = Rect()
        val matrix = Matrix()
        private val values = FloatArray(9)
        private var scaleX = 1.0
        private var scaleY = 1.0
        private var translateX = 0.0
        private var translateY = 0.0

        @Suppress("DEPRECATION")
        fun readTransform(canvas: Canvas): Boolean {
            canvas.getMatrix(matrix)
            matrix.getValues(values)
            if (!values.all { it.isFinite() } || values[Matrix.MSKEW_X] != 0f ||
                values[Matrix.MSKEW_Y] != 0f || values[Matrix.MPERSP_0] != 0f ||
                values[Matrix.MPERSP_1] != 0f || values[Matrix.MPERSP_2] != 1f ||
                values[Matrix.MSCALE_X] !in (1f / 64f)..64f ||
                values[Matrix.MSCALE_Y] !in (1f / 64f)..64f ||
                kotlin.math.abs(values[Matrix.MTRANS_X]) > 65_536f ||
                kotlin.math.abs(values[Matrix.MTRANS_Y]) > 65_536f) return false
            scaleX = values[Matrix.MSCALE_X].toDouble()
            scaleY = values[Matrix.MSCALE_Y].toDouble()
            translateX = values[Matrix.MTRANS_X].toDouble()
            translateY = values[Matrix.MTRANS_Y].toDouble()
            return true
        }

        fun toView(out: RectF, left: Int, top: Int, right: Int, bottom: Int) {
            out.set(((left - translateX) / scaleX).toFloat(), ((top - translateY) / scaleY).toFloat(),
                ((right - translateX) / scaleX).toFloat(), ((bottom - translateY) / scaleY).toFloat())
        }
    }

    /** Instance-local readiness seam; tests never mutate shared/global shader state. */
    internal interface OverlayTexture {
        fun prepare(owner: View, intensity: Float): Boolean
        fun draw(canvas: Canvas, bounds: RectF)
    }

    internal class SharedOverlayTexture : OverlayTexture {
        private var owner: View? = null
        private var layer: ViewGrain? = null
        private val mask = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
        override fun prepare(owner: View, intensity: Float): Boolean {
            if (this.owner !== owner) { this.owner = owner; layer = null }
            layer = owner.bindGrainLayer(layer, intensity)
            return layer?.prepareGrain() == true
        }
        override fun draw(canvas: Canvas, bounds: RectF) {
            layer?.draw(canvas, bounds.left, bounds.top, bounds.right, bounds.bottom, blend = mask)
        }
    }

    /** Worksheet rings use app ink and the same shared grain, independently of page paper. */
    fun drawRing(canvas: Canvas, owner: View, x: Float, y: Float, radius: Float, innerRadius: Float) {
        val colors = checkNotNull(palette) { "Bind the app control palette before painting a selection ring" }
        circle(canvas, owner, x, y, radius, colors.accent)
        circle(canvas, owner, x, y, innerRadius,
            textSurfaceForeground(textSurfaceRange(colors.accent), colors.content))
    }

    /** Fallback for platforms without usable selection-handle artwork. */
    fun drawDot(canvas: Canvas, owner: View, x: Float, y: Float, radius: Float) {
        circle(canvas, owner, x, y, radius, checkNotNull(palette).accent)
    }

    private fun circle(canvas: Canvas, owner: View, x: Float, y: Float, radius: Float, color: Int) {
        colorOwner = owner
        fill.color = color
        canvas.drawCircle(x, y, radius, fill)
        bounds.set(x - radius, y - radius, x + radius, y + radius)
        grain.draw(canvas, owner, bounds, radius, color)
    }
}
