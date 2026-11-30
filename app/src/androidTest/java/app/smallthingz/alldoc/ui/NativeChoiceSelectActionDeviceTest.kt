package app.smallthingz.alldoc.ui

import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ReaderTestActivity
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeChip
import smallthingz.ui.components.NativeChoice
import smallthingz.ui.components.NativeChoiceSemantics
import smallthingz.ui.components.NativeChoiceStyle
import smallthingz.ui.components.NativeColorScheme
import smallthingz.ui.components.NativeInputGate
import smallthingz.ui.components.NativeSegmentedChoice

@RunWith(AndroidJUnit4::class)
class NativeChoiceSelectActionDeviceTest {
    @get:Rule val deadline = ReaderNativePortDeadline()

    @Test fun repeatedSelectKeepsCheckedRadioAndDoesNotRepeatOwnerCallback() = withChoices { scenario ->
        scenario.onActivity {
            val first = checkNotNull(choices.choiceView("a"))
            val second = checkNotNull(choices.choiceView("b"))
            assertTrue(first.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
            assertEquals("a", choices.selectedId)
            assertEquals(listOf("a"), requests)
            assertSelectedRadio(first)

            assertTrue(first.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
            assertEquals("a", choices.selectedId)
            assertEquals(listOf("a"), requests)
            assertSelectedRadio(first)

            assertTrue(second.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
            assertEquals("b", choices.selectedId)
            assertEquals(listOf("a", "b"), requests)
            assertFalse(first.isChecked)
            assertSelectedRadio(second)
        }
    }

    @Test fun pointerAndAccessibilityClickStillToggleOffForTextOnlyAnswer() = withChoices { scenario ->
        lateinit var first: NativeChip
        scenario.onActivity { first = checkNotNull(choices.choiceView("a")) }
        tap(scenario, this, first, 1)
        scenario.onActivity {
            assertEquals("a", choices.selectedId)
            assertTrue(first.isChecked)
            assertEquals(listOf("a"), requests)
        }
        tap(scenario, this, first, 2)
        scenario.onActivity {
            assertNull(choices.selectedId)
            assertFalse(first.isChecked)
            assertEquals(listOf("a", "a"), requests)

            repeat(2) { assertTrue(first.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)) }
            assertNull(choices.selectedId)
            assertFalse(first.isChecked)
            assertEquals(listOf("a", "a", "a", "a"), requests)
        }
    }

    @Test fun selectedRadioStillRejectsDisabledAndClosedActions() = withChoices { scenario ->
        scenario.onActivity {
            val first = checkNotNull(choices.choiceView("a"))
            assertTrue(first.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
            choices.isEnabled = false
            assertFalse(first.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
            assertEquals("a", choices.selectedId)
            assertEquals(listOf("a"), requests)
            choices.isEnabled = true
            assertTrue(first.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
            assertEquals(listOf("a"), requests)

            choices.close()
            assertFalse(first.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
            assertFalse(first.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            assertEquals("a", choices.selectedId)
            assertEquals(listOf("a"), requests)
        }
    }

    @Test fun enabledChipsRespectRejectingAncestorBeforeSelectedNoOp() = withChoices { scenario ->
        scenario.onActivity {
            val first = checkNotNull(choices.choiceView("a"))
            val second = checkNotNull(choices.choiceView("b"))
            assertTrue(first.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
            acceptsNativeInput = false
            assertTrue(isEnabled && choices.isEnabled)
            for (chip in listOf(first, second)) {
                assertTrue(chip.isEnabled)
                assertTrue(chip.isAttachedToWindow && chip.isShown && chip.hasWindowFocus())
                assertFalse(chip.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
                assertFalse(chip.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            }
            assertEquals("a", choices.selectedId)
            assertTrue(first.isChecked)
            assertFalse(second.isChecked)
            assertEquals(listOf("a"), requests)

            acceptsNativeInput = true
            assertTrue(first.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
            assertEquals(listOf("a"), requests)
            assertTrue(second.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
            assertEquals("b", choices.selectedId)
            assertEquals(listOf("a", "b"), requests)
        }
    }

    private fun assertSelectedRadio(chip: NativeChip) {
        assertTrue(chip.isChecked)
        val node = chip.createAccessibilityNodeInfo()
        try {
            assertEquals("android.widget.RadioButton", node.className.toString())
            assertTrue(node.isCheckable)
            assertTrue(node.isChecked)
            assertTrue(node.isSelected)
            assertTrue(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SELECT })
        } finally { node.recycle() }
    }

    private class ChoiceHost(context: Context) : FrameLayout(context), NativeInputGate {
        override var acceptsNativeInput = true
        val requests = mutableListOf<String>()
        val choices = NativeSegmentedChoice(context, NativeColorScheme.fallback(false).settingsControls,
            NativeChoiceStyle(animateSelection = false), maxColumns = 1, fixedColumns = 1,
            activateOnFocusNavigation = false)

        init {
            val options = listOf(NativeChoice("a", "A", semantics = NativeChoiceSemantics.RADIO),
                NativeChoice("b", "B", semantics = NativeChoiceSemantics.RADIO))
            choices.bind(options, null)
            choices.onSelectionRequest = { id ->
                requests += id
                choices.bind(options, if (choices.selectedId == id) null else id)
                true
            }
            val width = (320 * resources.displayMetrics.density).roundToInt()
            addView(choices, FrameLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun withChoices(block: ChoiceHost.(ActivityScenario<ReaderTestActivity>) -> Unit) {
        launchReaderTestActivity().use { scenario ->
            lateinit var root: ChoiceHost
            scenario.onActivity { root = ChoiceHost(it) }
            try {
                scenario.onActivity { it.setContentView(root) }
                await(scenario) {
                    val minimumHeight = (48 * root.resources.displayMetrics.density).roundToInt()
                    !root.choices.isLayoutRequested && listOf("a", "b").all { id ->
                        val chip = checkNotNull(root.choices.choiceView(id))
                        chip.isAttachedToWindow && chip.isShown && chip.hasWindowFocus() &&
                            chip.width > 0 && chip.height >= minimumHeight
                    }
                }
                root.block(scenario)
            } finally {
                scenario.onActivity { root.choices.close() }
            }
        }
    }

    private fun tap(scenario: ActivityScenario<ReaderTestActivity>, root: ChoiceHost, chip: NativeChip,
        expectedRequests: Int) {
        val bounds = Rect()
        var downTime = 0L
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            scenario.onActivity {
                if (action == MotionEvent.ACTION_DOWN) {
                    assertTrue(chip.getLocalVisibleRect(bounds))
                    root.offsetDescendantRectToMyCoords(chip, bounds)
                    downTime = SystemClock.uptimeMillis()
                }
                val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                    bounds.exactCenterX(), bounds.exactCenterY(), 0)
                try {
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    assertTrue(root.dispatchTouchEvent(event))
                } finally { event.recycle() }
            }
            if (action == MotionEvent.ACTION_DOWN) SystemClock.sleep(16)
        }
        // View may post its click after UP. Wait off the UI thread before checking the exact history.
        await(scenario) { root.requests.size >= expectedRequests }
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, condition: () -> Boolean) {
        val end = deadline.conditionDeadline()
        while (true) {
            deadline.check(end)
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            SystemClock.sleep(16)
        }
    }
}
