package app.smallthingz.alldoc.engine

/** Optional admission is monotonic. Required work can become useful on a scale reversal. */
internal class SheetRenderAdmission<K>(private val admitted: Set<K>,
    private val obsoleteScale: (() -> Boolean)? = null) {
    @Volatile private var superseded = false

    val isRequired: Boolean get() = obsoleteScale != null

    fun isScaleObsolete(): Boolean = obsoleteScale?.invoke() == true

    /** Recheck before sending or allocating pixels; afterDecode still closes races. */
    fun isObsolete(): Boolean = superseded || isScaleObsolete()

    fun updateMissingVisible(missing: Set<K>) {
        if (missing.isNotEmpty() && missing.none { it in admitted }) superseded = true
    }

    /** Decoding has finished; rejected originals must be released before replanning. */
    fun <T> afterDecode(original: T, release: (T) -> Unit): T {
        if (superseded) {
            release(original)
            throw SheetRenderSuperseded()
        }
        return original
    }
}

internal class SheetRenderSuperseded : RuntimeException()
