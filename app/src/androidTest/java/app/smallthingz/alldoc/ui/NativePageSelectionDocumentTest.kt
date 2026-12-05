package app.smallthingz.alldoc.ui

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Bundle
import android.os.PersistableBundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.InputDevice
import android.view.ViewConfiguration
import android.view.PixelCopy
import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.OwnedReaderActivityInvoker
import androidx.test.internal.platform.ServiceLoaderWrapper
import androidx.test.internal.platform.app.ActivityInvoker
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.core.Block
import app.smallthingz.alldoc.core.Document
import app.smallthingz.alldoc.core.Section
import app.smallthingz.alldoc.engine.DocumentEngine
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextSelection
import app.smallthingz.alldoc.engine.TextBox
import app.smallthingz.alldoc.engine.TextSession
import app.smallthingz.alldoc.pdf.PdfBackend
import app.smallthingz.alldoc.pdf.pdfSelectionPoint
import app.smallthingz.alldoc.sources.ExampleDocument
import app.smallthingz.alldoc.sources.ExampleDocuments
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

class NativePageSelectionDocumentTest {
    private enum class Fixture(val fileName: String, val mime: String, val phrase: String) {
        WORD("sample.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "AllDoc reader"),
        SLIDES("sample.pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation", "AllDoc slides"),
        PDF("selection.pdf", "application/pdf", "AllDoc selection"),
        SEMANTIC("selection.txt", "text/plain", "AllDoc  café"),
    }
    @Test(timeout = 60_000) fun wordNormal(): Unit { check(Fixture.WORD, false) }
    @Test(timeout = 60_000) fun wordPresentation(): Unit { check(Fixture.WORD, true) }
    @Test(timeout = 60_000) fun slidesNormal(): Unit { check(Fixture.SLIDES, false) }
    @Test(timeout = 60_000) fun slidesPresentation(): Unit { check(Fixture.SLIDES, true) }
    @Test(timeout = 60_000) fun pdfNormal(): Unit { check(Fixture.PDF, false) }
    @Test(timeout = 60_000) fun pdfPresentation(): Unit { check(Fixture.PDF, true) }
    @Test(timeout = 60_000) fun semanticNormal(): Unit { check(Fixture.SEMANTIC, false) }
    @Test(timeout = 60_000) fun semanticPresentation(): Unit { check(Fixture.SEMANTIC, true) }

    @Test(timeout = 60_000) fun pdfNormalCopiesAcrossAuthoredLines(): Unit {
        assumeTrue(PdfBackend.current() != PdfBackend.LEGACY)
        crossElementCopy(pdf = true)
    }

    /** Real PDF Type3 mapping -> mounted cross-line selection -> restored Android clipboard. */
    @Test(timeout = 60_000) fun pdfType3UnicodeMappingCopiesAcrossAuthoredLines(): Unit {
        assumeTrue(PdfBackend.current() != PdfBackend.LEGACY)
        crossElementCopy(pdf = true, type3Unicode = true)
    }

    @Test(timeout = 90_000) fun pdfZoomedPannedEndHandleCopiesAcrossAuthoredLines(): Unit {
        assumeTrue(PdfBackend.current() != PdfBackend.LEGACY)
        crossElementCopy(pdf = true, zoomedPdfHandle = true)
    }

    @Test(timeout = 60_000) fun docxNormalCopiesAcrossAuthoredParagraphs(): Unit {
        crossElementCopy(pdf = false)
    }

    @Test(timeout = 60_000) fun pagesSavedPdfNormalMeasuresAcrossAuthoredLines(): Unit {
        savedPdfNormalCopy(SavedPdfFixture.PAGES)
    }

    @Test(timeout = 60_000) fun numbersSavedPdfNormalCopiesAcrossAuthoredLines(): Unit {
        savedPdfNormalCopy(SavedPdfFixture.NUMBERS)
    }

    @Test(timeout = 60_000) fun keynoteSavedPdfNormalCopiesAcrossAuthoredLines(): Unit {
        savedPdfNormalCopy(SavedPdfFixture.KEYNOTE)
    }

    private enum class SavedPdfFixture(val extension: String, val heading: String,
        val packageSize: Long, val packageSha: String, val previewSize: Int, val previewSha: String,
        val mime: String = "application/vnd.apple.$extension") {
        PAGES("pages", "AllDoc Pages preview", 945L,
            "bcad3a19d65d2c80ffd9d7895c12fb52aef38e2473122b62e8eb7e131ee2ae50", 2_152,
            "d71dd109e0a5da121642ea3e77198e11256d67c9add4ed9168ba6d469b86e4d2"),
        NUMBERS("numbers", "AllDoc Numbers preview", 949L,
            "67b738f594cfe308d7f7921812ff6b45cffbec0d7db781505953657204b41d9e", 2_158,
            "3053e68a7bef6dc9d95e9b296b4078c7c12e06c63c5c2395804d9e6daa9cc9b3"),
        KEYNOTE("key", "AllDoc Keynote preview", 948L,
            "4d59b4efa181e9b3ca877064d433c771981cdc090d2e7b78d49658295e627a5a", 2_158,
            "835b88c0a88ed182cf2e634422331b556559c281dab064082a57177b7393cc89", "application/vnd.apple.keynote"),
    }

    private fun savedPdfNormalCopy(savedPdf: SavedPdfFixture) {
        assumeTrue(PdfBackend.current() != PdfBackend.LEGACY)
        val extension = savedPdf.extension
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val example = ExampleDocuments.list(context).single { it.id == "office-$extension" }
        assertEquals("examples/office/office-guide.$extension", example.asset)
        assertEquals(savedPdf.mime, example.mime)
        assertEquals(savedPdf.packageSize, example.bytes)
        assertEquals(savedPdf.packageSha, example.sha256)
        crossElementCopy(pdf = true, example = example, savedPdf = savedPdf)
    }

