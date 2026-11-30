package app.smallthingz.alldoc.ui

import android.view.KeyEvent

/** Tracks each accepted physical press so repeats and unmatched releases cannot trigger actions. */
internal class NativeTextSelectionKeys {
    private data class Key(val device: Int, val code: Int)
    private val pressed = HashMap<Key, Long>()

    fun reset() = pressed.clear()

    fun onKeyEvent(event: KeyEvent, enabled: Boolean, focused: Boolean,
        copy: (() -> Unit)?, selectAll: (() -> Unit)? = null): Boolean {
        if (!enabled || !focused) { reset(); return false }
        val key = Key(event.deviceId, event.keyCode)
        val heldSince = pressed[key]
        if (event.action == KeyEvent.ACTION_UP) {
            if (heldSince != event.downTime) return false
            pressed.remove(key)
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (heldSince == event.downTime) return true
        if (event.repeatCount != 0) return false
        // A fresh down supersedes a lost release, even if this new chord is not ours.
        pressed.remove(key)
        if (event.isAltPressed || event.isShiftPressed) return false
        val command = event.isCtrlPressed || event.isMetaPressed
        val action = when {
            event.keyCode == KeyEvent.KEYCODE_A && command -> selectAll
            event.keyCode == KeyEvent.KEYCODE_C && command -> copy
            event.keyCode == KeyEvent.KEYCODE_INSERT && event.isCtrlPressed && !event.isMetaPressed -> copy
            event.keyCode == KeyEvent.KEYCODE_COPY && !event.isCtrlPressed && !event.isMetaPressed -> copy
            else -> null
        } ?: return false
        pressed[key] = event.downTime
        action()
        return true
    }
}
