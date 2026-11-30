package app.smallthingz.alldoc.ui

import android.view.KeyEvent
import android.view.View
import android.view.Window
import androidx.lifecycle.Lifecycle

/** Window-wide Ctrl+F remains available even when no document child has focus. */
internal class NativeReaderFindShortcut(
    private val window: Window,
    private val view: View,
    private val lifecycle: Lifecycle,
    private val allowed: () -> Boolean,
    private val onFind: () -> Unit,
    private val onTab: ((reverse: Boolean) -> Boolean)? = null,
) {
    private val previous = window.callback
    private var attached = true
    private var pressed = false
    private var tabPressed = false
    private val callback = object : Window.Callback by previous {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean = handle(event) || previous.dispatchKeyEvent(event)
        override fun dispatchKeyShortcutEvent(event: KeyEvent): Boolean = handle(event) || previous.dispatchKeyShortcutEvent(event)
    }

    init { window.callback = callback }

    private fun handle(event: KeyEvent): Boolean {
        if (!attached || !view.isAttachedToWindow || !view.hasWindowFocus() ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            pressed = false
            tabPressed = false
            return false
        }
        if (event.keyCode == KeyEvent.KEYCODE_TAB) {
            if (event.action == KeyEvent.ACTION_UP) {
                val owned = tabPressed
                tabPressed = false
                return owned
            }
            if (event.action != KeyEvent.ACTION_DOWN || event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) return false
            val handled = onTab?.invoke(event.isShiftPressed) == true
            tabPressed = handled
            return handled
        }
        if (event.keyCode != KeyEvent.KEYCODE_F) return false
        if (!allowed()) { pressed = false; return false }
        if (event.action == KeyEvent.ACTION_UP) {
            val owned = pressed
            pressed = false
            return owned
        }
        if (event.action != KeyEvent.ACTION_DOWN || !event.hasModifiers(KeyEvent.META_CTRL_ON)) return false
        if (!pressed || event.repeatCount == 0) onFind()
        pressed = true
        return true
    }

    fun dispose() {
        attached = false
        pressed = false
        tabPressed = false
        if (window.callback === callback) window.callback = previous
    }
}