    internal fun verifyBundledWordRange(extension: String, mime: String, sha256: String) {
        require(extension in setOf("docm", "dotx", "dotm"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val example = ExampleDocuments.list(context).single { it.id == "office-$extension" }
        assertEquals(extension, example.extension)
        assertEquals("examples/office/office-guide.$extension", example.asset)
        assertEquals(mime, example.mime)
        assertEquals(sha256, example.sha256)
        crossElementCopy(pdf = false, example = example)
    }

    private data class CrossElementRange(val first: PointF, val target: PointF, val text: String,
        val firstEnd: PointF? = null, val boxes: List<TextBox> = emptyList())

    private fun crossElementCopy(pdf: Boolean, example: ExampleDocument? = null, savedPdf: SavedPdfFixture? = null,
        zoomedPdfHandle: Boolean = false, type3Unicode: Boolean = false) {
        require(!type3Unicode || pdf && example == null && savedPdf == null && !zoomedPdfHandle)
        require(!zoomedPdfHandle || pdf && example == null && savedPdf == null)
        val bundledWord = example != null && !pdf
        val deadline = SystemClock.elapsedRealtime() + if (zoomedPdfHandle) 70_000 else 40_000
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.store.saveCopySettings(CopySettings(enabled = false))
            val input = if (example == null) {
                File(fixture.context.root, if (pdf) "authored-lines.pdf" else "authored-paragraphs.docx")
                    .also { if (type3Unicode) Type3UnicodePdfFixture.write(it) else writeCrossElementFixture(it, pdf) }
            } else File(fixture.context.filesDir, "examples/${example.name}")
            val hash = example?.sha256 ?: MessageDigest.getInstance("SHA-256").digest(input.readBytes()).toHexString()
            diagnostic("ALLDOC_CROSS_ELEMENT_INPUT format=${example?.extension ?: if (pdf) "pdf" else "docx"} " +
                "sha256=$hash bytes=${example?.bytes ?: input.length()}")
            if (type3Unicode) fixture.launch(width = 0, onCreate = { it.setAppearance(ThemeSettings(ReadingMode.ORIGINAL)) })
            else fixture.launch(width = 0)
            val reader = fixture.reader
            if (example != null) checkSavedPdfPreviewLaunch()
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                lateinit var pages: NativeReaderPages
                var mounted: NativeReaderDocumentRoute? = null
                var collector: Job? = null
                var epoch = -1L
                var wordFonts: String? = null
                var pressTime = 0L
                var press: PointF? = null
                var primaryFailure: Throwable? = null
                var selectionPose: ViewportState? = null
                fun owner(activity: ReaderTestActivity) {
                    activity.verifyTestDisplay()
                    assertTrue(activity.window.decorView.hasWindowFocus())
                    assertTrue(reader.readerVisible && pages.isAttachedToWindow && pages.isShown)
                    assertSame(activity.window.decorView, pages.rootView)
                    assertEquals(hash, reader.documentHash)
                    assertEquals(epoch, reader.documentId)
                    assertFalse(reader.horizontalPages || reader.textMode || reader.sheetMode)
                    assertEquals(0, reader.anchorPage)
                    selectionPose?.let { pose ->
                        assertTrue("Selection must stay zoomed", pose.zoom >= 1.5f)
                        assertEquals("Selection must not reset or move the model pose", pose, reader.viewport)
                        assertEquals("Selection must use the same zoomed displayed pose", pose, pages.displayedPagePose(0))
                    }
                    if (bundledWord) {
                        val info = requireNotNull(reader.info)
                        assertEquals("DOCX", info.format)
                        assertEquals("VISUAL_BEST_EFFORT", info.fidelity)
                        assertTrue(info.supportsPointSelection && info.supportsPageSearch)
                        assertEquals(wordFonts, reader.documentFontGeneration)
                        val usage = requireNotNull(reader.pageImages[0]?.fontUsage)
                        assertEquals(wordFonts, usage.generation)
                        assertEquals(0, usage.page)
                    }
                    if (example != null) {
                        assertEquals(Uri.fromFile(input), reader.source)
                        assertEquals(0, reader.page)
                        assertEquals(ViewportState(), reader.viewport)
                        assertSame(requireNotNull(reader.pageImages[0]).bitmap, pages.displayedPageBitmap(0))
                        assertEquals(reader.viewport, pages.displayedPagePose(0))
                    }
                }
                fun project(point: PointF): PointF {
                    val row = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                    val geometry = requireNotNull(pages.pageGeometry(0))
                    return geometry.itemAt(point.x, point.y * geometry.fullHeight).apply {
                        offset(row.left.toFloat(), row.top.toFloat())
                    }
                }
                fun inside(point: PointF) {
                    assertTrue("Touch $point must lie inside the mounted Normal page runway",
                        point.x >= pages.paddingLeft && point.x < pages.width - pages.paddingRight &&
                            point.y >= pages.paddingTop && point.y < pages.height - pages.paddingBottom)
                }
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, reader, { error("Selection opened Home") }, {}, {})
                        mounted = route
                        activity.setContentView(route.view)
                        collector = activity.lifecycleScope.launch { reader.changes.collect { route.bind(true) } }
                        route.bind(true)
                        if (example == null) reader.open(Uri.fromFile(input)) else reader.openExample(example)
                    }
                    await(scenario, deadline, { " | real Normal route did not publish page 0" }) {
                        assertNull(reader.error)
                        val candidate = nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().singleOrNull { it.isShown }
                        (reader.documentHash == hash && !reader.loading && !reader.pageLoading &&
                            candidate != null && candidate.hasWindowFocus() && !candidate.isLayoutRequested &&
                            candidate.displayedPageBitmap(0) != null && candidate.pageGeometry(0) != null &&
                            (example == null || candidate.displayedPageBitmap(0) === reader.pageImages[0]?.bitmap &&
                                candidate.displayedPagePose(0) == reader.viewport)).also {
                            if (it) {
                                pages = requireNotNull(candidate)
                                epoch = reader.documentId
                                if (bundledWord) wordFonts = requireNotNull(reader.documentFontGeneration)
                            }
                        }
                    }
                    scenario.onActivity { activity ->
                        owner(activity)
                        val info = requireNotNull(reader.info)
                        if (bundledWord) assertTrue(info.pageCount > 0)
                        else assertEquals(if (example == null) 1 else 3, info.pageCount)
                        if (bundledWord) {
                            assertEquals("application/vnd.openxmlformats-officedocument.wordprocessingml.document", info.mimeType)
                        } else {
                            assertEquals(example?.mime ?: if (pdf) Fixture.PDF.mime else Fixture.WORD.mime, info.mimeType)
                        }
                        if (savedPdf != null) {
                            assertEquals(savedPdf.extension, info.format)
                            assertEquals("EMBEDDED_PREVIEW_ONLY", info.fidelity)
                            if (savedPdf == SavedPdfFixture.NUMBERS) assertFalse(info.supportsSheets)
                        }
                        assertTrue("An admitted point-selection backend is required", info.supportsPointSelection)
                        assertNull(nativeTestAction(pages, "Copy selected text"))
                    }
                    if (example != null) {
                        assertEquals(hash, MessageDigest.getInstance("SHA-256").digest(input.readBytes()).toHexString())
                        assertEquals(example.bytes, input.length())
                        if (savedPdf != null) verifySavedPdfPreviewMember(input, savedPdf)
                    }
                    // Measure against this live session. The oracle still requires a literal authored
                    // range and the UI must select it independently by touch and Copy.
                    val range = runBlocking {
                        withTimeout((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1)) {
                            withContext(Dispatchers.Main.immediate) {
                                if (type3Unicode) measureType3UnicodeRange(reader, epoch)
                                else if (savedPdf != null) measureSavedPdfPreviewRange(reader, epoch, savedPdf)
                                else measureCrossElementRange(reader, epoch, pdf, example?.takeIf { bundledWord })
                            }
                        }
                    }
                    if (zoomedPdfHandle) {
                        var beforePan: ViewportState? = null
                        var beforePanPoint: PointF? = null
                        var zoomDetail = "pinch not dispatched"
                        var pinchCenter: PointF? = null
                        var initialFraction = 0f
                        var finalFraction = 0f
                        scenario.onActivity { activity ->
                            owner(activity)
                            assertEquals(ViewportState(), reader.viewport)
                            val first = project(range.first)
                            val configuration = ViewConfiguration.get(pages.context)
                            val minimumSpan = if (Build.VERSION.SDK_INT >= 29) {
                                configuration.scaledMinimumScalingSpan.toFloat()
                            } else {
                                // API 28's detector reads this resource; the public getter arrived in 29.
                                val id = pages.resources.getIdentifier("config_minScalingSpan", "dimen", "android")
                                check(id != 0) { "The platform minimum scaling span is unavailable" }
                                pages.resources.getDimensionPixelSize(id).toFloat()
                            }
                            val spanSlop = 2f * configuration.scaledTouchSlop
                            // Start above the platform minimum. With 16 moves, allow for the lost
                            // begin sample and span slop while retaining >1.5x actual scale afterward.
                            val initialSpan = maxOf(minimumSpan + 2f, 8f * spanSlop)
                            val finalSpan = initialSpan * 1.9f
                            val margin = maxOf(2f, 4f * pages.resources.displayMetrics.density)
                            val left = pages.paddingLeft + margin
                            val right = pages.width - pages.paddingRight - margin
                            assertTrue("Configured pinch must fit: minSpan=$minimumSpan spanSlop=$spanSlop " +
                                "initial=$initialSpan final=$finalSpan runway=${right - left}", finalSpan < right - left)
                            val center = PointF(first.x.coerceIn(left + finalSpan / 2f, right - finalSpan / 2f), first.y)
                            inside(PointF(center.x - finalSpan / 2f, center.y))
                            inside(PointF(center.x + finalSpan / 2f, center.y))
                            diagnostic("ALLDOC_CROSS_ELEMENT_PINCH_CONFIG minSpan=$minimumSpan spanSlop=$spanSlop " +
                                "initial=$initialSpan final=$finalSpan center=$center size=${pages.width}x${pages.height} " +
                                "density=${pages.resources.displayMetrics.density} xdpi=${pages.resources.displayMetrics.xdpi}")
                            // Real multi-pointer zoom, never a model assignment or viewport-fit reset.
                            pressTime = SystemClock.uptimeMillis()
                            press = center
                            pinchCenter = center
                            initialFraction = initialSpan / (2f * pages.width)
                            finalFraction = finalSpan / (2f * pages.width)
                        }
                        // Zoom invalidates adapter positions. Let the requested layout complete
                        // between actual inputs; batching every MOVE in one UI callback drops scale.
                        assertTrue("The mounted page must accept the complete pinch stream",
                            pinch(pages, requireNotNull(pinchCenter), initialFraction, finalFraction,
                                deliverOnUi = { send -> scenario.onActivity { activity -> owner(activity); send() } },
                                afterMove = {
                                    await(scenario, deadline, { " | PDF pinch layout did not settle: $zoomDetail" }) {
                                        val row = pages.layoutManager?.findViewByPosition(0)
                                        val position = row?.let(pages::getChildAdapterPosition)
                                        zoomDetail = "model=${reader.viewport} layout=${pages.isLayoutRequested} " +
                                            "adapterPending=${pages.hasPendingAdapterUpdates()} position=$position"
                                        assertEquals(epoch, reader.documentId)
                                        !pages.isLayoutRequested && !pages.hasPendingAdapterUpdates() && position == 0
                                    }
                                }))
                        scenario.onActivity { activity ->
                            owner(activity)
                            press = null
                            zoomDetail = "model=${reader.viewport} displayed=${pages.displayedPagePose(0)} " +
                                "layout=${pages.isLayoutRequested} bitmap=${pages.displayedPageBitmap(0) != null}"
                            diagnostic("ALLDOC_CROSS_ELEMENT_PINCH_DISPATCH $zoomDetail")
                        }
                        await(scenario, deadline, { " | PDF pinch did not reach its displayed zoom: $zoomDetail" }) {
                            zoomDetail = "model=${reader.viewport} displayed=${pages.displayedPagePose(0)} " +
                                "layout=${pages.isLayoutRequested} bitmap=${pages.displayedPageBitmap(0) != null} " +
                                "loading=${reader.pageLoading} error=${reader.error}"
                            reader.viewport.zoom >= 1.5f && pages.displayedPagePose(0) == reader.viewport &&
                                !pages.isLayoutRequested && pages.displayedPageBitmap(0) != null
                        }
                        scenario.onActivity { activity ->
                            owner(activity)
                            beforePan = reader.viewport
                            beforePanPoint = project(range.first)
                            val bounds = enclosure(range.boxes)
                            val topLeft = project(PointF(bounds.left, bounds.top))
                            val bottomRight = project(PointF(bounds.right, bounds.bottom))
                            val margin = maxOf(2f, 4f * pages.resources.displayMetrics.density)
                            val left = pages.paddingLeft + margin
                            val right = pages.width - pages.paddingRight - margin
                            // The wider legitimate pinch may move the left-authored words offscreen.
                            // Bring them back by an actual finger pan, preserving the zoomed pose.
                            // Zoomed panning consumes the pre-slop moves; leave enough extra travel
                            // to expose all glyphs, not just the two selection seed points.
                            val pan = maxOf(pages.width * .06f, left - topLeft.x + 2f * ViewConfiguration.get(pages.context).scaledTouchSlop)
                            assertTrue("The complete authored range must fit after pan", bottomRight.x + pan < right)
                            val origin = PointF(left, pages.height * .5f)
                            inside(origin)
                            inside(PointF(origin.x + pan, origin.y))
                            diagnostic("ALLDOC_CROSS_ELEMENT_PAN_PLAN topLeft=$topLeft bottomRight=$bottomRight distance=$pan origin=$origin")
                            pressTime = SystemClock.uptimeMillis()
                            press = origin
                            assertTrue(dispatch(pages, pressTime, pressTime, MotionEvent.ACTION_DOWN, origin.x, origin.y))
                            for (step in 1..12) {
                                val next = PointF(origin.x + pan * step / 12f, origin.y)
                                inside(next)
                                press = next
                                assertTrue(dispatch(pages, pressTime, pressTime + step * 16L,
                                    MotionEvent.ACTION_MOVE, next.x, next.y))
                            }
                            val end = requireNotNull(press)
                            // Stationary release prevents a fling from drifting during selection.
                            assertTrue(dispatch(pages, pressTime, pressTime + 320, MotionEvent.ACTION_MOVE, end.x, end.y))
                            assertTrue(dispatch(pages, pressTime, pressTime + 400, MotionEvent.ACTION_UP, end.x, end.y))
                            press = null
                        }
                        await(scenario, deadline, { " | PDF pan did not move the same zoomed displayed page" }) {
                            val prior = requireNotNull(beforePan)
                            reader.viewport.zoom == prior.zoom && reader.viewport.centerX != prior.centerX &&
                                pages.displayedPagePose(0) == reader.viewport && !pages.isLayoutRequested &&
                                project(range.first).x > requireNotNull(beforePanPoint).x + 2f
                        }
                        scenario.onActivity { activity ->
                            selectionPose = reader.viewport
                            owner(activity)
                            inside(project(range.first))
                            inside(project(range.target))
                            val bounds = enclosure(range.boxes)
                            inside(project(PointF(bounds.left, bounds.top)))
                            inside(project(PointF(bounds.right, bounds.bottom)))
                            diagnostic("ALLDOC_CROSS_ELEMENT_ZOOM_PAN beforePan=$beforePan selectionPose=$selectionPose " +
                                "firstBefore=$beforePanPoint firstAfter=${project(range.first)}")
                        }
                    }
                    val hold = ViewConfiguration.getLongPressTimeout().toLong() + 100
                    check(deadline - SystemClock.elapsedRealtime() > hold)
                    scenario.onActivity { activity ->
                        owner(activity)
                        val first = project(range.first)
                        inside(first)
                        pressTime = SystemClock.uptimeMillis()
                        press = first
                        assertTrue(dispatch(pages, pressTime, pressTime, MotionEvent.ACTION_DOWN, first.x, first.y))
                    }
                    Thread.sleep(hold)
                    await(scenario, deadline, { " | held word did not acquire the live selection" }) {
                        pages.hasActiveSelection(epoch) && nativeTestAction(pages, "Copy selected text") != null
                    }
                    if (zoomedPdfHandle) {
                        scenario.onActivity { activity ->
                            owner(activity)
                            val held = requireNotNull(press)
                            assertTrue(dispatch(pages, pressTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP,
                                held.x, held.y))
                            press = null
                        }
                        await(scenario, deadline) { handleBounds(pages) != null &&
                            nativeTestAction(pages, "Copy selected text") != null }
                        scenario.onActivity { activity ->
                            owner(activity)
                            copyCrossElement(pages, "AllDoc") { owner(activity) }
                        }
                    }
                    var priorHandle: Rect? = null
                    scenario.onActivity { activity ->
                        owner(activity)
                        var target = project(range.target)
                        if (zoomedPdfHandle) {
                            val handle = requireNotNull(handleBounds(pages))
                            priorHandle = Rect(handle)
                            val screen = IntArray(2).also(pages::getLocationOnScreen)
                            val startHandle = Rect(requireNotNull(handleBounds(pages, start = true))).apply { inset(-1, -1) }
                            val exclusive = Rect(handle).apply { inset(1, 1) }
                            assertFalse("The end handle must retain an interior touch area", exclusive.isEmpty)
                            val samples = listOf(5, 4, 6, 3, 7, 2, 8, 1, 9)
                            val hit = samples.flatMap { ix -> samples.map { iy ->
                                PointF(exclusive.left + exclusive.width() * ix / 10f, exclusive.top + exclusive.height() * iy / 10f)
                            } }.firstOrNull { !startHandle.contains(it.x.toInt(), it.y.toInt()) }
                                ?: error("The end handle must expose an independently grabbable point")
                            assertTrue(exclusive.contains(hit.x.toInt(), hit.y.toInt()))
                            assertFalse(startHandle.contains(hit.x.toInt(), hit.y.toInt()))
                            val grab = PointF(hit.x - screen[0], hit.y - screen[1])
                            inside(grab)
                            val endpoint = project(requireNotNull(range.firstEnd))
                            // The hit-box center is not the logical endpoint. Preserve its grab offset.
                            target.offset(grab.x - endpoint.x, grab.y - endpoint.y)
                            pressTime = SystemClock.uptimeMillis()
                            press = grab
                            assertTrue(dispatch(pages, pressTime, pressTime, MotionEvent.ACTION_DOWN, grab.x, grab.y))
                        } else requireNotNull(press)
                        inside(target)
                        // Original cases use a held-word drag; the sibling uses the admitted end grip.
                        press = target
                        assertTrue(dispatch(pages, pressTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE,
                            target.x, target.y))
                        val released = dispatch(pages, pressTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP,
                            target.x, target.y)
                        press = null
                        assertTrue(released)
                    }
                    await(scenario, deadline, { " | cross-element drag did not settle for Copy" }) {
                        pages.hasActiveSelection(epoch) && nativeTestAction(pages, "Copy selected text") != null &&
                            (!zoomedPdfHandle || handleBounds(pages)?.let { it != priorHandle } == true)
                    }
                    scenario.onActivity { activity ->
                        owner(activity)
                        copyCrossElement(pages, range.text) { owner(activity) }
                        assertTrue(requireNotNull(nativeTestAction(pages, "Clear text selection"))())
                    }
                    assertEquals("Selection must preserve the fixture bytes", hash,
                        MessageDigest.getInstance("SHA-256").digest(input.readBytes()).toHexString())
                } catch (failure: Throwable) {
                    primaryFailure = failure
                    throw failure
                } finally {
                    try {
                        scenario.onActivity {
                            try {
                                press?.let { dispatch(pages, pressTime, SystemClock.uptimeMillis(),
                                    MotionEvent.ACTION_CANCEL, it.x, it.y) }
                            } finally {
                                collector?.cancel()
                                mounted?.dispose()
                            }
                        }
                    } catch (cleanup: Throwable) {
                        primaryFailure?.addSuppressed(cleanup) ?: throw cleanup
                    }
                }
            }
        }
    }

    private fun checkSavedPdfPreviewLaunch() {
        check(ServiceLoaderWrapper.loadSingleServiceOrNull(ActivityInvoker::class.java) is OwnedReaderActivityInvoker)
        if (InstrumentationRegistry.getArguments().getString("alldocDisplayId") != null) return
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(instrumentation.targetContext.getSystemService(ActivityManager::class.java).appTasks.isEmpty()) {
            "Existing target task: refusing ordinary saved PDF preview fixture launch"
        }
        instrumentation.runOnMainSync {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            check(Stage.values().filter { it != Stage.DESTROYED }.all { monitor.getActivitiesInStage(it).isEmpty() }) {
                "Existing target or test Activity: refusing ordinary saved PDF preview fixture launch"
            }
        }
    }

    private fun verifySavedPdfPreviewMember(input: File, savedPdf: SavedPdfFixture) {
        ZipFile(input).use { zip ->
            val member = requireNotNull(zip.getEntry("QuickLook/Preview.pdf"))
            assertEquals(savedPdf.previewSize.toLong(), member.size)
            val bytes = zip.getInputStream(member).use { it.readBytes() }
            assertEquals(savedPdf.previewSize, bytes.size)
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
            assertEquals(savedPdf.previewSha, hash)
            diagnostic("ALLDOC_${savedPdf.name}_PREVIEW_MEMBER QuickLook/Preview.pdf sha256=$hash bytes=${bytes.size}")
        }
    }

    private suspend fun measureSavedPdfPreviewRange(reader: ReaderModel, epoch: Long,
        savedPdf: SavedPdfFixture): CrossElementRange {
        suspend fun query(from: PointF, to: PointF) =
            reader.selectPageText(0, from.x, from.y, to.x, to.y, epoch)
        fun center(box: TextBox) = PointF((box.left + box.right) / 2f, (box.top + box.bottom) / 2f)
        // Interior seeds from the saved PDF's Helvetica text in its 600 × 800 MediaBox.
        val headingSeed = PointF(82f / 600f, 74f / 800f)
        val pageSeed = PointF(120f / 600f, 266f / 800f)
        val heading = requireNotNull(query(headingSeed, headingSeed)) { "No native word at the heading seed" }
        val lastWord = requireNotNull(query(pageSeed, pageSeed)) { "No native word at the second-line seed" }
        assertEquals("AllDoc", heading.text)
        assertEquals("Page", lastWord.text)
        val firstBox = enclosure(heading.boxes)
        val lastBox = enclosure(lastWord.boxes)
        assertTrue("The two authored elements must occupy separate measured lines", firstBox.bottom < lastBox.top)
        val first = center(firstBox)
        val held = requireNotNull(query(first, first)) { "No native word at the measured touch point" }
        assertEquals("AllDoc", held.text)
        val anchor = PointF(held.start.x, held.start.y)
        val edgePoints = listOf(lastWord.end.x, lastBox.right).map { (it * 600f).roundToInt() }.distinct()
        val targetY = center(lastBox).y
        val probes = mutableListOf<String>()
        // The native point query must confirm an exact authored span before the UI may Copy.
        // Record the observed separator and offsets without normalizing or learning from Copy.
        val lf = "${savedPdf.heading}\nAllDoc / Page"
        val crlf = "${savedPdf.heading}\r\nAllDoc / Page"
        for (edge in edgePoints) for (offset in listOf(0, 1, -1, 2, -2, 3, -3)) {
            val x = edge + offset
            val target = PointF(x / 600f, targetY)
            val result = query(anchor, target)
            probes += "x=$x text=${result?.text?.quoteForSelectionTrace()} start=${result?.start?.index} end=${result?.end?.index}"
            if (result == null || result.text != lf && result.text != crlf) continue
            assertTrue("The measured range must cover both authored lines",
                result.boxes.any { it.top < firstBox.bottom && it.bottom > firstBox.top } &&
                    result.boxes.any { it.top < lastBox.bottom && it.bottom > lastBox.top })
            diagnostic("ALLDOC_${savedPdf.name}_PREVIEW_RANGE backend=${PdfBackend.current()} first=$first anchor=$anchor " +
                "target=$target separator=${if (result.text == lf) "LF" else "CRLF"} probes=$probes")
            return CrossElementRange(first, target, result.text)
        }
        error("${savedPdf.extension} preview range unavailable. backend=${PdfBackend.current()} first=$first anchor=$anchor " +
            "targetY=$targetY probes=$probes")
    }

    private suspend fun measureType3UnicodeRange(reader: ReaderModel, epoch: Long): CrossElementRange {
        val authored = Type3UnicodePdfFixture
        val extracted = requireNotNull(reader.readPageSearchText(0, epoch)) {
            "Real Type3 PDF backend must expose page text"
        }
        // Only PDF line-ending representation is normalized. No NFC, bidi repair, missing
        // character filtering or backend-derived expected string is permitted.
        assertTrue(extracted.complete)
        assertEquals(authored.EXPECTED + "\n" + authored.EXCLUDED,
            extracted.text.replace("\r\n", "\n").trimEnd('\r', '\n'))
        val seed = PointF(authored.START_X, authored.START_Y)
        val target = PointF(authored.STOP_X, authored.STOP_Y)
        val initial = requireNotNull(reader.selectPageText(0, seed.x, seed.y, seed.x, seed.y, epoch))
        assertEquals("The actual font-mapped seed must be the authored word", "AllDoc", initial.text)
        val selected = requireNotNull(reader.selectPageText(0, initial.start.x, seed.y,
            target.x, target.y, epoch))
        val accepted = setOf(authored.EXPECTED, authored.EXPECTED.replace("\n", "\r\n"))
        assertTrue("Exact combining/surrogate/bidi range required, got=${selected.text.quoteForSelectionTrace()}",
            selected.text in accepted)
        assertFalse(selected.text.contains(authored.EXCLUDED))
        assertTrue("Backend selection must span both authored ink bands", selected.boxes.any {
            it.top < 100f / 840f && it.bottom > 83.2f / 840f
        } && selected.boxes.any { it.top < 140f / 840f && it.bottom > 123.2f / 840f })
        val bitmap = requireNotNull(reader.pageImages[0]).bitmap
        assertInk(bitmap, TextBox(0, 1, 38f / 600f, 85f / 840f, 46f / 600f, 97f / 840f, false))
        assertInk(bitmap, TextBox(0, 1, 38f / 600f, 125f / 840f, 46f / 600f, 137f / 840f, false))
        // The existing mounted path must independently drag to this fixed endpoint and Copy
        // the literal-validated text. It never receives synthetic PageText/selection callbacks.
        return CrossElementRange(seed, target, selected.text,
            PointF(initial.end.x, initial.end.y), selected.boxes)
    }

    private suspend fun measureCrossElementRange(reader: ReaderModel, epoch: Long, pdf: Boolean,
        wordFixture: ExampleDocument?): CrossElementRange {
        val bundledWord = wordFixture != null
        suspend fun query(start: PointF, end: PointF) =
            reader.selectPageText(0, start.x, start.y, end.x, end.y, epoch)
        fun center(box: TextBox) = PointF((box.left + box.right) / 2f, (box.top + box.bottom) / 2f)
        val lastWord = if (bundledWord) "Five" else "Boundary"
        val authored = if (bundledWord) "AllDoc field guide\nFive" else "AllDoc\nBoundary"
        fun measuredWord(page: PageText, word: String): PointF {
            val start = if (bundledWord) {
                val heading = page.text.indexOf(authored)
                assertTrue("Expected a unique authored Word range", heading >= 0 && heading == page.text.lastIndexOf(authored))
                heading + authored.indexOf(word)
            } else {
                val at = page.text.indexOf(word)
                assertTrue("Expected one measured DOCX occurrence of $word", at >= 0 && at == page.text.lastIndexOf(word))
                at
            }
            return center(enclosure(page.selectionBoxes.filter { it.end > start && it.start < start + word.length }))
        }
        // Read the admitted Word layout on demand independent of optional visible-page prefetch.
        val text = if (pdf) null else requireNotNull(reader.readPageSearchText(0, epoch)) {
            "The admitted DOCX must expose measured page text"
        }
        val paint = if (pdf) pdfPaint() else null
        val first = if (paint == null) measuredWord(requireNotNull(text), "AllDoc")
            else PointF((36f + paint.measureText("AllDoc") / 2f) / 600f, 92f / 840f)
        val second = if (paint == null) measuredWord(requireNotNull(text), lastWord)
            else PointF((36f + paint.measureText("Boundary") / 2f) / 600f, 132f / 840f)
        val initial = requireNotNull(query(first, first))
        val next = requireNotNull(query(second, second))
        assertEquals("AllDoc", initial.text)
        assertEquals(lastWord, next.text)
        val firstBox = enclosure(initial.boxes)
        val secondBox = enclosure(next.boxes)
        val separateLines = if (bundledWord) {
            // Word exposes line-height bands. Adjacent lines without paragraph spacing
            // can share an edge, but their interiors and measured word probes must be separate.
            first.y > firstBox.top && first.y < firstBox.bottom && firstBox.bottom <= secondBox.top &&
                second.y > secondBox.top && second.y < secondBox.bottom
        } else firstBox.bottom < secondBox.top
        if (wordFixture != null && !separateLines) {
            // Keep the existing assertion even if the instrumentation stream is unavailable.
            runCatching {
                val page = requireNotNull(text)
                val heading = page.text.indexOf(authored)
                fun bounds(box: TextBox) = "${box.left},${box.top},${box.right},${box.bottom}"
                fun boxes(sample: List<TextBox>) = sample.take(8).joinToString(prefix = "[", postfix = "]") {
                    "${it.start}:${it.end}@${bounds(it)}"
                }
                fun trace(label: String, seed: PointF, pageStart: Int, result: PageTextSelection, box: TextBox) {
                    val pageEnd = pageStart + result.text.length
                    val seedBoxes = page.selectionBoxes.asSequence()
                        .filter { it.end > pageStart && it.start < pageEnd }.take(8).toList()
                    diagnostic("ALLDOC_WORD_LINE_WORD $label seed=${seed.x},${seed.y} pageUtf16=$pageStart:$pageEnd " +
                        "pageBoxes=${boxes(seedBoxes)} caretStart=${result.start} caretEnd=${result.end} " +
                        "enclosure=${bounds(box)} selectionBoxCount=${result.boxes.size} " +
                        "selectionLocalBoxes=${boxes(result.boxes)}")
                }
                diagnostic("ALLDOC_WORD_LINE_GEOMETRY fixture=${wordFixture.id} sha256=${wordFixture.sha256} " +
                    "bytes=${wordFixture.bytes} epoch=$epoch page=0 gap=${secondBox.top - firstBox.bottom}")
                trace("first", first, heading, initial, firstBox)
                trace("second", second, heading + authored.indexOf(lastWord), next, secondBox)
            }
        }
        assertTrue("The two authored elements must occupy separate measured lines", separateLines)
        // Calibrate the original left caret on the heading's interior. The displayed caret Y
        // is the band's bottom and may also be the first row of the next line.
        val start = PointF(initial.start.x, if (bundledWord) first.y else initial.start.y)
        val authoredStart = if (bundledWord) requireNotNull(text).text.indexOf(authored) else null
        val farEdge = if (paint == null) secondBox.right else (36f + paint.measureText("Boundary")) / 600f
        // Android's PDF backend owns the line-break encoding. Calibrate the point against
        // the two explicit PDF literals, then require one of them byte-for-byte in Copy.
        val expected = if (pdf) setOf("AllDoc\nBoundary", "AllDoc\r\nBoundary") else setOf(authored)
        var sampled: String? = null
        for (offset in listOf(1f, 0f, -1f, -2f, 2f)) {
            val target = PointF(farEdge + offset / 600f, second.y)
            val result = query(start, target) ?: continue
            sampled = result.text
            if (result.text in expected) {
                if (authoredStart != null) {
                    assertEquals(authoredStart, result.start.index)
                    assertEquals(authoredStart + authored.length, result.end.index)
                }
                assertTrue("The native result must retain geometry for both authored elements",
                    result.boxes.any { it.top < firstBox.bottom && it.bottom > firstBox.top } &&
                        result.boxes.any { it.top < secondBox.bottom && it.bottom > secondBox.top })
                return CrossElementRange(first, target, result.text, PointF(initial.end.x, initial.end.y), result.boxes)
            }
        }
        error("Could not calibrate the exact two-element native range, last=${sampled?.quoteForSelectionTrace()}")
    }

    private fun copyCrossElement(pages: NativeReaderPages, expected: String, assertOwner: () -> Unit) {
        nativeTestCopyCrossElement(pages, expected, { diagnostic("ALLDOC_CROSS_ELEMENT_CLIPBOARD restored=true") },
            assertOwner = assertOwner)
    }

    private fun writeCrossElementFixture(output: File, pdf: Boolean) {
        if (pdf) {
            val document = PdfDocument()
            try {
                val page = document.startPage(PdfDocument.PageInfo.Builder(600, 840, 0).create())
                page.canvas.drawColor(Color.WHITE)
                val paint = pdfPaint()
                page.canvas.drawText("AllDoc", 36f, 100f, paint)
                page.canvas.drawText("Boundary", 36f, 140f, paint)
                page.canvas.drawText("Excluded", 36f, 220f, paint)
                document.finishPage(page)
                output.outputStream().use(document::writeTo)
            } finally { document.close() }
            return
        }
        val paragraphs = listOf("AllDoc", "Boundary", "Excluded").joinToString("") { word ->
            """<w:p><w:pPr><w:spacing w:after="240"/></w:pPr><w:r><w:rPr>
                <w:rFonts w:ascii="Source Sans 3" w:hAnsi="Source Sans 3"/><w:sz w:val="60"/>
                </w:rPr><w:t>$word</w:t></w:r></w:p>"""
        }
        val xml = """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
            <w:body>$paragraphs<w:sectPr><w:pgSz w:w="12240" w:h="15840"/>
            <w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/>
            </w:sectPr></w:body></w:document>"""
        var replaced = false
        ZipOutputStream(output.outputStream()).use { zip ->
            ZipInputStream(InstrumentationRegistry.getInstrumentation().context.assets.open("office/sample.docx")).use { template ->
                while (true) {
                    val entry = template.nextEntry ?: break
                    zip.putNextEntry(ZipEntry(entry.name))
                    if (entry.name == "word/document.xml") {
                        check(!replaced)
                        zip.write(xml.toByteArray())
                        replaced = true
                    } else template.copyTo(zip)
                    zip.closeEntry()
                }
            }
        }
        check(replaced) { "Bundled DOCX template has no document part" }
    }

    private fun semanticFixture(signal: CancellationSignal): TextSession {
        val fixture = Fixture.SEMANTIC
        return TextSession(fixture.fileName, fixture.mime, Document("TEXT", sections = listOf(
            Section("", blocks = listOf(Block("paragraph", fixture.phrase),
                Block("paragraph", "Excluded neighbor marker — 日本語"))))), signal)
    }

    @Test(timeout = 45_000) fun exposedPresentBandRefinesAndSelectsAuthoredWord() {
        val signal = CancellationSignal()
        val deadline = SystemClock.elapsedRealtime() + 35_000
        val settings = ThemeSettings(ReadingMode.ORIGINAL)
        semanticFixture(signal).use { session ->
            val text = session.pageText(0, signal)
            val start = text.text.indexOf(Fixture.SEMANTIC.phrase)
            assertTrue(start >= 0)
            val word = enclosure(text.selectionBoxes.filter { it.start < start + 6 && it.end > start })
            val base = session.renderPage(0, 96, settings, signal)
            val owned = mutableListOf(base)
            try {
                launchReaderTestActivity().use { scenario ->
                    val epoch = 751L
                    val fitTop = 120
                    val safe = ReaderSelectionToolbarInsets(12, 105, 14, 24)
                    var mounted: NativeReaderPages? = null
                    lateinit var pages: NativeReaderPages
                    lateinit var host: FrameLayout
                    lateinit var state: NativeReaderPagesState
                    var requested: PageRegion? = null
                    fun region(exposed: Boolean): PageRegion {
                        await(scenario, deadline, { " | visible region for exposed=$exposed, latest=$requested" }) {
                            requested?.let { r -> r == pages.pageVisibleRegion(0) && if (exposed)
                                r.top <= word.top && r.bottom >= word.bottom && r.left <= word.left && r.right >= word.right
                            else r.top > word.bottom } == true
                        }
                        return requireNotNull(requested)
                    }
                    fun bindDetail(region: PageRegion): ReaderPageDetail {
                        val bitmap = session.renderRegion(0, region, settings, signal)
                        owned.add(bitmap)
                        val tile = ReaderPageDetail(bitmap, region)
                        scenario.onActivity { state = state.copy(details = mapOf(0 to tile)); pages.bind(state) }
                        return tile
                    }
                    fun completedAttempt(tile: ReaderPageDetail): Long {
                        val output = java.io.StringWriter()
                        pages.dumpPageFrame("", java.io.PrintWriter(output))
                        val frame = org.json.JSONObject(output.toString().substringAfter("alldocPageFrame="))
                        if (!readerVisibleDrawsCompleted(frame, epoch, listOf(0))) return 0L
                        val draw = frame.getJSONArray("pages").getJSONObject(0).getJSONObject("draw")
                        val completed = draw.getJSONObject("lastCompletedImageDraw")
                        val d = completed.optJSONObject("detail") ?: return 0L
                        val g = pages.pageGeometry(0) ?: return 0L
                        val placed = completed.getJSONObject("geometry")
                        if (listOf("centerX" to g.centerX, "centerY" to g.centerY, "scale" to g.scale,
                                "fullHeight" to g.fullHeight).any { (key, value) ->
                                placed.getJSONObject(key).getInt("rawBits") != value.toRawBits()
                            } || placed.getInt("rotation") != g.rotation) return 0L
                        val r = tile.region
                        val matches = pages.displayedPageBitmap(0) === base && d.getInt("wrapperTag") == System.identityHashCode(tile) &&
                            d.getJSONObject("bitmap").getInt("identityTag") == System.identityHashCode(tile.bitmap) &&
                            d.getInt("regionOutputWidth") == r.width && d.getInt("regionOutputHeight") == r.height &&
                            listOf("left" to r.left, "top" to r.top, "right" to r.right, "bottom" to r.bottom).all { (name, v) ->
                                d.getJSONObject("region").getJSONObject(name).getInt("rawBits") == v.toRawBits()
                            }
                        return if (matches) draw.getLong("completedAttempt") else 0L
                    }
                    fun origin(view: View) = IntArray(2).also(view::getLocationInWindow)
                    var held = false
                    var down = 0L
                    lateinit var touch: PointF
                    fun send(action: Int): Boolean {
                        val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, touch.x, touch.y, 0).apply {
                            source = InputDevice.SOURCE_TOUCHSCREEN
                        }
                        return try { host.dispatchTouchEvent(e) } finally { e.recycle() }
                    }
                    try {
                        scenario.onActivity { activity ->
                            val context = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
                                densityDpi = 160
                            })
                            pages = NativeReaderPages(context, NativeReaderPagesCallbacks(allowed = { it == epoch },
                                visiblePages = { _, _ -> }, position = { _, _, _ -> }, viewport = { _, _ -> }, gestureEnd = {},
                                zoomAnimation = { _, _ -> }, currentPage = { _, _ -> }, navigationSettled = {},
                                scrollDirection = { _, _ -> }, tap = {}, revealControls = { false }, retryPage = { _, _ -> },
                                readText = null, requestPageText = { _, _ -> }, selectPageText = null,
                                visibleRegions = { id, regions -> assertEquals(epoch, id); requested = regions[0] }))
                            mounted = pages
                            host = FrameLayout(activity).apply { addView(pages, FrameLayout.LayoutParams(320, 440)) }
                            activity.setContentView(host)
                            pages.setPresentationFitInsets(fitTop, 80)
                            state = NativeReaderPagesState(epoch, 1, 0, 0f, ViewportState(zoom = 2f), 0L,
                                mapOf(0 to ReaderPageImage(base)), mapOf(0 to base.height.toFloat() / base.width),
                                emptyMap(), mapOf(0 to text), emptySet(), null, true, true, true, false, Color.WHITE, 0, 0, safe)
                            pages.bind(state)
                        }
                        val retained = bindDetail(region(false))
                        var shownAttempt = 0L
                        lateinit var row: View
                        await(scenario, deadline) { completedAttempt(retained) > 0 }
                        scenario.onActivity {
                            row = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                            shownAttempt = completedAttempt(retained)
                            assertTrue(shownAttempt > 0)
                            pages.setPresentationBandsExposed(true)
                        }
                        val expanded = region(true)
                        assertFalse(pageDetailCovers(retained.region, expanded, 1))
                        lateinit var geometry: NativePageGeometry
                        lateinit var at: IntArray
                        lateinit var roi: Rect
                        scenario.onActivity {
                            geometry = requireNotNull(pages.pageGeometry(0))
                            assertSame(row, pages.layoutManager?.findViewByPosition(0))
                            at = origin(row)
                            val a = geometry.itemAt(word.left, word.top * geometry.fullHeight)
                            val b = geometry.itemAt(word.right, word.bottom * geometry.fullHeight)
                            roi = Rect(at[0] + floor(a.x).toInt(), at[1] + floor(a.y).toInt(),
                                at[0] + ceil(b.x).toInt(), at[1] + ceil(b.y).toInt())
                            val view = origin(pages)
                            assertTrue("The entire authored word must lie in the newly exposed upper band",
                                Rect(view[0], view[1], view[0] + pages.width, view[1] + fitTop).contains(roi))
                            assertNull(nativeTestAction(pages, "Copy selected text"))
                        }
                        fun fence(tile: ReaderPageDetail, prior: Long) {
                            assertTrue(host.hasWindowFocus() && completedAttempt(tile) > prior)
                            assertEquals(expanded, pages.pageVisibleRegion(0))
                            assertSame(row, pages.layoutManager?.findViewByPosition(0))
                            assertEquals(geometry, pages.pageGeometry(0))
                            assertArrayEquals(at, origin(row))
                        }
                        fun pixels(tile: ReaderPageDetail, prior: Long, label: String, accept: (IntArray) -> Boolean): IntArray {
                            await(scenario, deadline, { " | $label lacks a completed page draw newer than $prior" }) {
                                completedAttempt(tile) > prior
                            }
                            val stop = minOf(deadline, SystemClock.elapsedRealtime() + 4_000)
                            fun remaining() = (stop - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
                            do {
                                // Register after the qualifying CPU draw, then submit a window frame with that state.
                                val frame = CompletableFuture<Unit>()
                                val signalFrame = Runnable { frame.complete(Unit) }
                                val nextVsync = Runnable { if (!frame.isDone) host.postOnAnimation(signalFrame) }
                                var observer: ViewTreeObserver? = null
                                try {
                                    scenario.onActivity {
                                        fence(tile, prior)
                                        if (Build.VERSION.SDK_INT >= 29) {
                                            assertTrue(host.isHardwareAccelerated)
                                            observer = host.viewTreeObserver
                                            requireNotNull(observer).registerFrameCommitCallback(signalFrame)
                                            host.invalidate()
                                        } else host.postOnAnimation(nextVsync)
                                    }
                                    frame.get(remaining(), TimeUnit.MILLISECONDS)
                                } finally {
                                    frame.cancel(false)
                                    scenario.onActivity {
                                        if (Build.VERSION.SDK_INT >= 29) {
                                            observer?.takeIf { it.isAlive }?.unregisterFrameCommitCallback(signalFrame)
                                        } else {
                                            host.removeCallbacks(nextVsync)
                                            host.removeCallbacks(signalFrame)
                                        }
                                    }
                                }
                                val copied = CompletableFuture<IntArray>()
                                scenario.onActivity { activity ->
                                    activity.verifyTestDisplay()
                                    fence(tile, prior)
                                    val w = roi.width()
                                    val image = Bitmap.createBitmap(w, roi.height(), Bitmap.Config.ARGB_8888)
                                    try {
                                        PixelCopy.request(activity.window, roi, image, { status ->
                                            try {
                                                if (copied.isCancelled) return@request
                                                check(status == PixelCopy.SUCCESS) { "Word PixelCopy status $status" }
                                                copied.complete(IntArray(w * roi.height()).also {
                                                    image.getPixels(it, 0, w, 0, 0, w, roi.height())
                                                })
                                            } catch (t: Throwable) { copied.completeExceptionally(t) }
                                            finally { image.recycle() }
                                        }, Handler(Looper.getMainLooper()))
                                    } catch (t: Throwable) { image.recycle(); throw t }
                                }
                                val sample = try { copied.get(remaining(), TimeUnit.MILLISECONDS) } finally { copied.cancel(false) }
                                scenario.onActivity { fence(tile, prior) }
                                if (accept(sample)) return sample
                                // API 28 has no window-commit callback. Require the actual pixels before advancing.
                            } while (Build.VERSION.SDK_INT == 28 && SystemClock.elapsedRealtime() < stop)
                            throw AssertionError("$label did not reach the owned window")
                        }
                        val before = pixels(retained, shownAttempt, "Retained base glyphs and paper") { sample ->
                            sample.any { Color.red(it) < 200 } && sample.any { Color.red(it) > 240 }
                        }
                        var retainedAttempt = 0L
                        scenario.onActivity { retainedAttempt = completedAttempt(retained); assertTrue(retainedAttempt > shownAttempt) }
                        val refined = bindDetail(expanded)
                        pixels(refined, retainedAttempt, "Refined word strokes and gaps") { after ->
                            var sharperInk = 0
                            var clearerPaper = 0
                            for (i in after.indices) {
                                val point = geometry.sourceAt(roi.left - at[0] + i % roi.width() + .5f,
                                    roi.top - at[1] + i / roi.width() + .5f)
                                val tx = ((point.x - expanded.left) * expanded.width / expanded.widthFraction).toInt()
                                val ty = ((point.y / geometry.fullHeight - expanded.top) * expanded.height / expanded.heightFraction).toInt()
                                val expected = Color.red(refined.bitmap.getPixel(tx, ty))
                                val old = Color.red(before[i])
                                val actual = Color.red(after[i])
                                if (expected < 100 && actual < 128 && old - actual > 24) sharperInk++
                                if (expected > 225 && actual > 210 && actual - old > 24) clearerPaper++
                            }
                            sharperInk >= 2 && clearerPaper >= 2
                        }

                        scenario.onActivity {
                            fence(refined, retainedAttempt)
                            val window = origin(host)
                            touch = PointF(roi.exactCenterX() - window[0], roi.exactCenterY() - window[1])
                            down = SystemClock.uptimeMillis()
                            held = true
                            assertTrue(send(MotionEvent.ACTION_DOWN))
                        }
                        await(scenario, deadline) { pages.hasActiveSelection(epoch) && nativeTestAction(pages, "Copy selected text") != null }
                        scenario.onActivity { assertTrue(send(MotionEvent.ACTION_UP)); held = false }
                        await(scenario, deadline) {
                            val view = origin(pages)
                            val allowed = Rect(view[0] + safe.left, view[1] + safe.top,
                                view[0] + pages.width - safe.right, view[1] + pages.height - safe.bottom)
                            listOf("Copy", "Select all", "Clear").all { label ->
                                val action = nativeTestTextAction(host.rootView, label) ?: return@all false
                                val pos = origin(action)
                                val visible = Rect()
                                action.isEnabled && action.width > 0 && action.height > 0 && action.getLocalVisibleRect(visible) &&
                                    visible == Rect(0, 0, action.width, action.height) &&
                                    allowed.contains(Rect(pos[0], pos[1], pos[0] + action.width, pos[1] + action.height))
                            }
                        }
                        scenario.onActivity {
                            copyCrossElement(pages, "AllDoc") { assertTrue(host.hasWindowFocus() && pages.hasActiveSelection(epoch)) }
                        }
                    } finally {
                        scenario.onActivity {
                            try { if (held) send(MotionEvent.ACTION_CANCEL) } finally { mounted?.dispose() }
                        }
                    }
                }
            } finally { signal.cancel(); owned.forEach { it.recycle() } }
        }
    }

    private fun check(fixture: Fixture, horizontal: Boolean) {
        if (fixture == Fixture.PDF) assumeTrue(PdfBackend.current() != PdfBackend.LEGACY)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val input = File.createTempFile("native-page-selection-", ".fixture", context.cacheDir)
        val signal = CancellationSignal()
        val deadline = SystemClock.elapsedRealtime() + 40_000
        val timer = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "native-selection-deadline").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
        val timeout = timer.schedule({ signal.cancel() }, 40_000, TimeUnit.MILLISECONDS)
        var primaryFailure: Throwable? = null
        try {
            val session = if (fixture == Fixture.SEMANTIC) {
                semanticFixture(signal)
            } else {
                if (fixture == Fixture.PDF) writePdf(input, fixture.phrase)
                else instrumentation.context.assets.open("office/${fixture.fileName}").use { source ->
                    input.outputStream().use { output -> source.copyTo(output) }
                }
                val digest = MessageDigest.getInstance("SHA-256").digest(input.readBytes())
                    .joinToString("") { "%02x".format(it.toInt() and 255) }
                diagnostic("ALLDOC_SELECTION_INPUT fixture=${fixture.name} sha256=$digest bytes=${input.length()} horizontal=$horizontal")
                // Adopt only this test's private input; descriptor open also sweeps old document caches.
                DocumentEngine.openSnapshot(context, input, fixture.fileName, fixture.mime, signal)
            }
            session.use {
                val info = session.printInfo(signal)
                assertTrue(info.pageCount > 0)
                if (fixture == Fixture.WORD || fixture == Fixture.SLIDES) assertEquals("VISUAL_BEST_EFFORT", info.fidelity)
                val bitmap = session.renderPage(0, 720, ThemeSettings(ReadingMode.ORIGINAL), signal)
                try {
                    val pageText = session.pageText(0, signal)
                    var rangeEndX = 0f
                    var rangeEndY = 0f
                    var firstEndX = 0f
                    var firstEndY = 0f
                    val word = if (fixture == Fixture.PDF) {
                        assertTrue(session.info.supportsPointSelection)
                        val x = (36f + pdfPaint().measureText("AllDoc") / 2f) / 600f
                        val selected = requireNotNull(session.selectPageText(0, x, 92f / 840f, x, 92f / 840f, signal))
                        assertEquals("AllDoc", selected.text)
                        rangeEndX = (36f + pdfPaint().measureText(fixture.phrase) + 1f) / 600f
                        rangeEndY = 92f / 840f
                        firstEndX = (36f + pdfPaint().measureText("A") - .1f) / 600f
                        firstEndY = rangeEndY
                        enclosure(selected.boxes)
                    } else {
                        val text = requireNotNull(pageText)
                        if (fixture == Fixture.SLIDES) {
                            assertFalse(text.complete)
                            assertEquals("AllDoc slides\nEditable content, static reading preview", text.text)
                        } else assertTrue(text.complete)
                        val start = text.text.indexOf(fixture.phrase)
                        assertTrue(start >= 0)
                        val first = requireNotNull(text.selectionBoxes.firstOrNull { it.start == start && it.end == start + 1 })
                        firstEndX = first.right
                        firstEndY = first.bottom
                        val endStart = start + fixture.phrase.indexOf(' ') + 1
                        val last = enclosure(text.boxes.filter { it.end > endStart && it.start < start + fixture.phrase.length })
                        rangeEndX = last.right
                        rangeEndY = (last.top + last.bottom) / 2f
                        enclosure(text.boxes.filter { it.end > start && it.start < start + 6 })
                    }
                    assertInk(bitmap, word)
                    exercise(session, bitmap, pageText, word, fixture.phrase, rangeEndX, rangeEndY,
                        firstEndX, firstEndY, horizontal, fixture == Fixture.PDF && !horizontal, deadline, timer)
                } finally { bitmap.recycle() }
            }
            assertTrue("Whole selection case exceeded its deadline", SystemClock.elapsedRealtime() < deadline)
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            try {
                try { signal.cancel() } finally {
                    timeout.cancel(false)
                    timer.shutdownNow()
                    check(!input.exists() || input.delete()) { "Could not remove owned selection fixture" }
                    diagnostic("ALLDOC_SELECTION_INPUT released=true")
                }
            } catch (cleanup: Throwable) {
                val primary = primaryFailure
                if (primary == null) throw cleanup else primary.addSuppressed(cleanup)
            }
        }
    }

    private data class PdfRangeQuery(
        val number: Int,
        val page: Int,
        val start: PointF,
        val end: PointF,
        val outcome: String? = null,
    ) {
        fun describe(): String {
            val from = pdfSelectionPoint(start.x, start.y, 600, 840)
            val to = pdfSelectionPoint(end.x, end.y, 600, 840)
            return "#$number page=$page normalized=$start->$end pdf=$from->$to" +
                (outcome?.let { " result=$it" } ?: "")
        }
    }

    private fun exercise(session: DocumentSession, bitmap: Bitmap, text: app.smallthingz.alldoc.engine.PageText?,
        word: TextBox, phrase: String, rangeEndX: Float, rangeEndY: Float,
        firstEndX: Float, firstEndY: Float, horizontal: Boolean, pdfNormal: Boolean, deadline: Long,
        timer: ScheduledThreadPoolExecutor) {
        val taps = AtomicInteger()
        val queried = AtomicReference<String?>()
        val viewport = AtomicReference(ViewportState())
        launchReaderTestActivity().use { scenario ->
            lateinit var pages: NativeReaderPages
            lateinit var clipboard: ClipboardManager
            var original: ClipData? = null
            var mountedPages: NativeReaderPages? = null
            var wroteClipboard = false
            var ownedCopyText: String? = null
            var primaryFailure: Throwable? = null
            var pdfQueryNumber = 0
            var pdfStarted: PdfRangeQuery? = null
            var pdfCompleted: PdfRangeQuery? = null
            var pdfReturned: PageTextSelection? = null
            var pdfGesture: String? = null
            val sentinel = "alldoc-owned-selection-${UUID.randomUUID()}"
            fun ownsClipboard(): Boolean {
                val clip = clipboard.primaryClip ?: return false
                if (clip.itemCount != 1) return false
                val item = clip.getItemAt(0)
                if (item.uri != null || item.intent != null) return false
                val label = clip.description.label?.toString()
                val value = item.text?.toString()
                return (label == sentinel && value == sentinel) ||
                    (ownedCopyText != null && label == "Document text" && value == ownedCopyText)
            }
            fun copySelectedText(): Boolean {
                check(SystemClock.elapsedRealtime() < deadline) { "Selection deadline expired before Copy" }
                check(pages.isAttachedToWindow && pages.isShown && pages.hasWindowFocus())
                if (!wroteClipboard) {
                    original = clipboard.primaryClip
                    check(original?.let { clip -> (0 until clip.itemCount).all {
                        val item = clip.getItemAt(it)
                        item.uri == null && item.intent == null && item.text != null
                    } } != false) { "A restorable plain-text clipboard is required" }
                    clipboard.setPrimaryClip(ClipData.newPlainText(sentinel, sentinel))
                    wroteClipboard = true
                } else check(ownsClipboard()) { "Clipboard ownership changed before Copy" }
                try { return requireNotNull(nativeTestAction(pages, "Copy selected text"))() }
                finally {
                    val clip = clipboard.primaryClip
                    if (clip?.description?.label?.toString() == "Document text" && clip.itemCount == 1) {
                        val item = clip.getItemAt(0)
                        if (item.uri == null && item.intent == null) ownedCopyText = item.text?.toString()
                    }
                }
            }
            fun dragEndHandle(endX: Float, endY: Float, selectedText: String) {
                val handle = requireNotNull(handleBounds(pages))
                val location = IntArray(2)
                pages.getLocationOnScreen(location)
                val startX = handle.exactCenterX() - location[0]
                val startY = handle.exactCenterY() - location[1]
                val geometry = requireNotNull(pages.pageGeometry(0))
                val page = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                val target = geometry.itemAt(endX, endY * geometry.fullHeight)
                var fingerX = page.left + target.x
                var fingerY = page.top + target.y
                if (pdfNormal) {
                    val accepted = requireNotNull(pdfReturned)
                    assertEquals("Grab the end of the range already accepted for Copy", selectedText, accepted.text)
                    val anchor = geometry.itemAt(accepted.end.x, accepted.end.y * geometry.fullHeight)
                    // Same-page drag moves the logical endpoint by the finger displacement.
                    // The accessible touch-box center is the DOWN point, not the logical endpoint.
                    fingerX += startX - (page.left + anchor.x)
                    fingerY += startY - (page.top + anchor.y)
                    val intended = pdfSelectionPoint(endX, endY, 600, 840)
                    pdfGesture = "expectedNormalized=($endX,$endY) expectedPdf=$intended " +
                        "handle=$handle down=($startX,$startY) priorRange=${accepted.start}->${accepted.end} " +
                        "finger=($fingerX,$fingerY) pagePx=${page.width}x${page.height} priorQueryNumber=$pdfQueryNumber"
                    assertTrue("Compensated finger target must remain inside the page and viewport | $pdfGesture",
                        fingerX >= maxOf(page.left, 0) && fingerX < minOf(page.right, pages.width) &&
                            fingerY >= maxOf(page.top, 0) && fingerY < minOf(page.bottom, pages.height))
                }
                val gesture = SystemClock.uptimeMillis()
                val downHandled = dispatch(pages, gesture, gesture, MotionEvent.ACTION_DOWN, startX, startY)
                val moveHandled = dispatch(pages, gesture, gesture + 80, MotionEvent.ACTION_MOVE, fingerX, fingerY)
                val upHandled = dispatch(pages, gesture, gesture + 160, MotionEvent.ACTION_UP, fingerX, fingerY)
                if (pdfNormal) pdfGesture = "$pdfGesture dispatch=$downHandled/$moveHandled/$upHandled"
            }
            fun awaitRangeCopy(stage: String, expected: String) {
                var copyAction: Boolean? = null
                var callbackText: String? = null
                var lastStarted: PdfRangeQuery? = null
                var lastCompleted: PdfRangeQuery? = null
                fun report() = if (!pdfNormal) "" else " | pdfNormal $stage expected=${expected.quoteForSelectionTrace()} " +
                    "copyAction=$copyAction callbackText=${callbackText?.quoteForSelectionTrace()} " +
                    "gesture=[$pdfGesture] lastStarted=[${lastStarted?.describe()}] lastCompleted=[${lastCompleted?.describe()}]"
                await(scenario, deadline, ::report) {
                    val copyPresent = nativeTestAction(pages, "Copy selected text") != null
                    val actual = queried.get()
                    if (pdfNormal) {
                        copyAction = copyPresent
                        callbackText = actual
                        lastStarted = pdfStarted
                        lastCompleted = pdfCompleted
                    }
                    copyPresent && (!session.info.supportsPointSelection || actual == expected)
                }
                if (pdfNormal) diagnostic("ALLDOC_SELECTION_RANGE" + report())
            }
            try {
                scenario.onActivity { activity ->
                    clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                        allowed = { it == 751L }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                        viewport = { _, value -> viewport.set(value) }, gestureEnd = {}, zoomAnimation = { _, _ -> }, currentPage = { _, _ -> },
                        navigationSettled = {}, scrollDirection = { _, _ -> }, tap = { taps.incrementAndGet() },
                        revealControls = { false }, retryPage = { _, _ -> }, readText = null, requestPageText = { _, _ -> },
                        selectPageText = if (!session.info.supportsPointSelection) null else { _, page, start, end ->
                            coroutineScope {
                                val observed = if (pdfNormal)
                                    PdfRangeQuery(++pdfQueryNumber, page, PointF(start.x, start.y), PointF(end.x, end.y))
                                else null
                                if (observed != null) pdfStarted = observed
                                fun finished(outcome: String) {
                                    if (observed != null) pdfCompleted = observed.copy(outcome = outcome)
                                }
                                val cancellation = CancellationSignal()
                                val timeout = timer.schedule({ cancellation.cancel() },
                                    (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
                                val owner = launch(start = CoroutineStart.UNDISPATCHED) {
                                    try { awaitCancellation() } finally { cancellation.cancel() }
                                }
                                try {
                                    withContext(Dispatchers.IO) {
                                        session.selectPageText(page, start.x, start.y, end.x, end.y, cancellation)
                                    }.also { result ->
                                        queried.set(result?.text)
                                        if (observed != null) {
                                            pdfReturned = result
                                            finished(result?.let {
                                                "${it.text.quoteForSelectionTrace()} start=${it.start} end=${it.end} boxes=${it.boxes.size}"
                                            } ?: "null")
                                        }
                                    }
                                } catch (failure: Exception) {
                                    if (observed != null) finished(failure.javaClass.simpleName)
                                    throw failure
                                } finally { timeout.cancel(false); cancellation.cancel(); owner.cancel() }
                            }
                        }, visibleRegions = { _, _ -> }))
                    mountedPages = pages
                    activity.setContentView(pages)
                    pages.bind(NativeReaderPagesState(751L, 1, 0, 0f, ViewportState(), 0L,
                        mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to bitmap.height.toFloat() / bitmap.width),
                        emptyMap(), text?.let { mapOf(0 to it) } ?: emptyMap(), emptySet(), null,
                        horizontal, true, true, false, Color.WHITE, 0, 0, ReaderSelectionToolbarInsets(),
                        supportsPointSelection = session.info.supportsPointSelection))
                }
                await(scenario, deadline) { pages.pageGeometry(0) != null && pages.layoutManager?.findViewByPosition(0) != null }
                val holdMillis = ViewConfiguration.getLongPressTimeout().toLong() + 100
                check(holdMillis < deadline - SystemClock.elapsedRealtime()) { "Long press does not fit remaining case budget" }
                var down = 0L
                var x = 0f; var y = 0f
                scenario.onActivity {
                    val geometry = requireNotNull(pages.pageGeometry(0))
                    val page = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                    val point = geometry.itemAt((word.left + word.right) / 2f, (word.top + word.bottom) / 2f * geometry.fullHeight)
                    x = page.left + point.x; y = page.top + point.y
                    down = SystemClock.uptimeMillis()
                    dispatch(pages, down, down, MotionEvent.ACTION_DOWN, x, y)
                }
                Thread.sleep(holdMillis)
                scenario.onActivity { dispatch(pages, down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y) }
                await(scenario, deadline) { nativeTestAction(pages, "Copy selected text") != null &&
                    (!session.info.supportsPointSelection || queried.get() == "AllDoc") }
                scenario.onActivity {
                    assertEquals("Selection must not toggle reader controls", 0, taps.get())
                    assertTrue(copySelectedText())
                    assertEquals("AllDoc", clipboard.primaryClip?.getItemAt(0)?.coerceToText(pages.context)?.toString())
                }
                await(scenario, deadline) { handleBounds(pages) != null }
                scenario.onActivity { dragEndHandle(rangeEndX, rangeEndY, "AllDoc") }
                awaitRangeCopy("expand", phrase)
                scenario.onActivity {
                    assertTrue(copySelectedText())
                    assertEquals(phrase, clipboard.primaryClip?.getItemAt(0)?.coerceToText(pages.context)?.toString())
                }
                scenario.onActivity { dragEndHandle(firstEndX, firstEndY, phrase) }
                awaitRangeCopy("contract", "A")
                scenario.onActivity {
                    assertTrue(copySelectedText())
                    assertEquals("A", clipboard.primaryClip?.getItemAt(0)?.coerceToText(pages.context)?.toString())
                    assertTrue(requireNotNull(nativeTestAction(pages, "Clear text selection"))())
                }
                await(scenario, deadline) { nativeTestAction(pages, "Copy selected text") == null }
                scenario.onActivity { pinch(pages) }
                await(scenario, deadline) { viewport.get().zoom > 1.2f }
                val beforePan = viewport.get()
                scenario.onActivity {
                    val startX = pages.width / 2f
                    val startY = pages.height / 2f
                    val gesture = SystemClock.uptimeMillis()
                    dispatch(pages, gesture, gesture, MotionEvent.ACTION_DOWN, startX, startY)
                    for (step in 1..12) {
                        val x = startX + if (horizontal) 0f else pages.width * .2f * step / 12f
                        val y = startY + if (horizontal) pages.height * .2f * step / 12f else 0f
                        dispatch(pages, gesture, gesture + 16L * step, MotionEvent.ACTION_MOVE, x, y)
                    }
                    dispatch(pages, gesture, gesture + 220, MotionEvent.ACTION_UP,
                        startX + if (horizontal) 0f else pages.width * .2f,
                        startY + if (horizontal) pages.height * .2f else 0f)
                }
                await(scenario, deadline) { viewport.get() != beforePan }
            } catch (failure: Throwable) {
                primaryFailure = failure
                throw failure
            } finally {
                try {
                    scenario.onActivity {
                        var cleanupFailure: Throwable? = null
                        try { mountedPages?.dispose() } catch (failure: Throwable) { cleanupFailure = failure }
                        try {
                            if (wroteClipboard) {
                                check(ownsClipboard()) { "Clipboard ownership changed; foreign contents preserved" }
                                if (original != null) clipboard.setPrimaryClip(original!!)
                                else if (Build.VERSION.SDK_INT >= 28) clipboard.clearPrimaryClip()
                                diagnostic("ALLDOC_SELECTION_CLIPBOARD restored=true")
                            }
                        } catch (failure: Throwable) {
                            val prior = cleanupFailure
                            if (prior == null) cleanupFailure = failure else prior.addSuppressed(failure)
                        }
                        cleanupFailure?.let { throw it }
                    }
                } catch (cleanup: Throwable) {
                    val primary = primaryFailure
                    if (primary == null) throw cleanup else primary.addSuppressed(cleanup)
                }
            }
        }
    }

    private fun diagnostic(message: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("stream", message + "\n")
        })
    }

    private fun handleBounds(pages: NativeReaderPages, start: Boolean = false): Rect? {
        val page = pages.layoutManager?.findViewByPosition(0) ?: return null
        val node = nativeTestSelectionHandleProvider(page)?.createAccessibilityNodeInfo(if (start) 1 else 2) ?: return null
        return try {
            if (node.contentDescription?.toString() != (if (start) "Selection start handle" else "Selection end handle")) null
            else Rect().also(node::getBoundsInScreen)
        } finally { @Suppress("DEPRECATION") node.recycle() }
    }

    private fun String.quoteForSelectionTrace(): String = org.json.JSONObject.quote(take(96))

    private fun dispatch(view: NativeReaderPages, down: Long, time: Long, action: Int, x: Float, y: Float): Boolean {
        val event = MotionEvent.obtain(down, time, action, x, y, 0)
        return try { view.dispatchTouchEvent(event) } finally { event.recycle() }
    }
    private fun pinch(view: NativeReaderPages, center: PointF? = null,
        initialFraction: Float = .08f, finalFraction: Float = .22f,
        deliverOnUi: ((() -> Unit) -> Unit)? = null, afterMove: (() -> Unit)? = null): Boolean {
        var handled = true
        val down = SystemClock.uptimeMillis()
        val centerX = center?.x ?: view.width / 2f
        val centerY = center?.y ?: view.height / 2f
        fun send(action: Int, distance: Float, count: Int, time: Long) {
            fun deliver() {
                val properties = Array(count) { index -> MotionEvent.PointerProperties().apply {
                    id = index; toolType = MotionEvent.TOOL_TYPE_FINGER
                } }
                val coordinates = Array(count) { index -> MotionEvent.PointerCoords().apply {
                    x = centerX + if (index == 0) -distance else distance
                    y = centerY
                    pressure = 1f; size = 1f
                } }
                val eventTime = if (deliverOnUi == null) time else SystemClock.uptimeMillis()
                val event = MotionEvent.obtain(down, eventTime, action, count, properties, coordinates,
                    0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                try { handled = view.dispatchTouchEvent(event) && handled } finally { event.recycle() }
            }
            if (deliverOnUi == null) deliver() else deliverOnUi(::deliver)
        }
        val initial = view.width * initialFraction
        val expansion = view.width * (finalFraction - initialFraction)
        send(MotionEvent.ACTION_DOWN, initial, 1, down)
        send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), initial, 2, down + 1)
        for (step in 1..16) {
            send(MotionEvent.ACTION_MOVE, initial + expansion * step / 16f, 2, down + step * 16L)
            afterMove?.invoke()
        }
        send(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), initial + expansion, 2, down + 280)
        send(MotionEvent.ACTION_UP, initial + expansion, 1, down + 296)
        return handled
    }
    private fun await(scenario: ActivityScenario<ReaderTestActivity>, caseDeadline: Long,
        timeoutDetail: () -> String = { "" }, ready: () -> Boolean) {
        val deadline = minOf(caseDeadline, SystemClock.elapsedRealtime() + 20_000)
        fun checkDeadline() {
            if (SystemClock.elapsedRealtime() >= deadline)
                throw AssertionError("Timed out waiting for document selection" + timeoutDetail())
        }
        while (true) {
            checkDeadline()
            var value = false
            scenario.onActivity { value = ready() }
            checkDeadline()
            if (value) return
            Thread.sleep(25)
        }
    }
    private fun enclosure(boxes: List<TextBox>): TextBox {
        assertTrue(boxes.isNotEmpty())
        assertTrue(boxes.all { it.left.isFinite() && it.top.isFinite() && it.right.isFinite() && it.bottom.isFinite() &&
            it.left >= 0f && it.top >= 0f && it.right <= 1f && it.bottom <= 1f && it.right > it.left && it.bottom > it.top })
        return TextBox(0, 1, boxes.minOf { it.left }, boxes.minOf { it.top }, boxes.maxOf { it.right }, boxes.maxOf { it.bottom })
    }
    private fun assertInk(bitmap: Bitmap, box: TextBox) {
        val left = floor(box.left * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
        val top = floor(box.top * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
        val right = ceil(box.right * bitmap.width).toInt().coerceIn(left + 1, bitmap.width)
        val bottom = ceil(box.bottom * bitmap.height).toInt().coerceIn(top + 1, bitmap.height)
        var ink = 0
        for (y in top until bottom) for (x in left until right) {
            val pixel = bitmap.getPixel(x, y)
            if (Color.alpha(pixel) > 128 && minOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel)) < 180) ink++
        }
        assertTrue("Text geometry must enclose rendered glyphs", ink > 2)
    }
    private fun pdfPaint() = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 24f }
    private fun writePdf(file: File, phrase: String) {
        val pdf = PdfDocument()
        try {
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(600, 840, 0).create())
            page.canvas.drawColor(Color.WHITE)
            page.canvas.drawText(phrase, 36f, 100f, pdfPaint())
            page.canvas.drawText("Excluded neighbor marker", 36f, 145f, pdfPaint())
            pdf.finishPage(page)
            file.outputStream().use(pdf::writeTo)
        } finally { pdf.close() }
    }
}

