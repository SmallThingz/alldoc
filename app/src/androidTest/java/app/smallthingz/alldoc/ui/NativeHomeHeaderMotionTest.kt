package app.smallthingz.alldoc.ui

import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.os.Bundle
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.paging.LoadState
import androidx.recyclerview.widget.RecyclerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.state.LibraryFolderPath
import app.smallthingz.alldoc.state.LibraryFolderSegment
import app.smallthingz.alldoc.state.LibraryFolderSnapshot
import app.smallthingz.alldoc.state.LibraryHierarchyState
import app.smallthingz.alldoc.state.LibraryRoot
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeHomeHeaderMotionTest {
    @get:Rule val persistence = ReaderActivityPersistenceRule()

    @Test fun automaticFolderRefreshDoesNotRestoreAnAnchorOverAnOngoingDrag() {
        NativeHomeMotionFixture().use { fixture ->
            val root = "content://folder-motion/tree/root"
            val uri = "content://folder-motion/document/root"
            val snapshot = LibraryFolderSnapshot(root, 1, uri, "Books", LibraryHierarchyState.CURRENT)
            val path = LibraryFolderPath(snapshot, listOf(LibraryFolderSegment(uri, "Books")))
            val refreshed = snapshot.copy(state = LibraryHierarchyState.PREVIOUS_COMPLETE)
            val refreshedPath = path.copy(snapshot = refreshed, segments = listOf(LibraryFolderSegment(uri, "Refreshed Books")))
            fixture.ui {
                state = state.copy(folderRoots = listOf(LibraryRoot(root, true, documents.size.toLong(), snapshot)),
                    selectedFolderRoot = root, folderPath = path, folderEntries = state.entries,
                    folderRefresh = LoadState.NotLoading(true), folderAppend = LoadState.NotLoading(true),
                    folderChildrenRefresh = LoadState.NotLoading(true))
                home.render(state)
                home.restoreHomeState(Bundle().apply { putInt("tab", 2); putInt("folderIndex", 12) })
            }
            val folder = fixture.run {
                await("settled Folder document grid") {
                    val pane = home.nativeHomeSection(2)
                    pane.isShown && pane.isPointerInputAdmitted && pane.canScrollVertically(-1) && pane.canScrollVertically(1) &&
                        !home.isLayoutRequested && !pane.isLayoutRequested && !pane.hasPendingAdapterUpdates()
                }
                lateinit var view: NativeHomeCollectionView
                ui { view = home.nativeHomeSection(2) }
                view
            }
            var x = 0f
            var pressedY = 0f
            var downTime = 0L
            fixture.ui {
                val rect = bounds(folder)
                x = rect.centerX()
                pressedY = rect.top + rect.height() * .75f
                downTime = SystemClock.uptimeMillis()
                assertTrue(dispatch(MotionEvent.ACTION_DOWN, x, pressedY, downTime))
                assertTrue(dispatch(MotionEvent.ACTION_MOVE, x, pressedY - rect.height() * .16f, downTime))
                assertTrue(dispatch(MotionEvent.ACTION_MOVE, x, pressedY - rect.height() * .24f, downTime))
            }
            fixture.await("owned Folder drag before refresh") {
                folder.isPointerSequenceActive && folder.scrollState == RecyclerView.SCROLL_STATE_DRAGGING &&
                    !home.isLayoutRequested && !folder.isLayoutRequested && !folder.hasPendingAdapterUpdates()
            }
            try {
                fixture.ui {
                    state = state.copy(folderPath = refreshedPath,
                        folderRoots = listOf(LibraryRoot(root, true, documents.size.toLong(), refreshed)),
                        folderChildrenRefresh = LoadState.Loading)
                    home.render(state)
                    assertTrue(dispatch(MotionEvent.ACTION_MOVE, x, pressedY - bounds(folder).height() * .40f, downTime))
                    state = state.copy(folderChildrenRefresh = LoadState.NotLoading(true))
                    home.render(state)
                }
                fixture.await("new Folder snapshot with the same generation committed under the held gesture") {
                    !home.isLayoutRequested && !folder.isLayoutRequested && !folder.hasPendingAdapterUpdates() &&
                        folder.committedItems.any { it.key == "folder-location-heading" && it.title == "Refreshed Books" &&
                            it.folderPath == refreshedPath }
                }
                fixture.ui {
                    assertEquals("Automatic refresh must not stop the native drag", RecyclerView.SCROLL_STATE_DRAGGING, folder.scrollState)
                    assertTrue(folder.isPointerSequenceActive)
                    assertTrue("Automatic refresh must not restore the top", folder.canScrollVertically(-1))
                }
            } finally {
                fixture.ui { dispatch(MotionEvent.ACTION_CANCEL, x, pressedY, downTime) }
            }
            fixture.await("Folder viewport settled away from the top") {
                folder.canScrollVertically(-1) && folder.scrollState == RecyclerView.SCROLL_STATE_IDLE &&
                    !home.isLayoutRequested && !folder.isLayoutRequested && !folder.hasPendingAdapterUpdates()
            }
            val current = snapshot.copy(generation = 2)
            val currentPath = path.copy(snapshot = current)
            fixture.ui {
                state = state.copy(folderPath = currentPath,
                    folderRoots = listOf(LibraryRoot(root, true, documents.size.toLong(), current)),
                    folderChildrenRefresh = LoadState.Loading)
                home.render(state)
                assertTrue("Reselect Folders while its automatic anchor is waiting", button("Folders").performClick())
            }
            fixture.await("explicit Folders reselect reaches the top before refresh completes") {
                !folder.canScrollVertically(-1) && !home.isLayoutRequested && !folder.isLayoutRequested &&
                    !folder.hasPendingAdapterUpdates()
            }
            fixture.ui {
                state = state.copy(folderChildrenRefresh = LoadState.NotLoading(true))
                home.render(state)
            }
            fixture.await("Folder refresh has committed after explicit reselect") {
                !home.isLayoutRequested && !folder.isLayoutRequested && !folder.hasPendingAdapterUpdates() &&
                    folder.committedItems.any { it.key == "folder-location-heading" && it.folderPath == currentPath }
            }
            fixture.ui { assertFalse("The retired automatic anchor must not undo reselect", folder.canScrollVertically(-1)) }
        }
    }

    @Test fun libraryHeaderCollapseRetainsCollectionBindingsAndStillPublishesDocumentChanges() {
        NativeHomeMotionFixture().use { fixture ->
            fixture.ui { home.render(state) }
            fixture.await("stable expanded Library presentation") {
                controls().isShown && !home.isLayoutRequested && !library.isLayoutRequested
            }
            val drag = fixture.beginAcceptedDrag()
            lateinit var recentSubmission: List<NativeHomeItem>
            lateinit var libraryRows: List<NativeHomeItem>
            fixture.ui {
                recentSubmission = recent.updatePreviews { it.bitmap }
                libraryRows = library.committedItems
                assertTrue(dispatch(MotionEvent.ACTION_UP, drag.x, drag.y, drag.downTime))
                library.stopScroll()
            }
            fixture.await("header collapse and native layout") {
                !controls().isShown && !home.isLayoutRequested && !library.isLayoutRequested &&
                    bounds(library).top < drag.grid.top
            }
            var changedPosition = RecyclerView.NO_POSITION
            val changedTitle = "Updated Library document.pdf"
            fixture.ui {
                assertSame("A header update must not submit the hidden Recents again",
                    recentSubmission, recent.updatePreviews { it.bitmap })
                assertSame("A header update must keep the committed Library rows", libraryRows, library.committedItems)
                changedPosition = library.getChildAdapterPosition(library.getChildAt(0))
                assertTrue(changedPosition in documents.indices)
                val entries = state.entries.toMutableList()
                entries[changedPosition] = LibraryEntry.Document(documents[changedPosition].copy(title = changedTitle))
                state = state.copy(entries = entries)
                home.render(state)
            }
            fixture.await("changed document bound to its retained card key") {
                val holder = library.findViewHolderForAdapterPosition(changedPosition)
                val titles = holder?.itemView?.let(::nativeTestViews).orEmpty().filterIsInstance<TextView>()
                titles.any { it.tag == "document-title" && it.text.toString() == changedTitle }
            }
            fixture.ui {
                assertEquals(libraryRows.map { it.key }, library.committedItems.map { it.key })
                assertEquals(changedTitle, library.committedItems[changedPosition].title)
                assertFalse("A data publication must preserve the collapsed header", controls().isShown)
            }
        }
    }

    @Test fun acceptedDragKeepsTheGridOriginThroughPublicationAndCollapsesOnlyAfterRelease() {
        NativeHomeMotionFixture().use { fixture ->
            val drag = fixture.beginAcceptedDrag()
            fixture.ui {
                assertHeldGeometry(drag)
                state = state.copy(currentTitle = "Publication while the pointer is held")
                home.render(state)
            }
            fixture.await("unrelated Home publication is laid out while the drag remains held") {
                !home.isLayoutRequested && !library.isLayoutRequested && !library.isComputingLayout
            }
            fixture.ui {
                assertHeldGeometry(drag)
                assertEquals("Unrelated publication must retain the actual scrolled position", drag.scrolled,
                    nativeHomeScrollPosition(library))
                assertTrue("The owned release must reach the active content stream",
                    dispatch(MotionEvent.ACTION_UP, drag.x, drag.y, drag.downTime))
                assertFalse("Release must finish collection pointer ownership", library.isPointerSequenceActive)
            }
            fixture.await("released drag applies the deferred header collapse") {
                !controls().isShown && !home.isLayoutRequested && !library.isLayoutRequested &&
                    bounds(library).top < drag.grid.top
            }
            fixture.ui {
                assertTrue("The accepted drag must have really scrolled", nativeHomeScrollPosition(library) > drag.before)
                assertEquals("Header collapse must not move the grid sideways", drag.grid.left, bounds(library).left, 0f)
                assertEquals("Header collapse must retain the grid width", drag.grid.width(), bounds(library).width(), 0f)
                assertEquals("Dragging must not activate a document", emptyList<Long>(), openedDocuments)
                assertEquals("The unrelated render must preserve the library query", "kept query", filteredQuery)
                assertFullTargets()
            }
        }
    }

    @Test fun cancelAndInputOwnerLossDiscardTheHeldHeaderIntentWithoutReplayingIt() {
        NativeHomeMotionFixture().use { fixture ->
            for (ending in listOf("cancel", "inactive", "input denied")) {
                fixture.resetLibraryTop()
                val drag = fixture.beginAcceptedDrag()
                fixture.ui {
                    assertHeldGeometry(drag)
                    when (ending) {
                        "cancel" -> assertTrue("The owned CANCEL must reach the content stream",
                            dispatch(MotionEvent.ACTION_CANCEL, drag.x, drag.y, drag.downTime))
                        "inactive" -> {
                            state = state.copy(active = false)
                            home.render(state)
                        }
                        else -> {
                            acceptInput = false
                            home.render(state)
                        }
                    }
                    assertFalse("$ending must disarm the collection pointer", library.isPointerSequenceActive)
                    assertEquals("$ending must cancel the accepted collection sequence", MotionEvent.ACTION_CANCEL,
                        library.pointerSequenceEndAction)
                    state = state.copy(active = true)
                    acceptInput = true
                    home.render(state)
                    // A terminal event from the retired sequence must not commit its deferred collapse.
                    dispatch(MotionEvent.ACTION_UP, drag.x, drag.y, drag.downTime)
                }
                fixture.await("$ending returns to a laid-out input owner") {
                    library.isPointerInputAdmitted && !library.isPointerSequenceActive &&
                        !home.isLayoutRequested && !library.isLayoutRequested && !library.isComputingLayout
                }
                fixture.ui {
                    assertTrue("$ending must discard the pending collapse", controls().isShown)
                    assertEquals("$ending must preserve the stationary content rectangle", drag.grid, bounds(library))
                    assertEquals("$ending must retain the genuine scroll without replaying motion", drag.scrolled,
                        nativeHomeScrollPosition(library))
                    assertEquals("A cancelled drag must not open a document", emptyList<Long>(), openedDocuments)
                    assertEquals("The retained search must survive cancellation", "kept query", filteredQuery)
                    assertFullTargets()
                }
            }
        }
    }

    @Test fun keyboardAndAccessibilityScrollingUpdateTheHeaderWithoutATouchTerminalEvent() {
        NativeHomeMotionFixture().use { fixture ->
            for (input in listOf("keyboard", "accessibility")) {
                fixture.resetLibraryTop()
                if (input == "keyboard") {
                    fixture.ui { assertTrue("The native grid must accept keyboard focus", library.requestFocus()) }
                    // Focus may reveal a row; finish that independent movement before sampling Page Down.
                    fixture.resetLibraryTop()
                    fixture.await("keyboard focus is retained before observing the key command") {
                        library.hasFocus() && library.scrollState == RecyclerView.SCROLL_STATE_IDLE &&
                            !home.isLayoutRequested && !library.isLayoutRequested && !library.isComputingLayout
                    }
                }
                var before = 0
                var expandedTop = 0f
                var firstFrame: ScrollFrame? = null
                val probe = Runnable {
                    firstFrame = ScrollFrame(fixture.controls().isShown, fixture.library.isPointerSequenceActive,
                        fixture.library.scrollState, nativeHomeScrollPosition(fixture.library))
                }
                val listener = object : RecyclerView.OnScrollListener() {
                    private var queued = false
                    override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                        if (dy > 0 && !queued) {
                            queued = true
                            // Observe the next actual frame after scrolling requested a header update.
                            // This tests prompt publication without changing animation clocks or waiting for idle.
                            recyclerView.postOnAnimation(probe)
                        }
                    }
                }
                try {
                    fixture.ui {
                        before = nativeHomeScrollPosition(library)
                        expandedTop = bounds(library).top
                        assertFalse("Non-touch input must start without a pointer stream", library.isPointerSequenceActive)
                        library.addOnScrollListener(listener)
                        if (input == "keyboard") {
                            assertTrue("The sampled key command must retain its established focus", library.hasFocus())
                            val downTime = SystemClock.uptimeMillis()
                            fun event(action: Int) = KeyEvent(downTime, SystemClock.uptimeMillis(), action,
                                KeyEvent.KEYCODE_PAGE_DOWN, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                                InputDevice.SOURCE_KEYBOARD)
                            assertTrue("Page Down must reach the focused owned grid", activity.dispatchKeyEvent(event(KeyEvent.ACTION_DOWN)))
                            assertTrue("Page Down release must complete its owned key sequence", activity.dispatchKeyEvent(event(KeyEvent.ACTION_UP)))
                        } else {
                            assertTrue("The native accessibility scroll action must be accepted",
                                library.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                        }
                    }
                    fixture.await("$input publishes its first scrolled frame") { firstFrame != null }
                    fixture.ui {
                        val frame = requireNotNull(firstFrame)
                        assertTrue("$input must move content before the header observation", frame.offset > before)
                        assertEquals("$input must expose an in-flight frame; idle here leaves header immediacy unqualified",
                            RecyclerView.SCROLL_STATE_SETTLING, frame.scrollState)
                        assertFalse("$input must update the header by the next scrolling frame", frame.headerVisible)
                        assertFalse("Non-touch scrolling must not fabricate pointer ownership", frame.pointerActive)
                    }
                    fixture.await("$input scroll expands the grid without any touch UP") {
                        nativeHomeScrollPosition(library) > before && !controls().isShown &&
                            !home.isLayoutRequested && !library.isLayoutRequested && bounds(library).top < expandedTop
                    }
                    fixture.ui {
                        assertEquals("Non-touch scrolling must not open a document", emptyList<Long>(), openedDocuments)
                        assertFullTargets()
                    }
                } finally {
                    fixture.ui { library.removeOnScrollListener(listener); library.removeCallbacks(probe) }
                }
            }
        }
    }

    @Test fun returningWithoutATouchTerminalAllowsNewInputAndRejectsTheRetiredTail() {
        NativeHomeMotionFixture().use { fixture ->
            for ((ending, input) in listOf("inactive" to "keyboard", "input denied" to "accessibility")) {
                fixture.resetLibraryTop()
                val drag = fixture.beginAcceptedDrag()
                fixture.ui {
                    if (ending == "inactive") state = state.copy(active = false) else acceptInput = false
                    home.render(state)
                    assertFalse("$ending must cancel the child without waiting for a physical terminal", library.isPointerSequenceActive)
                    assertEquals(MotionEvent.ACTION_CANCEL, library.pointerSequenceEndAction)
                    state = state.copy(active = true)
                    acceptInput = true
                    home.render(state)
                    // Deliberately no MOVE, UP, CANCEL, tab reset or state restore here.
                }
                fixture.await("$ending returns without receiving the old terminal") {
                    library.isPointerInputAdmitted && library.scrollState == RecyclerView.SCROLL_STATE_IDLE &&
                        !home.isLayoutRequested && !library.isLayoutRequested && !library.isComputingLayout
                }
                var focusTarget: QualifiedFocusTarget? = null
                fixture.ui {
                    assertTrue("Returning must discard the old queued collapse", controls().isShown)
                    assertEquals("Owner return must retain the genuine drag", drag.scrolled, nativeHomeScrollPosition(library))
                    assertEquals("Owner return must preserve the expanded surface", drag.grid, bounds(library))
                    if (input == "keyboard") focusTarget = focusFullyVisibleDocument()
                }
                fixture.await("$input focus preparation settles without resetting the retired stream") {
                    library.scrollState == RecyclerView.SCROLL_STATE_IDLE && !home.isLayoutRequested &&
                        !library.isLayoutRequested && !library.isComputingLayout
                }
                fixture.ui {
                    val focusDetail = focusTarget?.let { "before={${it.before}} after={${focusGeometry(it.view)}}" }.orEmpty()
                    assertEquals("Focus must not scroll before the sampled command; otherwise this phase is unqualified; $focusDetail",
                        drag.scrolled, nativeHomeScrollPosition(library))
                    assertTrue("Focus must leave the discarded header intent observable; $focusDetail", controls().isShown)
                    assertEquals("Focus must preserve the expanded grid geometry; $focusDetail", drag.grid, bounds(library))
                    focusTarget?.let { target ->
                        assertTrue("The qualified document must retain keyboard focus; $focusDetail", target.view.hasFocus() && library.hasFocus())
                        assertEquals("Focus must retain the qualified document identity; $focusDetail", target.key, target.view.tag)
                        assertEquals("Focus must retain the qualified adapter position; $focusDetail", target.position, library.getChildAdapterPosition(target.view))
                    }
                }
                fixture.scrollWithoutTouchTerminal(input, forward = true)
                fixture.scrollWithoutTouchTerminal(input, forward = false)
                var beforeTail = 0
                lateinit var expanded: RectF
                var tailPublicationComplete = false
                val publication = Runnable { tailPublicationComplete = true }
                try {
                    fixture.ui {
                        beforeTail = nativeHomeScrollPosition(library)
                        expanded = bounds(library)
                        assertTrue("New reverse input must expand the header before the stale tail", controls().isShown)
                        dispatch(MotionEvent.ACTION_MOVE, drag.x, drag.y - drag.grid.height() * .1f, drag.downTime)
                        dispatch(MotionEvent.ACTION_UP, drag.x, drag.y - drag.grid.height() * .1f, drag.downTime)
                        home.render(state)
                        home.post(publication)
                    }
                    fixture.await("the retired tail and its queued publications finish") {
                        tailPublicationComplete && library.scrollState == RecyclerView.SCROLL_STATE_IDLE &&
                            !home.isLayoutRequested && !library.isLayoutRequested && !library.isComputingLayout
                    }
                    fixture.ui {
                        assertEquals("Late old MOVE/UP must not move the returned owner", beforeTail, nativeHomeScrollPosition(library))
                        assertTrue("Late old UP must not commit the cancelled collapse", controls().isShown)
                        assertEquals("The stale tail must not relocate the new input surface", expanded, bounds(library))
                        assertFalse(library.isPointerSequenceActive)
                        assertEquals("The retired tail must not change tabs", 1, home.saveHomeState().getInt("tab"))
                        assertEquals("The retired tail must not refresh", 0, refreshCount)
                        assertEquals("The retired tail must not open a document", emptyList<Long>(), openedDocuments)
                        assertEquals("The retained query must survive the missing terminal", "kept query", filteredQuery)
                        assertFullTargets()
                    }
                } finally { fixture.ui { home.removeCallbacks(publication) } }
            }
        }
    }

    @Test fun reverseMotionAndFittingResultsSupersedeCollapseWhileTheHeaderIsStillExpanded() {
        NativeHomeMotionFixture().use { fixture ->
            val reverse = fixture.beginAcceptedDrag()
            val reverseY = reverse.y + reverse.grid.height() * .1f
            fixture.ui {
                assertTrue("The held stream must accept genuine reverse motion",
                    dispatch(MotionEvent.ACTION_MOVE, reverse.x, reverseY, reverse.downTime))
            }
            fixture.await("reverse MOVE actually scrolls back without returning to the top") {
                library.isPointerSequenceActive && nativeHomeScrollPosition(library) in (reverse.before + 1) until reverse.scrolled
            }
            fixture.ui { assertHeldGeometry(reverse) }
            fixture.releaseWithExpandedHeader(reverse, reverseY, "reverse scroll intent")

            fixture.resetLibraryTop()
            val fitting = fixture.beginAcceptedDrag()
            fixture.ui {
                state = state.copy(entries = state.entries.take(1))
                home.render(state)
            }
            fixture.await("the authoritative result publication fits while the physical pointer is still held") {
                library.adapter?.itemCount == 1 && !library.canScrollVertically(-1) && !library.canScrollVertically(1) &&
                    library.isPointerSequenceActive && !home.isLayoutRequested && !library.isLayoutRequested && !library.isComputingLayout
            }
            fixture.ui {
                assertHeldGeometry(fitting)
                assertEquals("The fitting list must expose its real top", 0, nativeHomeScrollPosition(library))
            }
            fixture.releaseWithExpandedHeader(fitting, fitting.y, "fitting authoritative results")
            fixture.ui {
                assertEquals(1, library.adapter?.itemCount)
                assertFalse(library.canScrollVertically(-1))
                assertFalse(library.canScrollVertically(1))
                assertEquals("A result publication must preserve the query", "kept query", filteredQuery)
                assertEquals("Neither held sequence may activate a document", emptyList<Long>(), openedDocuments)
                assertFullTargets()
            }
        }
    }

    private data class HeldDrag(val downTime: Long, val x: Float, val y: Float,
        val grid: RectF, val header: RectF, val before: Int, var scrolled: Int = 0)

    private data class ScrollFrame(val headerVisible: Boolean, val pointerActive: Boolean,
        val scrollState: Int, val offset: Int)

    private fun NativeHomeMotionFixture.scrollWithoutTouchTerminal(input: String, forward: Boolean) {
        var before = 0
        var beforeTop = 0f
        var firstFrame: ScrollFrame? = null
        val probe = Runnable { firstFrame = ScrollFrame(controls().isShown, library.isPointerSequenceActive,
            library.scrollState, nativeHomeScrollPosition(library)) }
        val listener = object : RecyclerView.OnScrollListener() {
            private var queued = false
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (!queued && (if (forward) dy > 0 else dy < 0)) {
                    queued = true
                    recyclerView.postOnAnimation(probe)
                }
            }
        }
        try {
            ui {
                before = nativeHomeScrollPosition(library)
                beforeTop = bounds(library).top
                assertFalse("The returned owner must not need the old pointer terminal", library.isPointerSequenceActive)
                library.addOnScrollListener(listener)
                if (input == "keyboard") {
                    assertTrue("New keyboard input requires the already-established grid focus", library.hasFocus())
                    val time = SystemClock.uptimeMillis()
                    val code = if (forward) KeyEvent.KEYCODE_PAGE_DOWN else KeyEvent.KEYCODE_PAGE_UP
                    fun event(action: Int) = KeyEvent(time, SystemClock.uptimeMillis(), action, code, 0, 0,
                        KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
                    assertTrue(activity.dispatchKeyEvent(event(KeyEvent.ACTION_DOWN)))
                    assertTrue(activity.dispatchKeyEvent(event(KeyEvent.ACTION_UP)))
                } else {
                    val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    assertTrue("The returned owner must accept a new accessibility scroll", library.performAccessibilityAction(action, null))
                }
            }
            await("new $input scroll publishes a frame despite the missing touch terminal") { firstFrame != null }
            ui {
                val frame = requireNotNull(firstFrame)
                assertTrue("The new command must really scroll", if (forward) frame.offset > before else frame.offset < before)
                assertEquals("Missing in-flight $input evidence leaves returned-owner header immediacy unqualified",
                    RecyclerView.SCROLL_STATE_SETTLING, frame.scrollState)
                assertEquals("The next frame must apply the new scroll intent, not wait for the old touch tail", !forward, frame.headerVisible)
                assertFalse(frame.pointerActive)
            }
            await("new $input motion settles before the stale-tail probe") {
                library.scrollState == RecyclerView.SCROLL_STATE_IDLE && !home.isLayoutRequested &&
                    !library.isLayoutRequested && !library.isComputingLayout
            }
            ui {
                assertEquals(!forward, controls().isShown)
                assertTrue("New input must change the actual content origin", if (forward) bounds(library).top < beforeTop else bounds(library).top > beforeTop)
            }
        } finally { ui { library.removeOnScrollListener(listener); library.removeCallbacks(probe) } }
    }

    private fun NativeHomeMotionFixture.releaseWithExpandedHeader(drag: HeldDrag, y: Float, reason: String) {
        var expandedAfterPublication: Boolean? = null
        val observation = Runnable { expandedAfterPublication = controls().isShown }
        try {
            ui {
                val releasedOffset = nativeHomeScrollPosition(library)
                assertTrue(dispatch(MotionEvent.ACTION_UP, drag.x, y, drag.downTime))
                // Isolate the held intent from fresh inertia after UP. The independent natural-release
                // test covers continuing motion; this control must preserve every accepted touch delta.
                library.stopScroll()
                assertEquals("Stopping fresh inertia must preserve the accepted touch position", releasedOffset,
                    nativeHomeScrollPosition(library))
                // Observe the release's queued header publication with no later scroll intent to mask it.
                home.post(observation)
            }
            await("$reason is observed immediately after the release publication") { expandedAfterPublication != null }
            ui { assertEquals("$reason must replace the earlier queued collapse", true, expandedAfterPublication) }
            await("$reason settles with the header expanded") {
                library.scrollState == RecyclerView.SCROLL_STATE_IDLE && !library.isPointerSequenceActive &&
                    !home.isLayoutRequested && !library.isLayoutRequested && !library.isComputingLayout
            }
            ui {
                assertTrue("$reason must retain the expanded header", controls().isShown)
                assertEquals("$reason must preserve the content surface", drag.grid, bounds(library))
            }
        } finally { ui { home.removeCallbacks(observation) } }
    }

    /** Dispatch through the Activity in stationary window coordinates, and prove real RecyclerView movement. */
    private fun NativeHomeMotionFixture.beginAcceptedDrag(): HeldDrag {
        lateinit var drag: HeldDrag
        var startY = 0f
        var interceptY = 0f
        ui {
            assertTrue("The expanded library must have content below the viewport", library.canScrollVertically(1))
            assertTrue("The library controls must begin expanded", controls().isShown)
            val grid = bounds(library)
            val slop = ViewConfiguration.get(home.context).scaledTouchSlop.toFloat()
            startY = grid.top + grid.height() * .72f
            interceptY = startY - maxOf(slop * 2f, grid.height() * .08f)
            val finalY = grid.top + grid.height() * .36f
            check(startY - finalY > slop * 4f) { "Owned grid is too short for the admitted drag: ${snapshot()}" }
            drag = HeldDrag(SystemClock.uptimeMillis(), grid.left + grid.width() * .4f, finalY,
                grid, bounds(controls()), nativeHomeScrollPosition(library))
            assertTrue("The real content must accept DOWN", dispatch(MotionEvent.ACTION_DOWN, drag.x, startY, drag.downTime))
        }
        ui { assertTrue("The real content must accept the slop-crossing MOVE",
            dispatch(MotionEvent.ACTION_MOVE, drag.x, interceptY, drag.downTime)) }
        ui { assertTrue("The real content must accept the scrolling MOVE",
            dispatch(MotionEvent.ACTION_MOVE, drag.x, drag.y, drag.downTime)) }
        await("accepted held drag has moved actual library content") {
            library.isPointerSequenceActive && library.scrollState == RecyclerView.SCROLL_STATE_DRAGGING &&
                nativeHomeScrollPosition(library) > drag.before
        }
        ui { drag.scrolled = nativeHomeScrollPosition(library); assertHeldGeometry(drag) }
        return drag
    }

    private fun NativeHomeMotionFixture.assertHeldGeometry(drag: HeldDrag) {
        assertTrue("The touch stream must still be owned", library.isPointerSequenceActive)
        assertTrue("The header must remain expanded throughout the accepted touch stream", controls().isShown)
        assertEquals("Scrolling must not relocate or resize its input surface while held", drag.grid, bounds(library))
        assertEquals("An unrelated render must not move the held header", drag.header, bounds(controls()))
        assertFullTargets()
    }

    private fun NativeHomeMotionFixture.resetLibraryTop() {
        ui {
            library.stopScroll()
            assertTrue("The selected Library action must remain usable", button("Library").performClick())
        }
        await("expanded Library returns to the top before the next independent input") {
            !library.canScrollVertically(-1) && library.canScrollVertically(1) && controls().isShown &&
                library.scrollState == RecyclerView.SCROLL_STATE_IDLE && !home.isLayoutRequested && !library.isLayoutRequested
        }
    }

    private data class QualifiedFocusTarget(val view: View, val key: String, val position: Int, val before: String)

    private fun NativeHomeMotionFixture.focusFullyVisibleDocument(): QualifiedFocusTarget {
        val viewport = Rect(library.paddingLeft, library.paddingTop,
            library.width - library.paddingRight, library.height - library.paddingBottom)
        val layout = requireNotNull(library.layoutManager)
        val documentsByKey = state.entries.filterIsInstance<LibraryEntry.Document>().associateBy { it.key }
        val children = (0 until library.childCount).map(library::getChildAt)
        val target = children.firstOrNull { row ->
            val position = library.getChildAdapterPosition(row)
            val document = (row.tag as? String)?.let { documentsByKey[it] }
            val decorated = Rect()
            layout.getDecoratedBoundsWithMargins(row, decorated)
            val raw = nativeHomeBounds(row, clipped = false)
            row.isAttachedToWindow && row.isShown && row.isEnabled && row.isFocusable && row.isClickable &&
                position in 0 until (library.adapter?.itemCount ?: 0) && document != null &&
                row.tooltipText?.toString() == document.value.title && row.scrollX == 0 && row.scrollY == 0 &&
                !decorated.isEmpty && viewport.contains(decorated) && raw != null && raw == nativeHomeBounds(row)
        }
        val row = requireNotNull(target) {
            "No fully visible real document can qualify keyboard entry without moving the viewport; " +
                "padded=$viewport candidates=${children.take(12).joinToString(" | ") { focusGeometry(it) }}; ${snapshot()}"
        }
        val qualified = QualifiedFocusTarget(row, row.tag as String, library.getChildAdapterPosition(row), focusGeometry(row))
        // Whole-grid focus may legitimately reveal a clipped first child. Enter through a real,
        // already-visible card so ordinary focus dispatch cannot contaminate the sampled Page Down.
        val accepted = row.requestFocus()
        assertTrue("The qualified document must accept normal focus; before={${qualified.before}} after={${focusGeometry(row)}}", accepted)
        return qualified
    }

    private fun NativeHomeMotionFixture.focusGeometry(row: View): String {
        val decorated = Rect()
        val layout = library.layoutManager
        val hasDecoratedBounds = layout != null && row.layoutParams is RecyclerView.LayoutParams
        if (hasDecoratedBounds) layout?.getDecoratedBoundsWithMargins(row, decorated)
        return "key=${row.tag} title=${row.tooltipText} position=${library.getChildAdapterPosition(row)} " +
            "attached=${row.isAttachedToWindow} parentIsGrid=${row.parent === library} enabled=${row.isEnabled} " +
            "focusable=${row.isFocusable} focused=${row.hasFocus()} actualFocus=${library.findFocus()?.tag} " +
            "rowScroll=${row.scrollX},${row.scrollY} decorated=${if (hasDecoratedBounds) decorated else null} " +
            "padded=${Rect(library.paddingLeft, library.paddingTop, library.width - library.paddingRight, library.height - library.paddingBottom)} " +
            "raw=${nativeHomeBounds(row, clipped = false)} clipped=${nativeHomeBounds(row)} " +
            "grid=${nativeHomeBounds(library, clipped = false)} scrollbarOffset=${nativeHomeScrollPosition(library)}"
    }

    private fun NativeHomeMotionFixture.controls(): NativeLibraryControls =
        nativeTestViews(home).filterIsInstance<NativeLibraryControls>().single()

    private fun NativeHomeMotionFixture.assertFullTargets() {
        for (label in listOf("Open", "Library", "Recents")) {
            val target = button(label)
            val raw = bounds(target)
            val visible = requireNotNull(nativeHomeBounds(target)) { "$label is clipped out of the owned window" }
            assertTrue("$label must remain an enabled action", target.isEnabled)
            assertTrue("$label must retain a full 48dp target", raw.width() >= 48f * density - 1f && raw.height() >= 48f * density - 1f)
            assertEquals("$label must remain fully inside the viewport", raw, visible)
        }
    }
}
