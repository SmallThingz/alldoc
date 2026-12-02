package app.smallthingz.alldoc.engine

import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.InterruptedIOException
import java.security.MessageDigest

class DiagramReaderPaintTest {
    private val dark = ThemeSettings(ReadingMode.ADAPTIVE, paper = false, tint = false)
    private val request get() = requireNotNull(DiagramReaderPaper.from(dark))
    private val dot = """<svg xmlns="http://www.w3.org/2000/svg" width="100" height="50" viewBox="0 0 100 50"><g class="graph"><title>Ω😀 #20232a</title><g class="node"><ellipse cx="20" cy="20" rx="15" ry="10" fill="none" stroke="#20232a"/><text x="20" y="20" fill="#20232a">#20232a 😀</text></g></g></svg>"""
    private fun bytes(s: String) = s.toByteArray(Charsets.UTF_8)
    private fun hash(s: String) = MessageDigest.getInstance("SHA-256").digest(bytes(s)).toHexString()
    private fun slots(s: String) = Regex("(?:fill|stroke)=\"(#20232a)\"").findAll(s).map {
        bytes(s.substring(0, it.groups[1]!!.range.first)).size
    }.toList()
    private fun plan(s: String, engine: String = "dot", r: DiagramReaderPaper = request): JSONObject =
        JSONObject(r.wire()).put("status", "planned").put("applied", false)
            .put("backend", if (engine == "dot") "graphviz" else "mermaid")
            .put("policy", if (engine == "dot") DiagramReaderPaint.DOT_POLICY else DiagramReaderPaint.MERMAID_POLICY)
            .put("svgSha256", hash(s)).also { if (engine == "dot") it.put("stockInkOffsets", JSONArray(slots(s))) }
    private fun apply(s: String, p: JSONObject = plan(s), engine: String = "dot") =
        DiagramReaderPaint.apply(bytes(s), p, request, engine) {}
    private fun hex(color: Int) = "#" + (color and 0xffffff).toString(16).padStart(6, '0')
    private fun flow(): String {
        // Match the module/root source-fixture lookup used by LicenseCatalogTest and
        // DocumentFontCatalogTest. No asset directory is added to the JVM classpath.
        val fixture = listOf(File("src/androidTest/assets/flow-a1/layout.svg"),
            File("app/src/androidTest/assets/flow-a1/layout.svg")).firstOrNull { it.isFile }
            ?: error("Missing pinned flow-a1 source fixture; run from the app module or repository root")
        val original = fixture.inputStream().use { it.readNBytes(25_567) }
        assertEquals("Exact retained source-fixture size", 25_566, original.size)
        assertEquals("Exact retained source-fixture identity",
            "b1d972d0746937b1cf7bc969fc0bd757549fd1394599d276643cb1dad8356e65",
            MessageDigest.getInstance("SHA-256").digest(original).toHexString())
        return original.toString(Charsets.UTF_8)
    }

    @Test fun darkNormalAndSelectedUseOneSelectionCohortAndOthersKeepTheirRoutes() {
        for ((engine, source) in listOf("dot" to "digraph { A -> B }",
            "mermaid" to "flowchart LR\nA --> B", "mermaid" to "\n flowchart TB\nA --> B",
            "mermaid" to "flowchart TD\nA --> B")) {
            val normal = DiagramReaderCohort.resolve(source, engine, DiagramSelectionMode.NONE, request)
            val selected = DiagramReaderCohort.resolve(source, engine, DiagramSelectionMode.SELECTION, request)
            assertEquals(DiagramSelectionMode.SELECTION, normal.selection)
            assertEquals(request, normal.paper)
            assertEquals(normal, selected)
            for (mode in DiagramSelectionMode.entries) {
                assertEquals(DiagramReaderCohort(mode, null), DiagramReaderCohort.resolve(source, engine, mode, null))
            }
        }
        for ((engine, source) in listOf("math" to "x+y", "mermaid" to "sequenceDiagram\nA->>B:hi",
            "mermaid" to "flowchart RL\nA --> B", "mermaid" to "graph TD; A --> B",
            "mermaid" to "%%{init: {}}%%\nflowchart LR\nA --> B")) {
            for (mode in DiagramSelectionMode.entries)
                assertEquals(DiagramReaderCohort(mode, null), DiagramReaderCohort.resolve(source, engine, mode, request))
        }
    }

