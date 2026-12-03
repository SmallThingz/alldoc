package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.MainActivity
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.engine.*
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.io.StringWriter
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real packaged workers, real MainActivity and committed window pixels. No injected producer.
 * Each method is a separate ordinary singleton turn; an unexecuted source proposal proves nothing.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class DiagramReaderPaintNativeTest {
    @get:Rule val persistence = ReaderActivityPersistenceRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val dark = ThemeSettings(ReadingMode.ADAPTIVE, paper = false, tint = false)
    private val original = ThemeSettings(ReadingMode.ORIGINAL, paper = false, tint = false)
    private val paper get() = requireNotNull(DiagramReaderPaper.from(dark))
    private lateinit var report: JSONObject
    private lateinit var directory: File
    private var deadline = 0L

    @Test fun ordinaryMermaidGeneratedDarkZoomCopyAndAuthoredFallback() = qualify("mermaid")
    @Test fun ordinaryGraphvizGeneratedDarkZoomCopyAndAuthoredFallback() = qualify("dot")

    private fun generated(engine: String) = if (engine == "mermaid")
        "flowchart LR\nA[Start] --> B[Review]\n"
        else "digraph { A [label=\"Start\"]; B [label=\"Review\"]; A -> B; }\n"
    private fun authored(engine: String, equalStock: Boolean) = if (engine == "mermaid")
        generated(engine) + if (equalStock) "style A fill:#ECECFF\n" else "style A fill:#20D060,color:#20232a,stroke:#20232a\n"
        else if (equalStock) "digraph { A [label=\"Start\",fontcolor=\"#20232a\"]; B [label=\"Review\"]; A -> B; }\n"
        else "digraph { A [label=\"Start\",style=filled,fillcolor=\"#20D060\",fontcolor=\"#20232a\"]; B [label=\"Review\"]; A -> B; }\n"
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    private fun pixels(bitmap: Bitmap) = IntArray(bitmap.width * bitmap.height).also {
        bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    }
    private fun count(bitmap: Bitmap, color: Int): Int = pixels(bitmap).count { it == color }
    private fun outsidePalette(bitmap: Bitmap): Int {
        var outside = 0
        val palette = paper
        // Exclude only the two-pixel page-outline boundary; the page interior is generated paint.
        // Every opaque anti-aliased blend must stay within both endpoint channels. White islands
        // and dark authored ink cannot pass merely because some other edge has the right color.
        for (y in 2 until bitmap.height - 2) for (x in 2 until bitmap.width - 2) {
            val color = bitmap.getPixel(x, y)
            var invalid = Color.alpha(color) != 255
            for (shift in 0..16 step 8) {
                val a = palette.paper ushr shift and 255
                val b = palette.ink ushr shift and 255
                if ((color ushr shift and 255) !in minOf(a, b)..maxOf(a, b)) invalid = true
            }
            if (invalid) outside++
        }
        return outside
    }
    private fun assertLabelInk(bitmap: Bitmap, labels: PageText) {
        val start = labels.text.indexOf("Start")
        check(start >= 0 && labels.text.indexOf("Start", start + 1) < 0)
        var ink = 0
        for (glyph in labels.glyphs.filter { it.start >= start && it.end <= start + 5 }) {
            val left = kotlin.math.ceil(glyph.left * bitmap.width).toInt().coerceIn(0, bitmap.width)
            val right = kotlin.math.floor(glyph.right * bitmap.width).toInt().coerceIn(0, bitmap.width)
            val top = kotlin.math.ceil(glyph.top * bitmap.height).toInt().coerceIn(0, bitmap.height)
            val bottom = kotlin.math.floor(glyph.bottom * bitmap.height).toInt().coerceIn(0, bitmap.height)
            for (y in top until bottom) for (x in left until right) if (bitmap.getPixel(x, y) == paper.ink) ink++
        }
        assertTrue("Measured Start glyph interiors must contain opaque reader ink, not merely recolored edges", ink >= 8)
    }

    private fun qualify(engine: String) {
        val nonce = requireNotNull(InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce"))
        require(nonce.matches(Regex("[0-9a-f]{32}")))
        OrdinaryMainActivityScope.checkAdmission()
        directory = File(instrumentation.targetContext.cacheDir, "diagram-paint-evidence-$nonce")
        check(directory.mkdir())
        val method = if (engine == "mermaid") "ordinaryMermaidGeneratedDarkZoomCopyAndAuthoredFallback"
            else "ordinaryGraphvizGeneratedDarkZoomCopyAndAuthoredFallback"
        report = JSONObject().put("schema", 1).put("nonce", nonce).put("engine", engine)
            .put("selector", "app.smallthingz.alldoc.ui.DiagramReaderPaintNativeTest#$method")
            .put("sourceSha256", sha(generated(engine).toByteArray()))
            .put("authoredSha256", sha(authored(engine, false).toByteArray()))
            .put("equalStockSha256", sha(authored(engine, true).toByteArray()))
            .put("paper", paper.paper).put("ink", paper.ink).put("captures", JSONArray())
            .put("status", "incomplete").put("imagePixelPreservationQualified", false)
        deadline = SystemClock.uptimeMillis() + 90_000
        var failure: Throwable? = null
        try {
            // Worker thread, ordinary production font/worker binding, no factory or acquired-plan seam.
            nativeContract(engine)
            persistence.runOrdinaryFullscreen { scenario ->
                val extension = if (engine == "mermaid") "mmd" else "gv"
                val file = File(persistence.context.cacheDir, "generated-$nonce.$extension")
                val authoredFile = File(persistence.context.cacheDir, "authored-$nonce.$extension")
                check(file.createNewFile()); file.writeText(generated(engine))
                check(authoredFile.createNewFile()); authoredFile.writeText(authored(engine, false))
                var bodyFailure: Throwable? = null
                try {
                    open(scenario, file, engine, dark)
                    val fit = capture(scenario, "fit", file, dark, 1f, paper.paper, paper.ink)
                    scenario.onActivity { model(it).updateViewport(ViewportState(zoom = 2f)) }
                    capture(scenario, "zoom", file, dark, 2f, paper.paper, paper.ink)
                    scenario.onActivity { model(it).updateViewport(ViewportState()) }
                    val returned = capture(scenario, "fit-return", file, dark, 1f, paper.paper, paper.ink)
                    sameCapture("Returning to the identical fitted plane must not change paint", fit, returned)
                    selectStartAndCopy(scenario, file)
                    // Dismiss only this test's selection before pixel comparison (selection overlay is intentional).
                    scenario.onActivity { activity -> pages(activity).clearActiveSelection(model(activity).documentId) }
                    val selected = capture(scenario, "selected", file, dark, 1f, paper.paper, paper.ink)
                    sameCapture("Label measurement/Copy must preserve the fitted image", fit, selected)
                    scenario.onActivity { model(it).setAppearance(original) }
                    val light = capture(scenario, "original", file, original, 1f, Color.WHITE, null)
                    assertFalse("Original must not silently retain generated dark paint", fit.raster.contentEquals(light.raster))
                    open(scenario, authoredFile, engine, dark)
                    val authoredDark = capture(scenario, "authored-dark", authoredFile, dark, 1f, Color.WHITE, 0xff20d060.toInt())
                    scenario.onActivity { model(it).setAppearance(original) }
                    val authoredOriginal = capture(scenario, "authored-original", authoredFile, original, 1f, Color.WHITE, 0xff20d060.toInt())
                    sameCapture("Explicit paint declines the WHOLE result; no dark paper behind authored ink", authoredOriginal, authoredDark)
                    report.put("fitReturnEqual", true).put("selectionPaintEqual", true).put("authoredWholeOriginalEqual", true)
                        .put("windowFitReturnEqual", true).put("windowSelectionEqual", true).put("windowAuthoredOriginalEqual", true)
                } catch (caught: Throwable) { bodyFailure = caught; throw caught }
                finally {
                    try {
                        assertEquals(report.getString("sourceSha256"), sha(file.readBytes()))
                        assertEquals(report.getString("authoredSha256"), sha(authoredFile.readBytes()))
                        report.put("fixtureBytesPreserved", true)
                        // Persistence rule closes workers first and owns eventual fixture-directory retirement.
                    } catch (cleanup: Throwable) { bodyFailure?.addSuppressed(cleanup) ?: throw cleanup }
                }
            }
            assertEquals(7, report.getJSONArray("captures").length())
            report.put("status", "pass")
        } catch (caught: Throwable) {
            failure = caught
            report.put("failure", "${caught.javaClass.name}: ${caught.message}")
            throw caught
        } finally {
            try {
                val receipt = File(directory, "receipt.json")
                check(receipt.createNewFile()); receipt.writeText(report.toString(2))
                instrumentation.addResults(Bundle().apply {
                    putString("alldoc.diagram.paint.captures", "cache/${directory.name}")
                    putString("alldoc.diagram.paint.receipt", "cache/${directory.name}/receipt.json")
                })
            } catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
        }
    }

    private fun nativeContract(engine: String) {
        val signal = CancellationSignal()
        NativeDiagramRenderSession(instrumentation.targetContext).use { native ->
            native.render(generated(engine), engine, signal, readerPaper = paper).use { graphic ->
                assertEquals("Real typed producer must authorize the bounded generated fixture", paper, graphic.appliedReaderPaper)
                val raster = graphic.rasterWithLabels(640, signal, dark)
                try {
                    assertEquals(paper.paper, raster.bitmap.getPixel(0, 0))
                    assertTrue(count(raster.bitmap, paper.ink) > 8)
                    val labels = requireNotNull(raster.labels)
                    assertTrue(labels.text.contains("Start") && labels.text.contains("Review"))
                    assertLabelInk(raster.bitmap, labels)
                } finally { raster.bitmap.recycle() }
            }
            for (equalStock in listOf(true, false)) {
                native.render(authored(engine, equalStock), engine, signal,
                    DiagramSelectionMode.SELECTION, paper).use { graphic ->
                    assertNull("Author ownership remains author ownership even when RGB equals a generated default", graphic.appliedReaderPaper)
                    val before = graphic.raster(640, signal, original)
                    try {
                        val after = graphic.rasterWithLabels(640, signal, dark)
                        try {
                            assertArrayEquals(pixels(before), pixels(after.bitmap))
                            assertNotNull("Declined paint must not discard otherwise valid Copy geometry", after.labels)
                        } finally { after.bitmap.recycle() }
                    } finally { before.recycle() }
                }
            }
        }
        val document = MarkdownDocument.diagram(generated(engine), engine).toDocument()
            .copy(format = if (engine == "dot") "graphviz" else "mermaid")
        DiagramSession(instrumentation.targetContext, "generated", "application/octet-stream", document, signal).use { session ->
            fun text() = StringWriter().also { session.writeText(it, signal) }.toString()
            fun json() = StringWriter().also { session.writeJson(it, signal) }.toString()
            val beforeText = text(); val beforeJson = json()
            assertEquals(generated(engine), beforeText)
            session.pageAspect(0, dark, signal)
            val fit = session.renderPage(0, 640, dark, signal)
            try {
                val context = requireNotNull(session.pageThemeContext(0, dark, signal))
                val detail = requireNotNull(session.renderRegionWithContext(0,
                    PageRegion(0f, 0f, 1f, 1f, fit.width, fit.height), dark, signal, context))
                try { assertArrayEquals("Same-plane fitted/detail pixels", pixels(fit), pixels(detail)) }
                finally { detail.recycle() }
                val zoom = session.renderPageWithLabels(0, 1280, dark, signal)
                requireNotNull(zoom)
                try {
                    assertEquals(paper.paper, zoom.bitmap.getPixel(0, 0))
                    assertTrue(count(zoom.bitmap, paper.ink) > 8)
                    assertTrue(zoom.labels.text.contains("Start"))
                    assertLabelInk(zoom.bitmap, zoom.labels)
                } finally { zoom.bitmap.recycle() }
            } finally { fit.recycle() }
            assertEquals(beforeText, text()); assertEquals(beforeJson, json())
            report.put("exportTextSha256", sha(beforeText.toByteArray())).put("exportJsonSha256", sha(beforeJson.toByteArray()))
        }
        report.put("actualProducerQualified", true).put("equalRgbDeclined", true)
            .put("nativeDetailEqual", true).put("sourceExportUnchanged", true)
    }

    private fun model(activity: MainActivity) = ViewModelProvider(activity)[ReaderModel::class.java]
    private fun pages(activity: MainActivity) = nativeTestViews(activity.window.decorView)
        .filterIsInstance<NativeReaderPages>().single { it.isShown && it.hasWindowFocus() }
    private fun await(scenario: ActivityScenario<MainActivity>, name: String, ready: (MainActivity) -> Boolean) {
        val until = minOf(deadline, SystemClock.uptimeMillis() + 15_000)
        while (SystemClock.uptimeMillis() < until) {
            var done = false
            scenario.onActivity { activity -> OrdinaryMainActivityScope.verify(activity); assertNull(model(activity).error); done = ready(activity) }
            if (done) return
            SystemClock.sleep(25)
        }
        throw AssertionError("Timed out: $name")
    }
    private fun open(scenario: ActivityScenario<MainActivity>, file: File, engine: String, settings: ThemeSettings) {
        scenario.onActivity { model(it).open(Uri.fromFile(file), mimeHint = if (engine == "dot") "text/vnd.graphviz" else "text/vnd.mermaid") }
        val digest = sha(file.readBytes())
        await(scenario, "actual source admission") { activity -> model(activity).let {
            !it.loading && it.documentHash == digest && it.info?.pageCount == 1 && it.info?.supportsRenderedLabels == true
        } }
        scenario.onActivity { model(it).apply { setAppearance(settings); choosePageView(false); updateViewport(ViewportState()) } }
    }

    private data class Stamp(val epoch: Long, val image: Bitmap, val generation: Int,
        val detail: Bitmap?, val detailGeneration: Int?, val pose: ViewportState, val bounds: Rect,
        val geometry: List<Float>, val settings: ThemeSettings,
        val detailRegion: PageRegion?, val wanted: PageRegion?, val baseWidth: Int, val baseHeight: Int)

    private data class Capture(val raster: IntArray, val window: IntArray, val bounds: Rect)
    private fun sameCapture(message: String, a: Capture, b: Capture) {
        assertArrayEquals("$message (model)", a.raster, b.raster)
        assertEquals("$message (identical committed crop)", a.bounds, b.bounds)
        assertArrayEquals("$message (committed window pixels)", a.window, b.window)
    }

    private fun stamp(activity: MainActivity, file: File, settings: ThemeSettings, zoom: Float): Stamp? {
        val m = model(activity)
        check(m.source == Uri.fromFile(file) && m.readerVisible && !m.textMode && !m.horizontalPages)
        if (m.loading || m.pageLoading || m.effectiveSettings != settings || m.viewport.zoom != zoom) return null
        val p = nativeTestViews(activity.window.decorView).filterIsInstance<NativeReaderPages>()
            .singleOrNull { it.isShown && it.hasWindowFocus() } ?: return null
        if (p.hasPendingAdapterUpdates() || p.isLayoutRequested || p.isComputingLayout) return null
        val raster = m.pageImages[0] ?: return null
        if (p.displayedPageBitmap(0) !== raster.bitmap || p.displayedPagePose(0) != m.viewport) return null
        val g = p.pageGeometry(0) ?: return null
        val row = p.layoutManager?.findViewByPosition(0) ?: return null
        if (row.isLayoutRequested) return null
        val admission = diagramPaintDetailAdmission(m, p.pageVisibleRegion(0))
        report.put("lastReadiness", admission.json().put("baseWidth", raster.bitmap.width)
            .put("baseHeight", raster.bitmap.height).put("scale", g.scale).put("fullHeight", g.fullHeight)
            .put("zoom", zoom))
        if (!admission.ready || !diagramPaintDrawMatches(p, m, raster, admission.detail, g)) return null
        val a = g.itemAt(g.source.left, g.source.top)
        val b = g.itemAt(g.source.right, g.source.bottom)
        val area = RectF(a.x + row.left, a.y + row.top, b.x + row.left, b.y + row.top)
        if (!area.intersect(p.paddingLeft.toFloat(), p.paddingTop.toFloat(),
                (p.width - p.paddingRight).toFloat(), (p.height - p.paddingBottom).toFloat())) return null
        val location = IntArray(2).also(p::getLocationInWindow)
        area.offset(location[0].toFloat(), location[1].toFloat())
        val bounds = Rect(kotlin.math.ceil(area.left).toInt(), kotlin.math.ceil(area.top).toInt(),
            kotlin.math.floor(area.right).toInt(), kotlin.math.floor(area.bottom).toInt())
        if (bounds.width() < 16 || bounds.height() < 16) return null
        val detail = admission.detail?.bitmap
        return Stamp(m.documentId, raster.bitmap, raster.bitmap.generationId, detail, detail?.generationId,
            m.viewport, bounds, listOf(g.source.left, g.source.top, g.source.right, g.source.bottom,
                g.fullHeight, g.centerX, g.centerY, g.scale), settings, admission.detail?.region, admission.wanted,
            raster.bitmap.width, raster.bitmap.height)
    }

    private fun capture(scenario: ActivityScenario<MainActivity>, phase: String, file: File,
        settings: ThemeSettings, zoom: Float, expectedPaper: Int, expectedInk: Int?): Capture {
        report.put("phase", phase)
        await(scenario, "settled $phase") { stamp(it, file, settings, zoom) != null }
        lateinit var root: View
        lateinit var committed: Stamp
        lateinit var committedRaster: IntArray
        scenario.onActivity { root = it.window.decorView }
        val capture = copyOwnedCommittedWindow(scenario, root, phase, { frame: Stamp ->
            // The helper validates this committed stamp on the Activity thread before
            // requesting PixelCopy and checks its full identity again after the copy.
            // Snapshot model pixels here; later PNG encoding may overlap a valid upgrade.
            committed = frame
            committedRaster = pixels(frame.image)
            Rect(frame.bounds)
        },
            minOf(deadline, SystemClock.uptimeMillis() + 10_000), OrdinaryMainActivityScope::verify) {
            stamp(it, file, settings, zoom)
        }
        try {
            val output = File(directory, "$phase.png")
            check(output.createNewFile())
            output.outputStream().use { check(capture.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            val row = JSONObject().put("phase", phase).put("png", output.name).put("pngBytes", output.length())
                .put("pngSha256", sha(output.readBytes())).put("width", capture.width).put("height", capture.height)
                .put("sourceSha256", sha(file.readBytes())).put("zoom", zoom.toDouble()).put("paper", expectedPaper)
                .put("bounds", JSONArray(listOf(committed.bounds.left, committed.bounds.top, committed.bounds.right, committed.bounds.bottom)))
                .put("ink", expectedInk ?: JSONObject.NULL).put("paperPixels", count(capture, expectedPaper))
                .put("inkPixels", expectedInk?.let { count(capture, it) } ?: 0).put("committed", true)
                .put("baseWidth", committed.baseWidth).put("baseHeight", committed.baseHeight)
                .put("detailGeneration", committed.detailGeneration ?: JSONObject.NULL)
                .put("detailRegion", diagramPaintRegionJson(committed.detailRegion))
                .put("wantedRegion", diagramPaintRegionJson(committed.wanted)).put("settledDetail", true)
                .put("outsidePalettePixels", if (expectedPaper == paper.paper) outsidePalette(capture) else JSONObject.NULL)
            // Preserve the PNG and observed counts BEFORE assertions, including failures.
            report.getJSONArray("captures").put(row)
            assertTrue("Committed $phase contains opaque expected paper", row.getInt("paperPixels") >= 16)
            if (expectedInk != null) assertTrue("Committed $phase contains unchanged expected ink/author paint", row.getInt("inkPixels") >= 8)
            if (expectedPaper == paper.paper) assertEquals("No white islands or out-of-palette paint in generated $phase",
                0, row.getInt("outsidePalettePixels"))
            return Capture(committedRaster, pixels(capture), Rect(committed.bounds))
        } finally { capture.recycle() }
    }

    private fun selectStartAndCopy(scenario: ActivityScenario<MainActivity>, file: File) {
        var down = 0L
        var held: PointF? = null
        lateinit var p: NativeReaderPages
        var primary: Throwable? = null
        fun event(action: Int, point: PointF): Boolean {
            val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
            e.source = InputDevice.SOURCE_TOUCHSCREEN
            return try { p.dispatchTouchEvent(e) } finally { e.recycle() }
        }
        try {
            scenario.onActivity { activity ->
                requireNotNull(stamp(activity, file, dark, 1f)); p = pages(activity)
                val row = requireNotNull(p.layoutManager?.findViewByPosition(0))
                val rect = Rect().also { assertTrue(row.getLocalVisibleRect(it)) }
                val point = PointF(row.left + rect.exactCenterX(), row.top + rect.exactCenterY())
                down = SystemClock.uptimeMillis(); held = point
                assertTrue(event(MotionEvent.ACTION_DOWN, point))
            }
            await(scenario, "real native label publication") { model(it).pageImages[0]?.renderedLabels != null }
            scenario.onActivity { activity ->
                event(MotionEvent.ACTION_CANCEL, requireNotNull(held)); held = null
                p.clearActiveSelection(model(activity).documentId)
                val labels = requireNotNull(model(activity).pageImages[0]?.renderedLabels)
                assertLabelInk(requireNotNull(model(activity).pageImages[0]).bitmap, labels)
                val point = requireNotNull(labels.glyphs.asSequence().map {
                    PointF((it.left + it.right) / 2f, (it.top + it.bottom) / 2f)
                }.firstOrNull { nativePageWordSelection(0, labels, it)?.text == "Start" })
                val g = requireNotNull(p.pageGeometry(0))
                val row = requireNotNull(p.layoutManager?.findViewByPosition(0))
                val item = g.itemAt(point.x, point.y * g.fullHeight)
                val visible = Rect().also { assertTrue(row.getLocalVisibleRect(it)) }
                assertTrue(visible.contains(item.x.toInt(), item.y.toInt()))
                val touch = PointF(row.left + item.x, row.top + item.y)
                down = SystemClock.uptimeMillis(); held = touch
                assertTrue(event(MotionEvent.ACTION_DOWN, touch))
            }
            await(scenario, "native Start selection") { p.hasActiveSelection(model(it).documentId) && nativeTestAction(p, "Copy selected text") != null }
            scenario.onActivity { activity ->
                assertTrue(event(MotionEvent.ACTION_UP, requireNotNull(held))); held = null
                nativeTestCopyCrossElement(p, "Start", onRestored = { report.put("clipboardRestored", true) },
                    onExactCopy = { report.put("exactCopyVerified", true).put("copiedText", "Start") }) {
                    OrdinaryMainActivityScope.verify(activity)
                    requireNotNull(stamp(activity, file, dark, 1f))
                    assertSame(model(activity).pageImages[0]?.bitmap, p.displayedPageBitmap(0))
                }
            }
        } catch (caught: Throwable) { primary = caught; throw caught }
        finally {
            held?.let { point -> try { scenario.onActivity { if (p.isAttachedToWindow) event(MotionEvent.ACTION_CANCEL, point) } }
                catch (cleanup: Throwable) { primary?.addSuppressed(cleanup) ?: throw cleanup } }
        }
    }
}
