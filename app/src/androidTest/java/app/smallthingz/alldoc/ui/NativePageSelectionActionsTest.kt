package app.smallthingz.alldoc.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Rect
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import java.util.concurrent.atomic.AtomicInteger
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class NativePageSelectionActionsTest {
    @Test fun retiredSelectionActionsCannotRunAndHiddenSelectAllIsRejected() {
        launchReaderTestActivity().use { scenario ->
            lateinit var view: View
            lateinit var actions: NativePageSelectionActions
            val copied = AtomicInteger()
            val selected = AtomicInteger()
            val cleared = AtomicInteger()
            var allowed = true
            ui(scenario) { activity ->
                view = View(activity)
                activity.setContentView(FrameLayout(activity).apply {
                    addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                })
                actions = NativePageSelectionActions(view, { allowed }, { copied.incrementAndGet() },
                    { selected.incrementAndGet() }, { cleared.incrementAndGet() })
            }
            try {
                await(scenario, "The owned selection host must be attached and focused") {
                    view.isAttachedToWindow && view.width > 0 && it.window.decorView.hasWindowFocus()
                }
                ui(scenario) { actions.show(Rect(20, 20, 100, 50), true) }
                await(scenario, "The app-owned selection buttons must attach") { activity ->
                    listOf("Copy", "Select all", "Clear").all { button(activity, it) != null }
                }
                ui(scenario) { activity ->
                    val firstCopy = requireNotNull(button(activity, "Copy"))
                    val firstSelectAll = requireNotNull(button(activity, "Select all"))
                    assertFalse("Primary paint must not make Copy a selected choice", firstCopy.isSelected)
                    val copyNode = firstCopy.createAccessibilityNodeInfo()
                    try {
                        assertEquals(Button::class.java.name, copyNode.className.toString())
                        assertTrue("Copy must expose the accessibility click action", copyNode.actionList.any {
                            it.id == AccessibilityNodeInfo.ACTION_CLICK
                        })
                    } finally { @Suppress("DEPRECATION") copyNode.recycle() }
                    assertTrue(firstCopy.performClick())
                    assertEquals(1, copied.get())
                    assertTrue("The admitted Copy button must accept accessibility click",
                        firstCopy.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    assertEquals(2, copied.get())
                    actions.show(Rect(30, 30, 110, 60), false)
                    assertFalse("Select all must leave the visible toolbar when unsupported", firstSelectAll.isShown)
                    assertNull(button(activity, "Select all"))
                    assertFalse("A retained hidden Select all button must reject invocation", firstSelectAll.performClick())
                    assertFalse("A retained hidden Select all button must reject accessibility click",
                        firstSelectAll.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    assertEquals(0, selected.get())
                    val currentCopy = requireNotNull(button(activity, "Copy"))
                    allowed = false
                    assertFalse("The current Copy button must reject inactive ownership", currentCopy.performClick())
                    assertFalse("A retained Copy button must reject inactive ownership", firstCopy.performClick())
                    assertFalse("The current Copy button must reject inactive accessibility click",
                        currentCopy.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    assertFalse("A retained Copy button must reject inactive accessibility click",
                        firstCopy.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    assertEquals(2, copied.get())
                    allowed = true
                    actions.hide(clear = true)
                    assertEquals(1, cleared.get())
                    assertFalse("A retired toolbar Copy button must reject invocation", firstCopy.performClick())
                    assertFalse("The hidden current Copy button must reject invocation", currentCopy.performClick())
                    assertFalse("A retired Copy button must reject accessibility click",
                        firstCopy.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    assertFalse("The hidden current Copy button must reject accessibility click",
                        currentCopy.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    assertEquals(2, copied.get())
                    assertNull(button(activity, "Copy"))
                }
                ui(scenario) { actions.show(Rect(20, 20, 100, 50), true) }
                await(scenario, "A new selection must attach fresh native controls") { activity ->
                    button(activity, "Copy") != null && button(activity, "Select all") != null
                }
                ui(scenario) { activity ->
                    val nextCopy = requireNotNull(button(activity, "Copy"))
                    val nextSelectAll = requireNotNull(button(activity, "Select all"))
                    assertTrue(nextSelectAll.performClick())
                    assertEquals(1, selected.get())
                    actions.close()
                    assertFalse("A closed toolbar Copy button must reject invocation", nextCopy.performClick())
                    assertFalse("A closed toolbar Copy button must reject accessibility click",
                        nextCopy.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    assertEquals(2, copied.get())
                    assertEquals(1, cleared.get())
                    assertNull(button(activity, "Copy"))
                }
            } finally { ui(scenario) { actions.close() } }
        }
    }

    @Test fun selectionToolbarRetiresWithoutRemovingASiblingDuringLayout() {
        launchReaderTestActivity().use { scenario ->
            lateinit var owner: View
            lateinit var host: FrameLayout
            lateinit var fixture: FrameLayout
            lateinit var chrome: Button
            lateinit var actions: NativePageSelectionActions
            val anchor = Rect(20, 20, 100, 50)
            var ownerLayout: (() -> Unit)? = null
            var firstLayoutObserved = false
            var closeLayoutObserved = false
            var copies = 0
            var clears = 0
            ui(scenario) { activity ->
                owner = object : View(activity) {
                    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                        super.onLayout(changed, left, top, right, bottom)
                        val action = ownerLayout
                        ownerLayout = null
                        action?.invoke()
                    }
                }
                owner.isFocusableInTouchMode = true
                chrome = Button(activity).apply {
                    text = "Reader settings"
                    isFocusableInTouchMode = true
                    isFocusedByDefault = true
                }
                fixture = FrameLayout(activity).apply {
                    // Keep Chrome the native fallback if Android searches again after focus loss.
                    addView(chrome, FrameLayout.LayoutParams(-2, -2))
                    addView(owner, FrameLayout.LayoutParams(-1, -1))
                }
                activity.setContentView(fixture)
                host = activity.findViewById(android.R.id.content)
                actions = NativePageSelectionActions(owner, { true }, { copies++ }, {}, { clears++ })
            }
            try {
                await(scenario, "The owned window must have a real laid-out content child") {
                    host.isAttachedToWindow && owner.width > 0 && owner.height > 0 &&
                        it.window.decorView.hasWindowFocus()
                }
                ui(scenario) { actions.show(anchor, true) }
                await(scenario, "The first selection toolbar must be visible") { button(it, "Copy") != null }
                lateinit var retired: View
                lateinit var retiredCopy: View
                ui(scenario) { activity ->
                    assertEquals(2, host.childCount)
                    assertSame(fixture, host.getChildAt(0))
                    retired = host.getChildAt(1)
                    retiredCopy = requireNotNull(button(activity, "Copy"))
                    assertTrue(owner.requestFocusFromTouch())
                    assertTrue(key(activity, KeyEvent.KEYCODE_TAB))
                    assertSame(retiredCopy, activity.window.decorView.findFocus())
                    var focusCallbackRan = false
                    val oldFocusListener = retiredCopy.onFocusChangeListener
                    retiredCopy.onFocusChangeListener = View.OnFocusChangeListener { view, focused ->
                        oldFocusListener?.onFocusChange(view, focused)
                        if (!focused) {
                            focusCallbackRan = true
                            assertTrue(chrome.requestFocusFromTouch())
                            actions.show(anchor, false)
                            actions.show(anchor, true)
                        }
                    }
                    ownerLayout = {
                        assertTrue("The fixture must be in the real content traversal", host.isInLayout)
                        actions.hide(clear = true)
                        assertSame(retired, host.getChildAt(1))
                        assertFalse(retired.isShown)
                        assertTrue("Retirement must exercise the synchronous focus callback", focusCallbackRan)
                        assertTrue("The retiring toolbar must preserve the callback's newer focus", chrome.hasFocus())
                        assertEquals("A retired Clear must not clear the queued replacement", 0, clears)
                        assertFalse(retiredCopy.performClick())
                        assertFalse(retiredCopy.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                        assertEquals("New selection must not add a child during traversal", 2, host.childCount)
                        firstLayoutObserved = true
                    }
                    owner.requestLayout()
                }
                await(scenario, "Retired toolbar must detach and the latest replacement must be usable") {
                    firstLayoutObserved && retired.parent == null && host.childCount == 2 &&
                        button(it, "Copy") != null && button(it, "Select all") != null
                }
                lateinit var replacement: View
                ui(scenario) { activity ->
                    val newCopy = requireNotNull(button(activity, "Copy"))
                    assertNotSame(retiredCopy, newCopy)
                    assertEquals(0, copies)
                    assertTrue(newCopy.performClick())
                    assertEquals(1, copies)
                    replacement = host.getChildAt(1)
                    ownerLayout = {
                        assertTrue(host.isInLayout)
                        actions.hide()
                        actions.show(anchor, true)
                        actions.close()
                        assertSame(replacement, host.getChildAt(1))
                        closeLayoutObserved = true
                    }
                    owner.requestLayout()
                }
                await(scenario, "Close must discard the pending show and retire only its old overlay") {
                    closeLayoutObserved && replacement.parent == null && host.childCount == 1 && host.getChildAt(0) === fixture
                }
            } finally {
                ui(scenario) { actions.close() }
            }
        }
    }

    @Test fun reentrantToolbarAttachmentCannotPublishRetiredControls() {
        launchReaderTestActivity().use { scenario ->
            lateinit var owner: View
            lateinit var host: FrameLayout
            lateinit var actions: NativePageSelectionActions
            val anchor = Rect(20, 20, 100, 50)
            ui(scenario) { activity ->
                owner = View(activity).apply { isFocusableInTouchMode = true }
                activity.setContentView(owner)
                host = activity.findViewById(android.R.id.content)
                actions = NativePageSelectionActions(owner, { true }, {}, {}, {})
            }
            try {
                await(scenario, "The owned content host must be ready") {
                    host.isAttachedToWindow && owner.width > 0 && owner.height > 0
                }
                for (replace in listOf(false, true)) {
                    ui(scenario) { activity ->
                        val originalCallback = activity.window.callback
                        lateinit var retired: View
                        host.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
                            override fun onChildViewAdded(parent: View, child: View) {
                                assertSame(host, parent)
                                host.setOnHierarchyChangeListener(null)
                                retired = child
                                actions.hide()
                                if (replace) actions.show(anchor, true)
                            }
                            override fun onChildViewRemoved(parent: View, child: View) = Unit
                        })
                        actions.show(anchor, false)
                        assertNull(retired.parent)
                        assertEquals(if (replace) 2 else 1, host.childCount)
                        if (!replace) assertSame(originalCallback, activity.window.callback)
                    }
                    if (replace) {
                        await(scenario, "The replacement must retain its Select all policy") {
                            button(it, "Select all") != null
                        }
                        ui(scenario) { activity ->
                            val selectAll = requireNotNull(button(activity, "Select all"))
                            assertTrue(selectAll.requestFocusFromTouch())
                            var reshown = false
                            val previous = selectAll.onFocusChangeListener
                            selectAll.onFocusChangeListener = View.OnFocusChangeListener { view, focused ->
                                previous?.onFocusChange(view, focused)
                                if (!focused && !reshown) {
                                    reshown = true
                                    actions.show(anchor, true)
                                }
                            }
                            actions.show(anchor, false)
                            assertTrue("Focus change must synchronously submit the newer show", reshown)
                            assertTrue("An older show must honor the newer policy on the same toolbar", selectAll.isShown)
                            selectAll.onFocusChangeListener = previous
                            actions.hide()
                        }
                    }
                }
            } finally {
                ui(scenario) { host.setOnHierarchyChangeListener(null); actions.close() }
            }
        }
    }

    @Test fun keyboardActionsRespectEditorChromeAndClippedPanelOwnership() {
        launchReaderTestActivity().use { scenario ->
            lateinit var owner: View
            lateinit var editor: EditText
            lateinit var chrome: Button
            lateinit var actions: NativePageSelectionActions
            val copied = AtomicInteger()
            val selected = AtomicInteger()
            val cleared = AtomicInteger()
            val authored = "Reader search owns its selection " + UUID.randomUUID()
            val sentinel = "selection-keyboard-test-" + UUID.randomUUID()
            var previous: ClipData? = null
            var captured = false
            lateinit var nativeEditorOutcome: NativeKeyOutcome
            lateinit var nativeChromeOutcome: NativeKeyOutcome
            fun counters(copy: Int, select: Int, clear: Int) {
                assertEquals("Document Copy callback count", copy, copied.get())
                assertEquals("Document Select all callback count", select, selected.get())
                assertEquals("Document Clear callback count", clear, cleared.get())
            }
            fun editorCommands(activity: ReaderTestActivity, phase: String): NativeKeyOutcome {
                assertTrue(editor.requestFocusFromTouch())
                editor.setSelection(authored.length)
                val handled = mutableListOf<Boolean>()
                handled += shortcut(activity, KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON)
                assertTrue("$phase: Ctrl+A must reach the focused native editor", handled.last())
                assertEquals(0, editor.selectionStart)
                assertEquals(authored.length, editor.selectionEnd)
                assertTrue("$phase: Ctrl+A must preserve editor focus", editor.hasFocus())
                handled += shortcut(activity, KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON)
                assertTrue("$phase: Ctrl+C must copy the editor's own range", handled.last())
                assertTrue("$phase: Ctrl+C must preserve editor focus", editor.hasFocus())
                handled += shortcut(activity, KeyEvent.KEYCODE_A, KeyEvent.META_META_ON)
                assertTrue("$phase: Meta+A must preserve editor focus", editor.hasFocus())
                handled += shortcut(activity, KeyEvent.KEYCODE_C, KeyEvent.META_META_ON)
                assertTrue("$phase: Meta+C must preserve editor focus", editor.hasFocus())
                handled += key(activity, KeyEvent.KEYCODE_ESCAPE)
                assertEquals("$phase: Commands must not modify editor text", authored, editor.text.toString())
                return NativeKeyOutcome(handled, activity.window.decorView.findFocus(), editor.selectionStart, editor.selectionEnd)
            }
            fun chromeCommands(activity: ReaderTestActivity, phase: String): NativeKeyOutcome {
                assertTrue(chrome.requestFocusFromTouch())
                val handled = mutableListOf<Boolean>()
                for (modifier in listOf(KeyEvent.META_CTRL_ON, KeyEvent.META_META_ON)) {
                    for (code in listOf(KeyEvent.KEYCODE_C, KeyEvent.KEYCODE_A)) {
                        handled += shortcut(activity, code, modifier)
                        assertTrue("$phase: ${KeyEvent.keyCodeToString(code)} must preserve chrome focus", chrome.hasFocus())
                    }
                }
                handled += key(activity, KeyEvent.KEYCODE_ESCAPE)
                return NativeKeyOutcome(handled, activity.window.decorView.findFocus(), chrome.selectionStart, chrome.selectionEnd)
            }
            ui(scenario) { activity ->
                editor = EditText(activity).apply {
                    id = View.generateViewId()
                    setSingleLine(true)
                    showSoftInputOnFocus = false
                    setText(authored)
                    contentDescription = "Find in document"
                }
                owner = View(activity).apply {
                    id = View.generateViewId()
                    isFocusable = true
                    isFocusableInTouchMode = true
                    contentDescription = "Document reading surface"
                }
                chrome = Button(activity).apply {
                    id = View.generateViewId()
                    text = "Reader settings"
                    isFocusableInTouchMode = true
                }
                val rowHeight = (64f * activity.resources.displayMetrics.density).toInt()
                activity.setContentView(LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(editor, LinearLayout.LayoutParams(-1, rowHeight))
                    addView(owner, LinearLayout.LayoutParams(-1, 0, 1f))
                    addView(chrome, LinearLayout.LayoutParams(-1, rowHeight))
                })
                actions = NativePageSelectionActions(owner, { true }, { copied.incrementAndGet() },
                    { selected.incrementAndGet() }, { cleared.incrementAndGet() })
            }
            try {
                await(scenario, "The owned keyboard fixture must be laid out and focused") {
                    owner.isAttachedToWindow && owner.width > 0 && owner.height > 0 && it.window.decorView.hasWindowFocus()
                }
                ui(scenario) { activity ->
                    val clipboard = activity.getSystemService(ClipboardManager::class.java)
                    previous = clipboard.primaryClip
                    check(previous?.let { clip -> (0 until clip.itemCount).all {
                        val item = clip.getItemAt(it); item.text != null && item.uri == null && item.intent == null
                    } } != false) { "Keyboard copy test requires a restorable plain-text clipboard" }
                    clipboard.setPrimaryClip(ClipData.newPlainText(sentinel, sentinel))
                    captured = true
                    // Escape belongs to the native focused control. Android versions may clear
                    // TextView focus or dismiss its text action mode; record that actual behavior
                    // before the document-selection callback is installed.
                    nativeEditorOutcome = editorCommands(activity, "Without document selection")
                    nativeChromeOutcome = chromeCommands(activity, "Without document selection")
                    counters(0, 0, 0)
                    // The toolbar-present copy must produce a fresh clipboard change of its own.
                    clipboard.setPrimaryClip(ClipData.newPlainText(sentinel, sentinel))
                    actions.show(Rect(owner.width / 3, owner.height / 3, owner.width * 2 / 3, owner.height / 2), true)
                }
                await(scenario, "Selection controls must be visible before ownership checks") { button(it, "Copy") != null }
                ui(scenario) { activity ->
                    assertEquals("Document selection must preserve the native editor's key handling, Escape focus and range",
                        nativeEditorOutcome, editorCommands(activity, "With document selection"))
                    counters(0, 0, 0)
                    assertNotNull("Editor Escape must not dismiss document selection controls", button(activity, "Copy"))
                }
                await(scenario, "The focused editor must own the actual clipboard copy") { activity ->
                    val clip = activity.getSystemService(ClipboardManager::class.java).primaryClip
                    clip?.itemCount == 1 && clip.getItemAt(0).text?.toString() == authored
                }
                ui(scenario) { activity ->
                    assertEquals("Document selection must preserve native chrome key handling and Escape focus",
                        nativeChromeOutcome, chromeCommands(activity, "With document selection"))
                    counters(0, 0, 0)
                    assertNotNull(button(activity, "Copy"))
                    assertTrue(owner.requestFocusFromTouch())
                    assertTrue(shortcut(activity, KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON))
                    assertTrue(shortcut(activity, KeyEvent.KEYCODE_A, KeyEvent.META_META_ON))
                    counters(1, 1, 0)
                    assertTrue("Tab must enter visible selection actions", key(activity, KeyEvent.KEYCODE_TAB))
                    val copy = requireNotNull(button(activity, "Copy"))
                    val selectAll = requireNotNull(button(activity, "Select all"))
                    val clear = requireNotNull(button(activity, "Clear"))
                    assertTrue(copy.hasFocus())
                    assertFalse("Reverse Tab must delegate at the first action", key(activity, KeyEvent.KEYCODE_TAB, KeyEvent.META_SHIFT_ON))
                    val previousTarget = requireNotNull(copy.focusSearch(View.FOCUS_BACKWARD))
                    assertTrue(previousTarget === owner || previousTarget === editor || previousTarget === chrome)
                    assertTrue(key(activity, KeyEvent.KEYCODE_TAB))
                    assertTrue(selectAll.hasFocus())
                    assertTrue(key(activity, KeyEvent.KEYCODE_TAB))
                    assertTrue(clear.hasFocus())
                    // Window callbacks precede ViewRoot's focus-navigation stage: delegate the last
                    // Tab, then follow the actual native focus graph without selecting a test target.
                    assertFalse("Forward Tab must delegate at the last action", key(activity, KeyEvent.KEYCODE_TAB))
                    val next = requireNotNull(clear.focusSearch(View.FOCUS_FORWARD))
                    assertTrue("Native Tab order must leave the panel", next === chrome || next === editor)
                    assertTrue(next.requestFocusFromTouch())
                    assertFalse(copy.hasFocus() || selectAll.hasFocus() || clear.hasFocus())
                    counters(1, 1, 0)
                    assertTrue(owner.requestFocusFromTouch())
                    owner.translationX = activity.window.decorView.width * 2f
                }
                await(scenario, "A completely clipped reading pane must hide its actions") { button(it, "Copy") == null }
                ui(scenario) { activity ->
                    assertTrue("Clipping must exercise a shown owner", owner.isShown)
                    assertFalse(owner.getGlobalVisibleRect(Rect()))
                    assertTrue(owner.requestFocusFromTouch())
                    unrelatedCommands(activity)
                    counters(1, 1, 0)
                    owner.translationX = 0f
                    actions.show(Rect(20, 20, 100, 50), true, ReaderSelectionToolbarInsets(top = owner.height))
                }
                await(scenario, "A fully inset pane must keep selection actions hidden") { button(it, "Copy") == null }
                ui(scenario) { activity ->
                    assertTrue(owner.getGlobalVisibleRect(Rect()))
                    assertTrue(owner.requestFocusFromTouch())
                    unrelatedCommands(activity)
                    counters(1, 1, 0)
                    actions.show(Rect(20, 20, 100, 50), true)
                }
                await(scenario, "Restoring the visible pane must restore selection actions") { button(it, "Copy") != null }
                ui(scenario) { activity ->
                    assertTrue(owner.requestFocusFromTouch())
                    assertTrue(shortcut(activity, KeyEvent.KEYCODE_C, KeyEvent.META_META_ON))
                    assertTrue(shortcut(activity, KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON))
                    assertTrue(key(activity, KeyEvent.KEYCODE_ESCAPE))
                    counters(2, 2, 1)
                    assertNull(button(activity, "Copy"))
                }
            } finally { ui(scenario) { activity ->
                try { actions.close() } finally {
                    if (captured) {
                        val clipboard = activity.getSystemService(ClipboardManager::class.java)
                        val clip = clipboard.primaryClip
                        if (clip?.itemCount == 1 && clip.getItemAt(0).let {
                            it.uri == null && it.intent == null && it.text?.toString() in setOf(sentinel, authored)
                        }) previous?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip()
                    }
                }
            } }
        }
    }

    private data class NativeKeyOutcome(
        val handled: List<Boolean>,
        val focused: View?,
        val selectionStart: Int,
        val selectionEnd: Int,
    )

    private fun unrelatedCommands(activity: ReaderTestActivity) {
        for (modifier in listOf(KeyEvent.META_CTRL_ON, KeyEvent.META_META_ON)) {
            shortcut(activity, KeyEvent.KEYCODE_C, modifier)
            shortcut(activity, KeyEvent.KEYCODE_A, modifier)
        }
        key(activity, KeyEvent.KEYCODE_ESCAPE)
    }

    private fun shortcut(activity: ReaderTestActivity, code: Int, modifiers: Int): Boolean {
        val time = SystemClock.uptimeMillis()
        val consumed = activity.window.callback.dispatchKeyShortcutEvent(KeyEvent(time, time, KeyEvent.ACTION_DOWN, code, 0, modifiers))
        activity.window.callback.dispatchKeyEvent(KeyEvent(time, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, modifiers))
        return consumed
    }

    private fun key(activity: ReaderTestActivity, code: Int, modifiers: Int = 0): Boolean {
        val time = SystemClock.uptimeMillis()
        val consumed = activity.window.callback.dispatchKeyEvent(KeyEvent(time, time, KeyEvent.ACTION_DOWN, code, 0, modifiers))
        activity.window.callback.dispatchKeyEvent(KeyEvent(time, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, modifiers))
        return consumed
    }

    /** Inspect only the admitted activity's ordinary owner tree; no platform menu internals. */
    private fun button(activity: ReaderTestActivity, label: String): View? =
        activity.testViewWindows().mapNotNull { nativeTestTextAction(it, label) }
            .singleOrNull { it.isShown && it.isAttachedToWindow &&
                it.width > 0 && it.height > 0 && it.measuredWidth > 0 && it.measuredHeight > 0 &&
                it.getGlobalVisibleRect(Rect()) }

    private fun ui(scenario: ActivityScenario<ReaderTestActivity>, action: (ReaderTestActivity) -> Unit) =
        scenario.onActivity { activity -> activity.verifyTestDisplay(); action(activity) }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, message: String,
        predicate: (ReaderTestActivity) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5000
        while (true) {
            var ready = false
            ui(scenario) { ready = predicate(it) }
            if (ready) return
            assertTrue(message, SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(20)
        }
    }
}
