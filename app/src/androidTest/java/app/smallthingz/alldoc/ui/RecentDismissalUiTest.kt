package app.smallthingz.alldoc.ui

import android.graphics.Color
import android.graphics.RectF
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.DocumentMetadata
import app.smallthingz.alldoc.state.DocumentState
import app.smallthingz.alldoc.state.StoredDocument
import app.smallthingz.alldoc.state.RecentDismissal
import app.smallthingz.alldoc.state.RecentUndoRestoration
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeChip

/** Real Home gestures/actions; durable CAS and original preservation are covered by DocumentStoreTest. */
@RunWith(AndroidJUnit4::class)
class RecentDismissalUiTest {
    private fun document(number: Int, title: String) = StoredDocument(number.toString(16).padStart(64, '0'),
        DocumentMetadata(title, "text/markdown", 10, "content://owned/$number", null), DocumentState(page = 3), 100L + number,
        recentRevision = number.toLong())
    private val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
        Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)

    private fun action(activity: ReaderTestActivity, title: String): Pair<() -> Boolean, RectF>? {
        val row = activity.nativeHomeRow(title, library = false) ?: return null
        val remove = nativeHomeAction(row, "Remove from Recents") ?: return null
        return remove to (nativeHomeBounds(row) ?: return null)
    }
    private fun find(root: View, label: String): View? {
        if (root.isShown && (root.contentDescription?.toString() == label || root is TextView && root.text.toString() == label)) return root
        if (root is ViewGroup) for (index in 0 until root.childCount) find(root.getChildAt(index), label)?.let { return it }
        return null
    }
    private fun await(condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 10_000
        while (!condition()) {
            assertTrue("Native Recents did not settle", SystemClock.uptimeMillis() < end)
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            SystemClock.sleep(16)
        }
    }

    private fun awaitReturnedPage(scenario: ActivityScenario<ReaderTestActivity>, home: NativeReaderHome,
        expectedContent: () -> Boolean) {
        val stable = AtomicInteger()
        var previousWidth = 0
        lateinit var listener: ViewTreeObserver.OnPreDrawListener
        scenario.onActivity { activity ->
            listener = ViewTreeObserver.OnPreDrawListener {
                val collection = activity.nativeHomeCollection(false)
                val width = collection?.width ?: 0
                val selected = (find(home, "Recents") as? NativeChip)?.isChecked == true
                if (width > 0 && selected) {
                    stable.set(if (width == previousWidth) stable.get() + 1 else 1)
                    if (stable.get() == 1) home.postInvalidateOnAnimation()
                } else stable.set(0)
                previousWidth = width
                true
            }
            home.viewTreeObserver.addOnPreDrawListener(listener)
            home.postInvalidateOnAnimation()
        }
        try { await { stable.get() >= 2 && expectedContent() } }
        finally { scenario.onActivity { if (home.viewTreeObserver.isAlive) home.viewTreeObserver.removeOnPreDrawListener(listener) } }
    }

    @Test fun removalKeyRequiresAnUncancelledPressOwnedByTheCurrentRow() {
        var current = document(1, "Keyboard removal.md")
        val removed = mutableListOf<StoredDocument>()
        launchReaderTestActivity().use { scenario ->
            lateinit var home: NativeReaderHome
            var created = false
            fun update() = home.render(NativeReaderHomeState(recent = listOf(current), colors = colors))
            fun currentRow(activity: ReaderTestActivity) = requireNotNull(activity.nativeHomeRow(current.title, library = false))
            fun key(row: View, action: Int, down: Long, device: Int = 7, repeat: Int = 0,
                modifiers: Int = 0, flags: Int = 0) = row.dispatchKeyEvent(android.view.KeyEvent(
                down, maxOf(down, SystemClock.uptimeMillis()), action, android.view.KeyEvent.KEYCODE_FORWARD_DEL,
                repeat, modifiers, device, 0, flags, InputDevice.SOURCE_KEYBOARD))
            fun awaitRow() = await {
                var ready = false
                scenario.onActivity { activity ->
                    ready = activity.nativeHomeRow(current.title, library = false)?.isShown == true &&
                        activity.nativeHomeCollection(false)?.isPointerInputAdmitted == true
                }
                ready
            }
            try {
                scenario.onActivity { activity ->
                    home = NativeReaderHome(activity).apply {
                        onDismissRecent = { item -> removed.add(item); true }
                    }
                    created = true
                    update()
                    activity.setContentView(home)
                }
                awaitRow()
                lateinit var pressedRow: View
                val beforeRebind = SystemClock.uptimeMillis()
                scenario.onActivity { activity ->
                    val row = currentRow(activity)
                    assertTrue(row.requestFocusFromTouch())
                    val first = SystemClock.uptimeMillis()
                    assertFalse("An unmatched release cannot remove a recent document",
                        key(row, android.view.KeyEvent.ACTION_UP, first))
                    assertFalse(key(row, android.view.KeyEvent.ACTION_DOWN, first,
                        modifiers = android.view.KeyEvent.META_CTRL_ON))
                    assertFalse(key(row, android.view.KeyEvent.ACTION_UP, first,
                        modifiers = android.view.KeyEvent.META_CTRL_ON))
                    assertTrue(key(row, android.view.KeyEvent.ACTION_DOWN, first + 1))
                    assertFalse("Canceled key-up retires its press without removal",
                        key(row, android.view.KeyEvent.ACTION_UP, first + 1, flags = android.view.KeyEvent.FLAG_CANCELED))
                    assertFalse(key(row, android.view.KeyEvent.ACTION_UP, first + 1))
                    assertTrue(key(row, android.view.KeyEvent.ACTION_DOWN, first + 2))
                    assertFalse("A different keyboard cannot release this press",
                        key(row, android.view.KeyEvent.ACTION_UP, first + 2, device = 8))
                    assertTrue(key(row, android.view.KeyEvent.ACTION_DOWN, first + 3))
                    assertFalse("A different press from the same keyboard is unowned",
                        key(row, android.view.KeyEvent.ACTION_UP, first + 4))
                    assertTrue(key(row, android.view.KeyEvent.ACTION_DOWN, first + 5))
                    row.clearFocus()
                    assertTrue(row.requestFocusFromTouch())
                    assertFalse("Returning focus does not revive a retired press",
                        key(row, android.view.KeyEvent.ACTION_UP, first + 5))
                    assertTrue(removed.isEmpty())
                    pressedRow = row
                    assertTrue(key(row, android.view.KeyEvent.ACTION_DOWN, beforeRebind))
                    current = current.copy(metadata = current.metadata.copy(title = "Rebound keyboard removal.md"),
                        recentRevision = current.recentRevision + 1)
                    update()
                }
                awaitRow()
                scenario.onActivity { activity ->
                    val row = currentRow(activity)
                    assertSame("The fixture rebinds the held physical row", pressedRow, row)
                    assertFalse("Old key-up cannot remove a newly bound document revision",
                        key(row, android.view.KeyEvent.ACTION_UP, beforeRebind))
                    assertTrue(removed.isEmpty())
                    assertTrue(row.requestFocusFromTouch())
                    val fresh = SystemClock.uptimeMillis()
                    assertTrue(key(row, android.view.KeyEvent.ACTION_DOWN, fresh))
                    assertTrue("Owned repeats are consumed without repeating removal",
                        key(row, android.view.KeyEvent.ACTION_DOWN, fresh, repeat = 1))
                    assertTrue(removed.isEmpty())
                    assertTrue(key(row, android.view.KeyEvent.ACTION_UP, fresh))
                    assertEquals(listOf(current), removed)
                    assertFalse(key(row, android.view.KeyEvent.ACTION_UP, fresh))
                    assertEquals("One ordinary completed press removes exactly once", 1, removed.size)
                }
            } finally { scenario.onActivity { if (created) home.release() } }
        }
    }

    @Test fun undoRestoresTheVisibleRowAtItsOriginalPartiallyClippedOffset() = undoGeometry(false)
    @Test fun undoDoesNotMoveAViewportTheUserScrolledAfterDismissal() = undoGeometry(true)

    private fun undoGeometry(moveAfterDismiss: Boolean) {
        val originals = (1..20).map { document(it, "Viewport document $it.md") }
        val first = originals.first()
        var history = originals
        var currentVisible = true
        var event: RecentUndoRestoration? = null
        val consumed = AtomicInteger()
        launchReaderTestActivity().use { scenario ->
            lateinit var home: NativeReaderHome
            lateinit var undo: Button
            fun update() = home.render(NativeReaderHomeState(recent = history, currentTitle = first.title,
                currentHash = first.hash, currentRecentVisible = currentVisible, recentUndoRestoration = event, colors = colors))
            scenario.onActivity { activity ->
                home = NativeReaderHome(activity)
                undo = Button(activity).apply { text = "Undo"; visibility = View.GONE }
                home.onRecentUndoRestorationConsumed = { expected ->
                    if (event != expected) false else { event = null; consumed.incrementAndGet(); true }
                }
                home.onDismissRecent = { expected ->
                    if (expected !in history) false else {
                        history = history - expected
                        currentVisible = false
                        val receipt = RecentDismissal(expected.hash, 100, expected.title, expected.recentRevision)
                        undo.setOnClickListener {
                            history = listOf(expected.copy(recentRevision = 101)) + history
                            currentVisible = true
                            event = RecentUndoRestoration(receipt, 101)
                            undo.visibility = View.GONE
                            update()
                        }
                        undo.visibility = View.VISIBLE
                        home.post { update() }
                        true
                    }
                }
                update()
                activity.setContentView(FrameLayout(activity).apply {
                    addView(home, FrameLayout.LayoutParams(-1, -1))
                    addView(undo, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL))
                })
            }
            fun bounds(title: String): RectF? {
                var result: RectF? = null
                scenario.onActivity { result = action(it, title)?.second }
                return result
            }
            fun scroll(pixels: Float) = scenario.onActivity {
                requireNotNull(it.nativeHomeCollection(false)).scrollBy(0, kotlin.math.round(pixels).toInt())
            }
            fun settledBounds(title: String): RectF {
                var previous: RectF? = null
                var stable = 0
                await {
                    val next = bounds(title)
                    stable = if (next != null && next == previous) stable + 1 else 0
                    previous = next
                    stable >= 2
                }
                return requireNotNull(previous)
            }
            await { bounds(first.title) != null }
            val full = settledBounds(first.title)
            var viewportTop = 0f
            scenario.onActivity {
                viewportTop = requireNotNull(nativeHomeBounds(requireNotNull(it.nativeHomeCollection(false)))).top
            }
            scroll((full.top - viewportTop).coerceAtLeast(0f) + full.height() / 4f)
            await { bounds(first.title)?.let { it.height() < full.height() - 1f } == true }
            val before = settledBounds(first.title)
            assertTrue("Fixture must partially clip the removed row", before.height() < full.height() - 1f)
            scenario.onActivity { assertTrue(requireNotNull(action(it, first.title)).first()) }
            await { bounds(first.title) == null && undo.isShown }
            settledBounds(originals[1].title)
            var kept: Pair<String, RectF>? = null
            if (moveAfterDismiss) {
                val previousSecond = bounds(originals[1].title)
                scroll(full.height() * 3f)
                await { bounds(originals[1].title) != previousSecond }
                var title: String? = null
                await {
                    title = originals.drop(2).firstOrNull { bounds(it.title)?.height()?.let { height -> height > full.height() / 2f } == true }?.title
                    title != null
                }
                val name = requireNotNull(title)
                kept = name to settledBounds(name)
            }
            scenario.onActivity { assertTrue(undo.performClick()) }
            await { history.first().recentRevision == 101L && consumed.get() == 1 }
            if (kept == null) {
                val after = settledBounds(first.title)
                assertEquals("Undo must restore the partially visible row, not only membership", before.bottom, after.bottom, 1f)
                assertEquals(before.height(), after.height(), 1f)
            } else {
                val (name, anchor) = kept
                val after = settledBounds(name)
                assertEquals("Undo must retain the user's newer viewport", anchor.top, after.top, 1f)
                assertNull("The dismissed row must not be forcibly revealed after a user scroll", bounds(first.title))
            }
            scenario.onActivity { home.release() }
        }
    }

    @Test fun dismissingCurrentLeavesEmptyRecentsAndRetiredActionCannotDismissUndoRestoration() {
        val original = document(1, "Current document.md")
        var history = listOf(original)
        var currentVisible = true
        val dismissals = AtomicInteger()
        launchReaderTestActivity().use { scenario ->
            lateinit var home: NativeReaderHome
            fun update() = home.render(NativeReaderHomeState(recent = history, currentTitle = original.title,
                currentHash = original.hash, currentRecentVisible = currentVisible, colors = colors))
            fun mount() = scenario.onActivity { activity ->
                val configuration = android.content.res.Configuration(activity.resources.configuration).apply { fontScale = 2f }
                home = NativeReaderHome(activity.createConfigurationContext(configuration)).apply {
                    onDismissRecent = { expected ->
                        if (expected !in history) false else {
                            dismissals.incrementAndGet(); history = history - expected; currentVisible = false
                            post { update() }; true
                        }
                    }
                }
                update()
                activity.setContentView(home)
            }
            mount()
            lateinit var retired: () -> Boolean
            await { var ready = false; scenario.onActivity { activity -> action(activity, original.title)?.let { retired = it.first; ready = true } }; ready }
            scenario.onActivity { assertTrue(retired()) }
            await { var ready = false; scenario.onActivity { ready = find(home, "No recent documents") != null && action(it, original.title) == null }; ready }
            assertEquals("Dismissing the synthetic current row must be a single history action", 1, dismissals.get())
            scenario.onActivity { history = listOf(original.copy(recentRevision = 20)); currentVisible = true; update() }
            await { var ready = false; scenario.onActivity { ready = action(it, original.title) != null }; ready }
            scenario.onActivity { assertFalse("An old row action must not target a restored entry", retired()) }
            assertEquals(1, dismissals.get())
            scenario.onActivity { assertTrue(requireNotNull(find(home, "Library")).performClick()) }
            await { var ready = false; scenario.onActivity { ready = find(home, "Allow document access") != null }; ready }
            scenario.onActivity { assertFalse(retired()); assertTrue(requireNotNull(find(home, "Recents")).performClick()) }
            awaitReturnedPage(scenario, home) { var ready = false; scenario.onActivity { ready = action(it, original.title) != null }; ready }
            lateinit var disposedSameRevision: () -> Boolean
            scenario.onActivity { activity ->
                disposedSameRevision = requireNotNull(action(activity, original.title)).first
                home.release()
                (home.parent as ViewGroup).removeView(home)
                assertFalse(retired())
            }
            mount()
            await { var ready = false; scenario.onActivity { ready = action(it, original.title) != null }; ready }
            scenario.onActivity {
                assertFalse("A disposed row cannot act on an identical entry after reopening", disposedSameRevision())
                assertEquals(1, history.size)
                home.release()
            }
            assertEquals(1, dismissals.get())
        }
    }

    @Test fun swipingOneHistoryRowDismissesItWithoutChangingTabsAndBottomNavigationStillWorks() {
        val first = document(2, "Swipe this document.md")
        val second = document(3, "Keep this document.md")
        var history = listOf(first, second)
        val dismissals = AtomicInteger()
        launchReaderTestActivity().use { scenario ->
            lateinit var home: NativeReaderHome
            lateinit var owner: ReaderTestActivity
            scenario.onActivity { activity ->
                owner = activity
                home = NativeReaderHome(activity).apply {
                    onDismissRecent = { expected ->
                        if (expected !in history) false else {
                            history = history - expected; dismissals.incrementAndGet()
                            post { render(NativeReaderHomeState(recent = history, colors = colors)) }; true
                        }
                    }
                    render(NativeReaderHomeState(recent = history, colors = colors))
                }
                activity.setContentView(home)
            }
            var bounds: RectF? = null
            await { scenario.onActivity { it.verifyTestDisplay(); bounds = action(it, first.title)?.second }; bounds != null }
            val row = requireNotNull(bounds)
            val down = SystemClock.uptimeMillis()
            fun touch(type: Int, x: Float) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), type, x, row.centerY(), 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                try { InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    owner.verifyTestDisplay(); assertTrue(owner.dispatchTouchEvent(event))
                } } finally { event.recycle() }
            }
            val start = row.right - row.width() * .1f
            val end = row.left + row.width() * .1f
            touch(MotionEvent.ACTION_DOWN, start)
            for (step in 1..14) { SystemClock.sleep(16); touch(MotionEvent.ACTION_MOVE, start + (end - start) * step / 14f) }
            touch(MotionEvent.ACTION_UP, end)
            await { var ready = false; scenario.onActivity { ready = action(it, first.title) == null && action(it, second.title) != null }; dismissals.get() == 1 && ready }
            scenario.onActivity { assertTrue(requireNotNull(find(home, "Library")).performClick()) }
            await { var ready = false; scenario.onActivity { ready = find(home, "Allow document access") != null }; ready }
            scenario.onActivity { assertTrue(requireNotNull(find(home, "Recents")).performClick()) }
            awaitReturnedPage(scenario, home) { var ready = false; scenario.onActivity { ready = action(it, second.title) != null && action(it, first.title) == null }; ready }
            assertEquals(1, dismissals.get())
            scenario.onActivity { home.release() }
        }
    }
}
