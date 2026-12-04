package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.MotionEvent
import android.view.InputDevice
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.descendants
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.engine.PageTextSelection
import app.smallthingz.alldoc.engine.PdfReaderBase
import app.smallthingz.alldoc.engine.PdfReaderDisplay
import app.smallthingz.alldoc.engine.PdfReaderDisplayOwner
import app.smallthingz.alldoc.engine.PdfReaderSource
import app.smallthingz.alldoc.engine.PdfSession
import app.smallthingz.alldoc.engine.WordSemanticReaderTest
import app.smallthingz.alldoc.pdf.PdfBackend
import app.smallthingz.alldoc.pdf.PdfDocument
import app.smallthingz.alldoc.pdf.withPdfReaderWorkerUnavailable
import app.smallthingz.alldoc.render.OfficeReaderFormat
import app.smallthingz.alldoc.sources.PreparedDocument
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppAppearanceStore
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeMaterialButtonView
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/** Real reader publications and owned window pixels; no manually installed base/detail or palette. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class DarkSemanticDetailWindowTest {
    private val original = ThemeSettings(ReadingMode.ORIGINAL, paper = false, tint = false)
    private val dark = original.copy(mode = ReadingMode.ADAPTIVE)
    private val app = AppAppearance(AppTheme.DARK, paper = false, tint = false)
    private val fit = ViewportState()

    @Test(timeout = 120_000)
    fun semanticPdfDrawnDetailsPreserveImagesAndCopyAcrossDarkZoom() {
        // Legacy has no point-selection contract. A capability skip is not PDF evidence.
        assumeTrue("PDF text selection requires platform API 35 or S extension >= 13",
            PdfBackend.current() != PdfBackend.LEGACY)
        runWindow(Format.PDF)
    }

    @Test(timeout = 120_000)
    fun adaptivePdfTouchZoomVisibleSelectionCopiesExactTextWithoutRecoloringImage() {
        assumeTrue("PDF text selection requires platform API 35 or S extension >= 13",
            PdfBackend.current() != PdfBackend.LEGACY)
        runWindow(Format.PDF, visiblePdfSelection = true)
    }

    @Test(timeout = 60_000)
    fun transientPdfDerivativeFailureKeepsAuthoredZoomUntilPageRetry() = runWindow(Format.PDF, recoverPdf = true)

    @Test(timeout = 120_000)
    fun opaqueWordOriginalDarkAndDetailTransitionsKeepImageAndInk() = runWindow(Format.WORD)

    @Test(timeout = 120_000)
    fun epubAuthoredPictureKeepsExactColorsInDarkAtFitAndTwoTimes() = runWindow(Format.EPUB)

    @Test(timeout = 120_000)
    fun rtfAuthoredPictureKeepsExactColorsInDarkAtFitAndTwoTimes() = runWindow(Format.RTF)

    @Test(timeout = 120_000)
    fun epubBaselineJpegKeepsDecodedRgbInDarkAtFitAndTwoTimes() = runWindow(Format.EPUB_JPEG)

    @Test(timeout = 120_000)
    fun rtfBaselineJpegKeepsDecodedRgbInDarkAtFitAndTwoTimes() = runWindow(Format.RTF_JPEG)

    private enum class Format(val fileName: String, val mime: String, val expectedSha: String?) {
        PDF("mixed.pdf", "application/pdf", PDF_SHA),
        WORD("opaque-picture.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", null),
        EPUB("office-guide.epub", "application/epub+zip", "9647e99b4c117d8eba5b8256ced2df9367e0390c37f82dc5d61d4b09243bf424"),
        RTF("office-guide.rtf", "application/rtf", "69cfe8f4fc84818f39ec258e01a0509f7031b42a6cc8e3fc1232f28146df79eb"),
        EPUB_JPEG("office-guide-jpeg.epub", "application/epub+zip", "ec8523fcd7165c163d645189a8182d23bb3c287f4207796b757a1ae81b7c2a8a"),
        RTF_JPEG("office-guide-jpeg.rtf", "application/rtf", "26a2ad590e864ebc58e02169abc3b4b714881b4bc6ec11cf6f5e1846d145fbf0");

        val isJpeg get() = this == EPUB_JPEG || this == RTF_JPEG
        val reflowPicture get() = this == EPUB || this == RTF || isJpeg
        val documentFormat get() = when (this) { WORD -> "DOCX"; EPUB_JPEG -> "EPUB"; RTF_JPEG -> "RTF"; else -> name }
    }

    private data class Probe(val name: String, val x: Float, val y: Float,
        val light: Int, val dark: Int, val solid: RectF, val fitRadius: Int = 2)
    private data class Patch(val probe: Probe, val bounds: Rect)
    private data class Frame(val pages: NativeReaderPages, val child: View, val bounds: Rect,
        val geometry: NativePageGeometry, val base: ReaderPageImage, val baseGeneration: Int,
        val detail: ReaderPageDetail?, val detailGeneration: Int?, val publication: Long,
        val patches: List<Patch>)

    private fun runWindow(format: Format, recoverPdf: Boolean = false, visiblePdfSelection: Boolean = false) {
        val pdf = format == Format.PDF
        require(!recoverPdf || pdf)
        require(!visiblePdfSelection || pdf && !recoverPdf)
        val baseFault = if (recoverPdf) PdfBaseFault() else null
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val nonce = InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce")
            ?: UUID.randomUUID().toString().replace("-", "")
        require(nonce.matches(Regex("[0-9a-f]{32}"))) { "Use a fresh 32-lowercase-hex evidence nonce" }
        val directory = File(instrumentation.targetContext.cacheDir,
            "dark-detail-window-${format.name.lowercase(java.util.Locale.ROOT)}-$nonce")
        check(directory.mkdir()) { "Evidence directory must be fresh" }
        val phases = JSONArray()
        val report = JSONObject().put("schema", 1).put("nonce", nonce).put("status", "failed")
            .put("format", format.documentFormat).put("phases", phases)
            .put("scope", when {
                visiblePdfSelection -> "owned PDF touch-created 2x pose, live visible selection/grips/Copy, fixed authored-color/ink probes; no continuous-motion or detail/performance claim"
                recoverPdf -> "owned-window authored fallback at fit and zoom, then semantic pixels after page Retry"
                format == Format.WORD -> "opaque Word authored image/ink at fit and forced detail, then owned touch-created 2x visible native selection/live Copy; no continuous-motion or performance claim"
                format.reflowPicture -> "authored picture at Original fit, Dark fit and settled Dark 2x"
                else -> "settled owned-window frames only; real semantic base and drawn detail; no continuous-transition or performance qualification"
            })
        val deadline = SystemClock.uptimeMillis() + if (recoverPdf) 45_000 else 110_000
        var failure: Throwable? = null
        try {
            ReaderPersistenceTest().Fixture().use { fixture ->
                val source = File(fixture.context.filesDir, format.fileName)
                when (format) {
                    Format.WORD -> WordSemanticReaderTest().writeOpaquePictureWindowFixture(source)
                    Format.PDF, Format.EPUB, Format.RTF, Format.EPUB_JPEG, Format.RTF_JPEG -> {
                        val folder = if (pdf) "pdf-reader" else "reflow-picture"
                        instrumentation.context.assets.open("$folder/${format.fileName}").use { source.writeBytes(it.readBytes()) }
                    }
                }
                val sourceHash = sha(source)
                format.expectedSha?.let { assertEquals("Exact authored fixture", it, sourceHash) }
                report.put("sourceSha256Before", sourceHash).put("sourceBytes", source.length())
                fixture.store.saveCopySettings(CopySettings(enabled = false))
                AppAppearanceStore(fixture.context).writeAppearance(app)
                fixture.launch(width = 0)
                fixture.act { it.setAppearance(original) }
                fixture.stateBarrier()
                val reader = fixture.reader
                checkOwnedPdfWindowFixtureAdmission()
                var sourceFailure: Throwable? = null
                try {
                    launchReaderTestActivity().use mountedWindow@ { scenario ->
                        var route: NativeReaderDocumentRoute? = null
                        var binding: Job? = null
                        var mountedFailure: Throwable? = null
                        try {
                            scenario.onActivity { activity ->
                                activity.verifyTestDisplay()
                                val mounted = NativeReaderDocumentRoute(activity, reader, {}, {}, {})
                                route = mounted
                                activity.setContentView(mounted.view)
                                binding = activity.lifecycleScope.launch { reader.changes.collect { mounted.bind(true) } }
                                mounted.bind(true)
                                val uri = Uri.fromFile(source)
                                if (baseFault == null) reader.open(uri, mimeHint = format.mime)
                                else reader.openPreparedDocument(uri) { _, signal ->
                                    // withContext may discard its result when admission is cancelled.
                                    // Keep ownership here until the model's opener actually receives it.
                                    var prepared: PreparedDocument? = null
                                    var openingFailure: Throwable? = null
                                    try {
                                        withContext(Dispatchers.IO) {
                                            PdfDocument.configure(instrumentation.targetContext)
                                            val document = PdfDocument.openSnapshot(
                                                ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY),
                                                source.name, null, signal, source)
                                            try {
                                                val session = PdfSession(document, source.name, emptyList())
                                                prepared = PreparedDocument(sourceHash, source.length(), source.name, format.mime,
                                                    baseFault.wrap(session, File(directory, "missing-launcher")), uri, null)
                                            } catch (failure: Throwable) {
                                                try { document.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                                                throw failure
                                            }
                                        }
                                        requireNotNull(prepared).also { prepared = null }
                                    } catch (failure: Throwable) {
                                        openingFailure = failure
                                        throw failure
                                    } finally {
                                        prepared?.let { abandoned ->
                                            try { withContext(NonCancellable + Dispatchers.IO) { abandoned.close() } }
                                            catch (cleanup: Throwable) { openingFailure?.addSuppressed(cleanup) ?: throw cleanup }
                                        }
                                    }
                                }
                            }
                            val root = requireNotNull(route).view as ViewGroup
                            await(scenario, deadline, "source admission") {
                                assertNull(reader.error)
                                reader.readerVisible && !reader.loading && reader.documentHash == sourceHash
                            }
                            var epoch = 0L
                            scenario.onActivity {
                                epoch = reader.documentId
                                if (format.reflowPicture) {
                                    assertEquals(format.documentFormat, reader.info?.format)
                                    assertEquals(format.mime, reader.info?.mimeType)
                                } else assertEquals(1, reader.info?.pageCount)
                                reader.setTextMode(false, epoch)
                                reader.setHorizontalPages(false, epoch)
                                reader.setAppearance(original, epoch)
                                if (baseFault != null) reader.setHideMargins(false, epoch)
                            }
                            await(scenario, deadline, "original base") {
                                reader.pageImages[0]?.bitmap?.isRecycled == false && !reader.pageLoading
                            }
                            if (format.reflowPicture) {
                                reflowPicture(scenario, root, reader, epoch, sourceHash, format, report, phases, directory, deadline)
                                return@mountedWindow
                            }
                            lateinit var probes: List<Probe>
                            if (!pdf) await(scenario, deadline, "owned Original source reference") { activity ->
                                root.rootView === activity.window.decorView && root.isAttachedToWindow &&
                                    root.isShown && root.hasWindowFocus() && reader.effectiveSettings == original &&
                                    reader.viewport == fit && !reader.pageLoading &&
                                    reader.pageImages[0]?.bitmap?.isRecycled == false
                            }
                            scenario.onActivity { activity ->
                                probes = if (pdf) pdfProbes() else {
                                    val base = requireNotNull(reader.pageImages[0])
                                    recordWordOriginalReference(activity, root, reader, epoch, sourceHash,
                                        base, report, directory)
                                    wordProbes(base.bitmap, report)
                                }
                            }
                            if (visiblePdfSelection) {
                                visibleReaderCopy(scenario, root, reader, epoch, sourceHash, report, phases, directory, deadline)
                                return@mountedWindow
                            }
                            if (baseFault != null) {
                                verifyPdfRecovery(scenario, root, reader, epoch, sourceHash,
                                    baseFault, probes, phases, directory, deadline)
                                return@mountedWindow
                            }
                            val fitProbes = probes
                            val before = capture(scenario, root, reader, epoch, sourceHash, format, original, fit,
                                "original-fit", fitProbes, false, phases, directory, deadline)
                            val selected = if (pdf) selectFirst(reader, epoch) else null
                            scenario.onActivity { reader.setAppearance(dark, epoch) }
                            val adapted = capture(scenario, root, reader, epoch, sourceHash, format, dark, fit,
                                "dark-fit", fitProbes, false, phases, directory, deadline)
                            assertNotSame("Dark must publish new pixels", before.base.bitmap, adapted.base.bitmap)
                            // Full-page requests cap at 4096; force at least 1.5 drawn pixels per
                            // possible full-raster pixel using the measured fit geometry, not a guessed 2x.
                            val zoom = max(2f, ceil(6144f / adapted.geometry.scale))
                            assertTrue("Fixture viewport cannot reach a deterministic detail within ordinary zoom bounds",
                                zoom <= ViewportState.MAX_ZOOM)
                            report.put("detailZoom", zoom).put("fitScale", adapted.geometry.scale)
                            val groups = if (pdf) listOf(
                                listOf(probes[0], probes[4]), listOf(probes[1], probes[5]),
                                listOf(probes[2], probes[6]), listOf(probes[3], probes[7]),
                                listOf(probes[8], probes[9]))
                            else listOf(probes.take(3), probes.drop(3))
                            for ((index, group) in groups.withIndex()) {
                                val pose = ViewportState(zoom = zoom,
                                    centerX = (group.minOf { it.x } + group.maxOf { it.x }) / 2,
                                    centerY = (group.minOf { it.y } + group.maxOf { it.y }) / 2)
                                scenario.onActivity { reader.updateViewport(pose, epoch) }
                                placeNormal(scenario, root, reader, epoch, sourceHash, pose, deadline)
                                capture(scenario, root, reader, epoch, sourceHash, format, dark, pose,
                                    "dark-detail-$index", group, true, phases, directory, deadline)
                            }
                            if (pdf) {
                                val measured = requireNotNull(selected)
                                assertEquals(measured, selectFirst(reader, epoch))
                                val x = (measured.boxes.minOf { it.left } + measured.boxes.maxOf { it.right }) / 2
                                val y = (measured.boxes.minOf { it.top } + measured.boxes.maxOf { it.bottom }) / 2
                                val pose = ViewportState(zoom = zoom, centerX = x, centerY = y)
                                scenario.onActivity { reader.updateViewport(pose, epoch) }
                                placeNormal(scenario, root, reader, epoch, sourceHash, pose, deadline)
                                val frame = capture(scenario, root, reader, epoch, sourceHash, format, dark, pose,
                                    "dark-copy-detail", emptyList(), true, phases, directory, deadline)
                                copyFirst(scenario, root, reader, epoch, sourceHash, pose, frame.pages,
                                    PointF(x, y), deadline, report)
                                assertEquals("Copy must not change native selection geometry", measured, selectFirst(reader, epoch))
                                capture(scenario, root, reader, epoch, sourceHash, format, dark, pose,
                                    "dark-after-copy", emptyList(), true, phases, directory, deadline)
                            }
                            scenario.onActivity { reader.updateViewport(fit, epoch) }
                            placeNormal(scenario, root, reader, epoch, sourceHash, fit, deadline)
                            capture(scenario, root, reader, epoch, sourceHash, format, dark, fit,
                                "dark-fit-return", fitProbes, false, phases, directory, deadline)
                            scenario.onActivity { reader.setAppearance(original, epoch) }
                            val restored = capture(scenario, root, reader, epoch, sourceHash, format, original, fit,
                                "original-return", fitProbes, false, phases, directory, deadline)
                            assertNotSame("Original must retire dark pixels", adapted.base.bitmap, restored.base.bitmap)
                            scenario.onActivity { assertNull("No zoom detail may survive the fit return", reader.pageDetails[0]) }
                            if (format == Format.WORD) {
                                // Extend the existing mixed-picture regression, not the plain Word selection case.
                                // Its forced-detail/image oracles above remain intact; this adds real visible Copy.
                                visibleReaderCopy(scenario, root, reader, epoch, sourceHash, report, phases,
                                    directory, deadline, format = Format.WORD, authoredWordProbes = fitProbes)
                                scenario.onActivity { reader.updateViewport(fit, epoch); reader.setAppearance(original, epoch) }
                                placeNormal(scenario, root, reader, epoch, sourceHash, fit, deadline)
                                capture(scenario, root, reader, epoch, sourceHash, format, original, fit,
                                    "word-copy-original-return", fitProbes, false, phases, directory, deadline)
                                scenario.onActivity { assertNull("No Copy detail may survive the Word fit return", reader.pageDetails[0]) }
                            }
                        } catch (error: Throwable) {
                            mountedFailure = error; throw error
                        } finally {
                            try { scenario.onActivity { binding?.cancel(); route?.dispose() } }
                            catch (cleanup: Throwable) { mountedFailure?.addSuppressed(cleanup) ?: throw cleanup }
                        }
                    }
                } catch (error: Throwable) {
                    sourceFailure = error; throw error
                } finally {
                    try {
                        report.put("sourceSha256After", sha(source))
                        assertEquals("Source bytes changed", sourceHash, sha(source))
                        assertFalse("Persistent Copy setting changed", fixture.store.copySettings().enabled)
                    } catch (cleanup: Throwable) { sourceFailure?.addSuppressed(cleanup) ?: throw cleanup }
                }
            }
            report.put("status", "passed")
        } catch (error: Throwable) {
            failure = error; report.put("error", error.toString()); throw error
        } finally {
            try {
                val file = File(directory, "report.json")
                check(file.createNewFile())
                file.writeText(report.toString(2))
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("stream", "ALLDOC_DARK_DETAIL_WINDOW " + JSONObject()
                        .put("path", "cache/${directory.name}/report.json").put("sha256", sha(file))
                        .put("bytes", file.length()).put("status", report.getString("status")))
                })
            } catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
        }
    }

    /** Visible native selection/Copy with the existing PDF or opaque-Word authored probes. */
    private fun visibleReaderCopy(scenario: ActivityScenario<ReaderTestActivity>, root: ViewGroup,
        reader: ReaderModel, epoch: Long, hash: String, report: JSONObject, phases: JSONArray,
        directory: File, deadline: Long, format: Format = Format.PDF,
        authoredWordProbes: List<Probe>? = null) {
        require(format == Format.PDF || format == Format.WORD)
        // The opaque Word fixture starts with this literal; never derive expected clipboard text from a receipt.
        val expected = if (format == Format.WORD) "MMMM" else "First"
        val evidence = JSONObject().put("status", "failed").put("expected", expected)
            .put("authoredUtf16Start", 0).put("authoredUtf16End", expected.length)
            .put("format", format.documentFormat)
            .put("zoomInput", "ordinary owned double tap; no viewport assignment")
        report.put("visibleSelectionCopy", evidence)
        val allProbes = if (format == Format.PDF) pdfProbes() else requireNotNull(authoredWordProbes)
        // PDF probes remain fixed authored coordinates. Word reuses its existing Original image/rim/paper probes;
        // glyph-ink is inside the selected word, so its pixels are checked by the selection-interior oracle.
        val ink = DocumentColors.palette(dark).foreground
        val probes = if (format == Format.PDF) listOf(allProbes[0], allProbes[2], allProbes[4], allProbes[6],
            Probe("unselected-stroke", 32f / 128, 96f / 128, Color.BLACK, ink,
                RectF(31f / 128, 95.35f / 128, 33f / 128, 96.65f / 128)),
            Probe("unselected-stroke-paper", 32f / 128, 94f / 128, Color.WHITE, Color.BLACK,
                RectF(31f / 128, 93.35f / 128, 33f / 128, 94.65f / 128))) else allProbes.filter { it.name in setOf("image-green", "authored-white-rim", "outside-image-paper") }
        evidence.put("fixedProbeNames", JSONArray(probes.map { it.name }))
        val originalFrame = capture(scenario, root, reader, epoch, hash, format, original, fit,
            "visible-original-fit", allProbes, false, phases, directory, deadline)
        fun authoredSelection() = if (format == Format.PDF) selectFirst(reader, epoch)
            else selectOpaqueWord(reader, epoch, allProbes.single { it.name == "glyph-ink" })
        val measured = authoredSelection()
        assertEquals(expected, measured.text)
        assertTrue(measured.boxes.isNotEmpty())
        scenario.onActivity { reader.setAppearance(dark, epoch) }
        val darkFrame = capture(scenario, root, reader, epoch, hash, format, dark, fit,
            "visible-dark-fit", allProbes, false, phases, directory, deadline)
        assertNotSame(originalFrame.base.bitmap, darkFrame.base.bitmap)
        val pages = darkFrame.pages
        fun bounds(view: View): Rect {
            val at = IntArray(2).also(view::getLocationInWindow)
            return Rect(at[0], at[1], at[0] + view.width, at[1] + view.height)
        }
        fun clipped(view: View): Rect {
            val at = IntArray(2).also(view::getLocationInWindow)
            return Rect().also { check(view.getLocalVisibleRect(it)) }.apply {
                offset(at[0] - view.scrollX, at[1] - view.scrollY)
            }
        }
        fun mapped(frame: Frame, box: RectF): Rect {
            val at = IntArray(2).also(frame.child::getLocationInWindow)
            val a = frame.geometry.itemAt(box.left, box.top * frame.geometry.fullHeight)
            val b = frame.geometry.itemAt(box.right, box.bottom * frame.geometry.fullHeight)
            return Rect(kotlin.math.floor(at[0] + a.x).toInt(), kotlin.math.floor(at[1] + a.y).toInt(),
                ceil(at[0] + b.x).toInt(), ceil(at[1] + b.y).toInt())
        }
        val wordSource = RectF(measured.boxes.minOf { it.left }, measured.boxes.minOf { it.top },
            measured.boxes.maxOf { it.right }, measured.boxes.maxOf { it.bottom })
        fun word(frame: Frame) = mapped(frame, wordSource)
        fun interior(frame: Frame) = word(frame).apply { inset(width() / 4, height() / 4); check(!isEmpty) }
        fun safe(): Rect {
            val result = clipped(pages)
            check(result.intersect(clipped(root)))
            val chrome = root.descendants.filterIsInstance<NativeDocumentChrome>().single { it.isShown }
            val top = readerChromeBar(chrome, android.view.Gravity.TOP)
            val bottom = readerChromeBar(chrome, android.view.Gravity.BOTTOM)
            if (top.isShown) result.top = maxOf(result.top, bounds(top).bottom)
            if (bottom.isShown) result.bottom = minOf(result.bottom, bounds(bottom).top)
            result.inset(2, 2)
            check(!result.isEmpty)
            return result
        }
        var originalClip: android.content.ClipData? = null
        var pivotX = 0f; var pivotY = 0f
        scenario.onActivity { activity ->
            owner(activity, root, reader, epoch, hash)
            val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
            originalClip = clipboard.primaryClip
            check(originalClip != null || !clipboard.hasPrimaryClip())
            check(originalClip?.let { clip -> (0 until clip.itemCount).all {
                val item = clip.getItemAt(it); item.uri == null && item.intent == null && item.text != null
            } } != false) { "Restorable plain-text clipboard required" }
            val target = word(darkFrame)
            // Fixed pre-baseline reserve for grip/hit geometry; admission below checks actual raw bounds.
            val reserve = pages.context.readerDp(32)
            target.inset(-reserve / 2, -reserve / 2)
            probes.forEach { target.union(mapped(darkFrame, RectF(it.x - .004f, it.y - .004f,
                it.x + .004f, it.y + .004f))) }
            val exposed = safe(); val touch = clipped(darkFrame.child)
            check(touch.intersect(exposed))
            fun pivot(lo: Int, hi: Int, low: Int, high: Int, touchLow: Int, touchHigh: Int): Float {
                val a = maxOf(touchLow + 1, 2 * hi - high)
                val b = minOf(touchHigh - 1, 2 * lo - low)
                check(a <= b) { "No predetermined 2x pose exposes the fixed word/image/ink probes" }
                return (a + b) / 2f
            }
            val x = pivot(target.left, target.right, exposed.left, exposed.right, touch.left, touch.right)
            val y = pivot(target.top, target.bottom, exposed.top, exposed.bottom, touch.top, touch.bottom)
            val pageBounds = bounds(pages); pivotX = x - pageBounds.left; pivotY = y - pageBounds.top
            evidence.put("preBaselinePose", JSONObject().put("scope", "fixed probes, one measured double-tap pivot; no search or post-capture repair")
                .put("fitWitnessBounds", target.toShortString()).put("safeBounds", exposed.toShortString())
                .put("pivotInWindow", JSONArray(listOf(x.toDouble(), y.toDouble()))).put("gripReservePxAt2x", reserve))
        }
        var down = 0L; var pressed = false
        fun event(action: Int, x: Float, y: Float) {
            val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            try { check(pages.dispatchTouchEvent(e)) } finally { e.recycle() }
        }
        var motionFailure: Throwable? = null
        try {
            repeat(2) { index ->
                if (index != 0) {
                    SystemClock.sleep(80)
                    check(SystemClock.uptimeMillis() - down < ViewConfiguration.getDoubleTapTimeout())
                }
                scenario.onActivity { activity ->
                    owner(activity, root, reader, epoch, hash)
                    check(!pages.hasActiveSelection(epoch))
                    down = SystemClock.uptimeMillis(); pressed = true
                    event(MotionEvent.ACTION_DOWN, pivotX, pivotY)
                    event(MotionEvent.ACTION_UP, pivotX, pivotY); pressed = false
                }
            }
        } catch (failure: Throwable) { motionFailure = failure; throw failure }
        finally { if (pressed) try { scenario.onActivity { event(MotionEvent.ACTION_CANCEL, pivotX, pivotY) } }
            catch (cleanup: Throwable) { motionFailure?.addSuppressed(cleanup) ?: throw cleanup } }
        var pose = fit
        await(scenario, deadline, "Touch-created 2x ${format.documentFormat} pose") {
            (reader.viewport.zoom == 2f && !reader.pageLoading && !pages.isComputingLayout && pages.scrollState == 0)
                .also { if (it) pose = reader.viewport }
        }
        var baseline: Frame? = null
        var outsidePixels: List<IntArray>? = null
        var selectedPixels: IntArray? = null
        var capturedInterior: Rect? = null
        fun pixels(bitmap: Bitmap, frame: Frame, rect: Rect): IntArray {
            check(!rect.isEmpty && frame.bounds.contains(rect))
            return IntArray(rect.width() * rect.height()).also { bitmap.getPixels(it, 0, rect.width(),
                rect.left - frame.bounds.left, rect.top - frame.bounds.top, rect.width(), rect.height()) }
        }
        fun exposedWord(frame: Frame) {
            check(safe().contains(word(frame))) { "Complete selected word must be in the unobscured viewport" }
        }
        val enlarged = capture(scenario, root, reader, epoch, hash, format, dark, pose,
            "visible-touch-zoom", probes, false, phases, directory, deadline,
            observeFrame = { exposedWord(it); capturedInterior = interior(it) }, observePixels = { frame, bitmap ->
                outsidePixels = frame.patches.map { pixels(bitmap, frame, it.bounds) }
                selectedPixels = pixels(bitmap, frame, requireNotNull(capturedInterior))
                assertTrue("Authored text must have visible light ink", selectedPixels!!.count { matches(it, ink) } >= 10)
                assertTrue("Text interior must include paper for selection contrast", selectedPixels!!.count { it == Color.BLACK } >= 10)
            })
        baseline = enlarged
        assertEquals(2f, enlarged.geometry.scale / darkFrame.geometry.scale, .03f)
        fun samePaint(frame: Frame) {
            val before = requireNotNull(baseline)
            assertTrue(frame.publication >= before.publication)
            assertSame(before.base, frame.base); assertSame(before.detail, frame.detail)
            assertEquals(before.copy(publication = frame.publication), frame)
            exposedWord(frame)
            assertSame(before.base, reader.pageImages[0]); assertSame(before.detail, reader.pageDetails[0])
            assertEquals(before.baseGeneration, before.base.bitmap.generationId)
            assertEquals(before.detailGeneration, before.detail?.bitmap?.generationId)
            assertEquals(before.geometry, pages.pageGeometry(0)); assertEquals(pose, pages.displayedPagePose(0))
            assertEquals(pose, reader.viewport); assertEquals(dark, reader.effectiveSettings); assertEquals(app, reader.appAppearance)
            assertFalse(reader.pageLoading)
            assertSame(before.base.bitmap, pages.displayedPageBitmap(0))
            val dump = StringWriter().also { pages.dumpPageFrame("", PrintWriter(it)) }.toString()
            check(dump.startsWith("alldocPageFrame="))
            check(readerVisibleDrawsCompleted(JSONObject(dump.substringAfter('=')), epoch, listOf(0)))
        }
        val selectionField = NativeReaderPages::class.java.getDeclaredField("selection").apply { isAccessible = true }
        var selectedController: NativePageSelectionController? = null
        var selectedGeneration: Long? = null
        fun selected(freeze: Boolean = false): Boolean {
            val c = selectionField.get(pages) as? NativePageSelectionController ?: return false
            val range = c.rangeOn(0) ?: return false
            val exact = c.canCopy && !c.multiplePages && range.page == 0 && range.text == expected &&
                c.copyText == expected && range.boxes == measured.boxes &&
                range.start == PointF(measured.start.x, measured.start.y) && range.end == PointF(measured.end.x, measured.end.y) &&
                range.startOffset == measured.start.index && range.endOffset == measured.end.index
            if (exact && freeze && selectedController == null) { selectedController = c; selectedGeneration = c.selectionGeneration }
            return exact && (selectedController == null || c === selectedController && c.selectionGeneration == selectedGeneration)
        }
        var x = 0f; var y = 0f
        scenario.onActivity { activity ->
            owner(activity, root, reader, epoch, hash); samePaint(enlarged)
            val touchWord = word(enlarged); val pageBounds = bounds(pages)
            x = touchWord.exactCenterX() - pageBounds.left; y = touchWord.exactCenterY() - pageBounds.top
        }
        motionFailure = null
        try {
            scenario.onActivity { activity ->
                owner(activity, root, reader, epoch, hash)
                down = SystemClock.uptimeMillis(); pressed = true; event(MotionEvent.ACTION_DOWN, x, y)
            }
            await(scenario, deadline, "Actual long press selects authored $expected") { selected() }
            scenario.onActivity { activity ->
                owner(activity, root, reader, epoch, hash)
                event(MotionEvent.ACTION_UP, x, y); pressed = false
            }
        } catch (failure: Throwable) { motionFailure = failure; throw failure }
        finally { if (pressed) try { scenario.onActivity { event(MotionEvent.ACTION_CANCEL, x, y) } }
            catch (cleanup: Throwable) { motionFailure?.addSuppressed(cleanup) ?: throw cleanup } }
        await(scenario, deadline, "Visible released selection toolbar") {
            selected() && nativeTestTextAction(root.rootView, "Copy")?.let {
                it.isShown && it.isEnabled && it.isClickable && !it.isLayoutRequested && nativeTestBounds(it) != null
            } == true
        }
        var copyButton: View? = null; var copyBounds: Rect? = null; var controlStamp: String? = null
        fun controls(frame: Frame) {
            samePaint(frame); check(selected(freeze = true)); capturedInterior = interior(frame)
            val toolbar = (root.rootView as ViewGroup).descendants.single { it.isShown &&
                it.accessibilityPaneTitle?.toString() == "Text selection actions" }
            val button = requireNotNull(nativeTestTextAction(toolbar, "Copy"))
            check(!toolbar.isLayoutRequested && button.isShown && button.isEnabled && button.isClickable && !button.isLayoutRequested)
            val body = bounds(toolbar); val buttonRect = bounds(button)
            assertEquals(body, requireNotNull(nativeTestBounds(toolbar)).let { Rect().also(it::roundOut) })
            assertEquals(buttonRect, requireNotNull(nativeTestBounds(button)).let { Rect().also(it::roundOut) })
            check(safe().contains(body) && body.contains(buttonRect))
            copyButton?.let { assertSame(it, button) }; copyButton = button
            copyBounds?.let { assertEquals(it, buttonRect) }; copyBounds = buttonRect
            val shadow = Rect(body).apply { val halo = ceil(toolbar.elevation * 2f + 2f * toolbar.resources.displayMetrics.density).toInt(); inset(-halo, -halo) }
            val provider = requireNotNull(nativeTestSelectionHandleProvider(frame.child))
            val screen = IntArray(2).also(frame.child::getLocationOnScreen)
            val window = IntArray(2).also(frame.child::getLocationInWindow)
            val hits = (1..2).map { id ->
                val node = requireNotNull(provider.createAccessibilityNodeInfo(id))
                try {
                    check(node.isVisibleToUser && node.isEnabled)
                    assertEquals("Selection ${if (id == 1) "start" else "end"} handle", node.contentDescription?.toString())
                    Rect().also(node::getBoundsInScreen).apply { offset(window[0] - screen[0], window[1] - screen[1]) }
                } finally { @Suppress("DEPRECATION") node.recycle() }
            }
            val grips = frame.child.javaClass.getDeclaredField("handles").apply { isAccessible = true }.get(frame.child) as ReaderSelectionGrips
            val complete = mutableListOf<Boolean>()
            val artwork = NativeReaderSelectionHandle.entries.map { endpoint ->
                val rect = RectF(); complete += grips.copyCompleteArtworkBounds(endpoint, rect)
                Rect().also(rect::roundOut).apply { offset(window[0], window[1]) }
            }
            val viewport = safe()
            val envelopes = artwork.map { Rect(it).apply { inset(-2, -2); if (!intersect(frame.bounds)) setEmpty() } }
            val probesToCheck = frame.patches.map { it.probe.name to it.bounds } + ("selected-interior" to interior(frame))
            val namedControls = listOf(Triple("toolbar", "paint", body), Triple("toolbar-shadow", "shadow-envelope", shadow)) +
                envelopes.mapIndexed { i, rect -> Triple("grip-$i", "paint", rect) } +
                hits.mapIndexed { i, rect -> Triple("grip-$i-hit", "hit-target", rect) }
            val intersections = JSONArray(); val blockers = JSONArray()
            namedControls.forEach { (name, role, rect) -> probesToCheck.forEach { (probe, at) ->
                if (Rect.intersects(rect, at)) {
                    val blocking = role == "paint" || role == "shadow-envelope" && probe == "selected-interior"
                    val row = JSONObject().put("control", name).put("role", role).put("probe", probe)
                        .put("intersection", Rect(rect).apply { intersect(at) }.toShortString()).put("blocking", blocking)
                    intersections.put(row); if (blocking) blockers.put(row)
                }
            } }
            frame.patches.forEach { if (Rect.intersects(word(frame), it.bounds)) blockers.put(JSONObject()
                .put("control", "selected-range").put("probe", it.probe.name)) }
            val witness = JSONObject().put("coordinateSpace", "window").put("viewport", viewport.toShortString())
                .put("rawArtwork", JSONArray(artwork.map { it.toShortString() })).put("rawHits", JSONArray(hits.map { it.toShortString() }))
                .put("artworkComplete", JSONArray(complete)).put("paintEnvelopes", JSONArray(envelopes.map { it.toShortString() }))
                .put("toolbar", body.toShortString()).put("shadowEnvelope", shadow.toShortString()).put("copy", buttonRect.toShortString())
                .put("word", word(frame).toShortString()).put("selectedInterior", interior(frame).toShortString())
                .put("intersections", intersections).put("blockingIntersections", blockers)
                .put("page", 0).put("text", expected).put("selectionGeneration", selectedGeneration)
                .put("nativeStartIndex", measured.start.index).put("nativeEndIndex", measured.end.index)
            evidence.put("selectionControlGeometry", witness)
            check(complete.size == 2 && complete.all { it } && (artwork + hits).all { !it.isEmpty && viewport.contains(it) }) {
                "Complete painted grips and raw accessible targets required: $witness"
            }
            check(blockers.length() == 0) { "Named painted-control occluder: $blockers" }
            val serialized = witness.toString()
            controlStamp?.let { assertEquals("Controls/range changed across PixelCopy", it, serialized) }; controlStamp = serialized
        }
        fun comparePixels(frame: Frame, bitmap: Bitmap, selected: Boolean) {
            frame.patches.forEachIndexed { index, patch ->
                assertArrayEquals("Outside-selection probe ${patch.probe.name} changed", outsidePixels!![index], pixels(bitmap, frame, patch.bounds))
            }
            val before = requireNotNull(selectedPixels); val after = pixels(bitmap, frame, requireNotNull(capturedInterior))
            val changed = before.indices.count { before[it] != after[it] }
            evidence.put(if (selected) "selectedInteriorChangedPixels" else "afterCopyInteriorChangedPixels", changed)
            if (selected) {
                assertTrue("A real interior selection fill is required", changed >= 10)
                fun lightness(color: Int) = (Color.red(color) + Color.green(color) + Color.blue(color)) / 3
                val inkAt = before.indices.filter { matches(before[it], ink) }
                val paperAt = before.indices.filter { before[it] == Color.BLACK }
                check(inkAt.size >= 10 && paperAt.size >= 10)
                assertTrue(after.all { Color.alpha(it) == 255 })
                val leastInk = inkAt.minOf { lightness(after[it]) }
                val greatestPaper = paperAt.maxOf { lightness(after[it]) }
                evidence.put("selectedInkPixels", inkAt.size).put("selectedPaperPixels", paperAt.size)
                    .put("leastSelectedInkLightness", leastInk).put("greatestSelectedPaperLightness", greatestPaper)
                assertTrue("Selection must retain readable authored glyph contrast", leastInk - greatestPaper >= 64)
            } else assertArrayEquals("Clear must restore the exact interior", before, after)
        }
        capture(scenario, root, reader, epoch, hash, format, dark, pose,
            "visible-selected-before-copy", probes, false, phases, directory, deadline,
            observeFrame = ::controls, observePixels = { frame, bitmap -> comparePixels(frame, bitmap, true) })
        scenario.onActivity { activity ->
            owner(activity, root, reader, epoch, hash); controls(enlarged)
            val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
            val current = clipboard.primaryClip
            check(nativeTestSameRestorableClip(originalClip, current) && originalClip?.description?.timestamp == current?.description?.timestamp &&
                (current != null || !clipboard.hasPrimaryClip())) { "Foreign clipboard change before our first write" }
            val decor = activity.window.decorView; val token = requireNotNull(decor.windowToken)
            val display = requireNotNull(decor.display).displayId; val task = activity.taskId
            val keyguard = activity.getSystemService(android.app.KeyguardManager::class.java)
            fun clipboardOwner() {
                assertSame(decor, activity.window.decorView); assertSame(decor, pages.rootView)
                check(activity.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED && !activity.isFinishing && !activity.isDestroyed)
                check(decor.isAttachedToWindow && decor.isShown && decor.hasWindowFocus() && activity.taskId == task)
                assertEquals(token, decor.windowToken); assertEquals(display, decor.display?.displayId)
                check(!keyguard.isDeviceLocked && !keyguard.isKeyguardLocked)
            }
            nativeTestCopyCrossElement(pages, expected, onRestored = {
                check(nativeTestSameRestorableClip(originalClip, clipboard.primaryClip) && (originalClip != null || !clipboard.hasPrimaryClip()))
                evidence.put("clipboardRestored", true)
            }, onSentinelWritten = { evidence.put("sentinelWritten", true) }, onExactCopy = { evidence.put("exactCopy", true) }, copyAction = {
                owner(activity, root, reader, epoch, hash); check(reader.viewport == pose && selected())
                val button = requireNotNull(copyButton)
                assertSame(button, nativeTestTextAction(root.rootView, "Copy"))
                assertEquals(copyBounds, bounds(button)); check(button.isShown && button.isEnabled && button.isClickable)
                button.performClick()
            }, assertOwner = ::clipboardOwner)
            check(selected()); assertTrue(requireNotNull(nativeTestAction(pages, "Clear text selection"))())
            assertFalse(pages.hasActiveSelection(epoch))
        }
        capture(scenario, root, reader, epoch, hash, format, dark, pose,
            "visible-after-copy", probes, false, phases, directory, deadline,
            observeFrame = { samePaint(it); capturedInterior = interior(it); check(!pages.hasActiveSelection(epoch)) },
            observePixels = { frame, bitmap -> comparePixels(frame, bitmap, false) })
        assertEquals("Native source range unchanged", measured, authoredSelection())
        evidence.put("visibleCopyVerified", true).put("status", "passed")
    }

    private class PdfBaseFault {
        val armed = AtomicBoolean()
        val authored = AtomicInteger()
        val themed = AtomicInteger()

        fun wrap(pdf: PdfSession, missingLauncher: File): DocumentSession =
            object : DocumentSession by pdf, PdfReaderDisplayOwner, PdfReaderDisplay by pdf {
                override val pdfReaderDisplay: PdfReaderDisplay get() = this
                override fun readerBase(index: Int, width: Int, paper: Int, ink: Int,
                    signal: CancellationSignal, roughness: Int): PdfReaderBase {
                    check(index == 0)
                    if (armed.compareAndSet(true, false)) {
                        val fallback = withPdfReaderWorkerUnavailable(missingLauncher) {
                            pdf.readerBase(index, width, paper, ink, signal, roughness)
                        }
                        if (fallback.source.applied || !fallback.source.immutableSnapshot) {
                            fallback.bitmap.recycle()
                            error("Expected the real immutable PDF to fall back with its worker unavailable")
                        }
                        authored.incrementAndGet()
                        return fallback
                    }
                    return pdf.readerBase(index, width, paper, ink, signal, roughness).also {
                        if (it.source.applied) themed.incrementAndGet()
                    }
                }
            }
    }

    private fun verifyPdfRecovery(scenario: ActivityScenario<ReaderTestActivity>, root: ViewGroup,
        reader: ReaderModel, epoch: Long, hash: String, fault: PdfBaseFault, probes: List<Probe>,
        phases: JSONArray, directory: File, deadline: Long) {
        // Magenta picture and its adjacent paper move together at the same source coordinates.
        val samples = listOf(probes[2], probes[6])
        capture(scenario, root, reader, epoch, hash, Format.PDF, original, fit,
            "recovery-original-fit", samples, false, phases, directory, deadline)
        scenario.onActivity {
            assertEquals(0, fault.themed.get())
            fault.armed.set(true)
            reader.setAppearance(dark, epoch)
        }
        val fallback = capture(scenario, root, reader, epoch, hash, Format.PDF, dark, fit,
            "recovery-authored-fit", samples, false, phases, directory, deadline, expectAuthoredPdf = true)
        assertEquals(1, fault.authored.get())
        val authoredSource = requireNotNull(fallback.base.pdfAuthoredSource)
        val zoom = max(2f, ceil(6144f / fallback.geometry.scale))
        assertTrue(zoom <= ViewportState.MAX_ZOOM)
        val pose = ViewportState(zoom = zoom, centerX = (samples[0].x + samples[1].x) / 2, centerY = samples[0].y)
        scenario.onActivity {
            assertTrue("Initial authored fallback must be readable", reader.failedPages.isEmpty())
            assertEquals(0, fault.themed.get())
            reader.updateViewport(pose, epoch)
        }
        placeNormal(scenario, root, reader, epoch, hash, pose, deadline)
        await(scenario, deadline, "Rejected automatic semantic upgrade") {
            0 in reader.failedPages && fault.themed.get() > 0 && !reader.pageLoading
        }
        val held = capture(scenario, root, reader, epoch, hash, Format.PDF, dark, pose,
            "recovery-authored-zoom", samples, true, phases, directory, deadline, expectAuthoredPdf = true)
        assertSame(fallback.base.bitmap, held.base.bitmap)
        assertEquals(fallback.baseGeneration, held.baseGeneration)
        assertSame(authoredSource, held.base.pdfAuthoredSource)
        var anchor = -1
        var fraction = 0f
        scenario.onActivity { activity ->
            owner(activity, root, reader, epoch, hash)
            assertEquals(pose, reader.viewport)
            assertTrue(0 in reader.failedPages)
            assertSame(held.child, held.pages.layoutManager?.findViewByPosition(0))
            val retry = nativeTestViews(held.child).filterIsInstance<NativeMaterialButtonView>().single()
            assertTrue(retry.isEnabled && retry.isShown && retry.hasWindowFocus())
            assertSame(activity.window.decorView, retry.rootView)
            val node = requireNotNull(retry.createAccessibilityNodeInfo())
            try {
                assertTrue(node.isVisibleToUser && node.isEnabled)
                assertEquals("Retry page 1", node.contentDescription?.toString() ?: node.text?.toString())
                assertTrue(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
            } finally { @Suppress("DEPRECATION") node.recycle() }
            anchor = reader.anchorPage
            fraction = reader.pageFraction
            assertTrue(retry.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        }
        val recovered = capture(scenario, root, reader, epoch, hash, Format.PDF, dark, pose,
            "recovery-semantic-zoom", samples, true, phases, directory, deadline)
        assertNotSame(held.base.bitmap, recovered.base.bitmap)
        assertEquals(held.geometry, recovered.geometry)
        assertEquals(held.patches, recovered.patches)
        scenario.onActivity {
            assertEquals(anchor, reader.anchorPage)
            assertEquals(fraction, reader.pageFraction, 0f)
            assertTrue(reader.failedPages.isEmpty())
            assertFalse(recovered.base.pdfAuthoredRetry)
            assertTrue(nativeTestViews(recovered.child).filterIsInstance<NativeMaterialButtonView>().none { it.isShown })
        }
    }

    // The same fixed source locations and 5x5 window patches follow the checker through all three poses.
    private fun reflowPicture(scenario: ActivityScenario<ReaderTestActivity>, root: ViewGroup, reader: ReaderModel,
        epoch: Long, hash: String, format: Format, report: JSONObject, phases: JSONArray, directory: File, deadline: Long) {
        scenario.onActivity { reader.requestPageText(0, epoch) }
        await(scenario, deadline, "authored heading and prose") {
            val text = reader.pageText[0]?.text ?: return@await false
            text.contains("AllDoc field guide") && text.contains(if (format.documentFormat == "EPUB")
                "A short book for a quiet afternoon." else "Normal view scrolls vertically.")
        }
        // Save the actual authored window before the presence check, including a text-only failure.
        val reference = capture(scenario, root, reader, epoch, hash, format, original, fit,
            "original-presence", emptyList(), false, phases, directory, deadline)
        val expectedColors = if (format.isJpeg) originalJpegColors(report) else
            Color.rgb(232, 41, 11) to Color.rgb(8, 98, 206)
        lateinit var probes: List<Probe>
        scenario.onActivity {
            assertSame(reference.base, reader.pageImages[0])
            assertEquals(reference.baseGeneration, reference.base.bitmap.generationId)
            probes = checkerProbes(reference.base.bitmap, report, expectedColors)
        }
        capture(scenario, root, reader, epoch, hash, format, original, fit,
            "original-fit", probes, false, phases, directory, deadline)
        scenario.onActivity { reader.setAppearance(dark, epoch) }
        val adapted = capture(scenario, root, reader, epoch, hash, format, dark, fit,
            "dark-fit", probes, false, phases, directory, deadline)
        assertNotSame(reference.base.bitmap, adapted.base.bitmap)
        val pose = ViewportState(zoom = 2f, centerX = (probes[0].x + probes[3].x) / 2,
            centerY = (probes[0].y + probes[3].y) / 2)
        scenario.onActivity { reader.updateViewport(pose, epoch) }
        placeNormal(scenario, root, reader, epoch, hash, pose, deadline)
        val enlarged = capture(scenario, root, reader, epoch, hash, format, dark, pose,
            "dark-2x", probes, false, phases, directory, deadline, refineFrom = adapted.base)
        assertEquals("Actual displayed 2x scale", 2f, enlarged.geometry.scale / adapted.geometry.scale, .03f)
    }

    private fun checkerPresent(colors: List<Int>): Boolean =
        colors.size == 4 && colors.withIndex().all { (index, color) ->
            val difference = Color.red(color) - Color.blue(color)
            if (index == 0 || index == 3) difference > 100 else difference < -100
        }

    private fun originalJpegColors(report: JSONObject): Pair<Int, Int> {
        // Both format fixtures embed these identical original bytes. Read the pinned EPUB member
        // independently of the document parser and the displayed page.
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val data = java.util.zip.ZipInputStream(assets.open("reflow-picture/office-guide-jpeg.epub")).use { zip ->
            var entry = zip.nextEntry
            while (entry != null && entry.name != "EPUB/adaptive-fixture.jpg") entry = zip.nextEntry
            requireNotNull(entry)
            zip.readBytes()
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(data).toHexString()
        assertEquals("44617daf70aa0754ab6e1ba65966f2526d1420bd30bd99baac1609efe4df232d", digest)
        val source = requireNotNull(BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply {
            inScaled = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }))
        try {
            assertEquals(16, source.width)
            assertEquals(16, source.height)
            val red = source.getPixel(4, 4)
            val blue = source.getPixel(12, 4)
            assertEquals(red, source.getPixel(12, 12))
            assertEquals(blue, source.getPixel(4, 12))
            assertTrue(checkerPresent(listOf(red, blue, blue, red)))
            report.put("originalJpegSha256", digest).put("decodedRed", Integer.toHexString(red))
                .put("decodedBlue", Integer.toHexString(blue))
            return red to blue
        } finally { source.recycle() }
    }

    private fun checkerProbes(bitmap: Bitmap, report: JSONObject, colorsFromSource: Pair<Int, Int>): List<Probe> {
        val (red, blue) = colorsFromSource
        val bounds = Rect(bitmap.width, bitmap.height, 0, 0)
        var colored = 0
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
            for (x in row.indices) {
                if (abs(Color.red(row[x]) - Color.blue(row[x])) <= 100) continue
                colored++
                bounds.left = minOf(bounds.left, x)
                bounds.top = minOf(bounds.top, y)
                bounds.right = maxOf(bounds.right, x + 1)
                bounds.bottom = maxOf(bounds.bottom, y + 1)
            }
        }
        report.put("authoredColoredPixels", colored).put("authoredImageBounds", bounds.toShortString())
        assertTrue("Authored page omitted the pictured checker or lacks a substantial image",
            bounds.width() >= 20 && bounds.height() >= 20 && colored >= bounds.width() * bounds.height() / 2)
        fun probe(name: String, fx: Float, fy: Float, lightColor: Int, darkColor: Int): Probe {
            val x = (bounds.left + bounds.width() * fx).toInt()
            val y = (bounds.top + bounds.height() * fy).toInt()
            val radius = 4
            check(x >= radius && y >= radius && x + radius < bitmap.width && y + radius < bitmap.height)
            return Probe(name, (x + .5f) / bitmap.width, (y + .5f) / bitmap.height, lightColor, darkColor,
                RectF((x - radius).toFloat() / bitmap.width, (y - radius).toFloat() / bitmap.height,
                    (x + radius + 1f) / bitmap.width, (y + radius + 1f) / bitmap.height))
        }
        val probes = listOf(probe("top-left", .25f, .25f, red, red), probe("top-right", .75f, .25f, blue, blue),
            probe("bottom-left", .25f, .75f, blue, blue), probe("bottom-right", .75f, .75f, red, red),
            probe("adjacent-paper", 1.12f, .5f, Color.WHITE, DocumentColors.palette(dark).background))
        val colors = probes.take(4).map { bitmap.getPixel((it.x * bitmap.width).toInt(), (it.y * bitmap.height).toInt()) }
        assertTrue("Authored page lacks the expected four-quadrant image", checkerPresent(colors))
        return probes
    }

    // Normal Y is RecyclerView position, not pose.centerY. Use fresh mounted geometry
    // and ordinary scroll dispatch, then let capture independently require the exposed,
    // currently published and completed-draw detail. No touch/fling/transition claim.
    private fun placeNormal(scenario: ActivityScenario<ReaderTestActivity>, root: ViewGroup,
        reader: ReaderModel, epoch: Long, sourceHash: String, pose: ViewportState, deadline: Long) {
        var fitReset = false
        await(scenario, deadline, "Normal probe placement") { activity ->
            val decor = activity.window.decorView
            if (!root.isAttachedToWindow || !root.hasWindowFocus()) return@await false
            owner(activity, root, reader, epoch, sourceHash)
            if (reader.viewport != pose || reader.pageLoading || root.isLayoutRequested) return@await false
            val pages = root.descendants.filterIsInstance<NativeReaderPages>().singleOrNull { it.isShown }
                ?: return@await false
            val child = pages.layoutManager?.findViewByPosition(0) ?: return@await false
            if (pages.isComputingLayout || pages.isLayoutRequested || child.isLayoutRequested ||
                !child.isAttachedToWindow || pages.scrollState != 0) return@await false
            val geometry = pages.pageGeometry(0) ?: return@await false
            if (geometry.rotation != 0 || pages.displayedPagePose(0) != pose) return@await false
            if (pose == fit) {
                if (!fitReset) {
                    // Re-establish the first row after shrinking a vertically scrolled detail.
                    (pages.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(0, 0)
                    fitReset = true
                    return@await false
                }
                return@await child.top >= pages.paddingTop - 1
            }
            val at = IntArray(2).also(child::getLocationInWindow)
            val hit = geometry.itemAt(pose.centerX, pose.centerY * geometry.fullHeight)
            val x = at[0] + hit.x.roundToInt()
            val y = at[1] + hit.y.roundToInt()
            val band = Rect()
            if (!pages.getLocalVisibleRect(band)) return@await false
            val pageAt = IntArray(2).also(pages::getLocationInWindow)
            band.offset(pageAt[0] - pages.scrollX, pageAt[1] - pages.scrollY)
            val screen = IntArray(2).also(decor::getLocationOnScreen)
            val window = IntArray(2).also(decor::getLocationInWindow)
            val safe = Rect().also(decor::getWindowVisibleDisplayFrame).apply {
                offset(window[0] - screen[0], window[1] - screen[1])
            }
            if (!band.intersect(safe) || x < band.left + 6 || x >= band.right - 6) return@await false
            val chrome = root.descendants.filterIsInstance<NativeDocumentChrome>().singleOrNull { it.isShown }
                ?: return@await false
            if (chrome.currentDialog != null) return@await false
            var intervals = listOf(band.top to band.bottom)
            val overlays = (0 until chrome.childCount).map(chrome::getChildAt) + pages.selectionNoticeView
            for (overlay in overlays) {
                val clip = Rect()
                if (!overlay.isAttachedToWindow || !overlay.isShown || !overlay.getLocalVisibleRect(clip)) continue
                val pos = IntArray(2).also(overlay::getLocationInWindow)
                clip.offset(pos[0] - overlay.scrollX, pos[1] - overlay.scrollY)
                if (x + 6 <= clip.left || x - 6 >= clip.right) continue
                intervals = intervals.flatMap { (top, bottom) ->
                    if (clip.bottom <= top || clip.top >= bottom) listOf(top to bottom)
                    else listOf(top to minOf(bottom, clip.top), maxOf(top, clip.bottom) to bottom)
                        .filter { (a, b) -> b > a }
                }
            }
            val clear = intervals.maxByOrNull { (a, b) -> b - a } ?: return@await false
            if (clear.second - clear.first < 16) return@await false
            val dy = y - (clear.first + clear.second) / 2
            if (abs(dy) <= 1) return@await true
            val oldTop = child.top
            pages.scrollBy(0, dy)
            // At a genuine document edge centering may clamp. Visibility still must be
            // positive, and capture separately rejects any clipped/obscured group pixel.
            child.top == oldTop && y >= clear.first + 6 && y < clear.second - 6
        }
    }

    private fun capture(scenario: ActivityScenario<ReaderTestActivity>, root: ViewGroup, reader: ReaderModel,
        epoch: Long, sourceHash: String, format: Format, settings: ThemeSettings, pose: ViewportState,
        label: String, probes: List<Probe>, requireDetail: Boolean, phases: JSONArray, directory: File,
        deadline: Long, refineFrom: ReaderPageImage? = null, expectAuthoredPdf: Boolean = false,
        observeFrame: (Frame) -> Unit = {}, observePixels: (Frame, Bitmap) -> Unit = { _, _ -> }): Frame {
        val observation = JSONObject().put("phase", label).put("mode", settings.mode.name)
            .put("zoom", pose.zoom).put("detailRequired", requireDetail)
        phases.put(observation)
        fun frame(activity: ReaderTestActivity): Frame? {
            fun pending(reason: String): Frame? { observation.put("pending", reason); return null }
            val decor = activity.window.decorView
            if (root.rootView !== decor || !root.isAttachedToWindow || !root.isShown || !root.hasWindowFocus())
                return pending("owned focused window")
            owner(activity, root, reader, epoch, sourceHash)
            if (root.isLayoutRequested || decor.isLayoutRequested || !root.isHardwareAccelerated)
                return pending("window layout")
            if (reader.appAppearance != app || reader.effectiveSettings != settings || reader.viewport != pose ||
                reader.pageLoading || reader.hideMargins) return pending("requested appearance/pose")
            val pages = root.descendants.filterIsInstance<NativeReaderPages>().singleOrNull { it.isShown }
                ?: return pending("page surface")
            val child = pages.layoutManager?.findViewByPosition(0) ?: return pending("page row")
            if (child.isLayoutRequested || pages.isLayoutRequested || pages.isComputingLayout ||
                pages.scrollState != 0 || !child.isShown || !child.isAttachedToWindow)
                return pending("page layout")
            val base = reader.pageImages[0] ?: return pending("base")
            if (settings == dark && !format.reflowPicture) {
                val palette = DocumentColors.palette(settings)
                if (format == Format.PDF) {
                    val source = base.pdfSource ?: return pending("semantic PDF source")
                    if (source.applied == expectAuthoredPdf || source.paper != (palette.background and 0xffffff) ||
                        source.ink != (palette.foreground and 0xffffff)) return pending("PDF appearance provenance")
                    if (expectAuthoredPdf && base.pdfAuthoredSource !== source) return pending("immutable authored PDF base")
                } else {
                    val retained = base.wordBase ?: return pending("semantic Word base")
                    if (!retained.context.semanticApplied || !retained.full.stamp.matches(retained.context) ||
                        retained.context.palette.paper != palette.background || retained.context.palette.body != palette.foreground ||
                        retained.full.stamp.fontGeneration != reader.documentFontGeneration)
                        return pending("semantic Word palette/source/fonts")
                }
            } else if (base.pdfSource != null || base.wordBase != null) return pending("authored base")
            val geometry = pages.pageGeometry(0) ?: return pending("geometry")
            if (geometry.rotation != 0 || pages.displayedPagePose(0) != pose || pages.displayedPageBitmap(0) !== base.bitmap)
                return pending("drawn base/pose")
            val raw = StringWriter().also { pages.dumpPageFrame("", PrintWriter(it)) }.toString()
            if (!raw.startsWith("alldocPageFrame=")) return pending("draw metadata")
            val drawn = JSONObject(raw.substringAfter('='))
            if (!readerVisibleDrawsCompleted(drawn, epoch, listOf(0))) return pending("completed draw")
            val rows = drawn.getJSONArray("pages")
            if (!format.reflowPicture && rows.length() != 1) return pending("single page")
            val row = (0 until rows.length()).map(rows::getJSONObject).singleOrNull { it.getInt("page") == 0 }
                ?: return pending("page zero")
            val completed = row.getJSONObject("draw").getJSONObject("lastCompletedImageDraw")
            if (completed.getJSONObject("base").getInt("wrapperTag") != System.identityHashCode(base))
                return pending("current base not drawn")
            if (format.reflowPicture) {
                val drawnBitmap = completed.getJSONObject("base").getJSONObject("bitmap")
                if (drawnBitmap.getInt("identityTag") != System.identityHashCode(base.bitmap) ||
                    drawnBitmap.getInt("generationId") != base.bitmap.generationId) return pending("current base pixels")
            }
            val placed = completed.getJSONObject("geometry")
            if (placed.getInt("rotation") != 0 || listOf("sourceLeft" to geometry.source.left,
                    "sourceTop" to geometry.source.top, "sourceRight" to geometry.source.right,
                    "sourceBottom" to geometry.source.bottom, "centerX" to geometry.centerX,
                    "centerY" to geometry.centerY, "scale" to geometry.scale, "fullHeight" to geometry.fullHeight)
                .any { (k, v) -> placed.getJSONObject(k).getInt("rawBits") != v.toRawBits() })
                return pending("current geometry not drawn")
            val detail = reader.pageDetails[0]
            val wanted = pages.pageVisibleRegion(0)
            val tile = completed.optJSONObject("detail")
            if (requireDetail && (wanted == null || max(geometry.scale / base.bitmap.width,
                    geometry.scale * geometry.fullHeight / base.bitmap.height) <= 1.01f)) return pending("real detail demand")
            if (requireDetail || wanted != null) {
                if (wanted == null || detail == null || tile == null || detail.bitmap.isRecycled ||
                    !pageDetailCovers(detail.region, wanted, 1) ||
                    tile.getInt("wrapperTag") != System.identityHashCode(detail) ||
                    tile.getJSONObject("bitmap").getInt("identityTag") != System.identityHashCode(detail.bitmap) ||
                    tile.getJSONObject("bitmap").getInt("generationId") != detail.bitmap.generationId)
                    return pending("matching published detail not drawn")
            } else if (detail != null || tile != null) return pending("obsolete detail")
            if (refineFrom != null && wanted == null &&
                (base === refineFrom || base.bitmap === refineFrom.bitmap || base.bitmap.width <= refineFrom.bitmap.width))
                return pending("larger 2x page raster or drawn detail")
            val at = IntArray(2).also(child::getLocationInWindow)
            val exposed = Rect()
            if (!child.getLocalVisibleRect(exposed)) return pending("visible page")
            exposed.offset(at[0] - child.scrollX, at[1] - child.scrollY)
            val screen = IntArray(2).also(decor::getLocationOnScreen)
            val window = IntArray(2).also(decor::getLocationInWindow)
            val bounds = Rect(window[0], window[1], window[0] + decor.width, window[1] + decor.height)
            val safe = Rect().also(decor::getWindowVisibleDisplayFrame).apply { offset(window[0] - screen[0], window[1] - screen[1]) }
            val chrome = root.descendants.filterIsInstance<NativeDocumentChrome>().singleOrNull { it.isShown }
                ?: return pending("chrome owner")
            if (chrome.currentDialog != null) return pending("dialog")
            val overlays = (0 until chrome.childCount).map(chrome::getChildAt) + pages.selectionNoticeView
            val patches = probes.map { p ->
                val point = geometry.itemAt(p.x, p.y * geometry.fullHeight)
                val x = at[0] + point.x.roundToInt(); val y = at[1] + point.y.roundToInt()
                val radius = if (requireDetail) 2 else p.fitRadius
                Patch(p, Rect(x - radius, y - radius, x + radius + 1, y + radius + 1))
            }
            for (patch in patches) {
                if (!bounds.contains(patch.bounds) || !safe.contains(patch.bounds) || !exposed.contains(patch.bounds))
                    return pending("${patch.probe.name} clipped")
                for ((x, y) in listOf(patch.bounds.left to patch.bounds.top, patch.bounds.right to patch.bounds.bottom)) {
                    val point = geometry.sourceAt((x - at[0]).toFloat(), (y - at[1]).toFloat())
                    point.y /= geometry.fullHeight
                    if (patch.probe.solid.let { point.x < it.left || point.x > it.right ||
                            point.y < it.top || point.y > it.bottom }) return pending("${patch.probe.name} source edge")
                    if ((requireDetail || refineFrom != null && wanted != null) && requireNotNull(detail).region.let {
                            point.x < it.left || point.x > it.right || point.y < it.top || point.y > it.bottom })
                        return pending("${patch.probe.name} outside drawn detail")
                }
                if (overlays.any { overlay ->
                        if (!overlay.isAttachedToWindow || !overlay.isShown) return@any false
                        val clip = Rect()
                        if (!overlay.getLocalVisibleRect(clip)) return@any false
                        val pos = IntArray(2).also(overlay::getLocationInWindow)
                        clip.offset(pos[0] - overlay.scrollX, pos[1] - overlay.scrollY)
                        Rect.intersects(clip, patch.bounds)
                    }) return pending("${patch.probe.name} obscured")
            }
            observation.put("pending", JSONObject.NULL)
            return Frame(pages, child, bounds, geometry, base, base.bitmap.generationId, detail,
                detail?.bitmap?.generationId, drawn.getLong("publicationEpoch"), patches).also(observeFrame)
        }
        await(scenario, deadline, label, observation) { frame(it) != null }
        val captureDeadline = minOf(deadline, SystemClock.uptimeMillis() + 5_000)
        val (ready, image) = if (format == Format.WORD && label == "dark-fit-return" &&
            settings == dark && pose == fit && !requireDetail && refineFrom == null) {
            val discarded = JSONArray()
            val attempts = JSONObject().put("attempts", 0).put("discardedCandidates", discarded)
            observation.put("captureAttempts", attempts)
            copyOwnedReplacingReaderWindow(scenario, root, label, Frame::bounds, captureDeadline,
                acceptsReplacement = ::isWordFitReplacement,
                onAttempt = { attempts.put("attempts", it) },
                onDiscard = { before, after ->
                    discarded.put(JSONObject().put("boundary", "postPixelCopy").put("bitmapRecycled", true)
                        .put("beforePublication", before.publication).put("afterPublication", after.publication)
                        .put("beforeBaseTag", System.identityHashCode(before.base))
                        .put("afterBaseTag", System.identityHashCode(after.base))
                        .put("beforeRenderWidth", before.base.renderWidth).put("afterRenderWidth", after.base.renderWidth)
                        .put("beforeGeneration", before.baseGeneration).put("afterGeneration", after.baseGeneration))
                }, stamp = ::frame)
        } else copyOwnedSettledReaderWindow(scenario, root, label, Frame::bounds, captureDeadline, stamp = ::frame)
        try {
            val file = File(directory, "$label.png")
            check(file.createNewFile())
            file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            observation.put("png", JSONObject().put("path", "cache/${directory.name}/${file.name}")
                .put("bytes", file.length()).put("sha256", sha(file)))
                .put("publicationEpoch", ready.publication).put("baseTag", System.identityHashCode(ready.base))
                .put("baseWidth", ready.base.bitmap.width).put("drawScale", ready.geometry.scale)
                .put("detailTag", ready.detail?.let(System::identityHashCode) ?: JSONObject.NULL)
                .put("detailRegion", ready.detail?.region?.toString() ?: JSONObject.NULL)
            observePixels(ready, image) // Original PNG/identity already retained even if the added oracle fails.
            if (format.reflowPicture) observation.put("documentFormat", format.documentFormat)
            else observation.put("semanticApplied", ready.base.pdfSource?.applied ?: ready.base.wordBase?.context?.semanticApplied ?: false)
            val samples = JSONArray().also { observation.put("samples", it) }
            if (format.reflowPicture && probes.isNotEmpty()) {
                val signature = ready.patches.take(4).map { (_, rect) ->
                    image.getPixel(rect.centerX() - ready.bounds.left, rect.centerY() - ready.bounds.top)
                }
                val present = checkerPresent(signature)
                observation.put("checkerCenters", JSONArray(signature.map(Integer::toHexString)))
                    .put("checkerPresent", present)
                assertTrue("$label missing authored two-color checker in the window", present)
            }
            for ((probe, rect) in ready.patches) {
                val pixels = IntArray(rect.width() * rect.height())
                image.getPixels(pixels, 0, rect.width(), rect.left - ready.bounds.left,
                    rect.top - ready.bounds.top, rect.width(), rect.height())
                val expected = if (settings == dark && !expectAuthoredPdf) probe.dark else probe.light
                samples.put(JSONObject().put("name", probe.name).put("windowBounds", rect.toShortString())
                    .put("sourceX", probe.x).put("sourceY", probe.y).put("expected", Integer.toHexString(expected))
                    .put("actual", JSONArray(pixels.distinct().map(Integer::toHexString))))
                assertTrue("$label wrong image/paper/ink pixels: $samples", pixels.all {
                    if (format.reflowPicture) it == expected else matches(it, expected)
                })
            }
        } finally { image.recycle() }
        return ready
    }

    /** Only the observed retained zoom-base -> requested fit-base publication may recapture. */
    private fun isWordFitReplacement(before: Frame, after: Frame): Boolean {
        if (before.pages !== after.pages || before.child !== after.child || before.bounds != after.bounds ||
            before.geometry != after.geometry || before.patches != after.patches ||
            before.detail != null || after.detail != null || before.detailGeneration != null || after.detailGeneration != null ||
            after.publication <= before.publication || before.base === after.base || before.base.bitmap === after.base.bitmap ||
            before.base.bitmap.isRecycled || after.base.bitmap.isRecycled ||
            before.baseGeneration != before.base.bitmap.generationId || after.baseGeneration != after.base.bitmap.generationId ||
            before.base.wordFit != null || before.base.fontUsage != after.base.fontUsage ||
            before.base.crop != after.base.crop || before.base.pdfSource != null || after.base.pdfSource != null) return false
        val fit = after.base.wordFit ?: return false
        if (fit.sideways || fit.viewportWidth != after.pages.width || after.base.renderWidth != fit.viewportWidth ||
            fit.budget <= 0 || after.base.bitmap.allocationByteCount.toLong() > fit.budget) return false
        val old = before.base.wordBase ?: return false
        val next = after.base.wordBase ?: return false
        val a = old.full.stamp; val b = next.full.stamp
        return old.context.semanticApplied && next.context.semanticApplied &&
            old.context.pageCount == next.context.pageCount && a.matches(old.context) && b.matches(next.context) &&
            a.format == OfficeReaderFormat.WORD && b.format == a.format &&
            a.inputPath == b.inputPath && a.owner === b.owner && a.fontGeneration == b.fontGeneration &&
            a.palette == b.palette && a.state.sourceKey == b.state.sourceKey &&
            a.state.page == 0 && b.state.page == 0 && a.state.readOnly && b.state.readOnly
    }

    /** Existing opaque fixture: the first body text is "MMMM reader ink" with no heading. */
    private fun selectOpaqueWord(reader: ReaderModel, epoch: Long, authoredInk: Probe): PageTextSelection = runBlocking {
        withTimeout(8_000) { withContext(Dispatchers.Main.immediate) {
            requireNotNull(reader.selectPageText(0, authoredInk.x, authoredInk.y, authoredInk.x, authoredInk.y, epoch))
                .also {
                    assertEquals("Opaque Word fixture's authored first word", "MMMM", it.text)
                    assertEquals("Authored UTF-16 start", 0, it.start.index)
                    assertEquals("Authored UTF-16 end", 4, it.end.index)
                    assertTrue(it.boxes.isNotEmpty())
                }
        } }
    }

    private fun selectFirst(reader: ReaderModel, epoch: Long): PageTextSelection = runBlocking {
        withTimeout(8_000) { withContext(Dispatchers.Main.immediate) {
            requireNotNull(reader.selectPageText(0, 23f / 128, 77f / 128, 23f / 128, 77f / 128, epoch))
                .also { assertEquals("First", it.text); assertTrue(it.boxes.isNotEmpty()) }
        } }
    }

    private fun copyFirst(scenario: ActivityScenario<ReaderTestActivity>, root: ViewGroup, reader: ReaderModel,
        epoch: Long, hash: String, pose: ViewportState, pages: NativeReaderPages, point: PointF,
        deadline: Long, report: JSONObject) {
        val evidence = JSONObject().put("status", "failed").put("expected", "First")
        report.put("copy", evidence)
        var down = 0L; var x = 0f; var y = 0f; var pressed = false
        fun dispatch(action: Int) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            try { assertTrue("Owned selection touch rejected", pages.dispatchTouchEvent(event)) }
            finally { event.recycle() }
        }
        try {
            scenario.onActivity { activity ->
                owner(activity, root, reader, epoch, hash)
                assertEquals(dark, reader.effectiveSettings); assertEquals(pose, reader.viewport)
                assertNull(nativeTestAction(pages, "Copy selected text"))
                val child = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                val geometry = requireNotNull(pages.pageGeometry(0))
                val hit = geometry.itemAt(point.x, point.y * geometry.fullHeight)
                x = child.left + hit.x; y = child.top + hit.y
                val visible = Rect(); assertTrue(child.getLocalVisibleRect(visible))
                assertTrue("Selection point clipped", visible.contains(hit.x.roundToInt(), hit.y.roundToInt()))
                val p = IntArray(2).also(pages::getLocationInWindow)
                val hitWindow = Rect(p[0] + x.roundToInt() - 2, p[1] + y.roundToInt() - 2,
                    p[0] + x.roundToInt() + 3, p[1] + y.roundToInt() + 3)
                val chrome = root.descendants.filterIsInstance<NativeDocumentChrome>().single { it.isShown }
                assertNull(chrome.currentDialog)
                for (i in 0 until chrome.childCount) {
                    val overlay = chrome.getChildAt(i); val clip = Rect()
                    if (overlay.isShown && overlay.getLocalVisibleRect(clip)) {
                        val at = IntArray(2).also(overlay::getLocationInWindow)
                        clip.offset(at[0] - overlay.scrollX, at[1] - overlay.scrollY)
                        assertFalse("Selection point under chrome", Rect.intersects(clip, hitWindow))
                    }
                }
                down = SystemClock.uptimeMillis(); pressed = true; dispatch(MotionEvent.ACTION_DOWN)
            }
            SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 100)
            await(scenario, deadline, "actual held selection") { activity ->
                owner(activity, root, reader, epoch, hash)
                pages.hasActiveSelection(epoch) && nativeTestAction(pages, "Copy selected text") != null
            }
            scenario.onActivity { activity ->
                owner(activity, root, reader, epoch, hash)
                dispatch(MotionEvent.ACTION_UP); pressed = false
                nativeTestCopyCrossElement(pages, "First", { evidence.put("clipboardRestored", true) },
                    { evidence.put("sentinelWritten", true) }, { evidence.put("exactCopy", true) }) {
                    owner(activity, root, reader, epoch, hash)
                    assertEquals(dark, reader.effectiveSettings); assertEquals(pose, reader.viewport)
                }
                assertTrue(requireNotNull(nativeTestAction(pages, "Clear text selection"))())
                assertNull(nativeTestAction(pages, "Copy selected text"))
                evidence.put("status", "passed")
            }
        } catch (failure: Throwable) {
            if (pressed) try { scenario.onActivity { dispatch(MotionEvent.ACTION_CANCEL) } }
            catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private fun pdfProbes(): List<Probe> {
        val ink = DocumentColors.palette(dark).foreground
        fun p(name: String, x: Float, y: Float, light: Int, dark: Int = light, half: Float = .65f) =
            Probe(name, x / 128, y / 128, light, dark,
                RectF((x - half) / 128, (y - half) / 128, (x + half) / 128, (y + half) / 128))
        return listOf(p("image-white", 65f, 26f, Color.WHITE), p("image-dark", 111f, 26f, Color.rgb(1, 2, 3)),
            p("image-magenta", 65f, 54f, Color.rgb(240, 0, 128)), p("image-green", 111f, 54f, Color.rgb(0, 136, 32)),
            p("paper-left-top", 63f, 26f, Color.WHITE, Color.BLACK), p("paper-right-top", 113f, 26f, Color.WHITE, Color.BLACK),
            p("paper-left-bottom", 63f, 54f, Color.WHITE, Color.BLACK), p("paper-right-bottom", 113f, 54f, Color.WHITE, Color.BLACK),
            p("stroke", 88f, 96f, Color.BLACK, ink), p("stroke-paper", 88f, 94f, Color.WHITE, Color.BLACK))
    }

    // Diagnostic source pixels, not a committed window frame or an extra qualifying phase.
    // Persist before any probe/color assertion so a failed witness retains its actual raster.
    private fun recordWordOriginalReference(activity: ReaderTestActivity, root: View, reader: ReaderModel,
        epoch: Long, hash: String, base: ReaderPageImage, report: JSONObject, directory: File) {
        fun unchanged() {
            owner(activity, root, reader, epoch, hash)
            assertEquals(original, reader.effectiveSettings); assertEquals(fit, reader.viewport)
            assertFalse(reader.pageLoading); assertFalse(reader.hideMargins)
            assertSame(base, reader.pageImages[0]); assertFalse(base.bitmap.isRecycled)
            assertNull(base.pdfSource); assertNull(base.wordBase)
        }
        unchanged()
        val bitmap = base.bitmap
        val generation = bitmap.generationId
        val file = File(directory, "original-source-reference.png")
        check(file.createNewFile())
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        unchanged()
        assertEquals("Original reference pixels changed while recording", generation, bitmap.generationId)
        report.put("sourceRasterReference", JSONObject()
            .put("scope", "owned Original source raster; not window or rendered qualification")
            .put("mode", original.mode.name).put("page", 0).put("sourceSha256", hash)
            .put("documentId", epoch).put("ownerActivityTag", System.identityHashCode(activity))
            .put("ownerDecorTag", System.identityHashCode(activity.window.decorView))
            .put("baseTag", System.identityHashCode(base)).put("bitmapTag", System.identityHashCode(bitmap))
            .put("bitmapGeneration", generation).put("width", bitmap.width).put("height", bitmap.height)
            .put("png", JSONObject().put("path", "cache/${directory.name}/${file.name}")
                .put("bytes", file.length()).put("sha256", sha(file))))
    }

    private fun wordProbes(bitmap: Bitmap, report: JSONObject): List<Probe> {
        val green = Color.rgb(10, 200, 30)
        var left = bitmap.width; var top = bitmap.height; var right = -1; var bottom = -1
        val row = IntArray(bitmap.width)
        var ink: PointF? = null; var inkBottom = -1
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            for (x in row.indices) {
                if (row[x] == green) { left = minOf(left, x); right = maxOf(right, x); top = minOf(top, y); bottom = maxOf(bottom, y) }
                if (row[x] == Color.BLACK) {
                    inkBottom = maxOf(inkBottom, y)
                    if (ink == null && x >= 4 && y >= 4 && x + 4 < bitmap.width && y + 4 < bitmap.height &&
                        (-1..1).all { dy -> (-1..1).all { dx -> bitmap.getPixel(x + dx, y + dy) == Color.BLACK } })
                        ink = PointF(x.toFloat(), y.toFloat())
                }
            }
        }
        // writeOpaquePictureWindowFixture: 12240 twips / 20 = 612pt page,
        // 1440 / 20 = 72pt left margin; left-aligned inline-only 914400 EMU / 12700 = 72pt image.
        // Image is 32 texels wide, with green [4,28) and an opaque white [0,4) left rim.
        val pagePoints = 612f
        val imageLeft = 72f * bitmap.width / pagePoints
        val imageRight = 144f * bitmap.width / pagePoints
        val rimWidth = (imageRight - imageLeft) * 4f / 32f
        val greenLeft = imageLeft + rimWidth
        val greenRight = imageRight - rimWidth
        val rimInterval = imageLeft to greenLeft
        val paperInterval = (imageLeft - rimWidth) to imageLeft
        val greenInterval = greenLeft to greenRight
        // Floor chooses the pixel containing the authored point, not a pixel inferred
        // from the raster's interpolated green edge. At width612 the rim center is x=76.
        val rimX = ((rimInterval.first + rimInterval.second) / 2).toInt().toFloat()
        val paperX = ((paperInterval.first + paperInterval.second) / 2).toInt().toFloat()
        val greenX = ((greenLeft + greenRight) / 2).toInt().toFloat()
        val geometry = JSONObject().put("bitmapWidth", bitmap.width).put("bitmapHeight", bitmap.height)
            .put("pagePoints", pagePoints).put("imageLeft", imageLeft).put("imageRight", imageRight)
            .put("greenLeft", greenLeft).put("greenRight", greenRight)
            .put("paperLeft", paperInterval.first).put("paperRight", paperInterval.second)
            .put("measuredGreenBounds", JSONArray(listOf(left, top, right + 1, bottom + 1)))
            .put("rimX", rimX).put("paperX", paperX).put("greenX", greenX)
        report.put("wordProbeGeometry", geometry)
        assertTrue("Opaque fixture must contain substantial picture and solid glyph: $geometry",
            right - left >= 20 && bottom - top >= 20 && ink != null)
        assertTrue("Measured green must stay inside the authored image green band: $geometry",
            left >= greenLeft && right + 1 <= greenRight)
        fun p(name: String, x: Float, y: Float, light: Int, dark: Int, radius: Float = 3f,
            horizontalInterval: Pair<Float, Float>? = null): Probe {
            val cx = x.roundToInt(); val cy = y.roundToInt()
            assertTrue("$name reference outside bitmap: $geometry",
                cx >= 3 && cy >= 3 && cx + 3 < bitmap.width && cy + 3 < bitmap.height)
            val r = radius.toInt()
            horizontalInterval?.let { (start, end) ->
                assertTrue("$name 7x7 reference crosses its authored interval: $geometry",
                    cx - r > start && cx + r + 1 < end)
            }
            assertTrue("$name is not a solid authored reference patch: $geometry", (-r..r).all { dy ->
                (-r..r).all { dx -> bitmap.getPixel(cx + dx, cy + dy) == light } })
            return Probe(name, (cx + .5f) / bitmap.width, (cy + .5f) / bitmap.height, light, dark,
                RectF((cx - radius) / bitmap.width, (cy - radius) / bitmap.height,
                    (cx + radius + 1) / bitmap.width, (cy + radius + 1) / bitmap.height),
                fitRadius = if (name == "glyph-ink") 0 else 2)
        }
        // A fit glyph stem may be narrower than five pixels: sample its proven 3x3
        // authored interior at one window pixel at fit, and a full 5x5 patch once
        // enlarged. Both transitions still require the positive ink endpoint.
        // Existing 32x32 picture: green 24x24 center, four white texels on every side.
        val y = (top + bottom) / 2f
        val point = requireNotNull(ink)
        return listOf(p("image-green", greenX, y, green, green, horizontalInterval = greenInterval),
            p("authored-white-rim", rimX, y, Color.WHITE, Color.WHITE, horizontalInterval = rimInterval),
            p("outside-image-paper", paperX, y, Color.WHITE, Color.BLACK, horizontalInterval = paperInterval),
            p("glyph-ink", point.x, point.y, Color.BLACK, DocumentColors.palette(dark).foreground, radius = 1f),
            p("glyph-paper", point.x, inkBottom + 8f, Color.WHITE, Color.BLACK))
    }

    private fun owner(activity: ReaderTestActivity, root: View, reader: ReaderModel, epoch: Long, hash: String) {
        activity.verifyTestDisplay()
        assertSame(activity.window.decorView, root.rootView)
        assertTrue(root.isAttachedToWindow && root.isShown && root.hasWindowFocus())
        assertEquals(epoch, reader.documentId); assertEquals(hash, reader.documentHash)
        assertTrue(reader.readerVisible); assertFalse(reader.textMode); assertFalse(reader.horizontalPages)
        assertFalse(reader.sheetMode); assertNull(reader.error)
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, deadline: Long, label: String,
        observation: JSONObject? = null, ready: (ReaderTestActivity) -> Boolean) {
        val until = minOf(deadline, SystemClock.uptimeMillis() + 10_000)
        while (SystemClock.uptimeMillis() < until) {
            var done = false
            scenario.onActivity { it.verifyTestDisplay(); done = ready(it) }
            if (done) return
            SystemClock.sleep(25)
        }
        throw AssertionError("$label did not settle: $observation")
    }

    private fun matches(a: Int, b: Int) = Color.alpha(a) == 255 &&
        abs(Color.red(a) - Color.red(b)) <= 1 && abs(Color.green(a) - Color.green(b)) <= 1 && abs(Color.blue(a) - Color.blue(b)) <= 1
    private fun sha(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it.toInt() and 255) }
    private companion object { const val PDF_SHA = "15f4faf3ae859672ad85d598d9a745a9ff8e06f123cd412f4305d8be172e9c95" }
}
