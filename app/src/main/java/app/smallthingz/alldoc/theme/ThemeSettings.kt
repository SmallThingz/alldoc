package app.smallthingz.alldoc.theme

/** Document treatment; independent of the surrounding app theme. */
// Persisted codes 0–4 and the API name ADAPTIVE remain unchanged.
enum class ReadingMode { ORIGINAL, ADAPTIVE, SEPIA, HIGH_CONTRAST, INVERT, ADAPTIVE_LIGHT, SYSTEM }

/** Stable persisted image-treatment codes. */
enum class ImageTreatment(val code: Int) {
    AUTO(2), KEEP(1), DIM(3), RECOLOR(0);

    companion object {
        fun fromCode(code: Int) = entries.firstOrNull { it.code == code } ?: AUTO
    }
}

data class ThemeSettings(
    val mode: ReadingMode = ReadingMode.SYSTEM,
    val imageTreatment: ImageTreatment = ImageTreatment.AUTO,
    val paperRoughness: Int = 20,
    val paper: Boolean = mode == ReadingMode.SEPIA,
    val tint: Boolean = mode == ReadingMode.SEPIA,
) {
    fun normalized(): ThemeSettings {
        val readingMode = if (mode == ReadingMode.SEPIA) ReadingMode.ADAPTIVE_LIGHT else mode
        val roughness = paperRoughness.coerceIn(0, 100)
        return if (readingMode == mode && roughness == paperRoughness) this
        else copy(mode = readingMode, paperRoughness = roughness)
    }

    val preserveImages: Boolean get() = imageTreatment != ImageTreatment.RECOLOR
    val allowsModifiers: Boolean get() = mode != ReadingMode.ORIGINAL && mode != ReadingMode.INVERT && mode != ReadingMode.HIGH_CONTRAST
    fun resolved(dark: Boolean): ThemeSettings {
        val value = normalized()
        return if (value.mode == ReadingMode.SYSTEM)
            value.copy(mode = if (dark) ReadingMode.ADAPTIVE else ReadingMode.ADAPTIVE_LIGHT) else value
    }
}
