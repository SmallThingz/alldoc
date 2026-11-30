package app.smallthingz.alldoc.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.TextBox
import app.smallthingz.alldoc.state.ViewportState
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

/** Native pointer, Tab traversal and shortcut ownership over synthetic page geometry. */
class ReaderPageSelectionKeyboardTest {
    @Test fun toolbarFocusKeepsSelectionKeysInNormal() = exercise(false)
    @Test fun toolbarFocusKeepsSelectionKeysInPresent() = exercise(true)

    private fun exercise(horizontal: Boolean) {
        val nonce = UUID.randomUUID().toString().take(8)
        val first = "FIRST$nonce"
        val all = "$first SECOND$nonce"
        val text = PageText(all, listOf(TextBox(0, first.length, .1f, .4f, .48f, .6f),
            TextBox(first.length + 1, all.length, .55f, .4f, .95f, .6f)))
        val bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 18f }
            Canvas(this).apply { drawText(first, 40f, 210f, paint); drawText("SECOND$nonce", 220f, 210f, paint) }
        }
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                lateinit var clipboard: ClipboardManager
                var createdPages: NativeReaderPages? = null
                var acquiredClipboard: ClipboardManager? = null
                var previous: ClipData? = null
                var allowed = true
                var keyboardReveals = 0
                var lastRevealOwner: Long? = null
                var afterSelectionClear: (() -> Unit)? = null
                var state = NativeReaderPagesState(906L, 1, 0, 0f, ViewportState(), 0L,
                    mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to 1f), emptyMap(), mapOf(0 to text),
                    emptySet(), null, horizontal, true, true, false, Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())
                val sentinel = "page-selection-$nonce"
                try {
                    scenario.onActivity { activity ->
                        clipboard = (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                            .also { acquiredClipboard = it }
                        previous = clipboard.primaryClip
                        check(previous?.let { clip -> (0 until clip.itemCount).all {
                            clip.getItemAt(it).uri == null && clip.getItemAt(it).intent == null && clip.getItemAt(it).text != null
                        } } != false) { "A restorable plain-text clipboard is required" }
                        pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                            allowed = { allowed && it == state.identity }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                            viewport = { _, _ -> }, gestureEnd = {}, zoomAnimation = { _, _ -> }, currentPage = { _, _ -> },
                            navigationSettled = {}, scrollDirection = { _, _ -> }, tap = {},
                            revealControls = { owner -> keyboardReveals++; lastRevealOwner = owner; false },
                            retryPage = { _, _ -> }, readText = null, requestPageText = { _, _ -> },
                            selectPageText = null, visibleRegions = { _, _ -> },
                            selectionInteraction = { _, active, _ ->
                                if (!active) {
                                    val request = afterSelectionClear
                                    afterSelectionClear = null
                                    request?.invoke()
                                }
                            })).also { createdPages = it }
                        activity.setContentView(FrameLayout(activity).apply {
                            addView(pages, FrameLayout.LayoutParams(activity.readerDp(280), activity.readerDp(400)))
                        })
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
                    fun key(code: Int, modifiers: Int = 0): Boolean {
                        var handled = false
                        scenario.onActivity { activity ->
                            activity.verifyTestDisplay()
                            val root = activity.window.decorView
                            assertTrue("Owned Activity window must be focused", root.hasWindowFocus())
                            val down = SystemClock.uptimeMillis()
                            val event = KeyEvent(down, down, KeyEvent.ACTION_DOWN, code, 0, modifiers)
                            handled = activity.window.callback.dispatchKeyEvent(event)
                            // Owned-window dispatch omits ViewRootImpl's unhandled Tab traversal.
                            // Reproduce generic traversal, never focus the expected action directly.
                            if (!handled && code == KeyEvent.KEYCODE_TAB &&
                                (event.hasNoModifiers() || event.hasModifiers(KeyEvent.META_SHIFT_ON))) {
                                val direction = if (event.hasNoModifiers()) View.FOCUS_FORWARD else View.FOCUS_BACKWARD
                                val focused = root.findFocus()
                                handled = if (focused == null) root.restoreDefaultFocus() else {
                                    val next = focused.focusSearch(direction)
                                    var moved = false
                                    if (next != null && next !== focused) {
                                        val rect = Rect()
                                        focused.getFocusedRect(rect)
                                        val group = root as ViewGroup
                                        group.offsetDescendantRectToMyCoords(focused, rect)
                                        group.offsetRectIntoDescendantCoords(next, rect)
                                        moved = next.requestFocus(direction, rect)
                                    }
                                    moved || root.dispatchUnhandledMove(focused, direction)
                                }
                            }
                            activity.window.callback.dispatchKeyEvent(KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, modifiers))
                        }
                        return handled
                    }
                    fun copyFocused(): Boolean {
                        var focused = false
                        scenario.onActivity { activity ->
                            val copy = activity.testViewWindows().firstNotNullOfOrNull {
                                nativeTestTextAction(it, "Copy")
                            }
                            var target: View? = copy
                            while (target != null && !target.isFocusable) target = target.parent as? View
                            focused = target?.hasFocus() == true
                        }
                        return focused
                    }
                    fun focusCopy() {
                        await(scenario) {
                            val activity = pages.context as ReaderTestActivity
                            activity.testViewWindows().any { nativeTestTextAction(it, "Copy") != null }
                        }
                        scenario.onActivity {
                            // Direct owned-window pointer dispatch does not establish hardware
                            // keyboard mode. Start at the document, then reach actions through Tab.
                            assertTrue(pages.requestFocusFromTouch())
                        }
                        repeat(8) {
                            if (!copyFocused()) key(KeyEvent.KEYCODE_TAB)
                        }
                        assertTrue("Tab must reach the actual selection Copy action", copyFocused())
                        scenario.onActivity { assertFalse("Toolbar focus must be outside the page list", pages.hasFocus()) }
                    }
                    fun cancelFromCopy(cancel: () -> Unit) {
                        assertTrue(copyFocused())
                        val instrumentation = InstrumentationRegistry.getInstrumentation()
                        instrumentation.waitForIdleSync()
                        var before = 0
                        scenario.onActivity {
                            assertFalse("Exercise cancellation in keyboard mode", pages.isInTouchMode)
                            before = keyboardReveals
                        }
                        cancel()
                        await(scenario) { action("Clear text selection") == null && pages.isFocused }
                        instrumentation.waitForIdleSync()
                        scenario.onActivity {
                            assertTrue("Cancellation returns keyboard focus to Pages", pages.isFocused)
                            assertEquals("Focus return must not request a reading controls reveal", before, keyboardReveals)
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
                        assertTrue("Select all must retain toolbar key ownership", copyFocused())
                        assertTrue(key(KeyEvent.KEYCODE_C, modifier))
                        assertEquals(all, clip())
                        cancelFromCopy { assertTrue(key(KeyEvent.KEYCODE_ESCAPE, 0)) }
                    }
                    select()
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
                    cancelFromCopy {
                        // Reader Back calls this same cancellation entry point.
                        scenario.onActivity { assertTrue(pages.clearActiveSelection(state.identity)) }
                    }
                    // Clear publishes interaction callbacks after the owned focus return.
                    // A later focus request from that callback must keep its own reveal,
                    // including when it replaces the reading owner synchronously.
                    for (replaceOwner in listOf(false, true)) {
                        select()
                        focusCopy()
                        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                        var before = 0
                        scenario.onActivity {
                            assertFalse(pages.isInTouchMode)
                            before = keyboardReveals
                            afterSelectionClear = {
                                if (replaceOwner) {
                                    state = state.copy(identity = state.identity + 1)
                                    pages.bind(state)
                                }
                                pages.clearFocus()
                                assertTrue("The later reading request must acquire focus", pages.requestFocusFromTouch())
                            }
                        }
                        assertTrue(key(KeyEvent.KEYCODE_ESCAPE, 0))
                        await(scenario) {
                            action("Clear text selection") == null && pages.isFocused && keyboardReveals > before
                        }
                        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                        scenario.onActivity {
                            assertNull("The clear callback must have issued the later request", afterSelectionClear)
                            assertEquals("Only the later request reveals controls", before + 1, keyboardReveals)
                            assertEquals(state.identity, requireNotNull(lastRevealOwner))
                        }
                    }
                } finally {
                    scenario.onActivity {
                        afterSelectionClear = null
                        try {
                            acquiredClipboard?.let { owner ->
                                val current = owner.primaryClip?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text?.toString()
                                if (current in setOf(sentinel, first, all)) previous?.let(owner::setPrimaryClip) ?: owner.clearPrimaryClip()
                            }
                        } finally {
                            createdPages?.dispose()
                        }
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