/** The clip's shape is evidence about this readback, never authority to restore it. */
internal fun nativeTestRangeCopyReadback(accepted: Boolean, clip: ClipData?, sentinel: String,
    writtenAt: Long, expected: String, fixtureText: String? = null): JSONObject {
    val description = clip?.description
    val item = clip?.takeIf { it.itemCount == 1 }?.getItemAt(0)
    val plain = description?.mimeTypeCount == 1 && description.getMimeType(0) == "text/plain" &&
        item != null && item.uri == null && item.intent == null && item.htmlText == null
    val label = description?.label?.toString()
    val documentText = if (plain && label == "Document text") item?.text?.toString() else null
    val kind = when {
        clip == null -> "missingOrUnreadable"
        plain && label == sentinel && item?.text?.toString() == sentinel -> "sentinel"
        documentText != null -> "documentPlainTextShape"
        else -> "other"
    }
    val timestampRelation = description?.timestamp?.compareTo(writtenAt)
    val receipt = JSONObject().put("actionAccepted", accepted).put("clipKind", kind)
        .put("timestampRelation", timestampRelation ?: JSONObject.NULL).put("exactText", documentText == expected)
    // Offsets only. Even a fixture substring is a description of the observed value, not its writer.
    if (fixtureText != null && !documentText.isNullOrEmpty() && documentText.length <= fixtureText.length) {
        val first = fixtureText.indexOf(documentText)
        if (first >= 0 && first == fixtureText.lastIndexOf(documentText))
            receipt.put("fixtureStart", first).put("fixtureEndExclusive", first + documentText.length)
    }
    return receipt
}

