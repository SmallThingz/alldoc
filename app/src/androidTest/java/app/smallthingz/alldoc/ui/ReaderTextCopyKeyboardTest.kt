package app.smallthingz.alldoc.ui

import android.view.KeyEvent as AndroidKeyEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Android key objects exercise the adapter's production handler; no global clipboard is changed. */
@RunWith(AndroidJUnit4::class)
class ReaderTextCopyKeyboardTest {
    @Test fun copyChordsPublishTheCanonicalRangeOnlyOnce() {
        val source = "left  right"
        val keys = NativeTextSelectionKeys()
        val copied = ArrayList<String>()
        val chords = listOf(
            AndroidKeyEvent.KEYCODE_C to AndroidKeyEvent.META_CTRL_ON,
            AndroidKeyEvent.KEYCODE_C to AndroidKeyEvent.META_META_ON,
            AndroidKeyEvent.KEYCODE_INSERT to AndroidKeyEvent.META_CTRL_ON,
            AndroidKeyEvent.KEYCODE_COPY to 0,
        )
        for ((code, modifiers) in chords) {
            val before = copied.size
            val publish = { copied += requireNotNull(nativeSelectionCopy(source, 2, 8, 1024)); Unit }
            assertTrue(keys.onKeyEvent(event(AndroidKeyEvent.ACTION_DOWN, code, modifiers), true, true, publish))
            assertTrue(keys.onKeyEvent(event(AndroidKeyEvent.ACTION_DOWN, code, modifiers, repeat = 1), true, true, publish))
            // Modifier release before the character's up event must not leak an unmatched key-up.
            assertTrue(keys.onKeyEvent(event(AndroidKeyEvent.ACTION_UP, code), true, true, publish))
            assertEquals(before + 1, copied.size)
            assertEquals("ft  ri", copied.last())
        }
    }

    @Test fun copyKeysRespectDisabledAndLostFocusOwnershipAndResetHeldKeys() {
        val keys = NativeTextSelectionKeys()
        var writes = 0
        val publish = { writes++; Unit }
        val down = event(AndroidKeyEvent.ACTION_DOWN, AndroidKeyEvent.KEYCODE_C, AndroidKeyEvent.META_CTRL_ON)
        val up = event(AndroidKeyEvent.ACTION_UP, AndroidKeyEvent.KEYCODE_C)
        assertFalse(keys.onKeyEvent(down, false, true, publish))
        assertFalse(keys.onKeyEvent(down, true, false, publish))
        assertEquals(0, writes)
        assertTrue(keys.onKeyEvent(down, true, true, publish))
        assertEquals(1, writes)
        assertFalse(keys.onKeyEvent(up, true, false, publish))
        assertTrue(keys.onKeyEvent(down, true, true, publish))
        assertEquals(2, writes)
        keys.reset() // The adapter resets on ownership loss even when no key event is delivered.
        assertTrue(keys.onKeyEvent(down, true, true, publish))
        assertEquals(3, writes)
        assertTrue(keys.onKeyEvent(up, true, true, publish))
    }

    @Test fun copyRepeatsCannotAcquireOwnershipAfterDeniedDownOrFocusReset() {
        val keys = NativeTextSelectionKeys()
        var writes = 0
        val publish = { writes++; Unit }
        val down = event(AndroidKeyEvent.ACTION_DOWN, AndroidKeyEvent.KEYCODE_C, AndroidKeyEvent.META_CTRL_ON)
        val repeat = event(AndroidKeyEvent.ACTION_DOWN, AndroidKeyEvent.KEYCODE_C,
            AndroidKeyEvent.META_CTRL_ON, repeat = 1)
        val up = event(AndroidKeyEvent.ACTION_UP, AndroidKeyEvent.KEYCODE_C)
        assertFalse(keys.onKeyEvent(down, false, true, publish))
        assertFalse(keys.onKeyEvent(repeat, true, true, publish))
        assertFalse(keys.onKeyEvent(down, true, false, publish))
        assertFalse(keys.onKeyEvent(repeat, true, true, publish))
        assertEquals(0, writes)

        assertTrue(keys.onKeyEvent(down, true, true, publish))
        assertTrue(keys.onKeyEvent(repeat, true, true, publish))
        assertEquals(1, writes)
        keys.reset() // Models window/container focus loss without a key event.
        assertFalse(keys.onKeyEvent(repeat, true, true, publish))
        assertFalse(keys.onKeyEvent(up, true, true, publish))
        assertEquals(1, writes)

        assertTrue(keys.onKeyEvent(down, true, true, publish))
        assertFalse(keys.onKeyEvent(repeat, true, false, publish))
        assertFalse(keys.onKeyEvent(repeat, true, true, publish))
        assertEquals(2, writes)
        assertTrue(keys.onKeyEvent(down, true, true, publish))
        assertTrue(keys.onKeyEvent(up, true, true, publish))
        assertEquals(3, writes)
    }

