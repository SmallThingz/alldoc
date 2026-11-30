package app.smallthingz.alldoc.engine

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MathSelectionStructureTest {
    @Test fun leadingFractionBoundsIncludeUnselectedNumeratorAndDenominator() {
        val page = receipt("fraction", "\\frac{x+y}{2}")
        val structure = requireNotNull(page.mathStructure)
        val body = requireNotNull(structure.leadingFractionBounds(2, page.glyphs))
        assertEquals(0, body.start)
        assertEquals(4, body.end)
        assertEquals(page.glyphs.minOf { it.left }, body.left, 0f)
        assertEquals(page.glyphs.minOf { it.top }, body.top, 0f)
        assertEquals(page.glyphs.maxOf { it.right }, body.right, 0f)
        assertEquals(page.glyphs.single { it.start == 3 }.bottom, body.bottom, 0f)
        assertEquals("y/2", structure.copy(page.text, 2, 4))
        assertEquals(null, structure.leadingFractionBounds(3, page.glyphs))
        assertEquals(null, structure.leadingFractionBounds(4, page.glyphs))
        assertEquals(null, structure.leadingFractionBounds(2, page.glyphs.dropLast(1)))
    }

    @Test fun fractionExtentStopsBeforeTheNextMeasuredMathRow() {
        val page = receipt("aligned", "\\begin{aligned}\nx &= \\frac{1}{2} \\\\\ny &= 2\n\\end{aligned}")
        val body = requireNotNull(page.mathStructure?.leadingFractionBounds(2, page.glyphs))
        assertEquals(2, body.start)
        assertEquals(4, body.end)
        assertEquals(page.glyphs.filter { it.start in 2..3 }.maxOf { it.bottom }, body.bottom, 0f)
        org.junit.Assert.assertTrue(page.glyphs.filter { it.start >= 4 }.all { it.top > body.bottom })
    }

    @Test fun embeddedFractionUsesCanonicalOffsetsWithoutTranslatingTheAtomList() {
        val measured = receipt("fraction", "\\frac{x+y}{2}")
        val text = "A\nx+y2\nB"
        val atoms = listOf(TextBox(0, 1, 0f, 0f, .1f, .1f, false)) +
            measured.glyphs.map { it.copy(start = it.start + 2, end = it.end + 2) } +
            TextBox(7, 8, .8f, .9f, 1f, 1f, false)
        val span = JSONObject().put("start", 2).put("end", 6).put("mathBreaks", JSONArray())
            .put("mathGroups", JSONArray().put(fraction(0, 3, 4)))
        val structure = MathSelectionStructure.readSpans(JSONArray().put(span), text, atoms)
        val body = requireNotNull(structure.leadingFractionBounds(4, atoms))
        assertEquals(2, body.start)
        assertEquals(6, body.end)
        assertEquals(measured.glyphs.maxOf { it.bottom }, body.bottom, 0f)
        assertEquals(null, structure.leadingFractionBounds(0, atoms))
        assertEquals("y/2\nB", structure.copy(text, 4, text.length))
    }

    @Test fun leadingNestedNumeratorClearsTheOuterFraction() {
        val text = "abcd"
        val atoms = listOf(TextBox(0, 1, .1f, .1f, .2f, .2f, false),
            TextBox(1, 2, .1f, .3f, .2f, .4f, false), TextBox(2, 3, .3f, .1f, .4f, .4f, false),
            TextBox(3, 4, .2f, .6f, .3f, .9f, false))
        val structure = MathSelectionStructure.read(JSONArray().put(fraction(0, 3, 4))
            .put(fraction(0, 1, 2)), JSONArray(), text, atoms)
        assertEquals(.9f, requireNotNull(structure.leadingFractionBounds(0, atoms)).bottom, 0f)
    }

    @Test fun repeatedEmbeddedScriptsCopyOnlyTheSelectedPartOfEachOccurrence() {
        val text = "x2\nx2\nDone"
        fun span(start: Int) = JSONObject().put("start", start).put("end", start+2)
            .put("mathBreaks", JSONArray()).put("mathGroups", JSONArray().put(script("scripts", 0, 1, 1, 2)))
        val atoms = text.indices.filter { text[it] != '\n' }.map { TextBox(it, it+1, 0f, 0f, 1f, 1f, false) }
        fun read(vararg values: JSONObject) = MathSelectionStructure.readSpans(JSONArray(values.toList()), text, atoms)
        val structure = read(span(0), span(3))
        org.junit.Assert.assertTrue(structure.sameCopyRules(read(span(0), span(3))))
        org.junit.Assert.assertFalse(structure.sameCopyRules(read(span(0))))
        assertEquals("x^2\nx^2\nDone", structure.copy(text, 0, text.length))
        assertEquals("2\nx", structure.copy(text, 1, 4))
        assertEquals("2\nx^2\nD", structure.copy(text, 1, 7))
        assertEquals("x", structure.copy(text, 0, 1))
        assertEquals("2", structure.copy(text, 4, 5))
        assertEquals("one", structure.copy(text, 7, 10))
        assertThrows(IOException::class.java) { read(span(0), span(0)) }
        assertThrows(IOException::class.java) { read(span(1)) }
    }

    private fun fraction(start: Int, split: Int, end: Int) = JSONObject().put("kind", "fraction")
        .put("start", start).put("split", split).put("end", end)

    private fun script(kind: String, start: Int, base: Int, lower: Int, end: Int) = JSONObject().put("kind", kind)
        .put("start", start).put("baseEnd", base).put("lowerEnd", lower).put("end", end)

    // Serializer tests use only UTF-16 offsets and direction. The rectangles are never hit-tested.
    private fun copy(text: String, vararg groups: JSONObject, breaks: List<Int> = emptyList(),
        start: Int = 0, end: Int = text.length): String {
        val atoms = text.indices.filterNot { Character.isLowSurrogate(text[it]) }.map { offset ->
            TextBox(offset, offset + Character.charCount(text.codePointAt(offset)), 0f, 0f, 1f, 1f, false)
        }
        val structure = MathSelectionStructure.read(JSONArray(groups.toList()), JSONArray(breaks), text, atoms)
        return structure.copy(text, start, end)
    }

    private fun receipt(name: String, expression: String): PageText {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/math-selection/$name.json"))
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val proof = JSONObject(bytes)
        val request = DiagramLayoutRequest(expression, "math", 0L, null, DiagramSelectionMode.SELECTION)
        return requireNotNull(DiagramTextGeometry.read(proof.getJSONObject("textGeometry"), request).pageText)
    }
    private fun range(page: PageText, start: Int = 0, end: Int = page.text.length) =
        requireNotNull(page.mathStructure).copy(page.text, start, end)

    @Test fun selectedIntegralBindsTheExactRootBeforeProjectingThePaintedViewport() {
        val metadata = JSONObject(requireNotNull(javaClass.getResourceAsStream("/math-selection/integral.json"))
            .bufferedReader(Charsets.UTF_8).use { it.readText() })
        val wire = metadata.getJSONObject("textGeometry")
        val source = "\n\\int_0^1 x^2\\,dx = \\frac{1}{3}\n"
        val owner = DiagramLayoutRequest(source, "math", 0L, null, DiagramSelectionMode.SELECTION)
        val geometry = DiagramTextGeometry.read(wire, owner)
        val root = """<svg xmlns="http://www.w3.org/2000/svg" width="119.404578" height="51.51916" viewBox="0 0 119.404578 51.51916">"""
        val view = wire.getJSONArray("viewBox")
        val width = metadata.getDouble("width")
        val height = metadata.getDouble("height")
        fun bind(svg: String = root, h: Double = height, box: JSONArray = view) =
            DiagramSvgPayload.fromString(svg + "</svg>").bindMathViewport(geometry, width, h, box)
        val payload = bind()
        assertEquals(root + "</svg>", payload.openStream().bufferedReader().readText())
        assertEquals(DiagramSvgPayload.fromString(root + "</svg>").retentionCharge + 48L, payload.retentionCharge)
        val measured = requireNotNull(payload.mathViewport)
        val paintedHeight = Float.fromBits(0x424e139e) // AndroidSVG NumberParser("51.51916")
        assertEquals(0x424e139f, measured.height.toFloat().toRawBits())
        val fit = requireNotNull(DiagramRasterFit.forMathViewport(measured.width, measured.height,
            width.toFloat(), paintedHeight, 358, 155))
        val page = requireNotNull(geometry.pageText)
        for (glyph in page.glyphs) {
            val r = requireNotNull(fit.imageBounds(DiagramRect(glyph.left, glyph.top, glyph.right, glyph.bottom)))
            val scale = minOf(358.0 / width.toFloat(), 155.0 / paintedHeight)
            val top = ((155.0 - paintedHeight * scale) / 2.0 + glyph.top * height * scale) / 155.0
            assertEquals(top, r.top.toDouble(), 0.000001)
        }
        val edge = requireNotNull(fit.imageBounds(DiagramRect(0f, 0f, 1f, 1f)))
        assertEquals(0f, edge.left, 0.000001f)
        assertEquals(1f, edge.right, 0.000001f)
        assertEquals(1f, edge.top + edge.bottom, 0.000001f)
        val adjacent = Math.nextUp(height)
        assertEquals(height.toFloat(), adjacent.toFloat())
        assertThrows(IOException::class.java) { bind(h = adjacent, box = JSONArray(view.toString()).put(3, adjacent)) }
        assertThrows(IOException::class.java) { bind(box = JSONArray(view.toString()).put(3, adjacent)) }
        assertThrows(IOException::class.java) { bind(box = JSONArray(view.toString()).put(3, "51.51916")) }
        assertThrows(IOException::class.java) { bind(box = JSONArray(view.toString()).put(0, -0.0)) }
        assertThrows(IOException::class.java) { bind(root.replace("0 0 119", "0 1 119")) }
        assertThrows(IOException::class.java) { bind(root.replace("0 0 119", "0 0 118")) }
        assertThrows(IOException::class.java) { bind(root.replace(">", " preserveAspectRatio=\"none\">")) }
        assertThrows(IOException::class.java) { bind(root.replace(">", " height=\"51.51916\">")) }
    }

    @Test fun measuredFractionAndBundledEquationsRetainSubexpressionBoundaries() {
        val fraction = receipt("fraction", "\\frac{x+y}{2}")
        assertEquals("(x+y)/2", range(fraction))
        assertEquals("x+y", range(fraction, end = 3))
        assertEquals("2", range(fraction, start = 3))
        assertEquals("(+y)/2", range(fraction, start = 1))
        assertEquals("∫_0^1 x^2 dx=1/3", range(receipt("integral", "\n\\int_0^1 x^2\\,dx = \\frac{1}{3}\n")))
        val series = receipt("series", "\n\\sum_{n=1}^{\\infty} \\frac{1}{4^n} = \\frac{1}{3}\n")
        assertEquals("∑_(n=1)^∞ (1/(4^n))=1/3", range(series))
        assertEquals("n=1", range(series, 1, 4))
    }

    @Test fun measuredRadicalAndAlignedRowsRetainOnlyTheSelectedAtomsAndRowBreaks() {
        val root = receipt("sqrt", "\\sqrt{x}")
        assertEquals("√", range(root, end = 1))
        assertEquals("x", range(root, start = 1))
        assertEquals("√x", range(root))
        val aligned = receipt("aligned", "\\begin{aligned}\nx &= \\frac{1}{2} \\\\\ny &= 2\n\\end{aligned}")
        assertEquals("x=1/2\ny=2", range(aligned))
        assertEquals("x=1/2", range(aligned, end = 4))
        assertEquals("2\ny", range(aligned, 3, 5))
        assertEquals("y=2", range(aligned, start = 4))
        val emptyCell = receipt("align-star", "\\begin{align*}\na &= b+c \\\\ &= d\n\\end{align*}")
        assertEquals("a=b+c\n=d", range(emptyCell))
        assertEquals("=d", range(emptyCell, start = 5))
    }

    @Test fun nestedAndAdjacentFractionsPreserveTheirDifferentMeanings() {
        assertEquals("(a/b)/c", copy("abc", fraction(0, 2, 3), fraction(0, 1, 2)))
        assertEquals("a/(b/c)", copy("abc", fraction(0, 1, 3), fraction(1, 2, 3)))
        assertEquals("(a/b) z", copy("abz", fraction(0, 1, 2)))
        assertEquals("(1/2) (3/4)", copy("1234", fraction(0, 1, 2), fraction(2, 3, 4)))
        assertEquals("(a/b)^2", copy("ab2", fraction(0, 1, 2), script("scripts", 0, 2, 2, 3)))
        assertEquals("x^(a/b)", copy("xab", fraction(1, 2, 3), script("scripts", 0, 1, 1, 3)))
        assertEquals("x^2 3", copy("x23", script("scripts", 0, 1, 1, 2)))
    }

    @Test fun positiveSpaceInsideTransparentGroupsAndScriptsBelongsToTheSelectedRange() {
        // 1\\quad2 and all three transparent brace variants emit the same break [1].
        assertEquals("1 2", copy("12", breaks = listOf(1)))
        assertEquals("2", copy("12", breaks = listOf(1), start = 1))
        val exponent = script("scripts", 0, 1, 1, 3)
        assertEquals("a^(b c) d", copy("abcd", exponent, breaks = listOf(2)))
        assertEquals("b c", copy("abcd", exponent, breaks = listOf(2), start = 1, end = 3))
    }

    @Test fun malformedGroupsAndSplitsInsideASurrogatePairAreRejected() {
        assertThrows(IOException::class.java) { copy("abcd", fraction(0, 2, 3), fraction(1, 2, 4)) }
        assertThrows(IOException::class.java) { copy("abc", fraction(0, 1, 3), fraction(0, 2, 3)) }
        assertThrows(IOException::class.java) { copy("𝑥2", fraction(0, 1, 3)) }
        assertThrows(IOException::class.java) { copy("12", breaks = listOf(2)) }
        assertThrows(IOException::class.java) { copy("123", breaks = listOf(1, 1)) }
    }
}
