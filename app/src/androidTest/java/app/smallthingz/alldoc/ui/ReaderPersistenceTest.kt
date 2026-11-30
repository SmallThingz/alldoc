package app.smallthingz.alldoc.ui

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.fonts.DocumentFontStores
import app.smallthingz.alldoc.sources.DocumentSources
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.DocumentMetadata
import app.smallthingz.alldoc.state.DocumentStore
import app.smallthingz.alldoc.state.LibraryCatalog
import app.smallthingz.alldoc.state.TextPosition
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.Closeable
import java.io.File
import java.io.IOException
import app.smallthingz.alldoc.sources.TransientDocument
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReaderPersistenceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private fun main(action: () -> Unit) = instrumentation.runOnMainSync { action() }

    internal inner class Fixture(
        storeClock: () -> Long = System::currentTimeMillis,
        private val pdfPaperGrainQualified: Boolean = app.smallthingz.alldoc.BuildConfig.PDF_PAPER_GRAIN_QUALIFIED,
        storeContext: (ScopedContext) -> Context = { it },
    ) : Closeable {
        val context = ScopedContext(instrumentation.targetContext)
        val store = DocumentStore(storeContext(context), clock = storeClock)
        val sources = DocumentSources(context)
        val application = object : Application() { init { attachBaseContext(context) } }
        private var owner: ViewModelStore? = null
        private var current: ReaderModel? = null
        val reader get() = checkNotNull(current)
        fun launch(resume: Boolean = false, width: Int = 720, beforeCreate: () -> Unit = {}, onCreate: (ReaderModel) -> Unit = {}) {
            stop()
            beforeCreate()
            main {
                current = ReaderModel(application, store, sources, pdfPaperGrainQualified)
                reader.setRenderWidth(width)
                owner = ViewModelStore().also { it.put("reader", reader) }
                onCreate(reader)
                if (resume) reader.restoreLastDocument()
            }
        }
        fun act(action: (ReaderModel) -> Unit) = main { action(reader) }
        fun await(allowError: Boolean = false, ready: (ReaderModel) -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 20_000
            while (SystemClock.uptimeMillis() < deadline) {
                var complete = false
                act { if (!allowError) assertNull(it.error); complete = ready(it) }
                if (complete) return
                SystemClock.sleep(25)
            }
            fail("Persisted reader state did not settle")
        }
        fun stateBarrier() {
            val field = ReaderModel::class.java.getDeclaredField("StateWorker").apply { isAccessible = true }
            (field.get(null) as ExecutorService).submit {}.get(15, TimeUnit.SECONDS)
        }
        fun activeHash(): String? {
            stateBarrier()
            return context.getSharedPreferences("reader", 0).getString("activeDocument", null)
        }
        fun retained(text: String, original: File? = null, publishState: Boolean = true): Pair<String, Uri> {
            sources.status(store.copySettings())
            val bytes = text.toByteArray()
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
            val token = UUID.randomUUID().toString()
            val directory = File(context.filesDir, "imports").apply { mkdirs() }
            val file = File(directory, "Retained-$token.fb2").apply { writeBytes(bytes) }
            val uri = Uri.fromFile(file)
            SQLiteDatabase.openDatabase(context.getDatabasePath("imports.sqlite").path, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
                database.execSQL("INSERT INTO copies(hash,name,mime,bytes,uri,target,token,pending,owner,touched) VALUES(?,?,?,?,?,?,?,?,?,?)",
                    arrayOf<Any?>(hash, "Retained.fb2", "application/x-fictionbook+xml", bytes.size, uri.toString(), "private", token, 0,
                        android.os.Process.myPid(), System.currentTimeMillis()))
            }
            if (publishState) store.open(hash, DocumentMetadata("Retained.fb2", "application/x-fictionbook+xml", bytes.size.toLong(),
                original?.let { Uri.fromFile(it).toString() }, uri.toString()))
            return hash to uri
        }
        private fun stop() {
            var job: Job? = null
            main {
                job = current?.viewModelScope?.coroutineContext?.get(Job)
                owner?.clear()
                owner = null
                current = null
            }
            runBlocking { withTimeout(15_000) { job?.join() } }
            // State snapshots and native closes deliberately outlive the cancelled UI scope.
            for (name in listOf("StateWorker", "CloseWorker")) {
                val field = ReaderModel::class.java.getDeclaredField(name).apply { isAccessible = true }
                (field.get(null) as ExecutorService).submit {}.get(15, TimeUnit.SECONDS)
            }
        }
        override fun close() {
            stop()
            store.close()
            sources.close()
            context.clear()
        }
    }

    @Test fun unavailableStartupHistoryAndCopySettingsRetryOnForegroundAndExplicitRefresh() {
        for (foregroundRetry in listOf(false, true)) {
            val unavailable = java.util.concurrent.atomic.AtomicBoolean()
            val failedOpens = java.util.concurrent.atomic.AtomicInteger()
            Fixture { scoped -> object : ContextWrapper(scoped) {
                override fun getApplicationContext(): Context = this
                override fun getDatabasePath(name: String): File {
                    if (unavailable.get()) {
                        failedOpens.incrementAndGet()
                        throw android.database.sqlite.SQLiteCantOpenDatabaseException("Fixture history temporarily unavailable")
                    }
                    return scoped.getDatabasePath(name)
                }
            } }.use { fixture ->
                val body = "History survives a temporary read failure " + UUID.randomUUID()
                val original = File(fixture.context.root, "recover-history.md").apply { writeText(body) }
                val hash = MessageDigest.getInstance("SHA-256").digest(original.readBytes()).toHexString()
                val storedSettings = CopySettings(enabled = false, maxBytes = 32L * 1024 * 1024, maxCount = 17)
                fixture.store.saveCopySettings(storedSettings)
                val before = fixture.store.open(hash, DocumentMetadata(original.name, "text/markdown", original.length(),
                    sourceUri = Uri.fromFile(original).toString()))
                fixture.store.close() // Require the next real SQLite helper access to use the controlled context.
                unavailable.set(true)
                fixture.launch()
                fixture.await { !it.recentLoading && it.compoundSettingsReady && failedOpens.get() > 0 }
                fixture.act { assertTrue(it.recentDocuments.isEmpty()) }
                val firstFailure = failedOpens.get()
                // A failed explicit retry settles without declaring successful hydration.
                fixture.act { it.refreshRecentDocuments() }
                fixture.await { !it.recentLoading && failedOpens.get() > firstFailure }
                unavailable.set(false)
                fixture.act {
                    if (foregroundRetry) { it.setAppVisible(false); it.setAppVisible(true) }
                    else it.refreshRecentDocuments()
                }
                fixture.await { !it.recentLoading && !it.storageBusy && it.recentDocuments.singleOrNull()?.hash == hash }
                fixture.act { assertEquals("The Settings UI must recover the stored disabled policy", storedSettings, it.copySettings) }
                assertEquals("Hydration must not reopen/promote or rewrite saved reading state", before, fixture.store.get(hash))
                assertEquals(body, original.readText())
                assertEquals(storedSettings, fixture.store.copySettings())
                // If both a later write and its recovery read fail, use the hydrated durable
                // baseline rather than the constructor's enabled defaults.
                fixture.stateBarrier()
                fixture.store.close()
                unavailable.set(true)
                fixture.act { it.updateCopySettings(it.copySettings.copy(maxCount = 19)) }
                fixture.stateBarrier()
                fixture.await { it.copySettings == storedSettings }
                unavailable.set(false)
                fixture.act { it.updateCopySettings(it.copySettings.copy(maxCount = 19)) }
                fixture.stateBarrier()
                fixture.await { !it.storageBusy && it.copySettings == storedSettings.copy(maxCount = 19) }
                assertEquals("Editing another field must preserve recovered disabled retention", storedSettings.copy(maxCount = 19), fixture.store.copySettings())
            }
        }
    }

    @Test fun hydrationCannotReplaceCopySettingsEditedWhileTheRetryReadIsPending() {
        val unavailable = java.util.concurrent.atomic.AtomicBoolean()
        val pause = java.util.concurrent.atomic.AtomicBoolean()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val stored = CopySettings(enabled = false, maxBytes = 32L * 1024 * 1024, maxCount = 17)
        val edited = stored.copy(maxCount = 23)
        try {
            Fixture { scoped -> object : ContextWrapper(scoped) {
                override fun getApplicationContext(): Context = this
                override fun getDatabasePath(name: String): File {
                    if (unavailable.get()) throw android.database.sqlite.SQLiteCantOpenDatabaseException("Fixture startup read unavailable")
                    if (pause.compareAndSet(true, false)) {
                        entered.countDown()
                        check(release.await(15, TimeUnit.SECONDS)) { "Fixture did not release the selected history read" }
                    }
                    return scoped.getDatabasePath(name)
                }
            } }.use { fixture ->
                fixture.store.saveCopySettings(stored)
                fixture.store.close()
                unavailable.set(true)
                fixture.launch()
                fixture.await { it.compoundSettingsReady && !it.recentLoading }
                unavailable.set(false)
                pause.set(true)
                fixture.act { it.refreshRecentDocuments() }
                try {
                    assertTrue("Retry must reach the controlled database boundary", entered.await(15, TimeUnit.SECONDS))
                    fixture.act {
                        it.updateCopySettings(edited)
                        assertEquals(edited, it.copySettings)
                    }
                } finally { release.countDown() }
                fixture.stateBarrier()
                fixture.await { !it.recentLoading && !it.storageBusy }
                fixture.act { assertEquals("A late hydration reply must not overwrite newer user edits", edited, it.copySettings) }
                assertEquals(edited, fixture.store.copySettings())
            }
        } finally { release.countDown() }
    }

    @Test fun startupHydrationRecoversReadableComponentsWhileTheOtherTableIsUnavailable() {
        for (unavailableTable in listOf("documents", "settings")) Fixture().use { fixture ->
            val original = File(fixture.context.root, "partial-history.md").apply {
                writeText("Independent startup recovery " + UUID.randomUUID())
            }
            val originalBytes = original.readBytes()
            val hash = MessageDigest.getInstance("SHA-256").digest(originalBytes).toHexString()
            val storedSettings = CopySettings(enabled = false, maxBytes = 32L * 1024 * 1024, maxCount = 17)
            fixture.store.saveCopySettings(storedSettings)
            val before = fixture.store.open(hash, DocumentMetadata(original.name, "text/markdown", original.length(),
                sourceUri = Uri.fromFile(original).toString()))
            fixture.store.close()
            val heldTable = "fixture_held_" + unavailableTable
            fun rename(from: String, to: String) {
                SQLiteDatabase.openDatabase(fixture.context.getDatabasePath("documents.db").path, null,
                    SQLiteDatabase.OPEN_READWRITE).use { database ->
                    database.execSQL("ALTER TABLE " + from + " RENAME TO " + to)
                }
            }
            rename(unavailableTable, heldTable)
            var primary: Throwable? = null
            try {
                fixture.launch()
                fixture.await { it.compoundSettingsReady && !it.recentLoading }
                fixture.act { it.refreshRecentDocuments() }
                fixture.await {
                    !it.recentLoading && !it.storageBusy &&
                        if (unavailableTable == "documents") it.copySettings == storedSettings
                        else it.recentDocuments.singleOrNull()?.hash == hash
                }
                fixture.act {
                    if (unavailableTable == "documents") {
                        assertEquals("Readable copy policy must publish despite failed history", storedSettings, it.copySettings)
                        assertTrue(it.recentDocuments.isEmpty())
                    } else {
                        assertEquals("Readable history must publish despite failed copy settings", hash, it.recentDocuments.single().hash)
                        assertNotEquals(storedSettings, it.copySettings)
                    }
                    it.refreshRecentDocuments()
                }
                fixture.await { !it.recentLoading && !it.storageBusy }
                fixture.act {
                    if (unavailableTable == "documents") assertEquals(storedSettings, it.copySettings)
                    else assertEquals("A second failed settings retry must retain visible history", hash, it.recentDocuments.single().hash)
                }
            } catch (failure: Throwable) { primary = failure; throw failure }
            finally {
                try {
                    try { fixture.stateBarrier() } finally { rename(heldTable, unavailableTable) }
                } catch (cleanup: Throwable) { primary?.addSuppressed(cleanup) ?: throw cleanup }
            }
            fixture.act { it.refreshRecentDocuments() }
            fixture.await {
                !it.recentLoading && !it.storageBusy && it.copySettings == storedSettings &&
                    it.recentDocuments.singleOrNull()?.hash == hash
            }
            assertEquals("Partial-read recovery must preserve the complete history row", before, fixture.store.get(hash))
            assertEquals(storedSettings, fixture.store.copySettings())
            assertArrayEquals(originalBytes, original.readBytes())
        }
    }

    @Test fun successfullyEmptyHistoryDoesNotRehydrateDuringVisibilityRefreshes() {
        val opens = java.util.concurrent.atomic.AtomicInteger()
        Fixture { scoped -> object : ContextWrapper(scoped) {
            override fun getApplicationContext(): Context = this
            override fun getDatabasePath(name: String): File {
                opens.incrementAndGet()
                return scoped.getDatabasePath(name)
            }
        } }.use { fixture ->
            fixture.store.saveCopySettings(CopySettings(enabled = false))
            fixture.launch()
            fixture.await { it.compoundSettingsReady && !it.recentLoading && !it.storageBusy }
            fixture.stateBarrier()
            fixture.store.close()
            val hydrated = opens.get()
            fixture.act { it.refreshRecentDocuments() }
            fixture.await { !it.recentLoading }
            fixture.act { it.setAppVisible(false); it.setAppVisible(true) }
            fixture.await { !it.recentLoading }
            assertEquals("Successful empty history must not reopen the database for visibility-only refreshes", hydrated, opens.get())
            fixture.act { assertTrue(it.recentDocuments.isEmpty()) }
        }
    }

    @Test fun savedTextViewRestoresWithoutDiscardingItsTextAnchor() = Fixture().use { fixture ->
        val file = File(fixture.context.root, "legacy.fb2").apply { writeText("<FictionBook><body><section><p>Legacy text " + UUID.randomUUID() + "</p></section></body></FictionBook>") }
        val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
        val anchor = TextPosition(7, .25f)
        fixture.store.open(hash, DocumentMetadata(file.name, "application/x-fictionbook+xml", file.length(), Uri.fromFile(file).toString()),
            app.smallthingz.alldoc.state.DocumentState(mode = app.smallthingz.alldoc.state.DocumentViewMode.TEXT,
                textPosition = anchor, horizontalPages = true, notesVisible = true))
        fixture.launch()
        fixture.act { it.open(Uri.fromFile(file)) }
        fixture.await { it.documentHash == hash && it.text != null && !it.loading && !it.textLoading }
        fixture.act {
            assertTrue(it.textMode); assertTrue(it.horizontalPages); assertFalse("Unsupported text notes remain hidden", it.notesVisible)
            assertEquals(anchor, it.textPosition)
        }
    }

    @Test fun pageDirectionNotesAndFractionFollowContentAcrossAliasesAndProcessRecreation() = Fixture().use { fixture ->
        val first = File(fixture.context.root, "first.pdf").also { writeReaderPdf(it, pages = 8) }
        val alias = File(fixture.context.root, "alias.pdf").also { first.copyTo(it) }
        val other = File(fixture.context.root, "other.fb2").apply { writeText("<FictionBook><body><section><p>Separate content " + UUID.randomUUID() + "</p></section></body></FictionBook>") }
        fixture.launch()
        fixture.act { it.open(Uri.fromFile(first)) }
        fixture.await { it.info != null && it.bitmap != null && !it.loading && !it.pageLoading }
        var hash = ""
        var previousIdentity = 0L
        fixture.act {
            assertFalse(it.textMode); assertFalse(it.horizontalPages); assertFalse(it.notesVisible)
            hash = requireNotNull(it.documentHash); previousIdentity = it.documentId
            it.updatePagePosition(3, .375f)
            it.setHorizontalPages(true)
            it.setNotesVisible(true)
            it.flushDocumentState()
        }
        fixture.stateBarrier()
        assertTrue(fixture.store.get(hash)!!.state.notesVisible)
        fixture.act { it.open(Uri.fromFile(other)) }
        fixture.await { it.currentTitle == other.name && it.info != null && it.bitmap != null && !it.loading }
        fixture.act {
            assertFalse("New text documents also start as pages", it.textMode)
            assertFalse(it.horizontalPages); assertFalse(it.notesVisible)
            it.setNotesVisible(true, previousIdentity)
            it.setHorizontalPages(true, previousIdentity)
            assertFalse("An old pane callback cannot change the next document", it.notesVisible)
            assertFalse(it.horizontalPages)
            it.open(Uri.fromFile(alias))
        }
        fixture.await { it.documentHash == hash && it.currentTitle == alias.name && !it.loading && it.bitmap != null }
        fixture.act {
            assertFalse(it.textMode); assertTrue(it.horizontalPages); assertTrue(it.notesVisible)
            assertEquals(3, it.page); assertEquals(.375f, it.pageFraction, 0f)
        }
        fixture.launch(resume = true)
        fixture.await { it.documentHash == hash && !it.loading && it.bitmap != null }
        fixture.act {
            assertFalse(it.textMode)
            assertTrue(it.horizontalPages); assertTrue(it.notesVisible)
            assertEquals(3, it.page); assertEquals(.375f, it.pageFraction, 0f)
            it.setHorizontalPages(false); it.setNotesVisible(false); it.flushDocumentState()
        }
        fixture.launch(resume = true)
        fixture.await { it.documentHash == hash && !it.loading && it.bitmap != null }
        fixture.act {
            assertFalse(it.horizontalPages); assertFalse(it.notesVisible)
            assertEquals(3, it.page); assertEquals(.375f, it.pageFraction, 0f)
        }
    }

    @Test fun dismissCurrentHistoryPreservesLiveReaderAndSurvivesAutomaticRestoreUntilExplicitReopen() = Fixture().use { fixture ->
        val original = File(fixture.context.root, "dismiss-current.pdf").also { writeReaderPdf(it, pages = 3) }
        val originalBytes = original.readBytes()
        fixture.store.saveCopySettings(CopySettings(enabled = false))
        fixture.launch(width = 320)
        fixture.act { it.open(Uri.fromFile(original)) }
        fixture.await { it.info != null && it.bitmap != null && !it.loading &&
            it.recentDocuments.any { saved -> saved.hash == it.documentHash } }
        val pose = ViewportState(2f, .25f, .4f)
        var hash = ""
        var identity = 0L
        var loadedNotes: Any? = null
        fixture.act {
            hash = requireNotNull(it.documentHash); identity = it.documentId
            assertTrue(requireNotNull(it.info).supportsNotes)
            assertTrue(it.readerVisible)
            it.updateViewport(pose); it.setNotesVisible(true); it.loadNotes(identity); it.flushDocumentState()
        }
        // The foreground fixture keeps this live session open. loadNotes synchronously starts
        // loading unless the same request is already loading or has successfully completed.
        fixture.await { !it.notesLoading }
        fixture.act {
            assertEquals(identity, it.documentId)
            assertTrue(it.readerVisible)
            assertFalse("The real notes request must succeed before testing its preservation", it.notesLoadFailed)
            loadedNotes = it.notes
            assertTrue(it.showReader(false, identity))
        }
        fixture.stateBarrier()
        val savedBefore = requireNotNull(fixture.store.get(hash))
        assertTrue(savedBefore.state.notesVisible)
        fixture.act { assertTrue(it.dismissRecent(it.recentDocuments.single { entry -> entry.hash == hash })) }
        fixture.await { it.recentDismissPending.isEmpty() && it.recentUndo != null && !it.currentRecentVisible &&
            it.recentDocuments.none { entry -> entry.hash == hash } }
        lateinit var firstUndo: app.smallthingz.alldoc.state.RecentDismissal
        fixture.act {
            firstUndo = requireNotNull(it.recentUndo)
            assertEquals(identity, it.documentId); assertEquals(hash, it.documentHash)
            assertFalse(it.readerVisible); assertNotNull(it.info)
            assertEquals(Uri.fromFile(original), it.source)
            assertEquals(pose, it.viewport); assertTrue(it.notesVisible)
            assertSame("History dismissal must not replace loaded notes", loadedNotes, it.notes)
        }
        val hidden = requireNotNull(fixture.store.get(hash))
        assertFalse(hidden.recentVisible)
        assertEquals(savedBefore.metadata, hidden.metadata)
        assertEquals(savedBefore.state, hidden.state)
        assertArrayEquals(originalBytes, original.readBytes())
        assertEquals(1L, fixture.store.count())
        fixture.act { it.undoRecentDismissal(firstUndo) }
        fixture.await { it.recentDismissPending.isEmpty() && it.currentRecentVisible &&
            it.recentDocuments.any { entry -> entry.hash == hash } }
        assertTrue(fixture.store.get(hash)!!.recentVisible)
        fixture.act {
            val restoration = requireNotNull(it.recentUndoRestoration)
            assertEquals(firstUndo, restoration.dismissal)
            assertEquals(savedBefore.recentRevision, restoration.dismissal.previousRevision)
            assertEquals(it.recentDocuments.single { entry -> entry.hash == hash }.recentRevision, restoration.restoredRevision)
            assertTrue(it.consumeRecentUndoRestoration(restoration))
            assertFalse("A consumed presentation event cannot replay", it.consumeRecentUndoRestoration(restoration))
        }
        fixture.act { assertTrue(it.dismissRecent(it.recentDocuments.single { entry -> entry.hash == hash })) }
        fixture.await { it.recentDismissPending.isEmpty() && it.recentUndo != null && !it.currentRecentVisible }
        lateinit var secondUndo: app.smallthingz.alldoc.state.RecentDismissal
        fixture.act {
            secondUndo = requireNotNull(it.recentUndo)
            assertNotEquals(firstUndo.revision, secondUndo.revision)
            // Resume the existing session, without an explicit file open or membership write.
            assertTrue(it.showReader(true, identity))
        }
        assertEquals(hash, fixture.activeHash())
        assertFalse(fixture.store.get(hash)!!.recentVisible)
        fixture.launch(resume = true, width = 320)
        fixture.await { it.documentHash == hash && it.info != null && it.bitmap != null && !it.loading && !it.recentLoading }
        fixture.act {
            assertTrue(it.readerVisible); assertFalse(it.currentRecentVisible)
            assertNull("Automatic restore is not Undo", it.recentUndoRestoration)
            assertTrue(it.recentDocuments.none { entry -> entry.hash == hash })
            assertTrue(it.notesVisible); assertEquals(pose, it.viewport)
            assertEquals(Uri.fromFile(original), it.source)
        }
        assertEquals(secondUndo.revision, fixture.store.get(hash)!!.recentRevision)
        assertFalse(fixture.store.get(hash)!!.recentVisible)
        assertArrayEquals(originalBytes, original.readBytes())
        fixture.act { it.reopenDocument(hash) }
        fixture.await { it.documentHash == hash && !it.loading && it.currentRecentVisible &&
            it.recentDocuments.any { entry -> entry.hash == hash } }
        val reopened = requireNotNull(fixture.store.get(hash))
        assertTrue(reopened.recentRevision > secondUndo.revision)
        fixture.act { it.undoRecentDismissal(secondUndo) }
        fixture.stateBarrier()
        assertFalse("The durable guard also rejects Undo after a newer explicit open", fixture.store.undoRecentDismissal(secondUndo))
        assertEquals(reopened.recentRevision, fixture.store.get(hash)!!.recentRevision)
        fixture.act {
            assertTrue(it.currentRecentVisible); assertTrue(it.recentDocuments.any { entry -> entry.hash == hash })
            assertNull("Explicit reopen and stale Undo must not publish a viewport restoration", it.recentUndoRestoration)
        }
        assertEquals(savedBefore.metadata, fixture.store.get(hash)!!.metadata)
        assertEquals(savedBefore.state, fixture.store.get(hash)!!.state)
        assertArrayEquals(originalBytes, original.readBytes())
    }

    @Test fun reopeningPdfFromRecentsDoesNotAcquireTheUnusedFontLease() = Fixture().use { fixture ->
        val file = File(fixture.context.root, "reopen.pdf").also { writeReaderPdf(it, pages = 3) }
        val uri = Uri.fromFile(file)
        fixture.store.saveCopySettings(CopySettings(enabled = false))

        val fontStore = DocumentFontStores.forApplication(fixture.context)
        val generation = fontStore.verifiedGeneration {}
        // A broken abandoned lease affects full acquisition, while the registry itself is readable.
        val brokenLease = File(fixture.context.filesDir, "document-fonts/leases/${UUID.randomUUID()}/.lease")
        assertTrue(brokenLease.mkdirs())
        assertThrows(IOException::class.java) { fontStore.acquire {}.close() }
        assertEquals(generation, fontStore.verifiedGeneration {})

        fixture.launch(width = 720)
        fixture.act { it.open(uri) }
        fixture.await { it.info?.mimeType == "application/pdf" && it.bitmap != null && !it.loading }
        lateinit var hash: String
        var identity = 0L
        fixture.act {
            assertEquals(generation, it.documentFontGeneration)
            hash = requireNotNull(it.documentHash)
            identity = it.documentId
            it.goToPage(1)
            it.showReader(false)
        }
        fixture.stateBarrier()
        assertEquals(1, fixture.store.get(hash)?.state?.page)

        fixture.act { it.reopenDocument(hash) }
        fixture.await { it.documentId != identity && it.documentHash == hash && it.bitmap != null && !it.loading }
        fixture.act {
            assertEquals("Reopened PDF must bind the same verified cover generation", generation, it.documentFontGeneration)
            assertEquals(uri, it.source)
            assertEquals("Reopened PDF must restore the saved page", 1, it.page)
            assertTrue(it.readerVisible)
            assertFalse(it.notice.orEmpty().contains("Installed fonts are unavailable"))
        }
        assertTrue("PDF admission must leave the lease-only path untouched", brokenLease.isDirectory)
    }

    @Test fun deletedWarmDocumentStopsFeaturingButKeepsItsSessionAndRecoversAtANewAlias() = Fixture().use { fixture ->
        val original = File(fixture.context.root, "warm.pdf").also { writeReaderPdf(it, pages = 3) }
        val bytes = original.readBytes()
        fixture.store.saveCopySettings(CopySettings(enabled = false))
        fixture.launch(width = 320)
        fixture.act { it.open(Uri.fromFile(original)) }
        fixture.await { it.info != null && it.bitmap != null && !it.loading &&
            it.recentDocuments.any { saved -> saved.hash == it.documentHash } }
        var hash = ""
        var identity = 0L
        val pose = ViewportState(2f, .2f, .3f)
        fixture.act {
            hash = requireNotNull(it.documentHash); identity = it.documentId
            assertTrue(it.currentDocumentAvailable)
            it.updateViewport(pose); it.flushDocumentState()
            it.setAppVisible(false)
        }
        fixture.stateBarrier()
        assertEquals(0, fixture.sources.status(fixture.store.copySettings()).count)
        assertTrue(original.delete())
        fixture.act { it.setAppVisible(true); it.showReader(false) }
        fixture.await { !it.currentDocumentAvailable && it.recentDocuments.none { saved -> saved.hash == hash } }
        fixture.act {
            assertEquals(identity, it.documentId); assertEquals(hash, it.documentHash)
            assertNotNull("Hiding a missing Home tile must not close the live reader", it.info)
            assertEquals(pose, it.viewport)
        }
        assertNotNull(fixture.store.get(hash))
        val alias = File(fixture.context.root, "recovered.pdf").apply { writeBytes(bytes) }
        fixture.act {
            it.refreshRecentDocuments()
            it.open(Uri.fromFile(alias))
        }
        fixture.await { it.currentTitle == alias.name && it.documentHash == hash && !it.loading && it.currentDocumentAvailable }
        fixture.stateBarrier()
        fixture.act { it.refreshRecentDocuments() }
        fixture.await { it.currentDocumentAvailable && it.recentDocuments.any { saved -> saved.hash == hash } }
        fixture.act {
            assertTrue(it.documentId > identity); assertEquals(Uri.fromFile(alias), it.source)
            assertEquals(pose, it.viewport)
        }
    }

    @Test fun deletedRecentLocationsDisappearOnResumeWithoutLosingStateOrAlternateSources() = Fixture().use { fixture ->
        val original = File(fixture.context.cacheDir, "original.pdf").apply { writeText("Original") }
        val alias = File(fixture.context.cacheDir, "alias.pdf").apply { writeText("Alias") }
        val hash = "9".repeat(64)
        val missingHash = "8".repeat(64)
        val state = app.smallthingz.alldoc.state.DocumentState(page = 7, viewport = ViewportState(2f, .3f, .4f))
        fixture.store.open(hash, DocumentMetadata(original.name, "application/pdf", original.length(),
            Uri.fromFile(original).toString()), state)
        fixture.store.open(missingHash, DocumentMetadata(original.name, "application/pdf", original.length(),
            Uri.fromFile(original).toString()), state)
        fixture.launch(width = 0)
        fixture.await { it.recentDocuments.size == 2 }
        LibraryCatalog(fixture.context).use { catalog ->
            val location = catalog.discover(app.smallthingz.alldoc.state.LibraryFile(Uri.fromFile(alias).toString(),
                alias.name, "application/pdf", alias.length(), 0))!!
            catalog.resolve(location, hash)
        }
        fixture.act { it.setAppVisible(false) }
        assertTrue(original.delete())
        fixture.act { it.setAppVisible(true) }
        fixture.await { it.recentDocuments.map { saved -> saved.hash } == listOf(hash) }
        fixture.act { it.setAppVisible(false) }
        assertTrue(alias.delete())
        fixture.act { it.setAppVisible(true) }
        fixture.await { it.recentDocuments.none { saved -> saved.hash == hash } }
        assertEquals(state, fixture.store.get(hash)!!.state)
        assertEquals(2L, fixture.store.count())
        // Reappearance and URI aliases restore visibility without rewriting the hash-bound state.
        alias.writeText("Alias")
        fixture.act { it.refreshRecentDocuments() }
        fixture.await { it.recentDocuments.any { saved -> saved.hash == hash } }
        assertEquals(state, fixture.store.get(hash)!!.state)
    }

    @Test fun indexedRecoveryRestoresSavedPdfPageAndTextMode() = Fixture().use { fixture ->
        fixture.store.saveCopySettings(CopySettings(enabled = false))
        fun indexedAlias(file: File, mime: String, state: app.smallthingz.alldoc.state.DocumentState): String {
            val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
            val missing = File(fixture.context.cacheDir, "missing-${file.name}")
            fixture.store.open(hash, DocumentMetadata(file.name, mime, file.length(),
                sourceUri = Uri.fromFile(missing).toString()), state)
            LibraryCatalog(fixture.context).use { catalog ->
                val entry = requireNotNull(catalog.discover(app.smallthingz.alldoc.state.LibraryFile(
                    Uri.fromFile(file).toString(), file.name, mime, file.length(), 0)))
                catalog.resolve(entry, hash)
            }
            return hash
        }

        val pdf = File(fixture.context.root, "indexed-alias.pdf").also { writeReaderPdf(it, pages = 3) }
        val pdfState = app.smallthingz.alldoc.state.DocumentState(page = 1, pageFraction = .25f,
            appearance = ThemeSettings(ReadingMode.ORIGINAL))
        val pdfHash = indexedAlias(pdf, "application/pdf", pdfState)
        val textFile = File(fixture.context.root, "indexed-alias.md").apply {
            writeText("# Indexed recovery\n\nThe saved text view still works.")
        }
        val textPosition = TextPosition(0, .25f)
        val textState = app.smallthingz.alldoc.state.DocumentState(
            mode = app.smallthingz.alldoc.state.DocumentViewMode.TEXT, textPosition = textPosition)
        val textHash = indexedAlias(textFile, "text/markdown", textState)

        fixture.launch()
        fixture.act { it.reopenDocument(pdfHash) }
        fixture.await { it.documentHash == pdfHash && it.bitmap != null && !it.loading }
        fixture.act {
            assertEquals(Uri.fromFile(pdf), it.source)
            assertEquals(1, it.page)
            assertEquals(.25f, it.pageFraction, 0f)
            assertFalse(it.textMode)
            it.reopenDocument(textHash)
        }
        fixture.await { it.documentHash == textHash && it.text != null && !it.loading && !it.textLoading }
        fixture.act {
            assertEquals(Uri.fromFile(textFile), it.source)
            assertTrue(it.textMode)
            assertEquals(textPosition, it.textPosition)
            assertTrue(requireNotNull(it.text).contains("The saved text view still works."))
        }
    }

    @Test fun recentPreviewsStayBoundedAndIgnoreUnrelatedPublications() = Fixture().use { fixture ->
        val hashes = (1..30).map { it.toString(16).padStart(64, '0') }
        val allowed = hashes.takeLast(6).toSet()
        val folder = File(fixture.context.cacheDir, DocumentPreviews.RECENT_CACHE_DIRECTORY).apply { check(mkdirs()) }
        val source = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val available = File(fixture.context.cacheDir, "preview-history.pdf").apply { writeText("Stored preview fixture") }
        try {
            hashes.forEachIndexed { index, hash ->
                source.eraseColor(Color.rgb(index * 7 % 256, index * 11 % 256, index * 17 % 256))
                val metadata = when (index) {
                    0 -> DocumentMetadata("Recent.PDF", null, 1)
                    1 -> DocumentMetadata("No extension", " \tAPPLICATION/PDF ; charset=utf-8", 1)
                    2 -> DocumentMetadata("Preview.\u212Aey", "application/octet-stream", 1)
                    3 -> DocumentMetadata("Misnamed.png", "application/pdf", 1)
                    4 -> DocumentMetadata("Historical.PDF", "text/plain", 1)
                    else -> DocumentMetadata("Recent-$index.pdf", "application/pdf", 1)
                }
                val cacheKey = DocumentPreviews.key(hash, metadata.mimeType)
                if (cacheKey.isNotEmpty()) DocumentPreviews.write(folder, File(folder, "$cacheKey.png"), source, fontDependency = PreviewFontDependency.NONE)
                fixture.store.open(hash, metadata.copy(sourceUri = Uri.fromFile(available).toString()))
            }
        } finally { source.recycle() }
        // More than one candidate batch: removed images with misleading document names.
        val removed = (101..240).map { it.toString(16).padStart(64, '0') }
        removed.forEachIndexed { index, hash ->
            fixture.store.open(hash, DocumentMetadata("Removed-$index.pdf", "image/png", 1))
        }
        SQLiteDatabase.openDatabase(fixture.context.getDatabasePath("documents.db").path, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
            // Legacy timestamps may tie: the hash anchor must neither skip nor repeat rows.
            database.execSQL("UPDATE documents SET opened=(SELECT MAX(opened) FROM documents) WHERE mime='image/png'")
        }
        val preserved = fixture.store.get(removed.first())
        assertEquals(50, fixture.store.recent().size)
        assertTrue(fixture.store.recent().all { it.metadata.mimeType == "image/png" })
        assertEquals(hashes.takeLast(6).reversed(), fixture.store.recentDocuments(6).map { it.hash })
        fixture.launch(width = 0, onCreate = { it.setAppearance(ThemeSettings(ReadingMode.ORIGINAL)) })
        fixture.await { it.recentDocuments.map { row -> row.hash }.toSet() == hashes.toSet() }
        assertEquals((hashes.size + removed.size).toLong(), fixture.store.count())
        assertEquals(preserved, fixture.store.get(removed.first()))
        fixture.act { reader ->
            reader.setRecentPreviewsVisible(reader.recentDocuments.filter { it.hash in allowed }, allowed.toList())
            hashes.forEach(reader::requestRecentPreview)
        }
        fixture.await { it.recentPreviews.keys == allowed }
        var published = emptyMap<String, Bitmap>()
        fixture.act { reader ->
            published = reader.recentPreviews
            hashes.forEachIndexed { index, hash ->
                if (hash in allowed) {
                    val image = checkNotNull(published[hash])
                    assertFalse(image.isRecycled)
                    assertEquals(Color.rgb(index * 7 % 256, index * 11 % 256, index * 17 % 256), image.getPixel(0, 0))
                }
            }
        }
        val lateHash = "f".repeat(64)
        fixture.act { reader ->
            // A completed old-document save can arrive after that hash leaves Home's allowed set.
            val field = ReaderModel::class.java.getDeclaredField("previews\$delegate").apply { isAccessible = true }
            ((field.get(reader) as Lazy<*>).value as DocumentPreviews).saveText(DocumentPreviews.key(lateHash, "application/pdf"), "Late former document", fontDependency = PreviewFontDependency.NONE)
        }
        val drained = java.util.concurrent.CountDownLatch(1)
        DocumentPreviews({ File(fixture.context.root, "preview-barrier") }) { _, image, _ ->
            image.recycle(); drained.countDown()
        }.use { barrier ->
            barrier.saveText(DocumentPreviews.key("e".repeat(64), "text/plain"), "Worker barrier", fontDependency = PreviewFontDependency.NONE)
            assertTrue("The late preview worker must finish", drained.await(5, TimeUnit.SECONDS))
        }
        assertTrue("The late result must pass through the actual cache worker", File(folder, "${DocumentPreviews.key(lateHash, "application/pdf")}.png").isFile)
        fixture.act { reader ->
            assertEquals("An unrelated result must not evict Home previews", allowed, reader.recentPreviews.keys)
            val field = ReaderModel::class.java.getDeclaredField("previews\$delegate").apply { isAccessible = true }
            val cache = (field.get(reader) as Lazy<*>).value as DocumentPreviews
            assertNotNull("The drained outside-window request is warm before this admission check", cache.cached(DocumentPreviews.key(hashes[5], "application/pdf")))
            hashes.forEach(reader::requestRecentPreview)
            assertEquals("Warm requests outside the painted window stay cache-only", allowed, reader.recentPreviews.keys)
            published.forEach { (hash, image) ->
                assertSame(image, reader.recentPreviews[hash])
                assertFalse("Published thumbnails remain usable", image.isRecycled)
            }
        }
    }

    @Test fun foregroundReplaysOnlyPaintedRecentDemandIncludingCurrentWithoutHistory() {
        for (storedRow in listOf(false, true)) Fixture().use { fixture ->
            val file = File(fixture.context.root, "foreground-cover.pdf").also { writeReaderPdf(it) }
            fixture.launch(width = 0, onCreate = { it.setAppearance(ThemeSettings(ReadingMode.ORIGINAL)) })
            fixture.await { it.compoundSettingsReady }
            fixture.act { it.open(Uri.fromFile(file)) }
            fixture.await { it.info != null && !it.loading && it.documentHash != null }
            val hash = requireNotNull(fixture.reader.documentHash)
            fixture.await { it.recentDocuments.any { row -> row.hash == hash } }
            val folder = File(fixture.context.cacheDir, DocumentPreviews.RECENT_CACHE_DIRECTORY).apply { mkdirs() }
            val cover = File(folder, "${DocumentPreviews.key(hash, "application/pdf")}.png")
            val source = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
            try { DocumentPreviews.write(folder, cover, source, fontDependency = PreviewFontDependency.NONE) } finally { source.recycle() }
            val original = cover.readBytes()
            fun awaitPreviewWorker() {
                val drained = java.util.concurrent.CountDownLatch(1)
                DocumentPreviews({ File(fixture.context.root, "foreground-preview-barrier") }) { _, image, _ ->
                    image.recycle(); drained.countDown()
                }.use { barrier ->
                    barrier.saveText(DocumentPreviews.key("e".repeat(64), "text/plain"), "Barrier", fontDependency = PreviewFontDependency.NONE)
                    assertTrue("The shared preview worker must finish", drained.await(5, TimeUnit.SECONDS))
                }
            }
            fun drainPreviews() {
                awaitPreviewWorker()
                fixture.act { /* Drain preceding main-thread publications too. */ }
            }
            fun coldCover() {
                fixture.act { reader ->
                    val field = ReaderModel::class.java.getDeclaredField("previews\$delegate").apply { isAccessible = true }
                    val cache = (field.get(reader) as Lazy<*>).value as DocumentPreviews
                    val memory = DocumentPreviews::class.java.getDeclaredField("memory").apply { isAccessible = true }
                    (memory.get(cache) as PreviewMemory).onLowMemory()
                }
                assertTrue(cover.setLastModified(1_000L))
            }
            fixture.act { reader ->
                assertTrue(reader.readerVisible)
                reader.setRecentPreviewsVisible(emptyList(), emptyList()) // Retained Home is inactive.
                reader.setAppVisible(false)
            }
            drainPreviews(); coldCover()
            fixture.act { it.setAppVisible(true) }
            drainPreviews()
            fixture.act { reader ->
                assertTrue("Resuming an open reader must not publish hidden Home covers", reader.recentPreviews.isEmpty())
                assertTrue(reader.readerVisible)
            }
            assertEquals("No hidden cover read/decode may touch the original", 1_000L, cover.lastModified())
            assertArrayEquals(original, cover.readBytes())

            // Home can paint a current card even when no StoredDocument accompanies that card.
            fixture.act { reader ->
                reader.showReader(false)
                val documents = if (storedRow) reader.recentDocuments.filter { it.hash == hash } else emptyList()
                reader.setRecentPreviewsVisible(documents, listOf(hash))
                reader.requestRecentPreview(hash)
            }
            drainPreviews()
            fixture.await { it.recentPreviews[hash]?.getPixel(0, 0) == Color.MAGENTA }
            fixture.act { it.setAppVisible(false) }
            coldCover()
            fixture.act { it.setAppVisible(true) }
            drainPreviews()
            fixture.await { it.recentPreviews[hash]?.getPixel(0, 0) == Color.MAGENTA }
            assertTrue("Actually painted Home demand recovers the cold original", cover.lastModified() > 1_000L)
            assertArrayEquals(original, cover.readBytes())

            lateinit var warm: Bitmap
            fixture.act { reader -> warm = requireNotNull(reader.recentPreviews[hash]); reader.setAppVisible(false) }
            assertTrue(cover.setLastModified(1_000L))
            fixture.act { it.setAppVisible(true) }
            drainPreviews()
            fixture.act { assertSame("Warm foreground recovery preserves the published cover", warm, it.recentPreviews[hash]) }
            assertEquals("Warm return must not reread the original", 1_000L, cover.lastModified())

            // Hold Main until the worker has decoded and queued its callback, then retire Home.
            // Cancellation at the worker gate alone cannot reject this already-posted callback.
            fixture.act { it.setAppVisible(false) }
            coldCover()
            fixture.act { reader ->
                reader.setAppVisible(true)
                awaitPreviewWorker()
                assertTrue("The worker completed the requested cold load", cover.lastModified() > 1_000L)
                assertTrue("Its Main publication is still queued behind this action", reader.recentPreviews.isEmpty())
                reader.setRecentPreviewsVisible(emptyList(), emptyList())
                reader.showReader(true)
            }
            fixture.act { assertTrue("A queued publication must recheck the retired painted demand", it.recentPreviews.isEmpty()) }
            assertArrayEquals(original, cover.readBytes())
            fixture.act { reader ->
                reader.showReader(false)
                val documents = if (storedRow) reader.recentDocuments.filter { it.hash == hash } else emptyList()
                reader.setRecentPreviewsVisible(documents, listOf(hash))
                reader.requestRecentPreview(hash)
            }
            drainPreviews()
            fixture.await { it.recentPreviews[hash]?.getPixel(0, 0) == Color.MAGENTA }

            // An actual Home exit replaces the retained viewport; a later resume stays quiet.
            fixture.act { reader ->
                reader.setRecentPreviewsVisible(emptyList(), emptyList())
                reader.showReader(true)
                reader.setAppVisible(false)
            }
            coldCover()
            fixture.act { it.setAppVisible(true) }
            drainPreviews()
            fixture.act { assertTrue(it.recentPreviews.isEmpty()) }
            assertEquals(1_000L, cover.lastModified())
        }
    }

    @Test fun pagesWaitForARealViewportWidthBeforeRendering() = Fixture().use { fixture ->
        val file = File(fixture.context.root, "measured.pdf").also { writeReaderPdf(it) }
        fixture.launch(width = 0)
        fixture.act { it.open(Uri.fromFile(file)) }
        fixture.await { it.info != null && !it.loading }
        fixture.act {
            assertFalse("Opening must not render an assumed page width", it.pageLoading)
            assertNull(it.bitmap)
            it.setRenderWidth(0)
            assertFalse(it.pageLoading)
            assertNull(it.bitmap)
            it.setRenderWidth(1190)
        }
        fixture.await { !it.pageLoading && it.bitmap?.width == 1190 }
        fixture.act {
            val image = it.bitmap
            it.setRenderWidth(0)
            assertSame("Transient zero-size layout must not restart rendering", image, it.bitmap)
            assertFalse(it.pageLoading)
        }
    }

    @Test fun equivalentViewportWidthsKeepTheRenderedPage() = Fixture().use { fixture ->
        fun rendering(reader: ReaderModel): Boolean {
            val field = ReaderModel::class.java.getDeclaredField("rendering").apply { isAccessible = true }
            val task = requireNotNull(field.get(reader))
            val job = task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as? Job
            return job?.isActive == true
        }
        val file = File(fixture.context.root, "viewport.pdf").also { writeReaderPdf(it) }
        fixture.launch()
        fixture.act { it.open(Uri.fromFile(file)) }
        fixture.await { !it.loading && !it.pageLoading && it.bitmap != null }
        var originalPage: android.graphics.Bitmap? = null
        fixture.act { reader ->
            originalPage = checkNotNull(reader.bitmap)
            assertEquals(720, originalPage!!.width)
            for (width in listOf(0, 320, 600, 640, 719, 720)) {
                reader.setRenderWidth(width)
                assertFalse("Equivalent output sizes must not restart rendering", reader.pageLoading)
                assertSame("Narrow layout changes must reuse the published page", originalPage, reader.bitmap)
            }
            reader.setRenderWidth(960)
            assertSame("The usable page stays visible while its upgrade renders", originalPage, reader.bitmap)
            assertFalse("An upgrade must not show a missing-page loader", reader.pageLoading)
            assertTrue("A materially larger effective width must start an upgrade", rendering(reader))
        }
        fixture.await { !rendering(it) && !it.pageLoading && it.bitmap?.width == 960 }
        var largerPage: android.graphics.Bitmap? = null
        fixture.act { reader ->
            assertNotSame(originalPage, reader.bitmap)
            largerPage = reader.bitmap
            reader.setRenderWidth(960)
            assertFalse(reader.pageLoading)
            assertSame(largerPage, reader.bitmap)
            reader.setRenderWidth(640)
            assertSame("Shrinking keeps the sharper published page", largerPage, reader.bitmap)
            assertFalse(reader.pageLoading)
            assertFalse("Shrinking must not schedule a redundant downsample", rendering(reader))
        }
        fixture.act { reader ->
            reader.setRenderWidth(600)
            assertFalse(reader.pageLoading)
            assertSame(largerPage, reader.bitmap)
            assertFalse(rendering(reader))
            assertFalse("The old page remains valid while Compose can retain it", requireNotNull(originalPage).isRecycled)
            assertFalse(requireNotNull(largerPage).isRecycled)
        }
    }

    @Test fun rejectedPlainTextNameCannotRetryTheSameOpen() = Fixture().use { fixture ->
        val input = File(fixture.context.root, "excluded.txt").apply { writeText("Plain text fixture") }
        val uri = Uri.fromFile(input)
        fixture.launch()
        fixture.act { it.open(uri) }
        fixture.await(allowError = true) { !it.loading && it.error != null }
        fixture.act { reader ->
            assertEquals("This file type is not supported.", reader.error)
            assertEquals(uri, reader.source)
            assertNull(reader.info)
            assertFalse(reader.canRetryOpening)
            val identity = reader.documentId
            reader.retryOpening()
            assertEquals(identity, reader.documentId)
            assertFalse(reader.loading)
            assertEquals("This file type is not supported.", reader.error)
        }
        assertEquals("Plain text fixture", input.readText())
    }

    @Test fun rejectedLastLocationKeepsHashBackedOpenRetryable() = Fixture().use { fixture ->
        fixture.store.saveCopySettings(CopySettings(enabled = false))
        val book = "<FictionBook><body><section><p>Saved source</p></section></body></FictionBook>"
        val original = File(fixture.context.root, "saved.fb2").apply { writeText(book) }
        val originalUri = Uri.fromFile(original)
        val fallback = File(fixture.context.root, "excluded.txt").apply { writeText("Excluded fallback") }
        val fallbackUri = Uri.fromFile(fallback)
        fixture.launch()
        fixture.act { it.open(originalUri) }
        fixture.await { !it.loading && it.info != null && it.documentHash != null }
        var hash = ""
        fixture.act { hash = requireNotNull(it.documentHash) }
        assertEquals(originalUri.toString(), fixture.store.get(hash)?.metadata?.sourceUri)
        assertTrue(original.delete())
        fixture.act { it.reopenDocument(hash, fallbackUri) }
        fixture.await(allowError = true) { !it.loading && it.error != null }
        fixture.act {
            assertEquals("This file type is not supported.", it.error)
            assertTrue(it.canRetryOpening)
        }
        original.writeText(book)
        fixture.act { it.retryOpening() }
        fixture.await { !it.loading && it.info != null && it.documentHash == hash }
        assertEquals(originalUri.toString(), fixture.store.get(hash)?.metadata?.sourceUri)
    }

    @Test fun renamedSourceRestoresAllStateAndOldCallbacksCannotChangeTheNewHash() = Fixture().use { fixture ->
        val first = File(fixture.context.root, "first.fb2")
        val renamed = File(fixture.context.root, "renamed.fb2")
        val other = File(fixture.context.root, "other.fb2")
        val token = UUID.randomUUID().toString()
        val contents = "<FictionBook><body><section><p>" + (0 until 320).joinToString("\n") { "$token line $it" } + "</p></section></body></FictionBook>"
        other.writeText("<FictionBook><body><section><p>Different document $token</p></section></body></FictionBook>")
        val appearance = ThemeSettings(ReadingMode.SEPIA, ImageTreatment.RECOLOR)
        val viewport = ViewportState(2.5f, .25f, .75f, 3)
        val position = TextPosition(2500, .35f)
        fixture.launch()
        fixture.act { reader ->
            reader.open(Uri.fromFile(first))
            val before = reader.settings
            reader.setAppearance(ThemeSettings(ReadingMode.INVERT), reader.documentId)
            assertTrue(reader.loading)
            assertEquals("Appearance cannot change before saved state is restored", before, reader.settings)
        }
        fixture.await(allowError = true) { !it.loading && it.error != null }
        lateinit var oldRetry: () -> Unit
        lateinit var retryMessage: String
        lateinit var oldCancel: () -> Unit
        fixture.act { reader ->
            val identity = reader.documentId
            retryMessage = requireNotNull(reader.error)
            oldRetry = { reader.retryOpening(identity, retryMessage) }
            assertNull(reader.info)
            reader.showError("Replacement opening error")
            oldRetry()
            assertEquals("An old Retry must preserve a different error in the same document", identity, reader.documentId)
            assertFalse(reader.loading)
            assertEquals("Replacement opening error", reader.error)
            reader.showError(retryMessage)
        }
        first.writeText(contents)
        first.copyTo(renamed)
        fixture.act { reader ->
            oldRetry()
            assertTrue("The current error's Retry must reopen its source", reader.loading)
            val identity = reader.documentId
            oldCancel = { reader.cancelLoading(identity) }
        }
        fixture.await { it.currentTitle == "first.fb2" && !it.loading && !it.pageLoading && it.bitmap != null }
        fixture.act { assertFalse(it.textMode); it.setTextMode(true) }
        fixture.await { it.text != null && !it.textLoading }
        fixture.act { reader ->
            val identity = reader.documentId
            oldCancel()
            assertEquals(identity, reader.documentId)
            assertTrue("A queued Cancel after readiness must not navigate Home", reader.readerVisible)
            assertFalse(reader.openingCancelled)
        }
        var hash: String? = null
        var oldIdentity = 0L
        lateinit var oldClose: () -> Boolean
        lateinit var oldErrorDismiss: () -> Unit
        fixture.act {
            assertTrue(it.info!!.reflowable)
            assertTrue("Model resolves semantic document pages on its worker", it.info!!.pageCount > 1)
            assertTrue(it.textMode)
            assertNull(it.bitmap)
            hash = it.documentHash
            oldIdentity = it.documentId
            val reader = it
            val capturedIdentity = it.documentId
            oldClose = { reader.showReader(false, capturedIdentity) }
            oldErrorDismiss = { reader.dismissError(capturedIdentity) }
            it.goToPage(1)
            it.updateViewport(viewport)
            it.updateTextPosition(position)
            it.setTextMode(true)
            it.setAppearance(appearance)
            it.flushDocumentState()
            it.open(Uri.fromFile(other))
            // Same UI action: no recomposition has disposed the previous surface yet.
            val openingIdentity = it.documentId
            assertTrue(it.loading)
            oldCancel()
            it.showError(retryMessage)
            oldRetry()
            it.dismissError()
            assertEquals("Old controls must not cancel or restart the new open", openingIdentity, it.documentId)
            assertEquals(Uri.fromFile(other), it.source)
            assertFalse(it.openingCancelled)
            assertFalse(oldClose())
            assertTrue(it.readerVisible)
            assertTrue(it.loading)
            it.showError("New opening error")
            oldErrorDismiss()
            oldRetry()
            assertEquals(openingIdentity, it.documentId)
            assertTrue(it.loading)
            assertEquals("New opening error", it.error)
            it.dismissError()
        }
        fixture.await { it.currentTitle == "other.fb2" && !it.loading }
        fixture.act {
            // A completed old transition must not mutate the new document before recomposition.
            val currentHash = it.documentHash
            assertFalse(oldClose())
            assertTrue(it.readerVisible)
            assertEquals(currentHash, it.documentHash)
            val displayedMessage = "Current document error"
            val currentIdentity = it.documentId
            val dismissDisplayedError = { it.dismissError(currentIdentity, displayedMessage) }
            it.showError(displayedMessage)
            oldErrorDismiss()
            assertEquals(displayedMessage, it.error)
            it.showError("Replacement document error")
            dismissDisplayedError()
            assertEquals("A closing dialog must preserve a different error in the same document",
                "Replacement document error", it.error)
            it.dismissError()
            assertNull(it.error)
            val state = it.viewport
            val mode = it.textMode
            val theme = it.settings
            it.updateViewport(ViewportState(7f), oldIdentity)
            it.updateTextPosition(TextPosition(9999), oldIdentity)
            it.setTextMode(!mode, oldIdentity)
            it.setAppearance(ThemeSettings(ReadingMode.INVERT), oldIdentity)
            it.goToPage(1, oldIdentity)
            assertEquals(state, it.viewport)
            assertEquals(TextPosition(), it.textPosition)
            assertEquals(mode, it.textMode)
            assertEquals(theme, it.settings)
            assertEquals(0, it.page)
            it.open(Uri.fromFile(renamed))
        }
        fixture.await { it.currentTitle == "renamed.fb2" && !it.loading && !it.pageLoading && it.bitmap != null }
        fun checkState(reader: ReaderModel) {
            assertEquals(hash, reader.documentHash)
            assertEquals("renamed.fb2", reader.currentTitle)
            assertEquals("The independent document-page anchor survives text utility use", 1, reader.page)
            assertNotNull(reader.bitmap)
            assertEquals(viewport, reader.viewport)
            assertEquals(position, reader.textPosition)
            assertFalse("Every reopen starts with document pages", reader.textMode)
            assertEquals(appearance, reader.settings)
            reader.setTextMode(true)
            assertTrue(reader.textMode)
            assertNull(reader.bitmap)
            assertEquals("Entering the text utility preserves the saved character and line fraction", position, reader.textPosition)
        }
        fixture.act(::checkState)
        fixture.await { it.text != null && !it.textLoading }
        val previous = fixture.reader
        fixture.launch(resume = true)
        fixture.await { it.documentHash == hash && !it.loading && !it.pageLoading && it.bitmap != null }
        fixture.act { assertNotSame(previous, it); checkState(it) }
        fixture.await { it.text != null && !it.textLoading }
        fixture.await { !it.storageBusy }
        fixture.act { it.clearRetainedCopies() }
        fixture.await { !it.storageBusy && it.notice == "Retained copies cleared. Reading positions were kept." }
        fixture.act { reader ->
            val displayed = requireNotNull(reader.notice)
            val dismissDisplayedNotice = { reader.dismissNotice(displayed) }
            reader.open(Uri.fromFile(renamed))
            reader.cancelLoading()
            val replacement = requireNotNull(reader.notice)
            assertNotEquals(displayed, replacement)
            dismissDisplayedNotice()
            assertEquals("A completed snackbar must preserve a newer notice", replacement, reader.notice)
            reader.dismissNotice(replacement)
            assertNull(reader.notice)
        }
    }

    @Test fun systemAppearanceFollowsTheDeviceWithoutReplacingHashBoundChoicesOrRasterizingText() = Fixture().use { fixture ->
        val first = File(fixture.context.root, "system.fb2").apply { writeText("<FictionBook><body><section><p>System appearance " + UUID.randomUUID() + "</p></section></body></FictionBook>") }
        val other = File(fixture.context.root, "chosen.fb2").apply { writeText("<FictionBook><body><section><p>Explicit appearance " + UUID.randomUUID() + "</p></section></body></FictionBook>") }
        val fresh = File(fixture.context.root, "fresh.fb2").apply { writeText("<FictionBook><body><section><p>New document " + UUID.randomUUID() + "</p></section></body></FictionBook>") }
        fun enterTextUtility(title: String) {
            fixture.await { it.currentTitle == title && !it.loading && !it.pageLoading && it.bitmap != null }
            fixture.act {
                assertFalse("Opening a document starts with pages", it.textMode)
                it.setTextMode(true)
                assertTrue(it.textMode)
            }
            fixture.await { it.text != null && !it.textLoading }
        }
        fixture.launch()
        fixture.act { it.open(Uri.fromFile(first)) }
        enterTextUtility(first.name)
        var firstHash = ""
        fixture.act {
            firstHash = requireNotNull(it.documentHash)
            assertEquals(ReadingMode.SYSTEM, it.settings.mode)
            it.setSystemDark(false)
            assertEquals(ReadingMode.ADAPTIVE_LIGHT, it.effectiveSettings.mode)
            it.updateTextPosition(TextPosition(8, .25f))
            it.setSystemDark(true)
            assertEquals(ReadingMode.ADAPTIVE, it.effectiveSettings.mode)
            assertEquals(ReadingMode.SYSTEM, it.settings.mode)
            assertEquals(TextPosition(8, .25f), it.textPosition)
            assertNull(it.bitmap)
            assertFalse(it.pageLoading)
            it.flushDocumentState()
        }
        fixture.stateBarrier()
        assertEquals(ReadingMode.SYSTEM, fixture.store.get(firstHash)!!.state.appearance.mode)
        fixture.act { it.open(Uri.fromFile(other)) }
        enterTextUtility(other.name)
        fixture.act { it.setAppearance(ThemeSettings(ReadingMode.SEPIA)); it.open(Uri.fromFile(first)) }
        enterTextUtility(first.name)
        fixture.act {
            assertEquals("One document’s Sepia choice must not affect another hash", ReadingMode.SYSTEM, it.settings.mode)
            assertEquals(TextPosition(8, .25f), it.textPosition)
            it.open(Uri.fromFile(other))
        }
        enterTextUtility(other.name)
        fixture.act {
            it.setSystemDark(false)
            assertEquals(ReadingMode.SEPIA, it.effectiveSettings.mode)
            assertNull(it.bitmap)
            it.open(Uri.fromFile(fresh))
        }
        enterTextUtility(fresh.name)
        fixture.act {
            assertEquals("A per-document choice must not become the default for new hashes", ReadingMode.SYSTEM, it.settings.mode)
            assertEquals(ReadingMode.ADAPTIVE_LIGHT, it.effectiveSettings.mode)
            assertNull(it.bitmap)
        }
    }

    @Test fun coldLaunchResumesTheLastDocumentButExplicitHomeStaysHome() = Fixture().use { fixture ->
        val file = File(fixture.context.root, "resume.fb2").apply { writeText("<FictionBook><body><section><p>Recoverable fixture " + UUID.randomUUID() + "</p></section></body></FictionBook>") }
        var hash: String? = null
        val viewport = ViewportState(2f, .3f, .6f, 1)
        fixture.store.saveCopySettings(CopySettings(enabled = false, maxCount = 7))
        fixture.launch { reader ->
            // Startup cannot publish on main until this explicit same-value choice finishes.
            assertEquals(CopySettings(), reader.copySettings)
            reader.updateCopySettings(CopySettings())
        }
        fixture.stateBarrier()
        fixture.act { assertEquals("Startup must preserve the latest storage choice", CopySettings(), it.copySettings) }
        assertEquals("The explicit defaults must also be durable", CopySettings(), fixture.store.copySettings())
        fixture.act { it.open(Uri.fromFile(file)) }
        fixture.await { it.currentTitle == file.name && it.info != null && !it.loading && it.info!!.pageCount > 0 }
        fixture.act { hash = it.documentHash; it.updateViewport(viewport); it.flushDocumentState() }
        fixture.launch(resume = true)
        fixture.await { it.documentHash == hash && it.info != null && !it.loading && it.info!!.pageCount > 0 }
        fixture.act { assertTrue(it.readerVisible); assertEquals(viewport, it.viewport) }
        fixture.launch { reader ->
            reader.restoreLastDocument()
            reader.cancelAutomaticResume() // A deliberate Home tab click wins before startup publishes.
        }
        fixture.await { !it.restoringLastDocument && it.recentDocuments.any { saved -> saved.hash == hash } }
        fixture.act {
            assertFalse("A tab choice must prevent automatic navigation", it.readerVisible)
            assertNull(it.info); assertFalse(it.loading)
            it.reopenDocument(requireNotNull(hash))
        }
        fixture.await { it.documentHash == hash && it.info != null && !it.loading && it.info!!.pageCount > 0 }
        fixture.act { assertTrue(it.readerVisible); assertEquals(viewport, it.viewport); it.showReader(false) }
        fixture.launch(resume = true)
        fixture.await { !it.restoringLastDocument && it.recentDocuments.any { saved -> saved.hash == hash } }
        fixture.act {
            assertFalse(it.readerVisible)
            assertNull(it.info)
            assertFalse(it.loading)
            it.reopenDocument(requireNotNull(hash))
        }
        fixture.await { it.documentHash == hash && it.info != null && !it.loading && it.info!!.pageCount > 0 }
        fixture.act { assertTrue(it.readerVisible); assertEquals(viewport, it.viewport) }
    }

    @Test fun libraryReopenValidatesCurrentBytesEvenForTheRetainedHash() = Fixture().use { fixture ->
        val body = "<FictionBook><body><section><p>Library alias " + UUID.randomUUID() + "\n" + "Reading position\n".repeat(100) + "</p></section></body></FictionBook>"
        val first = File(fixture.context.root, "a.fb2").apply { writeText(body) }
        val second = File(fixture.context.root, "b.fb2").also { first.copyTo(it) }
        val pose = ViewportState(3f, .3f, .7f, 1)
        val position = TextPosition(90, .4f)
        fixture.launch(width = 0)
        fixture.act { it.open(Uri.fromFile(second)) }
        fixture.await { it.currentTitle == second.name && it.info != null && !it.loading && it.info!!.pageCount > 0 }
        var hash = ""
        fixture.act {
            hash = requireNotNull(it.documentHash)
            it.updateViewport(pose); it.updateTextPosition(position); it.flushDocumentState()
            it.open(Uri.fromFile(first))
        }
        fixture.await { it.currentTitle == first.name && it.info != null && !it.loading && it.info!!.pageCount > 0 }
        fixture.stateBarrier()
        val row = LibraryCatalog(fixture.context).use { requireNotNull(it.location(Uri.fromFile(second).toString())) }
        assertEquals(hash, row.hash)
        var identity = 0L
        fixture.act {
            identity = it.documentId
            it.showReader(false); it.openLibraryDocument(row)
        }
        fixture.await { it.currentTitle == second.name && it.info != null && !it.loading && it.info!!.pageCount > 0 }
        fixture.act {
            assertTrue("A Library alias is a fresh open, even with the same hash", it.documentId > identity)
            assertEquals(Uri.fromFile(second), it.source); assertEquals(hash, it.documentHash)
            assertEquals(pose, it.viewport); assertEquals(position, it.textPosition)
            identity = it.documentId
            it.showReader(false)
        }
        fixture.stateBarrier()
        val saved = requireNotNull(fixture.store.get(hash)).state
        second.writeText(body.replaceFirst("Library", "Changed"))
        assertEquals("The replacement keeps the same byte count", first.length(), second.length())
        val changedHash = MessageDigest.getInstance("SHA-256").digest(second.readBytes()).toHexString()
        assertNotEquals(hash, changedHash)
        fixture.act {
            it.showReader(true)
            assertEquals("Explicit Resume keeps the retained snapshot", identity, it.documentId)
            assertEquals(hash, it.documentHash); assertEquals(pose, it.viewport)
            it.showReader(false); it.openLibraryDocument(row)
        }
        fixture.await { it.documentHash == changedHash && it.info != null && !it.loading && it.info!!.pageCount > 0 }
        fixture.act {
            assertTrue(it.documentId > identity); assertEquals(Uri.fromFile(second), it.source)
            assertEquals(ViewportState(), it.viewport); assertEquals(TextPosition(), it.textPosition)
        }
        fixture.stateBarrier()
        assertEquals("Changed bytes cannot overwrite the previous hash state", saved, fixture.store.get(hash)!!.state)
        LibraryCatalog(fixture.context).use {
            assertEquals(changedHash, it.location(Uri.fromFile(second).toString())?.hash)
            assertEquals(hash, it.location(Uri.fromFile(first).toString())?.hash)
        }
        assertEquals("Local aliases must not create retained copies", 0, fixture.sources.status(fixture.store.copySettings()).count)
    }

    @Test fun recentReopenUsesOnlyAnIndexedAliasWhoseCurrentBytesMatch() {
        for (changed in listOf(false, true)) Fixture().use { fixture ->
            val body = "<FictionBook><body><section><p>Alias recovery " + UUID.randomUUID() + "\n" + "Reading position\n".repeat(100) + "</p></section></body></FictionBook>"
            val first = File(fixture.context.root, "a.fb2").apply { writeText(body) }
            val second = File(fixture.context.root, "b.fb2").also { first.copyTo(it) }
            val pose = ViewportState(3f, .3f, .7f, 1)
            val position = TextPosition(90, .4f)
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(first)) }
            fixture.await { it.currentTitle == first.name && it.info != null && !it.loading && it.info!!.pageCount > 0 }
            var hash = ""
            fixture.act {
                hash = requireNotNull(it.documentHash)
                it.updateViewport(pose); it.updateTextPosition(position)
                it.flushDocumentState(); it.open(Uri.fromFile(second))
            }
            fixture.await { it.currentTitle == second.name && it.info != null && !it.loading && it.info!!.pageCount > 0 }
            fixture.act { assertEquals(pose, it.viewport); assertEquals(position, it.textPosition) }
            fixture.stateBarrier()
            val saved = requireNotNull(fixture.store.get(hash))
            assertEquals(Uri.fromFile(second).toString(), saved.metadata.sourceUri)
            LibraryCatalog(fixture.context).use { catalog ->
                assertEquals(setOf(Uri.fromFile(first).toString(), Uri.fromFile(second).toString()), catalog.locationsForHash(hash).toSet())
            }
            assertTrue(second.delete())
            if (changed) {
                first.writeText(body.replaceFirst("Alias", "Other"))
                assertEquals("Same-size stale aliases still require full hash verification", saved.metadata.sizeBytes, first.length())
            }
            fixture.launch(width = 0)
            fixture.act { it.reopenDocument(hash) }
            if (changed) {
                fixture.await(allowError = true) { !it.loading && it.error != null }
                fixture.act { assertNull(it.documentHash); assertNull(it.info) }
                assertEquals("Rejected aliases cannot overwrite the requested hash state", saved.state, fixture.store.get(hash)!!.state)
            } else {
                fixture.await { it.documentHash == hash && it.info != null && !it.loading && it.info!!.pageCount > 0 }
                fixture.act {
                    assertEquals(Uri.fromFile(first), it.source)
                    assertEquals(pose, it.viewport); assertEquals(position, it.textPosition)
                }
                fixture.stateBarrier()
                assertEquals(Uri.fromFile(first).toString(), fixture.store.get(hash)!!.metadata.sourceUri)
            }
            assertEquals("Recovering an original alias must not retain a duplicate", 0, fixture.sources.status(fixture.store.copySettings()).count)
        }
    }

    @Test fun coldResumeRequiresARecoverableReferenceAndPreservesAnOlderAlias() = Fixture().use { fixture ->
        fixture.store.saveCopySettings(CopySettings(enabled = false))
        val text = "<FictionBook><body><section><p>Unretained shared document " + UUID.randomUUID() + "</p></section></body></FictionBook>"
        fixture.launch()
        val shared = TransientDocument(text, "Shared.fb2")
        try {
        fixture.act { it.open(shared.uri) }
        fixture.await { it.info != null && !it.loading && it.info!!.pageCount > 0 && !it.storageBusy }
        var hash = ""
        fixture.act { hash = requireNotNull(it.documentHash); it.showReader(false); it.showReader(true) }
        assertNull(fixture.activeHash())
        val stored = requireNotNull(fixture.store.get(hash))
        assertNull(stored.metadata.sourceUri)
        assertNull(stored.metadata.importUri)
        fixture.launch(resume = true)
        fixture.await { !it.restoringLastDocument && !it.storageBusy }
        fixture.act { assertFalse(it.readerVisible); assertNull(it.info); assertNull(it.error) }

        val alias = File(fixture.context.root, "recoverable-alias.fb2").apply { writeText(text) }
        fixture.act { it.open(Uri.fromFile(alias)) }
        fixture.await { it.documentHash == hash && it.info != null && !it.loading && it.info!!.pageCount > 0 && !it.storageBusy }
        val viewport = ViewportState(2f, .25f, .75f, 2)
        fixture.act { it.updateViewport(viewport); it.flushDocumentState(); it.open(shared.uri) }
        fixture.await { it.currentTitle == "Shared.fb2" && it.info != null && !it.loading && it.info!!.pageCount > 0 && !it.storageBusy }
        fixture.act { assertEquals(viewport, it.viewport) }
        assertEquals(Uri.fromFile(alias).toString(), fixture.store.get(hash)!!.metadata.sourceUri)
        assertEquals(hash, fixture.activeHash())
        fixture.launch(resume = true)
        fixture.await { it.documentHash == hash && it.info != null && !it.loading && it.info!!.pageCount > 0 }
        fixture.act { assertEquals(viewport, it.viewport); assertTrue(it.readerVisible) }
        } finally { shared.close() }
    }

    @Test fun failedReferenceCleanupKeepsItsWarningAndDoesNotResumeADeletedCopy() = Fixture().use { fixture ->
        val retainedBody = "Retained-only fixture " + UUID.randomUUID()
        val retainedText = "<FictionBook><body><section><p>$retainedBody</p></section></body></FictionBook>"
        val (hash, imported) = fixture.retained(retainedText)
        val original = File(fixture.context.root, "original.fb2").apply { writeText("<FictionBook><body><section><p>Original remains " + UUID.randomUUID() + "</p></section></body></FictionBook>") }
        val (aliasHash, aliasImport) = fixture.retained(original.readText(), original)
        fixture.launch()
        fixture.act { it.reopenDocument(hash) }
        fixture.await { it.documentHash == hash && it.bitmap != null && !it.pageLoading && !it.storageBusy }
        assertEquals(hash, fixture.activeHash())
        LibraryCatalog(fixture.context).use { catalog ->
            assertEquals("Opening a proven retained copy must publish its hash-bound Library entry",
                hash, requireNotNull(catalog.location(imported.toString())).hash)
        }
        val databasePath = fixture.context.getDatabasePath("documents.db").path
        SQLiteDatabase.openDatabase(databasePath, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
            database.execSQL("CREATE TRIGGER block_import_clear BEFORE UPDATE OF import_uri ON documents " +
                "WHEN OLD.import_uri IS NOT NULL AND NEW.import_uri IS NULL BEGIN SELECT RAISE(ABORT,'fixture import clear blocked'); END")
        }
        fixture.act { it.clearRetainedCopies() }
        fixture.await { !it.storageBusy && it.copyUsageCount == 0 }
        fixture.act {
            assertEquals("Saved copies could not be refreshed.", it.storageWarning)
            assertNotNull(it.info)
            assertNotNull(it.bitmap)
            assertFalse(it.textMode)
            it.showReader(false)
            it.showReader(true)
            it.loadText()
        }
        fixture.await { it.text != null }
        fixture.act { assertEquals(retainedBody, it.text) }
        assertNull(fixture.activeHash())
        assertEquals(imported.toString(), fixture.store.get(hash)!!.metadata.importUri)
        assertEquals(aliasImport.toString(), fixture.store.get(aliasHash)!!.metadata.importUri)
        assertEquals(2, fixture.sources.pendingEvictions().size)
        assertFalse(File(requireNotNull(imported.path)).exists())
        assertFalse(File(requireNotNull(aliasImport.path)).exists())

        // A surviving original reference stays eligible despite its copy's delayed invalidation.
        fixture.act { it.reopenDocument(aliasHash) }
        fixture.await { it.documentHash == aliasHash && it.info != null && !it.loading && it.info!!.pageCount > 0 && !it.storageBusy }
        assertEquals(aliasHash, fixture.activeHash())
        SQLiteDatabase.openDatabase(databasePath, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("DROP TRIGGER block_import_clear")
        }
        fixture.act { reader ->
            val field = ReaderModel::class.java.getDeclaredField("library").apply { isAccessible = true }
            (field.get(reader) as ReaderLibrary).close()
            reader.refreshStorageUsage()
        }
        fixture.await { !it.storageBusy }
        fixture.act { assertEquals("Saved copies could not be refreshed.", it.storageWarning) }
        assertEquals("Closed library cleanup must leave durable receipts for retry", 2, fixture.sources.pendingEvictions().size)
        fixture.launch()
        fixture.await { !it.storageBusy && it.storageWarning == null && it.recentDocuments.any { saved -> saved.hash == aliasHash } }
        assertTrue(fixture.sources.pendingEvictions().isEmpty())
        LibraryCatalog(fixture.context).use { catalog ->
            assertNull("A removed copy must not remain as a Library card", catalog.location(imported.toString()))
            assertNull(catalog.location(aliasImport.toString()))
        }
        assertNull(fixture.store.get(hash)!!.metadata.importUri)
        assertNull(fixture.store.get(aliasHash)!!.metadata.importUri)
        assertEquals(aliasHash, fixture.activeHash())

        // Simulate death before an obsolete active marker could be cleared.
        assertTrue(fixture.context.getSharedPreferences("reader", 0).edit().putString("activeDocument", hash).commit())
        fixture.launch(resume = true)
        fixture.await { !it.restoringLastDocument && !it.storageBusy }
        fixture.act { assertFalse(it.readerVisible); assertNull(it.info); assertNull(it.error) }
        assertNull(fixture.activeHash())

        // Copy publication can precede the matching metadata update after a process restart.
        val (replacementHash, replacement) = fixture.retained(retainedText, publishState = false)
        assertEquals(hash, replacementHash)
        assertNull(fixture.store.get(hash)!!.metadata.importUri)
        assertTrue(fixture.context.getSharedPreferences("reader", 0).edit().putString("activeDocument", hash).commit())
        fixture.launch(resume = true)
        fixture.await { it.documentHash == hash && it.info != null && !it.loading && it.info!!.pageCount > 0 }
        fixture.act { assertEquals(replacement, it.source); assertTrue(it.readerVisible) }
        assertEquals(replacement.toString(), fixture.store.get(hash)!!.metadata.importUri)
        assertEquals(hash, fixture.activeHash())
    }

    @Test fun reopenedPasswordChallengeSurvivesMissingFallbackAndRetriesTheSameDocument() {
        assumeTrue(Build.VERSION.SDK_INT >= 35)
        Fixture().use { fixture ->
            val file = File(fixture.context.root, "locked.pdf")
            instrumentation.context.assets.open("encrypted.pdf").use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
            fixture.store.open(hash, DocumentMetadata("locked.pdf", "application/pdf", file.length(),
                Uri.fromFile(File(fixture.context.root, "missing.pdf")).toString(), Uri.fromFile(file).toString()))
            fixture.launch()
            fixture.act { it.reopenDocument(hash) }
            fixture.await(allowError = true) { !it.loading && it.error.orEmpty().contains("password") }
            var challenge = 0L
            fixture.act {
                assertNull(it.source)
                assertTrue("A typed PDF challenge exposes password entry", it.passwordRequired)
                challenge = it.documentId
                val displayed = requireNotNull(it.error)
                val retryDisplayedPassword = { it.retryWithPassword("incorrect", challenge, displayed) }
                it.showError("No readable document was provided.")
                assertFalse("Another displayed error does not own the challenge", it.passwordRequired)
                retryDisplayedPassword()
                assertEquals("A stale password button must preserve the current request", challenge, it.documentId)
                assertFalse(it.loading)
                assertEquals("No readable document was provided.", it.error)
                it.showError(displayed)
                assertTrue("The same request can restore its actual challenge", it.passwordRequired)
                retryDisplayedPassword()
                assertTrue("The displayed challenge still accepts a password retry", it.loading)
            }
            fixture.await(allowError = true) { !it.loading && it.error.orEmpty().contains("password") }
            fixture.act {
                val current = it.documentId
                it.retryWithPassword("alldoc-test", challenge)
                assertEquals("A stale dialog must not reopen a later request", current, it.documentId)
                it.retryWithPassword("alldoc-test", current)
            }
            fixture.await { it.documentHash == hash && it.bitmap != null }
            fixture.act { assertFalse("An admitted document has no password challenge", it.passwordRequired) }
            fixture.launch(resume = true)
            fixture.await(allowError = true) { !it.loading && it.error.orEmpty().contains("password") }
            fixture.act {
                val identity = it.documentId
                it.showReader(false)
                assertFalse("Home retires the password challenge", it.passwordRequired)
                it.retryWithPassword("alldoc-test", identity)
                assertEquals("Home cancels the pending password retry", identity, it.documentId)
                it.reopenDocument(hash)
            }
            fixture.await(allowError = true) { !it.loading && it.error.orEmpty().contains("password") }
            fixture.act { it.retryWithPassword("alldoc-test") }
            fixture.await { it.documentHash == hash && it.bitmap != null }
            fixture.act { assertFalse("An admitted document has no password challenge", it.passwordRequired) }
        }
    }

    internal class ScopedContext(base: Context) : ContextWrapper(base) {
        val root = File(base.cacheDir, "reader-state-" + UUID.randomUUID()).apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, handler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).path, factory, handler)
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no-backup").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences(root.name + "-" + name, mode)
        fun clear() {
            super.deleteSharedPreferences(root.name + "-reader")
            super.deleteSharedPreferences(root.name + "-app-appearance")
            root.deleteRecursively()
        }
    }
}
