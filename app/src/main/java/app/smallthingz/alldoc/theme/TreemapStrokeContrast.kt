package app.smallthingz.alldoc.theme

/** Neutral source paint for a certified opaque leaf stroke between identical stock colors. */
internal fun treemapAdaptiveStroke(theme: PixelTheme, stroke: Int): Int? {
    val section = DocumentColors.blend(-1, stroke, 153) // AndroidSVG rounds .6 * 255.
    val leaf = DocumentColors.blend(section, stroke, 77) // AndroidSVG rounds .3 * 255.
    val mappedStroke = theme.color(stroke)
    val mappedLeaf = theme.color(leaf)
    val mappedSection = theme.color(section)
    fun clears(color: Int) = DocumentColors.contrast(color, mappedLeaf) >= 3.0 &&
        DocumentColors.contrast(color, mappedSection) >= 3.0
    if (clears(mappedStroke)) return null
    // Leave a small full-coverage margin for compositing quantization.
    val lighterSide = maxOf(DocumentColors.luminance(mappedLeaf), DocumentColors.luminance(mappedSection))
    fun gray(level: Int) = 0xff000000.toInt() or (level * 0x010101)
    fun clearsOnLightSide(level: Int): Boolean {
        val color = theme.color(gray(level))
        return DocumentColors.luminance(color) >= lighterSide &&
            DocumentColors.contrast(color, mappedLeaf) >= 3.1 && DocumentColors.contrast(color, mappedSection) >= 3.1
    }
    if (!clearsOnLightSide(0)) return null
    var low = 0
    var high = 255
    while (low < high) {
        val middle = (low + high + 1) / 2
        if (clearsOnLightSide(middle)) low = middle else high = middle - 1
    }
    return gray(low)
}
