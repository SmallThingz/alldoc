package app.smallthingz.alldoc.state

import android.os.CancellationSignal
import android.os.OperationCanceledException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LibraryCatalogTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun hash(value: Int) = value.toString(16).padStart(64, '0')
    private fun file(name: String, bytes: Long = 12) = LibraryFile("content://catalog/$name", name, "text/markdown", bytes, 50)
    private inline fun database(limit: Int = 32, block: (LibraryCatalog, String) -> Unit) {
        val name = "catalog-${UUID.randomUUID()}.db"
        try { LibraryCatalog(context, name, limit).use { block(it, name) } }
        finally { context.deleteDatabase(name) }
    }

    @Test fun versionTenScopeChangeHidesRemovedFormatsWithoutDeletingRows() = database(limit = 256) { catalog, name ->
        val formats = listOf("page.html" to "text/html", "page.xhtml" to "application/xhtml+xml",
            "people.vcf" to "text/vcard", "events.ics" to "text/calendar", "notes.txt" to "text/plain",
            "old.png" to "image/png", "old.eml" to "message/rfc822")
        // Cross the migration's 128-row boundary and leave supported rows for pagination.
        val rows = (0 until 140).map { formats[it % formats.size] }
        val seeded = rows.mapIndexed { index, _ ->
            requireNotNull(catalog.resolve(requireNotNull(catalog.discover(file("seed-$index.md"))), hash(index + 1)))
        }
        val supported = (0 until 3).map { index ->
            requireNotNull(catalog.resolve(requireNotNull(catalog.discover(file("kept-$index.md"))), hash(200 + index)))
        }
        catalog.close()
        context.openOrCreateDatabase(name, 0, null).use { db ->
            for ((index, row) in rows.withIndex()) {
                db.execSQL("UPDATE locations SET title=?,mime=? WHERE uri=?", arrayOf<Any?>(row.first, row.second, seeded[index].uri))
                db.execSQL("UPDATE documents SET title=?,category=0 WHERE id=?", arrayOf<Any?>(row.first, seeded[index].id))
            }
            // A preserved v10 APK predates the scope marker and requires no schema upgrade.
            db.execSQL("DROP TABLE format_scope")
            assertEquals(10, db.version)
        }
        var migratedRevision = -1L
        LibraryCatalog(context, name).use { migrated ->
            for (sort in LibrarySort.entries) {
                val first = migrated.pageSnapshot(0, 2, LibraryQuery(sort = sort)).rows
                val second = migrated.pageSnapshot(2, 2, LibraryQuery(sort = sort)).rows
                assertEquals(2, first.size)
                assertEquals(1, second.size)
                assertEquals(supported.map { it.id }.toSet(), (first + second).map { it.id }.toSet())
            }
            assertTrue(migrated.pageSnapshot(0, 20, LibraryQuery(text = "page")).rows.isEmpty())
            for (old in seeded) {
                val retained = requireNotNull(migrated.location(old.uri))
                assertEquals(old.hash, retained.hash)
                assertEquals(LibraryCategory.OTHER, retained.category)
                assertNotNull(migrated.get(old.id))
            }
            migratedRevision = migrated.pageSnapshot(0, 20).generation
        }
        // A schema-v10 helper models the rollback APK: it must not invoke onUpgrade/onDowngrade.
        val rollback = object : android.database.sqlite.SQLiteOpenHelper(context, name, null, 10) {
            override fun onCreate(db: android.database.sqlite.SQLiteDatabase) = error("Existing catalog required")
            override fun onUpgrade(db: android.database.sqlite.SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("No schema upgrade expected")
        }
        rollback.use {
            val db = it.writableDatabase
            assertEquals(10, db.version)
            db.rawQuery("SELECT revision FROM format_scope WHERE id=1", null).use { cursor ->
                assertTrue(cursor.moveToFirst()); assertEquals(2, cursor.getInt(0))
            }
            db.rawQuery("SELECT count(*) FROM locations", null).use { cursor ->
                assertTrue(cursor.moveToFirst()); assertEquals(seeded.size + supported.size, cursor.getInt(0))
            }
            // Any repeated scope walk would need to read these tables. The marker-only reopen does not.
            db.execSQL("ALTER TABLE documents RENAME TO scope_test_documents")
        }
        try {
            LibraryCatalog(context, name).use { reopened ->
                assertTrue(reopened.roots().isEmpty())
            }
        } finally {
            context.openOrCreateDatabase(name, 0, null).use { db ->
                db.execSQL("ALTER TABLE scope_test_documents RENAME TO documents")
            }
        }
        LibraryCatalog(context, name).use { reopened ->
            assertEquals(migratedRevision, reopened.pageSnapshot(0, 20).generation)
        }
    }

    @Test fun rollbackWritesTriggerScopeRepairAndKeepSupportedAliases() = database { catalog, name ->
        val original = LibraryFile("content://catalog/a-original", "original.pdf", "application/pdf", 12, 50)
        val alias = LibraryFile("content://catalog/b-alias", "alias.pdf", "application/pdf", 12, 50)
        val first = requireNotNull(catalog.resolve(requireNotNull(catalog.discover(original)), hash(1)))
        requireNotNull(catalog.resolve(requireNotNull(catalog.discover(alias)), hash(1)))
        val standalone = requireNotNull(catalog.resolve(requireNotNull(catalog.discover(file("standalone.md"))), hash(2)))
        val before = catalog.pageSnapshot(0, 20).generation
        catalog.close()
        context.openOrCreateDatabase(name, 0, null).use { db ->
            // A rollback app can change names and re-admit formats without changing our marker.
            db.execSQL("UPDATE locations SET title='removed.html' WHERE uri=?", arrayOf<Any?>(first.uri))
            db.execSQL("UPDATE documents SET title='removed.html',category=0 WHERE id=?", arrayOf<Any?>(first.id))
            db.execSQL("UPDATE locations SET title='event.ics',mime='text/calendar' WHERE uri=?", arrayOf<Any?>(standalone.uri))
            db.execSQL("UPDATE documents SET title='event.ics',category=0 WHERE id=?", arrayOf<Any?>(standalone.id))
            db.execSQL("UPDATE ledger SET revision=revision+1 WHERE id=1")
        }
        var repairedRevision = -1L
        LibraryCatalog(context, name).use { reopened ->
            val visible = reopened.pageSnapshot(0, 20)
            assertEquals(before + 2, visible.generation)
            assertEquals(listOf(alias.uri), visible.rows.map { it.uri })
            assertEquals(first.hash, visible.rows.single().hash)
            assertEquals(setOf(first.uri, alias.uri), reopened.locationsForHash(hash(1)).toSet())
            assertNotNull(reopened.location(first.uri))
            assertNotNull(reopened.location(standalone.uri))
            assertEquals(LibraryCategory.OTHER, reopened.get(standalone.id)!!.category)
            // A current-app write advances both ledger and marker in the same transaction.
            reopened.discover(file("new.md"))
            repairedRevision = reopened.pageSnapshot(0, 20).generation
        }
        context.openOrCreateDatabase(name, 0, null).use { db ->
            db.rawQuery("SELECT ledger.revision,format_scope.ledger_revision FROM ledger,format_scope WHERE ledger.id=1 AND format_scope.id=1", null).use {
                assertTrue(it.moveToFirst()); assertEquals(it.getLong(0), it.getLong(1))
            }
            // Marker-only reopening must not read the document table, even after our own writes.
            db.execSQL("ALTER TABLE documents RENAME TO scope_test_documents")
        }
        try {
            LibraryCatalog(context, name).use { assertTrue(it.roots().isEmpty()) }
        } finally {
            context.openOrCreateDatabase(name, 0, null).use { db ->
                db.execSQL("ALTER TABLE scope_test_documents RENAME TO documents")
            }
        }
        LibraryCatalog(context, name).use { assertEquals(repairedRevision, it.pageSnapshot(0, 20).generation) }
    }

    @Test fun excludedAliasesNeverChooseScopedRepresentativesOrExposeFolders() {
        for (padding in listOf(0, 513)) database(limit = 1024) { catalog, name ->
            val root = "content://scope/root"
            val otherRoot = "content://scope/removed-only"
            val top = "content://scope/top"
            val goodFolder = "content://scope/good"
            val badFolder = "content://scope/bad"
            val generation = catalog.beginScan(root)
            catalog.beginFolderScan(root, generation, top, "Root")
            catalog.recordFolders(root, generation, listOf(LibraryFolderObservation(top, goodFolder, "Good"),
                LibraryFolderObservation(top, badFolder, "Bad")))
            val otherGeneration = catalog.beginScan(otherRoot)
            fun pdf(uri: String, title: String, parent: String? = null) = LibraryFile(uri, title, "application/pdf", 12, 50, parentUri = parent)
            val canonical = pdf("content://scope/outside", "Outside.pdf")
            catalog.resolve(requireNotNull(catalog.discover(canonical)), hash(1))
            val eligible = pdf("content://scope/z-kept", "Kept.pdf", goodFolder)
            val removed = mutableListOf(pdf("content://scope/a-removed", "ForbiddenSecret.pdf", goodFolder),
                pdf("content://scope/b-removed", "ForbiddenSecret.pdf", badFolder))
            removed += (0 until padding).map { pdf("content://scope/pad-${it.toString().padStart(4, '0')}", "ForbiddenSecret.pdf", goodFolder) }
            for (file in removed + eligible) {
                catalog.resolve(requireNotNull(catalog.discover(file, root, generation)), hash(1), root, generation)
            }
            catalog.discover(removed.first().copy(parentUri = null), otherRoot, otherGeneration)
            assertTrue(catalog.finishScan(root, generation))
            assertTrue(catalog.finishScan(otherRoot, otherGeneration))
            catalog.close()
            context.openOrCreateDatabase(name, 0, null).use { db ->
                for ((index, file) in removed.withIndex()) {
                    // Cover forbidden names and normalized MIME-only exclusions independently.
                    val title = if (index % 2 == 0) "ForbiddenSecret.HTML \t" else "ForbiddenSecret.pdf"
                    val mime = if (index % 2 == 0) "application/pdf" else " TEXT/CALENDAR ; charset=UTF-8 "
                    db.execSQL("UPDATE locations SET title=?,mime=? WHERE uri=?", arrayOf<Any?>(title, mime, file.uri))
                }
                db.execSQL("UPDATE ledger SET revision=revision+1 WHERE id=1")
            }
            LibraryCatalog(context, name, 1024).use { reopened ->
                for (sort in LibrarySort.entries) for (folder in listOf(null, goodFolder)) {
                    val query = LibraryQuery(rootUri = root, folderUri = folder, sort = sort)
                    assertEquals("padding=$padding / $query", listOf(eligible.uri), reopened.pageSnapshot(0, 1, query).rows.map { it.uri })
                    assertTrue(reopened.pageSnapshot(1, 1, query).rows.isEmpty())
                    assertEquals(listOf(eligible.uri), reopened.pageSnapshot(0, 1, query.copy(text = "Kept")).rows.map { it.uri })
                    assertTrue(reopened.pageSnapshot(0, 1, query.copy(text = "ForbiddenSecret")).rows.isEmpty())
                }
                assertTrue(reopened.pageSnapshot(0, 20, LibraryQuery(text = "ForbiddenSecret")).rows.isEmpty())
                assertTrue(reopened.pageSnapshot(0, 20, LibraryQuery(rootUri = otherRoot)).rows.isEmpty())
                assertTrue(reopened.pageSnapshot(0, 20, LibraryQuery(rootUri = root, folderUri = badFolder)).rows.isEmpty())
                assertEquals(1L, reopened.rootSummaries().single { it.uri == root }.documents)
                assertEquals(0L, reopened.rootSummaries().single { it.uri == otherRoot }.documents)
                assertEquals(listOf(goodFolder), reopened.folderChildren(root, top).rows.map { it.key.uri })
                assertNull(reopened.folderPath(root, listOf(top, badFolder)))
                val path = requireNotNull(reopened.folderPath(root, listOf(top)))
                assertNull(reopened.folderChildOffset(path, LibraryFolderKey(root, top, badFolder)))
                for (file in removed) assertNotNull("Excluded aliases stay stored", reopened.location(file.uri))
            }
        }
    }

    @Test fun sqlLocationExclusionsMatchTheRegistryPolicy() = database { catalog, name ->
        catalog.roots() // Initialize the owned test database.
        val sql = app.smallthingz.alldoc.core.DocumentFormats.nonExcludedLocationSql("candidate")
        context.openOrCreateDatabase(name, 0, null).use { db ->
            for (title in listOf("book.pdf", "page.HTML", "page.XHTML\t", "contact.VCARD\u00a0", "log.LOG", "guide.md", "Opaque")) {
                for (mime in listOf(null, "application/pdf", " TEXT/CALENDAR ; charset=UTF-8 ", "application/xhtml+xml", "text/plain")) {
                    val expected = !app.smallthingz.alldoc.core.DocumentFormats.excludedName(title) &&
                        !app.smallthingz.alldoc.core.DocumentFormats.excludedMime(mime)
                    db.rawQuery("SELECT $sql FROM (SELECT ? AS title, ? AS mime) candidate", arrayOf(title, mime)).use {
                        assertTrue(it.moveToFirst()); assertEquals("$title / $mime", expected, it.getInt(0) != 0)
                    }
                }
            }
        }
    }

    @Test fun cancelingAnExecutingFolderReadSignalsItsWorker() = runBlocking {
        val started = CompletableDeferred<CancellationSignal>()
        val finish = CountDownLatch(1)
        val query = async(Dispatchers.IO) {
            cancellableCatalogRead { signal ->
                started.complete(signal)
                finish.await()
                signal.throwIfCanceled()
            }
        }
        try {
            val signal = started.await()
            query.cancel()
            // The read is still executing while its owner is canceled.
            assertTrue(signal.isCanceled)
        } finally { finish.countDown() }
        try { query.await(); fail("The canceled folder query completed") }
        catch (_: CancellationException) { }
    }

    @Test(timeout = 10000) fun supersededPageCancelsSQLiteBeforeItReturnsCatalogRows() = database { catalog, _ ->
        val document = catalog.discover(file("Report.md"))!!
        runBlocking {
            val atQuery = CompletableDeferred<Unit>()
            val proceed = CountDownLatch(1)
            val worker = CompletableDeferred<Result<LibraryPage>>()
            val request = async(Dispatchers.IO) {
                cancellableCatalogRead { signal ->
                    worker.complete(runCatching {
                        catalog.pageSnapshot(0, 48, LibraryQuery(), signal) {
                            // Release into real SQLite after cancellation while this load owns the monitor.
                            if (Thread.holdsLock(catalog)) {
                                atQuery.complete(Unit)
                                proceed.await()
                            }
                        }
                    })
                }
            }
            try {
                atQuery.await()
                request.cancel()
            } finally { proceed.countDown() }
            val outcome = worker.await()
            assertTrue(outcome.exceptionOrNull() is OperationCanceledException)
            request.join()
            assertEquals(listOf(document), catalog.readPage(0, 48, LibraryQuery()) {}.rows)
        }
    }

    @Test fun observedHierarchyKeepsOpaqueParentsDuplicateNamesAndParentLocalAliases() = database { catalog, _ ->
        val root = "content://provider/tree/grant"; val top = "content://provider/document/root-id"
        val a = "content://provider/document/z"; val b = "content://provider/document/a"
        val shared = "content://provider/document/unrelated-id"
        catalog.addRoot(root)
        val generation = catalog.beginScan(root)
        assertTrue(catalog.beginFolderScan(root, generation, top, "Human root"))
        assertTrue(catalog.recordFolders(root, generation, listOf(
            LibraryFolderObservation(top, a, "Same name"), LibraryFolderObservation(top, b, "Same name"))))
        assertTrue(catalog.recordFolders(root, generation, listOf(
            LibraryFolderObservation(a, shared, "Nested"), LibraryFolderObservation(b, shared, "Other route"),
            LibraryFolderObservation(shared, a, "Cycle edge"))))
        val outside = requireNotNull(catalog.resolve(requireNotNull(catalog.discover(file("outside-secret.md").copy(parentUri = top), root, generation)), hash(1)))
        val inside = requireNotNull(catalog.resolve(requireNotNull(catalog.discover(file("inside-visible.md").copy(parentUri = a), root, generation)), hash(1)))
        catalog.resolve(requireNotNull(catalog.discover(file("nested.md").copy(parentUri = shared), root, generation)), hash(2))
        val second = requireNotNull(catalog.resolve(requireNotNull(catalog.discover(file("zz-visible.md").copy(parentUri = a, modifiedAt = 60), root, generation)), hash(3)))
        assertNull("Staging is not a completed folder listing", catalog.folderSnapshot(root))
        assertTrue(catalog.finishScan(root, generation))
        val snapshot = requireNotNull(catalog.folderSnapshot(root))
        assertEquals("Human root", snapshot.rootDisplayName)
        assertEquals(top, snapshot.rootFolderUri)
        assertEquals(LibraryHierarchyState.CURRENT, snapshot.state)
        assertEquals(snapshot, catalog.rootSummaries().single().hierarchy)
        val canceled = CancellationSignal().apply { cancel() }
        val rootPath = requireNotNull(catalog.folderPath(root, listOf(top)))
        assertThrows(OperationCanceledException::class.java) { catalog.folderSnapshot(root, canceled) }
        assertThrows(OperationCanceledException::class.java) { catalog.folderPath(root, listOf(top, a), canceled) }
        assertThrows(OperationCanceledException::class.java) { catalog.folderChildren(root, top, signal = canceled) }
        assertThrows(OperationCanceledException::class.java) {
            catalog.folderChildOffset(rootPath, LibraryFolderKey(root, top, b), canceled)
        }
        val children = catalog.folderChildren(root, top, signal = CancellationSignal())
        assertTrue(children.parentKnown); assertFalse(children.hasMore)
        assertEquals(listOf(b, a), children.rows.map { it.key.uri })
        assertEquals(listOf("Same name", "Same name"), children.rows.map { it.displayName })
        assertEquals(2, children.rows.map { it.key }.toSet().size)
        assertEquals(children.rows, (0..1).flatMap { catalog.folderChildren(root, top, it, 1).rows })
        assertTrue(catalog.folderChildren(root, top, 0, 1).hasMore)
        assertFalse(catalog.folderChildren(root, "content://provider/document/guessed").parentKnown)
        assertEquals(listOf(outside.uri), catalog.pageSnapshot(0, 20, LibraryQuery(rootUri = root, folderUri = top)).rows.map { it.uri })
        for (sort in LibrarySort.entries) {
            val query = LibraryQuery(rootUri = root, folderUri = a, sort = sort)
            val rows = catalog.pageSnapshot(0, 20, query).rows
            val expected = if (sort == LibrarySort.NAME_DESC || sort == LibrarySort.MODIFIED_DESC) listOf(second, inside) else listOf(inside, second)
            assertEquals(expected.map { it.uri }, rows.map { it.uri })
            assertEquals(expected.map { it.title }, rows.map { it.displayTitle })
            assertEquals(rows, (0..1).flatMap { catalog.pageSnapshot(it, 1, query).rows })
            val searched = query.copy(text = "visible")
            assertEquals(expected.map { it.title }, (0..1).flatMap { catalog.pageSnapshot(it, 1, searched).rows }.map { it.displayTitle })
            assertTrue(catalog.pageSnapshot(0, 20, query.copy(text = "outside-secret")).rows.isEmpty())
            assertEquals(listOf(inside.uri), catalog.pageSnapshot(0, 20, query.copy(text = "inside-visible")).rows.map { it.uri })
        }
        assertEquals(listOf(top, a, shared), requireNotNull(catalog.folderPath(root, listOf(top, a, shared))).segments.map { it.uri })
        assertEquals(listOf("Human root", "Same name", "Other route"), requireNotNull(catalog.folderPath(root, listOf(top, b, shared))).segments.map { it.displayName })
        assertNull(catalog.folderPath(root, listOf(top, shared)))
        assertNull("A real provider cycle must not invent an infinite breadcrumb", catalog.folderPath(root, listOf(top, a, shared, a)))

        val otherRoot = "content://provider/tree/other-grant"
        catalog.addRoot(otherRoot)
        val other = catalog.beginScan(otherRoot)
        assertTrue(catalog.beginFolderScan(otherRoot, other, top, "Other root"))
        assertTrue(catalog.recordFolders(otherRoot, other, listOf(LibraryFolderObservation(top, a, "Different admitted label"))))
        assertTrue(catalog.finishScan(otherRoot, other))
        assertTrue("An empty branch cannot borrow documents from another grant", catalog.folderChildren(otherRoot, top).rows.isEmpty())
        assertTrue(catalog.pageSnapshot(0, 20, LibraryQuery(rootUri = otherRoot, folderUri = a)).rows.isEmpty())
        assertEquals(children, catalog.folderChildren(root, top))
    }

    @Test fun incompleteOrSupersededFolderScansCannotReplaceTheLastCompleteHierarchy() = database { catalog, _ ->
        val root = "content://provider/tree/root"; val top = "content://provider/document/opaque"
        val oldChild = "content://provider/document/old"; val nextChild = "content://provider/document/new"
        val first = catalog.beginScan(root)
        catalog.beginFolderScan(root, first, top, "Root")
        catalog.recordFolders(root, first, listOf(LibraryFolderObservation(top, oldChild, "Old")))
        catalog.discover(file("old.md").copy(parentUri = oldChild), root, first)
        assertTrue(catalog.finishScan(root, first))
        val old = requireNotNull(catalog.folderSnapshot(root))
        val interrupted = catalog.beginScan(root)
        catalog.beginFolderScan(root, interrupted, top, "Renamed")
        catalog.recordFolders(root, interrupted, listOf(LibraryFolderObservation(top, nextChild, "New")))
        assertEquals(listOf(oldChild), catalog.folderChildren(root, top).rows.map { it.key.uri })
        assertEquals(LibraryHierarchyState.PREVIOUS_COMPLETE, catalog.folderSnapshot(root)?.state)
        val cancellation = CancellationSignal().apply { cancel() }
        try { catalog.finishScan(root, interrupted, cancellation); fail("Cancelled hierarchy was promoted") }
        catch (_: OperationCanceledException) { }
        assertEquals(old.generation, catalog.folderSnapshot(root)?.generation)
        val latest = catalog.beginScan(root)
        catalog.beginFolderScan(root, latest, top, "Newest")
        assertFalse(catalog.recordFolders(root, interrupted, listOf(LibraryFolderObservation(top, oldChild, "Stale"))))
        assertFalse(catalog.finishScan(root, interrupted))
        catalog.recordFolders(root, latest, listOf(LibraryFolderObservation(top, nextChild, "Newest child")))
        catalog.discover(file("new.md").copy(parentUri = nextChild), root, latest)
        assertTrue(catalog.finishScan(root, latest))
        assertEquals(listOf(nextChild), catalog.folderChildren(root, top).rows.map { it.key.uri })
        assertEquals("Newest", catalog.folderSnapshot(root)?.rootDisplayName)
        assertEquals(LibraryHierarchyState.CURRENT, catalog.folderSnapshot(root)?.state)
    }

    @Test fun namelessObservedFoldersRemainNavigableAndRepeatedEdgesDoNotChurnTheIndex() = database { catalog, _ ->
        val root = "content://provider/tree/nameless"; val top = "content://provider/document/top"
        val a = "content://provider/document/a"; val b = "content://provider/document/b"
        val shared = "content://provider/document/shared"
        val observations = listOf(LibraryFolderObservation(top, a, null), LibraryFolderObservation(top, b, "B"),
            LibraryFolderObservation(a, shared, "Shared"), LibraryFolderObservation(b, shared, null))
        val file = file("same.md").copy(parentUri = shared)
        fun scan(rootName: String, values: List<LibraryFolderObservation>, repeat: Boolean = false): Long {
            val generation = catalog.beginScan(root)
            assertTrue(catalog.beginFolderScan(root, generation, top, rootName))
            assertTrue(catalog.recordFolders(root, generation, values))
            if (repeat) {
                // Repeated edges count once; changing then restoring an edge label cancels its delta.
                val edge = values.single { it.parentUri == b && it.uri == shared }
                val renamed = edge.copy(displayName = "Transient")
                assertTrue(catalog.recordFolders(root, generation, listOf(renamed)))
                assertTrue(catalog.recordFolders(root, generation, values))
                assertTrue(catalog.recordFolders(root, generation, listOf(renamed, edge)))
            }
            catalog.discover(file, root, generation)
            catalog.discover(file, root, generation)
            assertTrue(catalog.finishScan(root, generation))
            return catalog.pageSnapshot(0, 20).generation
        }
        val firstRevision = scan("Root", observations)
        val firstPath = requireNotNull(catalog.folderPath(root, listOf(top, a, shared)))
        assertNull(firstPath.segments[1].displayName)
        assertEquals(listOf(top, a, shared), firstPath.segments.map { it.uri })
        assertNull(requireNotNull(catalog.folderPath(root, listOf(top, b, shared))).segments.last().displayName)
        assertNull(catalog.folderPath(root, listOf(top, "content://provider/document/missing")))
        assertEquals(firstRevision, scan("Root", observations, repeat = true))
        assertEquals("Multi-parent traversal order does not pick a different node label", firstRevision,
            scan("Root", observations.take(2).reversed() + observations.drop(2).reversed(), repeat = true))
        val renamed = observations.map { if (it.parentUri == b && it.uri == shared) it.copy(displayName = "Renamed edge") else it }
        val renamedRevision = scan("Root", renamed)
        assertTrue(renamedRevision > firstRevision)
        assertEquals("Renamed edge", requireNotNull(catalog.folderPath(root, listOf(top, b, shared))).segments.last().displayName)
        val removedRevision = scan("Root", observations.filterNot { it.parentUri == b && it.uri == shared })
        assertTrue(removedRevision > renamedRevision)
        assertNull(catalog.folderPath(root, listOf(top, b, shared)))
        assertNotNull(catalog.folderPath(root, listOf(top, a, shared)))
        val rootRenamedRevision = scan("New root", observations.filterNot { it.parentUri == b && it.uri == shared })
        assertTrue(rootRenamedRevision > removedRevision)
        assertEquals("New root", catalog.folderSnapshot(root)?.rootDisplayName)
    }

    @Test fun cancellationAfterLivePruneRetainsObservedFileEdgesWithoutReopeningMissingLocations() = database { catalog, name ->
        val root = "content://provider/tree/prune"; val top = "content://provider/document/top"
        val child = "content://provider/document/child"
        val first = catalog.beginScan(root)
        catalog.beginFolderScan(root, first, top, "Root")
        catalog.recordFolders(root, first, listOf(LibraryFolderObservation(top, child, "Child")))
        val old = requireNotNull(catalog.discover(file("old.md").copy(parentUri = child), root, first))
        val sharedFile = file("shared.md").copy(parentUri = child)
        val shared = requireNotNull(catalog.discover(sharedFile, root, first))
        val otherRoot = "content://provider/tree/other"
        val otherScan = catalog.beginScan(otherRoot)
        catalog.discover(sharedFile.copy(parentUri = null), otherRoot, otherScan)
        assertTrue(catalog.finishScan(root, first))
        val previous = requireNotNull(catalog.folderSnapshot(root))
        assertEquals(listOf(shared.uri, old.uri), catalog.pageSnapshot(0, 20, LibraryQuery(rootUri = root, folderUri = child)).rows.map { it.uri })
        val next = catalog.beginScan(root)
        catalog.beginFolderScan(root, next, top, "Next")
        val signal = CancellationSignal()
        var prunePublished = false
        try {
            catalog.finishScan(root, next, signal) { prunePublished = true; signal.cancel() }
            fail("Cancellation after committed live pruning must stop hierarchy promotion")
        } catch (_: OperationCanceledException) { }
        assertTrue(prunePublished)
        assertEquals(previous.generation, catalog.folderSnapshot(root)?.generation)
        assertEquals(LibraryHierarchyState.PREVIOUS_COMPLETE, catalog.folderSnapshot(root)?.state)
        assertTrue(catalog.folderChildren(root, top).rows.isEmpty())
        assertNull(catalog.folderPath(root, listOf(top, child)))
        assertNull(catalog.location(old.uri))
        assertNotNull("An independently admitted root keeps its location", catalog.location(shared.uri))
        assertTrue("Historical topology must not reopen absent selected-root memberships",
            catalog.pageSnapshot(0, 20, LibraryQuery(rootUri = root, folderUri = child)).rows.isEmpty())
        assertTrue(catalog.pageSnapshot(0, 20, LibraryQuery(rootUri = root, folderUri = child, text = "shared")).rows.isEmpty())
        context.openOrCreateDatabase(name, 0, null).use { db ->
            db.rawQuery("SELECT count(*) FROM folder_files WHERE root=? AND generation=? AND parent=? AND uri=?",
                arrayOf(root, first.toString(), child, old.uri)).use { cursor ->
                assertTrue(cursor.moveToFirst()); assertEquals(1, cursor.getInt(0))
            }
        }
        // The next complete scan may remove the old observed relationship, never the cancelled one.
        val latest = catalog.beginScan(root)
        catalog.beginFolderScan(root, latest, top, "Current empty root")
        assertTrue(catalog.finishScan(root, latest))
        assertTrue(catalog.folderChildren(root, top).rows.isEmpty())
        assertNull(catalog.folderPath(root, listOf(top, child)))
    }

    @Test fun deepChildAnchorsResolveInPageOrderWithoutTrustingOldWindowIndices() = database { catalog, _ ->
        val root = "content://provider/tree/deep"; val top = "content://provider/document/top"
        val generation = catalog.beginScan(root)
        catalog.beginFolderScan(root, generation, top, "Root")
        val children = List(260) { index -> LibraryFolderObservation(top, "content://provider/document/id-$index",
            if (index < 3) null else "Folder ${(index / 2).toString().padStart(3, '0')}") }
        children.chunked(128).forEach { assertTrue(catalog.recordFolders(root, generation, it)) }
        children.forEach { catalog.discover(file("shared.md").copy(parentUri = it.uri), root, generation) }
        assertTrue(catalog.finishScan(root, generation))
        val path = requireNotNull(catalog.folderPath(root, listOf(top)))
        val ordered = (0..2).flatMap { catalog.folderChildren(root, top, it * 100, 100).rows }
        assertEquals(260, ordered.size)
        for (index in listOf(0, 1, 48, 149, 239, 259)) {
            val target = ordered[index].key
            val offset = requireNotNull(catalog.folderChildOffset(path, target))
            assertEquals(index, offset)
            assertEquals(target, catalog.folderChildren(root, top, offset, 48).rows.first().key)
        }
        assertNull(catalog.folderChildOffset(path, LibraryFolderKey(root, top, "content://provider/document/missing")))
        assertNull(catalog.folderChildOffset(path, ordered[200].key.copy(parentUri = "content://provider/document/other")))
        val next = catalog.beginScan(root)
        catalog.beginFolderScan(root, next, top, "Root")
        children.drop(100).chunked(128).forEach { catalog.recordFolders(root, next, it) }
        children.drop(100).forEach { catalog.discover(file("shared.md").copy(parentUri = it.uri), root, next) }
        assertTrue(catalog.finishScan(root, next))
        assertNull("Old snapshot callbacks cannot seed a changed folder", catalog.folderChildOffset(path, ordered[200].key))
        val refreshed = requireNotNull(catalog.folderPath(root, listOf(top)))
        val key = ordered[200].key
        val newOffset = requireNotNull(catalog.folderChildOffset(refreshed, key))
        assertTrue(newOffset < 200)
        assertEquals(key, catalog.folderChildren(root, top, newOffset, 48).rows.first().key)
    }

    @Test fun versionEightRetainsRootContentsUntilANormalHierarchyScanCompletes() = database { catalog, name ->
        val root = "content://provider/tree/legacy"
        catalog.addRoot(root); catalog.setHiddenTypes(setOf(LibraryCategory.BOOKS))
        val generation = catalog.beginScan(root)
        val document = requireNotNull(catalog.discover(file("Existing.md"), root, generation))
        val before = catalog.pageSnapshot(0, 20, LibraryQuery(rootUri = root))
        catalog.close()
        context.openOrCreateDatabase(name, 0, null).use { db ->
            dropHierarchyForLegacyFixture(db)
            db.version = 8
        }
        LibraryCatalog(context, name).use { migrated ->
            assertEquals(before, migrated.pageSnapshot(0, 20, LibraryQuery(rootUri = root)))
            assertEquals(document, migrated.location(document.uri))
            assertEquals(setOf(LibraryCategory.BOOKS), migrated.hiddenTypes())
            assertNull(migrated.folderSnapshot(root))
            assertNull(migrated.rootSummaries().single().hierarchy)
            val unavailable = migrated.folderChildren(root, root)
            assertNull(unavailable.snapshot); assertFalse(unavailable.parentKnown)
            val scan = migrated.beginScan(root)
            migrated.beginFolderScan(root, scan, "content://provider/document/root", null)
            assertTrue(migrated.finishScan(root, scan))
            assertNotNull(migrated.folderSnapshot(root))
            assertNull("An unobserved root name is not derived from its URI", migrated.folderSnapshot(root)?.rootDisplayName)
        }
    }

    private fun dropHierarchyForLegacyFixture(db: android.database.sqlite.SQLiteDatabase) {
        for (table in listOf("folder_files", "folder_links", "folders", "folder_scans")) db.execSQL("DROP TABLE $table")
    }

    @Test fun rootQueriesReturnOnlyMemberAliasesAndSearchDoesNotLeakOtherRootNames() = database { catalog, _ ->
        val outside = "content://root/outside"; val selected = "content://root/selected"
        catalog.addRoot(outside); catalog.addRoot(selected)
        val a = catalog.beginScan(outside); val b = catalog.beginScan(selected)
        val first = requireNotNull(catalog.resolve(requireNotNull(catalog.discover(file("zz-outside-secret.md").copy(modifiedAt = 999), outside, a)), hash(1)))
        val inside = requireNotNull(catalog.resolve(requireNotNull(catalog.discover(file("inside-visible.md"), selected, b)), hash(1)))
        catalog.resolve(requireNotNull(catalog.discover(file("another-visible.md"), selected, b)), hash(1))
        val second = requireNotNull(catalog.resolve(requireNotNull(catalog.discover(file("second-visible.md").copy(modifiedAt = 60), selected, b)), hash(2)))
        assertEquals(first.id, inside.id)
        val summaries = catalog.rootSummaries().associateBy { it.uri }
        assertEquals(1L, summaries.getValue(outside).documents)
        assertEquals("Two aliases of one document count once", 2L, summaries.getValue(selected).documents)
        assertTrue(summaries.getValue(selected).configured)
        val allowed = setOf(file("inside-visible.md").uri, file("another-visible.md").uri, second.uri)
        for (sort in LibrarySort.entries) {
            val query = LibraryQuery(rootUri = selected, sort = sort)
            val all = catalog.pageSnapshot(0, 20, query).rows
            assertEquals(setOf(first.id, second.id), all.map { it.id }.toSet())
            assertTrue(all.all { it.uri in allowed }); assertTrue(all.none { it.uri == first.uri })
            assertTrue(all.none { it.displayTitle == "zz-outside-secret.md" || it.displayModifiedAt == 999L })
            val expectedNames = if (sort == LibrarySort.NAME_DESC) listOf("second-visible.md", "another-visible.md")
                else if (sort == LibrarySort.MODIFIED_DESC) listOf("second-visible.md", "another-visible.md")
                else listOf("another-visible.md", "second-visible.md")
            assertEquals(expectedNames, all.map { it.displayTitle })
            assertEquals(all, (0..1).flatMap { catalog.pageSnapshot(it, 1, query).rows })
            val search = query.copy(text = "visible")
            assertEquals(expectedNames, catalog.pageSnapshot(0, 20, search).rows.map { it.displayTitle })
            assertEquals(expectedNames, (0..1).flatMap { catalog.pageSnapshot(it, 1, search).rows }.map { it.displayTitle })
            val matches = catalog.pageSnapshot(0, 20, query.copy(text = "inside-visible")).rows
            assertEquals(listOf(inside.uri), matches.map { it.uri })
            assertEquals(listOf("another-visible.md"), matches.map { it.displayTitle })
            assertEquals(listOf(50L), matches.map { it.displayModifiedAt })
            assertTrue(catalog.pageSnapshot(0, 20, query.copy(text = "outside-secret")).rows.isEmpty())
        }
        assertTrue(catalog.pageSnapshot(0, 20, LibraryQuery(rootUri = "content://root/selected/guessed-child")).rows.isEmpty())
        assertTrue(catalog.pageSnapshot(0, 20, LibraryQuery(rootUri = selected, excluded = setOf(LibraryCategory.DOCUMENTS))).rows.isEmpty())
    }

    @Test fun membershipOnlyChangesInvalidateRootPagesButUnchangedMembershipDoesNot() = database { catalog, _ ->
        val a = "content://root/a"; val b = "content://root/b"
        catalog.addRoot(a); catalog.addRoot(b)
        val a1 = catalog.beginScan(a); val b1 = catalog.beginScan(b)
        val metadata = file("shared.md")
        val initial = requireNotNull(catalog.resolve(requireNotNull(catalog.discover(metadata, a, a1)), hash(1)))
        val empty = catalog.pageSnapshot(0, 20, LibraryQuery(rootUri = b))
        assertTrue(empty.rows.isEmpty())
        var changed = 0
        catalog.discoverBatch(listOf(metadata), b, b1, onChanged = { changed++ })
        val present = catalog.pageSnapshot(0, 20, LibraryQuery(rootUri = b))
        assertEquals(listOf(initial.id), present.rows.map { it.id }); assertNotEquals(empty.generation, present.generation)
        assertEquals(1, changed)
        catalog.discoverBatch(listOf(metadata), b, b1, onChanged = { changed++ })
        assertEquals(present, catalog.pageSnapshot(0, 20, LibraryQuery(rootUri = b))); assertEquals(1, changed)
        val b2 = catalog.beginScan(b)
        assertTrue(catalog.finishScan(b, b2, onChanged = { changed++ }))
        val removed = catalog.pageSnapshot(0, 20, LibraryQuery(rootUri = b))
        assertTrue(removed.rows.isEmpty()); assertNotEquals(present.generation, removed.generation)
        assertEquals(2, changed); assertEquals(hash(1), catalog.location(initial.uri)?.hash)
        assertEquals(1L, catalog.rootSummaries().single { it.uri == a }.documents)
        assertEquals(0L, catalog.rootSummaries().single { it.uri == b }.documents)
    }

    @Test fun sameReadMimeAndHashResolveAtomicallyWithoutChangingOtherAliases() = database { catalog, _ ->
        val first = requireNotNull(catalog.discover(file("First.pdf").copy(mimeType = "application/pdf")))
        val original = requireNotNull(catalog.resolve(first, hash(1)))
        val alias = requireNotNull(catalog.discover(file("Alias.pdf").copy(mimeType = "application/pdf")))
        val merged = requireNotNull(catalog.resolve(alias, hash(1)))
        val changed = requireNotNull(catalog.resolve(merged, hash(2), mime = "application/epub+zip"))
        assertNotEquals(original.id, changed.id)
        assertEquals("application/epub+zip", changed.mimeType); assertEquals(LibraryCategory.BOOKS, changed.category)
        assertEquals(original, catalog.location(original.uri))
        assertEquals(listOf(original.uri), catalog.locationsForHash(hash(1)))
        assertNull("A stale token cannot attach MIME or digest to the replacement", catalog.resolve(merged, hash(3), mime = "text/plain"))
        assertEquals(changed, catalog.location(changed.uri))
        val corrected = requireNotNull(catalog.resolve(original, hash(1), mime = "application/epub+zip"))
        assertEquals(original.id, corrected.id); assertEquals(original.hash, corrected.hash)
        assertTrue(corrected.revision > original.revision)
        assertEquals(LibraryCategory.BOOKS, corrected.category)
        assertNull(catalog.resolve(original, hash(4), mime = "application/pdf"))
        val other = requireNotNull(catalog.discover(file("Other.pdf").copy(mimeType = "application/pdf")))
        val joined = requireNotNull(catalog.resolve(other, hash(2), mime = "application/epub+zip"))
        assertEquals(changed.id, joined.id); assertEquals("application/epub+zip", joined.mimeType)
        assertTrue("MIME changes advance even an unhashed location's token", joined.revision > other.revision)
        assertEquals(setOf(changed.uri, joined.uri), catalog.locationsForHash(hash(2)).toSet())
    }

    @Test fun knownRediscoveryRequiresTheOriginalDigestRevisionAndScan() = database { catalog, _ ->
        val root = "content://catalog/tree"
        val metadata = file("Original.doc").copy(mimeType = "application/msword")
        val generation = catalog.beginScan(root)
        val original = requireNotNull(catalog.resolve(requireNotNull(catalog.discover(metadata, root, generation)), hash(1)))
        val renamed = metadata.copy(title = "Renamed", mimeType = "application/octet-stream")
        assertNull(catalog.rediscoverKnown(original, renamed, hash(2), root, generation))
        val refreshed = requireNotNull(catalog.rediscoverKnown(original, renamed, hash(1), root, generation))
        assertEquals(original.id, refreshed.id); assertEquals(original.hash, refreshed.hash)
        assertEquals("Renamed", refreshed.title); assertEquals("application/msword", refreshed.mimeType)
        assertTrue(refreshed.revision > original.revision)
        assertTrue(catalog.verified(refreshed, root, generation))
        assertEquals(hash(1), catalog.expectedScanHash(refreshed, root, generation))
        assertNull(catalog.rediscoverKnown(original, metadata, hash(1), root, generation))
        assertEquals(listOf(refreshed), catalog.scanPending(root, generation, verifiedOnly = true))
        val ordinary = requireNotNull(catalog.discover(renamed.copy(mimeType = "application/msword"), root, generation))
        assertTrue(catalog.verified(ordinary, root, generation))
        assertNull(catalog.expectedScanHash(ordinary, root, generation))
        catalog.beginScan(root)
        assertNull(catalog.rediscoverKnown(refreshed, metadata, hash(1), root, generation))
        assertEquals(refreshed, catalog.location(original.uri))
    }

    private fun legacyMembership(db: android.database.sqlite.SQLiteDatabase) {
        db.execSQL("ALTER TABLE membership RENAME TO membership_new")
        db.execSQL("CREATE TABLE membership(root TEXT NOT NULL REFERENCES roots(uri) ON DELETE CASCADE," +
            "uri TEXT NOT NULL REFERENCES locations(uri) ON DELETE CASCADE,generation INTEGER NOT NULL," +
            "checked INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(root,uri)) WITHOUT ROWID")
        db.execSQL("INSERT INTO membership SELECT root,uri,generation,checked FROM membership_new")
        db.execSQL("DROP TABLE membership_new")
        db.execSQL("CREATE INDEX library_membership_uri ON membership(uri)")
        db.execSQL("CREATE INDEX library_membership_generation ON membership(root,generation,uri)")
    }

    @Test fun versionSixAddsScanExpectationsWithoutChangingExistingState() = database { catalog, name ->
        val root = "content://catalog/tree"
        catalog.addRoot(root)
        catalog.setHiddenTypes(setOf(LibraryCategory.BOOKS))
        val generation = catalog.beginScan(root)
        val document = requireNotNull(catalog.resolve(requireNotNull(catalog.discover(file("Retained.md"), root, generation)), hash(3)))
        assertTrue(catalog.verified(document, root, generation))
        val page = catalog.pageSnapshot(0, 10)
        catalog.close()
        context.openOrCreateDatabase(name, 0, null).use { db ->
            legacyMembership(db)
            dropHierarchyForLegacyFixture(db)
            db.version = 6
        }
        LibraryCatalog(context, name).use { migrated ->
            assertEquals(page, migrated.pageSnapshot(0, 10)); assertEquals(listOf(root), migrated.roots())
            assertEquals(setOf(LibraryCategory.BOOKS), migrated.hiddenTypes())
            assertEquals(listOf(document), migrated.scanPending(root, generation, verifiedOnly = true))
            assertNull(migrated.expectedScanHash(document, root, generation))
            assertEquals(generation + 1, migrated.beginScan(root))
        }
    }

    @Test fun versionSevenAddsSortIndexesWithoutChangingCatalogState() = database { catalog, name ->
        val root = "content://catalog/sort-migration"
        catalog.addRoot(root)
        catalog.setHiddenTypes(setOf(LibraryCategory.BOOKS))
        val scan = catalog.beginScan(root)
        val metadata = file("Retained.md")
        val resolved = requireNotNull(catalog.resolve(requireNotNull(catalog.discover(metadata, root, scan)), hash(9)))
        val document = requireNotNull(catalog.rediscoverKnown(resolved, metadata, hash(9), root, scan))
        assertTrue(catalog.verified(document, root, scan))
        val before = catalog.pageSnapshot(0, 20)
        catalog.close()
        context.openOrCreateDatabase(name, 0, null).use { db ->
            db.execSQL("DROP INDEX library_name")
            db.execSQL("DROP INDEX library_modified")
            dropHierarchyForLegacyFixture(db)
            db.version = 7
        }
        LibraryCatalog(context, name).use { migrated ->
            assertEquals(before, migrated.pageSnapshot(0, 20))
            assertEquals(listOf(root), migrated.roots())
            assertEquals(setOf(LibraryCategory.BOOKS), migrated.hiddenTypes())
            assertEquals(listOf(document), migrated.scanPending(root, scan, verifiedOnly = true))
            assertEquals(hash(9), migrated.expectedScanHash(document, root, scan))
            for (sort in LibrarySort.entries) {
                assertEquals(listOf(document), migrated.pageSnapshot(0, 20, LibraryQuery("retained", sort = sort)).rows)
            }
            context.openOrCreateDatabase(name, 0, null).use { db ->
                assertEquals(10, db.version)
                db.rawQuery("SELECT name FROM sqlite_master WHERE type='index' AND name IN ('library_name','library_modified')", null).use { cursor ->
                    assertEquals(2, cursor.count)
                }
            }
        }
    }

    @Test fun aliasesMergeButChangedLocationsAndLateDigestsKeepTheirOwnIdentity() = database { catalog, name ->
        val empty = catalog.pageSnapshot(0, 200)
        assertTrue(empty.rows.isEmpty())
        val first = requireNotNull(catalog.discover(file("First.md")))
        val discoveredGeneration = catalog.pageSnapshot(0, 200).generation
        assertNotEquals(empty.generation, discoveredGeneration)
        val verified = requireNotNull(catalog.resolve(first, hash(1)))
        assertEquals(first.id, verified.id); assertEquals(first.revision, verified.revision)
        val verifiedGeneration = catalog.pageSnapshot(0, 200).generation
        assertNotEquals("Resolving metadata must invalidate unverified page content", discoveredGeneration, verifiedGeneration)
        assertEquals(verified, catalog.discover(file("First.md")))
        assertEquals("Unchanged metadata must preserve page generation", verifiedGeneration, catalog.pageSnapshot(0, 200).generation)
        val alias = requireNotNull(catalog.discover(file("Alias.md")))
        val beforeMerge = catalog.pageSnapshot(0, 200)
        assertEquals(2, beforeMerge.rows.size)
        val merged = requireNotNull(catalog.resolve(alias, hash(1).uppercase()))
        assertEquals(verified.id, merged.id); assertEquals(1, catalog.count())
        val afterMerge = catalog.pageSnapshot(0, 200)
        assertNotEquals("Merging an unknown alias shifts later offsets", beforeMerge.generation, afterMerge.generation)
        assertEquals(listOf(verified.id), afterMerge.rows.map { it.id })
        assertEquals(setOf(first.uri, alias.uri), catalog.locationsForHash(hash(1)).toSet())

        val replacement = requireNotNull(catalog.discover(file("Alias.md", 13)))
        assertNotEquals(merged.id, replacement.id); assertNull(replacement.hash)
        val replacementGeneration = catalog.pageSnapshot(0, 200).generation
        assertNotEquals(afterMerge.generation, replacementGeneration)
        assertNull("An old digest must not replace new metadata", catalog.resolve(merged, hash(9)))
        assertEquals("Rejected stale digests cannot churn paging", replacementGeneration, catalog.pageSnapshot(0, 200).generation)
        val changed = requireNotNull(catalog.resolve(replacement, hash(2)))
        assertEquals(listOf(first.uri), catalog.locationsForHash(hash(1)))
        assertEquals(listOf(alias.uri), catalog.locationsForHash(hash(2)))
        assertTrue(catalog.invalidate(changed))
        val pending = requireNotNull(catalog.location(alias.uri))
        assertEquals(changed.id, pending.id); assertNull(pending.hash)
        assertEquals(-1L, pending.sizeBytes); assertTrue(pending.revision > changed.revision)
        val pendingGeneration = catalog.pageSnapshot(0, 200).generation
        assertFalse(catalog.invalidate(changed)); assertNull(catalog.resolve(changed, hash(2)))
        assertEquals(pendingGeneration, catalog.pageSnapshot(0, 200).generation)
        assertEquals(hash(1), catalog.location(first.uri)!!.hash)
        assertEquals(listOf(pending.id), catalog.pending().map { it.id })
        LibraryCatalog(context, name).use { reopened ->
            assertEquals(2, reopened.count()); assertEquals(pending, reopened.location(alias.uri))
            assertEquals("The snapshot epoch is shared by catalog connections", pendingGeneration, reopened.pageSnapshot(0, 200).generation)
        }
        val replacedPending = requireNotNull(catalog.discover(file("Alias.md", 14)))
        assertFalse("A missing-source callback cannot delete a newer revision", catalog.removeLocation(pending))
        assertEquals(replacedPending, catalog.location(alias.uri))
        val beforeRemoval = catalog.pageSnapshot(0, 200).generation
        assertTrue(catalog.removeLocation(replacedPending))
        assertNotEquals("Removing a row must invalidate existing offset pages", beforeRemoval, catalog.pageSnapshot(0, 200).generation)
        assertEquals(1, catalog.count()); assertEquals(verified, catalog.location(first.uri))
        val unresolved = requireNotNull(catalog.discover(file("Race.md")))
        val winner = requireNotNull(catalog.resolve(unresolved.copy(hash = hash(3)), hash(3)))
        assertNull("A late differing digest must not replace the first resolved bytes", catalog.resolve(unresolved, hash(4)))
        assertNull(catalog.resolve(unresolved.copy(hash = hash(4)), hash(4)))
        assertEquals(winner, catalog.resolve(unresolved, hash(3)))
        assertEquals(hash(3), catalog.location(unresolved.uri)!!.hash)
        val newest = requireNotNull(catalog.resolve(winner, hash(4)))
        assertFalse("Evicting an old hash must not remove newer bytes at the same URI", catalog.removeLocation(newest.uri, hash(3)))
        assertEquals(newest, catalog.location(newest.uri))
        val unverifiedReplacement = requireNotNull(catalog.discover(file("Race.md", 13)))
        assertNull(unverifiedReplacement.hash)
        assertTrue(unverifiedReplacement.revision > newest.revision)
        assertFalse("An old eviction receipt cannot remove newer unresolved bytes", catalog.removeLocation(newest.uri, hash(4)))
        assertEquals(unverifiedReplacement, catalog.location(newest.uri))
        val verifiedReplacement = requireNotNull(catalog.resolve(unverifiedReplacement, hash(5)))
        assertTrue(catalog.removeLocation(verifiedReplacement.uri, hash(5)))
        val beforeRename = catalog.pageSnapshot(0, 200)
        val renamed = requireNotNull(catalog.discover(file("First.md").copy(title = "Last.md")))
        val afterRename = catalog.pageSnapshot(0, 200)
        assertEquals(first.id, renamed.id)
        assertNotEquals("Renaming a title changes the ordered page snapshot", beforeRename.generation, afterRename.generation)
        assertEquals(listOf("Last.md"), afterRename.rows.map { it.title })
    }

    @Test fun scanGenerationsPruneOnlyCompletedMembershipAndPreserveOtherRootsAndPins() = database { catalog, _ ->
        val a = "content://root/a"; val b = "content://root/b"
        catalog.addRoot(a); catalog.addRoot(b)
        val a1 = catalog.beginScan(a)
        var changes = 0
        val initial = catalog.discoverBatch(listOf(file("kept"), file("shared"), file("pinned")), a, a1,
            onChanged = { changes++ })
        assertEquals("One committed metadata batch has one notification", 1, changes)
        val initialGeneration = catalog.pageSnapshot(0, 200).generation
        catalog.discoverBatch(listOf(file("kept"), file("shared"), file("pinned")), a, a1,
            onChanged = { changes++ })
        assertEquals("Unchanged metadata does not notify", 1, changes)
        assertEquals(initialGeneration, catalog.pageSnapshot(0, 200).generation)
        val previouslyVerified = requireNotNull(catalog.resolve(initial.first(), hash(1), a, a1))
        val b1 = catalog.beginScan(b)
        catalog.discover(file("shared"), b, b1)
        catalog.discover(file("pinned"))
        val beforeNoOpFinish = catalog.pageSnapshot(0, 200).generation
        assertTrue(catalog.finishScan(a, a1, onChanged = { changes++ }))
        assertTrue(catalog.finishScan(b, b1, onChanged = { changes++ }))
        assertEquals("A completed scan without pruning does not notify", 1, changes)
        assertEquals("Membership-only completion must not churn pages", beforeNoOpFinish, catalog.pageSnapshot(0, 200).generation)
        val superseded = catalog.beginScan(a)
        val current = catalog.beginScan(a)
        val currentGeneration = catalog.pageSnapshot(0, 200).generation
        assertTrue(catalog.discoverBatch(listOf(file("stale")), a, superseded).isEmpty())
        assertNull(catalog.resolve(initial.first(), hash(1), a, superseded))
        assertFalse(catalog.finishScan(a, superseded))
        catalog.discoverBatch(listOf(file("kept")), a, current, onChanged = { changes++ })
        assertEquals("A new scan generation alone does not change document metadata", 1, changes)
        assertEquals("Superseded and unchanged batches must retain the current snapshot", currentGeneration, catalog.pageSnapshot(0, 200).generation)
        val refresh = catalog.scanPending(a, current).single()
        assertEquals(hash(1), refresh.hash)
        val refreshed = requireNotNull(catalog.resolve(refresh, hash(2), a, current))
        assertEquals(hash(2), refreshed.hash); assertTrue(refreshed.revision > previouslyVerified.revision)
        val beforePrune = catalog.pageSnapshot(0, 200).generation
        assertTrue(catalog.finishScan(a, current, onChanged = { changes++ }))
        assertEquals("Removing a missing location notifies once after commit", 2, changes)
        assertNotEquals("Completed pruning shifts offset boundaries", beforePrune, catalog.pageSnapshot(0, 200).generation)
        assertEquals(2, catalog.count())
        assertNull("A completed scan removes a missing alias even when it was opened before", catalog.location(file("pinned").uri))
        catalog.discover(file("kept")) // Still present, and now independently opened.
        val b2 = catalog.beginScan(b)
        try { catalog.finishScan(b, b2, CancellationSignal().apply { cancel() }); fail("Cancelled pruning succeeded") }
        catch (_: OperationCanceledException) { }
        assertNotNull(catalog.location(file("shared").uri))
        assertTrue(catalog.finishScan(b, b2))
        assertNull(catalog.location(file("shared").uri)); assertNotNull(catalog.location(file("kept").uri))
        assertTrue(catalog.removeRoot(a)); assertNotNull("Removing a folder preserves an independently opened present file", catalog.location(file("kept").uri))
        assertEquals(1, catalog.count()); assertEquals(listOf(b), catalog.roots())
    }

    @Test fun locationLimitAndStablePagesStayCorrectAfterAliasMergesAndRemoval() = database(3) { catalog, _ ->
        val beta = requireNotNull(catalog.discover(file("Beta")))
        catalog.resolve(beta, hash(1))
        val alias = requireNotNull(catalog.discover(file("Alias")))
        catalog.resolve(alias, hash(1))
        val alpha = requireNotNull(catalog.discover(file("alpha")))
        assertEquals(2, catalog.count())
        val fullSnapshot = catalog.pageSnapshot(0, 200)
        try { catalog.discover(file("Overflow")); fail("Location cap ignored after alias merge") }
        catch (_: IllegalStateException) { }
        assertNull(catalog.location(file("Overflow").uri)); assertEquals(2, catalog.count())
        var changes = 0
        try {
            catalog.discoverBatch(listOf(file("alpha", 13), file("Overflow")), onChanged = { changes++ })
            fail("A partially admitted batch exceeded the location cap")
        } catch (_: IllegalStateException) { }
        assertEquals("Rolled-back metadata must not trigger paging refresh", 0, changes)
        assertEquals(alpha, catalog.location(alpha.uri)); assertNull(catalog.location(file("Overflow").uri))
        assertEquals("A rollback must restore both epoch and row content", fullSnapshot, catalog.pageSnapshot(0, 200))
        val pages = catalog.page(0, 1) + catalog.page(1, 1)
        assertEquals(listOf(alpha.id, beta.id), pages.map { it.id })
        assertTrue(catalog.page(2, 1).isEmpty())
        val emptyTail = catalog.pageSnapshot(2, 1)
        assertTrue(emptyTail.rows.isEmpty()); assertEquals(fullSnapshot.generation, emptyTail.generation)
        assertTrue(catalog.removeLocation(alias.uri))
        assertNotNull(catalog.discover(file("Overflow"))); assertEquals(3, catalog.count())
        for ((offset, limit) in listOf(-1 to 1, 0 to 0, 0 to 201)) {
            try { catalog.page(offset, limit); fail("Invalid page bounds accepted") }
            catch (_: IllegalArgumentException) { }
        }
    }
    @Test fun groupedFuzzyPagesStayBoundedAndFiltersPersist() = database(1024) { catalog, name ->
        val files = (0 until 768).map { number ->
            val title = if (number % 17 == 0) "Résumé annual ${number.toString().padStart(4, '0')}.md"
                else "Document ${number.toString().padStart(4, '0')}.md"
            file(title).copy(uri = "content://catalog/$number")
        } + listOf(file("Deck.pptx").copy(mimeType = null), file("Book.epub").copy(mimeType = "application/epub+zip"),
            file("Budget.xlsx").copy(mimeType = null), file("PDF.pdf").copy(mimeType = "application/pdf"))
        files.chunked(128).forEach { catalog.discoverBatch(it) }
        val grouped = catalog.pageSnapshot(768, 20, LibraryQuery(sort = LibrarySort.TYPE)).rows
        assertEquals(listOf(LibraryCategory.DOCUMENTS, LibraryCategory.PRESENTATIONS, LibraryCategory.SPREADSHEETS, LibraryCategory.BOOKS),
            grouped.map { it.category })
        val query = LibraryQuery("resume anl", LibraryCategory.DOCUMENTS)
        val all = catalog.pageSnapshot(0, 200, query).rows
        assertEquals(46, all.size)
        assertEquals(all, (0 until all.size step 7).flatMap { catalog.pageSnapshot(it, 7, query).rows })
        assertEquals(all.drop(3).take(5), catalog.pageSnapshot(3, 5, query).rows)
        assertTrue(catalog.pageSnapshot(0, 20, query.copy(excluded = setOf(LibraryCategory.DOCUMENTS))).rows.isEmpty())
        val first = catalog.pageSnapshot(0, 1).generation
        catalog.setHiddenTypes(setOf(LibraryCategory.BOOKS, LibraryCategory.PRESENTATIONS))
        assertEquals(first, catalog.pageSnapshot(0, 1).generation)
        LibraryCatalog(context, name).use { reopened ->
            assertEquals(setOf(LibraryCategory.BOOKS, LibraryCategory.PRESENTATIONS), reopened.hiddenTypes())
        }
        // Publish the preference after the explicit fuzzy query has captured its row generation.
        var preferenceChecks = 0
        val unchanged = catalog.pageSnapshot(0, 20, query) {
            if (++preferenceChecks == 3) catalog.setHiddenTypes(emptySet())
        }
        assertTrue(preferenceChecks >= 3)
        assertEquals(first, unchanged.generation)
        assertEquals(all.take(20), unchanged.rows)
        var checks = 0
        try {
            catalog.pageSnapshot(0, 20, LibraryQuery("not-present")) {
                if (++checks == 5) throw OperationCanceledException()
            }
            fail("A superseded query continued through the whole index")
        } catch (_: OperationCanceledException) { }
        assertEquals(5, checks)
        checks = 0
        try {
            catalog.pageSnapshot(0, 20, LibraryQuery("another-query")) {
                if (++checks == 3) catalog.discover(file("New.md"))
            }
            fail("Mixed catalog generations were returned")
        } catch (_: ConcurrentModificationException) { }

        val excluded = setOf(LibraryCategory.DOCUMENTS, LibraryCategory.PRESENTATIONS,
            LibraryCategory.SPREADSHEETS, LibraryCategory.BOOKS)
        for (text in listOf("", "resume anl")) for (sort in LibrarySort.entries) {
            val expectedGeneration = catalog.pageSnapshot(0, 1).generation
            val empty = catalog.pageSnapshot(0, 20, LibraryQuery(text, excluded = excluded, sort = sort))
            assertTrue(empty.rows.isEmpty())
            assertEquals(expectedGeneration, empty.generation)
        }
        assertEquals(all, catalog.pageSnapshot(0, 200, query).rows)
        assertTrue(catalog.hiddenTypes().isEmpty())
        val allOff = LibraryQuery("resume anl", excluded = excluded)
        val emptyBefore = catalog.pageSnapshot(0, 20, allOff)
        catalog.discover(file("All-off epoch.md"))
        val currentGeneration = catalog.pageSnapshot(0, 1).generation
        assertNotEquals(emptyBefore.generation, currentGeneration)
        val emptyAfter = catalog.pageSnapshot(0, 20, allOff)
        assertTrue(emptyAfter.rows.isEmpty())
        assertEquals(currentGeneration, emptyAfter.generation)
        for (text in listOf("", "resume anl")) {
            val cancelled = CancellationSignal().apply { cancel() }
            try {
                catalog.pageSnapshot(0, 20, allOff.copy(text = text), cancelled::throwIfCanceled)
                fail("A cancelled all-off query returned a page")
            } catch (_: OperationCanceledException) { }
            val duringAdmission = CancellationSignal()
            try {
                catalog.pageSnapshot(0, 20, allOff.copy(text = text)) {
                    duringAdmission.throwIfCanceled()
                    duringAdmission.cancel()
                }
                fail("Cancellation during all-off admission returned a page")
            } catch (_: OperationCanceledException) { }
        }
        checks = 0
        val updatedAtAdmission = catalog.pageSnapshot(0, 20, allOff) {
            if (++checks == 2) catalog.discover(file("All-off changed during admission.md"))
        }
        assertTrue(updatedAtAdmission.rows.isEmpty())
        assertNotEquals(currentGeneration, updatedAtAdmission.generation)
        assertEquals(catalog.pageSnapshot(0, 1).generation, updatedAtAdmission.generation)
        catalog.close()
        for (text in listOf("", "resume anl")) {
            try {
                catalog.pageSnapshot(0, 20, allOff.copy(text = text))
                fail("An all-off query hid the closed catalog")
            } catch (closed: IllegalStateException) {
                assertEquals("Library catalog is closed.", closed.message)
            }
        }
    }

    @Test fun explicitSortsCrossCatalogAndFuzzyPageBoundariesWithStableTies() = database(256) { catalog, _ ->
        val rows = (0 until 136).map { index ->
            val extension = if (index < 2) "pdf" else listOf("pdf", "pptx", "xlsx", "epub")[index % 4]
            val title = when (index) {
                0 -> "Record 000.pdf"
                1 -> "record 000.pdf"
                else -> "Record ${(136 - index).toString().padStart(3, '0')}.$extension"
            }
            requireNotNull(catalog.discover(file(title).copy(uri = "content://catalog/sort/$index",
                mimeType = null, modifiedAt = if (index % 11 == 0) 0 else (index % 7 + 1).toLong())))
        }
        val names = compareBy<LibraryDocument> { it.title.lowercase(java.util.Locale.ROOT) }.thenBy { it.id }
        assertEquals(rows.sortedWith(compareByDescending<LibraryDocument> { it.modifiedAt }.thenByDescending { it.id }),
            catalog.pageSnapshot(0, 200).rows)
        for (sort in LibrarySort.entries) {
            val expected = when (sort) {
                LibrarySort.TYPE -> rows.sortedWith(compareBy<LibraryDocument> { it.category.code }.then(names))
                LibrarySort.NAME_ASC -> rows.sortedWith(names)
                LibrarySort.NAME_DESC -> rows.sortedWith(names.reversed())
                LibrarySort.MODIFIED_DESC -> rows.sortedWith(compareByDescending<LibraryDocument> { it.modifiedAt }.thenByDescending { it.id })
            }
            for (text in listOf("", "record")) {
                val query = LibraryQuery(text, sort = sort)
                assertEquals(expected, catalog.pageSnapshot(0, 200, query).rows)
                assertEquals(expected, (expected.indices step 17).flatMap { catalog.pageSnapshot(it, 17, query).rows })
                for ((offset, limit) in listOf(127 to 3, 1 to 2, 129 to 7, 0 to 1, 136 to 1)) {
                    assertEquals(expected.drop(offset).take(limit), catalog.pageSnapshot(offset, limit, query).rows)
                }
                val excluded = query.copy(excluded = setOf(LibraryCategory.BOOKS))
                assertEquals(expected.filter { it.category != LibraryCategory.BOOKS }, catalog.pageSnapshot(0, 200, excluded).rows)
                assertEquals(expected.filter { it.category == LibraryCategory.DOCUMENTS },
                    catalog.pageSnapshot(0, 200, query.copy(category = LibraryCategory.DOCUMENTS)).rows)
            }
        }
        // Changing sort must replace fuzzy checkpoints even when the query text is unchanged.
        val ascending = LibraryQuery("record", sort = LibrarySort.NAME_ASC)
        val expected = rows.sortedWith(names)
        assertEquals(expected.take(19), catalog.pageSnapshot(0, 19, ascending).rows)
        assertEquals(expected.asReversed().drop(17).take(19),
            catalog.pageSnapshot(17, 19, ascending.copy(sort = LibrarySort.NAME_DESC)).rows)
        assertEquals(expected.drop(17).take(19), catalog.pageSnapshot(17, 19, ascending).rows)
    }

    @Test fun fuzzyAliasHitsReturnTheirRealLocationAndPreferMatchingCanonicalNames() = database { catalog, _ ->
        fun pdf(title: String, uri: String) = file(title).copy(uri = "content://catalog/$uri", mimeType = "application/pdf")
        fun resolve(metadata: LibraryFile, digest: Int) =
            requireNotNull(catalog.resolve(requireNotNull(catalog.discover(metadata)), hash(digest)))
        val original = resolve(pdf("Original.pdf", "original"), 1)
        val stamp = LibraryStamp(1, 2, 73, 4, 5, 6, 7)
        val alias = resolve(pdf("Atlas Zulu.pdf", "alias/000").copy(sizeBytes = 73, modifiedAt = 71, stamp = stamp), 1)
        resolve(pdf("Atlas Alpha.pdf", "alias/999"), 1)
        val preferred = resolve(pdf("Atlas source.pdf", "preferred/z"), 2)
        resolve(pdf("Atlas earlier URI.pdf", "preferred/a"), 2)
        val book = resolve(file("Novel.epub").copy(mimeType = "application/epub+zip"), 3)
        val bookAlias = resolve(file("Atlas book.epub").copy(mimeType = "application/epub+zip"), 3)
        val query = LibraryQuery("atlas", sort = LibrarySort.TYPE)
        val hits = catalog.pageSnapshot(0, 20, query).rows
        val presentedAlias = alias.copy(representative = LibraryRepresentative(original.title, original.modifiedAt))
        val presentedBook = bookAlias.copy(representative = LibraryRepresentative(book.title, book.modifiedAt))
        // Alias choice uses the real URI. Primary labels/dates and order use the canonical document.
        assertEquals(listOf(preferred, presentedAlias, presentedBook), hits)
        assertEquals(listOf(preferred.title, original.title, book.title), hits.map { it.displayTitle })
        assertEquals(original.modifiedAt, hits[1].displayModifiedAt)
        assertEquals(alias.modifiedAt, hits[1].modifiedAt)
        val nameOrder = listOf(preferred, presentedBook, presentedAlias)
        for ((sort, expected) in listOf(LibrarySort.NAME_ASC to nameOrder,
            LibrarySort.NAME_DESC to nameOrder.asReversed(),
            LibrarySort.MODIFIED_DESC to listOf(presentedBook, preferred, presentedAlias))) {
            assertEquals(expected, catalog.pageSnapshot(0, 20, query.copy(sort = sort)).rows)
            assertEquals(expected, expected.indices.flatMap { catalog.pageSnapshot(it, 1, query.copy(sort = sort)).rows })
        }
        assertEquals(hits.size, hits.map { it.id }.distinct().size)
        assertEquals(original.id, alias.id); assertEquals(original.hash, alias.hash)
        assertEquals(catalog.location(alias.uri), hits[1].copy(representative = null))
        assertEquals(stamp, hits[1].stamp); assertNotEquals(original.revision, hits[1].revision)
        assertEquals(listOf(preferred, presentedAlias), catalog.pageSnapshot(0, 20, query.copy(category = LibraryCategory.DOCUMENTS)).rows)
        assertEquals(listOf(presentedBook), catalog.pageSnapshot(0, 20, query.copy(excluded = setOf(LibraryCategory.DOCUMENTS))).rows)
        assertTrue(catalog.pageSnapshot(0, 20, query.copy(category = LibraryCategory.DOCUMENTS,
            excluded = setOf(LibraryCategory.DOCUMENTS))).rows.isEmpty())
        assertEquals(listOf(preferred, original, book), catalog.pageSnapshot(0, 20).rows)
    }

    @Test fun aliasSearchCrossesBothBatchBoundariesWithoutChangingCanonicalPageOrder() = database(512) { catalog, _ ->
        fun resolve(title: String, uri: String, digest: Int): LibraryDocument {
            val metadata = file(title).copy(uri = "content://catalog/$uri", mimeType = "application/pdf")
            return requireNotNull(catalog.resolve(requireNotNull(catalog.discover(metadata)), hash(digest)))
        }
        val originals = (0 until 130).map { index ->
            val number = index.toString().padStart(3, '0')
            resolve("Record $number.pdf", "original/$number", index + 1)
        }
        // The only matching alias of the first document is beyond its first 128 URI-ordered aliases.
        repeat(128) { index ->
            resolve("Archive $index.pdf", "alias/000/${index.toString().padStart(3, '0')}", 1)
        }
        val expected = originals.indices.map { index ->
            val number = index.toString().padStart(3, '0')
            val reversed = (130 - index).toString().padStart(3, '0')
            resolve("Needle $reversed.pdf", "alias/$number/999", index + 1).copy(
                representative = LibraryRepresentative(originals[index].title, originals[index].modifiedAt))
        }
        resolve("Needle duplicate.pdf", "alias/064/zzz", 65)
        val query = LibraryQuery("needle", LibraryCategory.DOCUMENTS, sort = LibrarySort.NAME_ASC)
        val all = catalog.pageSnapshot(0, 200, query).rows
        assertEquals(expected, all)
        assertEquals(originals.map { it.id }, all.map { it.id })
        assertEquals(130, all.map { it.hash }.distinct().size)
        assertNotEquals(all.map { it.title }.sorted(), all.map { it.title })
        assertEquals(all.map { it.displayTitle }.sorted(), all.map { it.displayTitle })
        assertEquals(expected, (0 until 130 step 17).flatMap { catalog.pageSnapshot(it, 17, query).rows })
        // Out-of-order requests exercise checkpoints on both sides of the canonical 128-row boundary.
        for ((offset, limit) in listOf(127 to 2, 128 to 2, 1 to 2, 129 to 1, 0 to 1, 130 to 1)) {
            assertEquals(expected.drop(offset).take(limit), catalog.pageSnapshot(offset, limit, query).rows)
        }
        assertEquals(originals, catalog.pageSnapshot(0, 200, LibraryQuery(sort = LibrarySort.NAME_ASC)).rows)
    }

    @Test fun aliasSearchCancellationAndLocationChangesCannotRetainStalePages() = database(256) { catalog, name ->
        fun metadata(title: String, suffix: String) = file(title).copy(
            uri = "content://catalog/$suffix", mimeType = "application/pdf")
        fun resolve(file: LibraryFile) = requireNotNull(catalog.resolve(requireNotNull(catalog.discover(file)), hash(1)))
        val original = resolve(metadata("Source.pdf", "original"))
        repeat(128) { index ->
            resolve(metadata("Copy $index.pdf", "alias/${index.toString().padStart(3, '0')}"))
        }
        val query = LibraryQuery("beacon")
        var prefixChecks = 0
        assertTrue(catalog.pageSnapshot(0, 20, query) { prefixChecks++ }.rows.isEmpty())
        resolve(metadata("Copy last.pdf", "alias/998"))
        val oldMetadata = metadata("Beacon old.pdf", "alias/999")
        val old = resolve(oldMetadata)
        var checks = 0
        try {
            // NativeFuzzy polls each filename, not elapsed time. The identical canonical/128-alias
            // prefix finishes before this budget; the added two-row tail supplies the next callback.
            catalog.pageSnapshot(0, 20, query) {
                if (++checks > prefixChecks) throw OperationCanceledException()
            }
            fail("Cancellation did not interrupt the additional alias tail")
        } catch (_: OperationCanceledException) { }
        val recovered = catalog.pageSnapshot(0, 20, query)
        assertEquals(listOf(old.copy(representative = LibraryRepresentative(original.title, original.modifiedAt))), recovered.rows)
        LibraryCatalog(context, name, 256).use { reopened ->
            assertEquals(reopened.pageSnapshot(0, 20, query), recovered)
        }
        assertTrue(catalog.pageSnapshot(1, 1, query).rows.isEmpty())
        val renamed = resolve(oldMetadata.copy(title = "Beacon renamed.pdf", modifiedAt = 72))
        val afterRename = catalog.pageSnapshot(0, 20, query)
        assertNotEquals(recovered.generation, afterRename.generation)
        assertEquals(listOf(renamed.copy(representative = LibraryRepresentative(original.title, original.modifiedAt))), afterRename.rows)
        assertEquals(old.uri, renamed.uri); assertNotEquals(old.revision, renamed.revision)
        assertTrue(catalog.removeLocation(renamed))
        val removed = catalog.pageSnapshot(0, 20, query)
        assertNotEquals(afterRename.generation, removed.generation); assertTrue(removed.rows.isEmpty())
        val added = resolve(metadata("Beacon later.pdf", "alias/zzz"))
        val afterAdd = catalog.pageSnapshot(0, 20, query)
        assertNotEquals(removed.generation, afterAdd.generation)
        assertEquals(listOf(added.copy(representative = LibraryRepresentative(original.title, original.modifiedAt))), afterAdd.rows)
        assertEquals(original.id, added.id); assertEquals(original.hash, added.hash)
        LibraryCatalog(context, name, 256).use { reading ->
            checks = 0
            var changed = false
            try {
                reading.pageSnapshot(0, 20, query) {
                    if (!changed && ++checks > prefixChecks) {
                        changed = true
                        assertTrue(catalog.removeLocation(added))
                    }
                }
                fail("An alias removed during matching escaped the generation check")
            } catch (_: ConcurrentModificationException) { }
            assertTrue("The mutation must occur during the additional alias tail", changed)
            assertTrue(reading.pageSnapshot(0, 20, query).rows.isEmpty())
        }
        assertEquals(listOf(original), catalog.pageSnapshot(0, 20).rows)
    }

    @Test fun validatedMembershipCannotBeReusedAcrossDiscoveryRevisions() = database { catalog, _ ->
        val root = "content://root/validation"
        val generation = catalog.beginScan(root)
        val first = requireNotNull(catalog.discover(file("Candidate.pdf"), root, generation))
        assertTrue(catalog.scanPending(root, generation, verifiedOnly = true).isEmpty())
        assertTrue(catalog.verified(first, root, generation))
        assertEquals(listOf(first), catalog.scanPending(root, generation, verifiedOnly = true))
        val replaced = requireNotNull(catalog.discover(file("Candidate.pdf", 13), root, generation))
        assertFalse(catalog.verified(first, root, generation))
        assertTrue(catalog.scanPending(root, generation, verifiedOnly = true).isEmpty())
        assertTrue(catalog.verified(replaced, root, generation))
        assertTrue(catalog.invalidate(replaced))
        assertTrue("Cover invalidation must revoke the old probe token", catalog.scanPending(root, generation, verifiedOnly = true).isEmpty())
        val refreshed = requireNotNull(catalog.discover(file("Candidate.pdf", 13), root, generation))
        assertTrue(catalog.verified(refreshed, root, generation))
        catalog.discover(file("Candidate.pdf", 14))
        assertTrue("Independent discovery must revoke the old probe token", catalog.scanPending(root, generation, verifiedOnly = true).isEmpty())
        val current = requireNotNull(catalog.location(refreshed.uri))
        assertEquals(1, catalog.verifyBatch(listOf(current to "application/pdf"), root, generation))
        val corrected = catalog.scanPending(root, generation, verifiedOnly = true).single()
        assertTrue(corrected.revision > current.revision)
        assertEquals("application/pdf", corrected.mimeType)
        val next = catalog.beginScan(root)
        catalog.discover(file("Candidate.pdf", 14), root, next)
        assertTrue(catalog.scanPending(root, next, verifiedOnly = true).isEmpty())
        assertFalse(catalog.verified(replaced, root, generation))
    }

    @Test fun unchangedScansDoNotInvalidatePagesAndScanIdsStayUnique() = database { catalog, _ ->
        val a = "content://root/generation-a"; val b = "content://root/generation-b"
        catalog.addRoot(a); catalog.addRoot(b)
        var generation = catalog.beginScan(a)
        val metadata = file("Shared.md")
        val document = requireNotNull(catalog.discover(metadata, a, generation))
        catalog.resolve(document, hash(1), a, generation)
        val before = catalog.pageSnapshot(0, 20)
        repeat(3) {
            val previous = generation
            generation = catalog.beginScan(a)
            assertEquals(previous + 1, generation)
            assertEquals("Beginning a scan must not invalidate unchanged pages", before, catalog.pageSnapshot(0, 20))
            assertNull(catalog.resolve(document, hash(1), a, previous))
            catalog.discover(metadata, a, generation)
            assertTrue(catalog.finishScan(a, generation))
            assertEquals(before, catalog.pageSnapshot(0, 20))
        }
        val other = catalog.beginScan(b)
        assertTrue(other > generation)
        catalog.discover(metadata, b, other)
        assertTrue(catalog.finishScan(b, other))
        assertTrue(catalog.removeRoot(a))
        assertFalse(catalog.finishScan(a, generation))
        val remaining = catalog.pageSnapshot(0, 20)
        assertEquals("Other root membership retains the same logical document", before.rows.map { it.id to it.hash }, remaining.rows.map { it.id to it.hash })
        assertNotEquals("Root-filtered paging must observe the membership removal", before.generation, remaining.generation)
        assertTrue(catalog.removeRoot(b)); assertEquals(0, catalog.count())
        assertNotEquals(before.generation, catalog.pageSnapshot(0, 20).generation)
    }

    @Test fun removedAndReaddedRootsRejectOldDiscoveryAndResolutionTokens() = database { catalog, _ ->
        val root = "content://root/readded"
        catalog.addRoot(root)
        assertTrue(catalog.discoverBatch(listOf(file("Unstarted.md")), root, 0).isEmpty())
        val old = catalog.beginScan(root)
        val previous = requireNotNull(catalog.discover(file("Shared.md"), root, old))
        assertTrue(catalog.removeRoot(root)); assertEquals(0, catalog.count())
        catalog.addRoot(root)
        assertTrue(catalog.discoverBatch(listOf(file("Stale.md")), root, old).isEmpty())
        val current = catalog.beginScan(root)
        assertTrue(current > old)
        val replacement = requireNotNull(catalog.discover(file("Shared.md", 13), root, current))
        assertTrue(catalog.discoverBatch(listOf(file("Shared.md", 12)), root, old).isEmpty())
        assertNull(catalog.resolve(previous, hash(1), root, old))
        assertFalse(catalog.finishScan(root, old))
        assertEquals(0, catalog.recordScanBatch(listOf(file("Stale.md")), root, old))
        assertEquals(replacement, catalog.location(replacement.uri))
    }

    @Test fun overflowingScanCounterFailsWithoutWrappingOrChangingConfiguration() = database { catalog, name ->
        val root = "content://root/overflow"
        catalog.addRoot(root)
        val before = catalog.pageSnapshot(0, 20)
        context.openOrCreateDatabase(name, 0, null).use { db ->
            db.execSQL("UPDATE configuration SET scan=? WHERE id=1", arrayOf<Any?>(Long.MAX_VALUE))
        }
        for (remove in listOf(false, true)) {
            try {
                if (remove) catalog.removeRoot(root) else catalog.beginScan(root)
                fail("The scan counter wrapped")
            } catch (_: IllegalStateException) { }
            assertEquals(listOf(root), catalog.roots())
            assertEquals(before, catalog.pageSnapshot(0, 20))
        }
    }

    @Test fun versionTwoMigrationSeedsTheCounterAboveEveryPreviouslyIssuedScan() {
        val name = "catalog-v2-${UUID.randomUUID()}.db"
        val root = "content://old/root"
        try {
            LibraryCatalog(context, name).use { catalog -> catalog.addRoot(root); catalog.setHiddenTypes(setOf(LibraryCategory.BOOKS)) }
            context.openOrCreateDatabase(name, 0, null).use { db ->
                db.execSQL("ALTER TABLE configuration RENAME TO newer_configuration")
                db.execSQL("CREATE TABLE configuration(id INTEGER PRIMARY KEY CHECK(id=1),hidden INTEGER NOT NULL)")
                db.execSQL("INSERT INTO configuration SELECT id,hidden FROM newer_configuration")
                db.execSQL("DROP TABLE newer_configuration")
                db.execSQL("UPDATE roots SET generation=17")
                db.execSQL("UPDATE ledger SET revision=9")
                legacyMembership(db)
                dropHierarchyForLegacyFixture(db)
            db.version = 2
            }
            LibraryCatalog(context, name).use { migrated ->
                val before = migrated.pageSnapshot(0, 20)
                assertEquals(setOf(LibraryCategory.BOOKS), migrated.hiddenTypes())
                assertEquals(18L, migrated.beginScan(root))
                assertEquals(before, migrated.pageSnapshot(0, 20))
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun versionOneMigrationPreservesHashesLocationsAndConfiguredRoots() {
        val name = "catalog-migration-${UUID.randomUUID()}.db"
        try {
            context.openOrCreateDatabase(name, 0, null).use { db ->
                db.execSQL("CREATE TABLE ledger(id INTEGER PRIMARY KEY,documents INTEGER NOT NULL,locations INTEGER NOT NULL,revision INTEGER NOT NULL)")
                db.execSQL("INSERT INTO ledger VALUES(1,1,1,9)")
                db.execSQL("CREATE TABLE documents(id INTEGER PRIMARY KEY AUTOINCREMENT,hash TEXT UNIQUE,uri TEXT NOT NULL,title TEXT NOT NULL COLLATE NOCASE)")
                db.execSQL("CREATE INDEX library_title ON documents(title COLLATE NOCASE,id)")
                db.execSQL("CREATE TABLE locations(uri TEXT PRIMARY KEY,document INTEGER NOT NULL REFERENCES documents(id),title TEXT NOT NULL,mime TEXT,bytes INTEGER NOT NULL,modified INTEGER NOT NULL,revision INTEGER NOT NULL,pinned INTEGER NOT NULL) WITHOUT ROWID")
                db.execSQL("CREATE TABLE roots(uri TEXT PRIMARY KEY,generation INTEGER NOT NULL,configured INTEGER NOT NULL) WITHOUT ROWID")
                db.execSQL("CREATE TABLE membership(root TEXT NOT NULL,uri TEXT NOT NULL,generation INTEGER NOT NULL,PRIMARY KEY(root,uri)) WITHOUT ROWID")
                db.execSQL("INSERT INTO documents VALUES(1,?,'content://old/slide','Talk.pptx')", arrayOf(hash(1)))
                db.execSQL("INSERT INTO locations VALUES('content://old/slide',1,'Talk.pptx','application/vnd.openxmlformats-officedocument.presentationml.presentation',12,20,9,0)")
                db.execSQL("INSERT INTO roots VALUES('content://old/root',9,1)")
                db.execSQL("INSERT INTO membership VALUES('content://old/root','content://old/slide',9)")
                db.version = 1
            }
            LibraryCatalog(context, name).use { migrated ->
                val row = migrated.pageSnapshot(0, 20).rows.single()
                assertEquals(hash(1), row.hash); assertEquals(LibraryCategory.PRESENTATIONS, row.category)
                assertEquals("content://old/slide", row.uri); assertNull(row.stamp)
                assertEquals(listOf("content://old/root"), migrated.roots()); assertTrue(migrated.hiddenTypes().isEmpty())
                assertTrue(migrated.scanPending("content://old/root", 9, verifiedOnly = true).isEmpty())
                assertEquals(1, migrated.count())
                val before = migrated.pageSnapshot(0, 20)
                assertEquals(10L, migrated.beginScan("content://old/root"))
                assertEquals(before, migrated.pageSnapshot(0, 20))
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun olderMigrationsRemoveUnsupportedLocationsAndRepairAliasesWithoutChangingScanTokens() = listOf(3, 4, 5).forEach { version ->
        val name = "catalog-v$version-${UUID.randomUUID()}.db"
        val root = "content://v3/root"
        val alias = "content://v3/alias-numbers"
        val retainedAlias = "content://v3/retained-markdown"
        val removed = setOf(2, 4, 128, 130, 258, 259)
        val physical = java.io.File(context.cacheDir, "retained-${UUID.randomUUID()}.png").apply { writeText("Original source bytes") }
        val stamp = LibraryStamp(1, 2, 12, 20, 30, 40, 50)
        val fixtures = mapOf(
            1 to Triple("Template.dot", "application/x-ole-storage", LibraryCategory.DOCUMENTS),
            2 to Triple("Invitation.eml", "text/plain", LibraryCategory.MAIL),
            3 to Triple("Disguised.txt", "application/pdf", LibraryCategory.OTHER),
            4 to Triple("Plain.doc", "text/plain", LibraryCategory.DOCUMENTS),
            5 to Triple("Image.png", "image/png", LibraryCategory.IMAGES),
            6 to Triple("Notes.md", "text/plain", LibraryCategory.DOCUMENTS),
            128 to Triple("Invitation.mime", "text/plain", LibraryCategory.MAIL),
            130 to Triple("Archive.mht", "text/plain", LibraryCategory.MAIL),
            258 to Triple("Text.msg", "text/plain", LibraryCategory.TEXT),
            259 to Triple("Archive.mhtml", "text/plain", LibraryCategory.MAIL),
            129 to Triple("Talk.key", "application/vnd.apple.pages", LibraryCategory.PRESENTATIONS),
            260 to Triple("Budget.numbers", "application/vnd.apple.pages", LibraryCategory.SPREADSHEETS),
            261 to Triple("Diagram.dot", "text/plain", LibraryCategory.DOCUMENTS),
        )
        try {
            context.openOrCreateDatabase(name, 0, null).use { db ->
                db.beginTransaction()
                try {
                    // Existing v3/v4/v5 layout, including category codes, counters and alias membership.
                    db.execSQL("CREATE TABLE ledger(id INTEGER PRIMARY KEY CHECK(id=1),documents INTEGER NOT NULL,locations INTEGER NOT NULL,revision INTEGER NOT NULL)")
                    db.execSQL("INSERT INTO ledger VALUES(1,0,0,500)")
                    db.execSQL("CREATE TABLE documents(id INTEGER PRIMARY KEY AUTOINCREMENT,hash TEXT UNIQUE,uri TEXT NOT NULL,title TEXT NOT NULL COLLATE NOCASE,category INTEGER NOT NULL)")
                    db.execSQL("CREATE INDEX library_title ON documents(category,title COLLATE NOCASE,id)")
                    db.execSQL("CREATE TABLE locations(uri TEXT PRIMARY KEY,document INTEGER NOT NULL REFERENCES documents(id) ON DELETE CASCADE,title TEXT NOT NULL,mime TEXT,bytes INTEGER NOT NULL CHECK(bytes>=-1),modified INTEGER NOT NULL,revision INTEGER NOT NULL,pinned INTEGER NOT NULL,stamp BLOB) WITHOUT ROWID")
                    db.execSQL("CREATE INDEX library_locations ON locations(document,uri)")
                    db.execSQL("CREATE TABLE roots(uri TEXT PRIMARY KEY,generation INTEGER NOT NULL,configured INTEGER NOT NULL) WITHOUT ROWID")
                    db.execSQL("CREATE TABLE membership(root TEXT NOT NULL REFERENCES roots(uri) ON DELETE CASCADE,uri TEXT NOT NULL REFERENCES locations(uri) ON DELETE CASCADE,generation INTEGER NOT NULL,checked INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(root,uri)) WITHOUT ROWID")
                    db.execSQL("CREATE INDEX library_membership_uri ON membership(uri)")
                    db.execSQL("CREATE INDEX library_membership_generation ON membership(root,generation,uri)")
                    db.execSQL("CREATE TABLE configuration(id INTEGER PRIMARY KEY CHECK(id=1),hidden INTEGER NOT NULL,scan INTEGER NOT NULL)")
                    db.execSQL("INSERT INTO configuration VALUES(1,?,1000)", arrayOf((1 shl LibraryCategory.CODE.code) or (1 shl LibraryCategory.BOOKS.code)))
                    db.execSQL("INSERT INTO roots VALUES(?,17,1)", arrayOf(root))
                    for (table in listOf("documents", "locations")) {
                        db.execSQL("CREATE TRIGGER ${table}_insert AFTER INSERT ON $table BEGIN UPDATE ledger SET $table=$table+1 WHERE id=1; END")
                        db.execSQL("CREATE TRIGGER ${table}_delete AFTER DELETE ON $table BEGIN UPDATE ledger SET $table=$table-1 WHERE id=1; END")
                    }
                    for (id in 1..261) {
                        val item = fixtures[id] ?: Triple("Text-$id.md", "text/plain", LibraryCategory.TEXT)
                        val old = when (id) {
                            1 -> if (version == 3) LibraryCategory.CODE else item.third
                            261 -> LibraryCategory.CODE
                            129, 260 -> if (version == 3) LibraryCategory.DOCUMENTS else item.third
                            2, 128, 130, 259 -> LibraryCategory.TEXT
                            else -> item.third
                        }
                        val uri = if (id == 5) physical.toURI().toString() else "content://v3/$id"
                        db.execSQL("INSERT INTO documents VALUES(?,?,?,?,?)", arrayOf<Any?>(id, hash(id), uri, item.first, old.code))
                        db.execSQL("INSERT INTO locations VALUES(?,?,?,?,12,50,?,0,?)", arrayOf<Any?>(uri, id, item.first, item.second, 100 + id, if (id == 1) stamp.encode() else null))
                        db.execSQL("INSERT INTO membership VALUES(?, ?,17,?)", arrayOf<Any?>(root, uri, 100 + id))
                    }
                    db.execSQL("INSERT INTO locations VALUES(?,129,'Alias.numbers','application/vnd.apple.pages',12,50,999,1,NULL)", arrayOf(alias))
                    db.execSQL("INSERT INTO membership VALUES(?,?,17,999)", arrayOf(root, alias))
                    db.execSQL("INSERT INTO locations VALUES(?,5,'Recovered.md','text/markdown',12,50,998,1,NULL)", arrayOf(retainedAlias))
                    db.execSQL("INSERT INTO membership VALUES(?,?,17,998)", arrayOf(root, retainedAlias))
                    db.version = version
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
            var repairedGeneration = 0L
            LibraryCatalog(context, name).use { migrated ->
                assertEquals(261 - removed.size, migrated.count())
                assertEquals(listOf(root), migrated.roots())
                assertEquals(setOf(LibraryCategory.BOOKS), migrated.hiddenTypes())
                for ((id, item) in fixtures) {
                    if (id in removed) {
                        assertNull(migrated.get(id.toLong()))
                        assertNull(migrated.location("content://v3/$id"))
                        assertTrue(migrated.locationsForHash(hash(id)).isEmpty())
                    } else if (id == 5) {
                        val replacement = requireNotNull(migrated.get(id.toLong()))
                        assertEquals(retainedAlias, replacement.uri)
                        assertEquals("Recovered.md", replacement.title)
                        assertEquals(LibraryCategory.DOCUMENTS, replacement.category)
                        assertEquals(hash(id), replacement.hash)
                        assertEquals(998L, replacement.revision)
                        assertEquals(listOf(retainedAlias), migrated.locationsForHash(hash(id)))
                        assertNull(migrated.location(physical.toURI().toString()))
                    } else {
                        val document = requireNotNull(migrated.get(id.toLong()))
                        assertEquals(item.first, document.title); assertEquals(item.second, document.mimeType)
                        assertEquals(item.third, document.category); assertEquals(hash(id), document.hash)
                        assertEquals((100 + id).toLong(), document.revision)
                    }
                }
                for (id in listOf(127, 131, 257)) {
                    val document = requireNotNull(migrated.get(id.toLong()))
                    assertEquals("Text-$id.md", document.title)
                    assertEquals(LibraryCategory.DOCUMENTS, document.category)
                    assertEquals(hash(id), document.hash)
                }
                assertTrue(migrated.pageSnapshot(0, 20, LibraryQuery(category = LibraryCategory.MAIL)).rows.isEmpty())
                assertEquals("Original source bytes", physical.readText())
                assertEquals(stamp, migrated.get(1)!!.stamp)
                assertEquals(setOf("content://v3/129", alias), migrated.locationsForHash(hash(129)).toSet())
                assertEquals("An alias name cannot replace the canonical document category", LibraryCategory.PRESENTATIONS, migrated.location(alias)!!.category)
                assertEquals("content://v3/129", migrated.find(hash(129))!!.uri)
                assertTrue(migrated.scanPending(root, 17, verifiedOnly = true).any { it.id == 1L })
                repairedGeneration = migrated.pageSnapshot(0, 20).generation
                assertEquals("One repair invalidates pages once", 501L, repairedGeneration)
                assertEquals("The global scan counter must not regress to the page ledger", 1001L, migrated.beginScan(root))
                assertEquals(repairedGeneration, migrated.pageSnapshot(0, 20).generation)
            }
            LibraryCatalog(context, name).use { reopened ->
                assertEquals(repairedGeneration, reopened.pageSnapshot(0, 20).generation)
                val current = reopened.get(129)!!
                reopened.discover(LibraryFile(current.uri, current.title, current.mimeType, current.sizeBytes, current.modifiedAt, current.stamp))
                assertEquals("Unchanged discovery must not repeat category repair", repairedGeneration, reopened.pageSnapshot(0, 20).generation)
            }
        } finally { context.deleteDatabase(name); physical.delete() }
    }

    @Test fun openingMatchingSnapshotPreservesOnlyTheExistingLocalStamp() = database { catalog, _ ->
        val root = "file:///owned-library"
        val stamp = LibraryStamp(1, 2, 73, 4, 5, 6, 7)
        val file = LibraryFile("$root/Opened.md", "Opened.md", "text/markdown", 73, 4000, stamp)
        val generation = catalog.beginScan(root)
        val initial = requireNotNull(catalog.discover(file, root, generation))
        val saved = requireNotNull(catalog.resolve(initial, hash(1), root, generation))
        val before = catalog.pageSnapshot(0, 20).generation
        val opened = file.copy(modifiedAt = 0, stamp = null)
        val match = requireNotNull(catalog.discoverOpened(opened, hash(1)))
        assertEquals(saved, match)
        assertEquals(saved, catalog.resolve(match, hash(1)))
        assertEquals(before, catalog.pageSnapshot(0, 20).generation)

        val changed = requireNotNull(catalog.discoverOpened(opened, hash(2)))
        assertNull(changed.stamp)
        assertNull(changed.hash)
        assertEquals(saved.modifiedAt, changed.modifiedAt)
        assertNotEquals(saved.revision, changed.revision)
        assertEquals(hash(2), catalog.resolve(changed, hash(2))?.hash)
    }

    @Test fun provisionalMimeHintsDoNotChurnUnchangedUntrustedSourcesOrHideNewSignatures() = database { catalog, _ ->
        val root = "content://root/hints"
        val generation = catalog.beginScan(root)
        val metadata = file("Source.md").copy(mimeType = "text/plain")
        val original = requireNotNull(catalog.discover(metadata, root, generation))
        val hashed = requireNotNull(catalog.resolve(original, hash(1), root, generation))
        assertNull(hashed.stamp) // Provider timestamps cannot authorize hash reuse.
        val before = catalog.pageSnapshot(0, 20).generation
        var changes = 0
        val hint = metadata.copy(mimeType = null)
        assertEquals(2, catalog.recordScanBatch(listOf(hint, hint), root, generation,
            provisional = true, onChanged = { changes++ }))
        val candidate = catalog.scanPending(root, generation).single()
        assertEquals(hashed, candidate)
        assertEquals(before, catalog.pageSnapshot(0, 20).generation); assertEquals(0, changes)
        assertTrue("Provisional metadata cannot admit hashing without a fresh probe", catalog.scanPending(root, generation, verifiedOnly = true).isEmpty())
        assertEquals(1, catalog.verifyBatch(listOf(candidate to "application/pdf"), root, generation, onChanged = { changes++ }))
        val corrected = catalog.scanPending(root, generation, verifiedOnly = true).single()
        assertEquals("application/pdf", corrected.mimeType); assertEquals(LibraryCategory.DOCUMENTS, corrected.category)
        assertNull(corrected.hash); assertEquals(1, changes)
        catalog.resolve(corrected, hash(2), root, generation)
        val changed = catalog.discoverBatch(listOf(metadata.copy(sizeBytes = 13, mimeType = null)), root, generation,
            provisional = true).single()
        assertNull(changed.hash); assertNull(changed.mimeType)
        val actual = catalog.discoverBatch(listOf(metadata.copy(sizeBytes = 13, mimeType = "text/plain")), root, generation).single()
        assertEquals("text/plain", actual.mimeType); assertEquals(LibraryCategory.DOCUMENTS, actual.category)
    }

}
