package app.smallthingz.alldoc.state

import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import java.io.IOException

/** App chrome is independent of each document's saved color treatment. */
enum class AppTheme {
    SYSTEM, LIGHT, DARK;

    fun isDark(systemDark: Boolean): Boolean = when (this) {
        SYSTEM -> systemDark
        LIGHT -> false
        DARK -> true
    }
}

data class AppAppearance(
    val theme: AppTheme = AppTheme.SYSTEM,
    val paper: Boolean = true,
    val tint: Boolean = true,
)

/** Called by the state worker; constructing this object performs no disk access. */
class AppAppearanceStore(context: Context) {
    private val context = context.applicationContext

    private fun preferences(): SharedPreferences {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Appearance storage requires a worker" }
        return context.getSharedPreferences("app-appearance", Context.MODE_PRIVATE)
    }

    /** Compatibility callers read the theme without discarding independent modifiers. */
    fun read(): AppTheme = readAppearance().theme

    fun readAppearance(): AppAppearance {
        val preferences = preferences()
        return synchronized(storageLock) {
            val previous = stored(preferences)
            val current = if (previous.theme == "AMOLED") previous.copy(theme = AppTheme.DARK.name) else previous
            if (current != previous) persist(preferences, current, previous)
            current.appearance()
        }
    }

    /** Failure reconciliation observes the current map without retrying a legacy migration. */
    internal fun currentAppearance(): AppAppearance {
        val preferences = preferences()
        return synchronized(storageLock) { stored(preferences).appearance() }
    }

    /** Compatibility theme writes change only that field of the latest stored snapshot. */
    fun write(theme: AppTheme) { updateAppearance { it.copy(theme = theme) } }
    fun writeAppearance(value: AppAppearance) { updateAppearance { value } }

    /** Read/modify/commit is one operation across reader, editor and capability owners. */
    fun updateAppearance(transform: (AppAppearance) -> AppAppearance): AppAppearance {
        val preferences = preferences()
        return synchronized(storageLock) {
            val previous = stored(preferences)
            val value = transform(previous.appearance())
            persist(preferences, StoredAppearance(value.theme.name, value.paper, value.tint), previous)
            value
        }
    }

    private data class StoredAppearance(val theme: String?, val paper: Boolean?, val tint: Boolean?) {
        fun appearance() = AppAppearance(
            if (theme == "AMOLED") AppTheme.DARK else AppTheme.entries.firstOrNull { it.name == theme } ?: AppTheme.SYSTEM,
            paper ?: defaults.paper, tint ?: defaults.tint)
    }

    private fun SharedPreferences.optionalBoolean(key: String): Boolean? =
        if (contains(key)) getBoolean(key, false) else null

    private fun stored(preferences: SharedPreferences) = StoredAppearance(
        preferences.getString("theme", null), preferences.optionalBoolean("paper"), preferences.optionalBoolean("tint"))

    private fun SharedPreferences.Editor.putOptionalBoolean(key: String, value: Boolean?) {
        if (value == null) remove(key) else putBoolean(key, value)
    }

    private fun persist(preferences: SharedPreferences, value: StoredAppearance, previous: StoredAppearance) {
        val themeChanged = value.theme != previous.theme
        val paperChanged = value.paper != previous.paper
        val tintChanged = value.tint != previous.tint
        if (!themeChanged && !paperChanged && !tintChanged) return
        val failure = try {
            val editor = preferences.edit()
            if (themeChanged) { if (value.theme == null) editor.remove("theme") else editor.putString("theme", value.theme) }
            if (paperChanged) editor.putOptionalBoolean("paper", value.paper)
            if (tintChanged) editor.putOptionalBoolean("tint", value.tint)
            if (editor.commit()) return
            IOException("Could not save app appearance")
        } catch (error: Exception) {
            IOException("Could not save app appearance", error)
        }
        // A failed commit may already have changed the process-local preferences map.
        // Restore only attempted fields still holding our values; preserve newer external values.
        try {
            val rollback = preferences.edit()
            var restore = false
            if (themeChanged && preferences.getString("theme", null) == value.theme) {
                if (previous.theme == null) rollback.remove("theme") else rollback.putString("theme", previous.theme)
                restore = true
            }
            if (paperChanged && preferences.optionalBoolean("paper") == value.paper) {
                rollback.putOptionalBoolean("paper", previous.paper); restore = true
            }
            if (tintChanged && preferences.optionalBoolean("tint") == value.tint) {
                rollback.putOptionalBoolean("tint", previous.tint); restore = true
            }
            if (restore && !rollback.commit()) failure.addSuppressed(IOException("Could not restore app appearance"))
        } catch (error: Exception) {
            failure.addSuppressed(error)
        }
        throw failure
    }

    private companion object {
        // Reader and capability models can hold separate stores for the same preferences.
        val storageLock = Any()
        val defaults = AppAppearance()
    }
}
