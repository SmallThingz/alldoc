package app.smallthingz.alldoc.ui

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.drawable.BitmapDrawable
import android.os.CancellationSignal
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.engine.*
import app.smallthingz.alldoc.fonts.DocumentFontSnapshot
import app.smallthingz.alldoc.fonts.FontFaceMetadata
import app.smallthingz.alldoc.fonts.ManagedFontFace
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.Collections

/** Real Kotlin sessions, SVG rasters and row acceptance; only the native producer is a fixture.
 * Authored source tests, not evidence of an executed producer or physical reader qualification.
 */
@RunWith(AndroidJUnit4::class)
class DiagramReaderCohortTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val dark = ThemeSettings(ReadingMode.ADAPTIVE, paper = false, tint = false)
    private val paper get() = requireNotNull(DiagramReaderPaper.from(dark))
    private val signal get() = CancellationSignal()
    private fun source(engine: String) = if (engine == "dot") "digraph { A -> B }"
        else "flowchart LR\nA[Alpha] --> B[Beta]"
    private fun pixels(bitmap: Bitmap) = IntArray(bitmap.width * bitmap.height).also {
        bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    }

    private inner class Producer(val engine: String, val selectedStatus: String?,
        val geometryAvailable: Boolean = true) {
        val modes = Collections.synchronizedList(mutableListOf<DiagramSelectionMode>())
        val svg = if (engine == "dot") """<svg xmlns="http://www.w3.org/2000/svg" width="100" height="100" viewBox="0 0 100 100"><g class="graph"><g class="node"><path d="M25 25 H50 V75 H25 Z" fill="#20232a" stroke="none"/></g></g></svg>"""
            else InstrumentationRegistry.getInstrumentation().context.assets.open("flow-a1/layout.svg")
                .bufferedReader().use { it.readText() }
        val width = if (engine == "dot") 100f else 552f
        val height = if (engine == "dot") 100f else 64f
        private fun plan(status: String?): JSONObject? = status?.let {
            JSONObject(paper.wire()).put("status", it).put("applied", false)
                .put("backend", if (engine == "dot") "graphviz" else "mermaid")
                .put("policy", if (engine == "dot") DiagramReaderPaint.DOT_POLICY else DiagramReaderPaint.MERMAID_POLICY)
                .put("svgSha256", MessageDigest.getInstance("SHA-256").digest(svg.toByteArray(Charsets.UTF_8)).toHexString())
                .also { value -> if (engine == "dot") value.put("stockInkOffsets", JSONArray(
                    Regex("(?:fill|stroke)=\"(#20232a)\"").findAll(svg).map { match ->
                        svg.substring(0, match.groups[1]!!.range.first).toByteArray(Charsets.UTF_8).size
                    }.toList())) }
        }
        fun payload(status: String?) = DiagramSvgPayload.fromString(svg).withReaderPaint(plan(status), paper, engine) {}
        private fun geometry(): DiagramTextGeometry {
            val wire = JSONObject().put("version", 1).put("scope", "RENDERED_LABELS")
                .put("order", "PAINT_ORDER").put("status", if (geometryAvailable) "available" else "unavailable")
                .put("reasons", if (geometryAvailable) JSONArray() else JSONArray(listOf("no_supported_visible_labels")))
            if (geometryAvailable) wire.put("text", "A").put("clusters", JSONArray().put(JSONObject()
                .put("start", 0).put("end", 1).put("left", .25).put("top", .25)
                .put("right", .50).put("bottom", .75).put("rtl", false)))
                .put("viewBox", JSONArray(listOf(if (engine == "dot") 0 else 4,
                    if (engine == "dot") 0 else 4, width, height)))
            return DiagramTextGeometry.read(wire)
        }
        fun owner() = NativeDiagramRenderSession(context, acquirePlan = { capturedPlan() },
            renderNative = { _, _, _, _, _, mode ->
                modes += mode
                // This is precisely the divergent producer contract: normal could qualify dark,
                // while selected has valid labels but an explicit Original or absent paint plan.
                DiagramGraphic(payload(if (mode == DiagramSelectionMode.NONE) "planned" else selectedStatus),
                    width, height, textGeometry = if (mode == DiagramSelectionMode.SELECTION) geometry() else null)
            })
        fun assertNormalCouldBeDark() {
            assertEquals("Control must qualify, so fallback is not passing via a broken validator", paper,
                payload("planned").appliedReaderPaper)
            DiagramGraphic(payload("planned"), width, height).use { graphic ->
                val bitmap = graphic.raster(320, signal, dark)
                try { assertEquals(paper.paper, bitmap.getPixel(0, 0)) } finally { bitmap.recycle() }
            }
        }
    }

    @Test fun standaloneDeclinedSelectedPaintKeepsCopyAndOneFitDetailCohort() {
        for (engine in listOf("dot", "mermaid")) for (status in listOf("original", null, "planned")) {
            val producer = Producer(engine, status)
            producer.assertNormalCouldBeDark()
            val document = MarkdownDocument.diagram(source(engine), engine).toDocument()
                .copy(format = if (engine == "dot") "graphviz" else "mermaid")
            DiagramSession(context, "owned", "application/octet-stream", document, signal,
                nativeSessionFactory = { producer.owner() }).use { session ->
                // Production ReaderModel asks for appearance-aware aspect BEFORE its first fit.
                val aspect = session.pageAspect(0, dark, signal)
                assertEquals(producer.height / producer.width, aspect, 0f)
                assertEquals(listOf(DiagramSelectionMode.SELECTION), producer.modes.toList())
                val fit = session.renderPage(0, 320, dark, signal)
                try {
                    assertEquals(listOf(DiagramSelectionMode.SELECTION), producer.modes.toList())
                    val expectedPaper = if (status == "planned") paper.paper else Color.WHITE
                    assertEquals(expectedPaper, fit.getPixel(0, 0))
                    val fittedContext = requireNotNull(session.pageThemeContext(0, dark, signal))
                    session.pageAspect(0, signal) // Must not evict the dark-request/Original-result cohort.
                    val detail = requireNotNull(session.renderRegionWithContext(0,
                        PageRegion(0f, 0f, 1f, 1f, fit.width, fit.height), dark, signal, fittedContext))
                    try { assertArrayEquals(pixels(fit), pixels(detail)) } finally { detail.recycle() }
                    val selected = requireNotNull(session.renderPageWithLabels(0, 320, dark, signal))
                    try {
                        assertArrayEquals(pixels(fit), pixels(selected.bitmap))
                        val word = requireNotNull(nativePageWordSelection(0, selected.labels, PointF(.375f, .5f)))
                        assertEquals("A", word.text)
                        assertEquals("A", selected.labels.text.substring(word.startOffset, word.endOffset))
                    } finally { selected.bitmap.recycle() }
                    val zoom = session.renderPage(0, 640, dark, signal)
                    try {
                        assertEquals(expectedPaper, zoom.getPixel(0, 0))
                        val selectedZoom = requireNotNull(session.renderPageWithLabels(0, 640, dark, signal))
                        try {
                            assertArrayEquals(pixels(zoom), pixels(selectedZoom.bitmap))
                            assertEquals("A", requireNotNull(nativePageWordSelection(0, selectedZoom.labels, PointF(.375f, .5f))).text)
                        } finally { selectedZoom.bitmap.recycle() }
                    } finally { zoom.recycle() }
                    assertEquals("Fit, aspect, detail, zoom and Copy reuse one producer result", 1, producer.modes.size)
                } finally { fit.recycle() }
            }
        }
    }

    @Test fun markdownDeclinedSelectedPaintAcceptsWordWithoutChangingImageAndReacquiresSameCohort() {
        for (engine in listOf("dot", "mermaid")) for (status in listOf("original", null, "planned")) {
            val producer = Producer(engine, status)
            producer.assertNormalCouldBeDark()
            producer.owner().use { owner ->
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                try {
                    launchReaderTestActivity().use { scenario ->
                        lateinit var row: NativeMarkdownDiagramRow
                        lateinit var root: FrameLayout
                        val diagram = MarkdownDocument.parse("```$engine\n${source(engine)}\n```").diagrams().single()
                        fun bind() = row.bind(1L, diagram, false, false, 1f, paper.ink, paper.paper,
                            true, dark, {}, {})
                        fun await(label: String, condition: () -> Boolean) {
                            val until = SystemClock.elapsedRealtime() + 10_000L
                            while (true) {
                                var ready = false
                                scenario.onActivity { ready = condition() }
                                if (ready) return
                                assertTrue("Timed out: $label", SystemClock.elapsedRealtime() < until)
                                SystemClock.sleep(20)
                            }
                        }
                        fun bitmap() = (row.selectionImage.drawable as? BitmapDrawable)?.bitmap
                        scenario.onActivity { activity ->
                            root = FrameLayout(activity)
                            row = NativeMarkdownDiagramRow(activity, scope, HorizontalScrollView(activity).apply { addView(TextView(activity)) })
                            row.nativeSession = { owner }
                            root.addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                FrameLayout.LayoutParams.WRAP_CONTENT))
                            activity.setContentView(root)
                            bind()
                        }
                        try {
                            await("initial coherent fit") { bitmap() != null && row.hasWindowFocus() &&
                                row.selectionImage.requestLabels != null && !row.isLayoutRequested &&
                                !row.selectionImage.isLayoutRequested && row.selectionImage.visibleBitmapBounds() != null }
                            var before = IntArray(0)
                            scenario.onActivity {
                                before = pixels(requireNotNull(bitmap()))
                                assertEquals(if (status == "planned") paper.paper else Color.WHITE, requireNotNull(bitmap()).getPixel(0, 0))
                                assertEquals(listOf(DiagramSelectionMode.SELECTION), producer.modes.toList())
                                // The production public input callback; no private-method invocation or seeded acceptance.
                                assertTrue(requireNotNull(row.selectionImage.requestLabels).invoke(PointF(.375f, .5f)))
                            }
                            await("accepted word and labels") { row.selectionImage.hasLabelSelection && row.selectionImage.labelPage != null }
                            scenario.onActivity {
                                assertEquals("A", requireNotNull(row.selectionImage.labelPage).text)
                                assertEquals("Selected: A", androidx.core.view.ViewCompat.getStateDescription(row.selectionImage)?.toString())
                                assertArrayEquals(before, pixels(requireNotNull(bitmap())))
                                assertEquals("A small retained SVG must not launch a second selected producer", 1, producer.modes.size)
                                val clipboard = row.context.getSystemService(ClipboardManager::class.java)
                                val priorClip = clipboard.primaryClip
                                try {
                                    assertTrue(row.selectionImage.performAccessibilityAction(AccessibilityNodeInfo.ACTION_COPY, null))
                                    assertEquals("A", requireNotNull(clipboard.primaryClip).getItemAt(0).text.toString())
                                } finally {
                                    if (priorClip == null) clipboard.clearPrimaryClip() else clipboard.setPrimaryClip(priorClip)
                                }
                                row.setActive(false) // Existing eviction route, no private cache mutation.
                                row.setActive(true)
                            }
                            await("same cohort after eviction") { producer.modes.size == 2 && bitmap() != null &&
                                row.selectionImage.requestLabels != null && !row.isLayoutRequested &&
                                !row.selectionImage.isLayoutRequested && row.selectionImage.visibleBitmapBounds() != null }
                            scenario.onActivity {
                                assertEquals(listOf(DiagramSelectionMode.SELECTION, DiagramSelectionMode.SELECTION), producer.modes.toList())
                                assertArrayEquals(before, pixels(requireNotNull(bitmap())))
                                assertTrue(requireNotNull(row.selectionImage.requestLabels).invoke(PointF(.375f, .5f)))
                            }
                            await("Copy after cohort reacquisition") { row.selectionImage.hasLabelSelection }
                            scenario.onActivity {
                                assertEquals("A", requireNotNull(row.selectionImage.labelPage).text)
                                assertArrayEquals(before, pixels(requireNotNull(bitmap())))
                            }
                        } finally { scenario.onActivity { row.release(); root.removeAllViews() } }
                    }
                } finally { scope.cancel() }
            }
        }
    }

    @Test fun unavailableOptionalGeometryKeepsTheOriginalSceneDrawable() {
        val producer = Producer("dot", null, geometryAvailable = false)
        producer.owner().use { owner ->
            owner.render(source("dot"), "dot", signal, readerPaper = paper).use { graphic ->
                val fit = graphic.raster(320, signal, dark)
                try {
                    assertEquals(Color.WHITE, fit.getPixel(0, 0))
                    assertEquals(0xff20232a.toInt(), fit.getPixel(110, 150))
                    val selected = graphic.rasterWithLabels(320, signal, dark)
                    try { assertNull(selected.labels); assertArrayEquals(pixels(fit), pixels(selected.bitmap)) }
                    finally { selected.bitmap.recycle() }
                } finally { fit.recycle() }
            }
        }
    }

    private fun capturedPlan(): DiagramFontPlan {
        // The owned empty-use font plan follows DiagramRegionTest; no font file is read.
        val directory = File("owned-unread-reader-paper-fonts")
        val sha = "b".repeat(64)
        val face = ManagedFontFace(File(directory, "unused.ttf"), sha,
            FontFaceMetadata("Owned baseline", "Regular", 400, false, 0))
        return DocumentFontSnapshot("a".repeat(64), directory, File(directory, "manifest"), listOf(face)) {}.use {
            DiagramFontPlan.capture(it, DiagramFontPolicy(listOf(face.metadata.family)),
                mapOf(sha to setOf(DiagramFontOrigin.BUNDLED)))
        }
    }
}
