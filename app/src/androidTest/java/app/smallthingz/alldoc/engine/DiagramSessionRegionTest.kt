package app.smallthingz.alldoc.engine

import android.content.Context
import android.graphics.Bitmap
import android.os.CancellationSignal
import android.os.OperationCanceledException
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.RegionThemeContext
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiagramSessionRegionTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val original = ThemeSettings(ReadingMode.ORIGINAL)
    private val adaptive = ThemeSettings(ReadingMode.ADAPTIVE)
    private val appearances = ReadingMode.entries.map { ThemeSettings(it) } +
        ImageTreatment.entries.filter { it != ImageTreatment.AUTO }.map { adaptive.copy(imageTreatment = it) }
    private val document = MarkdownDocument.diagram("Owned vector detail fixture", "mermaid")
        .toDocument().copy(format = "mermaid")

    private fun graphic(onRasterReady: ((CancellationSignal) -> Unit)? = null) = DiagramGraphic("""<svg xmlns="http://www.w3.org/2000/svg" width="512" height="257" viewBox="0 0 512 256">
        <rect width="512" height="256" fill="#ffffff"/>
        <rect x="16" y="12" width="480" height="4" fill="#000000"/>
        <rect x="128" y="64" width="240" height="144" fill="#8c78b0"/>
        <text x="148" y="138" font-family="sans-serif" font-size="24" fill="#ffffff">Owned detail</text>
        <path d="M32 230 H480 M470 220 L480 230 L470 240" fill="none" stroke="#000000" stroke-width="2"/>
    </svg>""", 512f, 257f, onRasterReady = onRasterReady)

    private fun session(render: (Context, String, String, CancellationSignal) -> DiagramGraphic = { _, _, _, _ -> graphic() }) =
        DiagramSession(context, "owned.mmd", "text/vnd.mermaid", document, CancellationSignal(), render)

    private fun pixels(bitmap: Bitmap) = IntArray(bitmap.width * bitmap.height).also {
        bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    }

    @Test fun stockTreemapStrokeReceiptOnlyChangesTheOwnedAdaptiveDraw() {
        val xml = """<svg xmlns="http://www.w3.org/2000/svg" id="treemap" aria-roledescription="treemap"
            width="320" height="160" viewBox="0 0 320 160"><g class="treemapContainer">
            <rect x="4" y="4" width="152" height="152" fill="#ffff78" fill-opacity="0.6"/>
            <rect x="164" y="4" width="152" height="152" fill="#8787ff" fill-opacity="0.6"/>
            <g class="treemapLeafGroup leaf0x"><rect class="treemapLeaf" x="18" y="18" width="124" height="124"
              fill="#ffff78" fill-opacity="0.3" stroke="#ffff78" stroke-width="4"/></g>
            <g class="treemapLeafGroup leaf1x"><rect class="treemapLeaf" x="178" y="18" width="124" height="124"
              fill="#8787ff" fill-opacity="0.3" stroke="#8787ff" stroke-width="4"/></g></g></svg>"""
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(xml.toByteArray()).toHexString()
        val receipt = org.json.JSONObject().put("version", 1).put("svgSha256", digest)
        val plain = DiagramSvgPayload.fromString(xml)
        assertSame(plain, plain.withStockTreemapStrokes(org.json.JSONObject().put("version", 1)
            .put("svgSha256", "0".repeat(64))) {})
        val other = DiagramSvgPayload.fromString(xml.replace("aria-roledescription=\"treemap\"", "aria-roledescription=\"flowchart\""))
        val otherDigest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(xml.replace("aria-roledescription=\"treemap\"", "aria-roledescription=\"flowchart\"").toByteArray()).toHexString()
        assertSame(other, other.withStockTreemapStrokes(org.json.JSONObject().put("version", 1)
            .put("svgSha256", otherDigest)) {})
        val proved = plain.withStockTreemapStrokes(receipt) {}
        assertNotSame(plain, proved)
        val signal = CancellationSignal()
        DiagramGraphic(proved, 320f, 160f).use { graphic ->
            val originalRaster = graphic.raster(320, signal, original)
            val after = graphic.raster(320, signal, adaptive)
            val originalAgain = graphic.raster(320, signal, original)
            val before = originalRaster
            try {
                assertArrayEquals(pixels(originalRaster), pixels(originalAgain))
                val whole = PageRegion(0f, 0f, 1f, 1f, 320, 160)
                val detail = graphic.rasterRegion(whole, 320, 160, signal, adaptive)
                try { assertArrayEquals(pixels(after), pixels(detail)) }
                finally { detail.recycle() }
                for (column in intArrayOf(0, 160)) {
                    assertEquals(before.getPixel(column + 30, 80), after.getPixel(column + 30, 80))
                    assertEquals(before.getPixel(column + 10, 80), after.getPixel(column + 10, 80))
                    val oldStroke = before.getPixel(column + 18, 80)
                    val stroke = after.getPixel(column + 18, 80)
                    assertNotEquals(oldStroke, stroke)
                }
                for (y in 0 until 160) for (x in 0 until 320) {
                    val localX = x % 160
                    val strokeBand = localX in 15..145 && y in 15..145 &&
                        (localX <= 21 || localX >= 139 || y <= 21 || y >= 139)
                    if (!strokeBand) assertEquals("Outside stock stroke at ($x, $y)", before.getPixel(x, y), after.getPixel(x, y))
                }
            } finally {
                listOf(originalRaster, originalAgain, after)
                    .filterNot(Bitmap::isRecycled).forEach(Bitmap::recycle)
            }
        }
    }

    @Test fun nativeMermaidSelectionReusesPaintedFlowchartAndLeavesUnsupportedDiagramsReadable() {
        val signal = CancellationSignal()
        fun open(source: String) = DiagramSession(context, "owned-selection.mmd", "text/vnd.mermaid",
            MarkdownDocument.diagram(source, "mermaid").toDocument().copy(format = "mermaid"), signal)

        val flowchart = "flowchart LR\n A[Office] -->|Review| B[Ready]\n"
        open(flowchart).use { session ->
            assertTrue(session.info.supportsRenderedLabels)
            assertFalse("Label geometry must not become eager page text", session.info.supportsPageText)
            assertNull(session.pageText(0, signal))
            val before = session.renderPage(0, 640, original, signal)
            try {
                val cancelled = CancellationSignal().apply { cancel() }
                assertThrows(OperationCanceledException::class.java) {
                    session.renderPageWithLabels(0, before.width, original, cancelled)
                }
                val selected = requireNotNull(session.renderPageWithLabels(0, before.width, original, signal))
                try {
                    assertEquals(before.width, selected.bitmap.width)
                    assertEquals(before.height, selected.bitmap.height)
                    assertArrayEquals(pixels(before), pixels(selected.bitmap))
                    val labels = selected.labels
                    assertEquals(PageTextScope.RENDERED_LABELS, labels.scope)
                    assertFalse("Measured Mermaid labels remain partial", labels.complete)
                    assertTrue(labels.text.lines().containsAll(listOf("Office", "Review", "Ready")))
                    val reviewStart = labels.text.indexOf("Review")
                    val glyph = labels.glyphs.first { it.start == reviewStart }
                    val hit = android.graphics.PointF((glyph.left + glyph.right) / 2, (glyph.top + glyph.bottom) / 2)
                    val word = requireNotNull(app.smallthingz.alldoc.ui.nativePageWordSelection(0, labels, hit))
                    assertEquals("Review", word.text)
                    assertFalse(word.canSelectAll)
                    assertNull(app.smallthingz.alldoc.ui.nativePageAllSelection(0, labels))
                    assertTrue(session.bodyText(signal).contains("A[Office] -->|Review| B[Ready]"))
                } finally { selected.bitmap.recycle() }
            } finally { before.recycle() }
        }
        open("sequenceDiagram\n Alice->>Bob: Hello\n").use { session ->
            val before = session.renderPage(0, 640, original, signal)
            try {
                assertNull(session.renderPageWithLabels(0, before.width, original, signal))
                assertFalse(before.isRecycled)
                val ordinary = session.renderPage(0, before.width, original, signal)
                try { assertArrayEquals(pixels(before), pixels(ordinary)) } finally { ordinary.recycle() }
            } finally { before.recycle() }
        }
    }

    @Test fun authoredGanttPaintSurvivesAllAppearancesAndFittedDetail() {
        val assets = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context.assets
        val source = assets.open("gantt-basic/input.mmd").bufferedReader().use { it.readText() }
        val svg = assets.open("gantt-basic/layout.svg").bufferedReader().use { it.readText() }
        val signal = CancellationSignal()
        val gantt = MarkdownDocument.diagram(source, "mermaid").toDocument().copy(format = "mermaid")
        DiagramSession(context, "owned.mmd", "text/vnd.mermaid", gantt, signal,
            { _, _, _, _ -> DiagramGraphic(svg, 800f, 124f) }).use { chart ->
            val raw = DiagramGraphic(svg, 800f, 124f).use { it.raster(640, signal) }
            try {
                val expected = pixels(raw)
                val whole = PageRegion(0f, 0f, 1f, 1f, raw.width, raw.height)
                for (appearance in appearances) {
                    val base = chart.renderPage(0, raw.width, appearance, signal)
                    try {
                        assertArrayEquals(appearance.toString(), expected, pixels(base))
                        val policy = requireNotNull(chart.pageThemeContext(0, appearance, signal))
                        val detail = requireNotNull(chart.renderRegionWithContext(0, whole, appearance, signal, policy))
                        try { assertArrayEquals(appearance.toString(), expected, pixels(detail)) }
                        finally { detail.recycle() }
                    } finally { base.recycle() }
                }
            } finally { raw.recycle() }
        }
    }

    @Test fun allAppearancesReplayTheExactFittedViewportAndKeepThePublishedBase() {
        val signal = CancellationSignal()
        session().use { session ->
            assertFalse(session.supportsPageRegions)
            val raw = graphic().use { it.raster(101, signal) }
            try {
                val expected = pixels(raw)
                val whole = PageRegion(0f, 0f, 1f, 1f, 101, 51)
                val zoom = PageRegion(.125f, .25f, .625f, .75f, 211, 107)
                val zoomPixels = graphic().use { graphic ->
                    val tile = graphic.rasterRegion(zoom, 101, 51, signal)
                    try { pixels(tile) } finally { tile.recycle() }
                }
                for (settings in appearances) {
                    val base = session.renderPage(0, 101, settings, signal)
                    try {
                        assertEquals(101, base.width)
                        assertEquals(51, base.height)
                        assertArrayEquals(settings.toString(), expected, pixels(base))
                        val policy = requireNotNull(session.pageThemeContext(0, settings, signal))
                        assertEquals(base.width, policy.width)
                        assertEquals(base.height, policy.height)
                        assertNotNull(policy.vectorSource)
                        assertTrue(policy.byteCount <= RegionThemeContext.MAX_BYTE_COUNT)
                        for ((region, wanted) in listOf(whole to expected, zoom to zoomPixels)) {
                            val detail = requireNotNull(session.renderRegionWithContext(0, region, settings, signal, policy))
                            try {
                                assertEquals(region.width, detail.width)
                                assertEquals(region.height, detail.height)
                                assertArrayEquals(settings.toString(), wanted, pixels(detail))
                            } finally { detail.recycle() }
                        }
                        assertFalse(base.isRecycled)
                    } finally { base.recycle() }
                }
            } finally { raw.recycle() }
        }
    }

    @Test fun fitsKeepTheirDimensionsAcrossLaterRendersAndRejectOtherSettingsOrSources() {
        val signal = CancellationSignal()
        val cancelled = CancellationSignal().apply { cancel() }
        val region = PageRegion(0f, 0f, 1f, 1f, 101, 51)
        session().use { session ->
            session().use { other ->
                for (settings in appearances) {
                    val base = session.renderPage(0, 101, settings, signal)
                    try {
                        val policy = requireNotNull(session.pageThemeContext(0, settings, signal))
                        other.renderPage(0, 101, settings, signal).recycle()
                        val foreign = requireNotNull(other.pageThemeContext(0, settings, signal))
                        assertNull(session.renderRegionWithContext(0, region, settings, signal, foreign))
                        val changedSettings = settings.copy(paper = !settings.paper)
                        assertNull(session.renderRegionWithContext(0, region, changedSettings, signal, policy))
                        assertNull(session.renderRegion(0, region, settings, signal))
                        session.renderPage(0, 102, changedSettings, signal).recycle()
                        assertNull(session.pageThemeContext(0, settings, signal))
                        assertThrows(OperationCanceledException::class.java) {
                            session.renderRegionWithContext(0, region, settings, cancelled, policy)
                        }
                        val oldDetail = requireNotNull(session.renderRegionWithContext(0, region, settings, signal, policy))
                        try { assertArrayEquals(settings.toString(), pixels(base), pixels(oldDetail)) }
                        finally { oldDetail.recycle() }
                        assertFalse(base.isRecycled)
                    } finally { base.recycle() }
                }
            }
        }
    }

    @Test fun foreignCopiedResampledAndOlderBitmapsCannotPublishAFit() {
        val signal = CancellationSignal()
        val region = PageRegion(0f, 0f, 1f, 1f, 101, 51)
        session().use { session ->
            session().use { other ->
                for (settings in appearances) {
                    val earlier = session.renderPage(0, 101, original, signal)
                    val latest = session.renderPage(0, 101, original, signal)
                    try {
                        val foreign = other.renderPage(0, 101, original, signal)
                        val copied = requireNotNull(latest.copy(Bitmap.Config.ARGB_8888, true))
                        val resized = Bitmap.createScaledBitmap(latest, 50, 25, true)
                        try {
                            for (unowned in listOf(foreign, copied, resized, earlier)) {
                                val expected = pixels(unowned)
                                val mapped = session.themePage(0, unowned, settings, signal)
                                assertSame(unowned, mapped)
                                assertArrayEquals(expected, pixels(mapped))
                                assertNull(session.pageThemeContext(0, settings, signal))
                                assertNull(session.renderRegionWithContext(0, region, settings, signal, null))
                            }
                            assertSame(latest, session.themePage(0, latest, settings, signal))
                            val fit = requireNotNull(session.pageThemeContext(0, settings, signal))
                            assertEquals(101, fit.width)
                            assertEquals(51, fit.height)
                        } finally {
                            listOf(foreign, copied, resized).filterNot(Bitmap::isRecycled).forEach(Bitmap::recycle)
                        }
                    } finally { earlier.recycle(); latest.recycle() }
                }
            }
        }
    }

    @Test fun cancellationAtRasterHandoffDoesNotPublishFit() {
        val cancelled = CancellationSignal()
        val signal = CancellationSignal()
        session { _, _, _, _ -> graphic { it.cancel() } }.use { session ->
            assertThrows(OperationCanceledException::class.java) {
                session.renderPage(0, 101, adaptive, cancelled)
            }
            assertTrue(cancelled.isCanceled)
            assertNull(session.pageThemeContext(0, adaptive, signal))
            val base = session.renderPage(0, 101, adaptive, signal)
            try {
                val fit = requireNotNull(session.pageThemeContext(0, adaptive, signal))
                val whole = PageRegion(0f, 0f, 1f, 1f, base.width, base.height)
                val detail = requireNotNull(session.renderRegionWithContext(0, whole, adaptive, signal, fit))
                try { assertArrayEquals(pixels(base), pixels(detail)) }
                finally { detail.recycle() }
            } finally { base.recycle() }
        }
    }

    @Test fun failedOrCancelledRenderingRecoversWithoutChangingSourceOrOwningPriorBitmaps() {
        val signal = CancellationSignal()
        var calls = 0
        val session = session { _, _, _, _ ->
            if (calls++ == 0) throw IOException("Owned first-render failure")
            graphic()
        }
        val text = session.text(signal)
        val json = session.json(signal)
        val region = PageRegion(.25f, .25f, .75f, .75f, 512, 256)
        var retained: Bitmap? = null
        try {
            assertThrows(IOException::class.java) { session.renderPage(0, 1024, adaptive, signal) }
            assertNull(session.pageThemeContext(0, adaptive, signal))
            val base = session.renderPage(0, 1024, adaptive, signal)
            retained = base
            val expected = pixels(base)
            val policy = requireNotNull(session.pageThemeContext(0, adaptive, signal))
            val cancelled = CancellationSignal().apply { cancel() }
            assertThrows(OperationCanceledException::class.java) {
                session.renderRegionWithContext(0, region, adaptive, cancelled, policy)
            }
            val recovered = requireNotNull(session.renderRegionWithContext(0, region, adaptive, signal, policy))
            recovered.recycle()
            assertEquals("Region reuse does not parse the source again", 2, calls)
            assertEquals(text, session.text(signal))
            assertEquals(json, session.json(signal))
            session.close()
            assertThrows(IllegalStateException::class.java) {
                session.renderRegionWithContext(0, region, adaptive, signal, policy)
            }
            assertThrows(IllegalStateException::class.java) { session.pageThemeContext(0, adaptive, signal) }
            assertFalse("Published base bitmaps remain caller-owned after close", base.isRecycled)
            assertArrayEquals(expected, pixels(base))
        } finally { session.close(); retained?.takeUnless { it.isRecycled }?.recycle() }
    }
}
