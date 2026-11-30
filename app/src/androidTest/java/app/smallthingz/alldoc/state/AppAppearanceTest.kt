package app.smallthingz.alldoc.state

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppAppearanceTest {
    @Test fun explicitAppThemesSurviveReopenAndRejectMainThreadIo() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val base = instrumentation.targetContext
        val name = "appearance-test-${UUID.randomUUID()}"
        val context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(ignored: String, mode: Int) = base.getSharedPreferences(name, mode)
        }
        try {
            val store = AppAppearanceStore(context)
            assertEquals(AppTheme.SYSTEM, store.read())
            val defaults = AppAppearance(AppTheme.SYSTEM, paper = true, tint = true)
            assertEquals(defaults, AppAppearance())
            val preferences = base.getSharedPreferences(name, Context.MODE_PRIVATE)
            for (paper in listOf(null, false, true)) for (tint in listOf(null, false, true)) {
                val editor = preferences.edit().clear()
                if (paper != null) editor.putBoolean("paper", paper)
                if (tint != null) editor.putBoolean("tint", tint)
                assertTrue(editor.commit())
                val before = preferences.all.toMap()
                assertEquals(defaults.copy(paper = paper ?: true, tint = tint ?: true), store.readAppearance())
                assertEquals("Reading missing modifiers must not write them", before, preferences.all)
            }
            for (theme in AppTheme.entries) for (paper in listOf(false, true)) for (tint in listOf(false, true)) {
                val value = AppAppearance(theme, paper, tint)
                store.writeAppearance(value)
                assertEquals(value, AppAppearanceStore(context).readAppearance())
                assertEquals(theme, AppAppearanceStore(context).read())
                val nextTheme = AppTheme.entries[(theme.ordinal + 1) % AppTheme.entries.size]
                store.write(nextTheme)
                assertEquals("A legacy theme-only write must preserve both independent flags",
                    value.copy(theme = nextTheme), AppAppearanceStore(context).readAppearance())
            }
            store.writeAppearance(AppAppearance(AppTheme.DARK, paper = true, tint = false))
            val otherOwner = AppAppearanceStore(context)
            assertEquals(AppAppearance(AppTheme.DARK, paper = true, tint = true),
                otherOwner.updateAppearance { it.copy(tint = true) })
            assertEquals("A transform derives from the latest stored snapshot across owners",
                AppAppearance(AppTheme.LIGHT, paper = true, tint = true),
                store.updateAppearance { it.copy(theme = AppTheme.LIGHT) })
            base.getSharedPreferences(name, Context.MODE_PRIVATE).edit().putString("theme", "unknown").commit()
            assertEquals(AppTheme.SYSTEM, store.read())
            assertEquals("Unknown theme fallback must retain explicit independent flags",
                AppAppearance(AppTheme.SYSTEM, paper = true, tint = true), store.readAppearance())
            assertEquals("unknown", base.getSharedPreferences(name, Context.MODE_PRIVATE).getString("theme", null))
            instrumentation.runOnMainSync {
                // Construction is cheap; reads and durable writes belong to the state worker.
                val store = AppAppearanceStore(context)
                assertThrows(IllegalStateException::class.java) { store.read() }
                assertThrows(IllegalStateException::class.java) { store.write(AppTheme.LIGHT) }
                assertThrows(IllegalStateException::class.java) { store.readAppearance() }
                assertThrows(IllegalStateException::class.java) { store.writeAppearance(AppAppearance(AppTheme.LIGHT, paper = true)) }
                var transformed = false
                assertThrows(IllegalStateException::class.java) {
                    store.updateAppearance { transformed = true; it.copy(tint = false) }
                }
                assertFalse("Main-thread rejection must precede the transform", transformed)
            }
        } finally { base.deleteSharedPreferences(name) }
    }
}
