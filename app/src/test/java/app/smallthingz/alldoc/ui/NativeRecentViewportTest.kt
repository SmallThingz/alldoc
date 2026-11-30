package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.state.DocumentMetadata
import app.smallthingz.alldoc.state.DocumentState
import app.smallthingz.alldoc.state.StoredDocument
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeRecentViewportTest {
    private val a = document("a")
    private val b = document("b")
    private val recent = listOf(a, b)
    private val displayed = listOf(item("a"), item("b"))
    private val previous = recent to listOf("a", "b")
    private val requested = setOf("a", "b")
    private val layout = layout(row(0, "a", -10), row(1, "b", 70))

    @Test fun pixelMovementWithTheSameIntersectingDocumentsNeedsNoNewDemand() {
        for (delta in -9..9) {
            val moved = layout.copy(visibleItemsInfo = layout.visibleItemsInfo.map { it.copy(offset = it.offset + delta) })
            assertTrue(nativeRecentViewportMatches(moved, displayed, recent, null, previous, requested))
        }
        // Equality, not identity alone: freshly read but unchanged history is still the same demand.
        assertTrue(nativeRecentViewportMatches(layout, displayed, listOf(a.copy(), b.copy()), null, previous, requested))
    }

    @Test fun enteringLeavingAndReorderedRowsRequireTheExistingProjection() {
        val left = layout.copy(visibleItemsInfo = listOf(row(0, "a", -80), row(1, "b", 0)))
        assertFalse(nativeRecentViewportMatches(left, displayed, recent, null, previous, requested))
        val entered = layout(row(0, "a", -10), row(1, "b", 70), row(2, "c", 150))
        assertFalse(nativeRecentViewportMatches(entered, displayed + item("c"), recent + document("c"), null, previous, requested))
        val reordered = layout(row(1, "b", -10), row(0, "a", 70))
        assertFalse(nativeRecentViewportMatches(reordered, displayed, recent, null, previous, requested))
    }

    @Test fun sameHashRevisionMetadataAndSavedPositionChangesAreNotHidden() {
        val changed = listOf(a.copy(recentRevision = 2), a.copy(metadata = a.metadata.copy(title = "Renamed")),
            a.copy(state = a.state.copy(page = 4)))
        for (replacement in changed) {
            assertFalse(nativeRecentViewportMatches(layout, displayed, listOf(replacement, b), null, previous, requested))
        }
    }

    @Test fun pendingDiffUsesDisplayedKeysRatherThanStaleRowIndices() {
        val shifted = listOf(NativeHomeItem("heading", "Recent", NativeHomeKind.HEADER)) + displayed
        assertTrue(nativeRecentViewportMatches(layout, shifted, recent, null, previous, requested))
        assertFalse(nativeRecentViewportMatches(layout, listOf(item("a")), recent, null, previous, requested))
        assertFalse(nativeRecentViewportMatches(layout, listOf(item("a"), item("b").copy(kind = NativeHomeKind.ACTION)),
            recent, null, previous, requested))
    }

    @Test fun currentDocumentWithoutHistoryKeepsItsHashButAddsNoSavedDocument() {
        val currentLayout = layout(row(0, "current", -10), row(1, "a", 70))
        val currentItems = listOf(item("current"), item("a"))
        val demand = listOf(a) to listOf("current", "a")
        val requests = setOf("current", "a")
        assertTrue(nativeRecentViewportMatches(currentLayout, currentItems, recent, "current", demand, requests))
        assertFalse(nativeRecentViewportMatches(currentLayout, currentItems, recent, null, demand, requests))
        assertFalse(nativeRecentViewportMatches(currentLayout, currentItems, recent + document("current"), "current", demand, requests))
    }

    @Test fun duplicateGeometryFallsBackToTheOriginalDeduplication() {
        val duplicate = layout(row(0, "a", -10), row(0, "a", 30), row(1, "b", 110))
        assertFalse(nativeRecentViewportMatches(duplicate, displayed, recent, null, previous, requested))
        // History lookup must keep the first matching record, just like firstOrNull in the fallback.
        assertTrue(nativeRecentViewportMatches(layout, displayed, recent + a.copy(recentRevision = 99), null, previous, requested))
    }

    @Test fun resetMissingOrDifferentRequestsCannotSkipPreviewDelivery() {
        assertFalse(nativeRecentViewportMatches(layout, displayed, recent, null, null, requested))
        for (requests in listOf(emptySet(), setOf("a"), setOf("a", "c"), setOf("a", "b", "c"))) {
            assertFalse(nativeRecentViewportMatches(layout, displayed, recent, null, previous, requests))
        }
    }

    @Test fun nonDocumentAndFullyClippedRowsDoNotBecomeDemand() {
        val clipped = layout(row(0, "a", -80), row(1, "b", 200), row(2, "missing", 10),
            NativeRecentItemInfo(0, 123, 20, 80))
        val empty = emptyList<StoredDocument>() to emptyList<String>()
        assertTrue(nativeRecentViewportMatches(clipped, displayed + item("missing"), recent, null, empty, emptySet()))
        assertFalse(nativeRecentViewportMatches(clipped, displayed + item("missing"), recent, "missing", empty, emptySet()))
    }

    private fun document(hash: String) = StoredDocument(hash, DocumentMetadata(hash, "text/plain", 10), DocumentState(), 1)
    private fun item(hash: String) = NativeHomeItem(hash, hash, NativeHomeKind.RECENT)
    private fun row(index: Int, hash: String, top: Int) = NativeRecentItemInfo(index, hash, top, 80)
    private fun layout(vararg rows: NativeRecentItemInfo) = NativeRecentLayoutInfo(
        viewportStartOffset = 0, viewportEndOffset = 200, visibleItemsInfo = rows.toList())
}
