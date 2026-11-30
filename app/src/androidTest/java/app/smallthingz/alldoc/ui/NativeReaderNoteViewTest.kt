package app.smallthingz.alldoc.ui

import android.graphics.Color
import android.text.Selection
import android.text.Spannable
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import smallthingz.ui.components.NativeMaterialButtonView
import android.widget.FrameLayout
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeReaderNoteViewTest {
    @get:Rule val persistence = ReaderActivityPersistenceRule()

    @Test fun unchangedNoteKeepsSelectionAndInactiveOrChangedNoteClearsIt() {
        launchReaderTestActivity().use { scenario ->
            lateinit var row: NativeReaderNoteView
            scenario.onActivity { activity ->
                row = NativeReaderNoteView(activity)
                activity.setContentView(row)
                bind(row, "A selectable note")
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity {
                val text = row.getChildAt(1) as TextView
                Selection.setSelection(text.text as Spannable, 2, 7)
                bind(row, "A selectable note")
                assertEquals(2, text.selectionStart)
                assertEquals(7, text.selectionEnd)
                bind(row, "A selectable note", active = false)
                assertEquals(-1, text.selectionStart)
                assertFalse(text.isEnabled)
                assertFalse(text.onTextContextMenuItem(android.R.id.copy))
                bind(row, "A different note")
                assertEquals("A different note", text.text.toString())
                assertEquals(-1, text.selectionStart)
            }
        }
    }

    @Test fun pageActionFollowsCurrentBindingAndCannotRunWhenBlockedDetachedOrReleased() {
        launchReaderTestActivity().use { scenario ->
            lateinit var row: NativeReaderNoteView
            lateinit var host: FrameLayout
            var allowed = true
            val pages = mutableListOf<Int>()
            scenario.onActivity { activity ->
                row = NativeReaderNoteView(activity)
                host = FrameLayout(activity).apply { addView(row) }
                activity.setContentView(host)
                bind(row, "First note", page = 1, allowed = { allowed }, onPage = pages::add)
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity {
                val action = row.getChildAt(2) as NativeMaterialButtonView
                assertTrue(action.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                assertEquals(listOf(1), pages)
                assertTrue(action.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
                bind(row, "Second note", page = 2, allowed = { allowed }, onPage = pages::add)
                action.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                assertEquals(listOf(1), pages)
                assertEquals("Page 3", action.label.getText())
                allowed = false
                action.performClick()
                assertEquals(listOf(1), pages)
                allowed = true
                assertTrue(action.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
                bind(row, "Second note", page = 2, allowed = { allowed }, onPage = pages::add)
                assertTrue(action.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)))
                assertEquals(listOf(1, 2), pages)
                host.removeView(row)
                action.performClick()
                assertEquals(listOf(1, 2), pages)
                host.addView(row)
                row.release()
                action.performClick()
                assertEquals(listOf(1, 2), pages)
            }
        }
    }

    @Test fun stoppedOwnerCannotCopyOrNavigateThroughRetainedViews() {
        launchReaderTestActivity().use { scenario ->
            lateinit var row: NativeReaderNoteView
            val pages = mutableListOf<Int>()
            scenario.onActivity { activity ->
                row = NativeReaderNoteView(activity)
                activity.setContentView(row)
                bind(row, "A selected note", page = 1, onPage = { pages.add(it) })
                Selection.setSelection((row.getChildAt(1) as TextView).text as Spannable, 0, 4)
            }
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.onActivity {
                assertFalse((row.getChildAt(1) as TextView).onTextContextMenuItem(android.R.id.copy))
                row.getChildAt(2).performClick()
                assertTrue(pages.isEmpty())
            }
        }
    }

    private fun bind(row: NativeReaderNoteView, text: String, page: Int? = null, active: Boolean = true,
        allowed: () -> Boolean = { true }, onPage: (Int) -> Unit = {}) {
        row.bind("Author", text, page, active, allowed, onPage, Color.BLACK, Color.DKGRAY,
            Color.BLUE, Color.GRAY, 42f, 60, 36f, 42f)
    }
}
