package app.smallthingz.alldoc.ui

import android.database.Cursor
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteCursorDriver
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteQuery
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.LibraryCatalog
import app.smallthingz.alldoc.state.LibraryFile
import app.smallthingz.alldoc.state.LibraryFolderObservation
import app.smallthingz.alldoc.state.LibraryQuery
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeNestedFolderRetryTest {
    @Test fun retryReopensTheRequestedNestedFolderAndWaitsForItsOwnEmptyPage() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val root = LibraryCatalog(fixture.context).use { catalog ->
                val generation = catalog.beginScan(ROOT)
                catalog.addRoot(ROOT)
                assertTrue(catalog.beginFolderScan(ROOT, generation, TOP, "Owned retry root"))
                assertTrue(catalog.recordFolders(ROOT, generation, listOf(
                    LibraryFolderObservation(TOP, PARENT, "Parent folder"),
                    LibraryFolderObservation(PARENT, TARGET, "Target folder"),
                    LibraryFolderObservation(TARGET, DESCENDANT, "Descendant folder"),
                )))
                val populatedFolders = listOf(TOP to ROOT_TITLE, PARENT to STALE_TITLE, DESCENDANT to DESCENDANT_TITLE)
                for ((parent, name) in populatedFolders) {
                    assertNotNull(catalog.discover(
                        LibraryFile("$parent/$name", name, "text/markdown", 16, 1, parentUri = parent), ROOT, generation))
                }
                assertTrue(catalog.finishScan(ROOT, generation))
                val targetPath = requireNotNull(catalog.folderPath(ROOT, listOf(TOP, PARENT, TARGET)))
                assertEquals(TARGET, targetPath.segments.last().uri)
                // Both a root-location fallback and any wrong live folder must yield real documents.
                assertEquals(populatedFolders.map { it.second }.toSet(),
                    catalog.pageSnapshot(0, 4, LibraryQuery(rootUri = ROOT)).rows.map { it.title }.toSet())
                for ((folder, title) in populatedFolders) {
                    assertEquals("Direct documents for $folder", listOf(title),
                        catalog.pageSnapshot(0, 4, LibraryQuery(rootUri = ROOT, folderUri = folder)).rows.map { it.title })
                }
                assertTrue(catalog.pageSnapshot(0, 4, LibraryQuery(rootUri = ROOT, folderUri = TARGET)).rows.isEmpty())
                catalog.rootSummaries().single()
            }
            val reads = CatalogReads()
            lateinit var library: ReaderLibrary
            fixture.launch(width = 0, onCreate = { reader ->
                // No storage scan or grants. The route still exercises the real model and both pagers.
                reader.setAppVisible(false)
                library = field(ReaderModel::class.java, "library").get(reader) as ReaderLibrary
                val catalog = field(ReaderLibrary::class.java, "catalog").get(library) as LibraryCatalog
                val helper = field(LibraryCatalog::class.java, "helper").get(catalog) as SQLiteOpenHelper
                helper.setOpenParams(SQLiteDatabase.OpenParams.Builder()
                    .addOpenFlags(SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING)
                    .setErrorHandler { throw SQLiteDatabaseCorruptException("The library index is damaged.") }
                    .setCursorFactory(reads)
                    .build())
            })
            launchReaderTestActivity().use { scenario ->
                var mountedApp: NativeReaderApp? = null
                var observedAdapter: RecyclerView.Adapter<*>? = null
                lateinit var home: NativeReaderHome
                lateinit var decor: View
                lateinit var pane: NativeHomeCollectionView
                val reader = fixture.reader
                val deadline = SystemClock.uptimeMillis() + 40_000
                var prematureEmpty = false
                val emptyObserver = object : RecyclerView.AdapterDataObserver() {
                    override fun onChanged() {
                        if (!reads.documentReadCompleted.get() && pane.committedItems.any { it.key == "folder-empty" }) {
                            prematureEmpty = true
                        }
                    }

                    override fun onItemRangeInserted(positionStart: Int, itemCount: Int) = onChanged()
                }
                fun await(message: String, ready: () -> Boolean) = awaitWindow(scenario, deadline, message, ready)
                fun settled() = home.rootView === decor && pane.rootView === decor && decor.hasWindowFocus() &&
                    !home.isLayoutRequested && pane.isShown &&
                    pane.isPointerInputAdmitted && !pane.isLayoutRequested && !pane.hasPendingAdapterUpdates() &&
                    !pane.isComputingLayout
                fun item(key: String) = pane.committedItems.singleOrNull { it.key == key }
                fun row(key: String): View? = pane.committedItems.indexOfFirst { it.key == key }.takeIf { it >= 0 }
                    ?.let { pane.findViewHolderForAdapterPosition(it)?.itemView }
                    ?.takeIf { it.tag == key && nativeTestBounds(it) != null }
                fun visibleDocument(title: String) =
                    pane.committedItems.singleOrNull { it.title == title }?.key?.let(::row) != null
                fun visibleLoadingStatus() =
                    row("folder-loading")?.let { nativeTestTextAction(it, "Loading documents") }
                fun childKey(title: String) = pane.committedItems.singleOrNull {
                    it.key.startsWith("folder-node:") && it.title == title
                }?.key
                fun path() = reader.folderPath?.segments?.map { it.uri }
                fun assertRowsMasked() {
                    assertFalse(pane.committedItems.any { it.title == STALE_TITLE || it.title == ROOT_TITLE })
                    assertNull(nativeTestTextAction(pane, STALE_TITLE))
                    assertNull(nativeTestTextAction(pane, ROOT_TITLE))
                    assertNull(item("folder-empty"))
                    assertFalse(pane.committedItems.any { it.title == "No matching documents" })
                }

                try {
                    scenario.onActivity { activity ->
                        activity.verifyTestDisplay()
                        decor = activity.window.decorView
                        val app = NativeReaderApp(activity, reader, null, onOpen = {}, onExport = { _, _ -> },
                            onShare = {}, onChooseStorage = {}, onPrint = {}, onLibraryAccess = {},
                            onInternalOpen = {}, onFullscreen = {}, externalDocument = { false }, savedState = null)
                        mountedApp = app
                        activity.setContentView(app.view)
                        app.start()
                        home = nativeTestViews(app.view).filterIsInstance<NativeReaderHome>().single()
                        pane = home.nativeHomeSection(2)
                    }
                    await("A focused Home exposes the Folders tab") {
                        home.hasWindowFocus() && visibleAction(home, "Folders")?.isEnabled == true
                    }
                    scenario.onActivity { activate(requireNotNull(visibleAction(home, "Folders"))) }
                    await("Owned Folders finishes its initial location discovery") {
                        settled() && reader.librarySettingsLoaded.value && !reader.folderRootsLoading &&
                            pane.committedItems.any { it.key.startsWith("folder-roots-empty:") }
                    }
                    scenario.onActivity {
                        // Supply only location discovery for the private catalog. No navigation,
                        // errors, paths, pages, or rendered state are assigned by the fixture.
                        ReaderLibrary::class.java.getDeclaredMethod("setFolderRoots", List::class.java)
                            .apply { isAccessible = true }.invoke(library, listOf(root))
                    }
                    val rootKey = "folder-location:$ROOT"
                    await("The real route exposes the seeded location") { settled() && row(rootKey) != null }
                    scenario.onActivity { activate(requireNotNull(row(rootKey))) }
                    await("The root path exposes its direct document and parent-folder action") {
                        settled() && path() == listOf(TOP) && childKey("Parent folder")?.let(::row) != null &&
                            visibleDocument(ROOT_TITLE)
                    }
                    scenario.onActivity { activate(requireNotNull(row(requireNotNull(childKey("Parent folder"))))) }
                    await("The populated parent and target folder both reach the owned viewport") {
                        settled() && path() == listOf(TOP, PARENT) && childKey("Target folder")?.let(::row) != null &&
                            visibleDocument(STALE_TITLE)
                    }
                    scenario.onActivity {
                        assertFalse(reader.libraryScanning)
                        observedAdapter = requireNotNull(pane.adapter).also { it.registerAdapterDataObserver(emptyObserver) }
                        reads.failAtEdge.set(reads.edgeReads.get() + 2)
                        activate(requireNotNull(row(requireNotNull(childKey("Target folder")))))
                    }

                    reads.failedEdge.awaitEntered("The nested edge reached the real SQLite read")
                    await("Opening folder is visible while the nested read is blocked") {
                        settled() && reader.folderNavigationLoading && reader.folderNavigationError == null &&
                            row("folder-navigation-loading") != null
                    }
                    scenario.onActivity {
                        assertEquals("Opening folder", item("folder-navigation-loading")?.title)
                        assertEquals(listOf(TOP, PARENT), path())
                        assertRowsMasked()
                    }
                    reads.failedEdge.release()
                    await("The failed navigation exposes its own Retry action") {
                        settled() && !reader.folderNavigationLoading && reader.folderNavigationError != null &&
                            row("folder-navigation-error")?.let { visibleAction(it, "Retry") } != null
                    }
                    scenario.onActivity {
                        assertEquals("Folder could not be opened", item("folder-navigation-error")?.title)
                        assertEquals(1, reads.injectedFailures.get())
                        assertRowsMasked()
                        reads.holdDocumentPage.set(true)
                        activate(requireNotNull(visibleAction(requireNotNull(row("folder-navigation-error")), "Retry")))
                    }

                    reads.documentPage.awaitEntered("Retry reached a real folder document-page query")
                    await("The mounted Loading documents row is visible while the target query waits") {
                        settled() && path() == listOf(TOP, PARENT, TARGET) && !reader.folderNavigationLoading &&
                            reader.folderNavigationError == null && visibleLoadingStatus() != null
                    }
                    scenario.onActivity {
                        assertEquals("Target folder", item("folder-location-heading")?.title)
                        assertNotNull("The owned loading row exposes visible status text", visibleLoadingStatus())
                        assertFalse(reads.documentReadCompleted.get())
                        assertNull(item("folder-navigation-error"))
                        assertRowsMasked()
                    }
                    reads.documentPage.release()
                    await("Only the successful empty document page exposes the empty message") {
                        settled() && reads.documentReadCompleted.get() && row("folder-empty") != null &&
                            childKey("Descendant folder") != null
                    }
                    scenario.onActivity {
                        assertEquals(listOf(TOP, PARENT, TARGET), path())
                        assertEquals("No indexed documents in this folder", item("folder-empty")?.title)
                        assertFalse("The adapter must never publish empty before the successful query", prematureEmpty)
                        assertEquals(1, reads.injectedFailures.get())
                        assertNull(item("folder-loading"))
                        assertNull(item("folder-navigation-error"))
                        assertFalse(pane.committedItems.any { it.title in setOf(ROOT_TITLE, STALE_TITLE, DESCENDANT_TITLE) })
                        assertTrue(pane.committedItems.any { it.title == "Descendant folder" })
                    }
                } finally {
                    reads.failedEdge.release()
                    reads.documentPage.release()
                    scenario.onActivity {
                        observedAdapter?.unregisterAdapterDataObserver(emptyObserver)
                        mountedApp?.dispose()
                    }
                }
            }
        }
    }

    private fun visibleAction(root: View, label: String): View? = nativeTestViews(root).singleOrNull { view ->
        view.isClickable && view.isEnabled && nativeTestBounds(view) != null && nativeTestReaderControlLabel(view, label)
    }

    private fun activate(view: View) {
        assertTrue(view.isEnabled && view.hasWindowFocus() && nativeTestBounds(view) != null)
        assertTrue(view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
    }

    private fun awaitWindow(scenario: ActivityScenario<ReaderTestActivity>, deadline: Long,
        message: String, ready: () -> Boolean) {
        val end = minOf(deadline, SystemClock.uptimeMillis() + 7_000)
        while (SystemClock.uptimeMillis() < end) {
            var admitted = false
            scenario.onActivity { admitted = ready() }
            if (admitted) return
            SystemClock.sleep(16)
        }
        throw AssertionError(message)
    }

    private class ReadGate {
        private val entered = CountDownLatch(1)
        private val released = CountDownLatch(1)

        fun awaitEntered(message: String) { assertTrue(message, entered.await(7, TimeUnit.SECONDS)) }

        fun hold() {
            entered.countDown()
            check(released.await(10, TimeUnit.SECONDS)) { "The test did not release its owned catalog cursor" }
        }

        fun release() = released.countDown()
    }

    private class CatalogReads : SQLiteDatabase.CursorFactory {
        val edgeReads = AtomicInteger()
        val failAtEdge = AtomicInteger(-1)
        val failedEdge = ReadGate()
        val injectedFailures = AtomicInteger()
        val holdDocumentPage = AtomicBoolean()
        val documentPage = ReadGate()
        val documentReadCompleted = AtomicBoolean()

        override fun newCursor(db: SQLiteDatabase, driver: SQLiteCursorDriver, table: String?, query: SQLiteQuery): Cursor {
            val sql = query.toString().removePrefix("SQLiteQuery: ")
            val gate = when {
                sql == EDGE_SQL && edgeReads.incrementAndGet() == failAtEdge.get() -> failedEdge
                sql.contains("WHERE fs.root=? AND member.parent=? AND fs.complete=1") &&
                    sql.endsWith("LIMIT ? OFFSET ?") && holdDocumentPage.compareAndSet(true, false) -> documentPage
                else -> return SQLiteCursor(driver, table, query)
            }
            return object : SQLiteCursor(driver, table, query) {
                private var admitted = false

                override fun getCount(): Int {
                    if (admitted) return super.getCount()
                    admitted = true
                    gate.hold()
                    val rows = super.getCount()
                    if (gate === failedEdge) {
                        check(rows == 1) { "The failed read must reach an existing nested edge" }
                        injectedFailures.incrementAndGet()
                        throw SQLiteException("Owned failure reading a nested folder edge")
                    }
                    check(rows == 0) { "Only the target may return zero documents, but the held query returned $rows" }
                    documentReadCompleted.set(true)
                    return rows
                }
            }
        }
    }

    private companion object {
        private const val ROOT = "content://alldoc-owned-folder-retry/tree/root"
        private const val TOP = "content://alldoc-owned-folder-retry/document/top"
        private const val PARENT = "content://alldoc-owned-folder-retry/document/parent"
        private const val TARGET = "content://alldoc-owned-folder-retry/document/target"
        private const val DESCENDANT = "content://alldoc-owned-folder-retry/document/descendant"
        private const val ROOT_TITLE = "Root-only.md"
        private const val STALE_TITLE = "Parent-only.md"
        private const val DESCENDANT_TITLE = "Descendant-only.md"
        private const val EDGE_SQL = "SELECT title FROM folder_links WHERE root=? AND generation=? AND parent=? AND uri=?"

        private fun field(owner: Class<*>, name: String) = owner.getDeclaredField(name).apply { isAccessible = true }
    }
}
