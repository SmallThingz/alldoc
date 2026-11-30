package app.smallthingz.alldoc.engine

import java.util.regex.Pattern

/** Unicode extended grapheme boundaries in UTF-16 coordinates, prepared once on a text worker. */
internal class TextGraphemes(text: String) {
    val boundaries: IntArray = run {
        val values = IntArray(text.length + 1)
        var count = 1
        if (text.all { it <= '\u007f' }) {
            // ASCII has one boundary per character except the atomic CRLF pair.
            // Any non-ASCII source keeps the existing Unicode grapheme matcher.
            var end = 0
            while (end < text.length) {
                end++
                if (text[end - 1] == '\r' && end < text.length && text[end] == '\n') end++
                values[count++] = end
            }
        } else {
            val matcher = pattern.matcher(text)
            while (matcher.find()) values[count++] = matcher.end()
        }
        values.copyOf(count)
    }

    fun floor(offset: Int): Int {
        val index = boundaries.binarySearch(offset)
        return if (index >= 0) boundaries[index] else boundaries[(-index - 2).coerceAtLeast(0)]
    }

    fun ceiling(offset: Int): Int {
        val index = boundaries.binarySearch(offset)
        return if (index >= 0) boundaries[index] else boundaries[(-index - 1).coerceAtMost(boundaries.lastIndex)]
    }

    companion object {
        private val pattern: Pattern = Pattern.compile("\\X")

        /** Index-only prefix; the full probe remains the matcher's Unicode context. */
        fun pageBoundaries(text: String, target: Int): IntArray {
            require(target in 0..text.length)
            if (target == 0) return intArrayOf(0)
            // At most target clusters can end before or at the first boundary >= target.
            val values = IntArray(target + 1)
            var count = 1
            if (text.all { it <= '\u007f' }) {
                var end = 0
                while (end < target) {
                    end++
                    if (text[end - 1] == '\r' && end < text.length && text[end] == '\n') end++
                    values[count++] = end
                }
            } else {
                val matcher = pattern.matcher(text)
                while (matcher.find()) {
                    val end = matcher.end()
                    values[count++] = end
                    if (end >= target) break
                }
            }
            return values.copyOf(count)
        }
    }
}
