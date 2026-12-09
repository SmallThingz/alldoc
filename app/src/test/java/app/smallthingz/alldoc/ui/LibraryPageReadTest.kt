package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.state.LibraryCategory
import app.smallthingz.alldoc.state.LibraryDocument
import app.smallthingz.alldoc.state.LibraryPage
import app.smallthingz.alldoc.state.LibraryRepresentative
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class LibraryPageReadTest {
    private val note = LibraryDocument(12, null, "Alias.rtf", "text/rtf", -1,
        "content://fixture/note", 5, 7, LibraryCategory.DOCUMENTS,
        representative = LibraryRepresentative("Notes.rtf", 12))

    @Test fun onlyTheCurrentReadPublishesEvenWhenRetiredCodeReturnsOrThrows() = runBlocking {
        for (fail in listOf(false, true)) {
            val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
            val finish = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            val values = mutableListOf<Int>()
            val a = LibraryPageRead(scope, { values.add(-99); true }) {
                withContext(NonCancellable) { entered.complete(Unit); finish.await() }
                if (fail) error("late read failure")
                LibraryPage(1, emptyList())
            }
            entered.await()
            a.close()
            val b = LibraryPageRead(scope, { values.add(it); true }) { LibraryPage(2, listOf(note)) }
            finish.complete(Unit)
            assertEquals(listOf(1), values)
            assertEquals(2L, b.generation())
            assertEquals("Notes.rtf · Matched: Alias.rtf", b.label(0))
            b.close()
        }
    }

    @Test fun catalogChangingDuringReadPublishesOnlyTheReplacementOrOneFailure() {
        val parent = Job()
        val scope = CoroutineScope(parent + Dispatchers.Unconfined)
        try {
            for (changesAgain in listOf(false, true)) {
                var reads = 0
                val results = mutableListOf<Int>()
                LibraryPageRead(scope, { results.add(it); true }) {
                    reads++
                    if (reads == 1 || changesAgain) throw ConcurrentModificationException()
                    LibraryPage(12, listOf(note))
                }.use { page ->
                    assertEquals(2, reads)
                    assertEquals(listOf(if (changesAgain) -1 else 1), results)
                    if (changesAgain) assertThrows(IllegalStateException::class.java) { page.generation() }
                    else assertEquals(12L, page.generation())
                }
            }
        } finally { parent.cancel() }
    }

    @Test fun retiredReadDoesNotRestartAfterCatalogInvalidation() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var reads = 0
        val results = mutableListOf<Int>()
        val read = LibraryPageRead(scope, { results.add(it); true }) {
            reads++
            withContext(NonCancellable) { entered.complete(Unit); finish.await() }
            throw ConcurrentModificationException()
        }
        entered.await()
        read.close()
        finish.complete(Unit)
        assertEquals(1, reads)
        assertTrue(results.isEmpty())
    }

    @Test fun compactRowsExposeTheirFileFormatAndKeepTheMatchedLocation() {
        val actual = note.copy(title = "Budget.xlsx", mimeType = null, representative = null)
        val raw = actual.copy(hash = "verified", mimeType = "text/plain")
        val alternate = note.copy(id = 29, uri = "content://fixture/alternate")
        val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
        try {
            LibraryPageRead(scope, { true }) { LibraryPage(17, listOf(note, alternate, actual, raw)) }.use { read ->
                assertEquals("Notes.rtf · Matched: Alias.rtf", read.label(0))
                assertEquals("Notes.rtf, Word processing document, Matched: Alias.rtf", read.accessibilityName(0))
                assertEquals(read.accessibilityName(0), read.accessibilityName(1))
                assertSame(alternate, read.selected(17, 1, alternate.id))
                assertEquals("Budget.xlsx", read.label(2))
                assertEquals("Budget.xlsx, Spreadsheet", read.accessibilityName(2))
                assertEquals("Budget.xlsx, Plain text document", read.accessibilityName(3))
            }
        } finally { scope.coroutineContext[Job]?.cancel() }
    }

    @Test fun compactCaptionIncludesOnlyTheDetectedTypeNotAlreadyExplainedByItsName() {
        val deck = note.copy(title = "Board", representative = null,
            mimeType = "application/vnd.openxmlformats-officedocument.presentationml.presentation")
        val alias = deck.copy(id = 13, title = "Board.pptx", representative = LibraryRepresentative("Board", 15))
        val raw = deck.copy(id = 14, title = "Board.pptx", mimeType = "text/plain", hash = "verified")
        val unknown = deck.copy(id = 15, mimeType = null)
        val conventional = deck.copy(id = 16, title = "Board.pptx")
        val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
        try {
            LibraryPageRead(scope, { true }) { LibraryPage(5, listOf(deck, alias, raw, unknown, conventional)) }.use { read ->
                assertEquals("Board · PPT", read.label(0))
                assertEquals("Board · Matched: Board.pptx · PPT", read.label(1))
                assertEquals("Board.pptx · TXT", read.label(2))
                assertEquals("Board", read.label(3))
                assertEquals("Board.pptx", read.label(4))
                assertEquals("Board, Presentation, Matched: Board.pptx", read.accessibilityName(1))
                assertSame(alias, read.selected(5, 1, alias.id))
            }
        } finally { scope.coroutineContext[Job]?.cancel() }
    }

    @Test fun selectionKeepsTheExactMatchingLocationOnlyWhileItsPageIsCurrent() {
        val parent = Job()
        val scope = CoroutineScope(parent + Dispatchers.Unconfined)
        try {
            val other = note.copy(id = 27, uri = "content://fixture/second", revision = 15)
            val read = LibraryPageRead(scope, { true }) { LibraryPage(9, listOf(note, other)) }
            assertSame(note, read.selected(9, 0, note.id))
            assertSame(other, read.selected(9, 1, other.id))
            assertNull(read.selected(8, 1, other.id))
            assertNull(read.selected(9, -1, note.id))
            assertNull(read.selected(9, 2, other.id))
            read.close()
            assertNull(read.selected(9, 0, note.id))
        } finally { parent.cancel() }
    }

    @Test fun adjacentFailureAndRetryKeepSelectionBoundToTheDisplayedPage() {
        val parent = Job()
        val scope = CoroutineScope(parent + Dispatchers.Unconfined)
        try {
            val next = note.copy(id = 93, uri = "content://fixture/next", revision = 21)
            val notices = mutableListOf<Int>()
            val first = LibraryPageRead(scope, { notices.add(it); true }) { LibraryPage(9, listOf(note)) }
            val failed = LibraryPageRead(scope, { notices.add(it); true }) { error("failed append") }
            assertSame(note, first.selected(9, 0, note.id))
            assertNull(failed.selected(9, 0, note.id))
            failed.close()

            val gate = CompletableDeferred<Unit>()
            val retry = LibraryPageRead(scope, { notices.add(it); true }) {
                gate.await()
                LibraryPage(9, listOf(next))
            }
            assertNull(retry.selected(9, 0, next.id))
            assertSame(note, first.selected(9, 0, note.id))
            gate.complete(Unit)
            assertEquals(first.label(0), retry.label(0))
            val oldId = first.documentId(0)
            val newId = retry.documentId(0)
            assertEquals(note.id, oldId)
            assertEquals(next.id, newId)
            // Both reads have the same generation, slot, title and format, but different source documents.
            assertNull(retry.selected(9, 0, oldId))
            assertNull(first.selected(9, 0, newId))
            assertSame(next, retry.selected(9, 0, newId))
            first.close()
            assertNull(first.selected(9, 0, note.id))
            assertSame(next, retry.selected(9, 0, next.id))
            assertEquals(listOf(1, -1, 1), notices)
            retry.close()
        } finally { parent.cancel() }
    }

    @Test fun emptyPageFailureAndRefusedWakeAreDistinct() {
        val parent = Job()
        val scope = CoroutineScope(parent + Dispatchers.Unconfined)
        try {
            val values = mutableListOf<Int>()
            LibraryPageRead(scope, { values.add(it); true }) { LibraryPage(8, emptyList()) }.use {
                assertEquals(8L, it.generation())
            }
            LibraryPageRead(scope, { values.add(it); true }) { error("read failed") }.use {
                assertThrows(IllegalStateException::class.java) { it.generation() }
            }
            LibraryPageRead(scope, { values.add(it); false }) { LibraryPage(9, listOf(note)) }.use {
                assertThrows(IllegalStateException::class.java) { it.label(0) }
            }
            assertEquals(listOf(0, -1, 1), values)
        } finally { parent.cancel() }
    }
}
