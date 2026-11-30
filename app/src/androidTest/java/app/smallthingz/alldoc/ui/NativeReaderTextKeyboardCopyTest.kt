package app.smallthingz.alldoc.ui

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.SystemClock
import android.view.KeyEvent
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.TextPosition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test

class NativeReaderTextKeyboardCopyTest {
    @Test fun keyboardSelectAllCopiesExactSourceAcrossChunksAndInactiveOwnerRejectsIt() {
        val source = "first  " + "line with authored spaces  \n".repeat(240) + "  last"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var view: NativeReaderTextView
        val state = NativeReaderTextState(1, source, null, false, TextPosition(), Color.BLACK, Color.WHITE, "", true)
        launchReaderTestActivity().use { scenario ->
            var oldClip: android.content.ClipData? = null
            try {
                scenario.onActivity { activity ->
                    val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    oldClip = clipboard.primaryClip
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                        onPosition = { _, _ -> }, onScrollEnd = {}, onLink = { _, _ -> }, onSearchResult = { _, _, _ -> },
                    ))
                    activity.setContentView(view)
                    view.bind(state)
                }
                await(scenario) { (view.adapter?.itemCount ?: 0) > 1 && view.childCount > 0 }
                scenario.onActivity { activity ->
                    view.isFocusableInTouchMode = true
                    assertTrue(view.requestFocus())
                    fun key(code: Int): Boolean {
                        val now = SystemClock.uptimeMillis()
                        val down = view.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, KeyEvent.META_CTRL_ON))
                        view.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0, KeyEvent.META_CTRL_ON))
                        return down
                    }
                    assertTrue("Focused reader owns Select All", key(KeyEvent.KEYCODE_A))
                    assertTrue("Focused reader owns Copy", key(KeyEvent.KEYCODE_C))
                    val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    assertEquals("Copy must reconstruct the exact original text across chunk boundaries", source,
                        clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                    view.bind(state.copy(active = false))
                    assertFalse("Covered reader rejects a new Select All", key(KeyEvent.KEYCODE_A))
                    assertFalse("Covered reader rejects a new Copy", key(KeyEvent.KEYCODE_C))
                }
            } finally {
                scenario.onActivity { activity ->
                    view.dispose()
                    val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    oldClip?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip()
                }
                scope.cancel()
            }
        }
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            assertTrue("Native text did not become ready", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }
}
