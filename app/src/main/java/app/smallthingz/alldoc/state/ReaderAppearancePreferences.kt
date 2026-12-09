package app.smallthingz.alldoc.state

import android.content.SharedPreferences
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings

/** One read-only global-default snapshot on the caller's existing state/open worker.
 * Not a per-document database record and never another application's preferences. */
internal object ReaderAppearancePreferences {
    fun read(open: () -> SharedPreferences): ThemeSettings = runCatching {
        // One platform snapshot, not separate getters that can straddle a write.
        val saved = open().all
        fun string(key: String, fallback: String) = if (saved.containsKey(key)) saved[key] as String else fallback
        fun integer(key: String, fallback: Int) = if (saved.containsKey(key)) saved[key] as Int else fallback
        fun boolean(key: String, fallback: Boolean) = if (saved.containsKey(key)) saved[key] as Boolean else fallback
        val mode = ReadingMode.valueOf(string("mode", "SYSTEM"))
        val hasSavedAppearance = arrayOf("mode", "imageTreatment", "paperRoughness", "paper", "tint").any(saved::containsKey)
        // Older preferences without a roughness key mean zero, not the new-value default.
        val roughness = integer("paperRoughness", if (hasSavedAppearance) 0 else 20)
        ThemeSettings(mode,
            when {
                saved.containsKey("imageTreatment") -> ImageTreatment.valueOf(string("imageTreatment", "AUTO"))
                else -> ImageTreatment.AUTO
            }, roughness,
            boolean("paper", mode == ReadingMode.SEPIA),
            boolean("tint", mode == ReadingMode.SEPIA)).normalized()
    }.getOrDefault(ThemeSettings(ReadingMode.SYSTEM, paperRoughness = 0))

    // Versioned, fixed-width JNI value; stable persisted mode ordinals, not menu order.
    fun encode(value: ThemeSettings, paperGrainQualified: Boolean): IntArray = value.normalized().let {
        intArrayOf(1, it.mode.ordinal, if (paperGrainQualified) it.paperRoughness else 0, if (it.paper) 1 else 0,
            if (it.tint) 1 else 0, it.imageTreatment.code)
    }
}
