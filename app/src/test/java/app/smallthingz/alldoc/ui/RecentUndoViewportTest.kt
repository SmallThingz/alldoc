package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.state.RecentDismissal
import app.smallthingz.alldoc.state.RecentUndoRestoration
import org.junit.Assert.*
import org.junit.Test

class RecentUndoViewportTest {
    private val a = RecentMembership("a", 1)
    private val b = RecentMembership("b", 2)
    private val c = RecentMembership("c", 3)
    private val geometry = RecentViewportGeometry(360, 500, -12, 488, 1f, 1f)
    private val before = RecentVisibleRow("a", -20, 80)
    private val capture = RecentUndoViewportCapture(a, -20, listOf(a, b, c), geometry, before)
    private val removed = RecentUndoViewportObservation(listOf(b, c), geometry,
        listOf(RecentVisibleRow("b", -20, 80), RecentVisibleRow("c", 60, 80)), true, false, null)
    private val event = RecentUndoRestoration(RecentDismissal("a", 10, "A", 1), 11)
    private fun lease() = requireNotNull(decideRecentUndoViewport(capture, removed).capture)

    @Test fun onlyMatchingSuccessfulUndoRestoresTheOriginalPartiallyClippedRow() {
        val lease = lease()
        assertTrue(lease.removalObserved)
        assertEquals(-20, lease.offset)
        val restored = removed.copy(membership = listOf(a.copy(revision = 11), b, c), restoration = event)
        val result = decideRecentUndoViewport(lease, restored)
        assertEquals(0, result.restoreIndex)
        assertNull(result.capture)
        assertNull("Same-hash reopening is not Undo", decideRecentUndoViewport(lease, restored.copy(restoration = null)).restoreIndex)
    }

    @Test fun userMovementNavigationGeometryAndNewerHistoryRetireTheCapture() {
        for (changed in listOf(removed.copy(scrolling = true), removed.copy(active = false),
            removed.copy(geometry = geometry.copy(fontScale = 2f)),
            removed.copy(visible = listOf(RecentVisibleRow("b", -40, 80))),
            removed.copy(membership = listOf(RecentMembership("new", 20), b, c)),
            removed.copy(restoration = event.copy(dismissal = event.dismissal.copy(previousRevision = 99))))) {
            val decision = decideRecentUndoViewport(lease(), changed)
            assertNull(decision.capture)
            assertNull(decision.restoreIndex)
        }
    }

    @Test fun successfulUndoWaitsForItsExactAsynchronouslyPublishedMembership() {
        val lease = lease()
        val uncommitted = decideRecentUndoViewport(lease, removed.copy(restoration = event))
        assertEquals("Committed survivors must retain the pending restoration", lease, uncommitted.capture)
        assertNull(uncommitted.restoreIndex)
        val waiting = decideRecentUndoViewport(requireNotNull(uncommitted.capture),
            removed.copy(membership = listOf(a.copy(revision = -1), b, c), restoration = event))
        assertEquals(lease, waiting.capture)
        assertNull(waiting.restoreIndex)
        val restored = removed.copy(membership = listOf(a.copy(revision = 11), b, c), restoration = event)
        assertEquals(0, decideRecentUndoViewport(requireNotNull(waiting.capture), restored).restoreIndex)
        val reopened = restored.copy(membership = listOf(a.copy(revision = 12), b, c))
        assertNull("A newer concrete membership must retire a waiting Undo", decideRecentUndoViewport(lease, reopened).capture)
        assertNull(decideRecentUndoViewport(lease, reopened).restoreIndex)
    }

    @Test fun completedScrollInUndoSnapshotDoesNotRestoreAndEarlyUndoCannotInventABaseline() {
        val restored = removed.copy(membership = listOf(a.copy(revision = 11), b, c), restoration = event)
        val moved = restored.copy(visible = listOf(RecentVisibleRow("b", -40, 80)))
        assertNull(decideRecentUndoViewport(lease(), moved).restoreIndex)
        assertNull(decideRecentUndoViewport(lease(), moved).capture)
        assertNull(decideRecentUndoViewport(capture, restored).restoreIndex)
        assertNull(decideRecentUndoViewport(capture, restored).capture)
    }

    @Test fun noSurvivingDocumentAnchorCannotProveTheViewportWasUnchanged() {
        val only = capture.copy(membership = listOf(a))
        val empty = removed.copy(membership = emptyList(), visible = emptyList())
        val lease = requireNotNull(decideRecentUndoViewport(only, empty).capture)
        assertNull(lease.survivingAnchor)
        val restored = empty.copy(membership = listOf(a.copy(revision = 11)), restoration = event)
        assertNull(decideRecentUndoViewport(lease, restored).capture)
        assertNull("A completed scroll of empty-state/debug content cannot be ruled out", decideRecentUndoViewport(lease, restored).restoreIndex)
    }

    @Test fun removingANonFirstVisibleRowDoesNotTurnUndoIntoScrollToTop() {
        val row = RecentVisibleRow("b", 60, 80)
        val second = capture.copy(removed = b, offset = row.offset)
        val after = removed.copy(membership = listOf(a, c), visible = listOf(before, RecentVisibleRow("c", 60, 80)))
        val lease = requireNotNull(decideRecentUndoViewport(second, after).capture)
        val undo = RecentUndoRestoration(RecentDismissal("b", 20, "B", 2), 21)
        val result = decideRecentUndoViewport(lease, after.copy(membership = listOf(a, b.copy(revision = 21), c), restoration = undo))
        assertEquals(1, result.restoreIndex)
        assertEquals(60, lease.offset)
    }
}