    @Test fun originalLightSystemAndExplicitImageEffectsDoNotRequestPaint() {
        for (mode in listOf(ReadingMode.ORIGINAL, ReadingMode.ADAPTIVE_LIGHT, ReadingMode.SYSTEM,
            ReadingMode.INVERT, ReadingMode.HIGH_CONTRAST, ReadingMode.SEPIA))
            assertNull(DiagramReaderPaper.from(ThemeSettings(mode)))
        for (images in listOf(ImageTreatment.DIM, ImageTreatment.RECOLOR))
            assertNull(DiagramReaderPaper.from(dark.copy(imageTreatment = images)))
        assertEquals(request, DiagramReaderPaper.from(dark.copy(imageTreatment = ImageTreatment.KEEP)))
        assertNotEquals(request, DiagramReaderPaper.from(dark.copy(tint = true)))
        assertNull(DiagramReaderPaper.from(null))
    }

    @Test fun dotUsesCompleteUtf8AttributeOffsetsNotMatchingLabelRgb() {
        val input = bytes(dot); val before = input.copyOf()
        val result = requireNotNull(DiagramReaderPaint.apply(input, plan(dot), request, "dot") {})
        val ink = hex(request.ink)
        assertEquals(dot.replace("stroke=\"#20232a\"", "stroke=\"$ink\"")
            .replace("fill=\"#20232a\"", "fill=\"$ink\""), result.bytes.toString(Charsets.UTF_8))
        assertTrue(result.bytes.toString(Charsets.UTF_8).contains("Ω😀 #20232a"))
        assertTrue(result.bytes.toString(Charsets.UTF_8).contains(">#20232a 😀</text>"))
        assertArrayEquals(before, input)
        assertEquals(request, result.request)
    }

    @Test fun everyMissingExtraDuplicateUnsortedOrCharacterIndexedDotSlotDeclinesWholeResult() {
        val actual = slots(dot)
        val charOffsets = Regex("(?:fill|stroke)=\"(#20232a)\"").findAll(dot).map { it.groups[1]!!.range.first }.toList()
        assertNotEquals(actual, charOffsets)
        for (bad in listOf(emptyList(), actual.take(1), actual + actual.last(), actual.reversed(),
            actual.map { it + 1 }, charOffsets, actual + dot.indexOf("#20232a"))) {
            assertNull(apply(dot, plan(dot).put("stockInkOffsets", JSONArray(bad))))
        }
    }

    @Test fun unknownSchemaPolicyBackendHashAndPaletteNeverSelectDarkPaper() {
        for ((key, bad) in listOf("version" to 2, "status" to "original", "applied" to true,
            "backend" to "mermaid", "policy" to "future", "svgSha256" to "0".repeat(64),
            "ink" to JSONArray(listOf(255, 0, 0)), "paper" to JSONArray(listOf(1, 0, 0)))) {
            assertNull(apply(dot, plan(dot).put(key, bad)))
        }
        assertNull(apply(dot, plan(dot).put("futureCapability", true)))
        assertNull(DiagramReaderPaint.apply(bytes(dot), plan(dot), null, "dot") {})
        assertNull(DiagramReaderPaint.apply(bytes(dot), null, request, "dot") {})
        assertNull(apply(dot, plan(dot).put("ink", JSONArray(listOf(1.0, 2.0, 3.0)))))
    }

