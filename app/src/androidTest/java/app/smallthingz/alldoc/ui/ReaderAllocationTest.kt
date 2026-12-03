package app.smallthingz.alldoc.ui

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.net.Uri
import android.os.CancellationSignal
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentNotes
import app.smallthingz.alldoc.engine.DocumentNote
import app.smallthingz.alldoc.engine.DocumentOutlineEntry
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextSelection
import app.smallthingz.alldoc.engine.TextBoundary
import app.smallthingz.alldoc.engine.TextBox
import app.smallthingz.alldoc.engine.SheetCellRange
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.engine.WorkbookInfo
import app.smallthingz.alldoc.sources.DocumentSources
import app.smallthingz.alldoc.sources.OwnedHeadlessGuard
import app.smallthingz.alldoc.state.DocumentStore
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.BitmapTheme
import app.smallthingz.alldoc.theme.RegionThemeContext
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.Closeable
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import app.smallthingz.alldoc.state.AppTheme
import smallthingz.ui.animation.view.ViewColorTransition
import smallthingz.ui.components.NativeMaterialButtonView

@RunWith(AndroidJUnit4::class)
class ReaderAllocationTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private fun main(action: () -> Unit) = instrumentation.runOnMainSync { action() }

    @Test fun continuousDocumentsRejectPresentAndKeepTextUntilNormalIsSelected() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.READER_CONTINUOUS_VIEW)
        val closes = AtomicInteger()
        Fixture(closes).use { fixture ->
            main {
                // Match MarkdownSession's capability contract while retaining the isolated model/session fixture.
                val info = requireNotNull(fixture.reader.info).copy(continuous = true, reflowable = true)
                ReaderModel::class.java.getDeclaredMethod("setInfo", DocumentInfo::class.java)
                    .apply { isAccessible = true }.invoke(fixture.reader, info)
                fixture.session.info = info
                assertFalse(fixture.reader.canPresent)
                fixture.reader.chooseTextView()
            }
            fixture.await { it.text == "Recovered text" && !it.textLoading }
            main {
                assertTrue(fixture.reader.textMode)
                fixture.reader.choosePageView(true)
                assertFalse("An unavailable Present action must not change the page layout", fixture.reader.horizontalPages)
                assertTrue("A stale Present callback must not leave the chosen Text view", fixture.reader.textMode)
                fixture.reader.choosePageView(false)
                assertFalse("Normal remains available for the styled continuous surface", fixture.reader.textMode)
                assertFalse(fixture.reader.horizontalPages)
                fixture.reader.setHorizontalPages(true)
                assertFalse("The alternate model entry must enforce the same capability", fixture.reader.horizontalPages)
                assertEquals("Recovered text", fixture.reader.text)
                assertEquals(fixture.hash, fixture.reader.documentHash)
                assertNull(fixture.reader.error)
            }
        }
        assertEquals(1, closes.get())
    }

    @Test fun backgroundNotesRecreationDoesNotRestartMetadataAndForegroundResumesCancelledWork() {
        val closes = AtomicInteger()
        val entered = CountDownLatch(2)
        val cancelled = CountDownLatch(2)
        val release = CountDownLatch(1)
        val notesCalls = AtomicInteger()
        val contentsCalls = AtomicInteger()
        val blocking = java.util.concurrent.atomic.AtomicBoolean(true)
        Fixture(closes).use { fixture ->
            try {
                var paneActive = true
                val composed = AtomicInteger()
                val notesLoaded = ReaderModel::class.java.getDeclaredField("notesLoaded").apply { isAccessible = true }
                val contentsLoaded = ReaderModel::class.java.getDeclaredField("contentsLoaded").apply { isAccessible = true }
                main {
                    assertTrue(requireNotNull(fixture.reader.info).supportsNotes)
                    assertTrue(requireNotNull(fixture.reader.info).supportsOutline)
                    assertFalse(notesLoaded.getBoolean(fixture.reader))
                    assertFalse(contentsLoaded.getBoolean(fixture.reader))
                    fixture.session.beforeMetadata = { kind, signal ->
                        if (kind == "notes") {
                            if (notesCalls.incrementAndGet() == 1) throw java.io.IOException("Controlled notes failure")
                        } else contentsCalls.incrementAndGet()
                        // Independent model IO tasks; the fake session does not serialize metadata reads.
                        if (blocking.get()) {
                            signal.setOnCancelListener { cancelled.countDown() }
                            entered.countDown()
                            check(release.await(5, TimeUnit.SECONDS)) { "Controlled metadata worker was not released" }
                        }
                        signal.throwIfCanceled()
                    }
                }
                launchReaderTestActivity().use { scenario ->
                    lateinit var route: NativeReaderDocumentRoute
                    var collector: Job? = null
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        activity.setContentView(route.view)
                        collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(paneActive) } }
                        route.bind(paneActive)
                        route.view.postOnAnimation { composed.set(1) }
                    }
                    main { fixture.reader.setRenderWidth(720) }
                    fixture.await { it.bitmap != null && it.notesLoadFailed && !it.notesLoading && it.notes.hasContent }
                    main {
                        assertEquals(1, notesCalls.get())
                        // A real failed load creates the warning content that makes the Notes pane eligible.
                        fixture.reader.setNotesVisible(true)
                    }
                    assertTrue("Initial Contents and the explicit Notes retry must enter", entered.await(5, TimeUnit.SECONDS))
                    fixture.await { composed.get() == 1 && notesPaneVisible(route.view) }
                    var jobs = emptyList<Job>()
                    main {
                        assertEquals(2, notesCalls.get())
                        assertEquals(1, contentsCalls.get())
                        jobs = listOf("annotating", "outlining").map { name ->
                            val task = ReaderModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(fixture.reader)
                            requireNotNull(task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as? Job)
                        }
                        fixture.reader.setAppVisible(false)
                        paneActive = false
                        route.bind(false)
                    }
                    assertTrue("Backgrounding must cancel both actual session signals", cancelled.await(5, TimeUnit.SECONDS))
                    release.countDown()
                    runBlocking { withTimeout(5_000) { jobs.forEach { it.join() } } }
                    main {
                        assertTrue(fixture.reader.notesVisible && fixture.reader.notes.hasContent)
                        assertTrue("Cancellation retains the actual earlier failure", fixture.reader.notesLoadFailed)
                        assertFalse(fixture.reader.notesLoading)
                        assertFalse(fixture.reader.contentsLoading)
                        assertFalse(notesLoaded.getBoolean(fixture.reader))
                        assertFalse(contentsLoaded.getBoolean(fixture.reader))
                        assertTrue(fixture.reader.notes.entries.isEmpty())
                        assertTrue(fixture.reader.outline.isEmpty())
                    }
                    scenario.onActivity { activity ->
                        route.dispose()
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        activity.setContentView(route.view)
                        route.bind(false)
                        route.view.postOnAnimation { composed.set(2) }
                    }
                    fixture.await { composed.get() == 2 && notesPaneVisible(route.view) }
                    main {
                        assertEquals("Hidden recreation must not restart cancelled Notes work", 2, notesCalls.get())
                        assertEquals(1, contentsCalls.get())
                        assertFalse(fixture.reader.notesLoading)
                        assertFalse(notesLoaded.getBoolean(fixture.reader))
                        blocking.set(false)
                        paneActive = true
                        fixture.reader.setAppVisible(true)
                        route.bind(true)
                    }
                    fixture.await { notesLoaded.getBoolean(it) && contentsLoaded.getBoolean(it) && !it.notesLoading && !it.contentsLoading }
                    main {
                        assertEquals("Foreground resume must not depend on rerunning the same-key pane effect", 3, notesCalls.get())
                        assertEquals(2, contentsCalls.get())
                        assertFalse(fixture.reader.notesLoadFailed)
                        assertEquals("Recovered notes", fixture.reader.notes.entries.single().text)
                        assertEquals("Chapter", fixture.reader.outline.single().title)
                        assertEquals(fixture.hash, fixture.reader.documentHash)
                        assertNull(fixture.reader.error)
                        assertEquals(0, closes.get())
                    }
                    scenario.onActivity { collector?.cancel(); route.dispose() }
                }
            } finally { release.countDown() } // Release blocked workers before Fixture.close joins them.
        }
        assertEquals("All metadata jobs must release their session leases", 1, closes.get())
    }

    private fun notesPaneVisible(view: android.view.View): Boolean {
        if (view is NativeReaderNotesPane) return view.visibility == android.view.View.VISIBLE && view.isAttachedToWindow
        if (view is android.view.ViewGroup) for (index in 0 until view.childCount) {
            if (notesPaneVisible(view.getChildAt(index))) return true
        }
        return false
    }

    @Test fun retainedWorksheetResumesCancelledMetadataWithoutRerenderingOnForegroundOrReaderReturn() {
        launchReaderTestActivity().use {
            for (background in listOf(true, false)) {
                val closes = AtomicInteger()
                val entered = CountDownLatch(2)
                val cancelled = CountDownLatch(2)
                val release = CountDownLatch(1)
                val notesCalls = AtomicInteger()
                val contentsCalls = AtomicInteger()
                val renders = AtomicInteger()
                Fixture(closes, sheetSelection = true).use { fixture ->
                    try {
                        main {
                            fixture.session.beforeSheet = { _, _, _ -> renders.incrementAndGet() }
                            fixture.session.beforeMetadata = { kind, signal ->
                                val call = if (kind == "notes") notesCalls.incrementAndGet() else contentsCalls.incrementAndGet()
                                if (call == 1) {
                                    signal.setOnCancelListener { cancelled.countDown() }
                                    entered.countDown()
                                    check(release.await(5, TimeUnit.SECONDS)) { "Controlled worksheet metadata was not released" }
                                }
                                signal.throwIfCanceled()
                            }
                            // The fixture replaces a PDF session after open. Run the normal workbook
                            // admission before requesting sheet 0; the initial selection is still -1.
                            fixture.reader.setAppVisible(true)
                        }
                        fixture.await { it.workbook != null && it.sheetGeometry?.sheet?.index == it.sheetPosition.sheet }
                        main {
                            assertEquals("Workbook admission resolves its actual active sheet", 0, fixture.reader.sheetPosition.sheet)
                            assertNull("Geometry discovery alone must not publish pixels", fixture.reader.sheetFrame)
                            assertEquals(0, renders.get())
                            fixture.reader.requestSheetViewport(SheetViewport(0, 0.0, 0.0, 1.0, 600, 800))
                        }
                        assertTrue("Visible worksheet must discover both metadata types", entered.await(5, TimeUnit.SECONDS))
                        lateinit var retained: Bitmap
                        var jobs = emptyList<Job>()
                        main {
                            assertTrue(fixture.reader.sheetMode)
                            assertNull(fixture.reader.bitmap)
                            assertNull(fixture.reader.text)
                            retained = requireNotNull(fixture.reader.sheetFrame).bitmap
                            jobs = listOf("annotating", "outlining").map { name ->
                                val task = ReaderModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(fixture.reader)
                                requireNotNull(task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as? Job)
                            }
                            if (background) fixture.reader.setAppVisible(false) else assertTrue(fixture.reader.showReader(false))
                        }
                        assertTrue("Leaving the visible worksheet must cancel both signals", cancelled.await(5, TimeUnit.SECONDS))
                        release.countDown()
                        runBlocking { withTimeout(5_000) { jobs.forEach { it.join() } } }
                        main {
                            // Retained callbacks must not bypass either background or Home admission.
                            fixture.reader.loadNotes()
                            fixture.reader.loadContents()
                            assertFalse(fixture.reader.notesLoading)
                            assertFalse(fixture.reader.contentsLoading)
                            assertEquals(1, notesCalls.get())
                            assertEquals(1, contentsCalls.get())
                            assertTrue(fixture.reader.notes.entries.isEmpty())
                            assertTrue(fixture.reader.outline.isEmpty())
                            if (background) fixture.reader.setAppVisible(true) else assertTrue(fixture.reader.showReader(true))
                        }
                        fixture.await { it.notes.entries.isNotEmpty() && it.outline.isNotEmpty() && !it.notesLoading && !it.contentsLoading }
                        main {
                            assertEquals(2, notesCalls.get())
                            assertEquals(2, contentsCalls.get())
                            assertEquals("Recovered notes", fixture.reader.notes.entries.single().text)
                            assertEquals("Chapter", fixture.reader.outline.single().title)
                            assertSame("The unchanged visible sheet remains published", retained, fixture.reader.sheetFrame?.bitmap)
                            assertEquals("Metadata resumption must not require another sheet render", 1, renders.get())
                            assertEquals(fixture.hash, fixture.reader.documentHash)
                            assertNull(fixture.reader.error)
                            assertNull(fixture.reader.sheetsError)
                        }
                    } finally { release.countDown() }
                }
                assertEquals("Both metadata jobs release their session leases", 1, closes.get())
            }
        }
    }

    @Test fun addingASecondViewportPatchRebudgetsAnUnchangedFirstRequest() {
        val closes = AtomicInteger()
        Fixture(closes, pages = 2).use { fixture ->
            main {
                fixture.reader.setAppearance(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ORIGINAL))
                fixture.reader.requestVisiblePages(0..1)
                fixture.reader.setRenderWidth(720)
            }
            fixture.await { it.pageImages.keys.containsAll(listOf(0, 1)) }
            val wanted = PageRegion(.1f, .1f, .7f, .7f, 2048, 2048)
            main { fixture.reader.requestVisibleRegions(mapOf(0 to wanted)) }
            fixture.await { it.pageDetails[0]?.bitmap?.allocationByteCount == 16 * 1024 * 1024 && detailJob(it)?.isActive != true }
            lateinit var original: Bitmap
            main {
                original = requireNotNull(fixture.reader.pageDetails[0]).bitmap
                fixture.reader.requestVisibleRegions(mapOf(0 to wanted, 1 to wanted))
            }
            fixture.await { reader -> reader.pageDetails.size == 2 && reader.pageDetails.values.all {
                it.bitmap.allocationByteCount <= 8 * 1024 * 1024
            } && detailJob(reader)?.isActive != true }
            val calls = fixture.session.regionCalls.toList()
            assertEquals("Both patches must render again under the smaller shared budget", listOf(0, 0, 1), calls.map { it.first })
            assertEquals(wanted, calls.first().second)
            assertTrue(calls.drop(1).all { it.second.width < wanted.width && it.second.height < wanted.height })
            main {
                assertTrue(fixture.reader.pageDetails.values.sumOf { it.bitmap.allocationByteCount.toLong() } <= 16L * 1024 * 1024)
                assertFalse("A previously displayed patch remains valid through its final Compose frame", original.isRecycled)
                repeat(20) { fixture.reader.requestVisibleRegions(mapOf(0 to wanted, 1 to wanted)) }
                assertTrue(detailJob(fixture.reader)?.isActive != true)
                assertNull(fixture.reader.error)
            }
            assertEquals("Unchanged viewport callbacks must not rerender", calls, fixture.session.regionCalls.toList())
        }
        assertEquals(1, closes.get())
    }

    @Test fun supersededHiddenAndReplacedDocumentsRejectLateViewportPixels() {
        for (exit in listOf("superseded", "hidden", "document")) {
            val closes = AtomicInteger()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            Fixture(closes).use { fixture ->
                try {
                    main {
                        fixture.reader.setAppearance(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ORIGINAL))
                        fixture.reader.setRenderWidth(720)
                    }
                    fixture.await { it.bitmap != null && !it.pageLoading }
                    val warm = PageRegion(0f, 0f, .2f, .2f, 64, 64)
                    val pending = PageRegion(.1f, .1f, .6f, .6f, 512, 512)
                    val next = PageRegion(.3f, .3f, .8f, .8f, 384, 384)
                    main { fixture.reader.requestVisibleRegions(mapOf(0 to warm)) }
                    fixture.await { it.pageDetails[0]?.region == pageDetailHalo(warm, 1) && detailJob(it)?.isActive != true }
                    lateinit var retained: Bitmap
                    var late: Bitmap? = null
                    var canceled: CancellationSignal? = null
                    val attempts = AtomicInteger()
                    fixture.session.afterRegion = { _, _, image, signal ->
                        if (attempts.getAndIncrement() == 0) {
                            late = image; canceled = signal
                            entered.countDown()
                            check(release.await(15, TimeUnit.SECONDS))
                        }
                    }
                    lateinit var oldJob: Job
                    var identity = 0L
                    main {
                        retained = requireNotNull(fixture.reader.pageDetails[0]).bitmap
                        identity = fixture.reader.documentId
                        fixture.reader.requestVisibleRegions(mapOf(0 to pending))
                        oldJob = requireNotNull(detailJob(fixture.reader))
                    }
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    main {
                        when (exit) {
                            "superseded" -> fixture.reader.requestVisibleRegions(mapOf(0 to next))
                            "hidden" -> fixture.reader.showReader(false)
                            else -> {
                                val file = File(fixture.context.root, "replacement.fb2").apply {
                                    writeText("<FictionBook><body><section><p>Replacement document</p></section></body></FictionBook>")
                                }
                                fixture.reader.open(Uri.fromFile(file))
                            }
                        }
                        assertTrue(oldJob.isCancelled)
                        assertTrue(requireNotNull(canceled).isCanceled)
                        if (exit != "document") assertSame(retained, fixture.reader.pageDetails[0]?.bitmap)
                    }
                    if (exit == "document") {
                        fixture.await { it.currentTitle == "replacement.fb2" && it.info != null && !it.loading }
                        main {
                            assertTrue(fixture.reader.pageDetails.isEmpty())
                            fixture.reader.requestVisibleRegions(mapOf(0 to pending), identity)
                            assertTrue("An old view cannot repopulate the replacement document", fixture.reader.pageDetails.isEmpty())
                        }
                    }
                    assertEquals("Canceled native work remains serialized until it returns", 2, fixture.session.regionCalls.size)
                    release.countDown()
                    runBlocking { withTimeout(15_000) { oldJob.join() } }
                    assertTrue("An unpublished late viewport must be recycled", requireNotNull(late).isRecycled)
                    if (exit == "hidden") {
                        main {
                            assertFalse(fixture.reader.readerVisible)
                            assertSame(retained, fixture.reader.pageDetails[0]?.bitmap)
                            assertEquals(2, fixture.session.regionCalls.size)
                            fixture.reader.showReader(true)
                        }
                        fixture.await { it.pageDetails[0]?.region == pageDetailHalo(pending, 1) && detailJob(it)?.isActive != true }
                    } else if (exit == "superseded") {
                        fixture.await { it.pageDetails[0]?.region == pageDetailHalo(next, 1) && detailJob(it)?.isActive != true }
                    } else fixture.await { closes.get() == 1 && it.bitmap != null && !it.pageLoading }
                    main {
                        assertNull(fixture.reader.error)
                        assertFalse(retained.isRecycled)
                        assertTrue(fixture.reader.pageDetails.values.none { it.bitmap === late })
                        if (exit == "document") assertTrue(fixture.reader.pageDetails.isEmpty())
                    }
                } finally { release.countDown() }
            }
            assertEquals(1, closes.get())
        }
    }

    @Test fun failedViewportDetailKeepsPixelsAndRetriesThroughItsVisibleControl() {
        val closes = AtomicInteger()
        Fixture(closes).use { fixture ->
            main {
                fixture.reader.setAppearance(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ORIGINAL))
                fixture.reader.setRenderWidth(720)
            }
            fixture.await { it.bitmap != null && !it.pageLoading }
            val warm = PageRegion(0f, 0f, 1f, 1f, 128, 160)
            val wanted = warm.copy(width = 256, height = 320)
            main { fixture.reader.requestVisibleRegions(mapOf(0 to warm)) }
            fixture.await { it.pageDetails[0]?.region == warm && detailJob(it)?.isActive != true }
            val attempts = AtomicInteger()
            fixture.session.before = { kind -> if (kind == "region" && attempts.incrementAndGet() == 1)
                throw java.io.IOException("Controlled viewport failure") }
            lateinit var base: Bitmap
            lateinit var patch: Bitmap
            main {
                base = requireNotNull(fixture.reader.bitmap)
                patch = requireNotNull(fixture.reader.pageDetails[0]).bitmap
                fixture.reader.requestVisibleRegions(mapOf(0 to wanted))
            }
            fixture.await { 0 in it.failedPages && detailJob(it)?.isActive != true }
            main {
                assertSame(base, fixture.reader.bitmap)
                assertSame(patch, fixture.reader.pageDetails[0]?.bitmap)
                assertNull("Detail failure stays inline", fixture.reader.error)
                repeat(20) { fixture.reader.requestVisibleRegions(mapOf(0 to wanted)) }
                assertEquals("A failed viewport must wait for explicit retry", 1, attempts.get())
            }
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                lateinit var failedState: NativeReaderPagesState
                var callbackAllowed = true // Read and changed only on the Activity thread.
                val retryDispatches = AtomicInteger()
                scenario.onActivity { activity ->
                    pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                        allowed = { callbackAllowed && it == fixture.reader.documentId }, visiblePages = { _, _ -> },
                        position = { _, _, _ -> }, viewport = { _, _ -> }, gestureEnd = {},
                        zoomAnimation = { _, _ -> }, currentPage = { _, _ -> }, navigationSettled = {},
                        scrollDirection = { _, _ -> }, tap = {}, revealControls = { false },
                        retryPage = { id, page -> retryDispatches.incrementAndGet(); fixture.reader.retryPage(page, id) }, readText = null,
                        requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> }))
                    activity.setContentView(pages)
                    failedState = NativeReaderPagesState(
                        identity = fixture.reader.documentId, count = 1, page = 0, fraction = 0f,
                        viewport = ViewportState(), positionRevision = 0L, images = fixture.reader.pageImages,
                        aspects = emptyMap(), details = fixture.reader.pageDetails, text = emptyMap(),
                        failedPages = fixture.reader.failedPages, searchHighlight = null, horizontal = false,
                        active = true, accessiblePageText = false, retainInactiveRegions = false,
                        paper = android.graphics.Color.WHITE, leadingInset = 0, trailingInset = 0,
                        selectionInsets = ReaderSelectionToolbarInsets())
                    pages.bind(failedState)
                }
                val deadline = SystemClock.uptimeMillis() + 5_000
                var failedRow: android.view.View? = null
                while (failedRow == null && SystemClock.uptimeMillis() < deadline) {
                    scenario.onActivity {
                        failedRow = (0 until pages.childCount).map(pages::getChildAt).firstOrNull {
                            it.contentDescription == "Page 1, Detail unavailable"
                        }
                    }
                    if (failedRow == null) SystemClock.sleep(20)
                }
                val row = requireNotNull(failedRow) { "Retained detail failure must expose its state" }
                scenario.onActivity { activity ->
                    val retry = nativeTestViews(row).filterIsInstance<NativeMaterialButtonView>()
                        .single { it.label.getText() == "Retry page 1" }
                    fun assertRetryState(enabled: Boolean, ink: Int) {
                        assertSame("Rebinding keeps the failed page", row, pages.getChildAt(0))
                        assertSame("Rebinding keeps its Retry", retry,
                            nativeTestViews(row).filterIsInstance<NativeMaterialButtonView>()
                                .single { it.label.getText() == "Retry page 1" })
                        assertTrue(retry.isAttachedToWindow && retry.isShown)
                        assertEquals(enabled, retry.isEnabled)
                        val node = requireNotNull(retry.createAccessibilityNodeInfo()) {
                            "The mounted Retry must expose an accessibility node"
                        }
                        try { assertEquals("Mounted Retry exposes its final admission", enabled, node.isEnabled) }
                        finally { node.recycle() }
                        // Settle only this retained control's paint, as in ReaderTextRecoveryTest.
                        (NativeMaterialButtonView::class.java.getDeclaredField("colorMotion")
                            .apply { isAccessible = true }.get(retry) as ViewColorTransition).doFrame(Long.MAX_VALUE)
                        assertEquals("Retry paints the final enabled/disabled semantic ink", ink,
                            NativeMaterialButtonView::class.java.getDeclaredField("displayedInk")
                                .apply { isAccessible = true }.getInt(retry))
                        if (!enabled) assertFalse("Disabled Retry rejects activation", retry.performClick())
                        assertEquals("No bind or rejected click dispatches Retry", 0, retryDispatches.get())
                        assertEquals("The failed detail still waits for its explicit action", 1, attempts.get())
                        assertSame(base, fixture.reader.bitmap)
                        assertSame(patch, fixture.reader.pageDetails[0]?.bitmap)
                    }
                    val light = NativeReaderTheme.palette(activity, AppTheme.LIGHT)
                    val dark = NativeReaderTheme.palette(activity, AppTheme.DARK)
                    val lightControls = NativeControlStyle(light).palette
                    val darkControls = NativeControlStyle(dark).palette
                    pages.applyPalette(light)
                    assertRetryState(true, lightControls.onAccent)
                    // Admission may revoke between publications. The callback must still reject it;
                    // only the following bind promises disabled paint and performClick=false.
                    callbackAllowed = false
                    retry.performClick()
                    assertEquals("A revoked callback cannot dispatch before rebind", 0, retryDispatches.get())
                    pages.bind(failedState)
                    assertRetryState(false, lightControls.muted)
                    callbackAllowed = true
                    assertRetryState(false, lightControls.muted)
                    // State changes first; a subsequent theme bind must not enable retained pixels.
                    pages.bind(failedState.copy(active = false, retainInactiveRegions = true))
                    assertRetryState(false, lightControls.muted)
                    pages.applyPalette(dark)
                    assertRetryState(false, darkControls.muted)
                    for (paper in listOf(android.graphics.Color.BLACK, android.graphics.Color.WHITE)) {
                        pages.bind(failedState.copy(active = false, retainInactiveRegions = true, paper = paper))
                        assertRetryState(false, darkControls.muted)
                    }
                    // Active alone is insufficient: the callback owner still denies admission.
                    callbackAllowed = false
                    pages.bind(failedState)
                    assertRetryState(false, darkControls.muted)
                    pages.applyPalette(light)
                    assertRetryState(false, lightControls.muted)
                    // Restoring the callback does not implicitly execute or rebind the button.
                    callbackAllowed = true
                    assertRetryState(false, lightControls.muted)
                    pages.bind(failedState)
                    assertRetryState(true, lightControls.onAccent)
                }
                clickVisibleControl("Retry page 1")
                fixture.await { it.pageDetails[0]?.region == wanted && it.failedPages.isEmpty() && detailJob(it)?.isActive != true }
                scenario.onActivity {
                    pages.bind(failedState.copy(images = fixture.reader.pageImages, details = fixture.reader.pageDetails,
                        failedPages = fixture.reader.failedPages))
                    assertSame(row, pages.getChildAt(0))
                    assertEquals("Page 1, Ready", row.contentDescription)
                    assertEquals("Ready", androidx.core.view.ViewCompat.getStateDescription(row))
                    assertFalse(nativeTestViews(row).any { it.isShown &&
                        it is smallthingz.ui.components.NativeMaterialButtonView && it.label.getText() == "Retry page 1" })
                }
                main {
                    assertSame(base, fixture.reader.bitmap)
                    assertNotSame(patch, fixture.reader.pageDetails[0]?.bitmap)
                    assertFalse(patch.isRecycled)
                    assertEquals(2, attempts.get())
                    assertEquals("Only the final admitted control dispatched Retry", 1, retryDispatches.get())
                    assertNull(fixture.reader.error)
                }
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                try {
                    fixture.session.before = { kind -> if (kind == "region") {
                        entered.countDown()
                        check(release.await(15, TimeUnit.SECONDS))
                        throw java.io.IOException("Late cancelled viewport failure")
                    } }
                    lateinit var oldJob: Job
                    main {
                        fixture.reader.requestVisibleRegions(mapOf(0 to wanted.copy(width = 384, height = 480)))
                        oldJob = requireNotNull(detailJob(fixture.reader))
                    }
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    val next = File(fixture.context.root, "next-region.fb2").apply { writeText("<FictionBook><body><section><p>Replacement</p></section></body></FictionBook>") }
                    main {
                        fixture.reader.open(Uri.fromFile(next))
                        assertTrue(oldJob.isCancelled)
                    }
                    release.countDown()
                    runBlocking { withTimeout(15_000) { oldJob.join() } }
                    fixture.await { it.currentTitle == "next-region.fb2" && it.info != null && !it.loading && it.bitmap != null }
                    main { assertTrue(fixture.reader.failedPages.isEmpty()); assertNull(fixture.reader.error) }
                } finally { release.countDown(); scenario.onActivity { pages.dispose() } }
            }
        }
        assertEquals("Region requests release their session lease", 1, closes.get())
    }

    @Test fun diagramCaptureWaitsForRequestedDetailPublication() {
        val closes = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        Fixture(closes, isolatedCache = true).use { fixture ->
            try {
                main {
                    fixture.reader.setAppearance(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ORIGINAL))
                    fixture.reader.setRenderWidth(720)
                }
                fixture.await { it.bitmap != null && !it.pageLoading }
                val wanted = PageRegion(.25f, 0f, .75f, 1f, 512, 1024)
                fixture.session.afterRegion = { _, _, _, _ ->
                    entered.countDown()
                    check(release.await(15, TimeUnit.SECONDS))
                }
                main {
                    // Layout knows the zoom demand before the coalesced callback has submitted it.
                    assertFalse(diagramPaintDetailAdmission(fixture.reader, wanted).ready)
                    fixture.reader.requestVisibleRegions(mapOf(0 to wanted))
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                main {
                    val observed = diagramPaintDetailAdmission(fixture.reader, wanted)
                    assertTrue(observed.workerPending)
                    assertNull(observed.detail)
                    assertFalse("A displayed base cannot qualify a pending zoom tile", observed.ready)
                }
                release.countDown()
                fixture.await { diagramPaintDetailAdmission(it, wanted).ready }
                main {
                    val observed = diagramPaintDetailAdmission(fixture.reader, wanted)
                    assertFalse(observed.workerPending)
                    assertTrue(pageDetailCovers(requireNotNull(observed.detail).region, wanted, 1))
                    assertNull(fixture.reader.error)
                }
                assertEquals(1, fixture.session.regionCalls.size)
            } finally { release.countDown() }
        }
        assertEquals(1, closes.get())
    }

    @Test fun diagramCaptureRejectsZoomDemandAndLateDetailAtFit() {
        // Both publication orders matter: before the delayed empty callback and after its cancellation.
        for (publishBeforeEmpty in listOf(true, false)) {
            val closes = AtomicInteger()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            Fixture(closes, isolatedCache = true).use { fixture ->
                try {
                    main {
                        fixture.reader.setAppearance(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ORIGINAL))
                        fixture.reader.setRenderWidth(720)
                    }
                    fixture.await { it.bitmap != null && !it.pageLoading }
                    val zoom = PageRegion(.25f, 0f, .75f, 1f, 512, 1024)
                    var late: Bitmap? = null
                    fixture.session.afterRegion = { _, _, bitmap, _ ->
                        late = bitmap
                        entered.countDown()
                        check(release.await(15, TimeUnit.SECONDS))
                    }
                    main { fixture.reader.requestVisibleRegions(mapOf(0 to zoom)) }
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    lateinit var pending: Job
                    main {
                        pending = requireNotNull(detailJob(fixture.reader))
                        // Emulate the fit geometry's null demand while the callback still holds zoom.
                        assertFalse(diagramPaintDetailAdmission(fixture.reader, null).ready)
                        if (!publishBeforeEmpty) fixture.reader.requestVisibleRegions(emptyMap())
                    }
                    release.countDown()
                    runBlocking { withTimeout(15_000) { pending.join() } }
                    main {
                        if (publishBeforeEmpty) {
                            assertSame(late, fixture.reader.pageDetails[0]?.bitmap)
                            assertFalse("A late zoom tile is not a settled fit", diagramPaintDetailAdmission(fixture.reader, null).ready)
                            fixture.reader.requestVisibleRegions(emptyMap())
                        } else {
                            assertTrue("Cancelled unpublished pixels must retire", requireNotNull(late).isRecycled)
                        }
                        assertTrue(diagramPaintDetailAdmission(fixture.reader, null).ready)
                        assertNull(fixture.reader.pageDetails[0])
                        assertNull(fixture.reader.error)
                    }
                    assertEquals("Empty fit demand must not start another detail", 1, fixture.session.regionCalls.size)
                } finally { release.countDown() }
            }
            assertEquals(1, closes.get())
        }
    }

    private fun detailJob(reader: ReaderModel): Job? {
        val task = ReaderModel::class.java.getDeclaredField("detailing").apply { isAccessible = true }.get(reader)
        return task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as Job?
    }

    @Test fun changingAppearanceRebuildsTheSameViewportWithoutAnotherLayoutCallback() {
        val closes = AtomicInteger()
        Fixture(closes).use { fixture ->
            val appearances = CopyOnWriteArrayList<ThemeSettings>()
            fixture.session.regionAppearance = { appearances += it }
            main {
                fixture.reader.setAppearance(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ORIGINAL))
                fixture.reader.setRenderWidth(720)
            }
            fixture.await { it.bitmap != null && !it.pageLoading }
            val wanted = PageRegion(.1f, .2f, .6f, .7f, 512, 512)
            main { fixture.reader.requestVisibleRegions(mapOf(0 to wanted)) }
            fixture.await { it.pageDetails[0]?.region == pageDetailHalo(wanted, 1) && detailJob(it)?.isActive != true }
            lateinit var first: Bitmap
            val appearance = ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ADAPTIVE)
            main {
                first = requireNotNull(fixture.reader.pageDetails[0]).bitmap
                fixture.reader.setAppearance(appearance)
                assertTrue(fixture.reader.pageDetails.isEmpty())
            }
            fixture.await { it.pageDetails[0]?.region == pageDetailHalo(wanted, 1) && it.pageDetails[0]?.bitmap !== first && detailJob(it)?.isActive != true }
            main {
                assertEquals(listOf(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ORIGINAL), appearance), appearances.toList())
                assertEquals(listOf(0 to pageDetailHalo(wanted, 1), 0 to pageDetailHalo(wanted, 1)), fixture.session.regionCalls.toList())
                assertFalse(first.isRecycled)
                assertNull(fixture.reader.error)
            }
        }
        assertEquals(1, closes.get())
    }

    @Test fun aBaseUpgradeRejectsQueuedOldPolicyDetailAndRetriesTheCurrentPolicy() {
        val closes = AtomicInteger()
        val baseEntered = CountDownLatch(1)
        val releaseBase = CountDownLatch(1)
        val detailEntered = CountDownLatch(1)
        val releaseDetail = CountDownLatch(1)
        Fixture(closes).use { fixture ->
            try {
                fixture.session.trackThemeContexts = true
                main {
                    fixture.reader.setAppearance(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ADAPTIVE))
                    fixture.reader.setRenderWidth(720)
                }
                fixture.await { it.pageImages[0]?.themeContext != null && !it.pageLoading }
                lateinit var originalContext: RegionThemeContext
                main { originalContext = requireNotNull(fixture.reader.pageImages[0]?.themeContext) }
                val contexts = CopyOnWriteArrayList<RegionThemeContext?>()
                val images = CopyOnWriteArrayList<Bitmap>()
                fixture.session.regionContext = { _, context -> contexts += context }
                fixture.session.beforeRender = { _, _, _ ->
                    baseEntered.countDown()
                    check(releaseBase.await(15, TimeUnit.SECONDS))
                }
                fixture.session.afterRegion = { _, _, image, _ ->
                    images += image
                    if (images.size == 1) {
                        detailEntered.countDown()
                        check(releaseDetail.await(15, TimeUnit.SECONDS))
                    }
                }
                main { fixture.reader.setRenderWidth(1440) }
                assertTrue(baseEntered.await(5, TimeUnit.SECONDS))
                val wanted = PageRegion(.1f, .1f, .6f, .6f, 128, 128)
                main { fixture.reader.requestVisibleRegions(mapOf(0 to wanted)) }
                // Let the detail's 100 ms coalescing timer reach the pending base upgrade.
                SystemClock.sleep(150)
                instrumentation.waitForIdleSync()
                assertTrue("A known base upgrade must defer native detail work", contexts.isEmpty())
                releaseBase.countDown()
                fixture.await { it.pageImages[0]?.themeContext?.let { context -> context !== originalContext } == true }
                assertTrue(detailEntered.await(5, TimeUnit.SECONDS))
                main {
                    assertSame("The queued request must capture the newly published base policy",
                        fixture.reader.pageImages[0]?.themeContext, contexts.single())
                    assertTrue(fixture.reader.pageDetails.isEmpty())
                }
                releaseDetail.countDown()
                fixture.await { it.pageDetails[0]?.region == pageDetailHalo(wanted, 1) && detailJob(it)?.isActive != true }
                main {
                    assertEquals("A queued upgrade must need only one native detail render", 1, contexts.size)
                    assertSame(fixture.reader.pageImages[0]?.themeContext, contexts.single())
                    assertSame(images.single(), fixture.reader.pageDetails[0]?.bitmap)
                    assertFalse(images.single().isRecycled)
                    repeat(20) { fixture.reader.requestVisibleRegions(mapOf(0 to wanted)) }
                    assertNull(fixture.reader.error)
                }
                assertEquals(1, fixture.session.regionCalls.size)
                assertEquals("Detail must not reclassify another complete page", 2, fixture.session.themedContexts.size)
            } finally { releaseBase.countDown(); releaseDetail.countDown() }
        }
        assertEquals(1, closes.get())
    }

    @Test fun viewportDetailUsesItsRetainedBasePolicyAndRebuildsOnlyADiscardedPolicy() {
        val closes = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        Fixture(closes, pages = 3).use { fixture ->
            try {
                fixture.session.trackThemeContexts = true
                val details = CopyOnWriteArrayList<Pair<Int, RegionThemeContext?>>()
                fixture.session.regionContext = { index, context -> details += index to context }
                main {
                    fixture.reader.setAppearance(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ADAPTIVE))
                    fixture.reader.requestVisiblePages(0..2)
                    fixture.reader.setRenderWidth(720)
                }
                fixture.await { it.pageImages.keys.containsAll(listOf(0, 1, 2)) }
                lateinit var firstContext: RegionThemeContext
                lateinit var thirdBitmap: Bitmap
                main {
                    firstContext = requireNotNull(fixture.reader.pageImages[0]?.themeContext)
                    thirdBitmap = requireNotNull(fixture.reader.pageImages[2]).bitmap
                    assertEquals(setOf(0, 1), fixture.reader.pageImages.filterValues { it.themeContext != null }.keys)
                    assertTrue(requireNotNull(fixture.reader.pageImages[2]).missingThemeContext)
                }
                assertEquals(listOf(0, 1, 2), fixture.session.themedContexts.map { it.first })
                assertEquals("The engine's single-entry cache has already moved to another page", 2,
                    fixture.session.cachedThemeContext?.first)
                val wanted = PageRegion(.1f, .1f, .6f, .6f, 128, 128)
                main { fixture.reader.requestVisibleRegions(mapOf(0 to wanted)) }
                fixture.await { it.pageDetails[0]?.region == pageDetailHalo(wanted, 1) && detailJob(it)?.isActive != true }
                assertSame("Detail must use the policy of the displayed base, not the engine's latest page",
                    firstContext, details.single().second)
                assertEquals("Retained policy needs no extra complete-page render", listOf(0, 1, 2), fixture.session.pages.toList())
                val discardedContext = fixture.session.themedContexts.last().second
                fixture.session.beforeRender = { index, _, _ ->
                    if (index == 2) {
                        entered.countDown()
                        check(release.await(15, TimeUnit.SECONDS))
                    }
                }
                main { fixture.reader.requestVisibleRegions(mapOf(0 to wanted, 2 to wanted)) }
                assertTrue("Demand for an evicted policy must rebuild that page", entered.await(5, TimeUnit.SECONDS))
                main {
                    assertSame("Keep the published page visible while rebuilding its policy", thirdBitmap,
                        fixture.reader.pageImages[2]?.bitmap)
                    assertTrue(requireNotNull(fixture.reader.pageImages[2]).missingThemeContext)
                }
                release.countDown()
                fixture.await { it.pageDetails.keys.containsAll(listOf(0, 2)) && detailJob(it)?.isActive != true }
                main {
                    assertEquals(setOf(0, 2), fixture.reader.pageImages.filterValues { it.themeContext != null }.keys)
                    assertTrue(requireNotNull(fixture.reader.pageImages[1]).missingThemeContext)
                    val rebuilt = requireNotNull(fixture.reader.pageImages[2]?.themeContext)
                    assertNotSame(discardedContext, rebuilt)
                    assertSame(rebuilt, details.last { it.first == 2 }.second)
                    assertTrue(details.filter { it.first == 0 }.all { it.second === firstContext })
                    assertTrue(fixture.reader.pageImages.values.sumOf { it.themeContext?.byteCount ?: 0 } <=
                        2 * RegionThemeContext.MAX_BYTE_COUNT)
                    assertFalse(thirdBitmap.isRecycled)
                    fixture.reader.requestVisibleRegions(mapOf(0 to wanted, 2 to wanted))
                    fixture.reader.requestVisibleRegions(mapOf(0 to wanted, 2 to wanted))
                    val recency = ReaderModel::class.java.getDeclaredField("pageImageRecency").apply { isAccessible = true }
                    val retainedRecency = recency.get(fixture.reader)
                    repeat(20) { fixture.reader.requestVisibleRegions(mapOf(0 to wanted, 2 to wanted)) }
                    assertSame("Changed detail demand must settle to a reusable retention decision", retainedRecency, recency.get(fixture.reader))
                    assertNull(fixture.reader.error)
                }
                assertEquals("Only the requested discarded policy may be rebuilt", listOf(0, 1, 2, 2),
                    fixture.session.themedContexts.map { it.first })
                assertEquals(listOf(0, 1, 2, 2), fixture.session.pages.toList())
            } finally { release.countDown() }
        }
        assertEquals(1, closes.get())
    }

    @Test fun optionalPageTextAllocationFailureKeepsPixelsAndOnlyExplicitlyRetries() {
        val closes = AtomicInteger()
        Fixture(closes, cachedSelection = true).use { fixture ->
            val attempts = AtomicInteger()
            val recovered = PageText("Recovered selection", listOf(TextBox(0, 19, .1f, .1f, .8f, .2f)))
            fixture.session.pageTextRead = { _, signal ->
                signal.throwIfCanceled()
                if (attempts.incrementAndGet() <= 2) throw OutOfMemoryError("Controlled selection allocation failure")
                recovered
            }
            fun selectionJob(): Job? {
                val task = ReaderModel::class.java.getDeclaredField("selecting").apply { isAccessible = true }.get(fixture.reader)
                return task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as Job?
            }
            main {
                fixture.reader.setAppearance(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ORIGINAL))
                fixture.reader.setRenderWidth(720)
            }
            fixture.await { attempts.get() == 1 && selectionJob()?.isActive != true && it.bitmap != null && !it.pageLoading }
            lateinit var retained: Bitmap
            main {
                retained = requireNotNull(fixture.reader.bitmap)
                assertNull("Optional preload failure must not open a reader error", fixture.reader.error)
                assertNull("Optional preload failure stays silent", fixture.reader.notice)
                assertTrue(fixture.reader.pageText.isEmpty())
                repeat(20) { fixture.reader.requestVisiblePages(0..0) }
                assertTrue("Repeated viewport callbacks must not retry a failed optional selection", selectionJob()?.isActive != true)
                assertEquals(1, attempts.get())
                fixture.reader.requestPageText(0)
            }
            fixture.await { attempts.get() == 2 && selectionJob()?.isActive != true &&
                it.notice == "Not enough memory for text selection." }
            main {
                assertSame(retained, fixture.reader.bitmap)
                assertFalse(retained.isRecycled)
                assertNull(fixture.reader.error)
                assertTrue(fixture.reader.failedPages.isEmpty())
                assertTrue(fixture.reader.pageText.isEmpty())
                assertEquals(0, closes.get())
                repeat(20) { fixture.reader.requestVisiblePages(0..0) }
                assertTrue(selectionJob()?.isActive != true)
                assertEquals("An explicit failure must not restart the background loop", 2, attempts.get())
                fixture.reader.dismissNotice()
                fixture.reader.requestPageText(0)
            }
            fixture.await { it.pageText[0] === recovered && selectionJob()?.isActive != true }
            main {
                assertSame(retained, fixture.reader.bitmap)
                assertFalse(retained.isRecycled)
                assertNull(fixture.reader.error)
                assertNull(fixture.reader.notice)
                assertEquals(fixture.hash, fixture.reader.documentHash)
                repeat(20) { fixture.reader.requestVisiblePages(0..0) }
                assertTrue(selectionJob()?.isActive != true)
            }
            assertEquals(3, attempts.get())
            assertEquals(0, closes.get())
        }
        assertEquals("The selection task must release its session lease", 1, closes.get())
    }

    @Test fun pageTextAndContentsAllocationFailuresAllowRetryWithoutClosingTheDocument() {
        for (operation in listOf("page", "text", "contents")) {
            val closes = AtomicInteger()
            Fixture(closes).use { fixture ->
                val attempts = AtomicInteger()
                fixture.session.before = { kind ->
                    if (kind == operation && attempts.getAndIncrement() == 0)
                        throw OutOfMemoryError("Controlled $operation allocation failure")
                }
                fun start() = main {
                    when (operation) {
                        "page" -> fixture.reader.setRenderWidth(if (attempts.get() == 0) 720 else 721)
                        "text" -> if (!fixture.reader.textMode) fixture.reader.setTextMode(true) else fixture.reader.loadText()
                        else -> fixture.reader.loadContents()
                    }
                }
                start()
                fixture.await {
                    val failed = if (operation == "contents")
                        it.contentsError == "Not enough memory to load contents." && it.error == null
                    else it.error == "Not enough memory."
                    failed && !it.loading && !it.pageLoading && !it.textLoading && !it.contentsLoading
                }
                main {
                    assertNotNull(fixture.reader.info)
                    assertEquals(fixture.hash, fixture.reader.documentHash)
                    assertEquals(0, closes.get())
                    if (operation == "contents") assertNull(fixture.reader.error)
                    else fixture.reader.dismissError()
                }
                start()
                fixture.await { model ->
                    model.error == null && when (operation) {
                        "page" -> model.bitmap != null && !model.pageLoading
                        "text" -> model.text == "Recovered text" && !model.textLoading
                        else -> model.outline.size == 1 && !model.contentsLoading && model.contentsError == null
                    }
                }
                main { fixture.reader.bitmap?.let { assertFalse("Published page must remain valid", it.isRecycled) } }
                assertEquals(2, attempts.get())
                assertEquals(0, closes.get())
            }
            assertEquals("The session closes exactly once after its model is cleared", 1, closes.get())
        }
    }

    @Test fun staleWorkerFailuresCannotSettleAReplacementTaskOrDocument() {
        for (failure in listOf("allocation", "android", "io")) for (replaceDocument in listOf(false, true)) {
            val closes = AtomicInteger()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            Fixture(closes).use { fixture ->
                try {
                    val attempts = AtomicInteger()
                    var lateImage: Bitmap? = null
                    fun pause() { entered.countDown(); check(release.await(15, TimeUnit.SECONDS)) }
                    if (failure == "android") fixture.session.afterRender = { image ->
                        if (attempts.getAndIncrement() == 0) { lateImage = image; pause() }
                    } else fixture.session.before = { operation ->
                        if (operation == "page" && attempts.getAndIncrement() == 0) {
                            pause()
                            if (failure == "allocation") throw OutOfMemoryError("Controlled stale render allocation failure")
                            throw java.io.IOException("Controlled stale render failure")
                        }
                    }
                    lateinit var oldJob: Job
                    main {
                        fixture.reader.setRenderWidth(720)
                        val field = ReaderModel::class.java.getDeclaredField("rendering").apply { isAccessible = true }
                        val task = requireNotNull(field.get(fixture.reader))
                        oldJob = task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as Job
                    }
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    main { fixture.reader.setRenderWidth(721) }
                    main {
                        assertTrue("Superseding must cancel the old job", oldJob.isCancelled)
                        assertTrue("The replacement waits without blocking UI", fixture.reader.pageLoading)
                        assertNull(fixture.reader.bitmap)
                        assertNull(fixture.reader.error)
                    }
                    assertEquals("Blocked native rendering must remain serialized", 1, attempts.get())
                    if (replaceDocument) {
                        val next = File(fixture.context.root, "next.fb2").apply { writeText("<FictionBook><body><section><p>New document</p></section></body></FictionBook>") }
                        main { fixture.reader.open(Uri.fromFile(next)) }
                        fixture.await { it.currentTitle == "next.fb2" && it.info != null && !it.loading }
                        main {
                            assertFalse("Replacement text documents open as pages", fixture.reader.textMode)
                            assertTrue("The new page waits for the serialized old worker", fixture.reader.pageLoading)
                            assertNull(fixture.reader.bitmap)
                            assertNull(fixture.reader.error)
                        }
                    }
                    assertEquals("The session remains leased while its old worker is blocked", 0, closes.get())
                    release.countDown()
                    runBlocking { withTimeout(15_000) { oldJob.join() } }
                    lateImage?.let { assertTrue("Canceled theme work must recycle its unpublished bitmap", it.isRecycled) }
                    if (replaceDocument) fixture.await {
                        closes.get() == 1 && it.bitmap != null && !it.pageLoading
                    }
                    else {
                        fixture.await { it.bitmap != null && !it.pageLoading }
                        assertEquals(0, closes.get())
                    }
                    main {
                        assertNull(fixture.reader.error)
                        assertFalse(fixture.reader.loading)
                        assertFalse(fixture.reader.pageLoading)
                        if (replaceDocument) {
                            assertEquals("next.fb2", fixture.reader.currentTitle)
                            assertFalse(fixture.reader.textMode)
                            assertFalse("The replacement document page remains valid", requireNotNull(fixture.reader.bitmap).isRecycled)
                        }
                        else {
                            assertEquals(fixture.hash, fixture.reader.documentHash)
                            assertFalse("The replacement page remains valid", requireNotNull(fixture.reader.bitmap).isRecycled)
                        }
                    }
                } finally { release.countDown() }
            }
            assertEquals("Every session closes exactly once", 1, closes.get())
        }
    }

    @Test fun liveWorkerFailuresRemainVisibleAndRetryable() {
        for (failure in listOf(android.os.OperationCanceledException("Controlled active renderer failure"),
            java.io.IOException("Controlled active renderer failure"))) {
            val closes = AtomicInteger()
            Fixture(closes).use { fixture ->
                val attempts = AtomicInteger()
                fixture.session.before = { operation ->
                    if (operation == "page" && attempts.getAndIncrement() == 0)
                        throw failure
                }
                main { fixture.reader.setRenderWidth(720) }
                fixture.await { it.error == "Controlled active renderer failure" && !it.pageLoading && 0 in it.failedPages }
                main {
                    assertEquals(fixture.hash, fixture.reader.documentHash)
                    assertEquals(0, closes.get())
                    fixture.reader.dismissError()
                    fixture.reader.retryPage(0)
                }
                fixture.await { it.bitmap != null && !it.pageLoading && it.error == null }
                assertEquals(2, attempts.get())
            }
            assertEquals(1, closes.get())
        }
    }

    @Test fun temporarySearchRetainsCurrentRasterButAppearanceAndExplicitTextStillInvalidate() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.READER_SEARCH_RASTER)
        val closes = AtomicInteger()
        Fixture(closes, pages = 4).use { fixture ->
            fixture.session.renderSize = 720 to 1080
            main {
                fixture.reader.setAppearance(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ORIGINAL))
                fixture.reader.requestVisiblePages(0..1)
                fixture.reader.setRenderWidth(720)
            }
            val task = ReaderModel::class.java.getDeclaredField("rendering").apply { isAccessible = true }.get(fixture.reader)
            val job = task.javaClass.getDeclaredField("job").apply { isAccessible = true }
            fixture.await { it.pageImages.keys == setOf(0, 1, 2) && (job.get(task) as? Job)?.isActive != true }
            main { fixture.reader.requestVisibleRegions(mapOf(0 to PageRegion(.1f, .1f, .7f, .7f, 128, 128))) }
            fixture.await { 0 in it.pageDetails && detailJob(it)?.isActive != true }
            lateinit var image: ReaderPageImage
            lateinit var detail: ReaderPageDetail
            val rendersBefore = fixture.session.pages.count { it == 0 }
            main {
                val reader = fixture.reader
                image = requireNotNull(reader.pageImages[0])
                detail = requireNotNull(reader.pageDetails[0])
                val identity = reader.documentId
                val pose = reader.viewport
                reader.setTextMode(true, identity, retainRaster = true)
                assertTrue(reader.textMode)
                assertEquals("Temporary Search keeps only the current raster", setOf(0), reader.pageImages.keys)
                assertSame(image, reader.pageImages[0])
                assertSame(detail, reader.pageDetails[0])
                assertEquals(pose, reader.viewport)
                reader.setTextMode(false, identity - 1, retainRaster = true)
                assertTrue("A stale document action cannot leave Search", reader.textMode)
                reader.setTextMode(false, identity, retainRaster = true)
                assertSame("Search close restores full-quality pixels synchronously", image.bitmap, reader.bitmap)
                assertSame("Search close retains the existing full-detail patch", detail, reader.pageDetails[0])
                assertFalse(reader.pageLoading)
                assertFalse(image.bitmap.isRecycled)
                assertFalse(detail.bitmap.isRecycled)
            }
            fixture.await { it.pageImages.keys == setOf(0, 1, 2) && (job.get(task) as? Job)?.isActive != true }
            assertEquals("The retained current page must not render again", rendersBefore, fixture.session.pages.count { it == 0 })
            main {
                val reader = fixture.reader
                reader.setTextMode(true, retainRaster = true)
                reader.setAppearance(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.SEPIA))
                assertTrue("Changed appearance cannot retain old page colors", reader.pageImages.isEmpty())
                assertTrue(reader.pageDetails.isEmpty())
                reader.setTextMode(false, retainRaster = true)
                assertNull("Old appearance must not flash on Search close", reader.bitmap)
            }
            fixture.await { it.bitmap != null && it.bitmap !== image.bitmap && !it.pageLoading }
            main {
                assertNull(fixture.reader.error)
                fixture.reader.setTextMode(true)
                assertTrue("Persistent Text mode still releases page raster references", fixture.reader.pageImages.isEmpty())
                assertTrue(fixture.reader.pageDetails.isEmpty())
            }
        }
        assertEquals("Session ownership is released", 1, closes.get())
    }

    @Test fun stoppingReleasesAdjacentPageReferencesWithoutDowngradingTheVisibleWindow() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.READER_INACTIVE_CACHE)
        val closes = AtomicInteger()
        Fixture(closes, pages = 4).use { fixture ->
            fixture.session.renderSize = 720 to 1080
            main {
                fixture.reader.setAppearance(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ORIGINAL))
                fixture.reader.requestVisiblePages(0..1)
                fixture.reader.setRenderWidth(720)
            }
            val task = ReaderModel::class.java.getDeclaredField("rendering").apply { isAccessible = true }.get(fixture.reader)
            val job = task.javaClass.getDeclaredField("job").apply { isAccessible = true }
            fixture.await { it.pageImages.keys == setOf(0, 1, 2) && (job.get(task) as? Job)?.isActive != true }
            val before = fixture.session.pages.toList()
            lateinit var retained: Map<Int, ReaderPageImage>
            lateinit var current: Bitmap
            main {
                retained = fixture.reader.pageImages
                current = requireNotNull(fixture.reader.bitmap)
                val pose = fixture.reader.viewport
                fixture.reader.setAppVisible(false)
                assertEquals("Only the actual visible pages remain published while stopped", setOf(0, 1), fixture.reader.pageImages.keys)
                for (index in 0..1) assertSame("Visible pixels retain their full-quality source", retained[index], fixture.reader.pageImages[index])
                assertSame(current, fixture.reader.bitmap)
                assertEquals(pose, fixture.reader.viewport)
                assertTrue("Dropping references must not recycle images a retained view can still draw", retained.values.none { it.bitmap.isRecycled })
                fixture.reader.setAppVisible(true)
                assertSame("Foreground return keeps the current image immediately", current, fixture.reader.bitmap)
            }
            fixture.await { it.pageImages.keys == setOf(0, 1, 2) && (job.get(task) as? Job)?.isActive != true }
            val after = fixture.session.pages.toList()
            for (index in 0..1) assertEquals("Retained visible pages must not render again", before.count { it == index }, after.count { it == index })
            assertEquals("Only the released adjacent page needs prefetch again", before.count { it == 2 } + 1, after.count { it == 2 })
            main { assertSame(current, fixture.reader.bitmap); assertNull(fixture.reader.error) }
        }
        assertEquals(1, closes.get())
    }

    @Test fun visibleWindowRenderingHasABoundedCacheAndDoesNotRepeatUnchangedRequests() {
        val closes = AtomicInteger()
        Fixture(closes, pages = 12).use { fixture ->
            fixture.session.renderSize = 1024 to 4096 // 16 MiB inputs force downsampling to the shared byte budget.
            main {
                fixture.reader.setAppearance(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ORIGINAL))
                fixture.reader.requestVisiblePages(0..10)
                fixture.reader.setRenderWidth(720)
            }
            val task = ReaderModel::class.java.getDeclaredField("rendering").apply { isAccessible = true }.get(fixture.reader)
            val job = task.javaClass.getDeclaredField("job").apply { isAccessible = true }
            fun settled() = fixture.await { reader ->
                (job.get(task) as? Job)?.isActive != true && !reader.pageLoading && reader.bitmap != null
            }
            settled()
            val calls = fixture.session.pages.toList()
            assertTrue("Only the visible window and adjacent pages should render", calls.size in 11..13)
            assertTrue("Every requested visible page must render", calls.containsAll((0..10).toList()))
            assertEquals("A page is rendered at most once in a stable window", calls.size, calls.distinct().size)
            lateinit var previousPage: Bitmap
            main {
                val images = fixture.reader.pageImages.values.map { it.bitmap }
                assertTrue("Every requested visible page must remain ready", fixture.reader.pageImages.keys.containsAll((0..10).toList()))
                assertTrue("Published image memory must stay within 48 MiB", images.sumOf { it.allocationByteCount.toLong() } <= 48L * 1024 * 1024)
                previousPage = requireNotNull(fixture.reader.bitmap)
                // Settle the retention decision independently of worker completion.
                fixture.reader.requestVisiblePages(0..10)
                fixture.reader.requestVisiblePages(0..10)
                val recency = ReaderModel::class.java.getDeclaredField("pageImageRecency").apply { isAccessible = true }
                val retainedRecency = recency.get(fixture.reader)
                val retainedImages = fixture.reader.pageImages
                val orderedKeys = retainedImages.keys.toList()
                repeat(30) { fixture.reader.requestVisiblePages(0..10) }
                assertSame("Warm wakes must not rebuild/re-publish the retention order", retainedRecency, recency.get(fixture.reader))
                assertEquals(orderedKeys, fixture.reader.pageImages.keys.toList())
                retainedImages.forEach { (index, image) -> assertSame(image, fixture.reader.pageImages[index]) }
            }
            settled()
            assertEquals("Repeated viewport updates must not invoke native rendering", calls, fixture.session.pages.toList())
            main { fixture.reader.goToPage(8) }
            fixture.await { it.page == 8 && it.bitmap != null && !it.pageLoading }
            settled()
            main {
                assertFalse("Previously published pages must not be recycled while a view can retain them", previousPage.isRecycled)
                assertTrue("The current page must be retained", 8 in fixture.reader.pageImages)
                assertTrue("Distant pages must leave the visible window cache", 0 !in fixture.reader.pageImages)
                assertTrue(fixture.reader.pageImages.values.sumOf { it.bitmap.allocationByteCount.toLong() } <= 48L * 1024 * 1024)
                assertNull(fixture.reader.error)
            }
        }
        assertEquals(1, closes.get())
    }

    @Test fun unchangedVisibleDemandStillWakesRenderingAfterBaseEviction() {
        val closes = AtomicInteger()
        Fixture(closes, pages = 3).use { fixture ->
            main {
                fixture.reader.setAppearance(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ORIGINAL))
                fixture.reader.requestVisiblePages(0..1)
                fixture.reader.setRenderWidth(720)
            }
            val task = ReaderModel::class.java.getDeclaredField("rendering").apply { isAccessible = true }.get(fixture.reader)
            val job = task.javaClass.getDeclaredField("job").apply { isAccessible = true }
            fixture.await { it.pageImages.keys == setOf(0, 1, 2) && (job.get(task) as? Job)?.isActive != true }
            val before = fixture.session.pages.toList()
            lateinit var old: ReaderPageImage
            lateinit var neighbor: ReaderPageImage
            main {
                val reader = fixture.reader
                repeat(3) { reader.requestVisiblePages(0..1) }
                old = requireNotNull(reader.pageImages[0])
                neighbor = requireNotNull(reader.pageImages[1])
                // Model-owned cache publication, with the same public range demand.
                ReaderModel::class.java.getDeclaredMethod("replacePageImages", Map::class.java)
                    .apply { isAccessible = true }.invoke(reader, reader.pageImages - 0)
                @Suppress("UNCHECKED_CAST")
                val attempted = ReaderModel::class.java.getDeclaredField("attemptedPages")
                    .apply { isAccessible = true }.get(reader) as MutableSet<Int>
                attempted.remove(0)
                reader.requestVisiblePages(0..1)
            }
            fixture.await { it.pageImages[0]?.let { image -> image !== old } == true &&
                (job.get(task) as? Job)?.isActive != true }
            main {
                assertSame(neighbor, fixture.reader.pageImages[1])
                assertFalse(old.bitmap.isRecycled)
                assertNull(fixture.reader.error)
            }
            assertEquals(before + 0, fixture.session.pages.toList())
        }
        assertEquals(1, closes.get())
    }

    @Test fun revisitingPagesKeepsVisibleAspectRatiosWhenTheCacheIsFull() {
        val closes = AtomicInteger()
        Fixture(closes, pages = 500).use { fixture ->
            val remember = ReaderModel::class.java.getDeclaredMethod("rememberAspect", Int::class.javaPrimitiveType,
                Float::class.javaPrimitiveType).apply { isAccessible = true }
            main {
                val reader = fixture.reader
                fun aspect(index: Int) { remember.invoke(reader, index, .5625f) }
                (listOf(100, 101, 99) + (200..452)).forEach(::aspect)
                assertEquals(256, reader.pageAspects.size)
                val unchanged = reader.pageAspects
                aspect(101)
                assertSame("Equal ratios must not allocate or publish another map", unchanged, reader.pageAspects)
                reader.goToPage(101)
                reader.updatePagePosition(100, .375f)
                reader.requestVisiblePages(100..102)
                val pose = reader.viewport
                listOf(101, 100, 102, 103, 99).forEach(::aspect)
                assertEquals(256, reader.pageAspects.size)
                for (index in 99..103) {
                    assertEquals("Visible and adjacent page $index must keep its real ratio", .5625f,
                        requireNotNull(reader.pageAspects[index]), 0f)
                }
                assertEquals(101, reader.page)
                assertEquals(100, reader.anchorPage)
                assertEquals(.375f, reader.pageFraction, 0f)
                assertEquals(pose, reader.viewport)

                // A full render window still leaves an unprotected victim for an unrelated insertion.
                reader.updateCurrentPage(200)
                reader.requestVisiblePages(200..453)
                (199..454).forEach(::aspect)
                assertEquals((199..454).toSet(), reader.pageAspects.keys)
                aspect(499)
                assertEquals("The cache stays bounded even with 256 protected pages",
                    (199..454).toSet(), reader.pageAspects.keys)
                assertTrue("This cache test must not start native page rendering", fixture.session.pages.isEmpty())
            }
        }
        assertEquals(1, closes.get())
    }

    @Test fun resizingKeepsPublishedPagesUntilTheCurrentUpgradeIsReady() {
        val closes = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        Fixture(closes).use { fixture ->
            try {
                main {
                    fixture.reader.setAppearance(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ORIGINAL))
                    fixture.reader.setRenderWidth(1024)
                }
                fixture.await { it.bitmap != null && !it.pageLoading }
                lateinit var original: Bitmap
                main {
                    original = requireNotNull(fixture.reader.bitmap)
                    fixture.reader.setRenderWidth(720)
                    assertSame("Shrinking must reuse the published page", original, fixture.reader.bitmap)
                    assertFalse(fixture.reader.pageLoading)
                }
                assertEquals(listOf(1024), fixture.session.widths.toList())

                val upgrades = AtomicInteger()
                var stale: Bitmap? = null
                fixture.session.afterRender = { image ->
                    if (upgrades.getAndIncrement() == 0) {
                        stale = image
                        entered.countDown()
                        check(release.await(15, TimeUnit.SECONDS))
                    }
                }
                main { fixture.reader.setRenderWidth(1600) }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                main {
                    assertSame("Keep the usable page during an upgrade", original, fixture.reader.bitmap)
                    fixture.reader.setRenderWidth(1400)
                    assertSame("Superseding an upgrade must not blank the page", original, fixture.reader.bitmap)
                    assertFalse(fixture.reader.pageLoading)
                }
                release.countDown()
                fixture.await { it.bitmap != null && it.bitmap !== original && !it.pageLoading }
                main {
                    assertEquals(listOf(1024, 1600, 1400), fixture.session.widths.toList())
                    assertEquals(1400, requireNotNull(fixture.reader.pageImages[0]).renderWidth)
                    assertTrue("Stale unpublished work must be recycled", requireNotNull(stale).isRecycled)
                    assertFalse("Previously published pages remain valid for Compose", original.isRecycled)
                    assertFalse(requireNotNull(fixture.reader.bitmap).isRecycled)
                    assertNull(fixture.reader.error)
                }
            } finally { release.countDown() }
        }
        assertEquals(1, closes.get())
    }

    @Test fun hiddenMarginsRefineOnceAndReuseCropAboveDetectorSize() {
        val closes = AtomicInteger()
        Fixture(closes).use { fixture ->
            val produced = CopyOnWriteArrayList<Bitmap>()
            val ink = android.graphics.Paint().apply { color = android.graphics.Color.BLACK }
            fixture.session.aspect = { 2f }
            fixture.session.beforeRender = { _, width, _ -> fixture.session.renderSize = width to width * 2 }
            fixture.session.afterRender = { image ->
                image.eraseColor(android.graphics.Color.WHITE)
                android.graphics.Canvas(image).drawRect(image.width * .2f, image.height * .2f,
                    image.width * .8f, image.height * .8f, ink)
                produced += image
            }
            main {
                fixture.reader.setAppearance(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ORIGINAL))
                fixture.reader.setHideMargins(true)
                fixture.reader.setRenderWidth(720)
            }
            val task = requireNotNull(ReaderModel::class.java.getDeclaredField("rendering")
                .apply { isAccessible = true }.get(fixture.reader))
            val job = task.javaClass.getDeclaredField("job").apply { isAccessible = true }
            fixture.await { (job.get(task) as? Job)?.isActive != true && it.bitmap != null && !it.pageLoading }
            var firstWidth = 0
            var croppedWidth = 0f
            var croppedHeight = 0f
            lateinit var first: Bitmap
            main {
                val image = requireNotNull(fixture.reader.pageImages[0])
                val crop = requireNotNull(image.crop)
                first = image.bitmap
                firstWidth = image.renderWidth
                croppedWidth = crop.width(); croppedHeight = crop.height()
                assertEquals(2, fixture.session.widths.size)
                assertEquals(720, fixture.session.widths.first())
                assertEquals(firstWidth, fixture.session.widths.last())
                assertTrue("The displayed crop has real viewport pixels", image.bitmap.width * crop.width() >= 719f)
                assertTrue("Discovery raster is released before publication", produced.first().isRecycled)
                assertFalse(image.bitmap.isRecycled)
                fixture.reader.updateViewport(fixture.reader.viewport.copy(zoom = 2f))
                assertSame("Existing detail remains drawable during refinement", first, fixture.reader.bitmap)
            }
            fixture.await { (job.get(task) as? Job)?.isActive != true && it.bitmap != null && it.bitmap !== first }
            main {
                val image = requireNotNull(fixture.reader.pageImages[0])
                val crop = requireNotNull(image.crop)
                assertEquals("Only the new detail render is needed", 3, fixture.session.widths.size)
                assertTrue(image.bitmap.height > 4096)
                assertEquals(croppedWidth, crop.width(), 0f)
                assertEquals(croppedHeight, crop.height(), 0f)
                assertTrue("Zoomed crop keeps actual source detail", image.bitmap.width * crop.width() >= 1439f)
                assertEquals(image.bitmap.width, image.renderWidth)
                assertTrue(image.bitmap.allocationByteCount.toLong() <= 48L * 1024 * 1024)
                val completed = job.get(task)
                repeat(10) { fixture.reader.requestVisiblePages(0..0) }
                assertSame("A satisfied crop must not schedule another worker", completed, job.get(task))
                assertFalse((job.get(task) as? Job)?.isActive == true)
                assertEquals(3, fixture.session.widths.size)
                assertFalse(first.isRecycled)
                assertNull(fixture.reader.error)
            }
        }
        assertEquals(1, closes.get())
    }

    @Test fun animatedZoomDefersNativeDetailUntilTheLatestPoseSettles() {
        val closes = AtomicInteger()
        Fixture(closes).use { fixture ->
            fixture.session.beforeRender = { _, width, _ -> fixture.session.renderSize = width to width * 4 / 3 }
            main {
                fixture.reader.setAppearance(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ORIGINAL))
                fixture.reader.setRenderWidth(720)
            }
            fixture.await { it.bitmap?.width == 720 && !it.pageLoading }
            lateinit var original: Bitmap
            main {
                original = requireNotNull(fixture.reader.bitmap)
                fixture.reader.setZoomAnimation(true)
            }
            for (zoom in listOf(1.2f, 1.6f, 2f)) {
                main {
                    // Retargeting retains ownership instead of rendering an interrupted pose.
                    if (zoom == 1.6f) fixture.reader.setZoomAnimation(true)
                    fixture.reader.updateViewport(fixture.reader.viewport.copy(zoom = zoom))
                    fixture.reader.requestVisiblePages(0..0)
                    assertSame(original, fixture.reader.bitmap)
                }
                SystemClock.sleep(40)
                assertEquals("Animation frames must not schedule native tiers", listOf(720), fixture.session.widths.toList())
            }
            main { fixture.reader.setZoomAnimation(false) }
            fixture.await { it.bitmap?.width == 1440 }
            assertEquals(listOf(720, 1440), fixture.session.widths.toList())
            main {
                fixture.reader.setZoomAnimation(false)
                fixture.reader.updateViewport(fixture.reader.viewport.copy(zoom = 2.5f))
            }
            fixture.await { it.bitmap?.width == 1800 }
            assertEquals("Direct pinch refinement resumes after animation ownership ends", listOf(720, 1440, 1800), fixture.session.widths.toList())
        }
        assertEquals(1, closes.get())
    }

    @Test fun zoomRefinesInBoundedTiersAndKeepsPublishedPixelsDuringCancellation() {
        val closes = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        Fixture(closes).use { fixture ->
            try {
                fixture.session.beforeRender = { _, width, _ -> fixture.session.renderSize = width to width * 4 / 3 }
                main {
                    fixture.reader.setAppearance(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ORIGINAL))
                    fixture.reader.setRenderWidth(720)
                }
                fixture.await { it.bitmap?.width == 720 && !it.pageLoading }
                lateinit var original: Bitmap
                var stale: Bitmap? = null
                var upgradeSignal: CancellationSignal? = null
                val upgrades = AtomicInteger()
                fixture.session.beforeRender = { _, width, signal ->
                    fixture.session.renderSize = width to width * 4 / 3
                    if (width == 1080) upgradeSignal = signal
                }
                fixture.session.afterRender = { image ->
                    if (upgrades.getAndIncrement() == 0) {
                        stale = image; entered.countDown()
                        check(release.await(15, TimeUnit.SECONDS))
                    }
                }
                main {
                    original = requireNotNull(fixture.reader.bitmap)
                    fixture.reader.updateViewport(fixture.reader.viewport.copy(zoom = 1.2f))
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                main {
                    repeat(20) { fixture.reader.updateViewport(fixture.reader.viewport.copy(zoom = 1.21f + it * .009f)) }
                    assertEquals("Pinch deltas within a tier share one render", listOf(720, 1080), fixture.session.widths.toList())
                    assertFalse(requireNotNull(upgradeSignal).isCanceled)
                    assertSame(original, fixture.reader.bitmap)
                    fixture.reader.updateViewport(fixture.reader.viewport.copy(zoom = 2f))
                    assertTrue("A newer detail tier cancels obsolete work", requireNotNull(upgradeSignal).isCanceled)
                    assertSame("Refinement must not blank visible pixels", original, fixture.reader.bitmap)
                    assertFalse(fixture.reader.pageLoading)
                }
                release.countDown()
                fixture.await { it.bitmap?.width == 1440 && !it.pageLoading }
                lateinit var refined: Bitmap
                main {
                    refined = requireNotNull(fixture.reader.bitmap)
                    assertEquals(listOf(720, 1080, 1440), fixture.session.widths.toList())
                    assertTrue("Sharper output contains more real pixels", refined.width > original.width)
                    assertTrue(requireNotNull(stale).isRecycled)
                    assertFalse(original.isRecycled)
                    assertTrue(fixture.reader.pageImages.values.sumOf { it.bitmap.allocationByteCount.toLong() } <= 48L * 1024 * 1024)
                    fixture.session.beforeRender = { _, width, _ ->
                        fixture.session.renderSize = width to width * 4 / 3
                        if (width == 2160) throw OutOfMemoryError("Controlled detail allocation failure")
                    }
                    fixture.reader.updateViewport(fixture.reader.viewport.copy(zoom = 3f))
                }
                fixture.await { it.error == "Not enough memory." && 0 in it.failedPages }
                main {
                    assertSame("Failed refinement keeps the published page", refined, fixture.reader.bitmap)
                    assertFalse(refined.isRecycled)
                    assertFalse(fixture.reader.pageLoading)
                    fixture.reader.dismissError()
                    fixture.session.beforeRender = { _, width, _ -> fixture.session.renderSize = width to width * 4 / 3 }
                    fixture.reader.retryPage(0)
                }
                val task = requireNotNull(ReaderModel::class.java.getDeclaredField("rendering")
                    .apply { isAccessible = true }.get(fixture.reader))
                val job = task.javaClass.getDeclaredField("job").apply { isAccessible = true }
                fixture.await { it.bitmap?.width == 2160 && !it.pageLoading && (job.get(task) as? Job)?.isActive != true }
                main {
                    val recovered = requireNotNull(fixture.reader.bitmap)
                    val retainedPage = requireNotNull(fixture.reader.pageImages[0])
                    assertFalse(refined.isRecycled)
                    assertTrue(fixture.reader.failedPages.isEmpty())
                    assertTrue(fixture.reader.pageImages.values.sumOf { it.bitmap.allocationByteCount.toLong() } <= 48L * 1024 * 1024)
                    fixture.reader.updateViewport(fixture.reader.viewport.copy(zoom = .75f, rotation = 1))
                    assertEquals(.75f, fixture.reader.viewport.zoom, 0f)
                    assertSame("Zoom-out and rotation reuse sharper detail", recovered, fixture.reader.bitmap)
                    fixture.reader.setHorizontalPages(true)
                    assertTrue(fixture.reader.horizontalPages)
                    assertSame("Entering Present keeps published pixels", recovered, fixture.reader.bitmap)
                    assertSame(retainedPage, fixture.reader.pageImages[0])
                    assertFalse(fixture.reader.pageLoading)
                    assertNull("A satisfied Present page must not schedule another render", job.get(task))
                    fixture.reader.setHorizontalPages(false)
                    assertFalse(fixture.reader.horizontalPages)
                    assertSame("Returning to Normal keeps published pixels", recovered, fixture.reader.bitmap)
                    assertSame(retainedPage, fixture.reader.pageImages[0])
                    assertFalse(fixture.reader.pageLoading)
                    assertFalse(recovered.isRecycled)
                    assertNull("A satisfied Normal page must not schedule another render", job.get(task))
                    assertEquals(listOf(720, 1080, 1440, 2160, 2160), fixture.session.widths.toList())
                    assertNull(fixture.reader.error)
                }
            } finally { release.countDown() }
        }
        assertEquals(1, closes.get())
    }

    @Test fun rotatedLandscapePagesPromoteRasterDetailWithinExistingBounds() {
        val closes = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        Fixture(closes).use { fixture ->
            try {
                fixture.session.aspect = { 9f / 16f }
                fixture.session.beforeRender = { _, width, _ ->
                    check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper())
                    fixture.session.renderSize = width to width * 9 / 16
                }
                main {
                    fixture.reader.setAppearance(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ORIGINAL))
                    fixture.reader.setRenderWidth(720)
                }
                fixture.await { it.bitmap?.width == 720 && !it.pageLoading }
                lateinit var original: Bitmap
                var upgradeSignal: CancellationSignal? = null
                fixture.session.beforeRender = { _, width, signal ->
                    check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper())
                    fixture.session.renderSize = width to width * 9 / 16
                    if (width == 1280) upgradeSignal = signal
                }
                fixture.session.afterRender = { image ->
                    if (image.width == 1280) {
                        entered.countDown()
                        check(release.await(15, TimeUnit.SECONDS))
                    }
                }
                main {
                    original = requireNotNull(fixture.reader.bitmap)
                    assertEquals(405, original.height)
                    fixture.reader.updateViewport(fixture.reader.viewport.copy(rotation = 1))
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                main {
                    assertEquals(listOf(720, 1280), fixture.session.widths.toList())
                    assertSame("Rotation refinement retains the published page", original, fixture.reader.bitmap)
                    assertFalse(original.isRecycled)
                    assertFalse(fixture.reader.pageLoading)
                    fixture.reader.updateViewport(fixture.reader.viewport.copy(rotation = 3))
                    assertFalse("Opposite quarter turns need the same raster", requireNotNull(upgradeSignal).isCanceled)
                }
                release.countDown()
                fixture.await { it.bitmap?.width == 1280 && !it.pageLoading }
                main {
                    val refined = requireNotNull(fixture.reader.bitmap)
                    assertEquals("Source height must cover the rotated viewport", 720, refined.height)
                    assertFalse(original.isRecycled)
                    assertTrue(fixture.reader.pageImages.values.sumOf { it.bitmap.allocationByteCount.toLong() } <= 48L * 1024 * 1024)
                    fixture.reader.updateViewport(fixture.reader.viewport.copy(zoom = .75f, rotation = 0))
                    assertEquals(.75f, fixture.reader.viewport.zoom, 0f)
                    assertSame("Zoom-out reuses the sharper raster", refined, fixture.reader.bitmap)
                    assertEquals(listOf(720, 1280), fixture.session.widths.toList())
                    assertNull(fixture.reader.error)
                }
            } finally { release.countDown() }
        }
        assertEquals(1, closes.get())

        val narrowCloses = AtomicInteger()
        Fixture(narrowCloses, pages = 2).use { fixture ->
            fixture.session.aspect = { if (it == 0) 1f / 16f else 9f / 16f }
            fixture.session.beforeRender = { index, width, _ ->
                fixture.session.renderSize = width to width * (if (index == 0) 1 else 9) / 16
            }
            main {
                fixture.reader.setAppearance(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ORIGINAL))
                fixture.reader.requestVisiblePages(0..1)
                fixture.reader.setRenderWidth(720)
            }
            fixture.await { it.pageImages[0]?.bitmap?.width == 720 && it.pageImages[1]?.bitmap?.width == 720 }
            main { fixture.reader.updateViewport(fixture.reader.viewport.copy(rotation = 1)) }
            fixture.await { it.pageImages[0]?.bitmap?.width == 4096 && it.pageImages[1]?.bitmap?.width == 1280 }
            main { fixture.reader.updateViewport(fixture.reader.viewport.copy(zoom = 1.2f)) }
            fixture.await { it.pageImages[1]?.bitmap?.width == 1920 && !it.pageLoading }
            main {
                val capped = requireNotNull(fixture.reader.bitmap)
                assertEquals(4096, capped.width)
                assertEquals(256, capped.height)
                assertEquals("A capped current page must not suppress another visible page's next tier",
                    listOf(720, 1280, 1920), fixture.session.pages.zip(fixture.session.widths).filter { it.first == 1 }.map { it.second })
                assertTrue(fixture.reader.pageImages.values.sumOf { it.bitmap.allocationByteCount.toLong() } <= 48L * 1024 * 1024)
                fixture.reader.requestVisiblePages(0..0)
                fixture.reader.updateViewport(fixture.reader.viewport.copy(zoom = 8f))
                assertSame("Zoom at the width ceiling reuses existing pixels", capped, fixture.reader.bitmap)
                assertEquals(listOf(720, 4096), fixture.session.pages.zip(fixture.session.widths).filter { it.first == 0 }.map { it.second })
                assertNull(fixture.reader.error)
            }
        }
        assertEquals(1, narrowCloses.get())
    }

    @Test fun retainedDetailFailuresCanRetryAfterDismissingTheErrorInBothModes() {
        for (horizontal in listOf(false, true)) {
            val closes = AtomicInteger()
            Fixture(closes).use { fixture ->
                val attempts = AtomicInteger()
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                var baseWidth = Int.MAX_VALUE
                fixture.session.beforeRender = { _, width, _ ->
                    fixture.session.renderSize = width to width * 4 / 3
                    if (width > baseWidth) {
                        if (attempts.incrementAndGet() <= 2) throw java.io.IOException("Controlled detail failure")
                        entered.countDown()
                        check(release.await(15, TimeUnit.SECONDS)) { "Retry was not released" }
                    }
                }
                fixture.session.afterRender = { it.eraseColor(android.graphics.Color.BLUE) }
                main { fixture.reader.choosePageView(horizontal) }
                try {
                    launchReaderTestActivity().use { scenario ->
                        lateinit var app: NativeReaderApp
                        scenario.onActivity { activity ->
                            app = NativeReaderApp(activity, fixture.reader, null, onOpen = {}, onExport = { _, _ -> },
                                onShare = {}, onChooseStorage = {}, onPrint = {}, onLibraryAccess = {},
                                onInternalOpen = {}, onFullscreen = {}, externalDocument = { false }, savedState = null)
                            activity.setContentView(app.view)
                            app.start()
                        }
                        fixture.await { it.bitmap != null && !it.pageLoading }
                        lateinit var original: Bitmap
                        main {
                            original = requireNotNull(fixture.reader.bitmap)
                            baseWidth = original.width
                            fixture.reader.updateViewport(fixture.reader.viewport.copy(zoom = 2f))
                        }
                        fixture.await { it.error == "Controlled detail failure" && 0 in it.failedPages }
                        main { assertSame(original, fixture.reader.bitmap); assertFalse(original.isRecycled) }
                        clickVisibleControl("Close")
                        fixture.await { it.error == null && 0 in it.failedPages }
                        clickVisibleControl("Retry page 1") // The real viewport action, not a model call.
                        fixture.await { attempts.get() == 2 && it.error == "Controlled detail failure" && 0 in it.failedPages }
                        clickVisibleControl("Close")
                        fixture.await { it.error == null && 0 in it.failedPages }
                        main {
                            assertSame("Dismissing the sheet keeps readable pixels", original, fixture.reader.bitmap)
                            assertEquals(horizontal, fixture.reader.horizontalPages)
                        }
                        clickVisibleControl("Retry page 1") // The viewport action must remain reachable at zoom 2.
                        assertTrue("The actual button starts recovery", entered.await(5, TimeUnit.SECONDS))
                        main {
                            assertSame("Retry must not blank the retained page", original, fixture.reader.bitmap)
                            assertFalse(original.isRecycled)
                            assertFalse(fixture.reader.pageLoading)
                        }
                        release.countDown()
                        fixture.await { it.bitmap !== original && it.bitmap != null && it.failedPages.isEmpty() && it.error == null }
                        main {
                            assertTrue(requireNotNull(fixture.reader.bitmap).width > original.width)
                            assertEquals(android.graphics.Color.BLUE, requireNotNull(fixture.reader.bitmap).getPixel(0, 0))
                            assertFalse(original.isRecycled)
                            assertEquals(horizontal, fixture.reader.horizontalPages)
                            assertEquals(2f, fixture.reader.viewport.zoom, 0f)
                        }
                        assertEquals(3, attempts.get())
                        scenario.onActivity { app.dispose() }
                    }
                } finally { release.countDown() }
            }
            assertEquals(1, closes.get())
        }
    }

    @Suppress("DEPRECATION")
    private fun clickVisibleControl(label: String) {
        fun click(node: AccessibilityNodeInfo, depth: Int = 0): Boolean {
            if (depth >= 12 || !node.isEnabled || !node.isVisibleToUser) return false
            if (node.isClickable) {
                val bounds = android.graphics.Rect().also(node::getBoundsInScreen)
                return !bounds.isEmpty && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            val parent = node.parent ?: return false
            return try { click(parent, depth + 1) } finally { parent.recycle() }
        }
        fun visit(node: AccessibilityNodeInfo, depth: Int): Boolean {
            if (depth > 24 || !node.refresh()) return false
            if (node.isVisibleToUser && (node.text?.toString() == label || node.contentDescription?.toString() == label) && click(node)) return true
            for (index in 0 until minOf(node.childCount, 96)) {
                val child = node.getChild(index) ?: continue
                try { if (visit(child, depth + 1)) return true } finally { child.recycle() }
            }
            return false
        }
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            instrumentation.waitForIdleSync()
            val root = instrumentation.uiAutomation.rootInActiveWindow
            if (root != null) try {
                if (root.packageName?.toString() == instrumentation.targetContext.packageName && visit(root, 0)) return
            } finally { root.recycle() }
            SystemClock.sleep(25)
        }
        fail("Visible reader control was unavailable: $label")
    }

    @Test fun cancelledTextWorkersCannotSettleAReenteredSameDocument() {
        for (exit in listOf("home", "background", "pages", "normal-view", "presentation-view")) {
            val closes = AtomicInteger()
            val oldEntered = CountDownLatch(1)
            val oldRelease = CountDownLatch(1)
            val nextEntered = CountDownLatch(1)
            val nextRelease = CountDownLatch(1)
            Fixture(closes).use { fixture ->
                try {
                    val attempts = AtomicInteger()
                    fixture.session.before = { operation -> if (operation == "text") {
                        if (attempts.getAndIncrement() == 0) {
                            oldEntered.countDown(); check(oldRelease.await(15, TimeUnit.SECONDS))
                            throw java.io.IOException("Late cancelled extraction must not become a reader error")
                        } else {
                            nextEntered.countDown(); check(nextRelease.await(15, TimeUnit.SECONDS))
                        }
                    } }
                    lateinit var oldJob: Job
                    main {
                        fixture.reader.setTextMode(true)
                        val field = ReaderModel::class.java.getDeclaredField("extracting").apply { isAccessible = true }
                        val task = requireNotNull(field.get(fixture.reader))
                        oldJob = task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as Job
                    }
                    assertTrue(oldEntered.await(5, TimeUnit.SECONDS))
                    main {
                        when (exit) {
                            "home" -> fixture.reader.showReader(false)
                            "background" -> fixture.reader.setAppVisible(false)
                            "normal-view" -> fixture.reader.choosePageView(false)
                            "presentation-view" -> fixture.reader.choosePageView(true)
                            else -> fixture.reader.setTextMode(false)
                        }
                        assertTrue("Leaving text demand cancels its job", oldJob.isCancelled)
                        assertFalse(fixture.reader.textLoading)
                        assertNull(fixture.reader.text)
                        assertNull(fixture.reader.error)
                        if (exit == "home" || exit == "background") {
                            fixture.reader.loadText()
                            assertFalse("Hidden/background explicit extraction must remain idle", fixture.reader.textLoading)
                        }
                    }
                    assertEquals("Hidden/background extraction must not restart", 1, attempts.get())
                    main {
                        when (exit) {
                            "home" -> fixture.reader.showReader(true)
                            "background" -> fixture.reader.setAppVisible(true)
                            else -> fixture.reader.setTextMode(true)
                        }
                        assertTrue("Reentering the same document starts replacement extraction", fixture.reader.textLoading)
                    }
                    oldRelease.countDown()
                    runBlocking { withTimeout(15_000) { oldJob.join() } }
                    assertTrue(nextEntered.await(5, TimeUnit.SECONDS))
                    main {
                        assertTrue("Old finally must not settle the replacement's loading state", fixture.reader.textLoading)
                        assertNull(fixture.reader.text)
                        assertNull(fixture.reader.error)
                        assertEquals(fixture.hash, fixture.reader.documentHash)
                    }
                    assertEquals("An outstanding session remains leased", 0, closes.get())
                    nextRelease.countDown()
                    fixture.await { it.text == "Recovered text" && !it.textLoading }
                    main { assertNull(fixture.reader.error); assertTrue(fixture.reader.readerVisible) }
                    assertEquals(2, attempts.get())
                } finally { oldRelease.countDown(); nextRelease.countDown() }
            }
            assertEquals("All extraction leases eventually release", 1, closes.get())
        }
    }

    @Test fun lateMetadataFailuresStayInlineAfterClosingOrLeavingTheReader() {
        for (kind in listOf("notes", "contents"))
            for (exit in listOf("visible", "pane", "home", "background")) for (allocation in listOf(false, true)) {
                val closes = AtomicInteger()
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                Fixture(closes).use { fixture ->
                    try {
                        val attempts = AtomicInteger()
                        fixture.session.before = { operation ->
                            if (operation == kind && attempts.getAndIncrement() == 0) {
                                entered.countDown()
                                check(release.await(15, TimeUnit.SECONDS))
                                if (allocation) throw OutOfMemoryError("Controlled $kind allocation failure")
                                throw java.io.IOException("Controlled $kind failure")
                            }
                        }
                        fun start() = main {
                            if (kind == "notes") {
                                fixture.reader.setNotesVisible(false)
                                fixture.reader.setNotesVisible(true)
                            } else fixture.reader.loadContents()
                        }
                        main { if (kind == "notes") assertTrue(requireNotNull(fixture.reader.info).supportsNotes) }
                        start()
                        assertTrue(entered.await(5, TimeUnit.SECONDS))
                        lateinit var pending: Job
                        main {
                            val field = ReaderModel::class.java.getDeclaredField(if (kind == "notes") "annotating" else "outlining")
                                .apply { isAccessible = true }
                            val task = requireNotNull(field.get(fixture.reader))
                            pending = task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as Job
                            when (exit) {
                                "pane" -> if (kind == "notes") fixture.reader.setNotesVisible(false)
                                "home" -> fixture.reader.showReader(false)
                                "background" -> fixture.reader.setAppVisible(false)
                            }
                            // Contents sheet visibility has no model flag; closing it leaves this worker running.
                            assertNull(fixture.reader.error)
                        }
                        val paused = exit == "home" || exit == "background"
                        if (paused) assertTrue("Leaving the reader must cancel optional metadata work", pending.isCancelled)
                        release.countDown()
                        runBlocking { withTimeout(15_000) { pending.join() } }
                        val warningText = if (allocation) "Not enough memory to load $kind." else "Controlled $kind failure"
                        main {
                            if (kind == "notes") {
                                assertFalse(fixture.reader.notesLoading)
                                if (paused) assertTrue("Cancelled metadata must not publish a late warning", fixture.reader.notes.warnings.isEmpty())
                                else assertTrue(fixture.reader.notes.warnings.any { it.contains(warningText) })
                            } else {
                                assertFalse(fixture.reader.contentsLoading)
                                if (paused) assertNull("Cancelled metadata must not publish a late error", fixture.reader.contentsError)
                                else assertTrue(fixture.reader.contentsError?.contains(warningText) == true)
                            }
                        }
                        main {
                            assertNull("Late optional metadata errors must not open a modal on the new destination", fixture.reader.error)
                            assertEquals(fixture.hash, fixture.reader.documentHash)
                            assertEquals(exit != "home", fixture.reader.readerVisible)
                            if (kind == "notes" && exit == "pane") assertFalse(fixture.reader.notesVisible)
                        }
                        assertEquals(1, attempts.get())
                        main {
                            if (exit == "home") fixture.reader.showReader(true)
                            if (exit == "background") fixture.reader.setAppVisible(true)
                        }
                        start()
                        fixture.await {
                            if (kind == "notes") !it.notesLoading && it.notes.entries.any { note -> note.text == "Recovered notes" }
                            else !it.contentsLoading && it.outline.any { entry -> entry.title == "Chapter" }
                        }
                        main {
                            if (kind == "notes") assertTrue(fixture.reader.notes.warnings.isEmpty())
                            else assertNull(fixture.reader.contentsError)
                            assertNull(fixture.reader.error)
                            assertTrue(fixture.reader.readerVisible)
                        }
                        assertEquals(2, attempts.get())
                    } finally { release.countDown() }
                }
                assertEquals("Metadata workers release their session lease", 1, closes.get())
            }
    }

    @Test fun leavingAnActivePageCancelsOnlyObsoleteWorkAndKeepsTheSessionUsable() {
        val closes = AtomicInteger()
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val release = CountDownLatch(1)
        Fixture(closes, pages = 8).use { fixture ->
            try {
                var active: CancellationSignal? = null
                fixture.session.beforeRender = { index, _, signal ->
                    if (index == 0) {
                        active = signal
                        signal.setOnCancelListener { cancelled.countDown(); release.countDown() }
                        entered.countDown()
                        check(release.await(15, TimeUnit.SECONDS))
                    }
                }
                main { fixture.reader.setRenderWidth(720) }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                main {
                    repeat(20) { fixture.reader.requestVisiblePages(0..0) }
                    assertFalse("Unchanged demand must not restart its active page", requireNotNull(active).isCanceled)
                    assertEquals(listOf(0), fixture.session.pages.toList())
                    fixture.reader.goToPage(6)
                }
                assertTrue("Leaving the window cancels obsolete native work", cancelled.await(5, TimeUnit.SECONDS))
                fixture.await { it.page == 6 && it.bitmap != null && !it.pageLoading }
                main {
                    assertTrue(requireNotNull(active).isCanceled)
                    assertEquals(fixture.hash, fixture.reader.documentHash)
                    assertFalse("Cancellation is not a page failure", 0 in fixture.reader.failedPages)
                    assertNull(fixture.reader.error)
                    assertFalse(requireNotNull(fixture.reader.bitmap).isRecycled)
                }
                assertEquals("No obsolete neighboring page should start", 6, fixture.session.pages[1])
                assertEquals("The active document remains leased", 0, closes.get())
            } finally { release.countDown() }
        }
        assertEquals("The session closes once after all cancelled work drains", 1, closes.get())
    }

    @Test fun visiblePagesPrecedeTheRecentsCoverAndNewDemandCancelsThatCover() {
        val closes = AtomicInteger()
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val release = CountDownLatch(1)
        val previews = AtomicInteger()
        Fixture(closes, pages = 8, savePreview = true).use { fixture ->
            try {
                fixture.session.beforeRender = { _, width, signal ->
                    if (width <= DocumentPreviews.WIDTH && previews.getAndIncrement() == 0) {
                        signal.setOnCancelListener { cancelled.countDown(); release.countDown() }
                        entered.countDown()
                        check(release.await(15, TimeUnit.SECONDS))
                    }
                }
                main {
                    fixture.reader.requestVisiblePages(0..2)
                    fixture.reader.setRenderWidth(720)
                }
                assertTrue("The optional cover eventually starts", entered.await(5, TimeUnit.SECONDS))
                main {
                    assertTrue("Every visible page is published before optional cover work",
                        fixture.reader.pageImages.keys.containsAll(listOf(0, 1, 2)))
                    assertEquals(listOf(0, 1, 2), fixture.session.pages.take(3))
                    assertTrue(fixture.session.widths.take(3).all { it == 720 })
                    assertTrue("The bounded next page must already be drawable while the cover is blocked", 3 in fixture.reader.pageImages)
                    assertEquals("Adjacent readiness precedes optional cover rendering", listOf(0, 1, 2, 3, 0), fixture.session.pages.toList())
                    assertEquals(720, fixture.session.widths[3])
                    assertTrue(fixture.session.widths.last() <= DocumentPreviews.WIDTH)
                    assertNull(fixture.reader.error)
                    fixture.reader.goToPage(6)
                }
                assertTrue("New visible demand cancels the optional native cover", cancelled.await(5, TimeUnit.SECONDS))
                fixture.await { it.page == 6 && it.bitmap != null && !it.pageLoading && previews.get() >= 2 }
                main {
                    assertNull(fixture.reader.error)
                    assertTrue(fixture.reader.failedPages.isEmpty())
                    assertFalse(requireNotNull(fixture.reader.bitmap).isRecycled)
                    assertEquals(fixture.hash, fixture.reader.documentHash)
                }
                assertEquals(0, closes.get())
            } finally { release.countDown() }
        }
        assertEquals(1, closes.get())

        val prefetchEntered = CountDownLatch(1)
        val prefetchCancelled = CountDownLatch(1)
        val prefetchRelease = CountDownLatch(1)
        val prefetchAttempts = AtomicInteger()
        Fixture(closes, pages = 8).use { fixture ->
            try {
                fixture.session.beforeRender = { index, _, signal ->
                    if (index == 1 && prefetchAttempts.getAndIncrement() == 0) {
                        signal.setOnCancelListener { prefetchCancelled.countDown(); prefetchRelease.countDown() }
                        prefetchEntered.countDown()
                        check(prefetchRelease.await(15, TimeUnit.SECONDS))
                    }
                }
                main { fixture.reader.setRenderWidth(720) }
                assertTrue("Adjacent prefetch starts after visible page 0", prefetchEntered.await(5, TimeUnit.SECONDS))
                main {
                    assertEquals(listOf(0, 1), fixture.session.pages.toList())
                    assertTrue(0 in fixture.reader.pageImages)
                    // Page 1 remains adjacent to page 2, but must yield to its newly visible pixels.
                    fixture.reader.goToPage(2)
                }
                assertTrue("Visible demand preempts still-adjacent prefetch", prefetchCancelled.await(5, TimeUnit.SECONDS))
                fixture.await { it.page == 2 && it.bitmap != null && !it.pageLoading }
                main {
                    assertEquals(listOf(0, 1, 2), fixture.session.pages.take(3))
                    assertTrue(fixture.reader.failedPages.isEmpty())
                    assertNull(fixture.reader.error)
                    assertFalse(requireNotNull(fixture.reader.bitmap).isRecycled)
                }
                assertEquals("The active session remains leased", 1, closes.get())
            } finally { prefetchRelease.countDown() }
        }
        assertEquals("Each session closes once after its work drains", 2, closes.get())
    }

    @Test fun explicitSelectionPreemptsOptionalPixelsAndResumesAfterSuccessFailureOrCancellation() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.EXPLICIT_SELECTION_PRIORITY)
        for (kind in listOf("cached", "point", "error", "cancel")) {
            val closes = AtomicInteger()
            val cover = kind == "cached" || kind == "cancel"
            val optionalEntered = CountDownLatch(1)
            val optionalCancelled = CountDownLatch(1)
            val optionalRelease = CountDownLatch(1)
            val resumed = CountDownLatch(1)
            val resumedRelease = CountDownLatch(if (kind == "cached") 1 else 0)
            val selectionEntered = CountDownLatch(1)
            val selectionRelease = CountDownLatch(1)
            val attempts = AtomicInteger()
            val selected = PageTextSelection("Selected", listOf(TextBox(0, 8, .1f, .1f, .8f, .2f)),
                TextBoundary(0, .1f, .2f, false), TextBoundary(8, .8f, .2f, false))
            Fixture(closes, pages = 8, savePreview = cover, cachedSelection = kind == "cached",
                pointSelection = kind != "cached").use { fixture ->
                try {
                    var resumedSignal: CancellationSignal? = null
                    var result: PageTextSelection? = null
                    var failure: Throwable? = null
                    var request: Job? = null
                    // Keep the initial automatic text attempt uncached without blocking the cover.
                    fixture.session.pageTextRead = { _, _ -> throw java.io.IOException("Controlled metadata miss") }
                    fixture.session.beforeRender = { index, width, signal ->
                        if (if (cover) width <= DocumentPreviews.WIDTH else index == 1) {
                            if (attempts.incrementAndGet() == 1) {
                                signal.setOnCancelListener { optionalCancelled.countDown(); optionalRelease.countDown() }
                                optionalEntered.countDown()
                                check(optionalRelease.await(15, TimeUnit.SECONDS))
                            } else {
                                resumedSignal = signal
                                resumed.countDown()
                                check(resumedRelease.await(15, TimeUnit.SECONDS))
                            }
                        }
                    }
                    main { fixture.reader.setRenderWidth(720) }
                    assertTrue("$kind optional pixels must start", optionalEntered.await(5, TimeUnit.SECONDS))
                    fun selection(signal: CancellationSignal): PageTextSelection {
                        signal.setOnCancelListener { selectionRelease.countDown() }
                        selectionEntered.countDown()
                        check(selectionRelease.await(15, TimeUnit.SECONDS))
                        signal.throwIfCanceled()
                        if (kind == "error") throw java.io.IOException("Controlled point-selection failure")
                        return selected
                    }
                    fixture.session.pageTextRead = { _, signal -> selection(signal).let { PageText(it.text, it.boxes) } }
                    fixture.session.pointSelectionRead = ::selection
                    main {
                        if (kind == "cached") fixture.reader.requestPageText(0)
                        else request = fixture.reader.viewModelScope.launch {
                            try { result = fixture.reader.selectPageText(0, .1f, .2f, .8f, .2f) }
                            catch (caught: Exception) { failure = caught }
                        }
                    }
                    assertTrue("$kind explicit selection cancels optional work", optionalCancelled.await(5, TimeUnit.SECONDS))
                    assertTrue("$kind explicit selection acquires its session", selectionEntered.await(5, TimeUnit.SECONDS))
                    main {
                        repeat(20) { fixture.reader.requestVisiblePages(0..0) }
                        assertEquals("Viewport callbacks cannot restart optional work during selection", 1, attempts.get())
                        assertFalse(requireNotNull(fixture.reader.bitmap).isRecycled)
                        if (kind == "cancel") requireNotNull(request).cancel()
                    }
                    selectionRelease.countDown()
                    assertTrue("$kind resumes optional rendering after settling", resumed.await(5, TimeUnit.SECONDS))
                    main {
                        when (kind) {
                            "cached" -> {
                                assertEquals("Selected", fixture.reader.pageText[0]?.text)
                                repeat(20) { fixture.reader.requestPageText(0) }
                                assertFalse("Cached text must not preempt resumed pixels", requireNotNull(resumedSignal).isCanceled)
                            }
                            "point" -> { assertSame(selected, result); assertNull(failure) }
                            "error" -> { assertNull(result); assertEquals("Controlled point-selection failure", failure?.message) }
                            "cancel" -> { assertNull(result); assertTrue(requireNotNull(request).isCancelled) }
                        }
                        assertTrue(fixture.reader.failedPages.isEmpty())
                        assertNull(fixture.reader.error)
                    }
                    resumedRelease.countDown()
                    fixture.await { 1 in it.pageImages && !it.pageLoading }
                    assertEquals(0, closes.get())
                } finally {
                    optionalRelease.countDown(); resumedRelease.countDown(); selectionRelease.countDown()
                }
            }
            assertEquals("$kind releases the document once", 1, closes.get())
        }
        for (kind in listOf("success", "error", "cancel", "deferred")) {
            val closes = AtomicInteger()
            val coverEntered = CountDownLatch(1)
            val coverCancelled = CountDownLatch(1)
            val coverRelease = CountDownLatch(1)
            val pauseEntered = CountDownLatch(1)
            val pauseRelease = CountDownLatch(if (kind == "deferred") 0 else 1)
            val pausedAfterSelection = CountDownLatch(1)
            val pauses = AtomicInteger()
            val selectionEntered = CountDownLatch(1)
            val selectionRelease = CountDownLatch(1)
            val resumed = CountDownLatch(1)
            val covers = AtomicInteger()
            val visibleRenders = AtomicInteger()
            Fixture(closes, savePreview = true, sheetSelection = true).use { fixture ->
                try {
                    val viewport = SheetViewport(0, 0.0, 0.0, 1.0, 600, 800)
                    var result: String? = null
                    var failure: Throwable? = null
                    lateinit var request: Job
                    lateinit var retained: Bitmap
                    fixture.session.beforeSheet = { _, settings, signal ->
                        if (settings.mode != ReadingMode.ORIGINAL) visibleRenders.incrementAndGet()
                        else if (covers.incrementAndGet() == 1 && kind != "deferred") {
                            signal.setOnCancelListener { coverCancelled.countDown(); coverRelease.countDown() }
                            coverEntered.countDown()
                            check(coverRelease.await(15, TimeUnit.SECONDS))
                        } else resumed.countDown()
                    }
                    fixture.session.beforeSheetPause = {
                        if (pauses.incrementAndGet() == 1) {
                            pauseEntered.countDown()
                            check(pauseRelease.await(15, TimeUnit.SECONDS))
                        } else pausedAfterSelection.countDown()
                    }
                    fixture.session.sheetSelectionRead = { _, signal ->
                        assertEquals("Text cannot restart a worker before its pause completes", 0L, pauseRelease.count)
                        signal.setOnCancelListener { selectionRelease.countDown() }
                        selectionEntered.countDown()
                        check(selectionRelease.await(15, TimeUnit.SECONDS))
                        signal.throwIfCanceled()
                        if (kind == "error") throw java.io.IOException("Controlled worksheet selection failure")
                        "Selected cell"
                    }
                    main {
                        if (kind == "deferred") ReaderModel::class.java.getDeclaredField("sheetCoverDelay")
                            .apply { isAccessible = true }.setLong(fixture.reader, 1_000L)
                        fixture.reader.requestSheetViewport(viewport)
                    }
                    if (kind == "deferred") fixture.await { it.sheetFrame != null && !it.sheetsLoading }
                    else assertTrue("$kind worksheet cover starts after visible pixels", coverEntered.await(5, TimeUnit.SECONDS))
                    main {
                        retained = requireNotNull(fixture.reader.sheetFrame).bitmap
                        if (kind == "deferred") assertEquals("Copy is admitted during the cover delay", 0, covers.get())
                        request = fixture.reader.viewModelScope.launch {
                            try {
                                result = fixture.reader.sheetSelectionText(SheetCellRange(0, 0, 0, 0, 0))
                                if (kind == "success") fixture.reader.setAppVisible(false)
                            } catch (caught: Exception) { failure = caught }
                        }
                    }
                    if (kind != "deferred") {
                        assertTrue("$kind Copy cancels only the optional cover", coverCancelled.await(5, TimeUnit.SECONDS))
                        assertTrue("$kind old worker reaches retirement", pauseEntered.await(5, TimeUnit.SECONDS))
                        assertEquals("Copy waits for the owned pause barrier", 1L, selectionEntered.count)
                        pauseRelease.countDown()
                    }
                    assertTrue("$kind Copy acquires the available worker", selectionEntered.await(5, TimeUnit.SECONDS))
                    if (kind == "deferred") SystemClock.sleep(1_100) // Cross the original deferred-cover admission point.
                    main {
                        repeat(20) { fixture.reader.requestSheetViewport(viewport) }
                        assertSame(retained, fixture.reader.sheetFrame?.bitmap)
                        assertFalse(retained.isRecycled)
                        assertEquals(1, visibleRenders.get())
                        assertEquals("Optional cover stays suppressed during Copy", if (kind == "deferred") 0 else 1, covers.get())
                        if (kind == "deferred") assertFalse("A deferred cover cannot queue behind Copy's session monitor",
                            ReaderModel::class.java.getDeclaredField("sheetCovering").apply { isAccessible = true }.getBoolean(fixture.reader))
                        if (kind == "cancel") request.cancel()
                    }
                    selectionRelease.countDown()
                    if (kind == "success") {
                        assertTrue("Backgrounding after Copy retires its restarted worker", pausedAfterSelection.await(5, TimeUnit.SECONDS))
                        main {
                            assertSame(retained, fixture.reader.sheetFrame?.bitmap)
                            assertFalse(retained.isRecycled)
                            fixture.reader.setAppVisible(true)
                        }
                    }
                    assertTrue("$kind unsaved cover resumes after selection", resumed.await(5, TimeUnit.SECONDS))
                    main {
                        when (kind) {
                            "success", "deferred" -> { assertEquals("Selected cell", result); assertNull(failure) }
                            "error" -> { assertNull(result); assertEquals("Controlled worksheet selection failure", failure?.message) }
                            "cancel" -> { assertNull(result); assertTrue(request.isCancelled) }
                        }
                        assertSame(retained, fixture.reader.sheetFrame?.bitmap)
                        assertFalse(retained.isRecycled)
                        assertEquals("Resuming a cover never redraws the unchanged visible grid", 1, visibleRenders.get())
                        assertNull(fixture.reader.sheetsError)
                        assertNull(fixture.reader.error)
                    }
                } finally { coverRelease.countDown(); pauseRelease.countDown(); selectionRelease.countDown() }
            }
            assertEquals("$kind worksheet releases the document once", 1, closes.get())
        }
    }

    @Test fun attachedPageExcerptsConvergeWithRealModelPassiveDemandAndThreeTextEntries() {
        val closes = AtomicInteger()
        val reads = CopyOnWriteArrayList<Int>()
        Fixture(closes, pages = 4, cachedSelection = true).use { fixture ->
            val reader = fixture.reader
            val setInfo = ReaderModel::class.java.getDeclaredMethod("setInfo", DocumentInfo::class.java)
                .apply { isAccessible = true }
            main {
                // Finish real pixel work first: this regression isolates stationary metadata
                // convergence, not the separate visible-pixels cancellation policy.
                fixture.session.aspect = { .25f }
                fixture.session.renderSize = 240 to 60
                fixture.session.pageTextRead = { index, signal ->
                    signal.throwIfCanceled()
                    reads += index
                    val visible = "Attached page ${index + 1}"
                    // Return a fresh source on every read so redundant extraction also tests
                    // source-identity invalidation; the unmeasured tail remains selection data.
                    PageText("$visible\nFull selection payload ${index + 1}",
                        listOf(TextBox(0, visible.length, .1f, .1f, .9f, .3f)))
                }
                fixture.session.info = fixture.session.info.copy(supportsPageText = false)
                setInfo.invoke(reader, fixture.session.info)
                reader.setAppearance(ThemeSettings(mode = ReadingMode.ORIGINAL))
                reader.updateCurrentPage(1)
                reader.requestVisiblePages(0..3)
                reader.setRenderWidth(720)
            }
            fixture.await { model ->
                !model.pageLoading && (0..3).all { it in model.pageImages && model.pageAspects[it] == .25f }
            }
            assertTrue("Pixel warmup must not extract page text", reads.isEmpty())
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                var mounted = false
                var collector: Job? = null
                fun snapshot() = NativeReaderPagesState(
                    identity = reader.documentId, count = requireNotNull(reader.info).pageCount,
                    page = reader.anchorPage, fraction = reader.pageFraction, viewport = reader.viewport,
                    positionRevision = reader.pagePositionRevision, images = reader.pageImages,
                    aspects = reader.pageAspects, details = reader.pageDetails, text = reader.pageText,
                    failedPages = reader.failedPages, searchHighlight = null, horizontal = reader.horizontalPages,
                    active = true, accessiblePageText = requireNotNull(reader.info).supportsPageText,
                    retainInactiveRegions = false, paper = android.graphics.Color.WHITE,
                    leadingInset = 0, trailingInset = 0, selectionInsets = ReaderSelectionToolbarInsets(),
                    slideGeometryRevisions = reader.slideGeometryRevisions,
                    pageTextGeneration = reader.pageTextGeneration)
                val projectionField = NativeReaderPages::class.java.getDeclaredField("accessibilityJob")
                    .apply { isAccessible = true }
                val selectingField = ReaderModel::class.java.getDeclaredField("selecting").apply { isAccessible = true }
                val requestsField = ReaderModel::class.java.getDeclaredField("selectionRequests").apply { isAccessible = true }
                fun idle(): Boolean {
                    val task = selectingField.get(reader)
                    val job = task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as? Job
                    return job?.isActive != true && (requestsField.get(reader) as Collection<*>).isEmpty() &&
                        projectionField.get(pages) == null && !pages.isLayoutRequested && !pages.hasPendingAdapterUpdates()
                }
                fun allCaptions() = (0..3).all { index ->
                    val row = pages.findViewHolderForAdapterPosition(index)?.itemView
                    row != null && row.isAttachedToWindow && row.top >= 0 && row.bottom <= pages.height &&
                        row.contentDescription?.toString() == "Page ${index + 1}\nPage text excerpt\nAttached page ${index + 1}"
                }
                try {
                    scenario.onActivity { activity ->
                        val pixelContext = activity.createConfigurationContext(
                            android.content.res.Configuration(activity.resources.configuration).apply { densityDpi = 160 })
                        pages = NativeReaderPages(pixelContext, NativeReaderPagesCallbacks(
                            allowed = { it == reader.documentId },
                            visiblePages = { id, range -> reader.requestVisiblePages(range, id) },
                            measuredPageDemand = { id, range, current, displayed ->
                                reader.requestMeasuredPageDemand(range, current, displayed, id)
                            },
                            position = { id, index, fraction -> reader.updatePagePosition(index, fraction, id) },
                            viewport = { id, value -> reader.updateViewport(value, id) },
                            gestureEnd = {}, zoomAnimation = { id, active -> reader.setZoomAnimation(active, id) },
                            currentPage = { id, index -> reader.updateCurrentPage(index, id) },
                            navigationSettled = {}, scrollDirection = { _, _ -> }, tap = {}, revealControls = { false },
                            retryPage = { id, index -> reader.retryPage(index, id) }, readText = null,
                            requestPageText = { id, index -> reader.requestPageText(index, id) }, selectPageText = null,
                            visibleRegions = { _, _ -> }, // Base-page metadata only; no detail-render demand.
                            requestVisiblePageText = { id, index -> reader.requestPageText(index, id, explicit = false) }))
                        mounted = true
                        // Four 60px rows plus three 8px gaps fit. The one-third reading probe
                        // is at 120px, inside page index 1, so real measured demand protects it.
                        activity.setContentView(android.widget.FrameLayout(activity).apply {
                            addView(pages, android.widget.FrameLayout.LayoutParams(240, 360))
                        })
                        collector = activity.lifecycleScope.launch { reader.changes.collect { pages.bind(snapshot()) } }
                        pages.bind(snapshot())
                    }
                    fixture.await {
                        pages.isAttachedToWindow && !pages.isLayoutRequested && !pages.hasPendingAdapterUpdates() &&
                            reader.page == 1 && (0..3).all { index ->
                                pages.findViewHolderForAdapterPosition(index)?.itemView?.let {
                                    it.isAttachedToWindow && it.top >= 0 && it.bottom <= pages.height
                                } == true
                            }
                    }
                    main {
                        fixture.session.info = fixture.session.info.copy(supportsPageText = true)
                        setInfo.invoke(reader, fixture.session.info)
                        pages.bind(snapshot())
                    }
                    fixture.await {
                        assertEquals("Stationary measured demand must keep current page 1", 1, reader.page)
                        assertTrue("The model cache must remain bounded", reader.pageText.size <= 3)
                        assertTrue("Four stationary slots must converge without a metadata loop: $reads", reads.size <= 12)
                        allCaptions() && idle()
                    }
                    var settledReads = emptyList<Int>()
                    var retainedRows = emptyList<android.view.View>()
                    var absent = -1
                    main {
                        assertEquals(setOf(0, 1, 2, 3), reads.toSet())
                        assertEquals("Protected current-page text must never need re-extraction", 1, reads.count { it == 1 })
                        assertEquals(3, reader.pageText.size)
                        assertNotNull("The real model must protect current-page text", reader.pageText[1])
                        absent = (0..3).single { it !in reader.pageText }
                        assertNull("Cached speech must not synthesize selection metadata", snapshot().selectionText(absent))
                        for ((index, source) in reader.pageText) {
                            assertEquals("Attached page ${index + 1}\nFull selection payload ${index + 1}", source.text)
                            assertSame(source, snapshot().selectionText(index))
                        }
                        settledReads = reads.toList()
                        retainedRows = (0..3).map { requireNotNull(pages.findViewHolderForAdapterPosition(it)).itemView }
                    }
                    repeat(20) {
                        main {
                            // Keep independent model passive requests and ordinary view
                            // bind/publication wakes live; do not replace them with a fake queue.
                            reader.requestMeasuredPageDemand(0..3, 1, true, reader.documentId)
                            pages.bind(snapshot())
                        }
                        instrumentation.waitForIdleSync()
                        fixture.await { allCaptions() && idle() }
                        main {
                            assertEquals("Settled slots must stop further extraction", settledReads, reads.toList())
                            assertEquals(1, reader.page)
                            assertEquals(3, reader.pageText.size)
                            assertNull(reader.pageText[absent])
                            assertNull(snapshot().selectionText(absent))
                            retainedRows.forEachIndexed { index, row ->
                                assertSame(row, pages.findViewHolderForAdapterPosition(index)?.itemView)
                            }
                        }
                    }
                } finally {
                    scenario.onActivity {
                        collector?.cancel()
                        if (mounted) pages.dispose()
                    }
                }
            }
        }
        assertEquals(1, closes.get())
    }

    @Test fun pageTextGenerationAdvancesOnEveryClearIncludingAnAlreadyEmptyCache() {
        val closes = AtomicInteger()
        val reads = AtomicInteger()
        Fixture(closes, cachedSelection = true).use { fixture ->
            val reader = fixture.reader
            val pause = ReaderModel::class.java.getDeclaredMethod("pauseSelection", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
            main {
                fixture.session.info = fixture.session.info.copy(supportsPageText = true)
                ReaderModel::class.java.getDeclaredMethod("setInfo", DocumentInfo::class.java)
                    .apply { isAccessible = true }.invoke(reader, fixture.session.info)
                fixture.session.pageTextRead = { _, signal ->
                    signal.throwIfCanceled()
                    val text = "Generation source ${reads.incrementAndGet()}"
                    PageText(text, listOf(TextBox(0, text.length, .1f, .1f, .9f, .2f)))
                }
                reader.requestPageText(0)
            }
            fixture.await { 0 in it.pageText }
            var clearedGeneration = -1L
            main {
                val identity = reader.documentId
                val generation = reader.pageTextGeneration
                val retained = reader.pageText
                pause.invoke(reader, false)
                assertEquals("Ordinary suspension preserves the text epoch", generation, reader.pageTextGeneration)
                assertSame(retained, reader.pageText)
                pause.invoke(reader, true)
                assertEquals(generation + 1, reader.pageTextGeneration)
                assertTrue(reader.pageText.isEmpty())
                pause.invoke(reader, true)
                assertEquals("An empty cache can still have attached speech to revoke", generation + 2, reader.pageTextGeneration)
                assertTrue(reader.pageText.isEmpty())
                pause.invoke(reader, false)
                assertEquals(generation + 2, reader.pageTextGeneration)
                assertEquals("Session/font invalidation does not require navigation identity", identity, reader.documentId)
                clearedGeneration = reader.pageTextGeneration
                reader.requestPageText(0)
            }
            fixture.await { it.pageText[0]?.text == "Generation source 2" }
            main {
                assertEquals("Successful metadata publication does not advance the epoch", clearedGeneration, reader.pageTextGeneration)
                assertEquals(2, reads.get())
            }
        }
        assertEquals(1, closes.get())
    }

    @Test fun currentPageTextSurvivesOtherCompletionsWithinTheThreeEntryLimit() {
        val closes = AtomicInteger()
        Fixture(closes, pages = 5, cachedSelection = true).use { fixture ->
            // No raster target: isolate the real model's metadata publication policy.
            val texts = (0..4).associateWith { index ->
                val text = "Page $index"
                PageText(text, listOf(TextBox(0, text.length, .1f, .1f, .8f, .2f)))
            }
            val reads = CopyOnWriteArrayList<Int>()
            fixture.session.pageTextRead = { index, signal ->
                signal.throwIfCanceled()
                reads += index
                texts.getValue(index)
            }
            main { fixture.reader.goToPage(1); fixture.reader.requestPageText(1) }
            fixture.await { it.pageText[1] === texts.getValue(1) }
            for (index in listOf(2, 3, 0)) {
                main {
                    val before = fixture.reader.pageText
                    repeat(5) { fixture.reader.requestPageText(1) }
                    assertSame("Cached requests remain read-only", before, fixture.reader.pageText)
                    fixture.reader.requestPageText(index)
                }
                fixture.await { it.pageText[index] === texts.getValue(index) }
                main {
                    assertEquals(1, fixture.reader.page)
                    assertSame("Unrelated completions cannot evict current text", texts.getValue(1), fixture.reader.pageText[1])
                    assertTrue(fixture.reader.pageText.size <= 3)
                }
            }
            assertEquals("Current text is not reparsed to repair an eviction", listOf(1, 2, 3, 0), reads.toList())
            main { fixture.reader.updateCurrentPage(3) }
            for (index in listOf(0, 2, 4)) {
                main { fixture.reader.requestPageText(index) }
                fixture.await { it.pageText[index] === texts.getValue(index) }
                main {
                    assertSame(texts.getValue(3), fixture.reader.pageText[3])
                    assertTrue(fixture.reader.pageText.size <= 3)
                }
            }
            main {
                assertFalse("The former reading page is not permanently pinned", 1 in fixture.reader.pageText)
                assertNull(fixture.reader.error)
            }
        }
        assertEquals(1, closes.get())
    }

    @Test fun latePageTextCompletionProtectsTheReadingPageAtPublication() {
        val closes = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        Fixture(closes, pages = 5, cachedSelection = true).use { fixture ->
            try {
                val texts = (0..4).associateWith { index ->
                    val text = "Page $index"
                    PageText(text, listOf(TextBox(0, text.length, .1f, .1f, .8f, .2f)))
                }
                fixture.session.pageTextRead = { index, signal ->
                    if (index == 4) {
                        entered.countDown()
                        check(release.await(15, TimeUnit.SECONDS))
                    }
                    signal.throwIfCanceled()
                    texts.getValue(index)
                }
                main { fixture.reader.goToPage(1) }
                for (index in listOf(3, 1, 0)) {
                    main { fixture.reader.requestPageText(index) }
                    fixture.await { it.pageText[index] === texts.getValue(index) }
                }
                main { fixture.reader.requestPageText(4) }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                main {
                    fixture.reader.updateCurrentPage(3)
                    assertSame(texts.getValue(3), fixture.reader.pageText[3])
                }
                release.countDown()
                fixture.await { it.pageText[4] === texts.getValue(4) }
                main {
                    assertEquals(3, fixture.reader.page)
                    assertSame("Use publication-time navigation, not the dispatch anchor", texts.getValue(3), fixture.reader.pageText[3])
                    assertEquals(3, fixture.reader.pageText.size)
                    assertNull(fixture.reader.error)
                }
            } finally { release.countDown() }
        }
        assertEquals(1, closes.get())
    }

    @Test fun hiddenReadersCancelQueuedSelectionAndRecoverWithoutDroppingCompletedText() {
        for (background in listOf(false, true)) {
            val closes = AtomicInteger()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            Fixture(closes, pages = 3, cachedSelection = true).use { fixture ->
                try {
                    val completed = PageText("Cached", listOf(TextBox(0, 6, .1f, .1f, .8f, .2f)))
                    fixture.session.pageTextRead = { _, _ -> completed }
                    main { fixture.reader.requestPageText(2) }
                    fixture.await { it.pageText[2] === completed }
                    val reads = CopyOnWriteArrayList<Int>()
                    var signal: CancellationSignal? = null
                    fixture.session.pageTextRead = { index, cancellation ->
                        reads += index
                        signal = cancellation
                        entered.countDown()
                        check(release.await(15, TimeUnit.SECONDS))
                        throw java.io.IOException("Late hidden selection failure")
                    }
                    main {
                        fixture.reader.setAppearance(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ORIGINAL))
                        fixture.reader.setRenderWidth(720)
                    }
                    assertTrue("Visible pixels start automatic selection prefetch", entered.await(5, TimeUnit.SECONDS))
                    lateinit var oldJob: Job
                    main {
                        val task = ReaderModel::class.java.getDeclaredField("selecting").apply { isAccessible = true }.get(fixture.reader)
                        oldJob = task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as Job
                        fixture.reader.requestPageText(0) // The active request becomes explicit.
                        fixture.reader.requestPageText(1) // A second extraction is waiting behind it.
                        if (background) fixture.reader.setAppVisible(false) else fixture.reader.showReader(false)
                        assertTrue(requireNotNull(signal).isCanceled)
                        assertTrue(oldJob.isCancelled)
                        repeat(10) { fixture.reader.requestPageText(1) }
                    }
                    release.countDown()
                    runBlocking { withTimeout(15_000) { oldJob.join() } }
                    main {
                        assertEquals(listOf(0), reads.toList())
                        assertSame(completed, fixture.reader.pageText[2])
                        assertFalse(0 in fixture.reader.pageText || 1 in fixture.reader.pageText)
                        assertNull(fixture.reader.notice)
                        assertNull(fixture.reader.error)
                        assertEquals(0, closes.get())
                    }
                    val recovered = PageText("Recovered", listOf(TextBox(0, 9, .1f, .1f, .8f, .2f)))
                    fixture.session.pageTextRead = { _, cancellation -> cancellation.throwIfCanceled(); recovered }
                    main {
                        if (background) fixture.reader.setAppVisible(true) else fixture.reader.showReader(true)
                        fixture.reader.requestPageText(0)
                    }
                    fixture.await { it.pageText[0] === recovered }
                    main {
                        assertSame(completed, fixture.reader.pageText[2])
                        assertNull(fixture.reader.notice)
                        assertNull(fixture.reader.error)
                    }
                } finally { release.countDown() }
            }
            assertEquals("Cancelled and replacement selection leases close once", 1, closes.get())
        }
    }

    @Test fun failedFirstBaseAllowsPageTextAndWaitsForExplicitRasterRetry() {
        val closes = AtomicInteger()
        Fixture(closes, cachedSelection = true).use { fixture ->
            val text = PageText("Page one", listOf(TextBox(0, 8, .1f, .1f, .8f, .2f)))
            fixture.session.pageTextRead = { _, signal -> signal.throwIfCanceled(); text }
            fixture.session.beforeRender = { _, _, _ -> throw java.io.IOException("Controlled first-base failure") }
            main {
                // This fake supplies page text even when the platform PDF backend does not.
                val info = fixture.session.info.copy(supportsPageText = true)
                fixture.session.info = info
                ReaderModel::class.java.getDeclaredMethod("setInfo", DocumentInfo::class.java)
                    .apply { isAccessible = true }.invoke(fixture.reader, info)
                fixture.reader.setRenderWidth(720)
            }
            fixture.await { 0 in it.failedPages && !it.pageLoading }
            main {
                assertTrue(fixture.reader.pageImages.isEmpty())
                fixture.reader.requestVisiblePages(0..0)
                fixture.reader.requestPageText(0, explicit = false)
            }
            fixture.await { it.pageText[0] === text }
            main {
                assertEquals(listOf(0), fixture.session.pages.toList())
                assertTrue(0 in fixture.reader.failedPages)
                fixture.session.beforeRender = { _, _, _ -> }
                fixture.reader.retryPage(0)
            }
            fixture.await { it.bitmap != null && 0 !in it.failedPages }
            assertEquals(listOf(0, 0), fixture.session.pages.toList())
        }
        assertEquals(1, closes.get())
    }

    @Test fun visiblePixelsPreemptOnlyAutomaticPageText() {
        val closes = AtomicInteger()
        val optionalEntered = CountDownLatch(1)
        val optionalCancelled = CountDownLatch(1)
        val optionalRelease = CountDownLatch(1)
        val explicitEntered = CountDownLatch(1)
        val explicitCancelled = CountDownLatch(1)
        val explicitRelease = CountDownLatch(1)
        val firstAutomatic = AtomicInteger(-1)
        Fixture(closes, pages = 8, cachedSelection = true).use { fixture ->
            try {
                fixture.session.pageTextRead = { index, signal ->
                    when {
                        firstAutomatic.compareAndSet(-1, index) -> {
                            signal.setOnCancelListener {
                                optionalCancelled.countDown()
                                optionalRelease.countDown()
                            }
                            optionalEntered.countDown()
                            check(optionalRelease.await(15, TimeUnit.SECONDS))
                        }
                        index == 5 -> {
                            signal.setOnCancelListener { explicitCancelled.countDown() }
                            explicitEntered.countDown()
                            check(explicitRelease.await(15, TimeUnit.SECONDS))
                        }
                    }
                    signal.throwIfCanceled()
                    val text = "Page $index selection"
                    PageText(text, listOf(TextBox(0, text.length, .1f, .1f, .8f, .2f)))
                }
                main {
                    fixture.reader.updateViewport(ViewportState(zoom = 2f))
                    fixture.reader.requestVisiblePages(0..2)
                    fixture.reader.setRenderWidth(720)
                }
                assertTrue("Automatic page text must eventually start", optionalEntered.await(5, TimeUnit.SECONDS))
                main {
                    assertTrue("All visible bases must precede optional metadata",
                        fixture.reader.pageImages.keys.containsAll(listOf(0, 1, 2)))
                    assertEquals(listOf(0, 1, 2), fixture.session.pages.take(3))
                    fixture.reader.goToPage(6)
                }
                assertTrue("New visible pixels must cancel active optional metadata",
                    optionalCancelled.await(5, TimeUnit.SECONDS))
                fixture.await { it.page == 6 && it.bitmap != null && !it.pageLoading && 6 in it.pageText }

                main { fixture.reader.requestPageText(5) }
                assertTrue("Explicit selection metadata must start", explicitEntered.await(5, TimeUnit.SECONDS))
                main { fixture.reader.goToPage(7) }
                assertFalse("Visible work must not cancel an explicit selection request",
                    explicitCancelled.await(300, TimeUnit.MILLISECONDS))
                main { assertFalse("Visible rendering must wait for the explicit session operation", 7 in fixture.session.pages) }
                explicitRelease.countDown()
                fixture.await { it.page == 7 && it.bitmap != null && !it.pageLoading && it.pageText[5]?.text == "Page 5 selection" }
                main {
                    assertTrue(7 in fixture.session.pages)
                    assertTrue(fixture.reader.failedPages.isEmpty())
                    assertNull(fixture.reader.error)
                    assertEquals(fixture.hash, fixture.reader.documentHash)
                }
                assertEquals("The active session remains leased", 0, closes.get())
            } finally {
                optionalRelease.countDown()
                explicitRelease.countDown()
            }
        }
        assertEquals("The session closes after both metadata workers drain", 1, closes.get())
    }

    @Test fun adjacentAllocationFailureStillSavesCurrentCoverWithoutMoreBaseWork() = adjacentOomCover(coverOom = false)

    @Test fun adjacentAndCoverAllocationFailuresRetainExistingCoverWithoutMoreBaseWork() = adjacentOomCover(coverOom = true)

    private fun adjacentOomCover(coverOom: Boolean) {
        val closes = AtomicInteger()
        Fixture(closes, pages = 5, savePreview = true, isolatedCache = true).use { fixture ->
            val source = File(fixture.context.root, "memory.pdf")
            val sourceBytes = source.readBytes()
            val folder = File(fixture.context.cacheDir, DocumentPreviews.RECENT_CACHE_DIRECTORY).apply { mkdirs() }
            val key = DocumentPreviews.key(fixture.hash, fixture.session.info.mimeType)
            val file = File(folder, "$key.png")
            val oldCover = Bitmap.createBitmap(24, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.RED) }
            val expected = Bitmap.createBitmap(24, 32, Bitmap.Config.ARGB_8888).apply {
                eraseColor(if (coverOom) android.graphics.Color.RED else android.graphics.Color.BLUE)
            }
            try {
                // A valid cached cover is deliberately from another page. The new schedule
                // must still render and replace it, preserving current-page cover semantics.
                DocumentPreviews.write(folder, file, oldCover, fontDependency = PreviewFontDependency.NONE)
                fixture.session.afterRender = { it.eraseColor(android.graphics.Color.BLUE) }
                fixture.session.beforeRender = { index, width, _ ->
                    if (index == 3 && width > DocumentPreviews.WIDTH)
                        throw OutOfMemoryError("Controlled adjacent allocation failure")
                    if (coverOom && width <= DocumentPreviews.WIDTH)
                        throw OutOfMemoryError("Controlled optional cover allocation failure")
                }
                main {
                    fixture.reader.setAppearance(ThemeSettings(ReadingMode.ORIGINAL))
                    fixture.reader.goToPage(2)
                    fixture.reader.setRenderWidth(720)
                }
                val task = ReaderModel::class.java.getDeclaredField("rendering").apply { isAccessible = true }.get(fixture.reader)
                val job = task.javaClass.getDeclaredField("job").apply { isAccessible = true }
                fixture.await { (job.get(task) as? Job)?.isActive != true && it.bitmap != null && !it.pageLoading }
                main {
                    assertEquals("One current base, failed next neighbor, one current cover; no other base allocation",
                        listOf(2, 3, 2), fixture.session.pages.toList())
                    assertEquals(listOf(720, 720), fixture.session.widths.take(2))
                    assertTrue(fixture.session.widths.last() <= DocumentPreviews.WIDTH)
                    assertEquals(setOf(2), fixture.reader.pageImages.keys)
                    assertEquals(setOf(3), fixture.reader.failedPages)
                    assertNull(fixture.reader.error)
                    assertFalse(requireNotNull(fixture.reader.bitmap).isRecycled)
                    assertTrue(fixture.reader.pageImages.values.sumOf { it.bitmap.allocationByteCount.toLong() } <= 48L * 1024 * 1024)
                    assertEquals(fixture.hash, fixture.reader.documentHash)
                }
                val cache = ReaderModel::class.java.getDeclaredField("previews").apply { isAccessible = true }
                    .get(fixture.reader) as DocumentPreviews
                // Validate after the queued writer, never race destructive cache validation
                // against an in-progress PNG/metadata publication.
                runBlocking {
                    assertTrue(cache.hasPageCover(key, 1, CancellationSignal(), PreviewFontDependency.NONE))
                }
                val saved = requireNotNull(DocumentPreviews.readCached(file))
                try {
                    assertEquals(PreviewFontDependency.NONE, saved.fontDependency)
                    assertTrue(if (coverOom) "Failed optional cover must retain the existing exact pixels"
                        else "The real cover output replaces the old page at its original quality", expected.sameAs(saved.image))
                } finally { saved.recycle() }
                assertArrayEquals("Scheduling must not change original document bytes", sourceBytes, source.readBytes())
                assertEquals("The active session remains leased", 0, closes.get())
            } finally { oldCover.recycle(); expected.recycle() }
        }
        assertEquals(1, closes.get())
    }

    @Test fun failedVisibleBasesDoNotAdmitTheAdjacentOomCoverFallback() {
        for (failure in listOf("current-oom", "visible-oom", "visible-error-then-adjacent-oom")) {
            val closes = AtomicInteger()
            Fixture(closes, pages = 4, savePreview = true, isolatedCache = true).use { fixture ->
                fixture.session.beforeRender = { index, _, _ ->
                    when {
                        failure == "current-oom" && index == 0 -> throw OutOfMemoryError("Controlled current allocation failure")
                        failure == "visible-oom" && index == 1 -> throw OutOfMemoryError("Controlled visible allocation failure")
                        failure == "visible-error-then-adjacent-oom" && index == 1 -> throw java.io.IOException("Controlled visible failure")
                        failure == "visible-error-then-adjacent-oom" && index == 2 -> throw OutOfMemoryError("Controlled adjacent allocation failure")
                    }
                }
                main {
                    fixture.reader.requestVisiblePages(0..1)
                    fixture.reader.setRenderWidth(720)
                }
                val task = ReaderModel::class.java.getDeclaredField("rendering").apply { isAccessible = true }.get(fixture.reader)
                val job = task.javaClass.getDeclaredField("job").apply { isAccessible = true }
                fixture.await { (job.get(task) as? Job)?.isActive != true && !it.pageLoading }
                main {
                    val expectedPages = when (failure) {
                        "current-oom" -> listOf(0)
                        "visible-oom" -> listOf(0, 1)
                        else -> listOf(0, 1, 2)
                    }
                    assertEquals("$failure must stop base work without an optional cover", expectedPages, fixture.session.pages.toList())
                    assertTrue(fixture.session.widths.all { it == 720 })
                    if (failure == "current-oom") {
                        assertNull(fixture.reader.bitmap)
                        assertEquals("Not enough memory.", fixture.reader.error)
                        assertEquals(setOf(0), fixture.reader.failedPages)
                    } else {
                        assertNotNull(fixture.reader.bitmap)
                        assertFalse(requireNotNull(fixture.reader.bitmap).isRecycled)
                        assertNull(fixture.reader.error)
                        assertEquals(if (failure == "visible-oom") setOf(1) else setOf(1, 2), fixture.reader.failedPages)
                    }
                    assertEquals(fixture.hash, fixture.reader.documentHash)
                }
            }
            assertEquals(1, closes.get())
        }
    }

    @Test fun anOptionalCoverFailureSettlesOnceWithoutRestartingVisibleWork() {
        val closes = AtomicInteger()
        val previews = AtomicInteger()
        Fixture(closes, pages = 2, savePreview = true).use { fixture ->
            fixture.session.beforeRender = { _, width, _ ->
                if (width <= DocumentPreviews.WIDTH) {
                    previews.incrementAndGet()
                    throw java.io.IOException("Controlled optional cover failure")
                }
            }
            main { fixture.reader.setRenderWidth(720) }
            val field = ReaderModel::class.java.getDeclaredField("rendering").apply { isAccessible = true }
            val task = requireNotNull(field.get(fixture.reader))
            val job = task.javaClass.getDeclaredField("job").apply { isAccessible = true }
            fixture.await { (job.get(task) as? Job)?.isActive != true && it.bitmap != null && !it.pageLoading }
            val rendered = fixture.session.pages.toList()
            main {
                assertEquals("Adjacent readiness precedes the single failed optional attempt", listOf(0, 1, 0), rendered)
                repeat(20) { fixture.reader.requestVisiblePages(0..0) }
                assertTrue("Stable demand stays settled", (job.get(task) as? Job)?.isActive != true)
                assertNull(fixture.reader.error)
                assertTrue(fixture.reader.failedPages.isEmpty())
                assertFalse(requireNotNull(fixture.reader.bitmap).isRecycled)
            }
            assertEquals(1, previews.get())
            assertEquals(rendered, fixture.session.pages.toList())
            assertEquals(0, closes.get())
        }
        assertEquals(1, closes.get())
    }

    @Test fun explicitExportPreemptsOptionalRenderingAndResumesAfterSuccessOrCancellation() {
        for (cover in listOf(true, false)) {
            val closes = AtomicInteger()
            val workEntered = CountDownLatch(1)
            val workCancelled = CountDownLatch(1)
            val releaseWork = CountDownLatch(1)
            val exportEntered = CountDownLatch(1)
            val releaseExport = CountDownLatch(1)
            val attempts = AtomicInteger()
            val sessionLock = Any()
            Fixture(closes, pages = 2, savePreview = cover).use { fixture ->
                try {
                    // Model the Office session monitor without changing other fake-session behavior.
                    fixture.session.beforeRender = { index, width, signal ->
                        val optional = if (cover) width <= DocumentPreviews.WIDTH else index == 1
                        if (optional && attempts.getAndIncrement() == 0) synchronized(sessionLock) {
                            signal.setOnCancelListener { workCancelled.countDown(); releaseWork.countDown() }
                            workEntered.countDown()
                            check(releaseWork.await(15, TimeUnit.SECONDS))
                            signal.throwIfCanceled()
                        }
                    }
                    fixture.session.before = { operation -> if (operation == "text") synchronized(sessionLock) {
                        exportEntered.countDown()
                        check(releaseExport.await(15, TimeUnit.SECONDS))
                    } }
                    main {
                        fixture.reader.requestVisiblePages(0..0)
                        fixture.reader.setRenderWidth(720)
                    }
                    assertTrue("Optional work must own the session first", workEntered.await(5, TimeUnit.SECONDS))
                    val task = requireNotNull(ReaderModel::class.java.getDeclaredField("rendering")
                        .apply { isAccessible = true }.get(fixture.reader))
                    val job = task.javaClass.getDeclaredField("job").apply { isAccessible = true }
                    lateinit var previous: Job
                    lateinit var published: Bitmap
                    val destination = File(fixture.context.root, "priority.txt")
                    main {
                        previous = job.get(task) as Job
                        published = requireNotNull(fixture.reader.bitmap)
                        assertEquals(if (cover) listOf(0, 1, 0) else listOf(0, 1), fixture.session.pages.toList())
                        assertNotNull(fixture.reader.prepareExport(ReaderModel.ExportKind.TEXT))
                        fixture.reader.export(Uri.fromFile(destination))
                        assertTrue(fixture.reader.exporting)
                        assertSame("Export must not blank published pixels", published, fixture.reader.bitmap)
                    }
                    assertTrue("Accepted export cancels optional rendering", workCancelled.await(5, TimeUnit.SECONDS))
                    assertTrue("Export acquires the released session", exportEntered.await(5, TimeUnit.SECONDS))
                    // Join only on the instrumentation thread, never the UI thread.
                    runBlocking { withTimeout(15_000) { previous.join() } }
                    main {
                        repeat(20) { fixture.reader.requestVisiblePages(0..0) }
                        assertTrue(fixture.reader.exporting)
                        assertFalse("Viewport notifications cannot restart work during export", (job.get(task) as? Job)?.isActive == true)
                        assertEquals(1, attempts.get())
                        assertSame(published, fixture.reader.bitmap)
                        assertFalse(published.isRecycled)
                        assertEquals("Export and reader still own the session", 0, closes.get())
                        if (!cover) fixture.reader.cancelExportAction().invoke()
                    }
                    releaseExport.countDown()
                    fixture.await { !it.exporting && attempts.get() >= 2 && 1 in it.pageImages }
                    main {
                        assertSame("Unchanged visible pixels survive export and resumed prefetch", published, fixture.reader.bitmap)
                        assertFalse(published.isRecycled)
                        assertNull(fixture.reader.error)
                        assertTrue(fixture.reader.failedPages.isEmpty())
                        assertEquals(fixture.hash, fixture.reader.documentHash)
                        assertEquals(if (cover) "Export saved." else "Export cancelled; the destination may be incomplete.", fixture.reader.notice)
                    }
                    if (cover) assertEquals("Recovered text", destination.readText())
                    assertEquals(0, closes.get())
                } finally { releaseWork.countDown(); releaseExport.countDown() }
            }
            assertEquals("All reader/export leases close exactly once", 1, closes.get())
        }
        for (cancelExport in listOf(false, true)) {
            val closes = AtomicInteger()
            val coverEntered = CountDownLatch(1)
            val coverCancelled = CountDownLatch(1)
            val releaseCover = CountDownLatch(1)
            val exportEntered = CountDownLatch(1)
            val releaseExport = CountDownLatch(1)
            val attempts = AtomicInteger()
            val sessionLock = Any()
            val flow = MarkdownDocument.parse("# Recovered text")
            Fixture(closes).use { fixture ->
                try {
                    fixture.session.rich = flow
                    fixture.session.beforeRender = { _, _, signal -> synchronized(sessionLock) {
                        attempts.incrementAndGet()
                        signal.setOnCancelListener { coverCancelled.countDown(); releaseCover.countDown() }
                        coverEntered.countDown()
                        check(releaseCover.await(15, TimeUnit.SECONDS))
                        signal.throwIfCanceled()
                    } }
                    fixture.session.before = { operation -> if (operation == "text") synchronized(sessionLock) {
                        exportEntered.countDown()
                        check(releaseExport.await(15, TimeUnit.SECONDS))
                    } }
                    main { fixture.reader.loadText() }
                    assertTrue("The published Markdown flow starts its optional cover", coverEntered.await(5, TimeUnit.SECONDS))
                    val task = requireNotNull(ReaderModel::class.java.getDeclaredField("extracting")
                        .apply { isAccessible = true }.get(fixture.reader))
                    val job = task.javaClass.getDeclaredField("job").apply { isAccessible = true }
                    lateinit var previous: Job
                    val destination = File(fixture.context.root, "markdown-priority.txt")
                    main {
                        previous = job.get(task) as Job
                        assertSame(flow, fixture.reader.markdown)
                        assertSame(flow.plainText, fixture.reader.text)
                        assertFalse("Mandatory text is ready before optional cover cancellation", fixture.reader.textLoading)
                        assertNotNull(fixture.reader.prepareExport(ReaderModel.ExportKind.TEXT))
                        fixture.reader.export(Uri.fromFile(destination))
                    }
                    assertTrue("Export cancels the extracting task's optional cover", coverCancelled.await(5, TimeUnit.SECONDS))
                    assertTrue("Export acquires the Markdown session without waiting for its cover", exportEntered.await(5, TimeUnit.SECONDS))
                    runBlocking { withTimeout(15_000) { previous.join() } }
                    main {
                        repeat(20) { fixture.reader.loadText() }
                        assertTrue(fixture.reader.exporting)
                        assertFalse((job.get(task) as? Job)?.isActive == true)
                        assertSame(flow, fixture.reader.markdown)
                        assertSame(flow.plainText, fixture.reader.text)
                        assertFalse(fixture.reader.textLoading)
                        assertEquals(1, attempts.get())
                        assertEquals(0, closes.get())
                        if (cancelExport) fixture.reader.cancelExportAction().invoke()
                    }
                    releaseExport.countDown()
                    fixture.await { !it.exporting }
                    main {
                        assertSame(flow, fixture.reader.markdown)
                        assertSame(flow.plainText, fixture.reader.text)
                        assertEquals(fixture.hash, fixture.reader.documentHash)
                        assertNull(fixture.reader.error)
                        assertTrue(fixture.reader.failedPages.isEmpty())
                        assertEquals(if (cancelExport) "Export cancelled; the destination may be incomplete." else "Export saved.", fixture.reader.notice)
                    }
                    assertEquals("Published flow must not restart its cancelled optional cover", 1, attempts.get())
                    if (!cancelExport) assertEquals(flow.plainText, destination.readText())
                    assertEquals(0, closes.get())
                } finally { releaseCover.countDown(); releaseExport.countDown() }
            }
            assertEquals("Markdown reader/export leases close exactly once", 1, closes.get())
        }

    }

    @Test fun acceptedLaterSlideAndRegionPublishSessionWarningsOnce() {
        app.smallthingz.alldoc.sources.OwnedHeadlessGuard.admitIfRequested(
            app.smallthingz.alldoc.sources.OwnedHeadlessGuard.READER_WARNING_SUCCESS)
        val closes = AtomicInteger()
        Fixture(closes, pages = 2).use { fixture ->
            val pageNote = "Some path gradient geometry is approximated"
            val regionNote = "Region receipt limitation"
            fixture.session.beforeRender = { index, _, _ ->
                if (index == 1) fixture.session.info = fixture.session.info.copy(warnings = listOf(pageNote))
            }
            main {
                fixture.reader.setAppearance(ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.ORIGINAL))
                fixture.reader.goToPage(1)
                fixture.reader.setRenderWidth(720)
            }
            fixture.await { it.pageImages[1] != null && pageNote in it.info!!.warnings }
            fixture.session.afterRegion = { _, _, _, _ ->
                fixture.session.info = fixture.session.info.copy(warnings = listOf(pageNote, regionNote, regionNote))
            }
            val region = PageRegion(.1f, .1f, .7f, .7f, 128, 128)
            main { fixture.reader.requestVisibleRegions(mapOf(1 to region)) }
            fixture.await { it.pageDetails[1] != null && detailJob(it)?.isActive != true }
            main {
                assertEquals(1, fixture.reader.info!!.warnings.count { it == pageNote })
                assertEquals(1, fixture.reader.info!!.warnings.count { it == regionNote })
            }
        }
        assertEquals(1, closes.get())
    }

    @Test fun failedPageAndRegionDoNotPublishSessionWarnings() {
        app.smallthingz.alldoc.sources.OwnedHeadlessGuard.admitIfRequested(
            app.smallthingz.alldoc.sources.OwnedHeadlessGuard.READER_WARNING_FAILURE)
        for (region in listOf(false, true)) {
            val closes = AtomicInteger()
            Fixture(closes).use { fixture ->
                val note = "Failed receipt must stay private"
                if (region) {
                    main { fixture.reader.setRenderWidth(720) }
                    fixture.await { it.bitmap != null && !it.pageLoading }
                    fixture.session.afterRegion = { _, _, _, _ ->
                        fixture.session.info = fixture.session.info.copy(warnings = listOf(note))
                        throw java.io.IOException("authored region failure")
                    }
                    main { fixture.reader.requestVisibleRegions(mapOf(0 to PageRegion(.1f,.1f,.7f,.7f,128,128))) }
                } else {
                    fixture.session.afterRender = {
                        fixture.session.info = fixture.session.info.copy(warnings = listOf(note))
                        throw java.io.IOException("authored page failure")
                    }
                    main { fixture.reader.setRenderWidth(720) }
                }
                fixture.await { 0 in it.failedPages }
                main { assertFalse(note in fixture.reader.info!!.warnings) }
            }
            assertEquals(1, closes.get())
        }

        val closes = AtomicInteger()
        Fixture(closes).use { fixture ->
            main {
                fixture.reader.setAppearance(ThemeSettings(ReadingMode.ORIGINAL))
                fixture.reader.setRenderWidth(720)
            }
            fixture.await { it.bitmap != null && !it.pageLoading }
            val warm = PageRegion(0f, 0f, .2f, .2f, 64, 64)
            val pending = PageRegion(.1f, .1f, .6f, .6f, 128, 128)
            main { fixture.reader.requestVisibleRegions(mapOf(0 to warm)) }
            fixture.await { it.pageDetails[0]?.region == pageDetailHalo(warm, 1) && detailJob(it)?.isActive != true }
            lateinit var retained: Bitmap
            lateinit var base: Bitmap
            lateinit var warnings: List<String>
            main {
                retained = requireNotNull(fixture.reader.pageDetails[0]).bitmap
                base = requireNotNull(fixture.reader.bitmap)
                warnings = requireNotNull(fixture.reader.info).warnings
            }
            val replacements = CopyOnWriteArrayList<Bitmap>()
            val warningReads = AtomicInteger()
            fixture.session.afterRegion = { _, _, image, _ ->
                replacements += image
                fixture.session.info = fixture.session.info.copy(warnings = object : AbstractList<String>() {
                    override val size = 1
                    override fun get(index: Int): String {
                        warningReads.incrementAndGet()
                        throw OutOfMemoryError("authored warning preparation failure")
                    }
                })
            }
            main { fixture.reader.requestVisibleRegions(mapOf(0 to pending)) }
            fixture.await { 0 in it.failedPages && detailJob(it)?.isActive != true }
            main {
                assertTrue("The rendered replacement must reach warning preparation", warningReads.get() > 0)
                assertSame("Failed preparation preserves the preceding detail", retained, fixture.reader.pageDetails[0]?.bitmap)
                assertSame("The usable base page remains published", base, fixture.reader.bitmap)
                assertFalse(retained.isRecycled)
                assertFalse(base.isRecycled)
                assertEquals(warnings, fixture.reader.info!!.warnings)
                assertNull(fixture.reader.error)
            }
            assertEquals(1, replacements.size)
            assertTrue("Only the unpublished failed replacement is recycled", replacements.single().isRecycled)
            val note = "Recovered region receipt"
            fixture.session.afterRegion = { _, _, image, _ ->
                replacements += image
                fixture.session.info = fixture.session.info.copy(warnings = listOf(note, note))
            }
            main { fixture.reader.retryPage(0) }
            fixture.await { it.pageDetails[0]?.region == pageDetailHalo(pending, 1) && detailJob(it)?.isActive != true }
            main {
                assertEquals(2, replacements.size)
                assertSame(replacements.last(), fixture.reader.pageDetails[0]?.bitmap)
                assertFalse(replacements.last().isRecycled)
                assertFalse("A View may still retain the preceding detail", retained.isRecycled)
                assertSame(base, fixture.reader.bitmap)
                assertTrue(fixture.reader.failedPages.isEmpty())
                assertEquals(1, fixture.reader.info!!.warnings.count { it == note })
                assertNull(fixture.reader.error)
            }
        }
        assertEquals(1, closes.get())
    }

    @Test fun cancelledOrReplacedPageAndRegionDoNotPublishLateWarnings() {
        app.smallthingz.alldoc.sources.OwnedHeadlessGuard.admitIfRequested(
            app.smallthingz.alldoc.sources.OwnedHeadlessGuard.READER_WARNING_LIFECYCLE)
        for (region in listOf(false, true)) for (replace in listOf(false, true)) {
            val closes = AtomicInteger()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            Fixture(closes).use { fixture ->
                try {
                    if (region) {
                        main { fixture.reader.setRenderWidth(720) }
                        fixture.await { it.bitmap != null && !it.pageLoading }
                    }
                    val note = "Late receipt must stay private"
                    val late = {
                        entered.countDown()
                        check(release.await(15, TimeUnit.SECONDS))
                        fixture.session.info = fixture.session.info.copy(warnings = listOf(note))
                    }
                    if (region) fixture.session.afterRegion = { _, _, _, _ -> late() }
                    else fixture.session.afterRender = { late() }
                    lateinit var work: Job
                    main {
                        if (region) {
                            fixture.reader.requestVisibleRegions(mapOf(0 to PageRegion(.1f,.1f,.7f,.7f,128,128)))
                            work = requireNotNull(detailJob(fixture.reader))
                        } else {
                            fixture.reader.setRenderWidth(720)
                            val task = ReaderModel::class.java.getDeclaredField("rendering").apply { isAccessible = true }.get(fixture.reader)
                            work = task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as Job
                        }
                    }
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    main {
                        if (replace) {
                            val file = File(fixture.context.root, "warning-replacement.fb2").apply {
                                writeText("<FictionBook><body><section><p>Replacement document</p></section></body></FictionBook>")
                            }
                            fixture.reader.open(Uri.fromFile(file))
                        } else fixture.reader.showReader(false)
                        assertTrue(work.isCancelled)
                    }
                    release.countDown()
                    runBlocking { withTimeout(15_000) { work.join() } }
                    if (replace) fixture.await { it.currentTitle == "warning-replacement.fb2" && it.info != null && !it.loading }
                    main { assertFalse(note in fixture.reader.info!!.warnings) }
                } finally { release.countDown() }
            }
            assertEquals(1, closes.get())
        }
    }

    private class FakeSession(@Volatile override var info: DocumentInfo, private val closes: AtomicInteger) : DocumentSession {
        @Volatile var pageTextRead: ((Int, CancellationSignal) -> PageText?)? = null
        @Volatile var pointSelectionRead: ((CancellationSignal) -> PageTextSelection?)? = null
        @Volatile var beforeSheet: (SheetViewport, ThemeSettings, CancellationSignal) -> Unit = { _, _, _ -> }
        @Volatile var beforeSheetPause: () -> Unit = {}
        @Volatile var sheetSelectionRead: ((SheetCellRange, CancellationSignal) -> String?)? = null
        @Volatile var before: (String) -> Unit = {}
        @Volatile var beforeMetadata: (String, CancellationSignal) -> Unit = { _, _ -> }
        @Volatile var beforeRender: (Int, Int, CancellationSignal) -> Unit = { _, _, _ -> }
        @Volatile var afterRender: (Bitmap) -> Unit = {}
        @Volatile var afterRegion: (Int, PageRegion, Bitmap, CancellationSignal) -> Unit = { _, _, _, _ -> }
        @Volatile var regionAppearance: (ThemeSettings) -> Unit = {}
        @Volatile var regionContext: (Int, RegionThemeContext?) -> Unit = { _, _ -> }
        @Volatile var trackThemeContexts = false
        @Volatile var cachedThemeContext: Pair<Int, RegionThemeContext>? = null
        val themedContexts = CopyOnWriteArrayList<Pair<Int, RegionThemeContext>>()
        @Volatile var aspect: ((Int) -> Float)? = null
        var renderSize = 24 to 32
        var rich: MarkdownDocument? = null
        val pages = CopyOnWriteArrayList<Int>()
        val widths = CopyOnWriteArrayList<Int>()
        val regionCalls = CopyOnWriteArrayList<Pair<Int, PageRegion>>()
        @Synchronized override fun workbook(signal: CancellationSignal): WorkbookInfo? {
            signal.throwIfCanceled()
            return if (info.supportsSheets) WorkbookInfo(listOf(SheetInfo(0, "Sheet", 100, 100, 20, 20, 10_000.0, 10_000.0)), 0) else null
        }
        @Synchronized override fun sheetGeometry(index: Int, signal: CancellationSignal): SheetGeometry? =
            workbook(signal)?.sheets?.firstOrNull { it.index == index }?.let { SheetGeometry(it) }
        @Synchronized override fun renderSheet(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            beforeSheet(viewport, settings, signal); signal.throwIfCanceled()
            return Bitmap.createBitmap(viewport.width, viewport.height, Bitmap.Config.ARGB_8888)
        }
        @Synchronized override fun sheetText(range: SheetCellRange, signal: CancellationSignal): String? =
            sheetSelectionRead?.invoke(range, signal)
        @Synchronized override fun pauseSheets() { beforeSheetPause() }
        override fun pageText(index: Int, signal: CancellationSignal): PageText? =
            pageTextRead?.invoke(index, signal) ?: super<DocumentSession>.pageText(index, signal)
        override fun selectPageText(index: Int, startX: Float, startY: Float, endX: Float, endY: Float,
            signal: CancellationSignal): PageTextSelection? = pointSelectionRead?.invoke(signal)
        override fun pageAspect(index: Int, signal: CancellationSignal): Float {
            signal.throwIfCanceled()
            return aspect?.invoke(index) ?: super<DocumentSession>.pageAspect(index, signal)
        }
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            pages += index
            widths += width
            before("page")
            beforeRender(index, width, signal)
            signal.throwIfCanceled()
            val image = Bitmap.createBitmap(renderSize.first, renderSize.second, Bitmap.Config.ARGB_8888)
            try { afterRender(image); return image } catch (failure: Throwable) { image.recycle(); throw failure }
        }
        override fun themePage(index: Int, bitmap: Bitmap, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            if (!trackThemeContexts) return super<DocumentSession>.themePage(index, bitmap, settings, signal)
            val context = BitmapTheme.prepareContext(bitmap, settings, signal)
            cachedThemeContext = index to context
            themedContexts += index to context
            return bitmap
        }
        override fun pageThemeContext(index: Int, settings: ThemeSettings, signal: CancellationSignal): RegionThemeContext? {
            signal.throwIfCanceled()
            return cachedThemeContext?.takeIf { it.first == index && it.second.settings == settings }?.second
        }
        override fun renderRegionWithContext(index: Int, region: PageRegion, settings: ThemeSettings,
            signal: CancellationSignal, context: RegionThemeContext?): Bitmap {
            regionContext(index, context)
            return renderRegion(index, region, settings, signal)
        }
        override fun renderRegion(index: Int, region: PageRegion, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            regionCalls += index to region
            regionAppearance(settings)
            before("region")
            signal.throwIfCanceled()
            val image = Bitmap.createBitmap(region.width, region.height, Bitmap.Config.ARGB_8888)
            try { afterRegion(index, region, image, signal); return image }
            catch (failure: Throwable) { image.recycle(); throw failure }
        }
        override fun markdown(signal: CancellationSignal): MarkdownDocument? { signal.throwIfCanceled(); return rich }
        override fun text(signal: CancellationSignal): String { before("text"); signal.throwIfCanceled(); return "Recovered text" }
        override fun notes(signal: CancellationSignal): DocumentNotes {
            beforeMetadata("notes", signal); before("notes"); signal.throwIfCanceled()
            return DocumentNotes(listOf(DocumentNote("Recovered notes")))
        }
        override fun json(signal: CancellationSignal) = "{}"
        override fun outline(signal: CancellationSignal): List<DocumentOutlineEntry> {
            beforeMetadata("contents", signal); before("contents"); signal.throwIfCanceled(); return listOf(DocumentOutlineEntry("Chapter", 0))
        }
        override fun close() { closes.incrementAndGet() }
    }

    private inner class Fixture(closes: AtomicInteger, pages: Int = 1, savePreview: Boolean = false,
        cachedSelection: Boolean = false, pointSelection: Boolean = false, sheetSelection: Boolean = false,
        private val isolatedCache: Boolean = false) : Closeable {
        val context = ScopedContext(instrumentation.targetContext, isolatedCache)
        private val store = DocumentStore(context)
        private val sources = DocumentSources(context)
        private val application = object : Application() { init { attachBaseContext(context) } }
        private val owner = ViewModelStore()
        lateinit var reader: ReaderModel
        lateinit var session: FakeSession
        lateinit var hash: String
        init {
            val file = File(context.root, "memory.pdf").also { writeReaderPdf(it, pages = pages) }
            main { reader = ReaderModel(application, store, sources); owner.put("reader", reader); reader.open(Uri.fromFile(file)) }
            await { it.info != null && !it.loading }
            main {
                hash = requireNotNull(reader.documentHash)
                val info = requireNotNull(reader.info).let {
                    if (cachedSelection || pointSelection || sheetSelection) it.copy(supportsPointSelection = pointSelection,
                        supportsSheets = sheetSelection, pageCount = if (sheetSelection) 0 else it.pageCount) else it
                }
                assertTrue(info.textAvailable)
                if (cachedSelection || pointSelection || sheetSelection) {
                    // Exercise either admission path independently of the fixture PDF's platform API.
                    ReaderModel::class.java.getDeclaredMethod("setInfo", DocumentInfo::class.java)
                        .apply { isAccessible = true }.invoke(reader, info)
                }
                session = FakeSession(info, closes)
                // Allocation stressors isolate viewport work; scheduling tests also enable the small cover.
                // Native cover sizing and ownership are covered by DocumentPreviewsTest and LibraryPreviewsTest.
                ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true }
                    .setBoolean(reader, !savePreview)
                // Replace only the worker session; exercise the real model's normal public commands.
                val field = ReaderModel::class.java.getDeclaredField("current").apply { isAccessible = true }
                val previous = requireNotNull(field.get(reader))
                val retire = previous.javaClass.getDeclaredMethod("retire").apply { isAccessible = true }
                val editSource = ReaderModel::class.java.declaredClasses.single { it.simpleName == "EditSourceAdmission" }
                val constructor = previous.javaClass.getDeclaredConstructor(DocumentSession::class.java,
                    app.smallthingz.alldoc.sources.OriginalSnapshot::class.java, editSource,
                    String::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
                // FakeSession has no original/edit source or font generation; match its Lease defaults.
                val replacement = constructor.newInstance(session, null, null, null, false)
                field.set(reader, replacement)
                retire.invoke(previous)
            }
        }
        fun await(ready: (ReaderModel) -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 15_000
            while (SystemClock.uptimeMillis() < deadline) {
                var result = false
                main { result = ready(reader) }
                if (result) return
                SystemClock.sleep(25)
            }
            fail("Allocation recovery did not settle")
        }
        override fun close() {
            var job: Job? = null
            main { job = reader.viewModelScope.coroutineContext[Job]; owner.clear() }
            runBlocking { withTimeout(15_000) { job?.join() } }
            for (name in listOf("StateWorker", "CloseWorker")) {
                val field = ReaderModel::class.java.getDeclaredField(name).apply { isAccessible = true }
                (field.get(null) as ExecutorService).submit {}.get(15, TimeUnit.SECONDS)
            }
            store.close(); sources.close()
            if (isolatedCache) {
                // Owner close cancels demand, but an already admitted PNG writer may still
                // finish. Drain both existing workers off-main before deleting this root,
                // including assertion-failure paths that never reached hasPageCover.
                for (type in listOf(LibraryPreviews::class.java, DocumentPreviews::class.java)) {
                    val worker = type.getDeclaredField("worker").apply { isAccessible = true }.get(null) as java.util.concurrent.Executor
                    val drained = CountDownLatch(1)
                    worker.execute { drained.countDown() }
                    assertTrue("${type.simpleName} must finish before isolated-cache deletion", drained.await(15, TimeUnit.SECONDS))
                }
            }
            context.clear()
        }
    }

    private class ScopedContext(base: Context, private val isolatedCache: Boolean = false) : ContextWrapper(base) {
        val root = File(base.cacheDir, "reader-allocation-${UUID.randomUUID()}").apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getCacheDir(): File = if (isolatedCache) File(root, "cache").apply { mkdirs() } else super.getCacheDir()
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, handler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).path, factory, handler)
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences(root.name + "-" + name, mode)
        fun clear() { super.deleteSharedPreferences(root.name + "-reader"); root.deleteRecursively() }
    }

    @Test fun observedBaseRemovalAndReadmissionMatchUnobservedModelRequests() {
        // Both variants exercise the model; only the opted-in variant qualifies event evidence.
        val enabled = app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING
        data class Outcome(val calls: List<Int>, val widths: List<Int>, val order: List<Int>)
        fun exercise(observed: Boolean): Outcome {
            val closes = AtomicInteger()
            lateinit var outcome: Outcome
            Fixture(closes, pages = 3).use { fixture ->
                fixture.session.renderSize = 720 to 1080
                main {
                    fixture.reader.setAppearance(ThemeSettings(ReadingMode.ORIGINAL))
                    fixture.reader.requestVisiblePages(0..1); fixture.reader.setRenderWidth(720)
                }
                val task = ReaderModel::class.java.getDeclaredField("rendering").apply { isAccessible = true }.get(fixture.reader)
                val job = task.javaClass.getDeclaredField("job").apply { isAccessible = true }
                fun settle() = fixture.await { it.pageImages.keys == setOf(0, 1, 2) && (job.get(task) as? Job)?.isActive != true }
                settle()
                var probe: app.smallthingz.alldoc.engine.PageBaseObservation? = null
                lateinit var old: Bitmap
                main {
                    if (observed) {
                        probe = fixture.reader.beginPageBaseObservation(2)
                        assertEquals("Attachment obeys the actual build variant", enabled, probe != null)
                    }
                    old = fixture.reader.pageImages.getValue(2).bitmap
                    fixture.reader.setAppVisible(false)
                    assertEquals(setOf(0, 1), fixture.reader.pageImages.keys)
                    fixture.reader.setAppVisible(true)
                }
                settle()
                main {
                    assertNotSame(old, fixture.reader.pageImages.getValue(2).bitmap)
                    assertFalse(old.isRecycled)
                    outcome = Outcome(fixture.session.pages.toList(), fixture.session.widths.toList(), fixture.reader.pageImages.keys.toList())
                    probe?.let { recorder ->
                        val snap = recorder.snapshot(); assertTrue(snap.complete)
                        val removal = snap.events.first { it.kind == app.smallthingz.alldoc.engine.PageBaseObservation.Kind.MAP_WRITE && it.before != null && it.after == null }
                        val request = snap.events.first { it.kind == app.smallthingz.alldoc.engine.PageBaseObservation.Kind.REQUEST }
                        val publish = snap.events.first { it.kind == app.smallthingz.alldoc.engine.PageBaseObservation.Kind.MAP_WRITE && it.before == null && it.after != null }
                        assertTrue(removal.sequence < request.sequence && request.sequence < publish.sequence)
                        assertEquals(app.smallthingz.alldoc.engine.PageBaseObservation.Reason.ADMITTED_ABSENT, request.reason)
                        assertNull(request.before); assertEquals(listOf(0, 1, 2), request.wanted)
                        assertTrue(removal.before!!.bitmap != publish.after!!.bitmap)
                        assertTrue(snap.events.any { it.kind == app.smallthingz.alldoc.engine.PageBaseObservation.Kind.RETENTION && it.reason == app.smallthingz.alldoc.engine.PageBaseObservation.Reason.SELECTED })
                        recorder.close()
                    }
                }
            }
            assertEquals(1, closes.get());return outcome
        }
        val off = exercise(false);val on = exercise(true)
        assertEquals(listOf(0, 1, 2, 2), on.calls);assertEquals(off, on)
    }

    @Test fun observedContextRebuildIsRetainedBaseDemandNotAbsentBaseDemand() {
        val enabled = app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING
        Fixture(AtomicInteger(), pages = 3).use { fixture ->
            fixture.session.trackThemeContexts = true
            var probe: app.smallthingz.alldoc.engine.PageBaseObservation? = null
            main {
                fixture.reader.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE))
                fixture.reader.requestVisiblePages(0..2);fixture.reader.setRenderWidth(720)
                probe = fixture.reader.beginPageBaseObservation(2)
                assertEquals("Attachment obeys the actual build variant", enabled, probe != null)
            }
            fixture.await { it.pageImages.keys.containsAll(listOf(0, 1, 2)) }
            main {
                assertTrue(fixture.reader.pageImages.getValue(2).missingThemeContext)
                probe?.let { recorder -> assertTrue(recorder.snapshot().events.any {
                    it.reason == app.smallthingz.alldoc.engine.PageBaseObservation.Reason.CONTEXT_NOT_PRIORITIZED }) }
                val region = PageRegion(.1f, .1f, .6f, .6f, 128, 128)
                fixture.reader.requestVisibleRegions(mapOf(2 to region))
            }
            fixture.await { it.pageDetails.containsKey(2) && detailJob(it)?.isActive != true }
            main {
                assertFalse(fixture.reader.pageImages.getValue(2).missingThemeContext)
                assertEquals(listOf(0, 1, 2, 2), fixture.session.pages.toList())
                probe?.let { recorder ->
                    val snapshot = recorder.snapshot();assertTrue(snapshot.complete)
                    val missing = snapshot.events.first { it.reason == app.smallthingz.alldoc.engine.PageBaseObservation.Reason.MISSING_CONTEXT }
                    val request = snapshot.events.first { it.kind == app.smallthingz.alldoc.engine.PageBaseObservation.Kind.REQUEST && it.sequence > missing.sequence }
                    assertEquals(app.smallthingz.alldoc.engine.PageBaseObservation.Reason.ADMITTED_RETAINED, request.reason)
                    assertNotNull(request.before)
                    recorder.close()
                }
            }
        }
    }


    @Test fun cancelledLoadingInvalidatesBaseObservationWithoutAnotherLookup() {
        val enabled = app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING
        for (transition in listOf("cancel", "width")) {
            Fixture(AtomicInteger()).use { fixture ->
                main {
                    val reader = fixture.reader
                    reader.openPreparedDocument(null) { _, _ -> kotlinx.coroutines.awaitCancellation() }
                    assertTrue(reader.loading)
                    val epoch = reader.documentId
                    val probe = reader.beginPageBaseObservation(0)
                    assertEquals(enabled, probe != null)
                    val before = probe?.snapshot()
                    before?.let { assertTrue(it.complete); assertTrue(it.events.isEmpty()) }
                    reader.cancelLoading(epoch - 1)
                    assertTrue(reader.loading); assertEquals(epoch, reader.documentId)
                    probe?.let { assertTrue(it.snapshot().complete) }
                    // Same main-thread turn, before posted work; snapshot itself never calls matching().
                    if (transition == "cancel") {
                        reader.cancelLoading(epoch)
                        assertEquals(epoch + 1, reader.documentId)
                        assertFalse(reader.loading)
                    } else {
                        reader.setRenderWidth(720)
                        assertEquals(epoch, reader.documentId)
                        assertTrue(reader.loading)
                    }
                    probe?.let { recorder ->
                        val after = recorder.snapshot()
                        assertTrue("The transition itself retires observation scope", after.scopeChanged)
                        assertFalse(after.complete)
                        assertEquals(before!!.events, after.events)
                        assertEquals(before.document, after.document)
                        assertEquals(before.generation, after.generation)
                        recorder.close()
                    }
                    if (reader.loading) reader.cancelLoading(reader.documentId)
                    assertFalse(reader.loading)
                }
            }
        }
    }

}
