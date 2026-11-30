package app.smallthingz.alldoc.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.state.TextPosition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeReaderRetainedCopyTest {
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }

    @Test fun retainedAccessibilityCopyIsDeniedWhileInactiveAndRestoredOnReturn() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        launchReaderTestActivity().use { scenario ->
            lateinit var reader: NativeReaderTextView
            val state = NativeReaderTextState(documentKey = 1, text = "Alpha bravo", markdown = null,
                loading = false, position = TextPosition(), foreground = Color.BLACK, background = Color.WHITE,
                query = "", active = true)
            scenario.onActivity { activity ->
                reader = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                    onPosition = { _, _ -> }, onScrollEnd = {}, onLink = { _, _ -> }, onSearchResult = { _, _, _ -> }))
                activity.setContentView(reader)
                reader.bind(state)
            }
            val deadline = SystemClock.uptimeMillis() + 10000
            var row: TextView? = null
            while (row == null && SystemClock.uptimeMillis() < deadline) {
                scenario.onActivity { row = descendants(reader).filterIsInstance<TextView>().firstOrNull { it.text.toString() == "Alpha bravo" } }
                if (row == null) SystemClock.sleep(20)
            }
            val text = requireNotNull(row) { "Selectable text did not load" }
            try {
                scenario.onActivity { activity ->
                    val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val previous = clipboard.primaryClip
                    try {
                        val range = Bundle().apply {
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, 5)
                        }
                        assertTrue(text.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, range))
                        clipboard.setPrimaryClip(ClipData.newPlainText("fixture", "unchanged"))
                        reader.bind(state.copy(active = false))
                        assertFalse("A retained copy action cannot run during exit", text.performAccessibilityAction(AccessibilityNodeInfo.ACTION_COPY, null))
                        assertEquals("unchanged", clipboard.primaryClip?.getItemAt(0)?.text.toString())
                        reader.bind(state)
                        assertTrue("Copy becomes available after returning", text.performAccessibilityAction(AccessibilityNodeInfo.ACTION_COPY, null))
                        assertEquals("Alpha", clipboard.primaryClip?.getItemAt(0)?.text.toString())
                    } finally {
                        if (previous == null) clipboard.clearPrimaryClip() else clipboard.setPrimaryClip(previous)
                    }
                }
            } finally {
                scenario.onActivity { reader.dispose() }
                scope.cancel()
            }
        }
    }
}
