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
            assertEquals("Notes.rtf · Documents · Matched: Alias.rtf", b.label(0))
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

    @Test fun selectionKeepsTheExactMatchingLocationOnlyWhileItsPageIsCurrent() {
        val parent = Job()
        val scope = CoroutineScope(parent + Dispatchers.Unconfined)
        try {
            val other = note.copy(id = 27, uri = "content://fixture/second", revision = 15)
            val read = LibraryPageRead(scope, { true }) { LibraryPage(9, listOf(note, other)) }
            assertSame(note, read.selected(9, 0))
            assertSame(other, read.selected(9, 1))
            assertNull(read.selected(8, 1))
            assertNull(read.selected(9, -1))
            assertNull(read.selected(9, 2))
            read.close()
            assertNull(read.selected(9, 0))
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
