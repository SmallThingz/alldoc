package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.state.LibraryCategory
import app.smallthingz.alldoc.state.LibraryTypeStore
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryTypeSettingsTest {
    private val books = setOf(LibraryCategory.BOOKS)
    private val slides = setOf(LibraryCategory.PRESENTATIONS)

    private class Ui : CoroutineDispatcher() {
        private val queue = ConcurrentLinkedQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { queue.add(block) }
        fun drain() { while (true) (queue.poll() ?: return).run() }
    }

    private class Store(var saved: Set<LibraryCategory>) : LibraryTypeStore {
        var read: () -> Unit = {}
        var beforeSave: (Set<LibraryCategory>) -> Unit = {}
        val writes = mutableListOf<Set<LibraryCategory>>()
        override fun hiddenTypes(): Set<LibraryCategory> { read(); return saved }
        override fun setHiddenTypes(categories: Set<LibraryCategory>) {
            beforeSave(categories)
            writes.add(categories)
            saved = categories
        }
        override fun close() = Unit
    }

    private class Screen(store: Store) : AutoCloseable {
        val ui = Ui()
        private val scope = CoroutineScope(SupervisorJob() + ui)
        val applied = mutableListOf<Set<LibraryCategory>>()
        val errors = mutableListOf<String>()
        var ready = 0
        val settings = LibraryTypeSettings(scope, { store }, applied::add) { _, e -> errors.add(e.message.orEmpty()) }
        fun load() {
            settings.load { ready++ }
            ui.drain()
        }
        override fun close() = scope.cancel()
    }

    private class Gate {
        private val entered = CountDownLatch(1)
        private val released = CountDownLatch(1)
        fun block() { entered.countDown(); check(released.await(5, TimeUnit.SECONDS)) }
        fun await() = assertTrue(entered.await(5, TimeUnit.SECONDS))
        fun release() = released.countDown()
    }

    private fun settle(vararg screens: Screen) {
        runBlocking { ReaderStateQueue.read { Unit } }
        screens.forEach { it.ui.drain() }
    }

    @Test fun delayedHydrationCannotUndoNewSelectionOrSurfaceAnObsoleteError() {
        for (failRead in listOf(false, true)) {
            val gate = Gate()
            val store = Store(books)
            store.read = {
                store.read = {}
                gate.block()
                if (failRead) throw IOException("old read")
            }
            Screen(store).use { screen ->
                screen.load()
                try {
                    gate.await()
                    screen.settings.store(slides)
                } finally { gate.release() }
                settle(screen)
                assertEquals(listOf(slides), store.writes)
                assertTrue(screen.applied.isEmpty())
                assertTrue(screen.errors.isEmpty())
                assertEquals(1, screen.ready)
            }
        }
    }

    @Test fun failedSaveRollsBackOnlyItsOwnSelection() {
        val store = Store(books)
        val gate = Gate()
        store.beforeSave = { if (it == slides) { gate.block(); throw IOException("save failed") } }
        Screen(store).use { screen ->
            screen.load()
            settle(screen)
            assertEquals(listOf(books), screen.applied)
            screen.settings.store(slides)
            try {
                gate.await()
                screen.settings.store(emptySet())
            } finally { gate.release() }
            settle(screen)
            assertEquals(listOf(emptySet<LibraryCategory>()), store.writes)
            assertEquals(listOf(books), screen.applied)
            assertTrue(screen.errors.isEmpty())
            screen.settings.store(slides)
            settle(screen)
            assertEquals(listOf(books, emptySet<LibraryCategory>()), screen.applied)
            assertEquals(listOf("save failed"), screen.errors)
            assertTrue(store.saved.isEmpty())
        }
    }

    @Test fun replacementReadsAcceptedWriteAfterOriginalScreenRetires() {
        val store = Store(books)
        val gate = Gate()
        val first = Screen(store)
        Screen(store).use { replacement ->
            ReaderStateQueue.afterWrites { gate.block() }
            try {
                gate.await()
                first.settings.store(books)
                first.settings.store(slides)
                first.close()
                replacement.load()
            } finally { gate.release() }
            settle(first, replacement)
            assertEquals(listOf(slides), store.writes)
            assertEquals(listOf(slides), replacement.applied)
            assertEquals(1, replacement.ready)
            assertTrue(first.applied.isEmpty())
            assertTrue(first.errors.isEmpty())
        }
    }

    @Test fun retiredSaveFailureCannotReachReplacement() {
        val store = Store(books)
        val gate = Gate()
        store.beforeSave = { gate.block(); throw IOException("retired write") }
        val first = Screen(store)
        Screen(store).use { replacement ->
            first.settings.store(slides)
            try {
                gate.await()
                first.close()
                replacement.load()
            } finally { gate.release() }
            settle(first, replacement)
            assertEquals(books, store.saved)
            assertTrue(first.errors.isEmpty())
            assertTrue(first.applied.isEmpty())
            assertEquals(listOf(books), replacement.applied)
            assertTrue(replacement.errors.isEmpty())
        }
    }
}
