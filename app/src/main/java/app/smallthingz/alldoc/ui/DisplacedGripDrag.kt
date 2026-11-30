package app.smallthingz.alldoc.ui

/** Frozen at DOWN, so moving/repainting a displaced grip never feeds back into its drag. */
internal class DisplacedGripDrag private constructor(
    private val left: Float,
    private val right: Float,
    private val down: Float,
    private val anchor: Float,
) {
    fun sample(pointer: Float): Float = when {
        pointer == down -> anchor
        pointer <= left -> left
        pointer >= right -> right
        pointer < down -> left + (pointer - left) / (down - left) * (anchor - left)
        else -> anchor + (pointer - down) / (right - down) * (right - anchor)
    }

    companion object {
        fun atDown(left: Float, right: Float, down: Float, anchor: Float): DisplacedGripDrag? {
            if (!left.isFinite() || !right.isFinite() || !down.isFinite() || !anchor.isFinite() ||
                !(left < right) || !(right - left).isFinite() ||
                down <= left || down >= right || anchor <= left || anchor >= right) return null
            // At an exact-edge DOWN, stationary preservation and edge recovery conflict.
            // Retain the ordinary grab translation for that gesture instead of moving its anchor.
            return DisplacedGripDrag(left, right, down, anchor)
        }
    }
}
