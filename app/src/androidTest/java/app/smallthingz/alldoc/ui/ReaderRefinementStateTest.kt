package app.smallthingz.alldoc.ui

import android.app.Application
import android.graphics.Bitmap
import android.os.CancellationSignal
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.engine.DocumentFontRefreshableSession
import app.smallthingz.alldoc.engine.DocumentFontReportingSession
import app.smallthingz.alldoc.engine.DocumentFontPageRenderingSession
import app.smallthingz.alldoc.engine.RenderedFontPage
import app.smallthingz.alldoc.engine.PreparedFontSession
import app.smallthingz.alldoc.fonts.DocumentFontSnapshot
import app.smallthingz.alldoc.fonts.DocumentFontReportStatus
import app.smallthingz.alldoc.fonts.DocumentFontDocumentState
import app.smallthingz.alldoc.fonts.DocumentFontObservation
import app.smallthingz.alldoc.fonts.DocumentFontFamilyMatch
import app.smallthingz.alldoc.fonts.DocumentFontFaceMatch
import app.smallthingz.alldoc.fonts.DocumentFontUsage
import app.smallthingz.alldoc.fonts.DocumentFontUsageScope
import app.smallthingz.alldoc.sources.DocumentSources
import app.smallthingz.alldoc.sources.PreparedDocument
import app.smallthingz.alldoc.state.DocumentStore
import app.smallthingz.alldoc.state.ViewportState
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.oacp.DocumentCapabilityModel
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppAppearanceStore
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.DocumentMetadata
import app.smallthingz.alldoc.state.DocumentState
import app.smallthingz.alldoc.state.DocumentViewMode
import app.smallthingz.alldoc.state.LibraryCatalog
import app.smallthingz.alldoc.state.LibraryCategory
import app.smallthingz.alldoc.state.TextPosition
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReaderRefinementStateTest {
    @Test fun legacyAppAmoledMigratesDurablyWithoutChangingDocumentsOrOtherPreferences() = ReaderPersistenceTest().Fixture().use { fixture ->
        val preferences = fixture.context.getSharedPreferences("app-appearance", Context.MODE_PRIVATE)
        assertTrue(preferences.edit().putString("theme", "AMOLED").putInt("unrelated", 17).commit())
        val readerPreferences = fixture.context.getSharedPreferences("reader", Context.MODE_PRIVATE)
        assertTrue(readerPreferences.edit().putBoolean("restoreChoice", false).commit())
        val originalPreferences = readerPreferences.all.toMap()
        val hash = "a".repeat(64)
        val originalDocument = fixture.store.open(hash, DocumentMetadata("Saved document", "application/pdf", 23),
            DocumentState(page = 7, appearance = ThemeSettings(ReadingMode.SEPIA, paperRoughness = 37)))

        assertEquals(AppTheme.DARK, AppAppearanceStore(fixture.context).read())
        assertEquals(mapOf("theme" to "DARK", "unrelated" to 17), preferences.all)
        assertEquals(AppTheme.DARK, AppAppearanceStore(fixture.context).read())
        assertEquals(AppAppearance(AppTheme.DARK), AppAppearanceStore(fixture.context).readAppearance())
        assertTrue(preferences.edit().putString("theme", "AMOLED")
            .putBoolean("paper", true).putBoolean("tint", false).commit())
        assertEquals(AppAppearance(AppTheme.DARK, paper = true, tint = false),
            AppAppearanceStore(fixture.context).readAppearance())
        assertEquals(mapOf("theme" to "DARK", "paper" to true, "tint" to false, "unrelated" to 17), preferences.all)
        assertEquals(originalPreferences, readerPreferences.all)
        assertEquals(originalDocument, fixture.store.get(hash))
    }

    @Test fun legacyMigrationFailureRestoresPreviousValueAndReportsRollbackFailure() {
        for (failedCommits in listOf(1, 2)) ReaderPersistenceTest().Fixture().use { fixture ->
            val preferences = fixture.context.getSharedPreferences("app-appearance", Context.MODE_PRIVATE)
            assertTrue(preferences.edit().putString("theme", "AMOLED").putInt("unrelated", 17).commit())
            val original = preferences.all.toMap()
            val appearance = AppAppearanceStore(failingAppearanceContext(fixture.context, failedCommits))

            val failure = assertThrows(IOException::class.java) { appearance.read() }
            assertEquals("A failed commit must restore its process-local mutation", original, preferences.all)
            assertEquals(failedCommits - 1, failure.suppressed.size)
            assertEquals("A later durable retry can complete the migration", AppTheme.DARK, appearance.read())
            assertEquals(mapOf("theme" to "DARK", "unrelated" to 17), preferences.all)
        }
    }

    @Test fun failedAppearanceWriteRestoresAnAbsentKeyAndRejectsWrongTypedValues() = ReaderPersistenceTest().Fixture().use { fixture ->
        val preferences = fixture.context.getSharedPreferences("app-appearance", Context.MODE_PRIVATE)
        assertTrue(preferences.edit().putInt("unrelated", 17).commit())
        val appearance = AppAppearanceStore(failingAppearanceContext(fixture.context, 1))
        assertThrows(IOException::class.java) { appearance.write(AppTheme.DARK) }
        assertEquals(mapOf("unrelated" to 17), preferences.all)
        val wholeAppearance = AppAppearanceStore(failingAppearanceContext(fixture.context, 1))
        assertThrows(IOException::class.java) {
            wholeAppearance.writeAppearance(AppAppearance(AppTheme.DARK, paper = true, tint = true))
        }
        assertEquals("Failed full writes must restore absent theme and flag keys", mapOf("unrelated" to 17), preferences.all)

        assertTrue(preferences.edit().putInt("theme", 42).commit())
        val original = preferences.all.toMap()
        assertThrows(ClassCastException::class.java) { appearance.read() }
        assertThrows(ClassCastException::class.java) { appearance.write(AppTheme.LIGHT) }
        assertEquals("Corrupt stored types must not be silently removed", original, preferences.all)
        for (key in listOf("paper", "tint")) {
            assertTrue(preferences.edit().remove("theme").remove("paper").remove("tint").putString(key, "wrong-type").commit())
            val corrupt = preferences.all.toMap()
            assertThrows(ClassCastException::class.java) { appearance.readAppearance() }
            assertThrows(ClassCastException::class.java) {
                appearance.writeAppearance(AppAppearance(AppTheme.LIGHT, paper = true, tint = true))
            }
            assertEquals("A corrupt flag must remain intact for recovery", corrupt, preferences.all)
        }
    }

    @Test fun failedAppearanceCohortPreservesANewerExternalFlag() = ReaderPersistenceTest().Fixture().use { fixture ->
        val preferences = fixture.context.getSharedPreferences("app-appearance", Context.MODE_PRIVATE)
        assertTrue(preferences.edit().putString("theme", "LIGHT").putBoolean("paper", false)
            .putInt("unrelated", 17).commit())
        val appearance = AppAppearanceStore(failingAppearanceContext(fixture.context, 1) {
            // Absent Tint -> attempted false -> newer true distinguishes preservation from removal.
            assertTrue(preferences.edit().putBoolean("tint", true).commit())
        })
        assertThrows(IOException::class.java) {
            appearance.writeAppearance(AppAppearance(AppTheme.DARK, paper = true, tint = false))
        }
        assertEquals(mapOf("theme" to "LIGHT", "paper" to false, "tint" to true, "unrelated" to 17), preferences.all)
        assertEquals(AppAppearance(AppTheme.LIGHT, paper = false, tint = true), appearance.readAppearance())
    }

    private fun failingAppearanceContext(context: Context, failedCommits: Int, afterFailedCommit: (() -> Unit)? = null): Context {
        val preferences = context.getSharedPreferences("app-appearance", Context.MODE_PRIVATE)
        var remainingFailures = failedCommits
        val failing = object : SharedPreferences by preferences {
            override fun edit(): SharedPreferences.Editor {
                val editor = preferences.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        editor.putString(key, value)
                        return this
                    }
                    override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                        editor.putBoolean(key, value)
                        return this
                    }
                    override fun remove(key: String?): SharedPreferences.Editor {
                        editor.remove(key)
                        return this
                    }
                    override fun commit(): Boolean {
                        // Model Android's failed commit after the process-local map has changed.
                        val committed = editor.commit()
                        if (remainingFailures > 0) {
                            remainingFailures--
                            afterFailedCommit?.invoke()
                            return false
                        }
                        return committed
                    }
                }
            }
        }
        return object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                if (name == "app-appearance") failing else super.getSharedPreferences(name, mode)
        }
    }

    @Test fun explicitSystemWinsWhileStartupReadsAreBlockedAndLaterChoicesStayOrdered() = ReaderPersistenceTest().Fixture().use { fixture ->
        val appearance = AppAppearanceStore(fixture.context)
        appearance.writeAppearance(AppAppearance(AppTheme.DARK, paper = true, tint = true))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var blocker: Future<*>? = null
        val worker = ReaderModel::class.java.getDeclaredField("StateWorker").let {
            it.isAccessible = true; it.get(null) as ExecutorService
        }
        try {
            fixture.launch(beforeCreate = {
                blocker = worker.submit { entered.countDown(); check(release.await(15, TimeUnit.SECONDS)) }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
            }) { reader ->
                assertEquals(AppTheme.SYSTEM, reader.appTheme)
                reader.updateAppTheme(AppTheme.SYSTEM)
            }
        } finally { release.countDown() }
        blocker?.get(15, TimeUnit.SECONDS)
        fixture.stateBarrier()
        fixture.act { assertEquals("Hydration must not replace an explicit same-value choice", AppTheme.SYSTEM, it.appTheme) }
        assertEquals(AppTheme.SYSTEM, appearance.read())
        assertEquals("A same-value explicit theme choice must retain untouched saved flags",
            AppAppearance(AppTheme.SYSTEM, paper = true, tint = true), appearance.readAppearance())
        val hydrated = appearance.readAppearance()
        fixture.act { assertEquals(hydrated, it.appAppearance) }
        fixture.act {
            it.updateAppAppearance(it.appAppearance.copy(paper = false))
            it.updateAppTheme(AppTheme.LIGHT)
            it.updateAppAppearance(it.appAppearance.copy(tint = false))
            it.updateAppTheme(AppTheme.DARK)
        }
        fixture.launch()
        fixture.await { it.appAppearance == AppAppearance(AppTheme.DARK, paper = false, tint = false) }
        assertEquals("Ordered mixed field writes must survive a new model", AppAppearance(AppTheme.DARK, paper = false, tint = false), appearance.readAppearance())
    }

    @Test fun failedAppearanceWritePublishesAPreservedNewerFlagWithoutAnotherUiUpdate() = ReaderPersistenceTest().Fixture().use { fixture ->
        val preferences = fixture.context.getSharedPreferences("app-appearance", Context.MODE_PRIVATE)
        assertTrue(preferences.edit().putString("theme", "LIGHT").putBoolean("paper", false)
            .putInt("unrelated", 17).commit())
        assertFalse("The attempted Tint backfill must begin absent", preferences.contains("tint"))
        val saved = AppAppearance(AppTheme.LIGHT, paper = false, tint = true)
        val expected = saved.copy(tint = false)
        val appearance = AppAppearanceStore(fixture.context)
        val failures = java.util.concurrent.atomic.AtomicInteger()
        val failing = failingAppearanceContext(fixture.context, 1) {
            // Absent -> attempted true -> externally newer false must survive conditional rollback.
            assertTrue(preferences.edit().putBoolean("tint", false).commit())
            failures.incrementAndGet()
        }
        val application = object : Application() { init { attachBaseContext(failing) } }
        val owner = ViewModelStore()
        lateinit var reader: ReaderModel
        var job: Job? = null
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                reader = ReaderModel(application, fixture.store, fixture.sources)
                reader.setRenderWidth(0)
                owner.put("reader", reader)
                job = reader.viewModelScope.coroutineContext[Job]
            }
            fixture.stateBarrier()
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                assertEquals(saved, reader.appAppearance)
                reader.updateAppTheme(AppTheme.DARK)
                assertEquals(saved.copy(theme = AppTheme.DARK), reader.appAppearance)
            }
            fixture.stateBarrier()
            assertEquals("The selected write must actually fail once", 1, failures.get())
            assertEquals(mapOf("theme" to "LIGHT", "paper" to false, "tint" to false, "unrelated" to 17), preferences.all)
            assertEquals(expected, appearance.readAppearance())
            // No later toggle or replacement may repair a stale failure publication for this assertion.
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                assertEquals("Failure recovery must publish the actual preserved snapshot", expected, reader.appAppearance)
                assertEquals(AppTheme.LIGHT, reader.appTheme)
            }
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { owner.clear() }
            runBlocking { withTimeout(15_000) { job?.join() } }
        }
    }

    @Test fun failedThemeWriteCannotBeResurrectedByALaterQueuedPaperToggle() = ReaderPersistenceTest().Fixture().use { fixture ->
        val saved = AppAppearance(AppTheme.LIGHT, paper = false, tint = true)
        val expected = saved.copy(paper = true)
        val appearance = AppAppearanceStore(fixture.context)
        appearance.writeAppearance(saved)
        val failures = java.util.concurrent.atomic.AtomicInteger()
        val failing = failingAppearanceContext(fixture.context, 1) { failures.incrementAndGet() }
        val application = object : Application() { init { attachBaseContext(failing) } }
        val owner = ViewModelStore()
        lateinit var reader: ReaderModel
        var job: Job? = null
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var blocker: Future<*>? = null
        val worker = ReaderModel::class.java.getDeclaredField("StateWorker").let {
            it.isAccessible = true; it.get(null) as ExecutorService
        }
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                reader = ReaderModel(application, fixture.store, fixture.sources)
                reader.setRenderWidth(0)
                owner.put("reader", reader)
                job = reader.viewModelScope.coroutineContext[Job]
            }
            fixture.stateBarrier()
            InstrumentationRegistry.getInstrumentation().runOnMainSync { assertEquals(saved, reader.appAppearance) }
            blocker = worker.submit { entered.countDown(); check(release.await(15, TimeUnit.SECONDS)) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                reader.updateAppTheme(AppTheme.DARK)
                reader.updateAppAppearance(reader.appAppearance.copy(paper = true))
                assertEquals("Both intents are accepted before either commit runs",
                    AppAppearance(AppTheme.DARK, paper = true, tint = true), reader.appAppearance)
            }
            assertEquals(0, failures.get())
            release.countDown()
            blocker?.get(15, TimeUnit.SECONDS)
            fixture.stateBarrier()
            assertEquals("The first queued theme write must actually fail", 1, failures.get())
            assertEquals("The later Paper intent must derive from rolled-back storage", expected, appearance.readAppearance())
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                assertEquals("An older failure must not overwrite the later accepted result", expected, reader.appAppearance)
                assertEquals(AppTheme.LIGHT, reader.appTheme)
            }
        } finally {
            release.countDown()
            InstrumentationRegistry.getInstrumentation().runOnMainSync { owner.clear() }
            runBlocking { withTimeout(15_000) { job?.join() } }
            blocker?.get(15, TimeUnit.SECONDS)
        }
        fixture.launch(width = 0)
        fixture.await { it.appAppearance == expected }
    }

    @Test fun earlyAppearanceFieldIntentsPreserveUntouchedFlagsAndAnExplicitWholeChoice() {
        for (intent in listOf("paper", "tint", "whole")) ReaderPersistenceTest().Fixture().use { fixture ->
            val appearance = AppAppearanceStore(fixture.context)
            val saved = when (intent) {
                "paper" -> AppAppearance(AppTheme.DARK, paper = true, tint = false)
                "tint" -> AppAppearance(AppTheme.DARK, paper = false, tint = true)
                else -> AppAppearance(AppTheme.DARK, paper = false, tint = false)
            }
            appearance.writeAppearance(saved)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            var blocker: Future<*>? = null
            val worker = ReaderModel::class.java.getDeclaredField("StateWorker").let {
                it.isAccessible = true; it.get(null) as ExecutorService
            }
            try {
                fixture.launch(beforeCreate = {
                    blocker = worker.submit { entered.countDown(); check(release.await(15, TimeUnit.SECONDS)) }
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                }) { reader ->
                    assertEquals(AppAppearance(), reader.appAppearance)
                    if (intent == "whole") {
                        reader.updateAppAppearance(reader.appAppearance)
                    } else {
                        reader.updateAppTheme(AppTheme.LIGHT)
                        reader.updateAppAppearance(if (intent == "paper") reader.appAppearance.copy(paper = false)
                            else reader.appAppearance.copy(tint = false))
                        reader.updateAppTheme(AppTheme.SYSTEM)
                    }
                }
            } finally { release.countDown() }
            blocker?.get(15, TimeUnit.SECONDS)
            fixture.stateBarrier()
            val expected = if (intent == "whole") AppAppearance() else AppAppearance(AppTheme.SYSTEM, paper = false, tint = false)
            fixture.act { assertEquals("Late hydration must preserve accepted $intent intent", expected, it.appAppearance) }
            assertEquals(expected, appearance.readAppearance())
            fixture.launch()
            fixture.await { it.appAppearance == expected }
        }
    }

    @Test fun capabilityThemeHydrationDrainsNewerAcceptedAppearanceWrites() = ReaderPersistenceTest().Fixture().use { fixture ->
        fixture.launch(width = 0)
        fixture.stateBarrier()
        val worker = ReaderModel::class.java.getDeclaredField("StateWorker").let {
            it.isAccessible = true; it.get(null) as ExecutorService
        }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocker = worker.submit { entered.countDown(); check(release.await(15, TimeUnit.SECONDS)) }
        val owner = ViewModelStore()
        lateinit var capability: DocumentCapabilityModel
        var job: Job? = null
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            fixture.act { reader ->
                capability = DocumentCapabilityModel(fixture.application)
                owner.put("capability", capability)
                job = capability.viewModelScope.coroutineContext[Job]
                // Hydration is queued first; the read barrier must still drain this newer choice.
                reader.updateAppAppearance(AppAppearance(AppTheme.DARK, paper = true, tint = true))
                assertEquals(AppTheme.SYSTEM, capability.appTheme)
            }
            release.countDown()
            blocker.get(15, TimeUnit.SECONDS)
            fixture.stateBarrier()
            fixture.await { capability.appAppearance == AppAppearance(AppTheme.DARK, paper = true, tint = true) }
            fixture.act { assertEquals(AppTheme.DARK, capability.appTheme) }
            assertEquals(AppTheme.DARK, AppAppearanceStore(fixture.context).read())
            assertEquals("A compatibility consumer must not discard the pending flags",
                AppAppearance(AppTheme.DARK, paper = true, tint = true), AppAppearanceStore(fixture.context).readAppearance())
        } finally {
            release.countDown()
            InstrumentationRegistry.getInstrumentation().runOnMainSync { owner.clear() }
            runBlocking { withTimeout(15_000) { job?.join() } }
            blocker.get(15, TimeUnit.SECONDS)
        }
    }

    @Test fun acceptedLibrarySettingsSurviveImmediateOwnerReplacement() = ReaderPersistenceTest().Fixture().use { fixture ->
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = ReaderModel::class.java.getDeclaredField("StateWorker").let {
            it.isAccessible = true; it.get(null) as ExecutorService
        }
        val blocker = worker.submit { entered.countDown(); check(release.await(15, TimeUnit.SECONDS)) }
        val owners = ArrayList<ViewModelStore>()
        val jobs = ArrayList<Job>()
        var replacement: ReaderModel? = null
        val expected = LibraryCategory.available.take(2).toSet()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            instrumentation.runOnMainSync {
                fun model(): ReaderModel = ReaderModel(fixture.application, fixture.store, fixture.sources).also { reader ->
                    owners += ViewModelStore().also { it.put("reader", reader) }
                    reader.viewModelScope.coroutineContext[Job]?.let(jobs::add)
                }
                val first = model()
                first.setLibraryHiddenTypes(setOf(LibraryCategory.available.last()))
                first.setLibraryHiddenTypes(expected)
                owners.first().clear()
                replacement = model()
            }
            release.countDown()
            blocker.get(15, TimeUnit.SECONDS)
            fixture.stateBarrier()
            val deadline = SystemClock.uptimeMillis() + 10_000
            var restored = false
            while (!restored && SystemClock.uptimeMillis() < deadline) {
                instrumentation.runOnMainSync { restored = replacement?.libraryHiddenTypes == expected }
                if (!restored) SystemClock.sleep(25)
            }
            assertTrue("A fresh owner must hydrate the latest accepted settings", restored)
            LibraryCatalog(fixture.context).use { assertEquals(expected, it.hiddenTypes()) }
        } finally {
            release.countDown()
            instrumentation.runOnMainSync { owners.forEach(ViewModelStore::clear) }
            runBlocking { withTimeout(15_000) { jobs.forEach { it.join() } } }
            blocker.get(15, TimeUnit.SECONDS)
        }
    }

    @Test fun openedDocumentsUseResolvedFormatsInTheLibraryWithoutScanning() = ReaderPersistenceTest().Fixture().use { fixture ->
        val book = File(fixture.context.root, "Guide").apply {
            writeText("<FictionBook><body><section><title><p>AllDoc guide</p></title><p>Document preview.</p></section></body></FictionBook>")
        }
        val pdf = File(fixture.context.root, "Source.kt").also { writeReaderPdf(it) }
        fixture.launch(width = 0)
        for ((file, mime, category) in listOf(
            Triple(book, "application/x-fictionbook+xml", LibraryCategory.BOOKS),
            Triple(pdf, "application/pdf", LibraryCategory.DOCUMENTS),
        )) {
            val uri = Uri.fromFile(file)
            fixture.act { it.open(uri) }
            fixture.await { it.currentTitle == file.name && it.info != null && !it.loading }
            var hash = ""
            fixture.act {
                assertEquals(mime, it.info!!.mimeType)
                assertFalse("Opening must not depend on a Library scan", it.libraryScanning)
                hash = requireNotNull(it.documentHash)
            }
            LibraryCatalog(fixture.context).use { catalog ->
                val document = requireNotNull(catalog.location(uri.toString()))
                assertEquals(file.name, document.title)
                assertEquals(mime, document.mimeType)
                assertEquals(category, document.category)
                assertEquals(hash, document.hash)
                assertTrue(catalog.pageSnapshot(0, 20, app.smallthingz.alldoc.state.LibraryQuery(category = category))
                    .rows.any { it.id == document.id })
            }
        }
    }

    @Test fun visibleCoversCorrectProvisionalTypesAndAliasesWithoutOpeningOrScanning() = ReaderPersistenceTest().Fixture().use { fixture ->
        val first = File(fixture.context.root, "A.pdf")
        fixture.context.assets.open("examples/office/office-guide.epub").use { input ->
            first.outputStream().use { input.copyTo(it) }
        }
        val alias = File(fixture.context.root, "B.pdf").also { first.copyTo(it) }
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(first.readBytes()).toHexString()
        val folder = File(fixture.context.cacheDir, DocumentPreviews.LIBRARY_CACHE_DIRECTORY).apply { check(mkdirs()) }
        // Keep a valid hash-only pair: an orphan PNG would be pruned before MIME admission is tested.
        val obsoleteFile = File(folder, "$hash.png")
        val obsolete = android.graphics.Bitmap.createBitmap(8, 4, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            obsolete.eraseColor(android.graphics.Color.BLUE)
            DocumentPreviews.write(folder, obsoleteFile, obsolete, emptyList(), fontDependency = PreviewFontDependency.NONE)
        } finally { obsolete.recycle() }
        val obsoletePng = obsoleteFile.readBytes()
        val obsoleteMetadata = DocumentPreviews.regionsFile(obsoleteFile).readBytes()
        LibraryCatalog(fixture.context).use { catalog ->
            fun discover(file: File) = requireNotNull(catalog.discover(app.smallthingz.alldoc.state.LibraryFile(
                Uri.fromFile(file).toString(), file.name, "application/pdf", file.length(), 0)))
            val canonical = requireNotNull(catalog.resolve(discover(first), hash))
            val candidate = discover(alias)
            catalog.setHiddenTypes(setOf(LibraryCategory.BOOKS))
            fixture.launch(width = 0)
            fixture.await { it.libraryHiddenTypes == setOf(LibraryCategory.BOOKS) }
            lateinit var library: ReaderLibrary
            val query = app.smallthingz.alldoc.state.LibraryQuery(excluded = setOf(LibraryCategory.BOOKS))
            lateinit var pageSource: LibraryPaging
            fixture.act { reader ->
                library = ReaderModel::class.java.getDeclaredField("library").apply { isAccessible = true }.get(reader) as ReaderLibrary
                // Isolate cover publication from device scanning; the real loader and callback stay intact.
                ReaderLibrary::class.java.getDeclaredField("dirty").apply { isAccessible = true }.setBoolean(library, false)
                pageSource = LibraryPaging(catalog, query)
                ReaderLibrary::class.java.getDeclaredField("pageSource").apply { isAccessible = true }.set(library, pageSource)
                reader.setLibraryActive(true)
                reader.setLibraryVisible(listOf(candidate))
            }
            fun corrected(uri: String): app.smallthingz.alldoc.state.LibraryDocument {
                val deadline = SystemClock.uptimeMillis() + 15_000
                while (SystemClock.uptimeMillis() < deadline) {
                    val row = requireNotNull(catalog.location(uri))
                    if (row.mimeType == "application/epub+zip") return row
                    SystemClock.sleep(25)
                }
                error("The real visible-cover pipeline did not publish the parsed MIME")
            }
            val merged = corrected(candidate.uri)
            assertEquals(canonical.id, merged.id)
            fixture.await { pageSource.invalid }
            val oldCanonical = requireNotNull(catalog.location(canonical.uri))
            fixture.act {
                assertTrue(it.libraryPreviews.isEmpty())
                pageSource = LibraryPaging(catalog, query)
                ReaderLibrary::class.java.getDeclaredField("pageSource").apply { isAccessible = true }.set(library, pageSource)
                it.setLibraryVisible(listOf(oldCanonical))
            }
            val actual = corrected(canonical.uri)
            assertEquals(hash, actual.hash)
            assertEquals(LibraryCategory.BOOKS, actual.category)
            assertNotEquals(canonical.revision, actual.revision)
            fixture.await { pageSource.invalid }
            assertTrue(catalog.pageSnapshot(0, 20, query).rows.isEmpty())
            assertTrue(catalog.pageSnapshot(0, 20, app.smallthingz.alldoc.state.LibraryQuery(category = LibraryCategory.DOCUMENTS)).rows.isEmpty())
            assertEquals(listOf(actual.id), catalog.pageSnapshot(0, 20,
                app.smallthingz.alldoc.state.LibraryQuery(category = LibraryCategory.BOOKS)).rows.map { it.id })
            fixture.act { reader ->
                assertTrue("A stale category must not receive a cover", reader.libraryPreviews.isEmpty())
                reader.setLibraryVisible(listOf(actual))
            }
            fixture.await { it.libraryPreviews.containsKey(actual.id) }
            fixture.act {
                assertFalse(it.libraryScanning)
                assertNull(it.info)
                assertTrue(it.recentDocuments.isEmpty())
                it.setLibraryActive(false)
            }
            assertEquals("Aliases reuse the MIME-qualified original beside the obsolete bounded cache entry",
                2, folder.listFiles().orEmpty().count { it.extension == "png" })
            fun mimeKey(mime: String) = java.security.MessageDigest.getInstance("SHA-256")
                .digest("$hash:$mime".toByteArray()).toHexString()
            val qualifiedFile = File(folder, "${mimeKey("application/epub+zip")}.png")
            assertEquals("Aliases share exactly one parsed-MIME pair beside the intact obsolete pair",
                setOf(obsoleteFile.name, DocumentPreviews.regionsFile(obsoleteFile).name,
                    qualifiedFile.name, DocumentPreviews.regionsFile(qualifiedFile).name),
                folder.listFiles().orEmpty().map { it.name }.toSet())
            assertFalse("The provisional PDF type must not acquire a cache entry",
                File(folder, "${mimeKey("application/pdf")}.png").exists())
            val obsoleteCached = requireNotNull(DocumentPreviews.readCached(obsoleteFile,
                LibraryPreviews.WIDTH, LibraryPreviews.HEIGHT))
            try {
                assertEquals(android.graphics.Color.BLUE, obsoleteCached.image.getPixel(0, 0))
                val qualifiedCached = requireNotNull(DocumentPreviews.readCached(qualifiedFile,
                    LibraryPreviews.WIDTH, LibraryPreviews.HEIGHT))
                try {
                    val pixels = IntArray(qualifiedCached.image.width * qualifiedCached.image.height)
                    qualifiedCached.image.getPixels(pixels, 0, qualifiedCached.image.width, 0, 0,
                        qualifiedCached.image.width, qualifiedCached.image.height)
                    assertTrue("The parsed EPUB cover must not reuse the obsolete blue pixels",
                        pixels.any { it != android.graphics.Color.BLUE })
                } finally { qualifiedCached.recycle() }
            } finally { obsoleteCached.recycle() }
            assertArrayEquals("Obsolete PNG bytes are preserved", obsoletePng, obsoleteFile.readBytes())
            assertArrayEquals("Obsolete metadata bytes are preserved", obsoleteMetadata,
                DocumentPreviews.regionsFile(obsoleteFile).readBytes())
            assertEquals("Covers do not retain imported copies", 0, fixture.sources.status(fixture.store.copySettings()).count)
        }
    }

    @Test fun newDefaultRoughnessDoesNotReplaceLegacyOrExplicitZeroPreferences() {
        data class Case(
            val label: String,
            val seed: ((SharedPreferences.Editor) -> Unit)?,
            val expected: ThemeSettings,
        )
        val cases = listOf(
            Case("new preferences", null, ThemeSettings(paperRoughness = 20)),
            Case("legacy Paper without roughness", { it.putString("mode", "SEPIA") },
                ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, paperRoughness = 0, paper = true, tint = true)),
            Case("explicit zero", { it.putInt("paperRoughness", 0) }, ThemeSettings(paperRoughness = 0)),
            Case("modifier-only preferences", { it.putBoolean("paper", true) },
                ThemeSettings(paperRoughness = 0, paper = true)),
            Case("invalid legacy mode", { it.putString("mode", "unknown") }, ThemeSettings(paperRoughness = 0)),
        )
        cases.forEach { case ->
            ReaderPersistenceTest().Fixture().use { fixture ->
                val preferences = fixture.context.getSharedPreferences("reader", Context.MODE_PRIVATE)
                case.seed?.let { seed ->
                    val editor = preferences.edit()
                    seed(editor)
                    assertTrue(case.label, editor.commit())
                }
                val before = preferences.all.toMap()
                fixture.launch(width = 0)
                fixture.stateBarrier()
                fixture.act { assertEquals(case.label, case.expected, it.appearanceForControls) }
                assertEquals("${case.label}: loading must not rewrite saved preferences", before, preferences.all)

                fixture.act {
                    it.setAppearance(it.appearanceForControls.copy(paper = false))
                    assertEquals("${case.label}: disabling Paper retains its amount",
                        case.expected.paperRoughness, it.appearanceForControls.paperRoughness)
                    it.setAppearance(it.appearanceForControls.copy(paper = true))
                    assertEquals("${case.label}: enabling Paper retains its amount",
                        case.expected.paperRoughness, it.appearanceForControls.paperRoughness)
                }
                fixture.stateBarrier()
                assertEquals(case.label, case.expected.paperRoughness, preferences.getInt("paperRoughness", -1))
                fixture.launch(width = 0)
                fixture.stateBarrier()
                fixture.act {
                    assertEquals("${case.label}: an ordinary save survives replacement",
                        case.expected.copy(paper = true), it.appearanceForControls)
                }
            }
        }
    }

    @Test fun displayedPageDoesNotOverwriteDurableScrollAnchorOrPerHashRoughness() = ReaderPersistenceTest().Fixture().use { fixture ->
        val file = File(fixture.context.root, "anchor.pdf").also { writeReaderPdf(it, pages = 4) }
        val alias = File(fixture.context.root, "renamed.pdf").also { file.copyTo(it) }
        fixture.launch(width = 0)
        fixture.act { it.open(Uri.fromFile(file)) }
        fixture.await { it.info != null && !it.loading }
        var hash = ""
        val appearance = ThemeSettings(ReadingMode.SEPIA, paperRoughness = 67)
        val expectedAppearance = ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, ImageTreatment.AUTO,
            paperRoughness = 67, paper = true, tint = true)
        fixture.act {
            hash = requireNotNull(it.documentHash)
            it.updatePagePosition(1, .875f)
            it.updateCurrentPage(2)
            it.setAppearance(appearance)
            it.flushDocumentState()
            assertEquals(2, it.page)
            assertEquals(1, it.anchorPage)
        }
        fixture.stateBarrier()
        val stored = requireNotNull(fixture.store.get(hash))
        val saved = stored.state
        assertEquals(1, saved.page)
        assertEquals(NativeSavedPage("Saved page 3 of 4", .75f), nativeSavedPage(stored))
        assertEquals(.875f, saved.pageFraction, 0f)
        assertEquals(expectedAppearance, saved.appearance)
        fixture.launch(width = 0)
        fixture.act { it.open(Uri.fromFile(alias)) }
        fixture.await { it.documentHash == hash && !it.loading }
        fixture.act {
            assertEquals(1, it.anchorPage)
            assertEquals(.875f, it.pageFraction, 0f)
            assertEquals(expectedAppearance, it.settings)
            it.updateCurrentPage(1, displayed = false)
            it.flushDocumentState()
        }
        fixture.stateBarrier()
        assertEquals(saved, requireNotNull(fixture.store.get(hash)).state)
    }

    @Test fun temporarySearchDoesNotReplaceTheExplicitReadingView() = ReaderPersistenceTest().Fixture().use { fixture ->
        val file = File(fixture.context.root, "choice.fb2").apply {
            writeText("<FictionBook><body><section>" + "<p>AllDoc reading choice</p>\n".repeat(30) + "</section></body></FictionBook>")
        }
        fixture.launch(width = 0)
        fixture.act { it.open(Uri.fromFile(file)) }
        fixture.await { it.info != null && !it.loading }
        var hash = ""
        fixture.act {
            hash = requireNotNull(it.documentHash)
            it.choosePageView(true)
            it.setTextMode(true) // Search temporarily extracts text while Present remains preferred.
            it.updateTextPosition(TextPosition(8, .25f))
            it.flushDocumentState()
        }
        fixture.stateBarrier()
        assertEquals(DocumentViewMode.PAGES, fixture.store.get(hash)!!.state.mode)
        fixture.launch(width = 0)
        fixture.act { it.open(Uri.fromFile(file)) }
        fixture.await { it.documentHash == hash && !it.loading }
        fixture.act {
            assertFalse(it.textMode)
            assertTrue(it.horizontalPages)
            assertEquals(TextPosition(8, .25f), it.textPosition)
            it.chooseTextView()
        }
        fixture.launch(width = 0)
        fixture.act { it.open(Uri.fromFile(file)) }
        fixture.await { it.documentHash == hash && !it.loading && it.text != null && !it.textLoading }
        fixture.act {
            assertTrue("Explicit Text is restored", it.textMode)
            it.setTextMode(false); it.setTextMode(true) // A temporary transition cannot erase Text preference.
            it.flushDocumentState()
        }
        fixture.stateBarrier()
        assertEquals(DocumentViewMode.TEXT, fixture.store.get(hash)!!.state.mode)
        fixture.act { it.choosePageView(false) }
        fixture.stateBarrier()
        assertEquals(DocumentViewMode.PAGES, fixture.store.get(hash)!!.state.mode)
        assertFalse(fixture.store.get(hash)!!.state.horizontalPages)
    }

    @Test fun continueReadingUsesOnlyTheConfirmedPageForTheCurrentDocument() = FontRefreshFixture().use { fixture ->
        val first = fixture.session(fixture.initialGeneration, body = "First reading position")
        fixture.open(first)
        var previousDocument = -1L
        fixture.act {
            previousDocument = it.documentId
            it.choosePageView(false)
            assertNull("A newly opened document has no confirmed page", it.continueReadingPage)
            it.updateCurrentPage(0)
            assertEquals(0, it.continueReadingPage)
            it.goToPage(3)
            it.updateCurrentPage(3, displayed = false)
            assertEquals(3, it.page)
            assertEquals("Pending last-page placement does not fill the Continue bar", 0, it.continueReadingPage)
            it.updateCurrentPage(3)
            assertEquals(3, it.continueReadingPage)
            it.chooseTextView()
            assertNull("Text mode does not expose a paged position", it.continueReadingPage)
        }
        val next = fixture.session(fixture.initialGeneration, body = "Different reading position")
        fixture.open(next, afterDispatch = { fixture.act { assertNull(it.continueReadingPage) } })
        fixture.act {
            it.choosePageView(false)
            it.updateCurrentPage(3, previousDocument)
            assertNull("A late callback for the previous document cannot establish a position", it.continueReadingPage)
            it.updateCurrentPage(0)
            assertEquals(0, it.continueReadingPage)
        }
    }

    @Test fun visibleBitmapKeepsItsFontReportAfterBackendEvictionAndPrefetch() = FontRefreshFixture().use { fixture ->
        val session = fixture.atomicReportingSession()
        session.info = session.info.copy(pageCount = 5)
        val atomicPages = java.util.concurrent.ConcurrentHashMap<Int, RenderedFontPage>()
        val atomicCalls = CopyOnWriteArrayList<Int>()
        session.pageRenderer = { _, width, _, signal ->
            signal.throwIfCanceled()
            Bitmap.createBitmap(width, width * 3 / 2, Bitmap.Config.ARGB_8888)
        }
        session.atomicRenderer = { index, width, _, signal ->
            signal.throwIfCanceled()
            atomicCalls.add(index)
            RenderedFontPage(Bitmap.createBitmap(width, width * 3 / 2, Bitmap.Config.ARGB_8888),
                session.record(index)).also { atomicPages[index] = it }
        }
        val source = fixture.open(session)
        fixture.act {
            it.choosePageView(false)
            it.updateCurrentPage(0)
            it.setRenderWidth(720)
        }
        fixture.await {
            0 in it.pageImages && 1 in it.pageImages &&
                it.documentFontsState.currentDocument?.missingFaces?.singleOrNull()?.requestedFamily == "Requested page 1"
        }
        val originalPage = AtomicReference<ReaderPageImage>()
        fixture.act {
            originalPage.set(requireNotNull(it.pageImages[0]))
            assertSame(requireNotNull(atomicPages[0]).fontUsage, originalPage.get().fontUsage)
            assertEquals(0, it.visibleReadingPage)
            assertEquals("Page 1 · font report", it.documentFontsState.currentDocument?.compactDetail)
            it.updateCurrentPage(1)
        }
        fixture.await {
            it.documentFontsState.currentDocument?.missingFaces?.singleOrNull()?.requestedFamily == "Requested page 2"
        }
        session.clearReports()
        session.record(4) // Another completed layout evicted page one's backend-only report.
        val queriesBeforeReturn = session.queries.count { it.preferred == 0 }
        val rastersBeforeReturn = atomicCalls.count { it == 0 }
        fixture.act {
            // Go updates the logical page before its actual displayed callback. The retained
            // bitmap's report must win before updateCurrentPage's equal-page early return.
            it.goToPage(0)
            assertEquals(0, it.page)
            assertEquals(1, it.visibleReadingPage)
            it.updateCurrentPage(0)
        }
        fixture.await {
            it.documentFontsState.currentDocument?.missingFaces?.singleOrNull()?.requestedFamily == "Requested page 1"
        }
        val retainedPage = AtomicReference<ReaderPageImage>()
        fixture.act {
            retainedPage.set(requireNotNull(it.pageImages[0]))
            assertSame(originalPage.get().bitmap, retainedPage.get().bitmap)
            assertSame(requireNotNull(atomicPages[0]).fontUsage, retainedPage.get().fontUsage)
            it.refreshDocumentFontReport()
            assertEquals("Opening Fonts invalidates the previous offer before asynchronous mapping",
                DocumentFontReportStatus.PENDING, it.documentFontsState.currentDocument?.status)
        }
        fixture.await {
            it.documentFontsState.currentDocument?.status == DocumentFontReportStatus.AVAILABLE &&
                it.documentFontsState.currentDocument?.missingFaces?.singleOrNull()?.requestedFamily == "Requested page 1"
        }
        fixture.act {
            assertSame(retainedPage.get(), it.pageImages[0])
            assertEquals(0, it.visibleReadingPage)
            assertEquals("Page 1 · font report", it.documentFontsState.currentDocument?.compactDetail)
        }
        assertEquals("The cached requested page needs no backend getter", queriesBeforeReturn,
            session.queries.count { it.preferred == 0 })
        assertEquals("Opening Fonts does not rerender the cached requested page", rastersBeforeReturn,
            atomicCalls.count { it == 0 })
        assertEquals(0, session.legacyQueries.get())
        assertArrayEquals(source.bytes, source.file.readBytes())
    }

    @Test fun lateAtomicFontPageCannotReplaceANewerRenderOrDocument() {
        for (change in listOf("render-generation", "document")) FontRefreshFixture().use { fixture ->
            val original = fixture.atomicReportingSession(body = "Departing atomic font source $change")
            original.info = original.info.copy(pageCount = 1)
            val gate = fixture.gate()
            val first = AtomicReference<RenderedFontPage>()
            val calls = AtomicInteger()
            original.pageRenderer = { _, width, _, signal ->
                signal.throwIfCanceled()
                Bitmap.createBitmap(width, width * 3 / 2, Bitmap.Config.ARGB_8888)
            }
            original.atomicRenderer = { index, width, _, signal ->
                signal.throwIfCanceled()
                val late = calls.incrementAndGet() == 1
                val result = RenderedFontPage(Bitmap.createBitmap(width, width * 3 / 2, Bitmap.Config.ARGB_8888),
                    original.record(index, if (late) "Late font result" else "Current font result"))
                if (late) {
                    first.set(result)
                    gate.block() // Return the already-created pair even after cancellation.
                }
                result
            }
            val originalSource = fixture.open(original)
            fixture.act { it.choosePageView(false) }
            lateinit var staleRender: Job
            fixture.act { model ->
                val before = requireNotNull(model.viewModelScope.coroutineContext[Job]).children.toSet()
                model.setRenderWidth(720)
                staleRender = requireNotNull(model.viewModelScope.coroutineContext[Job]).children.single { it !in before }
            }
            gate.entered.await()
            var successorSource: FontRefreshSource? = null
            if (change == "render-generation") {
                fixture.act { it.setRenderWidth(960) }
                gate.release.countDown()
                runBlocking { staleRender.join() }
            } else {
                val successor = fixture.atomicReportingSession(body = "Successor atomic font source").apply {
                    info = info.copy(pageCount = 1)
                    pageRenderer = { _, width, _, signal ->
                        signal.throwIfCanceled()
                        Bitmap.createBitmap(width, width * 3 / 2, Bitmap.Config.ARGB_8888)
                    }
                }
                successor.atomicRenderer = { index, width, _, signal ->
                    signal.throwIfCanceled()
                    RenderedFontPage(Bitmap.createBitmap(width, width * 3 / 2, Bitmap.Config.ARGB_8888),
                        successor.record(index, "Current font result"))
                }
                successorSource = fixture.open(successor, afterDispatch = {
                    assertEquals("The late renderer still owns its old session", 0, original.closes.get())
                    gate.release.countDown()
                    runBlocking { staleRender.join() }
                })
                fixture.awaitClosed(original)
            }
            fixture.await {
                it.pageImages[0]?.fontUsage?.observations?.singleOrNull()?.requestedFamily == "Current font result" &&
                    it.documentFontsState.currentDocument?.missingFaces?.singleOrNull()?.requestedFamily == "Current font result"
            }
            fixture.act {
                assertNotSame(first.get().bitmap, it.pageImages[0]?.bitmap)
                assertNotSame(first.get().fontUsage, it.pageImages[0]?.fontUsage)
                successorSource?.let { source -> assertEquals(source.hash, it.documentHash) }
                assertNull(it.error)
            }
            assertTrue("The rejected atomic bitmap must be released", first.get().bitmap.isRecycled)
            if (change == "render-generation") assertEquals(0, original.closes.get())
            assertArrayEquals(originalSource.bytes, originalSource.file.readBytes())
            successorSource?.let { source -> assertArrayEquals(source.bytes, source.file.readBytes()) }
        }
    }

    @Test fun staleFontReportCannotPublishAfterDisplayedPageOrRenderGenerationChanges() {
        for (change in listOf("displayed-page", "render-generation")) FontRefreshFixture().use { fixture ->
            val session = fixture.reportingSession()
            session.record(0)
            session.record(1)
            fixture.open(session)
            fixture.act { it.choosePageView(false) }
            val queryGate = fixture.gate()
            session.nextQueryGate.set(queryGate)
            lateinit var originalReport: DocumentFontDocumentState
            lateinit var staleQuery: Job
            fixture.act { model ->
                originalReport = requireNotNull(model.documentFontsState.currentDocument)
                val before = requireNotNull(model.viewModelScope.coroutineContext[Job]).children.toSet()
                model.updateCurrentPage(0)
                staleQuery = requireNotNull(model.viewModelScope.coroutineContext[Job]).children.single { it !in before }
            }
            queryGate.entered.await()
            fixture.act {
                if (change == "displayed-page") it.updateCurrentPage(1)
                else it.chooseTextView() // Changes render generation without another page raster/report.
            }
            lateinit var expected: DocumentFontDocumentState
            if (change == "displayed-page") {
                fixture.await {
                    it.documentFontsState.currentDocument?.missingFaces?.singleOrNull()?.requestedFamily == "Requested page 2"
                }
                fixture.act { expected = requireNotNull(it.documentFontsState.currentDocument) }
            } else {
                fixture.act {
                    assertTrue(it.textMode)
                    assertEquals(0, it.visibleReadingPage)
                    expected = originalReport
                }
            }
            queryGate.release.countDown()
            runBlocking { staleQuery.join() }
            fixture.act {
                assertSame("$change must reject the delayed old report", expected, it.documentFontsState.currentDocument)
                assertNull(it.error)
            }
            assertEquals(0, session.closes.get())
        }
    }

    @Test fun lateFontReportKeepsNewDocumentAndFallbackKeepsItsActualObservedPage() = FontRefreshFixture().use { fixture ->
        val original = fixture.reportingSession(body = "Departing font report source")
        original.record(0)
        val source = fixture.open(original)
        fixture.act { it.choosePageView(false) }
        val queryGate = fixture.gate()
        original.nextQueryGate.set(queryGate)
        lateinit var staleQuery: Job
        fixture.act { model ->
            val before = requireNotNull(model.viewModelScope.coroutineContext[Job]).children.toSet()
            model.updateCurrentPage(0)
            staleQuery = requireNotNull(model.viewModelScope.coroutineContext[Job]).children.single { it !in before }
        }
        queryGate.entered.await()
        val successor = fixture.reportingSession(body = "Successor font report source")
        successor.record(2) // There is deliberately no cached report for the requested page zero.
        val nextSource = fixture.open(successor)
        fixture.act { it.choosePageView(false); it.updateCurrentPage(0) }
        fixture.await {
            it.documentHash == nextSource.hash &&
                it.documentFontsState.currentDocument?.missingFaces?.singleOrNull()?.requestedFamily == "Requested page 3"
        }
        lateinit var expected: DocumentFontDocumentState
        fixture.act {
            assertEquals(0, it.visibleReadingPage)
            expected = requireNotNull(it.documentFontsState.currentDocument)
            assertEquals("Observed page 3 · font report", expected.compactDetail)
            assertEquals("Available font report: page 3. A font report for page 1 is not available. Other pages may use additional fonts.",
                expected.reportSummary)
        }
        assertTrue(successor.queries.any { it.preferred == 0 && it.returned == 2 })
        assertEquals("The old report worker still owns its session", 0, original.closes.get())
        queryGate.release.countDown()
        runBlocking { staleQuery.join() }
        fixture.awaitClosed(original)
        fixture.act {
            assertEquals(nextSource.hash, it.documentHash)
            assertSame(expected, it.documentFontsState.currentDocument)
            assertEquals(successor.body, it.text)
        }
        assertEquals(0, successor.closes.get())
        assertArrayEquals(source.bytes, source.file.readBytes())
        assertArrayEquals(nextSource.bytes, nextSource.file.readBytes())
    }

    @Test fun removedVisiblePageUsesTheClampedPageForFontReportsAfterRepagination() = FontRefreshFixture().use { fixture ->
        val original = fixture.reportingSession()
        val nextGeneration = "b".repeat(64)
        original.prepare = { fonts, signal ->
            signal.throwIfCanceled()
            val replacement = fixture.reportingSession(original.body, fonts)
            replacement.info = replacement.info.copy(pageCount = 2)
            replacement.record(1)
            PreparedFontSession(replacement, replacement.info, fonts.generation)
        }
        fixture.open(original)
        fixture.act {
            it.choosePageView(false)
            it.updateCurrentPage(3)
            assertEquals(3, it.visibleReadingPage)
            it.refreshDocumentFonts(nextGeneration) { fixture.snapshot(nextGeneration) }
        }
        fixture.await { it.documentFontGeneration == nextGeneration && !it.documentFontsRefreshing }
        fixture.act {
            assertEquals(1, it.page)
            assertNull(it.visibleReadingPage)
            it.refreshDocumentFontReport()
        }
        fixture.await { it.documentFontsState.currentDocument?.compactDetail == "Page 2 · font report" }
    }

    @Test fun activeFontInteractionsDeferAndCollapseToTheLatestGeneration() = FontRefreshFixture().use { fixture ->
        val original = fixture.session(fixture.initialGeneration)
        val source = fixture.open(original)
        val selection = Any()
        val editor = Any()
        val b = "b".repeat(64)
        val c = "c".repeat(64)
        fixture.act { model ->
            model.setDocumentFontInteraction(selection, true, model.documentId)
            model.setDocumentFontInteraction(editor, true, model.documentId)
            model.refreshDocumentFonts(b) { fixture.snapshot(b) }
            model.refreshDocumentFonts(c) { fixture.snapshot(c) }
            assertTrue(model.documentFontsPending)
            assertTrue(model.documentFontsWaitingForInteraction)
            assertFalse(model.documentFontsRefreshing)
            assertEquals(0, fixture.acquisitions.get())
            assertEquals(0, original.closes.get())
            model.goToPage(2)
            model.updatePagePosition(2, .625f)
            model.updateViewport(ViewportState(1.5f, .4f, .6f))
            model.updateTextPosition(TextPosition(12, .25f))
            model.setDocumentFontInteraction(selection, false, model.documentId)
            assertTrue(model.documentFontsWaitingForInteraction)
            assertEquals(0, fixture.acquisitions.get())
        }
        val pose = fixture.pose()
        fixture.act { it.setDocumentFontInteraction(editor, false, it.documentId) }
        fixture.await { it.documentFontGeneration == c && !it.documentFontsRefreshing }
        fixture.act {
            assertFalse(it.documentFontsPending)
            assertFalse(it.documentFontsWaitingForInteraction)
            assertEquals(1, fixture.acquisitions.get())
            assertEquals(1, original.prepares.get())
            assertEquals(listOf(c), fixture.acquiredGenerations.toList())
        }
        fixture.assertPose(pose)
        fixture.awaitClosed(original)
        assertArrayEquals(source.bytes, source.file.readBytes())
    }

    @Test fun interactionStartingDuringPrepareRejectsCandidateAndEndDuringCleanupRetries() = FontRefreshFixture().use { fixture ->
        val original = fixture.session(fixture.initialGeneration)
        val source = fixture.open(original)
        val prepare = fixture.gate()
        val discardedClose = fixture.gate()
        val selection = Any()
        val b = "b".repeat(64)
        val discarded = AtomicReference<FontRefreshSession>()
        original.prepare = { fonts, signal ->
            signal.throwIfCanceled()
            if (original.prepares.get() == 1) prepare.block()
            val candidate = fixture.session(fonts.generation, fonts, original.body)
            if (original.prepares.get() == 1) {
                candidate.closeGate = discardedClose
                discarded.set(candidate)
            }
            PreparedFontSession(candidate, candidate.info, fonts.generation)
        }
        fixture.act { it.refreshDocumentFonts(b) { fixture.snapshot(b) } }
        assertTrue("Preparation did not enter", prepare.entered.await(10, TimeUnit.SECONDS))
        fixture.act {
            it.setDocumentFontInteraction(selection, true, it.documentId)
            it.goToPage(1)
            it.updatePagePosition(1, .375f)
            assertEquals(fixture.initialGeneration, it.documentFontGeneration)
            assertEquals(0, original.closes.get())
        }
        val pose = fixture.pose()
        prepare.release.countDown()
        assertTrue("Rejected candidate did not enter cleanup", discardedClose.entered.await(10, TimeUnit.SECONDS))
        fixture.act {
            assertEquals(fixture.initialGeneration, it.documentFontGeneration)
            assertTrue(it.documentFontsWaitingForInteraction)
            assertEquals(0, original.closes.get())
            it.setDocumentFontInteraction(selection, false, it.documentId)
            assertEquals("End during cleanup must not start overlapping preparation", 1, original.prepares.get())
        }
        discardedClose.release.countDown()
        fixture.await { it.documentFontGeneration == b && !it.documentFontsRefreshing }
        fixture.assertPose(pose)
        fixture.awaitClosed(requireNotNull(discarded.get()))
        fixture.awaitClosed(original)
        assertEquals(2, original.prepares.get())
        assertEquals(2, fixture.acquisitions.get())
        assertEquals("Only the discarded snapshot is released while the new session remains live", 1, fixture.snapshotReleases.get())
        assertArrayEquals(source.bytes, source.file.readBytes())
    }

    @Test fun lateFontCandidateCannotReplaceANewerDocumentOrRetireItsBorrowedOwnerEarly() = FontRefreshFixture().use { fixture ->
        val original = fixture.session(fixture.initialGeneration)
        val source = fixture.open(original)
        val prepare = fixture.gate()
        val b = "b".repeat(64)
        val late = AtomicReference<FontRefreshSession>()
        original.prepare = { fonts, _ ->
            // Deliberately return after cancellation, like a backend leaving noninterruptible work.
            prepare.block()
            val candidate = fixture.session(fonts.generation, fonts, original.body)
            late.set(candidate)
            PreparedFontSession(candidate, candidate.info, fonts.generation)
        }
        fixture.act { it.refreshDocumentFonts(b) { fixture.snapshot(b) } }
        assertTrue("Preparation did not enter", prepare.entered.await(10, TimeUnit.SECONDS))
        val next = fixture.session(b, body = "A different owned document.")
        val nextSource = fixture.open(next)
        fixture.act {
            it.goToPage(3)
            it.updatePagePosition(3, .75f)
            assertEquals("Old session stays alive until its worker returns", 0, original.closes.get())
        }
        val pose = fixture.pose()
        prepare.release.countDown()
        fixture.awaitCondition("Late candidate was not closed") { late.get()?.closed?.count == 0L }
        fixture.awaitClosed(original)
        fixture.assertPose(pose)
        fixture.act {
            assertEquals(nextSource.hash, it.documentHash)
            assertEquals(b, it.documentFontGeneration)
            assertFalse(it.documentFontsPending)
            assertEquals(0, next.closes.get())
        }
        assertEquals(1, fixture.snapshotReleases.get())
        assertArrayEquals(source.bytes, source.file.readBytes())
        assertArrayEquals(nextSource.bytes, nextSource.file.readBytes())
    }

    @Test fun verifiedEmptyFontsReplaceUnavailableAdmissionAndRetireOnlyItsOwnedWarning() {
        for (dismissFirst in listOf(false, true)) FontRefreshFixture().use { fixture ->
            val original = fixture.session(fixture.initialGeneration)
            val source = fixture.open(original, fontsUnavailable = true, retentionWarning = "Owned copy warning")
            fixture.act {
                assertNull(it.documentFontGeneration)
                assertTrue(it.notice.orEmpty().contains("Owned copy warning"))
                assertTrue(it.notice.orEmpty().contains("Installed fonts are unavailable."))
                assertEquals(DocumentFontReportStatus.UNAVAILABLE, it.documentFontsState.currentDocument?.status)
                if (dismissFirst) it.dismissNotice()
                val unrelatedInteraction = Any()
                it.setDocumentFontInteraction(unrelatedInteraction, true, it.documentId)
                it.setDocumentFontInteraction(unrelatedInteraction, false, it.documentId)
                assertFalse("Unrelated interaction end must not launch a refresh", it.documentFontsRefreshing)
                assertEquals("Unrelated interaction end cannot retry failed font admission", 0, fixture.acquisitions.get())
                assertEquals(0, original.prepares.get())
                it.refreshDocumentFonts(fixture.initialGeneration) { fixture.snapshot(fixture.initialGeneration) }
            }
            fixture.await { it.documentFontGeneration == fixture.initialGeneration && !it.documentFontsRefreshing }
            fixture.act {
                assertEquals(1, fixture.acquisitions.get())
                assertEquals(1, original.prepares.get())
                assertFalse(it.documentFontsPending)
                // This fake deliberately has no reporting capability; it must no longer claim acquisition failed.
                assertEquals(DocumentFontReportStatus.UNSUPPORTED, it.documentFontsState.currentDocument?.status)
                if (dismissFirst) assertNull(it.notice) else assertEquals("Owned copy warning", it.notice)
            }
            fixture.awaitClosed(original)
            assertArrayEquals(source.bytes, source.file.readBytes())
        }
    }

    @Test fun diagramFailureKeepsFullWorkerDiagnosticWithoutReplacingANewerErrorIncident() {
        for (replacement in listOf("none", "retained", "dismissed")) FontRefreshFixture().use { fixture ->
            val gate = fixture.gate()
            val detail = "Owned diagram failure: " + "complete diagnostic detail ".repeat(24)
            val cause = IOException("Owned diagram nested cause")
            val suppressed = IOException("Owned diagram suppressed detail")
            val failure = GatedDiagramFailure(detail, gate).apply {
                initCause(cause)
                addSuppressed(suppressed)
            }
            val renders = AtomicInteger()
            val diagram = fixture.session(fixture.initialGeneration, body = "Owned diagram $replacement").apply {
                info = info.copy(title = "Owned diagram", mimeType = "text/vnd.graphviz", format = "dot",
                    pageCount = 1, fidelity = "DIAGRAM")
                pageRenderer = { _, _, _, signal ->
                    signal.throwIfCanceled()
                    renders.incrementAndGet()
                    throw failure
                }
            }
            fixture.open(diagram)
            fixture.act { it.choosePageView(false); it.setRenderWidth(720) }
            fixture.awaitCondition("The real page failure did not enter diagnostic formatting") { gate.entered.count == 0L }
            assertNotSame("Full diagnostic formatting must not block Main", android.os.Looper.getMainLooper().thread,
                requireNotNull(failure.formattingThread.get()))
            assertEquals(1, renders.get())
            var newer: ReaderModel.ErrorPresentation? = null
            fixture.act {
                assertNull(it.errorPresentation)
                when (replacement) {
                    "retained" -> {
                        newer = ReaderModel.ErrorPresentation("Newer owned incident", "Newer diagnostic")
                        it.showError(requireNotNull(newer))
                    }
                    "dismissed" -> {
                        it.showError("Newer ordinary incident")
                        it.dismissError()
                        assertNull(it.errorPresentation)
                    }
                }
            }
            gate.release.countDown()
            fixture.awaitCondition("The failed owned page did not settle") {
                var settled = false
                fixture.act { settled = 0 in it.failedPages && !it.pageLoading }
                settled
            }
            fixture.act {
                when (replacement) {
                    "retained" -> assertSame("Formatting must preserve the newer error owner", newer, it.errorPresentation)
                    "dismissed" -> assertNull("A dismissed newer incident must not revive the old failure", it.errorPresentation)
                    else -> {
                        val presented = requireNotNull(it.errorPresentation)
                        assertEquals("Could not render this diagram.", presented.message)
                        assertEquals(presented.message, it.error)
                        val diagnostic = requireNotNull(presented.diagnostic)
                        assertTrue(diagnostic.contains(GatedDiagramFailure::class.java.name))
                        assertTrue("The complete original message remains available", diagnostic.contains(detail))
                        assertTrue(diagnostic.contains(requireNotNull(cause.message)))
                        assertTrue(diagnostic.contains(requireNotNull(suppressed.message)))
                        it.showError(presented.message)
                        val ordinary = requireNotNull(it.errorPresentation)
                        assertEquals(presented.message, ordinary.message)
                        assertNull("The String API must clear prior diagnostic content", ordinary.diagnostic)
                        it.showError(presented.message)
                        assertSame("Repeated ordinary strings retain the existing presentation", ordinary, it.errorPresentation)
                    }
                }
            }
        }
    }

    @Test fun navigationDuringDiagramDiagnosticFormattingKeepsSuccessorAndRetiresTheBorrowedSession() {
        FontRefreshFixture().use { fixture ->
            val gate = fixture.gate()
            val failure = GatedDiagramFailure("Owned departing diagram failure", gate)
            val renders = AtomicInteger()
            val original = fixture.session(fixture.initialGeneration, body = "Departing diagram source").apply {
                info = info.copy(title = "Departing diagram", mimeType = "text/vnd.graphviz", format = "dot",
                    pageCount = 1, fidelity = "DIAGRAM")
                pageRenderer = { _, _, _, signal ->
                    signal.throwIfCanceled()
                    renders.incrementAndGet()
                    throw failure
                }
            }
            val originalSource = fixture.open(original)
            var originalIdentity = 0L
            fixture.act { originalIdentity = it.documentId; it.choosePageView(false); it.setRenderWidth(720) }
            fixture.awaitCondition("The departing page did not enter diagnostic formatting") { gate.entered.count == 0L }
            assertNotSame(android.os.Looper.getMainLooper().thread, requireNotNull(failure.formattingThread.get()))
            assertEquals(1, renders.get())
            val successor = fixture.session(fixture.initialGeneration, body = "Newer retained readable source").apply {
                info = info.copy(title = "Successor document", pageCount = 1, continuous = true)
            }
            val successorSource = fixture.open(successor)
            val pose = fixture.pose()
            val newer = ReaderModel.ErrorPresentation("Successor owned incident", "Successor diagnostic")
            fixture.act {
                assertNotEquals(originalIdentity, it.documentId)
                assertEquals(successorSource.hash, it.documentHash)
                assertNull(it.errorPresentation)
                it.showError(newer)
            }
            assertEquals("Formatting still owns its borrowed old session", 0, original.closes.get())
            gate.release.countDown()
            fixture.awaitClosed(original)
            fixture.assertPose(pose)
            fixture.act {
                assertSame("The retired renderer cannot publish over the successor", newer, it.errorPresentation)
                assertEquals(successor.body, it.text)
                assertTrue(it.failedPages.isEmpty())
            }
            assertEquals(0, successor.closes.get())
            assertArrayEquals(originalSource.bytes, originalSource.file.readBytes())
            assertArrayEquals(successorSource.bytes, successorSource.file.readBytes())
        }
    }

    private class GatedDiagramFailure(message: String, private val gate: FontRefreshGate) : IOException(message) {
        val formattingThread = AtomicReference<Thread?>()
        override fun printStackTrace(writer: java.io.PrintWriter) {
            formattingThread.set(Thread.currentThread())
            gate.block()
            super.printStackTrace(writer)
        }
    }

    private class FontRefreshGate {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fun block() {
            entered.countDown()
            if (!release.await(15, TimeUnit.SECONDS)) throw IOException("Owned font test gate timed out")
        }
    }

    private open class FontRefreshSession(
        override val documentFontGeneration: String,
        val body: String,
        private val fonts: DocumentFontSnapshot?,
    ) : DocumentSession, DocumentFontRefreshableSession {
        override var info = DocumentInfo("Owned font document", "text/plain", "font-fixture", 4, true, "TEXT")
        val prepares = AtomicInteger()
        val closes = AtomicInteger()
        val closed = CountDownLatch(1)
        var closeGate: FontRefreshGate? = null
        var pageRenderer: ((Int, Int, ThemeSettings, CancellationSignal) -> Bitmap)? = null
        lateinit var prepare: (DocumentFontSnapshot, CancellationSignal) -> PreparedFontSession
        override fun prepareFontRefresh(fonts: DocumentFontSnapshot, signal: CancellationSignal): PreparedFontSession {
            prepares.incrementAndGet()
            return try { prepare(fonts, signal) } catch (failure: Throwable) { fonts.close(); throw failure }
        }
        override fun text(signal: CancellationSignal): String { signal.throwIfCanceled(); return body }
        override fun json(signal: CancellationSignal): String { signal.throwIfCanceled(); return "{}" }
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
            pageRenderer?.invoke(index, width, settings, signal)
                ?: error("The zero-width model fixture must not request a raster")
        override fun close() {
            closes.incrementAndGet()
            try { closeGate?.block() } finally { try { fonts?.close() } finally { closed.countDown() } }
        }
    }

    private data class FontReportQuery(val preferred: Int, val latest: Int?, val returned: Int?)

    private open class FontReportSession(generation: String, body: String, fonts: DocumentFontSnapshot? = null) :
        FontRefreshSession(generation, body, fonts), DocumentFontReportingSession {
        private val reports = java.util.concurrent.ConcurrentHashMap<Int, DocumentFontUsage>()
        private val latest = AtomicReference<DocumentFontUsage?>()
        val queries = CopyOnWriteArrayList<FontReportQuery>()
        val legacyQueries = AtomicInteger()
        val nextQueryGate = AtomicReference<FontRefreshGate?>()
        fun record(page: Int, requestedFamily: String = "Requested page ${page + 1}"): DocumentFontUsage {
            val usage = DocumentFontUsage(documentFontGeneration, page, DocumentFontUsageScope.CURRENT_LAYOUT_PRIMARY_FACES,
                listOf(DocumentFontObservation(requestedFamily, 400, false,
                    "Resolved page ${page + 1}", "Regular", 400, false, "a".repeat(64), 0, false, false,
                    familyMatch = DocumentFontFamilyMatch.SUBSTITUTE,
                    faceMatch = DocumentFontFaceMatch.EXACT_ATTRIBUTES)), truncated = false)
            reports[page] = usage
            latest.set(usage)
            return usage
        }
        fun clearReports() { reports.clear() }
        override fun documentFontUsage(signal: CancellationSignal): DocumentFontUsage? {
            signal.throwIfCanceled()
            legacyQueries.incrementAndGet()
            return latest.get()
        }
        override fun documentFontUsage(preferredPage: Int, signal: CancellationSignal): DocumentFontUsage? {
            signal.throwIfCanceled()
            val last = latest.get()
            val selected = reports[preferredPage] ?: last
            queries.add(FontReportQuery(preferredPage, last?.page, selected?.page))
            // Keep the captured old value even if cancellation arrives during backend work.
            // The real model must reject it after the existing worker gate is released.
            nextQueryGate.getAndSet(null)?.block()
            return selected
        }
    }

    private class AtomicFontReportSession(generation: String, body: String) :
        FontReportSession(generation, body), DocumentFontPageRenderingSession {
        lateinit var atomicRenderer: (Int, Int, ThemeSettings, CancellationSignal) -> RenderedFontPage
        override fun renderPageWithFontUsage(index: Int, width: Int, settings: ThemeSettings,
            signal: CancellationSignal): RenderedFontPage = atomicRenderer(index, width, settings, signal)
    }

    private data class FontRefreshSource(val file: File, val bytes: ByteArray, val hash: String)
    private data class FontRefreshPose(val hash: String?, val source: Uri?, val title: String,
        val page: Int, val anchor: Int, val fraction: Float, val viewport: ViewportState,
        val textPosition: TextPosition, val text: String?)

    /** Test-local ownership only: real admission, state writes, scope cancellation and session closes. */
    private class FontRefreshFixture : java.io.Closeable {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = ReaderPersistenceTest.ScopedContext(instrumentation.targetContext)
        private val store = DocumentStore(context)
        private val sources = DocumentSources(context)
        private val application = object : Application() { init { attachBaseContext(context) } }
        private val owner = ViewModelStore()
        private lateinit var reader: ReaderModel
        private val sessions = CopyOnWriteArrayList<FontRefreshSession>()
        private val gates = CopyOnWriteArrayList<FontRefreshGate>()
        val acquisitions = AtomicInteger()
        val snapshotReleases = AtomicInteger()
        val acquiredGenerations = CopyOnWriteArrayList<String>()
        val initialGeneration: String
        private var closed = false
        init {
            try {
                instrumentation.runOnMainSync {
                    reader = ReaderModel(application, store, sources)
                    owner.put("font-reader", reader)
                    reader.setRenderWidth(0)
                }
                await { it.compoundSettingsReady && it.documentFontsState.ready && it.documentFontsState.inventory != null }
                var generation = ""
                act { generation = requireNotNull(it.documentFontsState.inventory).generation }
                initialGeneration = generation
            } catch (failure: Throwable) {
                try { closeOwned(verify = false) } catch (cleanup: Throwable) {
                    if (cleanup !== failure) failure.addSuppressed(cleanup)
                }
                throw failure
            }
        }
        fun act(action: (ReaderModel) -> Unit) = instrumentation.runOnMainSync { action(reader) }
        fun await(ready: (ReaderModel) -> Boolean) = awaitCondition("Font model did not settle") {
            var result = false
            act { assertNull(it.error); result = ready(it) }
            result
        }
        fun awaitCondition(message: String, ready: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 15_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (ready()) return
                SystemClock.sleep(10)
            }
            fail(message)
        }
        fun gate() = FontRefreshGate().also(gates::add)
        fun session(generation: String, fonts: DocumentFontSnapshot? = null,
            body: String = "Retained document text."): FontRefreshSession = FontRefreshSession(generation, body, fonts).also { value ->
            value.prepare = { snapshot, signal ->
                signal.throwIfCanceled()
                val next = session(snapshot.generation, snapshot, body)
                PreparedFontSession(next, next.info, snapshot.generation)
            }
            sessions.add(value)
        }
        fun reportingSession(body: String = "Retained font report text.", fonts: DocumentFontSnapshot? = null): FontReportSession =
            FontReportSession(fonts?.generation ?: initialGeneration, body, fonts).also { value ->
                value.prepare = { snapshot, signal ->
                    signal.throwIfCanceled()
                    val next = session(snapshot.generation, snapshot, body)
                    PreparedFontSession(next, next.info, snapshot.generation)
                }
                sessions.add(value)
            }
        fun atomicReportingSession(body: String = "Retained atomic font report text."): AtomicFontReportSession =
            AtomicFontReportSession(initialGeneration, body).also { value ->
                value.prepare = { snapshot, signal ->
                    signal.throwIfCanceled()
                    val next = session(snapshot.generation, snapshot, body)
                    PreparedFontSession(next, next.info, snapshot.generation)
                }
                sessions.add(value)
            }
        fun snapshot(generation: String): DocumentFontSnapshot {
            val index = acquisitions.incrementAndGet()
            acquiredGenerations.add(generation)
            val directory = File(context.root, "font-snapshot-$index").apply { check(mkdirs()) }
            val manifest = File(directory, "manifest").apply { writeText(generation) }
            return DocumentFontSnapshot(generation, directory, manifest, emptyList()) {
                snapshotReleases.incrementAndGet()
                check(directory.deleteRecursively())
            }
        }
        fun open(session: FontRefreshSession, fontsUnavailable: Boolean = false,
            retentionWarning: String? = null, afterDispatch: () -> Unit = {}): FontRefreshSource {
            val file = File(context.root, "font-document-${java.util.UUID.randomUUID()}.txt").apply { writeText(session.body) }
            val bytes = file.readBytes()
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
            val uri = Uri.fromFile(file)
            act { model -> model.openPreparedDocument(uri) { _, signal ->
                signal.throwIfCanceled()
                PreparedDocument(hash, file.length(), file.name, session.info.mimeType, session, uri, null,
                    retentionWarning = retentionWarning,
                    fontGeneration = if (fontsUnavailable) null else session.documentFontGeneration,
                    fontsUnavailable = fontsUnavailable)
            } }
            afterDispatch()
            await { it.documentHash == hash && !it.loading && it.info != null }
            act { it.loadText() }
            await { !it.textLoading && it.text == session.body }
            return FontRefreshSource(file, bytes, hash)
        }
        private fun capturePose(model: ReaderModel) = FontRefreshPose(model.documentHash, model.source,
            model.currentTitle, model.page, model.anchorPage, model.pageFraction, model.viewport, model.textPosition, model.text)
        fun pose(): FontRefreshPose {
            lateinit var result: FontRefreshPose
            act { result = capturePose(it) }
            return result
        }
        fun assertPose(expected: FontRefreshPose) {
            assertEquals(expected, pose())
            act { assertSame("Refresh retains already-extracted text", expected.text, it.text) }
        }
        fun awaitClosed(session: FontRefreshSession) {
            assertTrue("Owned session did not close", session.closed.await(10, TimeUnit.SECONDS))
            assertEquals(1, session.closes.get())
        }
        override fun close() = closeOwned(verify = true)
        private fun closeOwned(verify: Boolean) {
            if (closed) return
            closed = true
            var failure: Throwable? = null
            fun attempt(action: () -> Unit) {
                try { action() } catch (caught: Throwable) {
                    if (failure == null) failure = caught
                    else if (failure !== caught) requireNotNull(failure).addSuppressed(caught)
                }
            }
            gates.forEach { it.release.countDown() }
            var job: Job? = null
            var expected: FontRefreshPose? = null
            attempt {
                instrumentation.runOnMainSync {
                    try {
                        if (this::reader.isInitialized) {
                            job = reader.viewModelScope.coroutineContext[Job]
                            if (verify) { expected = capturePose(reader); reader.flushDocumentState() }
                        }
                    } finally { owner.clear() }
                }
            }
            attempt { runBlocking { withTimeout(15_000) { job?.join() } } }
            expected?.let { pose -> pose.hash?.let { hash ->
                attempt { awaitCondition("Final owned reading pose was not saved") {
                    store.get(hash)?.state?.let { state -> state.page == pose.anchor && state.pageFraction == pose.fraction &&
                        state.viewport == pose.viewport && state.textPosition == pose.textPosition } == true
                } }
            } }
            sessions.forEach { session -> attempt { awaitClosed(session) } }
            attempt { assertEquals("Every acquired snapshot is released once", acquisitions.get(), snapshotReleases.get()) }
            attempt { store.close() }
            attempt { sources.close() }
            attempt { context.clear() }
            failure?.let { throw it }
        }
    }
}
