package app.smallthingz.alldoc.theme

import java.util.Collections

/** Preview of the semantic paper, link and body colors used by document renderers. */
internal object ReadingModeSamples {
    data class Colors(val background: Int, val foreground: Int, val body: Int)

    private val systemLight = ThemeSettings(ReadingMode.SYSTEM).resolved(false).mode
    private val systemDark = ThemeSettings(ReadingMode.SYSTEM).resolved(true).mode
    private val samples = Array(4) { flags ->
        arrayOfNulls<Colors>(ReadingMode.entries.size).apply {
            for (mode in ReadingMode.entries) {
                if (mode == ReadingMode.SYSTEM) continue
                val palette = DocumentColors.palette(ThemeSettings(mode, paper = flags and 1 != 0,
                    tint = flags and 2 != 0))
                this[mode.ordinal] = Colors(palette.background, palette.link, palette.foreground)
            }
        }
    }

    private val bodyInks = Array(8) { flags ->
        Collections.unmodifiableMap(ReadingMode.entries.associate { mode ->
            mode.name to colors(mode, flags and 4 != 0, flags and 1 != 0, flags and 2 != 0).body
        })
    }

    /** Stable IDs and immutable cached maps are shared by Settings and reader Appearance. */
    fun bodyInkById(dark: Boolean, paper: Boolean, tint: Boolean): Map<String, Int> =
        bodyInks[(if (dark) 4 else 0) + (if (paper) 1 else 0) + (if (tint) 2 else 0)]

    /** Fixed combinations are cached; live modifier binding allocates no kernels or arrays. */
    fun colors(mode: ReadingMode, dark: Boolean, paper: Boolean = mode == ReadingMode.SEPIA,
        tint: Boolean = mode == ReadingMode.SEPIA): Colors {
        val resolved = if (mode == ReadingMode.SYSTEM) {
            if (dark) systemDark else systemLight
        } else mode
        val flags = (if (paper) 1 else 0) or (if (tint) 2 else 0)
        return requireNotNull(samples[flags][resolved.ordinal])
    }
}
