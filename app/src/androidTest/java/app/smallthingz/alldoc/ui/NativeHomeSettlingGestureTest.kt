package app.smallthingz.alldoc.ui

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeHomeSettlingGestureTest {
    @Test fun settlingEdgeTapStopsMotionWithoutOpeningTheCardButIdleTapStillOpensIt() {
        NativeHomeMotionFixture().use { fixture ->
            val scroll = ScrollProbe()
            try {
                prepareFling(fixture, scroll)
                var stoppedTarget: CardTarget? = null
                fixture.await("an edge tap reaches a card while the real fling is moving") {
                    val target = edgeCard() ?: return@await false
                    if (!movingFlingReady(scroll)) return@await false
                    val down = SystemClock.uptimeMillis()
                    assertTrue(snapshot(), dispatch(MotionEvent.ACTION_DOWN, target.x, target.y, down))
                    assertEquals("Native DOWN must stop the fling and own the tap: ${snapshot()}",
                        RecyclerView.SCROLL_STATE_DRAGGING, library.scrollState)
                    assertTrue(library.isPointerSequenceActive)
                    assertTrue(snapshot(), dispatch(MotionEvent.ACTION_UP, target.x, target.y, down))
                    assertEquals(RecyclerView.SCROLL_STATE_IDLE, library.scrollState)
                    stoppedTarget = target
                    true
                }
                // A separate Activity turn also drains a card's posted click, if one was wrongly scheduled.
                fixture.ui {
                    assertTrue("Stopping a fling must not open an edge card: ${snapshot()}", openedDocuments.isEmpty())
                    assertEquals(1, home.saveHomeState().getInt("tab"))
                    assertEquals(MotionEvent.ACTION_UP, library.pointerSequenceEndAction)
                    assertFalse(library.isPointerSequenceActive)
                }
                val targetId = requireNotNull(stoppedTarget).id
                fixture.await("the same edge card is ready for the idle positive control") {
                    val target = edgeCard(targetId) ?: return@await false
                    if (!laidOutLibrary() || library.scrollState != RecyclerView.SCROLL_STATE_IDLE) return@await false
                    val down = SystemClock.uptimeMillis()
                    assertTrue(snapshot(), dispatch(MotionEvent.ACTION_DOWN, target.x, target.y, down))
                    assertTrue(snapshot(), dispatch(MotionEvent.ACTION_UP, target.x, target.y, down))
                    true
                }
                fixture.await("the idle edge tap opens exactly its card") { openedDocuments == listOf(targetId) }
                fixture.ui {
                    assertEquals(0, openCount)
                    assertTrue(openedRecent.isEmpty())
                    assertEquals("kept query", home.saveHomeState().getString("query"))
                }
            } finally { fixture.ui { library.removeOnScrollListener(scroll) } }
        }
    }

    @Test fun noisyImmediateEdgeSwipeCancelsTheFlingChildAndPreservesItsLibraryAnchor() {
        NativeHomeMotionFixture().use { fixture ->
            val scroll = ScrollProbe()
            var anchor: Anchor? = null
            var consumedAtClaim = 0L
            try {
                prepareFling(fixture, scroll)
                fixture.await("the immediate edge swipe starts during actual settling") {
                    if (!movingFlingReady(scroll)) return@await false
                    val grid = bounds(library)
                    val startX = grid.left + 4 * density
                    val startY = grid.centerY()
                    val slop = ViewConfiguration.get(home.context).scaledTouchSlop.toFloat()
                    val endX = startX + maxOf(70 * density, slop * 3)
                    assertTrue("Fixture must contain the inward commit distance", endX < grid.right)
                    val down = SystemClock.uptimeMillis()
                    assertTrue(snapshot(), dispatch(MotionEvent.ACTION_DOWN, startX, startY, down))
                    assertEquals(RecyclerView.SCROLL_STATE_DRAGGING, library.scrollState)
                    assertTrue(library.isPointerSequenceActive)
                    val beforeNoise = scroll.consumedY
                    // Native dragging consumes this one-pixel vertical component and can reassert
                    // requestDisallowInterceptTouchEvent before the horizontal intent is decisive.
                    val noiseX = startX + minOf(5f, slop / 3f)
                    val noiseY = startY - 1f
                    assertTrue(snapshot(), dispatch(MotionEvent.ACTION_MOVE, noiseX, noiseY, down))
                    assertTrue("The early movement must reach the native child: ${snapshot()}",
                        scroll.consumedY > beforeNoise)
                    assertTrue(library.isPointerSequenceActive)
                    assertNull(library.pointerSequenceEndAction)
                    anchor = libraryAnchor()
                    assertTrue(snapshot(), dispatch(MotionEvent.ACTION_MOVE, endX, noiseY, down))
                    assertEquals("Normal parent interception must deliver child CANCEL: ${snapshot()}",
                        MotionEvent.ACTION_CANCEL, library.pointerSequenceEndAction)
                    assertFalse(library.isPointerSequenceActive)
                    assertEquals("Claiming the horizontal stream must not move the sheet anchor", anchor, libraryAnchor())
                    consumedAtClaim = scroll.consumedY
                    assertTrue(snapshot(), dispatch(MotionEvent.ACTION_UP, endX, noiseY, down))
                    assertEquals("The parent-owned UP must not reach the cancelled child", MotionEvent.ACTION_CANCEL,
                        library.pointerSequenceEndAction)
                    true
                }
                fixture.await("Recents owns input after the immediate swipe") {
                    home.saveHomeState().getInt("tab") == 0 && recent.isPointerInputAdmitted &&
                        !home.isLayoutRequested && !recent.isLayoutRequested && !recent.isComputingLayout
                }
                fixture.ui {
                    assertEquals("Cancelled fling must stop consuming scroll", consumedAtClaim, scroll.consumedY)
                    assertTrue("The gesture must not open a document", openedDocuments.isEmpty() && openedRecent.isEmpty())
                    assertEquals(0, openCount)
                    assertEquals("kept query", home.saveHomeState().getString("query"))
                    assertTrue(button("Library").performClick())
                }
                fixture.await("Library returns with its saved anchor") {
                    home.saveHomeState().getInt("tab") == 1 && laidOutLibrary()
                }
                fixture.ui {
                    assertEquals("A tab round trip must retain the native row and pixel anchor", anchor, libraryAnchor())
                    assertEquals("kept query", filteredQuery)
                    assertEquals("kept query", home.saveHomeState().getString("query"))
                }
            } finally { fixture.ui { library.removeOnScrollListener(scroll) } }
        }
    }

    private class ScrollProbe : RecyclerView.OnScrollListener() {
        var consumedY = 0L
        var beforeFling = 0L
        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) { consumedY += dy }
    }

    private fun prepareFling(fixture: NativeHomeMotionFixture, probe: ScrollProbe) {
        fixture.ui {
            library.addOnScrollListener(probe)
            assertTrue("A real collection or its row must accept focus", library.requestFocus())
            // Use Home's normal scroll owner so an initial queued restoration cannot
            // overwrite an unrelated direct LayoutManager command before the fling.
            home.restoreHomeState(home.saveHomeState().apply {
                putInt("libraryIndex", 12)
                putInt("libraryOffset", 0)
            })
        }
        fixture.await("the middle of Library is settled before starting a native fling") {
            laidOutLibrary() && library.scrollState == RecyclerView.SCROLL_STATE_IDLE &&
                (library.layoutManager as StaggeredGridLayoutManager).findFirstVisibleItemPositions(null)
                    .filter { it != RecyclerView.NO_POSITION }.minOrNull()?.let { it >= 9 } == true &&
                library.canScrollVertically(-1) && library.canScrollVertically(1)
        }
        fixture.ui {
            probe.beforeFling = probe.consumedY
            assertTrue("The real RecyclerView must accept the fling", library.fling(0, (1800 * density).toInt()))
            assertEquals(RecyclerView.SCROLL_STATE_SETTLING, library.scrollState)
        }
    }

    private fun NativeHomeMotionFixture.laidOutLibrary() = library.isPointerInputAdmitted &&
        !home.isLayoutRequested && !library.isLayoutRequested && !library.isComputingLayout

    private fun NativeHomeMotionFixture.movingFlingReady(probe: ScrollProbe) = laidOutLibrary() &&
        library.scrollState == RecyclerView.SCROLL_STATE_SETTLING && probe.consumedY > probe.beforeFling

    private data class Anchor(val item: Int, val top: Int)
    private fun NativeHomeMotionFixture.libraryAnchor(): Anchor {
        val manager = library.layoutManager as StaggeredGridLayoutManager
        val item = requireNotNull(manager.findFirstVisibleItemPositions(null)
            .filter { it != RecyclerView.NO_POSITION }.minOrNull())
        val row = requireNotNull(manager.findViewByPosition(item))
        return Anchor(item, manager.getDecoratedTop(row) - library.paddingTop)
    }

    private data class CardTarget(val id: Long, val x: Float, val y: Float)
    private fun NativeHomeMotionFixture.edgeCard(id: Long? = null): CardTarget? {
        val grid = nativeHomeBounds(library) ?: return null
        val open = nativeHomeBounds(button("Open"))
        for (index in 0 until library.childCount) {
            val row: View = library.getChildAt(index)
            val document = documents.firstOrNull { it.title == row.tooltipText?.toString() } ?: continue
            if (id != null && document.id != id) continue
            if (!row.isEnabled || !row.isClickable || row.isLayoutRequested) continue
            val visible = nativeHomeBounds(row) ?: continue
            val x = maxOf(visible.left + density, grid.left + 20 * density)
            if (x >= minOf(visible.right - density, grid.left + 30 * density)) continue
            val y = visible.centerY()
            if (visible.height() < 24 * density || open?.contains(x, y) == true) continue
            assertTrue("Tap must be inside the visible card", visible.contains(x, y))
            assertTrue("Tap must exercise the eligible edge", x - grid.left < 32 * density)
            return CardTarget(document.id, x, y)
        }
        return null
    }
}
