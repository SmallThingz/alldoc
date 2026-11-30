package app.smallthingz.alldoc.core

/** Selection offsets are UTF-16 boundaries in the canonical document text. */
internal fun textSelectionBoundary(source: String, offset: Int): Int {
    val safe = offset.coerceIn(0, source.length)
    return if (safe > 0 && safe < source.length &&
        Character.isHighSurrogate(source[safe - 1]) && Character.isLowSurrogate(source[safe])) safe - 1 else safe
}

/** Keeps combining marks with word letters without normalizing the canonical text. */
internal fun textWordRange(source: String, offset: Int): IntRange? {
    if (source.isEmpty()) return null
    val point = textSelectionBoundary(source, offset.coerceIn(0, source.lastIndex))
    var first = point
    var last = point
    fun word(codePoint: Int): Boolean = Character.isLetterOrDigit(codePoint) || codePoint == '_'.code ||
        when (Character.getType(codePoint)) {
            Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(),
            Character.ENCLOSING_MARK.toInt() -> true
            else -> false
        }
    if (word(Character.codePointAt(source, point))) {
        while (first > 0) {
            val codePoint = Character.codePointBefore(source, first)
            if (!word(codePoint)) break
            first -= Character.charCount(codePoint)
        }
        while (last < source.length) {
            val codePoint = Character.codePointAt(source, last)
            if (!word(codePoint)) break
            last += Character.charCount(codePoint)
        }
    } else last = point + Character.charCount(Character.codePointAt(source, point))
    return first until last
}
