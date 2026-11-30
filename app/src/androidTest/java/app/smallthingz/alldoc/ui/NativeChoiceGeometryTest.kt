package app.smallthingz.alldoc.ui

import android.graphics.Color
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import smallthingz.ui.components.ChoiceArrangement
import smallthingz.ui.components.NativeChoice
import smallthingz.ui.components.NativeSegmentedChoice
import smallthingz.ui.controls.ControlPalette
import kotlin.math.roundToInt

/**
 * Mounted-window regression using the existing owned test Activity.
 * Reuses the existing owned Activity launch path without opening a document.
 * Activity dispatch here qualifies component/window routing, not physical keyboard input.
 */
class NativeChoiceGeometryTest {
    @Test
    fun reorderedRowsDoNotSelectFromOldGeometryBeforeLayout() {
        for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
            for (aEnabled in listOf(true, false)) mounted(direction) { fixture ->
                fixture.onMain { activity ->
                    fixture.assertOriginalRows()
                    val a = checkNotNull(fixture.group.choiceView("a"))
                    val b = checkNotNull(fixture.group.choiceView("b"))
                    val c = checkNotNull(fixture.group.choiceView("c"))
                    assertTrue(b.requestFocusFromTouch())
                    assertTrue(b.hasFocus())
                    fixture.group.bind(fixture.reordered(aEnabled), "b")
                    assertSame(a, fixture.group.choiceView("a"))
                    assertSame(b, fixture.group.choiceView("b"))
                    assertSame(c, fixture.group.choiceView("c"))
                    assertTrue("Rebinding must retain the focused enabled node", b.hasFocus())
                    assertTrue("The traversal has not run within this callback", fixture.group.isLayoutRequested)

                    // No wait or second onActivity callback may occur between bind and this key.
                    val downTime = SystemClock.uptimeMillis()
                    activity.dispatchKeyEvent(key(KeyEvent.ACTION_DOWN, downTime))
                    activity.dispatchKeyEvent(key(KeyEvent.ACTION_UP, downTime))
                    // The component declines stale row navigation. Android may still move focus
                    // using the current rendered bounds, so do not prescribe that fallback result.
                    assertEquals("Stale indexed rows must not activate a destination", emptyList<String>(), fixture.requests)
                    assertEquals("b", fixture.group.selectedId)
                }
                fixture.awaitLayout()
                fixture.onMain { activity ->
                    fixture.assertReorderedRows()
                    val b = checkNotNull(fixture.group.choiceView("b"))
                    val target = if (aEnabled) "a" else "c"
                    assertTrue(b.requestFocusFromTouch())
                    val downTime = SystemClock.uptimeMillis()
                    assertTrue(activity.dispatchKeyEvent(key(KeyEvent.ACTION_DOWN, downTime)))
                    assertTrue(activity.dispatchKeyEvent(key(KeyEvent.ACTION_UP, downTime)))
                    assertTrue("Navigation must use the newly laid-out rows", checkNotNull(fixture.group.choiceView(target)).hasFocus())
                    assertEquals(listOf(target), fixture.requests)
                }
            }
        }
    }

    @Test
    fun acceptedNavigationKeyUpRemainsConsumedAcrossStructuralBind() {
        for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) mounted(direction) { fixture ->
            fixture.onMain { activity ->
                fixture.assertOriginalRows()
                val a = checkNotNull(fixture.group.choiceView("a"))
                assertTrue(a.requestFocusFromTouch())
                val downTime = SystemClock.uptimeMillis()
                assertTrue(activity.dispatchKeyEvent(key(KeyEvent.ACTION_DOWN, downTime)))
                assertEquals(1, fixture.requests.size)
                val focused = checkNotNull(fixture.group.findFocus())
                fixture.group.bind(fixture.reordered(aEnabled = true), "b")
                assertSame("The accepted key's target remains the same native node", focused, fixture.group.findFocus())
                assertTrue("Invalidating geometry must not orphan an accepted key sequence",
                    activity.dispatchKeyEvent(key(KeyEvent.ACTION_UP, downTime)))
                assertEquals("Key release must not activate twice", 1, fixture.requests.size)
            }
        }
    }

    private fun mounted(direction: Int, block: (Fixture) -> Unit) {
        val supplied = InstrumentationRegistry.getArguments().getString("alldocDeadlineElapsedMs")?.let {
            requireNotNull(it.toLongOrNull()) { "alldocDeadlineElapsedMs must be an elapsed-time deadline" }
        }
        val deadline = supplied ?: Long.MAX_VALUE
        check(deadline > SystemClock.elapsedRealtime()) { "The supplied reader deadline has expired" }
        launchReaderTestActivity().use { scenario ->
            val fixture = Fixture(scenario, deadline)
            try {
                fixture.onMain { activity ->
                    fixture.root = FrameLayout(activity)
                    fixture.group = NativeSegmentedChoice(activity, palette,
                        arrangement = ChoiceArrangement.Wrap, activateOnFocusNavigation = true).apply {
                        layoutDirection = direction
                        onSelectionRequest = { id -> fixture.requests += id; true }
                        bind(fixture.initial, "b")
                    }
                    val width = (240f * activity.resources.displayMetrics.density).roundToInt()
                    fixture.root.addView(fixture.group, FrameLayout.LayoutParams(width, FrameLayout.LayoutParams.WRAP_CONTENT))
                    activity.setContentView(fixture.root)
                }
                fixture.awaitLayout()
                fixture.onMain {
                    assertTrue("The owned window must contain the fixture width", fixture.root.width >= fixture.group.width)
                }
                block(fixture)
            } finally {
                fixture.dispose()
            }
        }
    }

    private class Fixture(val scenario: ActivityScenario<ReaderTestActivity>, private val deadline: Long) {
        lateinit var root: FrameLayout
        lateinit var group: NativeSegmentedChoice
        val requests = mutableListOf<String>()
        val initial = listOf(
            NativeChoice("a", "A very wide destination ".repeat(3)),
            NativeChoice("b", "B"), NativeChoice("c", "C"),
        )

        fun reordered(aEnabled: Boolean) = listOf(initial[1], initial[0].copy(enabled = aEnabled), initial[2])

        fun dispose() = scenario.onActivity {
            if (::group.isInitialized) group.close()
            if (::root.isInitialized) root.removeAllViews()
        }

        fun onMain(block: (ReaderTestActivity) -> Unit) {
            assertTrue("The shared reader deadline expired", SystemClock.elapsedRealtime() < deadline)
            scenario.onActivity { block(it) }
        }

        fun awaitLayout() {
            while (true) {
                assertTrue("The supplied reader deadline expired while awaiting window/layout", SystemClock.elapsedRealtime() < deadline)
                var ready = false
                onMain {
                    ready = group.isAttachedToWindow && group.hasWindowFocus() && group.isShown &&
                        group.width > 0 && group.height > 0 && !group.isLayoutRequested
                }
                if (ready) return
                Thread.sleep(20)
            }
        }

        fun assertOriginalRows() {
            val a = checkNotNull(group.choiceView("a"))
            val b = checkNotNull(group.choiceView("b"))
            val c = checkNotNull(group.choiceView("c"))
            assertEquals("Long A must occupy one full row", group.width, a.width)
            assertTrue(a.bottom <= b.top)
            assertEquals("B and C must share the next row", b.top, c.top)
            assertTrue(if (group.layoutDirection == View.LAYOUT_DIRECTION_RTL) b.left > c.left else b.left < c.left)
        }

        fun assertReorderedRows() {
            val a = checkNotNull(group.choiceView("a"))
            val b = checkNotNull(group.choiceView("b"))
            val c = checkNotNull(group.choiceView("c"))
            assertEquals(group.width, a.width)
            assertTrue("B must be above the full-width A row", b.bottom <= a.top)
            assertTrue("C must follow A", a.bottom <= c.top)
        }
    }

    private fun key(action: Int, downTime: Long) =
        KeyEvent(downTime, SystemClock.uptimeMillis(), action, KeyEvent.KEYCODE_DPAD_DOWN, 0)

    private val palette = ControlPalette(
        surface = Color.WHITE, raised = 0xffeeeeee.toInt(), content = Color.BLACK,
        muted = 0xff606060.toInt(), accent = 0xff3458a0.toInt(), onAccent = Color.WHITE,
        selection = 0xffdbe5ff.toInt(), outline = 0xffa0a0a0.toInt(),
    )
}