    @Test fun authoredEqualRgbAndUnknownFinalPaintKeepOriginal() {
        // A status-original plan is the producer's explicit absence of generated authority,
        // even when the actual original bytes/colors equal a certified stock example.
        assertNull(apply(dot, plan(dot).put("status", "original")))
        for (changed in listOf(
            dot.replace("<ellipse ", "<ellipse style=\"fill:#20232a\" "),
            dot.replace("<text ", "<text opacity=\"0.5\" "),
            dot.replace("fill=\"#20232a\"", "fill=\"red\""),
            dot.replace("</g></svg>", "<image href=\"owned\"/></g></svg>"),
            dot.replace("<ellipse ", "<ellipse unknown=\"1\" "),
            dot.replace("stroke=\"#20232a\"", "stroke=\"&#35;20232a\""))) {
            assertNotEquals(dot, changed)
            assertNull(apply(changed)) // Fresh matching digest does not bypass slot vocabulary.
        }
    }

    @Test fun mermaidPinnedStockCssAndCapturedGlyphsArePaintedWithoutChangingGeometry() {
        val original = flow()
        val painted = requireNotNull(apply(original, plan(original, "mermaid"), "mermaid")).bytes.toString(Charsets.UTF_8)
        val paper = hex(request.paper); val ink = hex(request.ink)
        assertTrue(painted.contains("fill:$paper;stroke:$ink;stroke-width:1px;"))
        assertTrue(painted.contains(".node polygon{stroke:$ink;filter:drop-shadow"))
        assertTrue(painted.contains("fill=\"$ink\" stroke=\"none\""))
        assertFalse(painted.contains("fill:#333!important"))
        val colorTokens = Regex("#[0-9a-fA-F]{3,8}")
        assertEquals(colorTokens.replace(original, "<paint>"), colorTokens.replace(painted, "<paint>"))
        // Paint is not geometry: every d, transform, viewBox, ID and use target stays exact.
        val geometry = Regex("(?:d|transform|viewBox|id|href|xlink:href)=\"[^\"]*\"")
        assertEquals(geometry.findAll(original).map { it.value }.toList(), geometry.findAll(painted).map { it.value }.toList())
        assertEquals(Regex("data-merman-prepared-paint=\"[^\"]*\"").findAll(original).map { it.value }.toList(),
            Regex("data-merman-prepared-paint=\"[^\"]*\"").findAll(painted).map { it.value }.toList())
        assertTrue(painted.contains("flood-color=\"#000000\"")) // Accounted inert definitions remain untouched.
    }

    @Test fun mermaidCapturedSvgMayRepeatOnlyTheInheritedNamespace() {
        val original = flow()
        val nested = "<svg xmlns=\"http://www.w3.org/2000/svg\""
        assertEquals("Pinned captured labels contain three nested SVG viewports", 3,
            Regex(Regex.escape(nested)).findAll(original).count())
        val input = bytes(original); val before = input.copyOf()
        val result = requireNotNull(DiagramReaderPaint.apply(input, plan(original, "mermaid"), request, "mermaid") {})
        val painted = result.bytes.toString(Charsets.UTF_8)
        assertEquals(3, Regex(Regex.escape(nested)).findAll(painted).count())
        assertArrayEquals("Namespace acceptance never edits the original SVG", before, input)
        assertNotEquals("Positive case must apply actual paint", original, painted)
    }

    @Test fun mermaidChangedOrAdditionalNestedNamespacesStillDeclineWholeResult() {
        val original = flow()
        val nested = "<svg xmlns=\"http://www.w3.org/2000/svg\""
        for (replacement in listOf(
            "<svg xmlns=\"\"",
            "<svg xmlns=\"urn:authored:other\"",
            "<svg xmlns=\"https://www.w3.org/2000/svg\"",
            "<svg xmlns:paint=\"http://www.w3.org/2000/svg\"",
            "$nested xmlns:xlink=\"http://www.w3.org/1999/xlink\"")) {
            val changed = original.replaceFirst(nested, replacement)
            assertNotEquals(original, changed)
            // Fresh matching plan hash: rejection must be namespace-specific, not a stale digest.
            assertNull(apply(changed, plan(changed, "mermaid"), "mermaid"))
        }
        val nonSvg = original.replaceFirst("<g class=\"root\"", "<g xmlns=\"http://www.w3.org/2000/svg\" class=\"root\"")
        assertNotEquals(original, nonSvg)
        assertNull(apply(nonSvg, plan(nonSvg, "mermaid"), "mermaid"))
    }