internal fun nativeTestSameRestorableClip(original: ClipData?, current: ClipData?): Boolean {
    if (original == null || current == null) return original === current
    return original.itemCount == current.itemCount &&
        original.description.label?.toString() == current.description.label?.toString() &&
        original.description.mimeTypeCount == current.description.mimeTypeCount &&
        (0 until current.description.mimeTypeCount).all {
            original.description.getMimeType(it) == current.description.getMimeType(it)
        } &&
        (0 until current.itemCount).all { index ->
            val item = current.getItemAt(index)
            val before = original.getItemAt(index)
            item.uri == null && item.intent == null &&
                item.htmlText == before.htmlText && item.text?.toString() == before.text?.toString()
        }
}

/** Focus and readback checks for the shared range Copy cleanup. */
internal class NativeTestRangeClipboard(
    private val focusedWindowToken: () -> Any?,
    private val readClip: () -> ClipData?,
    private val hasClip: () -> Boolean,
    private val writeClip: (ClipData?) -> Unit,
) {
    private val originalWindowToken = checkNotNull(focusedWindowToken()) { "Range clipboard window is not focused" }

    fun checkFocused() {
        check(focusedWindowToken() == originalWindowToken) { "Range clipboard window lost focus or changed" }
    }

    fun restore(original: ClipData?, ownsWrite: (ClipData) -> Boolean, hasInvocationMark: (ClipData) -> Boolean,
        assertOwner: () -> Unit, onRestored: () -> Unit, primaryFailure: Throwable?) {
        try {
            assertOwner()
            checkFocused()
            val current = readClip()
            check(current != null && ownsWrite(current)) {
                "Clipboard ownership changed; current contents preserved"
            }
            checkFocused()
            writeClip(original)
            checkFocused()
            val readback = readClip()
            // A matching clip still marked by this invocation is stale, even with a new timestamp.
            check(nativeTestSameRestorableClip(original, readback) &&
                (if (readback == null) !hasClip() else !hasInvocationMark(readback))) {
                "Clipboard restoration readback differs"
            }
            checkFocused()
            onRestored()
        } catch (cleanup: Throwable) {
            if (primaryFailure == null) throw cleanup
            if (primaryFailure !== cleanup) primaryFailure.addSuppressed(cleanup)
        }
    }
}

