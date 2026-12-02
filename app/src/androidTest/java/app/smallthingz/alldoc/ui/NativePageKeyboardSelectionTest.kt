package app.smallthingz.alldoc.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.TextBox
import app.smallthingz.alldoc.state.ViewportState
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

@SdkSuppress(minSdkVersion = 29)
class NativePageKeyboardSelectionTest {
    @Test fun pageFocusedShortcutsRetainOwnerAndRejectAltInBothOrientations() {
        for (horizontal in listOf(false, true)) exercise(horizontal)
    }

    private fun exercise(horizontal: Boolean) {
        val nonce = UUID.randomUUID().toString().take(8)
        val first = "FIRSTe\u0301$nonce"
        val all = "$first  SECOND$nonce\r\n"
        val text = PageText(all, listOf(TextBox(0, first.length, .1f, .4f, .48f, .6f),
            TextBox(first.length + 2, all.length - 2, .55f, .4f, .95f, .6f)))
        val bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                lateinit var clipboard: ClipboardManager
                var previous: ClipData? = null
                var allowed = true
                var state = NativeReaderPagesState(906L, 1, 0, 0f, ViewportState(), 0L,
                    mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to 1f), emptyMap(), mapOf(0 to text),
                    emptySet(), null, horizontal, true, true, false, Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())
                val sentinel = "page-selection-$nonce"
                try {
                    scenario.onActivity { activity ->
                        clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        previous = clipboard.primaryClip
                        check(previous?.let { clip -> (0 until clip.itemCount).all {
                            clip.getItemAt(it).uri == null && clip.getItemAt(it).intent == null && clip.getItemAt(it).text != null
                        } } != false) { "A restorable plain-text clipboard is required" }
                        pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                            allowed = { allowed && it == 906L }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                            viewport = { _, _ -> }, gestureEnd = {}, zoomAnimation = { _, _ -> }, currentPage = { _, _ -> },
                            navigationSettled = {}, scrollDirection = { _, _ -> }, tap = {}, revealControls = { false },
                            retryPage = { _, _ -> }, readText = null, requestPageText = { _, _ -> },
                            selectPageText = null, visibleRegions = { _, _ -> }))
                        activity.setContentView(FrameLayout(activity).apply { addView(pages, FrameLayout.LayoutParams(280, 400)) })
                        pages.bind(state)
                    }
                    await(scenario) { pages.pageGeometry(0) != null && pages.findViewHolderForAdapterPosition(0) != null }
                    fun action(name: String): Int? = pages.createAccessibilityNodeInfo().actionList.firstOrNull { it.label == name }?.id
                    fun select() {
                        var x = 0f; var y = 0f; var down = 0L
                        scenario.onActivity {
                            val geometry = requireNotNull(pages.pageGeometry(0))
                            val item = requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView
                            val point = geometry.itemAt(.25f, .5f * geometry.fullHeight)
                            x = item.left + point.x; y = item.top + point.y
                            down = SystemClock.uptimeMillis()
                            val event = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0)
                            try { pages.dispatchTouchEvent(event) } finally { event.recycle() }
                        }
                        SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 150)
                        scenario.onActivity {
                            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0)
                            try { pages.dispatchTouchEvent(event) } finally { event.recycle() }
                        }
                        await(scenario) { action("Copy selected text") != null }
                    }
                    fun key(code: Int, modifiers: Int): Boolean {
                        var handled = false
                        scenario.onActivity { activity ->
                            handled = activity.window.callback.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0, modifiers))
                            activity.window.callback.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_UP, code, 0, modifiers))
                        }
                        return handled
                    }
                    fun focusCopy() {
                        await(scenario) {
                            val activity = pages.context as ReaderTestActivity
                            val copy = activity.testViewWindows(includeDialogs = true).firstNotNullOfOrNull {
                                nativeTestTextAction(it, "Copy")
                            } ?: return@await false
                            var candidate: android.view.View? = copy
                            while (candidate != null && !candidate.isFocusable) candidate = candidate.parent as? android.view.View
                            candidate?.let { it.requestFocus() && it.hasFocus() } == true
                        }
                    }
                    fun clip(): String? {
                        var result: String? = null
                        scenario.onActivity { result = clipboard.primaryClip?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text?.toString() }
                        return result
                    }
                    for (modifier in listOf(KeyEvent.META_CTRL_ON, KeyEvent.META_META_ON)) {
                        select()
                        focusCopy()
                        scenario.onActivity { clipboard.setPrimaryClip(ClipData.newPlainText("test", sentinel)) }
                        assertTrue(key(KeyEvent.KEYCODE_C, modifier))
                        assertEquals(first, clip())
                        assertFalse(key(KeyEvent.KEYCODE_A, modifier or KeyEvent.META_ALT_ON))
                        assertFalse(key(KeyEvent.KEYCODE_ESCAPE, KeyEvent.META_ALT_ON))
                        assertTrue(key(KeyEvent.KEYCODE_C, modifier))
                        assertEquals(first, clip())
                        assertTrue(key(KeyEvent.KEYCODE_A, modifier))
                        assertTrue(key(KeyEvent.KEYCODE_C, modifier))
                        assertEquals(all, clip())
                        assertTrue(key(KeyEvent.KEYCODE_ESCAPE, 0))
                        await(scenario) { action("Copy selected text") == null }
                    }
                    select()
                    focusCopy()
                    for ((code, modifiers) in listOf(KeyEvent.KEYCODE_COPY to 0,
                            KeyEvent.KEYCODE_INSERT to KeyEvent.META_CTRL_ON)) {
                        scenario.onActivity { clipboard.setPrimaryClip(ClipData.newPlainText("test", sentinel)) }
                        key(code, modifiers or KeyEvent.META_SHIFT_ON)
                        assertEquals(sentinel, clip())
                        assertTrue("Toolbar must handle the Copy chord", key(code, modifiers))
                        assertEquals(first, clip())
                        val downTime = SystemClock.uptimeMillis()
                        scenario.onActivity {
                            clipboard.setPrimaryClip(ClipData.newPlainText("test", sentinel))
                            val event = KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, code, 0, modifiers)
                            assertTrue("Reader fallback must handle the Copy chord", pages.onKeyDown(code, event))
                        }
                        assertEquals(first, clip())
                        scenario.onActivity {
                            clipboard.setPrimaryClip(ClipData.newPlainText("test", sentinel))
                            val repeat = KeyEvent(downTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN,
                                code, 1, modifiers)
                            assertTrue("Reader fallback must consume the repeat", pages.onKeyDown(code, repeat))
                        }
                        assertEquals("Repeat must preserve the replacement clipboard", sentinel, clip())
                    }
                    scenario.onActivity {
                        clipboard.setPrimaryClip(ClipData.newPlainText("test", sentinel))
                        val copyAction = requireNotNull(action("Copy selected text"))
                        val allAction = requireNotNull(action("Select all text"))
                        val clearAction = requireNotNull(action("Clear text selection"))
                        allowed = false
                        assertFalse(pages.performAccessibilityAction(copyAction, null))
                        assertFalse(pages.performAccessibilityAction(allAction, null))
                        assertFalse(pages.performAccessibilityAction(clearAction, null))
                        assertEquals(sentinel, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                        state = state.copy(active = false)
                        pages.bind(state)
                    }
                    assertFalse(key(KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON))
                    assertFalse(key(KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON))
                    assertFalse(key(KeyEvent.KEYCODE_ESCAPE, 0))
                    assertEquals(sentinel, clip())
                    scenario.onActivity {
                        allowed = true
                        state = state.copy(active = true)
                        pages.bind(state)
                    }
                    await(scenario) { action("Copy selected text") != null }
                    focusCopy()
                    assertTrue(key(KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON))
                    assertEquals(first, clip())
                    assertTrue(key(KeyEvent.KEYCODE_ESCAPE, 0))
                    await(scenario) { action("Copy selected text") == null }
                } finally {
                    scenario.onActivity {
                        val current = clipboard.primaryClip?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text?.toString()
                        if (current in setOf(sentinel, first, all)) previous?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip()
                        pages.dispose()
                    }
                }
            }
        } finally { bitmap.recycle() }
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 8000
        while (true) {
            var ready = false
            scenario.onActivity { ready = predicate() }
            if (ready) return
            assertTrue("Native page selection did not settle", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(20)
        }
    }
}
