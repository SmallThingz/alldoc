package app.smallthingz.alldoc.ui

import android.app.Application
import android.graphics.Bitmap
import android.os.Handler
import android.view.PixelCopy
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.launch
import kotlin.math.ceil
import kotlin.math.floor
import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.database.Cursor
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.test.core.app.ActivityScenario
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.DocumentTextSearchResult
import app.smallthingz.alldoc.sources.DocumentSources
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.DocumentStore
import java.io.Closeable
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Model integration against actual immutable source sessions and real reliable-pipe backpressure. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class ReaderWholeTextExportTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private fun main(action: () -> Unit) = instrumentation.runOnMainSync(action)

    @Test fun blockedExportHeaderLeavesFirstSourceGlyphsReachableAtTheRealStart() = Fixture().use { fixture ->
        val source = writeSource(File(fixture.root, "export-header-source.txt"))
        val originalHash = digest(source)
        main { fixture.reader.setAppearance(ThemeSettings(ReadingMode.ORIGINAL)) }
        fixture.open(source)
        val firstPage = runBlocking {
            withTimeout(15_000) { withContext(Dispatchers.Main) { fixture.reader.readPageSearchText(0) } }
        }
        val pageText = requireNotNull(firstPage)
        val firstWord = pageText.boxes.first { pageText.text.substring(it.start, it.end) == "Source" }
        launchReaderTestActivity().use { scenario ->
            lateinit var route: NativeReaderDocumentRoute
            var collector: Job? = null
            fun descendants(view: android.view.View): List<android.view.View> = buildList {
                add(view)
                if (view is android.view.ViewGroup) for (i in 0 until view.childCount) addAll(descendants(view.getChildAt(i)))
            }
            fun bounds(view: android.view.View): android.graphics.RectF {
                val location = IntArray(2)
                view.getLocationInWindow(location)
                return android.graphics.RectF(location[0].toFloat(), location[1].toFloat(),
                    (location[0] + view.width).toFloat(), (location[1] + view.height).toFloat())
            }
            fun waitFor(message: String, predicate: () -> Boolean) {
                val deadline = SystemClock.uptimeMillis() + 15000
                while (true) {
                    var satisfied = false
                    scenario.onActivity { satisfied = predicate() }
                    if (satisfied) return
                    assertTrue(message, SystemClock.uptimeMillis() < deadline)
                    SystemClock.sleep(20)
                }
            }
            try {
                scenario.onActivity { activity ->
                    route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                    val frame = android.widget.FrameLayout(activity)
                    val density = activity.resources.displayMetrics.density
                    frame.addView(route.view, android.widget.FrameLayout.LayoutParams((320 * density).toInt(), (500 * density).toInt()))
                    activity.setContentView(frame)
                    collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                    route.bind(true)
                }
                fun pages() = descendants(route.view).filterIsInstance<NativeReaderPages>().firstOrNull()
                fun firstPageView() = pages()?.findViewHolderForAdapterPosition(0)?.itemView
                fun cancelView() = descendants(route.view).filterIsInstance<android.widget.Button>()
                    .firstOrNull { it.isShown && it.text.toString() == "Cancel" }
                waitFor("The real first page did not attach") {
                    firstPageView()?.let { it.isShown && androidx.core.view.ViewCompat.getStateDescription(it) == "Ready" } == true
                }
                val sink = BlockedDestination().also { fixture.destinations.add(it) }
                val destination = fixture.installDestination("header", sink)
                main {
                    assertFalse(fixture.reader.textMode)
                    assertFalse(fixture.reader.horizontalPages)
                    assertEquals(0, fixture.reader.viewport.rotation)
                    assertEquals(1f, fixture.reader.viewport.zoom, 0f)
                    assertNotNull(fixture.reader.prepareExport(ReaderModel.ExportKind.TEXT))
                    fixture.reader.export(destination)
                }
                sink.awaitBackpressure()
                var previous: android.graphics.RectF? = null
                var stable = 0
                waitFor("The complete export Cancel row did not settle") {
                    val current = cancelView()?.let(::bounds)
                    val minimum = 48f * route.view.resources.displayMetrics.density
                    stable = if (current != null && current.height() >= minimum && current == previous) stable + 1 else 0
                    previous = current
                    descendants(route.view).filterIsInstance<android.widget.TextView>().any {
                        it.isShown && it.text.toString() == "Exporting…"
                    } && stable >= 3
                }
                scenario.onActivity { requireNotNull(pages()).apply { stopScroll(); scrollToPosition(0) } }
                waitFor("The page list did not settle at its true start") { pages()?.canScrollVertically(-1) == false }
                scenario.onActivity {
                    val list = requireNotNull(pages())
                    list.scrollBy(0, -100000)
                    assertFalse("An additional backward scroll must consume zero at the true start", list.canScrollVertically(-1))
                }
                val frameReady = CountDownLatch(1)
                scenario.onActivity { it.window.decorView.postOnAnimation { it.window.decorView.postOnAnimation { frameReady.countDown() } } }
                assertTrue("The owned native window did not draw", frameReady.await(3, TimeUnit.SECONDS))
                lateinit var glyph: android.graphics.RectF
                lateinit var viewport: android.graphics.RectF
                lateinit var cancel: android.graphics.RectF
                scenario.onActivity {
                    val list = requireNotNull(pages())
                    val page = requireNotNull(firstPageView())
                    val pageBounds = bounds(page)
                    viewport = bounds(list)
                    assertEquals((320 * route.view.resources.displayMetrics.density).toInt().toFloat(), viewport.width(), 0f)
                    cancel = bounds(requireNotNull(cancelView()))
                    assertTrue("Cancel must retain its full interactive height: $cancel", cancel.height() >= 48f * route.view.resources.displayMetrics.density)
                    val image = requireNotNull(fixture.reader.pageImages[0])
                    val crop = image.crop ?: android.graphics.RectF(0f, 0f, 1f, 1f)
                    val geometry = requireNotNull(nativeCanonicalPageGeometry(crop,
                        fixture.reader.pageAspects[0] ?: 1.4142135f, page.width.toFloat(), page.height.toFloat(),
                        fixture.reader.viewport, false, 0f))
                    val upper = geometry.itemAt(firstWord.left, firstWord.top * geometry.fullHeight)
                    val lower = geometry.itemAt(firstWord.right, firstWord.bottom * geometry.fullHeight)
                    glyph = android.graphics.RectF(pageBounds.left + upper.x, pageBounds.top + upper.y,
                        pageBounds.left + lower.x, pageBounds.top + lower.y)
                    assertFalse(list.canScrollVertically(-1))
                    assertTrue(fixture.reader.exporting)
                }
                assertTrue("First source word must not overlap the export Cancel target: glyph=$glyph cancel=$cancel",
                    !android.graphics.RectF.intersects(glyph, cancel))
                assertTrue("Export controls remain in the bottom dock", cancel.top >= glyph.bottom)
                assertTrue(glyph.top >= viewport.top && glyph.bottom <= viewport.bottom &&
                    glyph.left >= viewport.left && glyph.right <= viewport.right)
                val painted = captureExportWindow(scenario)
                try {
                    var ink = 0
                    var paper = 0
                    for (y in floor(glyph.top).toInt() until ceil(glyph.bottom).toInt())
                        for (x in floor(glyph.left).toInt() until ceil(glyph.right).toInt()) {
                            val pixel = painted.getPixel(x, y)
                            if (android.graphics.Color.red(pixel) < 100 && android.graphics.Color.green(pixel) < 100 &&
                                android.graphics.Color.blue(pixel) < 100) ink++
                            if (android.graphics.Color.red(pixel) > 220 && android.graphics.Color.green(pixel) > 220 &&
                                android.graphics.Color.blue(pixel) > 220) paper++
                        }
                    assertTrue("PixelCopy must see actual first-word ink, not just geometry", ink > 5)
                    assertTrue("The word must remain on its original white page", paper > 5)
                } finally { painted.recycle() }
                assertTrue("Geometry inspection must not finish or cancel the held export", sink.isBackpressured())
                val output = File(fixture.root, "header-output.txt")
                val drain = sink.drainTo(output)
                fixture.await { !it.exporting }
                drain.get(15, TimeUnit.SECONDS)
                assertEquals(originalHash, digest(output))
                assertEquals(originalHash, digest(source))
            } finally {
                scenario.onActivity { collector?.cancel(); route.dispose() }
            }
        }
    }

    private fun captureExportWindow(scenario: ActivityScenario<ReaderTestActivity>): Bitmap {
        val image = AtomicReference<Bitmap>()
        val done = CountDownLatch(1)
        val status = AtomicInteger(PixelCopy.ERROR_UNKNOWN)
        scenario.onActivity { activity ->
            activity.verifyTestDisplay()
            val view = activity.window.decorView
            assertTrue("Capture only the focused owned window", view.isAttachedToWindow && view.hasWindowFocus())
            image.set(Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888))
            PixelCopy.request(activity.window, image.get(), { status.set(it); done.countDown() }, Handler(Looper.getMainLooper()))
        }
        val result = image.get()
        try {
            assertTrue("Owned-window PixelCopy timed out", done.await(2, TimeUnit.SECONDS))
            assertEquals(PixelCopy.SUCCESS, status.get())
            return result
        } catch (failure: Throwable) { result.recycle(); throw failure }
    }

    @Test fun blockedTextAndJsonExportsKeepFindGeometryAndUncachedPageRenderingUsable() {
        for (kind in listOf(ReaderModel.ExportKind.TEXT, ReaderModel.ExportKind.JSON)) {
            Fixture().use { fixture ->
                val source = writeSource(File(fixture.root, "complete-source.txt"))
                val originalHash = digest(source)
                fixture.open(source)
                val sink = BlockedDestination().also { fixture.destinations.add(it) }
                val destination = fixture.installDestination("current", sink)
                main {
                    assertNotNull(fixture.reader.prepareExport(kind))
                    fixture.reader.export(destination)
                }
                sink.awaitBackpressure()
                assertReadableWhileBlocked(fixture, sink)
                val output = File(fixture.root, "export.${kind.extension}")
                val drain = sink.drainTo(output)
                fixture.await { !it.exporting }
                drain.get(15, TimeUnit.SECONDS)
                main {
                    assertNull(fixture.reader.error)
                    assertEquals("Export saved.", fixture.reader.notice)
                    val receipt = requireNotNull(fixture.reader.exportResult)
                    assertEquals(destination, receipt.destination)
                    assertEquals(kind.mime, receipt.mime)
                    assertEquals(fixture.reader.documentId, receipt.documentId)
                    var launches = 0
                    val open: (Uri, String) -> Unit = { uri, mime ->
                        assertEquals(destination, uri)
                        assertEquals(kind.mime, mime)
                        launches++
                        if (kind == ReaderModel.ExportKind.JSON) throw android.content.ActivityNotFoundException()
                    }
                    fixture.reader.setAppVisible(false)
                    assertFalse(fixture.reader.openExportResult(receipt, open))
                    assertSame(receipt, fixture.reader.exportResult)
                    fixture.reader.setAppVisible(true)
                    // Returning Home does not make a still-visible saved-file action inert.
                    fixture.reader.showReader(false)
                    assertTrue(fixture.reader.openExportResult(receipt, open))
                    assertEquals(1, launches)
                    val expectedNotice = if (kind == ReaderModel.ExportKind.JSON)
                        "Export saved. No app can open this file." else null
                    assertEquals(expectedNotice, fixture.reader.notice)
                    assertNull(fixture.reader.exportResult)
                    assertFalse(fixture.reader.openExportResult(receipt, open))
                    fixture.reader.dismissExportResult(receipt)
                    assertEquals("A retired completion must not dismiss a later failure notice", expectedNotice, fixture.reader.notice)
                    assertEquals(1, launches)
                }
                when (kind) {
                    ReaderModel.ExportKind.TEXT -> assertEquals(originalHash, digest(output))
                    ReaderModel.ExportKind.JSON -> {
                        // Parse only in this instrumentation fixture, never in production UI/model.
                        val document = JSONObject(output.readText())
                        assertFalse(document.getBoolean("truncated"))
                        assertEquals("COMPLETE_TEXT", document.getString("fidelity"))
                        val exported = document.getJSONArray("sections").getJSONObject(0)
                            .getJSONArray("blocks").getJSONObject(0).getString("text")
                        assertEquals(originalHash, digest(exported.toByteArray(Charsets.UTF_8)))
                    }
                    else -> error("Unexpected fixture export")
                }
                assertEquals("Export must preserve original bytes", originalHash, digest(source))
            }
        }
    }

    @Test fun cancelledWriterCannotClearNewExportAndRetiredSessionFinishesWithoutChangingNewDocument() =
        Fixture().use { fixture ->
            val source = writeSource(File(fixture.root, "leased-source.txt"))
            val sourceHash = digest(source)
            fixture.open(source)
            val oldSink = BlockedDestination(holdClose = true).also { fixture.destinations.add(it) }
            val nextSink = BlockedDestination().also { fixture.destinations.add(it) }
            val oldUri = fixture.installDestinations(mapOf("old" to oldSink, "next" to nextSink))
            var oldJob: Job? = null
            var oldCancel: (() -> Unit)? = null
            main {
                assertNotNull(fixture.reader.prepareExport(ReaderModel.ExportKind.JSON))
                fixture.reader.export(oldUri.getValue("old"))
                oldJob = activeExportJob(fixture.reader)
                oldCancel = fixture.reader.cancelExportAction()
            }
            oldSink.awaitBackpressure()
            main {
                requireNotNull(oldCancel)()
                assertFalse("Cancelling immutable output must relinquish its UI slot immediately", fixture.reader.exporting)
                assertEquals("Export cancelled; the destination may be incomplete.", fixture.reader.notice)
                assertNull("Cancellation cannot offer an incomplete file as a saved result", fixture.reader.exportResult)
            }
            assertTrue("Cancelled writer never entered owned descriptor cleanup", oldSink.closeEntered.await(15, TimeUnit.SECONDS))
            var nextJob: Job? = null
            main {
                assertNotNull("New export must be available before old provider close returns",
                    fixture.reader.prepareExport(ReaderModel.ExportKind.JSON))
                fixture.reader.export(oldUri.getValue("next"))
                nextJob = activeExportJob(fixture.reader)
                assertNotSame(oldJob, nextJob)
                fixture.reader.showError("Current owner diagnostic")
            }
            nextSink.awaitBackpressure()
            main {
                requireNotNull(oldCancel)()
                assertTrue("A retained old Cancel action must not cancel the new export", fixture.reader.exporting)
                assertNull(fixture.reader.notice)
                assertEquals("Current owner diagnostic", fixture.reader.error)
            }
            assertTrue("A stale Cancel callback must leave the current writer backpressured", nextSink.isBackpressured())
            oldSink.releaseClose.countDown()
            runBlocking { withTimeout(15_000) { requireNotNull(oldJob).join() } }
            main {
                assertTrue("Old finally must not clear the current export's progress", fixture.reader.exporting)
                assertNull("Old cancellation must not replace the new export's cleared notice", fixture.reader.notice)
                assertEquals("Current owner diagnostic", fixture.reader.error)
                fixture.reader.dismissError()
            }
            assertReadableWhileBlocked(fixture, nextSink)
            val leasedTextFiles = fixture.scoped.cacheDir.walkTopDown().filter {
                it.isFile && (it.name.startsWith("alldoc-text-") || it.name.startsWith("alldoc-full-text-"))
            }.toList()
            assertTrue("Actual leased UTF-16 spool must exist", leasedTextFiles.any {
                it.name.startsWith("alldoc-full-text-") && it.extension == "utf16"
            })
            assertTrue("Actual leased page index must exist", leasedTextFiles.any { it.name.startsWith("alldoc-text-pages-") })
            val replacement = File(fixture.root, "new-reader.txt").apply {
                writeText("Independent current document\nNewReaderNeedle\n")
            }
            val replacementHash = digest(replacement)
            // The existing writer already owns its descriptor. Restore ordinary source admission
            // before opening another URI; the test provider is not a replacement source resolver.
            fixture.resolver = null
            fixture.open(replacement)
            var replacementIdentity = -1L
            main {
                replacementIdentity = fixture.reader.documentId
                assertTrue("Original immutable export continues on its leased source", fixture.reader.exporting)
                fixture.reader.showError("Keep current document error")
            }
            assertTrue("Retiring the current document cannot delete its active export spool", leasedTextFiles.all(File::exists))
            val newFind = runBlocking {
                withTimeout(15_000) {
                    withContext(Dispatchers.Main) { fixture.reader.findWholeText("NewReaderNeedle", 0) }
                }
            }
            assertEquals(1L, requireNotNull(newFind).totalCount)
            val output = File(fixture.root, "leased-output.json")
            val drain = nextSink.drainTo(output)
            runBlocking { withTimeout(15_000) { requireNotNull(nextJob).join() } }
            drain.get(15, TimeUnit.SECONDS)
            main {
                assertFalse(fixture.reader.exporting)
                assertEquals(replacementIdentity, fixture.reader.documentId)
                assertEquals(replacement.name, fixture.reader.currentTitle)
                assertEquals("Keep current document error", fixture.reader.error)
                assertNull("An old source's completed export may not post a notice on the new reader", fixture.reader.notice)
            }
            val exported = JSONObject(output.readText()).getJSONArray("sections").getJSONObject(0)
                .getJSONArray("blocks").getJSONObject(0).getString("text")
            assertEquals("Export must finish using the original leased source", sourceHash,
                digest(exported.toByteArray(Charsets.UTF_8)))
            fixture.closeWorkerBarrier()
            assertTrue("Retired spool/index must close after the last export lease releases", leasedTextFiles.none(File::exists))
            assertEquals(sourceHash, digest(source))
            assertEquals(replacementHash, digest(replacement))
        }

    @Test fun failedExportAfterDocumentReplacementRetainsItsOwnResultUntilExactAcknowledgement() =
        Fixture().use { fixture ->
            val source = writeSource(File(fixture.root, "failed-original.txt"))
            fixture.open(source)
            val failedSink = BlockedDestination().also { fixture.destinations.add(it) }
            val failedUri = fixture.installDestination("failed-original", failedSink)
            var failedJob: Job? = null
            var oldCancel: (() -> Unit)? = null
            main {
                assertNotNull(fixture.reader.prepareExport(ReaderModel.ExportKind.TEXT))
                fixture.reader.export(failedUri)
                failedJob = activeExportJob(fixture.reader)
                oldCancel = fixture.reader.cancelExportAction()
            }
            failedSink.awaitBackpressure()
            fixture.resolver = null
            val replacement = File(fixture.root, "current-reader.txt").apply {
                writeText("Current document remains readable\nReplacementFailureNeedle\n")
            }
            fixture.open(replacement)
            var replacementIdentity = -1L
            main {
                replacementIdentity = fixture.reader.documentId
                fixture.reader.showError("Keep current document diagnostic")
                fixture.reader.setAppVisible(false)
            }
            // Real pipe failure after the accepted export has outlived its original reader.
            failedSink.closeReadEnd()
            runBlocking { withTimeout(15_000) { requireNotNull(failedJob).join() } }
            var firstFailure: ReaderModel.ExportFailure? = null
            main {
                firstFailure = requireNotNull(fixture.reader.exportFailure)
                assertEquals(source.nameWithoutExtension, firstFailure!!.sourceName)
                assertEquals("Could not write document output", firstFailure!!.message)
                assertFalse(fixture.reader.exporting)
                assertEquals(replacementIdentity, fixture.reader.documentId)
                assertEquals(replacement.name, fixture.reader.currentTitle)
                assertEquals("Keep current document diagnostic", fixture.reader.error)
                assertNull(fixture.reader.notice)
                assertNull("Failed output must not offer a successful saved-file action", fixture.reader.exportResult)
                assertFalse("Unacknowledged failure must retain its delivery slot", fixture.reader.canExport)
                assertNull(fixture.reader.prepareExport(ReaderModel.ExportKind.JSON))
                requireNotNull(oldCancel)()
                assertSame(firstFailure, fixture.reader.exportFailure)
                fixture.reader.setAppVisible(true)
                fixture.reader.dismissError()
                assertSame("Resuming or dismissing B's error must not acknowledge A's failure",
                    firstFailure, fixture.reader.exportFailure)
            }
            val search = runBlocking {
                withTimeout(15_000) {
                    withContext(Dispatchers.Main) { fixture.reader.findWholeText("ReplacementFailureNeedle", 0) }
                }
            }
            assertEquals(1L, requireNotNull(search).totalCount)
            main {
                fixture.reader.dismissExportFailure(requireNotNull(firstFailure))
                assertNull(fixture.reader.exportFailure)
                assertTrue(fixture.reader.canExport)
            }

            // A late acknowledgement from the first dialog cannot clear a later failure.
            val secondSink = BlockedDestination().also { fixture.destinations.add(it) }
            secondSink.closeReadEnd()
            val secondUri = fixture.installDestination("failed-current", secondSink)
            main {
                assertNotNull(fixture.reader.prepareExport(ReaderModel.ExportKind.JSON))
                fixture.reader.export(secondUri)
            }
            fixture.await { !it.exporting && it.exportFailure != null }
            main {
                val secondFailure = requireNotNull(fixture.reader.exportFailure)
                assertNotSame(firstFailure, secondFailure)
                assertEquals(replacement.nameWithoutExtension, secondFailure.sourceName)
                assertEquals("Could not write document output", secondFailure.message)
                fixture.reader.dismissExportFailure(requireNotNull(firstFailure))
                assertSame(secondFailure, fixture.reader.exportFailure)
                assertNull("Export failure is separate from the current document error", fixture.reader.error)
                assertNull(fixture.reader.notice)
                fixture.reader.dismissExportFailure(secondFailure)
                assertTrue(fixture.reader.canExport)
            }

            // Exact positive recovery: the current document exports successfully after acknowledgement.
            val successSink = BlockedDestination().also { fixture.destinations.add(it) }
            val successUri = fixture.installDestination("successful-current", successSink)
            val output = File(fixture.root, "current-export.txt")
            val drain = successSink.drainTo(output)
            main {
                assertNotNull(fixture.reader.prepareExport(ReaderModel.ExportKind.TEXT))
                fixture.reader.export(successUri)
            }
            fixture.await { !it.exporting }
            drain.get(15, TimeUnit.SECONDS)
            main {
                assertNull(fixture.reader.exportFailure)
                assertNull(fixture.reader.error)
                assertEquals("Export saved.", fixture.reader.notice)
            }
            assertEquals(digest(replacement), digest(output))
        }

    @Test fun pendingExportFailureWaitsForDocumentErrorAndCloseRestoresFind() =
        exportFailureDialogDefersToPriorOwner(documentError = true)

    @Test fun pendingExportFailureWaitsForFileInfoAndCloseRestoresFind() =
        exportFailureDialogDefersToPriorOwner(documentError = false)

    private fun exportFailureDialogDefersToPriorOwner(documentError: Boolean): Unit = Fixture().use { fixture ->
        val source = writeSource(File(fixture.root, "original-export-source.txt"))
        fixture.open(source)
        launchReaderTestActivity().use { scenario ->
            val ui = ExportScreen(scenario)
            lateinit var app: NativeReaderApp
            scenario.onActivity { activity ->
                app = NativeReaderApp(activity, fixture.reader, null, onOpen = {}, onExport = { _, _ -> },
                    onShare = {}, onChooseStorage = {}, onPrint = {}, onLibraryAccess = {},
                    onInternalOpen = {}, onFullscreen = {}, externalDocument = { false }, savedState = null)
                activity.setContentView(app.view)
                app.start()
            }
            ui.await("The actual reader controls did not attach") { ui.hasAction("Find in document") }
            val sink = BlockedDestination().also { fixture.destinations.add(it) }
            val destination = fixture.installDestination("ui-original", sink)
            var exportJob: Job? = null
            main {
                assertNotNull(fixture.reader.prepareExport(ReaderModel.ExportKind.TEXT))
                fixture.reader.export(destination)
                exportJob = activeExportJob(fixture.reader)
            }
            sink.awaitBackpressure()
            fixture.resolver = null
            val replacement = File(fixture.root, "current-ui-reader.txt").apply {
                writeText("Current reader stays available\nReplacementFailureNeedle\n")
            }
            fixture.open(replacement)
            ui.await("The replacement reader did not take over") {
                ui.hasLabel(replacement.name) && ui.hasAction("Find in document")
            }
            val diagnostic = "Keep current document diagnostic"
            if (documentError) main { fixture.reader.showError(diagnostic) }
            else ui.click("File info")
            ui.await("The prior modal did not attach") {
                if (documentError) ui.hasPane("Error") && ui.hasLabel(diagnostic) else ui.hasPane("File info")
            }
            ui.assertReaderInputHidden()
            sink.closeReadEnd()
            runBlocking { withTimeout(15_000) { requireNotNull(exportJob).join() } }
            var firstFailure: ReaderModel.ExportFailure? = null
            main {
                firstFailure = requireNotNull(fixture.reader.exportFailure)
                assertEquals(source.nameWithoutExtension, firstFailure!!.sourceName)
                assertEquals("Could not write document output", firstFailure!!.message)
                assertEquals(if (documentError) diagnostic else null, fixture.reader.error)
                assertEquals(replacement.name, fixture.reader.currentTitle)
                assertNull(fixture.reader.notice)
            }
            ui.frames()
            assertFalse("A pending export failure must not replace the existing modal",
                ui.hasPane("Couldn’t export document"))
            assertTrue(if (documentError) ui.hasPane("Error") && ui.hasLabel(diagnostic) else ui.hasPane("File info"))
            ui.assertReaderInputHidden()
            if (documentError) ui.click("Close") else ui.dismissPane("File info")
            ui.await("Export failure did not become visible after the prior owner dismissed") {
                ui.hasPane("Couldn’t export document") && ui.hasLabel(source.nameWithoutExtension) &&
                    ui.hasLabel("Could not write document output") && ui.hasAction("Close")
            }
            assertFalse(ui.hasPane(if (documentError) "Error" else "File info"))
            ui.assertReaderInputHidden()
            main {
                assertSame("Dismissing the previous modal must not acknowledge export delivery",
                    firstFailure, fixture.reader.exportFailure)
                assertNull(fixture.reader.error)
            }
            val firstClose = ui.action("Close")
            ui.invoke(firstClose)
            fixture.await { it.exportFailure == null }
            ui.await("Closing the export failure did not restore reader input") {
                !ui.hasPane("Couldn’t export document") && ui.hasAction("Find in document")
            }
            ui.assertReplacementFind()

            // The retained first dialog callback must not dismiss a new failure's visible owner.
            val secondSink = BlockedDestination().also { fixture.destinations.add(it) }
            secondSink.closeReadEnd()
            val secondUri = fixture.installDestination("ui-current", secondSink)
            main {
                assertNotNull(fixture.reader.prepareExport(ReaderModel.ExportKind.JSON))
                fixture.reader.export(secondUri)
            }
            fixture.await { !it.exporting && it.exportFailure != null }
            ui.await("The second export failure did not attach") {
                ui.hasPane("Couldn’t export document") && ui.hasLabel(replacement.nameWithoutExtension) &&
                    ui.hasLabel("Could not write document output") && ui.hasAction("Close")
            }
            var secondFailure: ReaderModel.ExportFailure? = null
            main { secondFailure = requireNotNull(fixture.reader.exportFailure); assertNotSame(firstFailure, secondFailure) }
            ui.invoke(firstClose)
            ui.frames()
            main { assertSame("A retained Close action must not acknowledge a later failure", secondFailure, fixture.reader.exportFailure) }
            assertTrue(ui.hasPane("Couldn’t export document"))
            ui.assertReaderInputHidden()
            ui.click("Close")
            fixture.await { it.exportFailure == null }
            ui.await("The current Close did not restore B's reader") {
                !ui.hasPane("Couldn’t export document") && ui.hasAction("Find in document")
            }
            ui.assertReplacementFind()
            main {
                assertEquals(replacement.name, fixture.reader.currentTitle)
                assertNull(fixture.reader.error)
                assertNull(fixture.reader.notice)
                assertTrue(fixture.reader.readerVisible)
                assertFalse(fixture.reader.textMode)
            }
            scenario.onActivity { app.dispose() }
        }
        Unit
    }

    /** Inspect only windows owned by the test activity, including its native dialogs. */
    private class ExportScreen(private val scenario: ActivityScenario<ReaderTestActivity>) {
        private fun visible(view: android.view.View): Boolean {
            if (nativeTestBounds(view) == null) return false
            var parent: android.view.View? = view
            while (parent != null) {
                if (parent.importantForAccessibility == android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) return false
                parent = parent.parent as? android.view.View
            }
            return true
        }
        private fun label(view: android.view.View): String =
            (view as? android.widget.TextView)?.text?.toString().orEmpty()
        private fun matches(view: android.view.View, text: String): Boolean =
            label(view).lineSequence().any { it == text } || view.contentDescription?.toString() == text ||
                (text == "File info" && view is android.widget.TextView &&
                    view.contentDescription?.toString() == "${view.text}, File info")
        private fun nodes(activity: ReaderTestActivity, dialogs: Boolean = true): List<android.view.View> =
            activity.testViewWindows(dialogs).flatMap { nativeTestViews(it).filter(::visible).toList() }
        private fun query(label: String, includeDialogs: Boolean = true, action: Boolean = false): android.view.View? {
            var result: android.view.View? = null
            scenario.onActivity { activity ->
                val actual = if (label == "Find in document" && action) "Find" else label
                result = nodes(activity, includeDialogs).firstOrNull {
                    matches(it, actual) && (!action || (it.isEnabled && it.isClickable))
                }
            }
            return result
        }
        fun hasPane(title: String) = hasLabel(title)
        fun hasLabel(label: String) = query(label) != null
        fun hasAction(label: String, includeDialogs: Boolean = true) = query(label, includeDialogs, action = true) != null
        fun action(label: String): () -> Boolean {
            val target = requireNotNull(query(label, action = true)) { "Missing owned $label action" }
            return { target.performClick() }
        }
        fun invoke(action: () -> Boolean) = scenario.onActivity { assertTrue(action()) }
        fun click(label: String) = invoke(action(label))
        fun dismissPane(title: String) = scenario.onActivity { activity ->
            assertTrue(nodes(activity).any { matches(it, title) })
            val window = activity.testViewWindows(includeDialogs = true).last()
            window.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_BACK))
            window.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_BACK))
        }
        fun assertReaderInputHidden() {
            assertFalse("A modal must exclude background Find from input semantics", hasAction("Find in document", includeDialogs = false))
            assertFalse("A modal must exclude background Home from input semantics", hasAction("Home", includeDialogs = false))
        }
        fun assertReplacementFind() {
            click("Find in document")
            await("Find field did not attach after Close") { queryField() != null }
            scenario.onActivity {
                (requireNotNull(queryFieldOnActivity(it)) as android.widget.EditText).setText("ReplacementFailureNeedle")
            }
            await("Restored B Find did not resolve its real text") { hasLabel("1 / 1") }
            click("Close search")
            await("Find did not close back to B's pages") { queryField() == null && hasAction("Find in document") }
        }
        private fun queryFieldOnActivity(activity: ReaderTestActivity): android.view.View? = nodes(activity).firstOrNull {
            it is android.widget.EditText && it.contentDescription?.toString() == "Find in document"
        }
        private fun queryField(): android.view.View? {
            var field: android.view.View? = null
            scenario.onActivity { field = queryFieldOnActivity(it) }
            return field
        }
        fun frames() {
            val ready = CountDownLatch(1)
            scenario.onActivity { activity ->
                activity.window.decorView.postOnAnimation { activity.window.decorView.postOnAnimation { ready.countDown() } }
            }
            assertTrue("The owned native window did not draw", ready.await(3, TimeUnit.SECONDS))
        }
        fun await(message: String, condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 10_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (condition()) return
                SystemClock.sleep(20)
            }
            error(message)
        }
    }

    private fun assertReadableWhileBlocked(fixture: Fixture, sink: BlockedDestination) {
        var lastPage = -1
        main {
            assertTrue(fixture.reader.exporting)
            lastPage = requireNotNull(fixture.reader.info).pageCount - 1
            assertTrue(lastPage > 1)
            assertFalse("Fixture must request a page absent from the existing raster cache",
                lastPage in fixture.reader.pageImages)
        }
        val search: DocumentTextSearchResult? = runBlocking {
            withTimeout(15_000) {
                withContext(Dispatchers.Main) { fixture.reader.findWholeText("TailExportNeedle", 0) }
            }
        }
        val result = requireNotNull(search)
        val selected = requireNotNull(result.selected)
        assertEquals(1L, result.totalCount)
        val geometry = runBlocking {
            withTimeout(15_000) {
                withContext(Dispatchers.Main) { fixture.reader.readPageSearchText(selected.page) }
            }
        }
        assertTrue(requireNotNull(geometry).complete)
        assertTrue(geometry.text.contains("TailExportNeedle"))
        assertTrue("Selection geometry must remain available during output backpressure",
            (geometry.glyphs + geometry.boxes).any { it.start < selected.end && it.end > selected.start })
        main { fixture.reader.goToPage(lastPage) }
        fixture.await { it.page == lastPage && lastPage in it.pageImages && it.bitmap != null && !it.pageLoading }
        main {
            assertTrue("Unblocked reading must not silently cancel the export", fixture.reader.exporting)
            assertNull("Complete source remains a paginated route", fixture.reader.text)
        }
        assertTrue("Destination should still be backpressured until explicitly drained", sink.isBackpressured())
    }

    private fun writeSource(file: File): File = file.apply {
        bufferedWriter().use { output ->
            repeat(10_000) { line ->
                output.append("Source ").append(line.toString()).append(" abcdefghijklmnopqrstuvwxyz0123456789 \\\" quoted\n")
            }
            output.append("TailExportNeedle final authored source line\n")
        }
        assertTrue(length() > 512 * 1024)
    }

    private fun digest(file: File): String = MessageDigest.getInstance("SHA-256").let { digest ->
        file.inputStream().use { input ->
            val bytes = ByteArray(16 * 1024)
            while (true) {
                val count = input.read(bytes)
                if (count < 0) break
                digest.update(bytes, 0, count)
            }
        }
        digest.digest().toHexString()
    }
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

    /** Retain the actual coroutine so the stale-finally assertion runs after that finally executes. */
    private fun activeExportJob(reader: ReaderModel): Job {
        val task = ReaderModel::class.java.getDeclaredField("saving").apply { isAccessible = true }.get(reader)
        return task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as Job
    }

    private inner class Fixture : Closeable {
        val scoped = ReaderPersistenceTest.ScopedContext(instrumentation.targetContext)
        val root get() = scoped.root
        @Volatile var resolver: ContentResolver? = null
        private val context = object : ContextWrapper(scoped) {
            override fun getApplicationContext(): Context = this
            override fun getContentResolver() = resolver ?: super.getContentResolver()
        }
        private val store = DocumentStore(context)
        private val sources = DocumentSources(context)
        private val application = object : Application() { init { attachBaseContext(context) } }
        private val owner = ViewModelStore()
        lateinit var reader: ReaderModel
        val destinations = ArrayList<BlockedDestination>()
        init {
            store.saveCopySettings(CopySettings(enabled = false))
            main {
                reader = ReaderModel(application, store, sources)
                owner.put("reader", reader)
                reader.setRenderWidth(640)
            }
        }
        fun open(file: File) {
            main { reader.open(Uri.fromFile(file)) }
            await { !it.loading && !it.storageBusy && it.bitmap != null && it.info?.windowedText == true && it.currentTitle == file.name }
        }
        fun installDestination(name: String, sink: BlockedDestination) = installDestinations(mapOf(name to sink)).getValue(name)
        fun installDestinations(sinks: Map<String, BlockedDestination>): Map<String, Uri> {
            val uris = sinks.keys.associateWith { Uri.parse("content://alldoc.whole.export/$it") }
            resolver = ContentResolver.wrap(object : ContentProvider() {
                override fun onCreate() = true
                override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                    check(Looper.myLooper() != Looper.getMainLooper())
                    check(mode == "wt")
                    val name = uris.entries.single { it.value == uri }.key
                    return sinks.getValue(name).output
                }
                override fun getType(uri: Uri) = "application/octet-stream"
                override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = null
                override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Unexpected insert")
                override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = error("Unexpected update")
                override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("Unexpected delete")
            })
            return uris
        }
        fun await(predicate: (ReaderModel) -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 15_000
            while (SystemClock.uptimeMillis() < deadline) {
                var ready = false
                main { ready = predicate(reader) }
                if (ready) return
                SystemClock.sleep(20)
            }
            var state = ""
            main { state = "title=${reader.currentTitle}, error=${reader.error}, notice=${reader.notice}, exporting=${reader.exporting}, page=${reader.page}" }
            error("Whole-text export fixture did not settle: $state")
        }
        fun closeWorkerBarrier() {
            val worker = ReaderModel::class.java.getDeclaredField("CloseWorker").apply { isAccessible = true }.get(null) as ExecutorService
            worker.submit {}.get(15, TimeUnit.SECONDS)
        }
        override fun close() {
            // A failed assertion must not leave either the deliberate provider-close hold or a
            // pipe reader alive while ViewModel cleanup waits for its IO coroutine.
            destinations.forEach { it.releaseClose.countDown() }
            destinations.forEach { it.closeReadEnd() }
            var job: Job? = null
            main { job = reader.viewModelScope.coroutineContext[Job]; owner.clear() }
            runBlocking { withTimeout(15_000) { job?.join() } }
            destinations.forEach(BlockedDestination::close)
            closeWorkerBarrier()
            val state = ReaderModel::class.java.getDeclaredField("StateWorker").apply { isAccessible = true }.get(null) as ExecutorService
            state.submit {}.get(15, TimeUnit.SECONDS)
            store.close()
            sources.close()
            scoped.clear()
        }
    }

    private class BlockedDestination(private val holdClose: Boolean = false) : Closeable {
        private val pipe = ParcelFileDescriptor.createReliablePipe()
        private val closing = AtomicBoolean(false)
        private val readClosed = AtomicBoolean(false)
        private val drainer = Executors.newSingleThreadExecutor()
        val closeEntered = CountDownLatch(1)
        val releaseClose = CountDownLatch(if (holdClose) 1 else 0)
        val output = object : ParcelFileDescriptor(pipe[1]) {
            override fun close() {
                if (closing.compareAndSet(false, true)) {
                    check(Looper.myLooper() != Looper.getMainLooper())
                    closeEntered.countDown()
                    releaseClose.await()
                }
                super.close()
            }
        }
        fun isBackpressured(): Boolean {
            if (!output.fileDescriptor.valid() || closing.get()) return false
            val poll = StructPollfd().apply { fd = output.fileDescriptor; events = OsConstants.POLLOUT.toShort() }
            return Os.poll(arrayOf(poll), 0) == 0
        }
        fun awaitBackpressure() {
            val deadline = SystemClock.uptimeMillis() + 15_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (isBackpressured()) return
                SystemClock.sleep(10)
            }
            error("Export did not fill its reliable pipe")
        }
        fun drainTo(file: File): Future<*> = drainer.submit {
            ParcelFileDescriptor.AutoCloseInputStream(pipe[0]).use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            readClosed.set(true)
        }
        fun closeReadEnd() { if (readClosed.compareAndSet(false, true)) pipe[0].close() }
        override fun close() {
            releaseClose.countDown()
            try { output.close() } finally {
                closeReadEnd()
                drainer.shutdown()
                check(drainer.awaitTermination(15, TimeUnit.SECONDS)) { "Owned export drainer did not stop" }
            }
        }
    }
}
