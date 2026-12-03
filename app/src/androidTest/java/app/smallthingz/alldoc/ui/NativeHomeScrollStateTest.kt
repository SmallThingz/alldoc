package app.smallthingz.alldoc.ui

import android.os.SystemClock
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import androidx.test.core.app.ActivityScenario
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeHomeScrollStateTest {
    @get:Rule val persistence = ReaderActivityPersistenceRule()

    @Test fun restoredRecentAnchorRetainsOffsetAndReportsOnlyPaintedRows() {
        val state = NativeRecentScrollState(9, 37)
        Fixture(state, count = 80).use { fixture ->
            fixture.await { state.firstVisibleItemIndex == 9 && state.firstVisibleItemScrollOffset == 37 }
            fixture.scenario.onActivity {
                val layout = state.layoutInfo
                assertEquals(-fixture.recycler.paddingTop, layout.viewportStartOffset)
                assertTrue(layout.visibleItemsInfo.size in 1..30)
                assertEquals("item-9", layout.visibleItemsInfo.first().key)
                assertEquals(-37, layout.visibleItemsInfo.first().offset)
                assertFalse(state.isScrollInProgress)
                assertTrue(state.canScrollBackward)
                assertTrue(state.canScrollForward)
            }
        }
    }

    @Test fun nativeSameBoundsLibraryScrollPublishesSettledAnchorWithoutAnotherBind() {
        val state = NativeLibraryScrollState()
        Fixture(state, count = 80, grid = true).use { fixture ->
            fixture.await { !fixture.recycler.isLayoutRequested && !fixture.recycler.isComputingLayout &&
                state.layoutInfo.visibleItemsInfo.firstOrNull()?.key == "item-0" }
            // Drain initial attach/layout work so it cannot accidentally publish the later seek.
            var initialFramesDrained = false
            fixture.scenario.onActivity {
                fixture.recycler.postOnAnimation {
                    fixture.recycler.postOnAnimation { initialFramesDrained = true }
                }
            }
            fixture.await { initialFramesDrained }
            var nativeLayoutObserved = false
            var layoutWasStillRequested = false
            var savedIndexInsideLayout = -1
            var savedOffsetInsideLayout = -1
            var outerBounds: List<Int> = emptyList()
            val listener = android.view.View.OnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                val manager = fixture.recycler.layoutManager as StaggeredGridLayoutManager
                if (!nativeLayoutObserved && manager.findFirstVisibleItemPositions(null).minOrNull() == 12) {
                    nativeLayoutObserved = true
                    layoutWasStillRequested = view.isLayoutRequested
                    savedIndexInsideLayout = state.savedIndex
                    savedOffsetInsideLayout = state.savedOffset
                }
            }
            try {
                fixture.scenario.onActivity {
                    val view = fixture.recycler
                    assertEquals(0, state.savedIndex)
                    assertEquals(0, state.savedOffset)
                    outerBounds = listOf(view.left, view.top, view.right, view.bottom)
                    view.addOnLayoutChangeListener(listener)
                    // Native layout owns the only seek. No state refresh, rebind, adapter update,
                    // touch/idle transition, or second request may repair its observation.
                    (view.layoutManager as StaggeredGridLayoutManager).scrollToPositionWithOffset(12, -37)
                }
                fixture.await { nativeLayoutObserved && !fixture.recycler.isLayoutRequested &&
                    !fixture.recycler.isComputingLayout && state.savedIndex == 12 && state.savedOffset == 37 }
                fixture.scenario.onActivity {
                    val view = fixture.recycler
                    assertTrue("The native layout callback precedes clearing the layout-request flag", layoutWasStillRequested)
                    assertEquals("Do not overwrite the checkpoint inside an unfinished layout", 0, savedIndexInsideLayout)
                    assertEquals(0, savedOffsetInsideLayout)
                    assertEquals(outerBounds, listOf(view.left, view.top, view.right, view.bottom))
                    assertEquals(RecyclerView.SCROLL_STATE_IDLE, view.scrollState)
                    assertFalse(state.isScrollInProgress)
                    val manager = view.layoutManager as StaggeredGridLayoutManager
                    assertArrayEquals(intArrayOf(12, 13), manager.findFirstVisibleItemPositions(null))
                    val child = requireNotNull(manager.findViewByPosition(12))
                    assertEquals("Document 12", (child as TextView).text.toString())
                    assertEquals(-37, child.top - view.paddingTop)
                    assertEquals(12, state.firstVisibleItemIndex)
                    assertEquals(37, state.firstVisibleItemScrollOffset)
                    assertEquals("item-12", state.layoutInfo.visibleItemsInfo.first().key)
                    assertEquals(-37, state.layoutInfo.visibleItemsInfo.first().topOffset)
                }
            } finally {
                fixture.scenario.onActivity { fixture.recycler.removeOnLayoutChangeListener(listener) }
            }
        }
    }

    @Test fun savedLibraryAnchorWaitsForPagingWindowAndTerminalShortListClamps() {
        val state = NativeLibraryScrollState(40, 25)
        Fixture(state, count = 16, grid = true, canAppend = true).use { fixture ->
            fixture.await { state.layoutInfo.visibleItemsInfo.isNotEmpty() }
            fixture.scenario.onActivity {
                assertEquals("An incomplete first page must not replace the saved target", 40, state.savedIndex)
                fixture.adapter.resize(80)
            }
            fixture.await { state.firstVisibleItemIndex == 40 && state.firstVisibleItemScrollOffset == 25 }
            fixture.scenario.onActivity {
                state.requestScrollToItem(120)
                state.setCanAppend(false)
            }
            fixture.await { state.layoutInfo.visibleItemsInfo.any { it.index == 79 } && state.savedIndex < 80 }
        }
    }

    @Test fun revokedAutomaticPositionDoesNotDisplaceAnExplicitPosition() {
        val state = NativeLibraryScrollState(9, 25)
        Fixture(state, count = 80, grid = true).use { fixture ->
            fixture.await { state.firstVisibleItemIndex == 9 && state.firstVisibleItemScrollOffset == 25 }
            var admitted = true
            var checked = false
            fixture.scenario.onActivity {
                state.requestAutomaticScrollToItem(30, 13) { checked = true; admitted }
                assertEquals("An unadmitted refresh must not become a saved position", 9, state.savedIndex)
                admitted = false
            }
            fixture.await { checked }
            fixture.scenario.onActivity {
                assertEquals(9, state.firstVisibleItemIndex)
                assertEquals(25, state.firstVisibleItemScrollOffset)
                state.requestAutomaticScrollToItem(30, 13) { error("The newer explicit request must replace refresh") }
                state.requestScrollToItem(19, 17)
            }
            fixture.await { state.firstVisibleItemIndex == 19 && state.firstVisibleItemScrollOffset == 17 }
        }
    }

    @Test fun detachingCollectionCancelsAwaitedScrollWithoutPublishingCompletion() {
        val state = NativeRecentScrollState()
        Fixture(state, count = 200).use { fixture ->
            fixture.await { state.layoutInfo.visibleItemsInfo.isNotEmpty() }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            var completed = false
            var closed = false
            try {
                fixture.scenario.onActivity {
                    scope.launch {
                        try { state.animateScrollToItem(160); completed = true }
                        finally { closed = true }
                    }
                    fixture.host.removeView(fixture.recycler)
                }
                fixture.await { closed }
                fixture.scenario.onActivity {
                    assertFalse(completed)
                    assertFalse(state.isScrollInProgress)
                    assertTrue(state.layoutInfo.visibleItemsInfo.isEmpty())
                    assertFalse(state.canScrollForward)
                    assertFalse(state.canScrollBackward)
                }
            } finally { scope.cancel() }
        }
    }

    private class Fixture(private val state: NativeHomeScrollState, count: Int,
        grid: Boolean = false, canAppend: Boolean = false) : AutoCloseable {
        val scenario: ActivityScenario<ReaderTestActivity> = launchReaderTestActivity()
        lateinit var recycler: RecyclerView
        lateinit var host: FrameLayout
        val adapter = Rows(count)

        init {
            scenario.onActivity { activity ->
                recycler = RecyclerView(activity).apply {
                    layoutManager = if (grid) StaggeredGridLayoutManager(2, RecyclerView.VERTICAL)
                        else LinearLayoutManager(activity)
                    this.adapter = this@Fixture.adapter
                    setPadding(16, 24, 16, 32)
                    clipToPadding = false
                }
                host = FrameLayout(activity).apply { addView(recycler,
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)) }
                activity.setContentView(host)
                state.setCanAppend(canAppend)
                state.attach(recycler) { index -> if (index in 0 until adapter.itemCount) "item-$index" else null }
            }
        }

        fun await(ready: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 10_000
            do {
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                var result = false
                scenario.onActivity { result = ready() }
                if (result) return
                SystemClock.sleep(16)
            } while (SystemClock.uptimeMillis() < deadline)
            fail("Native collection did not settle into the expected viewport")
        }

        override fun close() {
            scenario.onActivity { state.detach(recycler) }
            scenario.close()
        }
    }

    private class Rows(private var count: Int) : RecyclerView.Adapter<Rows.Holder>() {
        class Holder(val text: TextView) : RecyclerView.ViewHolder(text)
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(TextView(parent.context).apply {
            layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 180)
        })
        override fun onBindViewHolder(holder: Holder, position: Int) { holder.text.text = "Document $position" }
        override fun getItemCount() = count
        fun resize(value: Int) {
            val previous = count
            count = value
            if (value > previous) notifyItemRangeInserted(previous, value - previous)
            else if (value < previous) notifyItemRangeRemoved(value, previous - value)
        }
    }
}
