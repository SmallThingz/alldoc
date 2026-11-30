package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.state.LibraryFolderKey
import app.smallthingz.alldoc.state.LibraryFolderPath
import app.smallthingz.alldoc.state.LibraryFolderSegment
import app.smallthingz.alldoc.state.LibraryFolderSnapshot
import app.smallthingz.alldoc.state.LibraryHierarchyState
import org.junit.Assert.*
import org.junit.Test

class LibraryFolderNavigationTest {
    private fun path(root: String = "grant", generation: Long = 1, vararg nodes: String) = LibraryFolderPath(
        LibraryFolderSnapshot(root, generation, "opaque-root", "Root", LibraryHierarchyState.CURRENT),
        (listOf("opaque-root") + nodes).map { LibraryFolderSegment(it, null) })

    @Test fun newerNavigationAndBackDiscardLateResultsWithoutLosingTheValidatedPath() {
        val navigation = LibraryFolderNavigation()
        val root = path()
        val first = navigation.begin("grant", null, false)
        assertTrue(navigation.loading)
        assertTrue(navigation.finish(first, root))
        val childKey = LibraryFolderKey("grant", "opaque-root", "opaque-child")
        val child = navigation.begin("grant", navigation.enter(root, childKey), true)
        assertEquals(root, navigation.path)
        assertTrue(navigation.loading)
        assertNull("No second child activation while loading", navigation.enter(root, childKey))
        val back = navigation.begin("grant", navigation.navigate(root, root.segments.lastIndex), true)
        assertFalse("Cancelled child completion cannot replace Back", navigation.finish(child, path(nodes = arrayOf("opaque-child"))))
        assertTrue(navigation.finish(back, root))
        assertEquals(root, navigation.path)
        assertFalse(navigation.loading)
        val newer = navigation.begin("other-grant", null, false)
        assertNull(navigation.path)
        assertFalse(navigation.finish(back, root))
        assertTrue(navigation.finish(newer, path(root = "other-grant")))
        assertEquals("other-grant", navigation.root)
    }

    @Test fun callbacksRequireTheCurrentSnapshotAndActualVisitedEdges() {
        val navigation = LibraryFolderNavigation()
        val current = path(generation = 5, nodes = arrayOf("a", "shared"))
        val request = navigation.begin("grant", current.segments.map { it.uri }, false)
        navigation.finish(request, current)
        assertNull(navigation.enter(current.copy(snapshot = current.snapshot.copy(generation = 4)), LibraryFolderKey("grant", "shared", "next")))
        assertNull(navigation.enter(current, LibraryFolderKey("other", "shared", "next")))
        assertNull(navigation.enter(current, LibraryFolderKey("grant", "wrong-parent", "next")))
        assertEquals(listOf("opaque-root", "a", "shared", "next"), navigation.enter(current, LibraryFolderKey("grant", "shared", "next")))
        assertEquals("Observed cycle returns to the visited ancestor, never an inferred parent",
            listOf("opaque-root", "a"), navigation.enter(current, LibraryFolderKey("grant", "shared", "a")))
        assertNull(navigation.navigate(current, -1))
        assertEquals(listOf("opaque-root", "a"), navigation.navigate(current, 1))
    }

    @Test fun unknownHierarchyAndFailedNavigationRemainDistinctFromAnEmptyFolder() {
        val navigation = LibraryFolderNavigation()
        val legacy = navigation.begin("legacy-grant", null, false)
        assertTrue(navigation.finish(legacy, null))
        assertEquals("legacy-grant", navigation.root)
        assertNull(navigation.path); assertNull(navigation.error); assertFalse(navigation.loading)
        val current = path()
        navigation.finish(navigation.begin("grant", null, false), current)
        val failed = navigation.begin("grant", listOf("opaque-root", "child"), true)
        assertTrue(navigation.finish(failed, null, "Read failed"))
        assertEquals(current, navigation.path)
        assertEquals("Read failed", navigation.error)
        assertNull(navigation.enter(current, LibraryFolderKey("grant", "opaque-root", "child")))
        assertEquals("Back remains available on the last validated path", listOf("opaque-root"), navigation.navigate(current, 0))
        assertFalse(navigation.loading)
        val leave = navigation.begin(null, null, false)
        assertFalse(navigation.loading); assertNull(navigation.path)
        assertFalse(navigation.finish(failed, path(nodes = arrayOf("child"))))
        assertTrue(navigation.current(leave))
    }
}
