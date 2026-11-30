package app.smallthingz.alldoc.ui

import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeReaderFindShortcutTest {
    @Test fun shortcutRequiresActiveOwnershipAndRestoresWindowCallback() {
        launchReaderTestActivity().use { scenario ->
            lateinit var surface: View
            scenario.onActivity { activity -> surface = View(activity); activity.setContentView(surface) }
            val deadline = SystemClock.uptimeMillis() + 5000
            var focused = false
            while (!focused && SystemClock.uptimeMillis() < deadline) {
                scenario.onActivity { focused = surface.hasWindowFocus() }
                if (!focused) SystemClock.sleep(20)
            }
            assertTrue("Fixture requires window focus", focused)
            scenario.onActivity { activity ->
                val previous = activity.window.callback
                var allowed = true
                var calls = 0
                val shortcut = NativeReaderFindShortcut(activity.window, surface, activity.lifecycle,
                    allowed = { allowed }, onFind = { calls++ })
                fun key(action: Int, repeat: Int = 0) = KeyEvent(SystemClock.uptimeMillis(), SystemClock.uptimeMillis(),
                    action, KeyEvent.KEYCODE_F, repeat, KeyEvent.META_CTRL_ON)
                assertTrue(activity.window.callback.dispatchKeyEvent(key(KeyEvent.ACTION_DOWN)))
                assertTrue(activity.window.callback.dispatchKeyEvent(key(KeyEvent.ACTION_DOWN, repeat = 1)))
                assertTrue(activity.window.callback.dispatchKeyEvent(key(KeyEvent.ACTION_UP)))
                assertEquals("A held shortcut fires once", 1, calls)
                allowed = false
                activity.window.callback.dispatchKeyEvent(key(KeyEvent.ACTION_DOWN))
                assertEquals("Inactive reader cannot receive shortcut", 1, calls)
                shortcut.dispose()
                assertSame(previous, activity.window.callback)
            }
        }
    }
}
