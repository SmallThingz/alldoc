package app.smallthingz.alldoc.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.RectF
import android.graphics.drawable.Drawable
import androidx.core.graphics.withSave
import androidx.core.graphics.withTranslation
import app.smallthingz.alldoc.R
import android.view.View
import smallthingz.ui.alldoc.AllDocSelectionHandlePainter
import smallthingz.ui.controls.ControlPalette

/** Platform artwork projected onto the reader's existing logical selection endpoints. */
internal class ReaderSelectionGrips(context: Context, tint: Int? = null) {
    private val left: Drawable?
    private val right: Drawable?
    private val minimumTouchHalf = 24f * context.resources.displayMetrics.density
    private val viewport = RectF()
    private val dock = RectF()
    private val start = Grip()
    private val end = Grip()
    private val painter = AllDocSelectionHandlePainter()

    fun bind(palette: ControlPalette) {
        left?.setTint(palette.accent)
        right?.setTint(palette.accent)
        painter.bind(palette)
    }

    init {
        val style = context.obtainStyledAttributes(null, R.styleable.ReaderSelectionArtwork, android.R.attr.textViewStyle, 0)
        try {
            left = prepareArtwork(style.getDrawable(R.styleable.ReaderSelectionArtwork_android_textSelectHandleLeft), tint)
            right = prepareArtwork(style.getDrawable(R.styleable.ReaderSelectionArtwork_android_textSelectHandleRight), tint)
        } finally { style.recycle() }
    }

    val hasArtwork: Boolean get() = left != null && right != null

    fun setViewport(bounds: RectF, dockBounds: android.graphics.Rect? = null) {
        viewport.set(bounds)
        if (dockBounds == null) dock.setEmpty() else dock.set(dockBounds)
    }

    fun artworkHeight(endpoint: NativeReaderSelectionHandle, rtl: Boolean): Int =
        artwork(endpoint, rtl)?.bounds?.height() ?: 0

    private fun artwork(endpoint: NativeReaderSelectionHandle, rtl: Boolean): Drawable? =
        if ((endpoint == NativeReaderSelectionHandle.Start) != rtl) left else right

    fun place(endpoint: NativeReaderSelectionHandle, x: Float, y: Float, rtl: Boolean, visible: Boolean) {
        val grip = grip(endpoint)
        grip.clear()
        if (!visible || !hasArtwork || viewport.isEmpty || !x.isFinite() || !y.isFinite()) return
        // The start of an RTL run uses the same artwork as the end of an LTR run.
        val usesLeft = (endpoint == NativeReaderSelectionHandle.Start) != rtl
        val artwork = checkNotNull(artwork(endpoint, rtl))
        val width = artwork.bounds.width()
        val height = artwork.bounds.height()
        val hotspotX = if (usesLeft) (3L * width / 4).toInt() else width / 4
        val naturalX = x - hotspotX
        val anchorInView = x >= viewport.left && x <= viewport.right && y >= viewport.top && y <= viewport.bottom
        val initialX = if (anchorInView) fit(naturalX, viewport.left, viewport.right - width) else naturalX
        // Only reserve the dock on the horizontal span this handle can paint or receive touches in.
        val initialCenterX = initialX + width / 2f
        val halfWidth = maxOf(width / 2f, minimumTouchHalf)
        val halfHeight = maxOf(height / 2f, minimumTouchHalf)
        grip.clip.set(viewport)
        if (!dock.isEmpty && initialCenterX + halfWidth > dock.left && initialCenterX - halfWidth < dock.right &&
            viewport.bottom > dock.top && viewport.top < dock.bottom) {
            when {
                y <= dock.top -> {
                    grip.aboveDock = true
                    grip.clip.bottom = minOf(viewport.bottom, dock.top)
                }
                y >= dock.bottom -> grip.clip.top = maxOf(viewport.top, dock.bottom)
                x <= dock.left -> grip.clip.right = minOf(viewport.right, dock.left)
                x >= dock.right -> grip.clip.left = maxOf(viewport.left, dock.right)
                else -> return
            }
        }
        if (grip.clip.isEmpty) return
        val drawX = if (anchorInView) fit(naturalX, grip.clip.left, grip.clip.right - width) else naturalX
        val centerX = drawX + width / 2f
        val drawY = if (anchorInView) fit(y, grip.clip.top, grip.clip.bottom - height) else y
        grip.painted.set(drawX, drawY, drawX + width, drawY + height)
        if (!grip.painted.intersect(grip.clip)) {
            grip.painted.setEmpty()
            return
        }
        val centerY = drawY + height / 2f
        grip.touch.set(centerX - halfWidth, centerY - halfHeight, centerX + halfWidth, centerY + halfHeight)
        grip.touch.intersect(grip.clip)
        grip.artwork = artwork
        grip.drawX = drawX
        grip.drawY = drawY
        grip.anchorX = x
        grip.anchorY = y
        grip.fitted = drawX != naturalX || drawY != y
    }