    @Test fun pageSelectAllChordsOwnOnePressAndCannotRestartAfterFocusOrActivityLoss() {
        val keys = NativeTextSelectionKeys()
        var selected = 0
        val copy = { fail("Select all must not publish Copy") }
        val all = { selected++; Unit }
        for (modifiers in listOf(AndroidKeyEvent.META_CTRL_ON, AndroidKeyEvent.META_META_ON)) {
            val down = event(AndroidKeyEvent.ACTION_DOWN, AndroidKeyEvent.KEYCODE_A, modifiers)
            val repeat = event(AndroidKeyEvent.ACTION_DOWN, AndroidKeyEvent.KEYCODE_A, modifiers, repeat = 1)
            val up = event(AndroidKeyEvent.ACTION_UP, AndroidKeyEvent.KEYCODE_A)
            val before = selected
            assertFalse(keys.onKeyEvent(down, false, true, copy, all))
            assertFalse(keys.onKeyEvent(repeat, true, true, copy, all))
            assertFalse(keys.onKeyEvent(down, true, false, copy, all))
            assertFalse(keys.onKeyEvent(repeat, true, true, copy, all))
            assertEquals(before, selected)
            assertTrue(keys.onKeyEvent(down, true, true, copy, all))
            assertTrue(keys.onKeyEvent(repeat, true, true, copy, all))
            assertTrue(keys.onKeyEvent(up, true, true, copy, all))
            assertFalse(keys.onKeyEvent(up, true, true, copy, all))
            assertEquals(before + 1, selected)
            assertTrue(keys.onKeyEvent(down, true, true, copy, all))
            keys.reset() // Page/window focus can leave without delivering key-up.
            assertFalse(keys.onKeyEvent(repeat, true, true, copy, all))
            assertFalse(keys.onKeyEvent(up, true, true, copy, all))
            assertTrue(keys.onKeyEvent(down, true, true, copy, all))
            assertFalse(keys.onKeyEvent(repeat, false, true, copy, all))
            assertFalse(keys.onKeyEvent(repeat, true, true, copy, all))
            assertFalse(keys.onKeyEvent(up, true, true, copy, all))
            assertEquals(before + 3, selected)
            assertFalse(keys.onKeyEvent(down, true, true, copy, selectAll = null))
            assertFalse(keys.onKeyEvent(repeat, true, true, copy, all))
            assertEquals(before + 3, selected)
        }
    }

    @Test fun freshCopyDownSupersedesALostReleaseOnlyForItsOwnDevice() {
        val keys = NativeTextSelectionKeys()
        var copies = 0
        fun dispatch(action: Int, downTime: Long, device: Int = 7, repeat: Int = 0, ctrl: Boolean = true): Boolean {
            val event = AndroidKeyEvent(downTime, downTime + repeat, action, AndroidKeyEvent.KEYCODE_C, repeat,
                if (ctrl) AndroidKeyEvent.META_CTRL_ON else 0, device, 0)
            return keys.onKeyEvent(event, true, true, { copies++; Unit })
        }
        assertTrue(dispatch(AndroidKeyEvent.ACTION_DOWN, 10))
        assertTrue(dispatch(AndroidKeyEvent.ACTION_DOWN, 10, device = 8))
        assertTrue(dispatch(AndroidKeyEvent.ACTION_DOWN, 20)) // No UP for the first press.
        assertFalse(dispatch(AndroidKeyEvent.ACTION_UP, 10))
        assertFalse(dispatch(AndroidKeyEvent.ACTION_DOWN, 10, repeat = 1))
        assertTrue(dispatch(AndroidKeyEvent.ACTION_DOWN, 20, repeat = 1))
        assertTrue(dispatch(AndroidKeyEvent.ACTION_UP, 20, ctrl = false))
        assertTrue(dispatch(AndroidKeyEvent.ACTION_UP, 10, device = 8))
        assertEquals(3, copies)

        assertTrue(dispatch(AndroidKeyEvent.ACTION_DOWN, 30))
        assertFalse(dispatch(AndroidKeyEvent.ACTION_DOWN, 40, ctrl = false))
        assertFalse(dispatch(AndroidKeyEvent.ACTION_UP, 30))
        assertFalse(dispatch(AndroidKeyEvent.ACTION_UP, 40, ctrl = false))
        assertEquals(4, copies)
    }

    @Test fun nonCopyChordsAndUnmatchedKeyUpDoNotPublish() {
        val keys = NativeTextSelectionKeys()
        val forbidden = { fail("Non-copy event published a clipboard value") }
        assertFalse(keys.onKeyEvent(event(AndroidKeyEvent.ACTION_UP, AndroidKeyEvent.KEYCODE_C,
            AndroidKeyEvent.META_CTRL_ON), true, true, forbidden))
        for ((code, modifiers) in listOf(
            AndroidKeyEvent.KEYCODE_C to 0,
            AndroidKeyEvent.KEYCODE_C to (AndroidKeyEvent.META_CTRL_ON or AndroidKeyEvent.META_ALT_ON),
            AndroidKeyEvent.KEYCODE_C to (AndroidKeyEvent.META_META_ON or AndroidKeyEvent.META_ALT_ON),
            AndroidKeyEvent.KEYCODE_C to (AndroidKeyEvent.META_META_ON or AndroidKeyEvent.META_SHIFT_ON),
            AndroidKeyEvent.KEYCODE_V to AndroidKeyEvent.META_CTRL_ON,
        )) {
            assertFalse(keys.onKeyEvent(event(AndroidKeyEvent.ACTION_DOWN, code, modifiers), true, true, forbidden))
        }
    }

    private fun event(action: Int, code: Int, modifiers: Int = 0, repeat: Int = 0): AndroidKeyEvent =
        AndroidKeyEvent(1L, 2L, action, code, repeat, modifiers)
}