    @Test fun mermaidUnknownCssImagesMathAndUnaccountedPaintCannotPartiallyApply() {
        val original = flow()
        for (changed in listOf(original.replace("<style>", "<style>/* changed */"),
            original.replace("<rect class=\"basic", "<rect fill=\"#ECECFF\" class=\"basic"),
            original.replace("</svg>", "<image href=\"owned\"/></svg>"),
            original.replace("fill-opacity:1!important", "fill-opacity:0.5!important"))) {
            assertNotEquals(original, changed)
            assertNull(apply(changed, plan(changed, "mermaid"), "mermaid"))
        }
        assertNull(apply(original, plan(original, "mermaid").put("status", "original"), "mermaid"))
        assertNull(apply(original, plan(original, "mermaid"), "math"))
    }

    @Test fun immutablePayloadCommitsPaperAndPaintTogetherButRetainsOriginalExportBytes() {
        val original = DiagramSvgPayload.fromString(dot)
        val changed = original.withReaderPaint(plan(dot), request, "dot") {}
        assertNotSame(original, changed)
        assertArrayEquals(bytes(dot), original.openStream().readBytes())
        assertArrayEquals(bytes(dot), changed.openStream().readBytes())
        assertArrayEquals(bytes(dot), changed.openRasterStream(null).readBytes())
        for (settings in listOf(ThemeSettings(ReadingMode.ORIGINAL), ThemeSettings(ReadingMode.ADAPTIVE_LIGHT))) {
            assertArrayEquals(bytes(dot), changed.openRasterStream(settings).readBytes())
            assertEquals(-1, changed.rasterPaper(settings))
        }
        assertEquals(request.paper, changed.rasterPaper(dark))
        assertFalse(bytes(dot).contentEquals(changed.openRasterStream(dark).readBytes()))
        assertSame(original, original.withReaderPaint(plan(dot).put("svgSha256", "bad"), request, "dot") {})
        assertTrue(changed.retentionCharge >= original.retentionCharge + 2 * changed.openRasterStream(dark).available())
    }

    @Test fun cancelledValidationNeverMutatesOriginalOrSwallowsCancellation() {
        val original = bytes(flow()); val before = original.copyOf(); var checkpoints = 0
        assertThrows(InterruptedIOException::class.java) {
            DiagramReaderPaint.apply(original, plan(flow(), "mermaid"), request, "mermaid") {
                if (++checkpoints == 10) throw InterruptedIOException("cancelled")
            }
        }
        assertEquals(10, checkpoints); assertArrayEquals(before, original)
    }

    @Test fun requestPaletteAndSelectionAreSeparateCacheIdentities() {
        val backend = DiagramBackendIdentity("native", "v", 1, 1)
        val original = DiagramLayoutIdentity(backend, "font")
        val darkIdentity = original.copy(readerPaper = request)
        assertNotEquals(original, darkIdentity)
        assertNotEquals(darkIdentity, darkIdentity.copy(readerPaper = request.copy(ink = -1)))
        assertNotEquals(darkIdentity, darkIdentity.copy(selectionMode = DiagramSelectionMode.SELECTION))
        assertEquals(original, DiagramLayoutIdentity(backend, "font", DiagramSelectionMode.NONE, null))
        val viewport = app.smallthingz.alldoc.ui.MarkdownDiagramViewport(300, 1f, 1f)
        assertNotEquals(viewport, viewport.copy(readerPaper = request))
    }

    @Test fun boundedScannerRejectsEntityDeclarationsNamespaceRebindingAndDuplicateAttributes() {
        for (changed in listOf("<!DOCTYPE svg [<!ENTITY x 'y'>]>$dot",
            dot.replace("<g class=\"node\"", "<g xmlns=\"other\" class=\"node\""),
            dot.replace("fill=\"none\"", "fill=\"none\" fill=\"#20232a\"")))
            assertNull(apply(changed))
        val tooLarge = dot.replace("Ω😀", "x".repeat(256 * 1024))
        assertNull(apply(tooLarge))
    }
}