    /** Amount of upward row travel which can recover placement lost specifically to the dock. */
    fun dockRevealDistance(endpoint: NativeReaderSelectionHandle, rowHeight: Int): Int {
        val grip = grip(endpoint)
        val artwork = grip.artwork ?: return 0
        if (!grip.aboveDock || grip.drawY >= grip.anchorY) return 0
        val achievableBottom = minOf(grip.anchorY + artwork.bounds.height(), rowHeight.toFloat())
        return kotlin.math.ceil((achievableBottom - dock.top).coerceAtLeast(0f)).toInt()
    }

    fun draw(canvas: Canvas, owner: View) {
        if (start.artwork == null && end.artwork == null) return
        canvas.withSave {
            clipRect(viewport)
            start.draw(this, owner, painter)
            end.draw(this, owner, painter)
        }
    }

    fun pick(x: Float, y: Float): NativeReaderSelectionHandle? {
        val startHit = start.touch.contains(x, y)
        val endHit = end.touch.contains(x, y)
        if (!startHit && !endHit) return null
        if (!endHit) return NativeReaderSelectionHandle.Start
        if (!startHit) return NativeReaderSelectionHandle.End
        val startDistance = start.paintedDistance(x, y)
        val endDistance = end.paintedDistance(x, y)
        return if (startDistance < endDistance || startDistance == endDistance &&
            (start.fitted || end.fitted) && start.anchorDistance(x, y) < end.anchorDistance(x, y)) {
            NativeReaderSelectionHandle.Start
        } else NativeReaderSelectionHandle.End
    }

    fun copyPaintedBounds(endpoint: NativeReaderSelectionHandle, out: RectF): Boolean {
        out.set(grip(endpoint).painted)
        return !out.isEmpty
    }

    /** Unlike clipped painted bounds, this proves the entire fitted drawable is available. */
    fun copyCompleteArtworkBounds(endpoint: NativeReaderSelectionHandle, out: RectF): Boolean {
        val grip = grip(endpoint)
        val artwork = grip.artwork ?: return false
        out.set(grip.drawX, grip.drawY, grip.drawX + artwork.bounds.width(), grip.drawY + artwork.bounds.height())
        return grip.clip.contains(out)
    }

    fun copyTouchBounds(endpoint: NativeReaderSelectionHandle, out: RectF): Boolean {
        out.set(grip(endpoint).touch)
        return !out.isEmpty
    }

    fun clear() {
        start.clear()
        end.clear()
        viewport.setEmpty()
    }

    private fun grip(endpoint: NativeReaderSelectionHandle) = if (endpoint == NativeReaderSelectionHandle.Start) start else end

    // Keeping intrinsic size can require allowing either edge to overflow a very small viewport.
    private fun fit(value: Float, near: Float, far: Float) = value.coerceIn(minOf(near, far), maxOf(near, far))

    private class Grip {
        val clip = RectF()
        val painted = RectF()
        val touch = RectF()
        var artwork: Drawable? = null
        var drawX = 0f
        var drawY = 0f
        var anchorX = 0f
        var anchorY = 0f
        var aboveDock = false
        var fitted = false

        fun draw(canvas: Canvas, owner: View, painter: AllDocSelectionHandlePainter) {
            val image = artwork ?: return
            canvas.withSave {
                clipRect(clip)
                withTranslation(drawX, drawY) { painter.drawArtwork(this, owner, image) }
            }
        }

        fun clear() {
            aboveDock = false
            artwork = null
            painted.setEmpty()
            touch.setEmpty()
        }

        fun paintedDistance(x: Float, y: Float) = distance(x, y,
            (painted.left.toDouble() + painted.right) / 2, (painted.top.toDouble() + painted.bottom) / 2)

        fun anchorDistance(x: Float, y: Float) = distance(x, y, anchorX.toDouble(), anchorY.toDouble())

        private fun distance(x: Float, y: Float, centerX: Double, centerY: Double): Double {
            val dx = x - centerX
            val dy = y - centerY
            return dx * dx + dy * dy
        }
    }
}

private fun prepareArtwork(source: Drawable?, tint: Int?): Drawable? {
    if (source == null || source.intrinsicWidth <= 0 || source.intrinsicHeight <= 0) return null
    return source.mutate().apply {
        setBounds(0, 0, intrinsicWidth, intrinsicHeight)
        if (tint != null) setTint(tint)
    }
}
