package app.smallthingz.alldoc.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.MainActivity
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Job
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.ceil
import kotlin.math.floor

/** Positioned-text ODP only: real parser/model, completed draw + PixelCopy and visible Copy. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class ReaderOdpDarkWindowTest {
    @get:Rule val persistence = ReaderActivityPersistenceRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val original = ThemeSettings(ReadingMode.ORIGINAL, paper = false, tint = false)
    private val dark = ThemeSettings(ReadingMode.ADAPTIVE, paper = false, tint = false)
    private val fit = ViewportState()
    private val zoom = ViewportState(zoom = 2f, centerX = .25f, centerY = .35f)
    private val page = 1
    private val expectedText = "Read without interruption\nNormal view scrolls from top to bottom.\nAllDoc / 2 of 5"
    private val sourceSha = "4557a10437cf64b95991351d72e89478b65ebffd96e8c423ab12012bbb85edc1"
    private lateinit var directory: File
    private lateinit var report: JSONObject
    private lateinit var reference: PageText
    private var captureDiagnostic: JSONObject? = null
    private var probes = emptyList<Probe>()
    private var darkFitWidth = 0
    private val unoccludedProbeNames = listOf("heading-Read", "body-bottom")
    private data class SelectionPixelReference(val stamp: Stamp, val pixels: Map<String, IntArray>)
    private var selectionPixelReference: SelectionPixelReference? = null
    private data class Probe(val name: String, val source: RectF, val originalInk: Int?)
    private data class Stamp(val epoch: Long, val publication: Long, val base: Bitmap, val baseGeneration: Int,
        val detail: Bitmap?, val detailGeneration: Int?, val detailRegion: String?, val pose: ViewportState,
        val bounds: Rect, val rois: List<Rect>, val geometry: List<Float>, val selected: Boolean, val refinement: String,
        val text: PageText, val selectionOcclusions: List<Rect>)

    @Test fun positionedOdpKeepsContrastingInkAtDarkFitZoomAndVisibleCopy() {
        val nonce = requireNotNull(InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce"))
        require(nonce.matches(Regex("[a-f0-9]{32}")))
        OrdinaryMainActivityScope.checkAdmission()
        directory = File(instrumentation.targetContext.cacheDir, "odp-dark-window-$nonce")
        check(directory.mkdir())
        report = JSONObject().put("schema", 1).put("nonce", nonce).put("status", "incomplete")
            .put("selector", "ReaderOdpDarkWindowTest#positionedOdpKeepsContrastingInkAtDarkFitZoomAndVisibleCopy")
            .put("page", page).put("sourceSha256", sourceSha).put("expectedText", expectedText)
            .put("zoomDriver", "ReaderModel.updateViewport").put("captures", JSONArray())
            .put("copiedText", JSONObject.NULL).put("copiedWords", JSONArray())
        var failure: Throwable? = null
        try {
            persistence.runOrdinaryFullscreen { scenario ->
                val bytes = instrumentation.targetContext.assets.open("examples/office/office-guide.odp").use { it.readBytes() }
                assertEquals(sourceSha, sha(bytes))
                val file = File(persistence.context.cacheDir, "positioned-$nonce.odp")
                check(file.createNewFile()); file.writeBytes(bytes)
                val keeper = File(directory, "fixture.odp")
                check(keeper.createNewFile()); keeper.writeBytes(bytes)
                report.put("sourceBytes", bytes.size)
                var bodyFailure: Throwable? = null
                try {
                    scenario.onActivity { model(it).open(Uri.fromFile(file), mimeHint = "application/vnd.oasis.opendocument.presentation") }
                    await(scenario, "positioned ODP admission") { model(it).let { m ->
                        !m.loading && m.documentHash == sourceSha && m.info?.pageCount == 5 &&
                            m.info?.fidelity == "POSITIONED_TEXT" && m.info?.reflowable == false
                    } }
                    scenario.onActivity { model(it).apply {
                        setAppearance(original); choosePageView(false)
                        goToPage(this@ReaderOdpDarkWindowTest.page, fromPageControl = true); updateViewport(fit)
                        requestPageText(this@ReaderOdpDarkWindowTest.page, documentId)
                    } }
                    await(scenario, "Original positioned publication") { activity ->
                        val m = model(activity)
                        m.requestPageText(page, m.documentId)
                        val publication = stamp(activity, file, original, fit) ?: return@await false
                        // Consume the text and its displayed geometry in the same UI callback.
                        reference = publication.text
                        assertEquals(expectedText, reference.text)
                        fun word(name: String, value: String, top: Float, bottom: Float, ink: Int): Probe {
                            val start = expectedText.indexOf(value)
                            val rows = reference.boxes.filter { it.start < start + value.length && it.end > start }
                            assertTrue(rows.isNotEmpty())
                            assertTrue(rows.all { it.left >= .053f && it.right <= .912f && it.top >= top && it.bottom < bottom })
                            return Probe(name, RectF(rows.minOf { it.left }, rows.minOf { it.top },
                                rows.maxOf { it.right }, rows.maxOf { it.bottom }), ink)
                        }
                        // Known authored frame bands from this unchanged real fixture. Never locate probes in Dark pixels.
                        probes = listOf(word("heading-Read", "Read", .126f, .318f, 0xff235d75.toInt()),
                            word("body-Normal", "Normal", .380f, .700f, 0xff202124.toInt()),
                            Probe("paper", RectF(.06f, .33f, .16f, .35f), null),
                            word("body-bottom", "bottom.", .380f, .700f, 0xff202124.toInt()))
                        report.put("sourceProbes", JSONArray(probes.map { p -> JSONObject().put("name", p.name)
                            .put("rect", JSONArray(listOf(p.source.left, p.source.top, p.source.right, p.source.bottom))) }))
                        true
                    }
                    capture(scenario, file, original, fit, "original-fit")
                    scenario.onActivity { model(it).setAppearance(dark) }
                    capture(scenario, file, dark, fit, "dark-fit")
                    scenario.onActivity { darkFitWidth = requireNotNull(model(it).pageImages[page]).bitmap.width
                        model(it).updateViewport(zoom) }
                    capture(scenario, file, dark, zoom, "dark-zoom")
                    selectNormal(scenario, file)
                    capture(scenario, file, dark, zoom, "selected-before-copy", checkPaint = false)
                    scenario.onActivity { activity ->
                        copyVisible(pages(activity), activity.window.decorView, "Normal") {
                            OrdinaryMainActivityScope.verify(activity)
                            requireNotNull(stamp(activity, file, dark, zoom))
                        }
                        assertTrue(requireNotNull(nativeTestAction(pages(activity), "Clear text selection"))())
                    }
                    capture(scenario, file, dark, zoom, "dark-zoom-after-copy")
                    scenario.onActivity { model(it).apply { updateViewport(fit); setAppearance(original) } }
                    capture(scenario, file, original, fit, "original-fit-return")
                } catch (caught: Throwable) { bodyFailure = caught; throw caught }
                finally {
                    try {
                        assertArrayEquals(bytes, file.readBytes()); assertArrayEquals(bytes, keeper.readBytes())
                        report.put("fixtureBytesPreserved", true)
                    } catch (cleanup: Throwable) { bodyFailure?.addSuppressed(cleanup) ?: throw cleanup }
                }
            }
            assertEquals(6, report.getJSONArray("captures").length())
            assertEquals("Normal", report.getString("copiedText"))
            report.put("status", "pass")
        } catch (caught: Throwable) {
            failure = caught
            report.put("failure", "${caught.javaClass.name}: ${caught.message}")
            captureDiagnostic?.let { report.put("captureDiagnostic", it) }
            throw caught
        } finally {
            selectionPixelReference = null
            try {
                val output = File(directory, "receipt.json")
                check(output.createNewFile()); output.writeText(report.toString(2))
                instrumentation.addResults(Bundle().apply {
                    putString("alldoc.odp.dark.captures", "cache/${directory.name}")
                    putString("alldoc.odp.dark.receipt", "cache/${directory.name}/receipt.json")
                })
            } catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
        }
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    private fun model(activity: MainActivity) = ViewModelProvider(activity)[ReaderModel::class.java]
    private fun pages(activity: MainActivity) = nativeTestViews(activity.window.decorView)
        .filterIsInstance<NativeReaderPages>().single { it.isShown && it.hasWindowFocus() }
    private fun await(scenario: ActivityScenario<MainActivity>, name: String, ready: (MainActivity) -> Boolean) {
        val until = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < until) {
            var done = false
            scenario.onActivity { OrdinaryMainActivityScope.verify(it); assertNull(model(it).error); done = ready(it) }
            if (done) return
            SystemClock.sleep(25)
        }
        throw AssertionError("Timed out: $name")
    }

    private fun stamp(activity: MainActivity, file: File, settings: ThemeSettings, pose: ViewportState,
        observation: JSONObject? = null): Stamp? {
        fun pending(reason: String): Stamp? {
            observation?.put("status", "pending")?.put("reason", reason)
            return null
        }
        val m = model(activity)
        observation?.put("documentId", m.documentId)?.put("loading", m.loading)?.put("pageLoading", m.pageLoading)
            ?.put("page", m.page)?.put("settingsMatch", m.effectiveSettings == settings)?.put("poseMatch", m.viewport == pose)
            ?.put("textPresent", m.pageText[page] != null)?.put("basePresent", m.pageImages[page] != null)
        check(m.source == Uri.fromFile(file) && m.readerVisible && !m.textMode && !m.horizontalPages)
        check(m.documentHash == sourceSha && m.info?.fidelity == "POSITIONED_TEXT" && m.info?.pageCount == 5)
        if (m.loading || m.pageLoading || m.page != page || m.effectiveSettings != settings || m.viewport != pose) return pending("model-not-ready")
        val p = nativeTestViews(activity.window.decorView).filterIsInstance<NativeReaderPages>()
            .singleOrNull { it.isShown && it.hasWindowFocus() } ?: return pending("focused-pages-unavailable")
        observation?.put("pendingAdapterUpdates", p.hasPendingAdapterUpdates())
            ?.put("pagesLayoutRequested", p.isLayoutRequested)?.put("computingLayout", p.isComputingLayout)
        if (p.hasPendingAdapterUpdates() || p.isLayoutRequested || p.isComputingLayout) return pending("pages-layout-pending")
        val base = m.pageImages[page] ?: return pending("base-unavailable")
        val text = m.pageText[page] ?: return pending("text-unavailable")
        val g = p.pageGeometry(page) ?: return pending("geometry-unavailable")
        observation?.put("rotation", g.rotation)?.put("baseWrapper", System.identityHashCode(base))
            ?.put("baseBitmap", System.identityHashCode(base.bitmap))?.put("baseGeneration", base.bitmap.generationId)
            ?.put("displayedBaseMatches", p.displayedPageBitmap(page) === base.bitmap)
            ?.put("displayedPoseMatches", p.displayedPagePose(page) == pose)
        if (g.rotation != 0 || p.displayedPageBitmap(page) !== base.bitmap || p.displayedPagePose(page) != pose)
            return pending("displayed-base-or-pose-mismatch")
        assertEquals(9f / 16f, g.fullHeight, .001f)
        val raw = StringWriter().also { p.dumpPageFrame("", PrintWriter(it)) }.toString()
        if (!raw.startsWith("alldocPageFrame=")) return pending("draw-diagnostics-unavailable")
        val frame = JSONObject(raw.substringAfter('='))
        if (observation != null) {
            val diagnosticRows = frame.getJSONArray("pages")
            val matchingRows = (0 until diagnosticRows.length()).map(diagnosticRows::getJSONObject)
                .filter { it.getInt("page") == page }
            // Finite last observation only: one page row, not a growing event log or bitmap/text payload.
            observation.put("frame", JSONObject().put("documentEpoch", frame.opt("documentEpoch"))
                .put("publicationEpoch", frame.opt("publicationEpoch")).put("disposed", frame.opt("disposed"))
                .put("shown", frame.opt("shown")).put("attached", frame.opt("attached"))
                .put("matchingPageRows", matchingRows.size)
                .put("pageRow", matchingRows.firstOrNull() ?: JSONObject.NULL))
        }
        if (!readerVisibleDrawsCompleted(frame, m.documentId, listOf(page))) return pending("current-completed-draw-unavailable")
        val rows = frame.getJSONArray("pages")
        val drawn = (0 until rows.length()).map(rows::getJSONObject).single { it.getInt("page") == page }
            .getJSONObject("draw").getJSONObject("lastCompletedImageDraw")
        if (drawn.getJSONObject("base").getInt("wrapperTag") != System.identityHashCode(base)) return pending("completed-base-wrapper-mismatch")
        val placed = drawn.getJSONObject("geometry")
        val geometry = listOf(g.source.left, g.source.top, g.source.right, g.source.bottom,
            g.fullHeight, g.centerX, g.centerY, g.scale)
        val keys = listOf("sourceLeft", "sourceTop", "sourceRight", "sourceBottom", "fullHeight", "centerX", "centerY", "scale")
        observation?.put("geometryBits", JSONArray(geometry.map { it.toRawBits() }))
        if (keys.indices.any { placed.getJSONObject(keys[it]).getInt("rawBits") != geometry[it].toRawBits() }) return pending("completed-geometry-mismatch")
        val wanted = p.pageVisibleRegion(page)
        val detail = m.pageDetails[page]
        val tile = drawn.optJSONObject("detail")
        observation?.put("wantedRegion", wanted?.toString() ?: JSONObject.NULL)
            ?.put("detailRegion", detail?.region?.toString() ?: JSONObject.NULL)
            ?.put("detailWrapper", detail?.let(System::identityHashCode) ?: JSONObject.NULL)
            ?.put("detailBitmap", detail?.bitmap?.let(System::identityHashCode) ?: JSONObject.NULL)
            ?.put("detailGeneration", detail?.bitmap?.generationId ?: JSONObject.NULL)
            ?.put("baseWidth", base.bitmap.width)?.put("darkFitWidth", darkFitWidth)
        if (wanted != null) {
            if (detail == null || tile == null || !pageDetailCovers(detail.region, wanted, 1) ||
                tile.getInt("wrapperTag") != System.identityHashCode(detail) ||
                tile.getJSONObject("bitmap").getInt("identityTag") != System.identityHashCode(detail.bitmap) ||
                tile.getJSONObject("bitmap").getInt("generationId") != detail.bitmap.generationId) return pending("required-detail-mismatch")
        } else if (detail != null || tile != null) return pending("unexpected-detail")
        if (pose.zoom > 1f && detail == null && base.bitmap.width <= darkFitWidth) return pending("zoom-refinement-unavailable")
        val row = p.layoutManager?.findViewByPosition(page) ?: return pending("page-row-unavailable")
        if (row.isLayoutRequested) return pending("page-row-layout-pending")
        val at = IntArray(2).also(row::getLocationInWindow)
        val bounds = Rect().also { if (!row.getLocalVisibleRect(it)) return pending("visible-bounds-unavailable") }.apply { offset(at[0], at[1]) }
        observation?.put("bounds", bounds.toShortString())
        val rois = probes.map { probe ->
            val a = g.itemAt(probe.source.left, probe.source.top * g.fullHeight)
            val b = g.itemAt(probe.source.right, probe.source.bottom * g.fullHeight)
            Rect(floor(at[0] + a.x).toInt(), floor(at[1] + a.y).toInt(), ceil(at[0] + b.x).toInt(), ceil(at[1] + b.y).toInt())
                .also { if (it.width() < 5 || it.height() < 5 || !bounds.contains(it)) {
                    observation?.put("rejectedProbe", probe.name)?.put("rejectedRoi", it.toShortString())
                    return pending("probe-outside-visible-bounds")
                } }
        }
        val selected = p.hasActiveSelection(m.documentId)
        val selectionOcclusions = if (selected) {
            // Observe actual toolbar/handle bounds in the same main-thread stamp. Their
            // movement invalidates the helper's strict pre/post-copy equality as well.
            val toolbar = nativeTestViews(activity.window.decorView).singleOrNull {
                it.isShown && it.accessibilityPaneTitle?.toString() == "Text selection actions"
            } ?: return pending("selection-toolbar-unavailable")
            if (toolbar.isLayoutRequested) return pending("selection-toolbar-layout-pending")
            val toolbarBounds = nativeTestBounds(toolbar)?.let { Rect().also(it::roundOut) }
                ?: return pending("selection-toolbar-bounds-unavailable")
            // Include a conservative shadow/AA margin, not just the surface's layout box.
            val halo = ceil(toolbar.elevation * 2f + 2f * toolbar.resources.displayMetrics.density).toInt()
            toolbarBounds.inset(-halo, -halo)
            val normal = Rect(rois[probes.indexOfFirst { it.name == "body-Normal" }]).apply { inset(-2, -2) }
            val provider = nativeTestSelectionHandleProvider(row) ?: return pending("selection-handles-unavailable")
            val screen = IntArray(2).also(row::getLocationOnScreen)
            val handles = (1..2).map { id ->
                val node = provider.createAccessibilityNodeInfo(id) ?: return pending("selection-handle-unavailable")
                try {
                    if (!node.isVisibleToUser || node.contentDescription?.toString() !=
                        "Selection ${if (id == 1) "start" else "end"} handle") return pending("selection-handle-not-visible")
                    Rect().also(node::getBoundsInScreen).apply {
                        offset(at[0] - screen[0], at[1] - screen[1])
                        inset(-2, -2)
                    }
                } finally { @Suppress("DEPRECATION") node.recycle() }
            }
            listOf(toolbarBounds, normal) + handles
        } else emptyList()
        observation?.put("status", "ready")
        return Stamp(m.documentId, frame.getLong("publicationEpoch"), base.bitmap, base.bitmap.generationId,
            detail?.bitmap, detail?.bitmap?.generationId, detail?.region?.toString(), pose, bounds, rois, geometry,
            selected, if (pose.zoom == 1f) "fit" else if (detail != null) "drawn-detail" else "larger-base",
            text, selectionOcclusions)
    }

    /** Main-thread observation only: never cancel, join, lock or schedule model work. */
    private fun pendingPagePublications(reader: ReaderModel): List<String> {
        check(Looper.myLooper() == Looper.getMainLooper())
        fun field(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.get(owner)
        val pending = listOf("rendering", "detailing").filter { name ->
            val task = requireNotNull(field(reader, name))
            task.javaClass.getDeclaredMethod("getRunning").apply { isAccessible = true }.invoke(task) as Boolean
        }.toMutableList()
        // Explicit text completion can defer optional raster work while rendering is idle.
        if ((field(reader, "selectionResume") as Job?)?.isActive == true) pending += "selectionResume"
        if (reader.documentFontsRefreshing) pending += "documentFontsRefreshing"
        return pending
    }

    private fun capture(scenario: ActivityScenario<MainActivity>, file: File, settings: ThemeSettings,
        pose: ViewportState, phase: String, checkPaint: Boolean = true) {
        report.put("phase", phase)
        val diagnostics = JSONObject().put("phase", phase).put("helperReturned", false)
        captureDiagnostic = diagnostics // Published only on failure; successful report schema is unchanged.
        var probeStage = "preparation"
        var probeSequence = 0
        fun ready(activity: MainActivity): Stamp? {
            val m = model(activity)
            val observation = JSONObject().put("phase", phase).put("stage", probeStage)
                .put("sequence", ++probeSequence).put("status", "entered")
                .put("textPresentBeforeRequest", m.pageText[page] != null)
            diagnostics.put("lastProbe", observation)
            // Preparation may reacquire text; strict committed-frame probes only observe it.
            val requestText = probeStage == "preparation"
            observation.put("textRequestIssued", requestText)
            if (requestText) m.requestPageText(page, m.documentId)
            observation.put("textPresentAfterRequest", m.pageText[page] != null)
            assertFalse("This positioned ODP must not publish selection-owned label rasters",
                m.info?.supportsRenderedLabels == true)
            val pending = pendingPagePublications(m)
            observation.put("pendingPagePublications", JSONArray(pending))
            if (pending.isNotEmpty()) {
                observation.put("status", "pending").put("reason", "page-publication-work-pending")
                return null
            }
            val publication = stamp(activity, file, settings, pose, observation) ?: return null
            val current = publication.text
            assertEquals(expectedText, current.text)
            assertEquals("Theme/zoom must preserve measured source word geometry", reference.boxes, current.boxes)
            assertEquals("Theme/zoom must preserve measured source glyph geometry", reference.glyphs, current.glyphs)
            return publication
        }
        lateinit var root: View
        lateinit var committed: Stamp
        await(scenario, phase) { activity ->
            if (ready(activity) == null) return@await false
            root = activity.window.decorView
            assertTrue("Committed-window regression requires hardware acceleration", root.isHardwareAccelerated)
            true
        }
        probeStage = "pre-copy"
        val bitmap = copyOwnedCommittedWindow(scenario, root, phase, { value: Stamp ->
            committed = value
            // This callback follows the helper's strict pre-request equality check.
            diagnostics.put("acceptedProbe", diagnostics.getJSONObject("lastProbe"))
            probeStage = "post-copy"
            Rect(value.bounds)
        }, SystemClock.uptimeMillis() + 10_000, OrdinaryMainActivityScope::verify, stamp = ::ready)
        diagnostics.put("helperReturned", true)
        try {
            val output = File(directory, "$phase.png")
            check(output.createNewFile()); output.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            val samples = JSONArray()
            val record = JSONObject().put("phase", phase).put("png", output.name).put("sha256", sha(output.readBytes()))
                .put("bytes", output.length()).put("width", bitmap.width).put("height", bitmap.height)
                .put("documentId", committed.epoch).put("publication", committed.publication).put("committed", true)
                .put("zoom", pose.zoom.toDouble()).put("selected", committed.selected).put("paintAsserted", checkPaint)
                .put("geometry", JSONArray(committed.geometry)).put("refinement", committed.refinement)
                .put("detailRegion", committed.detailRegion ?: JSONObject.NULL).put("samples", samples)
                .put("status", "captured-unscored").put("baseWidth", committed.base.width)
                .put("darkFitBaseWidth", darkFitWidth)
                .put("windowCrop", JSONArray(listOf(committed.bounds.left, committed.bounds.top,
                    committed.bounds.right, committed.bounds.bottom)))
            report.getJSONArray("captures").put(record) // Retain pixels and observations before asserting their oracle.
            assertEquals("$phase selection state", phase == "selected-before-copy", committed.selected)
            val paper = if (settings.mode == ReadingMode.ORIGINAL) 0xffFFFFFF.toInt() else 0xff000000.toInt()
            for ((index, probe) in probes.withIndex()) {
                val roi = Rect(committed.rois[index]).apply { offset(-committed.bounds.left, -committed.bounds.top) }
                val ink = if (settings.mode == ReadingMode.ORIGINAL) probe.originalInk else probe.originalInk?.let { 0xffEEEEEE.toInt() }
                var inkCount = 0; var paperCount = 0; var paperMaxDelta = 0
                var observedInk: Int? = null; var observedPaper: Int? = null
                for (y in roi.top until roi.bottom) for (x in roi.left until roi.right) {
                    val actual = bitmap.getPixel(x, y)
                    val paperDelta = delta(actual, paper)
                    if (paperDelta <= 3) { paperCount++; observedPaper = actual }
                    paperMaxDelta = maxOf(paperMaxDelta, paperDelta)
                    if (ink != null && delta(actual, ink) <= 4) { inkCount++; observedInk = actual }
                }
                val area = roi.width() * roi.height()
                val contrast = if (observedInk != null && observedPaper != null)
                    ColorUtils.calculateContrast(observedInk, observedPaper) else 0.0
                samples.put(JSONObject().put("name", probe.name).put("roi", JSONArray(listOf(roi.left, roi.top, roi.right, roi.bottom)))
                    .put("expectedInk", ink ?: JSONObject.NULL).put("expectedPaper", paper).put("inkPixels", inkCount)
                    .put("paperPixels", paperCount).put("area", area).put("paperMaxDelta", paperMaxDelta).put("contrast", contrast))
                if (checkPaint) {
                    if (ink == null) assertTrue("$phase blank slide paper differs: $paperMaxDelta", paperMaxDelta <= 3)
                    else {
                        assertTrue("$phase ${probe.name} lacks the expected opaque glyph color", inkCount >= maxOf(12, area / 100))
                        assertTrue("$phase ${probe.name} lacks the expected paper", paperCount >= area / 5)
                        assertTrue("$phase ${probe.name} measured ink/paper contrast: $contrast", contrast >= 4.5)
                    }
                }
            }
            if (phase == "dark-zoom") {
                assertTrue(checkPaint && !committed.selected)
                // Baseline regions have already passed the authored ink/paper oracle above.
                // Keep exact captured pixels, never a crop redrawn through the page painter.
                selectionPixelReference = SelectionPixelReference(committed, unoccludedProbeNames.associateWith { name ->
                    regionPixels(bitmap, localProbe(committed, name))
                })
            }
            if (phase == "selected-before-copy") assertUnoccludedSelectionPixels(bitmap, committed, record)
            record.put("status", if (checkPaint) "paint-and-geometry-pass" else "selection-unoccluded-text-pixel-pass")
        } finally { bitmap.recycle() }
    }

    private fun localProbe(stamp: Stamp, name: String): Rect =
        Rect(stamp.rois[probes.indexOfFirst { it.name == name }.also { check(it >= 0) }]).apply {
            offset(-stamp.bounds.left, -stamp.bounds.top)
        }

    private fun regionPixels(bitmap: Bitmap, region: Rect): IntArray {
        check(region.width() > 0 && region.height() > 0 && Rect(0, 0, bitmap.width, bitmap.height).contains(region))
        return IntArray(region.width() * region.height()).also {
            bitmap.getPixels(it, 0, region.width(), region.left, region.top, region.width(), region.height())
        }
    }

    private fun assertUnoccludedSelectionPixels(bitmap: Bitmap, current: Stamp, record: JSONObject) {
        val saved = requireNotNull(selectionPixelReference) { "A scored dark-zoom baseline is required" }
        val before = saved.stamp
        assertFalse(before.selected); assertTrue(current.selected)
        assertEquals(before.epoch, current.epoch)
        assertSame("Selection must retain the comparison's base raster", before.base, current.base)
        assertEquals(before.baseGeneration, current.baseGeneration)
        assertSame(before.detail, current.detail)
        assertEquals(before.detailGeneration, current.detailGeneration)
        assertEquals(before.detailRegion, current.detailRegion)
        assertEquals(before.pose, current.pose)
        assertEquals(before.bounds, current.bounds)
        assertEquals(before.geometry, current.geometry)
        assertEquals(before.rois, current.rois)
        assertEquals(4, current.selectionOcclusions.size)
        // Publication epochs may differ between two captures; each capture still uses
        // the unchanged strict equality bookends. Raster/geometry identity above is exact.
        val results = JSONArray()
        record.put("unoccludedSelectionPixels", results).put("outsideSelectionPixelsAsserted", false)
            .put("selectionOcclusionsInWindow", JSONArray(current.selectionOcclusions.map {
                JSONArray(listOf(it.left, it.top, it.right, it.bottom))
            }))
        for (name in unoccludedProbeNames) {
            val roi = localProbe(current, name)
            val windowRoi = Rect(roi).apply { offset(current.bounds.left, current.bounds.top) }
            assertTrue("$name must be outside selection, both handles, toolbar and shadow margin",
                current.selectionOcclusions.none { Rect.intersects(it, windowRoi) })
            val expected = requireNotNull(saved.pixels[name])
            val actual = regionPixels(bitmap, roi)
            assertEquals(expected.size, actual.size)
            val changed = expected.indices.count { expected[it] != actual[it] }
            results.put(JSONObject().put("name", name).put("roi", JSONArray(listOf(roi.left, roi.top, roi.right, roi.bottom)))
                .put("pixels", expected.size).put("changedPixels", changed)
                .put("baseline", "dark-zoom").put("oracle", "exact captured ARGB equality outside observed occlusions"))
            assertTrue("$name baseline must be opaque", expected.all { it ushr 24 == 255 })
            assertEquals("Selection changed unoccluded $name pixels", 0, changed)
        }
        record.put("outsideSelectionPixelsAsserted", true)
        selectionPixelReference = null
    }

    private fun delta(a: Int, b: Int): Int = (0..24 step 8).maxOf { shift ->
        kotlin.math.abs((a ushr shift and 255) - (b ushr shift and 255))
    }

    private fun selectNormal(scenario: ActivityScenario<MainActivity>, file: File) {
        var held: PointF? = null
        var down = 0L
        lateinit var p: NativeReaderPages
        var failure: Throwable? = null
        fun event(action: Int, point: PointF): Boolean {
            val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
            e.source = InputDevice.SOURCE_TOUCHSCREEN
            return try { p.dispatchTouchEvent(e) } finally { e.recycle() }
        }
        try {
            scenario.onActivity { activity ->
                requireNotNull(stamp(activity, file, dark, zoom)); p = pages(activity)
                assertNull(nativeTestAction(p, "Copy selected text"))
                val box = probes.single { it.name == "body-Normal" }.source
                val g = requireNotNull(p.pageGeometry(page))
                val row = requireNotNull(p.layoutManager?.findViewByPosition(page))
                val point = g.itemAt(box.centerX(), box.centerY() * g.fullHeight)
                val visible = Rect().also { assertTrue(row.getLocalVisibleRect(it)) }
                assertTrue(visible.contains(point.x.toInt(), point.y.toInt()))
                held = PointF(row.left + point.x, row.top + point.y); down = SystemClock.uptimeMillis()
                assertTrue(event(MotionEvent.ACTION_DOWN, requireNotNull(held)))
            }
            await(scenario, "real held ODP word selection") { p.hasActiveSelection(model(it).documentId) }
            scenario.onActivity { assertTrue(event(MotionEvent.ACTION_UP, requireNotNull(held))); held = null }
            await(scenario, "visible enabled Copy") { activity ->
                nativeTestTextAction(activity.window.decorView, "Copy")?.let { it.isEnabled && it.isClickable } == true
            }
        } catch (caught: Throwable) { failure = caught; throw caught }
        finally {
            held?.let { point -> try { scenario.onActivity { if (p.isAttachedToWindow) event(MotionEvent.ACTION_CANCEL, point) } }
                catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup } }
        }
    }

    // Local adaptation of nativeTestCopyCrossElement: same clipboard ownership/restoration,
    // but activates the shown production toolbar button rather than an accessibility action.
    private fun copyVisible(pages: NativeReaderPages, root: View, expected: String, assertOwner: () -> Unit) {
        assertOwner()
        val clipboard = requireNotNull(pages.context.getSystemService(ClipboardManager::class.java))
        val original = clipboard.primaryClip
        check(original != null || !clipboard.hasPrimaryClip()) { "The original clipboard could not be read safely" }
        check(original?.let { clip -> (0 until clip.itemCount).all {
            val item = clip.getItemAt(it)
            item.uri == null && item.intent == null && item.text != null
        } } != false) { "A restorable plain-text clipboard is required" }
        val button = requireNotNull(nativeTestTextAction(root, "Copy"))
        check(button.isEnabled && button.isClickable && nativeTestBounds(button) != null)
        val action = { button.performClick() }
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
            val prior = clipboard.primaryClip
            check(nativeTestSameRestorableClip(original, prior) &&
                original?.description?.timestamp == prior?.description?.timestamp &&
                (prior != null || !clipboard.hasPrimaryClip())) { "Clipboard changed before the range test's first write" }
            val sentinelClip = ClipData.newPlainText(sentinel, sentinel).apply {
                description.extras = PersistableBundle().apply { putString(NATIVE_READER_COPY_TEST_MARKER, sentinelMarker) }
            }
            attemptedSentinel = true
            clipboard.setPrimaryClip(sentinelClip)
            report.put("clipboardSentinelWritten", true)
            assertOwner()
            val marker = requireNotNull(clipboard.primaryClip)
            check(marked(marker, sentinelMarker) && matches(marker, sentinel, sentinel)) { "Clipboard changed before Copy" }
            val writtenAt = marker.description.timestamp
            sentinelTime = writtenAt
            val copied = pages.withSelectionCopyMarkerForTest(copyMarker) { action() }
            val result = clipboard.primaryClip
            val observedResultTime = result?.takeIf { marked(it, copyMarker) }?.description?.timestamp
            resultTime = observedResultTime
            if (!copied || observedResultTime == null || observedResultTime < writtenAt ||
                !matches(result, "Document text", expected))
                fail("Copy must produce the exact authored range in a new plain-text clip: " +
                    nativeTestRangeCopyReadback(copied, result, sentinel, writtenAt, expected))
            report.put("visibleCopyVerified", true).put("copiedText", expected)
            report.getJSONArray("copiedWords").put(expected)
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            if (attemptedSentinel) try {
                assertOwner()
                val current = clipboard.primaryClip
                val timestamp = current?.description?.timestamp
                // A write may have reached Android before an exception prevented its first readback.
                val ownSentinel = marked(current, sentinelMarker) && (sentinelTime == null || timestamp == sentinelTime)
                val ownResult = marked(current, copyMarker) && (resultTime == null || timestamp == resultTime)
                check(ownSentinel || ownResult) { "Clipboard ownership changed; current contents preserved" }
                if (original == null) clipboard.clearPrimaryClip() else clipboard.setPrimaryClip(original)
                check(nativeTestSameRestorableClip(original, clipboard.primaryClip) &&
                    (original != null || !clipboard.hasPrimaryClip())) { "Clipboard restoration readback differs" }
                report.put("clipboardRestored", true)
            } catch (cleanup: Throwable) {
                primaryFailure?.addSuppressed(cleanup) ?: throw cleanup
            }
        }
    }
}