/** Optional visible-toolbar action shares the same sentinel, ownership and restoration guard. */
internal fun nativeTestCopyCrossElement(pages: NativeReaderPages, expected: String, onRestored: () -> Unit,
    onSentinelWritten: (ClipData?) -> Unit = {}, onExactCopy: () -> Unit = {}, afterCopyAction: () -> Unit = {},
    copyAction: (() -> Boolean)? = null, assertOwner: () -> Unit) {
    assertOwner()
    val root = pages.rootView
    val clipboard = requireNotNull(pages.context.getSystemService(ClipboardManager::class.java))
    val rangeClipboard = NativeTestRangeClipboard(
        focusedWindowToken = {
            pages.windowToken?.takeIf { token ->
                pages.isAttachedToWindow && pages.rootView === root &&
                    root.windowToken == token && root.hasWindowFocus()
            }
        },
        readClip = { clipboard.primaryClip },
        hasClip = clipboard::hasPrimaryClip,
        writeClip = { if (it == null) clipboard.clearPrimaryClip() else clipboard.setPrimaryClip(it) },
    )
    val original = clipboard.primaryClip
    check(original != null || !clipboard.hasPrimaryClip()) { "The original clipboard could not be read safely" }
    check(original?.let { clip -> (0 until clip.itemCount).all {
        val item = clip.getItemAt(it)
        item.uri == null && item.intent == null && item.text != null
    } } != false) { "A restorable plain-text clipboard is required" }
    val action = copyAction ?: requireNotNull(nativeTestAction(pages, "Copy selected text"))
    val sentinel = "alldoc-cross-element-${UUID.randomUUID()}"
    val sentinelMarker = UUID.randomUUID().toString()
    val copyMarker = UUID.randomUUID().toString()
    fun marked(clip: ClipData?, marker: String) =
        clip?.description?.extras?.getString(NATIVE_READER_COPY_TEST_MARKER) == marker
    fun matches(clip: ClipData?, label: String, text: String): Boolean {
        if (clip == null || clip.itemCount != 1) return false
        val item = clip.getItemAt(0)
        return clip.description.label?.toString() == label &&
            clip.description.mimeTypeCount == 1 && clip.description.getMimeType(0) == "text/plain" &&
            item.uri == null && item.intent == null && item.htmlText == null && item.text?.toString() == text
    }
    var attemptedSentinel = false
    var sentinelTime: Long? = null
    var resultTime: Long? = null
    var primaryFailure: Throwable? = null
    try {
        assertOwner()
        rangeClipboard.checkFocused()
        val prior = clipboard.primaryClip
        check(nativeTestSameRestorableClip(original, prior) &&
            original?.description?.timestamp == prior?.description?.timestamp &&
            (prior != null || !clipboard.hasPrimaryClip())) { "Clipboard changed before the range test's first write" }
        val sentinelClip = ClipData.newPlainText(sentinel, sentinel).apply {
            description.extras = PersistableBundle().apply { putString(NATIVE_READER_COPY_TEST_MARKER, sentinelMarker) }
        }
        rangeClipboard.checkFocused()
        attemptedSentinel = true
        clipboard.setPrimaryClip(sentinelClip)
        onSentinelWritten(original)
        assertOwner()
        rangeClipboard.checkFocused()
        val marker = requireNotNull(clipboard.primaryClip)
        check(marked(marker, sentinelMarker) && matches(marker, sentinel, sentinel)) { "Clipboard changed before Copy" }
        val writtenAt = marker.description.timestamp
        sentinelTime = writtenAt
        rangeClipboard.checkFocused()
        val copied = pages.withSelectionCopyMarkerForTest(copyMarker) { action().also { afterCopyAction() } }
        val result = clipboard.primaryClip
        val observedResultTime = result?.takeIf { marked(it, copyMarker) }?.description?.timestamp
        resultTime = observedResultTime
        if (!copied || observedResultTime == null || observedResultTime < writtenAt ||
            !matches(result, "Document text", expected))
            fail("Copy must produce the exact authored range in a new plain-text clip: " +
                nativeTestRangeCopyReadback(copied, result, sentinel, writtenAt, expected))
        rangeClipboard.checkFocused()
        onExactCopy()
    } catch (failure: Throwable) {
        primaryFailure = failure
        throw failure
    } finally {
        if (attemptedSentinel) rangeClipboard.restore(original, ownsWrite = { current ->
            val timestamp = current.description.timestamp
            // A write may have reached Android before an exception prevented its first readback.
            val ownSentinel = marked(current, sentinelMarker) && (sentinelTime == null || timestamp == sentinelTime)
            val ownResult = marked(current, copyMarker) && (resultTime == null || timestamp == resultTime)
            ownSentinel || ownResult
        }, hasInvocationMark = { marked(it, sentinelMarker) || marked(it, copyMarker) },
            assertOwner = assertOwner, onRestored = onRestored, primaryFailure = primaryFailure)
    }
}
