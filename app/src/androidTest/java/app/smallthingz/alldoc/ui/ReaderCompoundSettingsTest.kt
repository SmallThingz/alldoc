package app.smallthingz.alldoc.ui

import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.theme.ThemeSettings
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReaderCompoundSettingsTest {
    @Test fun failedCompoundReadsPublishUsableFallbacks() = ReaderPersistenceTest().Fixture().use { fixture ->
        // Both real stores fail their startup reads; neither failure may leave readiness false forever.
        assertTrue(fixture.context.getSharedPreferences("reader", 0).edit().putInt("mode", 1).commit())
        fixture.store.saveCopySettings(CopySettings())
        SQLiteDatabase.openDatabase(fixture.context.getDatabasePath("documents.db").path, null,
            SQLiteDatabase.OPEN_READWRITE).use { it.execSQL("DELETE FROM settings WHERE id=1") }
        fixture.launch(width = 0)
        await("Failed reads did not publish valid fallbacks") {
            var ready = false
            fixture.act { ready = it.compoundSettingsReady }
            ready
        }
        fixture.act {
            assertEquals(ThemeSettings(), it.appearanceForControls)
            assertEquals(CopySettings(), it.copySettings)
            assertFalse(it.storageBusy)
            assertNotNull(it.notice)
        }
    }

    private fun await(message: String, ready: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 5_000
        while (!ready()) {
            check(SystemClock.uptimeMillis() < end) { message }
            SystemClock.sleep(16)
        }
    }

}
