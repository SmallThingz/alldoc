package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.caverock.androidsvg.SVG
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiagramEntityTextTest {
    private val ink = 0xff18212b.toInt()
    private val broadActorStyle = "text.actor {fill:#efe4ff;stroke:#6644aa;stroke-width:3;}"
    private val actorChildStyle = "text.actor>tspan {fill:#18212b;stroke:none;}"

    private fun svg(body: String) = """<svg xmlns="http://www.w3.org/2000/svg" width="800" height="96" viewBox="0 0 800 96">$body</svg>"""
    private fun cdata(text: String) = "<![CDATA[$text]]>"

    private fun actorDocument(styleElement: String, explicitChildStyle: Boolean = false): String {
        val attributes = if (explicitChildStyle) """fill="#18212b" stroke="none" """ else ""
        val sibling = """<text x="250" y="66" font-size="40" font-family="sans-serif"><tspan fill="#53666b" stroke="none">Sibling</tspan></text>"""
        return svg("""$styleElement<text class="actor" x="20" y="66" font-size="40" font-family="sans-serif"><tspan $attributes>Actor</tspan></text>$sibling""")
    }

    private fun textDocument(body: String, nested: Boolean): String {
        val content = if (nested) "<tspan>$body</tspan>" else body
        return svg("""<text x="12" y="64" font-size="32" font-family="sans-serif" fill="#18212b">$content</text>""")
    }

    private fun render(source: String): IntArray = render(SVG.getFromString(source))

    private fun render(document: SVG): IntArray {
        val bitmap = Bitmap.createBitmap(800, 96, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.WHITE)
            document.renderToCanvas(Canvas(bitmap))
            return IntArray(bitmap.width * bitmap.height).also {
                bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun assertInk(label: String, pixels: IntArray) {
        assertTrue("$label must contain the intended text fill", pixels.any { it == ink })
    }

    @Test fun encodedCssChildSelectorMatchesLiteralCdataAndExplicitTspanStyle() {
        val explicit = render(actorDocument("<style>$broadActorStyle</style>", explicitChildStyle = true))
        assertInk("explicit tspan", explicit)
        assertTrue("The sibling control must visibly retain its neutral fill", explicit.any { it == 0xff53666b.toInt() })
        val styleElements = listOf(
            "encoded child selector" to "<style>$broadActorStyle${actorChildStyle.replace(">", "&gt;")}</style>",
            "literal child selector" to "<style>$broadActorStyle$actorChildStyle</style>",
            "CDATA child selector" to "<style>${cdata(broadActorStyle + actorChildStyle)}</style>",
        )
        for ((label, style) in styleElements) {
            val actual = render(actorDocument(style))
            assertInk(label, actual)
            assertArrayEquals("$label must apply child fill and remove the inherited stroke", explicit, actual)
        }
        val broadOnly = render(actorDocument("<style>$broadActorStyle</style>"))
        assertTrue("The broad-style control must visibly draw", broadOnly.any { it != Color.WHITE })
        assertFalse("Dropping the child combinator must produce a detectable wrong style", explicit.contentEquals(broadOnly))
    }

    private data class TextCase(val label: String, val encoded: String, val expected: String, val missing: String)

    @Test fun predefinedAndNumericEntitiesMatchCdataInTextAndTspan() {
        val expected = "A&B<C>D\"E'F"
        val cases = listOf(
            TextCase("predefined", "A&amp;B&lt;C&gt;D&quot;E&apos;F", expected, "ABCDEF"),
            TextCase("decimal", "A&#38;B&#60;C&#62;D&#34;E&#39;F", expected, "ABCDEF"),
            TextCase("hexadecimal", "A&#x26;B&#x3c;C&#x3E;D&#x22;E&#x27;F", expected, "ABCDEF"),
            TextCase("numeric spaces", "A&#32;B&#x20;C", "A B C", "ABC"),
            TextCase("supplementary decimal", "A&#128578;B", "A\uD83D\uDE42B", "AB"),
            TextCase("supplementary hexadecimal", "A&#x1F642;B", "A\uD83D\uDE42B", "AB"),
        )
        for (case in cases) for (nested in listOf(false, true)) {
            val label = "${case.label}, nested=$nested"
            val actual = render(textDocument(case.encoded, nested))
            val control = render(textDocument(cdata(case.expected), nested))
            assertInk(label, actual)
            assertInk("$label CDATA control", control)
            assertArrayEquals("$label must preserve resolved characters without changing spacing", control, actual)
            val missing = render(textDocument(cdata(case.missing), nested))
            assertFalse("$label must detect dropped entity characters", control.contentEquals(missing))
        }
    }

    @Test fun adjacentTextEntityAndCdataSegmentsDecodeExactlyOnce() {
        val encoded = "L&amp;<![CDATA[<middle>]]>&#x1F642;&amp;gt;R"
        val expected = "L&<middle>\uD83D\uDE42&gt;R"
        for (nested in listOf(false, true)) {
            val actual = render(textDocument(encoded, nested))
            val control = render(textDocument(cdata(expected), nested))
            assertInk("adjacent segments", actual)
            assertArrayEquals("Adjacent token kinds must concatenate without injected spaces", control, actual)
            val doubleDecoded = render(textDocument(cdata("L&<middle>\uD83D\uDE42>R"), nested))
            assertFalse("&amp;gt; represents literal &gt;, not a second decoded >", actual.contentEquals(doubleDecoded))
        }
    }

    @Test fun titleAndDescriptionExposeExactResolvedCodepoints() {
        val source = svg(
            "<title>pre&amp;<![CDATA[<middle>]]>&#x1F642;&amp;gt;post</title>" +
                "<desc>A&lt;B&#62;C&quot;D&apos;E&#38;F<![CDATA[<&raw>]]>&#128578;</desc>",
        )
        val document = SVG.getFromString(source)
        assertEquals("pre&<middle>\uD83D\uDE42&gt;post", document.getDocumentTitle())
        assertEquals("A<B>C\"D'E&F<&raw>\uD83D\uDE42", document.getDocumentDescription())
    }
    private fun shadow(dx: Int, dy: Int, color: String = "#20a060", opacity: String = "0.5") =
        """<filter id="shadow" filterUnits="userSpaceOnUse" x="-100" y="-100" width="1000" height="400"><feDropShadow dx="$dx" dy="$dy" stdDeviation="0" flood-color="$color" flood-opacity="$opacity"/></filter>"""

    private fun sourceBitmap(source: String): Bitmap {
        val bitmap = Bitmap.createBitmap(800, 96, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.TRANSPARENT)
            SVG.getFromString(source).renderToCanvas(Canvas(bitmap))
            return bitmap
        } catch (failure: Throwable) {
            bitmap.recycle()
            throw failure
        }
    }

    // Independent oracle: first rasterize the entire unfiltered SourceGraphic,
    // then tint that single alpha image, offset it, and merge the original.
    private fun composedShadow(source: String, dx: Int, dy: Int, clip: android.graphics.Rect? = null): IntArray {
        val sourceImage = sourceBitmap(source)
        val output = Bitmap.createBitmap(800, 96, Bitmap.Config.ARGB_8888)
        try {
            output.eraseColor(Color.WHITE)
            val canvas = Canvas(output)
            if (clip != null) canvas.clipRect(clip)
            val tint = android.graphics.Paint().apply {
                colorFilter = android.graphics.ColorMatrixColorFilter(floatArrayOf(
                    0f, 0f, 0f, 0f, 32f,
                    0f, 0f, 0f, 0f, 160f,
                    0f, 0f, 0f, 0f, 96f,
                    0f, 0f, 0f, 0.5f, 0f,
                ))
            }
            canvas.drawBitmap(sourceImage, dx.toFloat(), dy.toFloat(), tint)
            canvas.drawBitmap(sourceImage, 0f, 0f, null)
            return IntArray(output.width * output.height).also {
                output.getPixels(it, 0, output.width, 0, 0, output.width, output.height)
            }
        } finally {
            output.recycle()
            sourceImage.recycle()
        }
    }

    @Test fun zeroBlurShadowUsesOneCompositedSourceAlphaForOverlappingChildren() {
        val first = """<rect x="10" y="10" width="40" height="30" fill="#e04020" fill-opacity="0.5"/>"""
        val second = """<rect x="30" y="10" width="40" height="30" fill="#2040e0" fill-opacity="0.5"/>"""
        val actual = render(svg("<defs>${shadow(80, 15)}</defs><g filter=\"url(#shadow)\">$first$second</g>"))
        val expected = composedShadow(svg(first + second), 80, 15)
        assertArrayEquals("The shadow must use the group's composed alpha and retain both original colors", expected, actual)
        val separate = render(svg("<defs>${shadow(80, 15)}</defs><g filter=\"url(#shadow)\">$first</g><g filter=\"url(#shadow)\">$second</g>"))
        val overlap = 30 * 800 + 115
        assertTrue("The chosen pixel must expose the difference between group and per-child shadows", actual[overlap] != separate[overlap])
        assertTrue("The shadow must be visible away from SourceGraphic", actual[overlap] != Color.WHITE)
    }

    @Test fun zeroBlurShadowPreservesTransformedOffsetsAndAppliesTheOuterClipAfterComposition() {
        val shape = """<rect x="-5" y="5" width="20" height="10" fill="#e04020" fill-opacity="0.5"/>"""
        val transform = "translate(20 10) scale(2 3)"
        val clip = android.graphics.Rect(20, 10, 90, 70)
        val definitions = "<defs>${shadow(5, -3)}<clipPath id=\"viewport\"><rect x=\"20\" y=\"10\" width=\"70\" height=\"60\"/></clipPath></defs>"
        val actual = render(svg("$definitions<g clip-path=\"url(#viewport)\"><g transform=\"$transform\" filter=\"url(#shadow)\">$shape</g></g>"))
        val expected = composedShadow(svg("<g transform=\"$transform\">$shape</g>"), 10, -9, clip)
        assertArrayEquals("The transformed shadow must include source outside the final clip, then clip the merged result", expected, actual)
        assertTrue("Outside source must cast an inside shadow", actual[18 * 800 + 24] != Color.WHITE)
        assertEquals("The final clip must still exclude shadow pixels outside it", Color.WHITE, actual[18 * 800 + 19])
    }

    @Test fun userSpaceShadowKeepsHorizontalAndVerticalStrokesWithZeroGeometricExtent() {
        val lines = listOf(
            """<line x1="20" y1="24" x2="70" y2="24" stroke="#e04020" stroke-width="6"/>""",
            """<line x1="30" y1="12" x2="30" y2="50" stroke="#2040e0" stroke-width="6"/>""",
        )
        for (line in lines) {
            val actual = render(svg("<defs>${shadow(90, 15)}</defs><g filter=\"url(#shadow)\">$line</g>"))
            val expected = composedShadow(svg(line), 90, 15)
            assertArrayEquals("A visible stroke must not disappear because its geometric box has zero width or height", expected, actual)
            assertTrue("The original stroke must remain visible", actual.any { it == 0xffe04020.toInt() || it == 0xff2040e0.toInt() })
        }
    }

    private fun assertRejected(label: String, source: String) {
        val failure = runCatching { render(source) }.exceptionOrNull()
        assertTrue("$label must be explicitly rejected, rather than silently dropping the effect", failure is com.caverock.androidsvg.SVGParseException || failure is IllegalArgumentException)
    }

    @Test fun unsupportedShadowSubtreesAttributesAndAppliedFilterSyntaxFailExplicitly() {
        val rect = """<rect x="20" y="20" width="30" height="30" fill="#e04020" filter="url(#shadow)"/>"""
        val invalidDefinitions = listOf(
            "foreign child" to """<filter id="shadow"><foreign:feDropShadow xmlns:foreign="urn:foreign" stdDeviation="0"/></filter>""",
            "foreign primitive descendant" to """<filter id="shadow"><feDropShadow stdDeviation="0"><foreign:child xmlns:foreign="urn:foreign"/></feDropShadow></filter>""",
            "foreign primitive attribute" to """<filter id="shadow"><feDropShadow xmlns:foreign="urn:foreign" foreign:dx="3" stdDeviation="0"/></filter>""",
            "foreign filter attribute" to """<filter id="shadow" xmlns:foreign="urn:foreign" foreign:filterUnits="userSpaceOnUse"><feDropShadow stdDeviation="0"/></filter>""",
            "blur" to """<filter id="shadow"><feDropShadow stdDeviation="2"/></filter>""",
            "second primitive" to """<filter id="shadow"><feDropShadow stdDeviation="0"/><feDropShadow stdDeviation="0"/></filter>""",
        )
        for ((label, definition) in invalidDefinitions) assertRejected(label, svg("<defs>$definition</defs>$rect"))
        for (value in listOf("blur(2px)", "url(#shadow", "url(https://example.invalid/shadow)", "url(#shadow) blur(2px)")) {
            val plain = """<rect x="20" y="20" width="30" height="30" fill="#e04020""""
            assertRejected("presentation $value", svg("<defs>${shadow(2, 2)}</defs>$plain filter=\"$value\"/>"))
            assertRejected("CSS $value", svg("<defs>${shadow(2, 2)}</defs><style>.subject{filter:$value;}</style>$plain class=\"subject\"/>"))
        }
        assertRejected("foreign presentation attribute", svg("""<rect xmlns:foreign="urn:foreign" x="20" y="20" width="30" height="30" foreign:filter="url(#shadow)"/>"""))
    }

    @Test fun idFreeSpaceOwnerRetainsMultiwordStyledLabelsAndExistingIds() {
        val prefix = """<text id="label" x="12" y="64" font-size="32" font-family="sans-serif" fill="#18212b"><tspan><tspan class="text-inner-tspan">First</tspan><tspan class="text-inner-tspan" fill="#53666b"> second</tspan></tspan></text>"""
        val expected = svg("""<text xml:space="preserve" x="12" y="64" font-size="32" font-family="sans-serif" fill="#18212b">First<tspan fill="#53666b">&#32;second</tspan></text>""")
        val actual = render(svg("<g xml:space=\"preserve\">$prefix</g>"))
        assertArrayEquals("An id-free enclosing space owner must keep the styled words and the label ID", render(expected), actual)
        assertFalse("The fixture must detect trimmed inter-word whitespace", actual.contentEquals(render(svg(prefix))))
    }

    @Test fun strictAliasResolverAdmitsBoundDirectInheritedTspanAndReferencedText() {
        val alias = "alldoc-font-" + "a".repeat(64)
        val position = "x=\"400\" y=\"64\" text-anchor=\"middle\" font-size=\"32\" fill=\"#18212b\""
        val variants = listOf(
            "direct" to "<text $position font-family=\"$alias\">WWW iii</text>",
            "inherited" to "<g font-family=\"$alias\"><text $position>WWW iii</text></g>",
            "tspan" to "<text $position><tspan font-family=\"$alias\">WWW iii</tspan></text>",
            "tref" to "<defs><text id=\"owned-label\">WWW iii</text></defs>" +
                "<text $position font-family=\"$alias\"><tref xmlns:xlink=\"http://www.w3.org/1999/xlink\" xlink:href=\"#owned-label\"/></text>",
        )
        for ((label, body) in variants) {
            val requests = mutableListOf<String>()
            val document = SVG.getFromString(svg(body)).apply {
                setDocumentFontResolver(object : com.caverock.androidsvg.SVGExternalFileResolver() {
                    override fun resolveFont(fontFamily: String, fontWeight: Int, fontStyle: String): android.graphics.Typeface {
                        requests += fontFamily
                        check(fontFamily == alias) { "Non-text initialization or an unbound run requested $fontFamily" }
                        return android.graphics.Typeface.MONOSPACE
                    }
                })
            }
            val expected = render(svg(body.replace(alias, "monospace")))
            assertInk("$label control", expected)
            val actual = render(document)
            assertInk("$label alias text", actual)
            assertArrayEquals("The captured alias must select the face before $label measurement and drawing", expected, actual)
            assertTrue("Actual $label text must reach the strict resolver", requests.isNotEmpty())
            assertTrue("Only the bound face may be requested for $label text", requests.all { it == alias })
        }
    }

    @Test fun strictAliasResolverDoesNotResolveFontsForShapesOrUnrenderedDefinitions() {
        val body = "<defs><text id=\"unused-label\" font-family=\"UnknownFace\">Unrendered</text></defs>" +
            "<g font-family=\"serif\"><rect x=\"12\" y=\"12\" width=\"100\" height=\"60\" fill=\"#18212b\"/></g>"
        val requests = mutableListOf<String>()
        val document = SVG.getFromString(svg(body)).apply {
            setDocumentFontResolver(object : com.caverock.androidsvg.SVGExternalFileResolver() {
                override fun resolveFont(fontFamily: String, fontWeight: Int, fontStyle: String): android.graphics.Typeface {
                    requests += fontFamily
                    throw AssertionError("No rendered text requires a font: $fontFamily")
                }
            })
        }
        val actual = render(document)
        assertInk("owned shape", actual)
        assertArrayEquals("Non-text styling must not change the authored shape", render(svg(body)), actual)
        assertTrue("Default style, shape inheritance and unused definitions must make no synthetic font requests", requests.isEmpty())
    }

    @Test fun strictAliasResolverRejectsActualAbsentGenericUnknownAndInheritedDefaultText() {
        val alias = "alldoc-font-" + "a".repeat(64)
        val position = "x=\"12\" y=\"64\" font-size=\"32\" fill=\"#18212b\""
        val variants = listOf(
            "absent" to "<text $position>Unbound</text>",
            "generic" to "<text $position font-family=\"sans-serif\">Unbound</text>",
            "unknown" to "<text $position font-family=\"alldoc-font-${"b".repeat(64)}\">Unbound</text>",
            "inherited-default" to "<g><text $position><tspan>Unbound</tspan></text></g>",
            "inherited-generic" to "<g font-family=\"serif\"><text $position>Unbound</text></g>",
            "overridden-tspan" to "<text $position font-family=\"$alias\">Bound<tspan font-family=\"serif\">Unbound</tspan></text>",
            "unbound-tref" to "<defs><text id=\"owned-label\" font-family=\"$alias\">Unbound</text></defs>" +
                "<text $position><tref xmlns:xlink=\"http://www.w3.org/1999/xlink\" xlink:href=\"#owned-label\"/></text>",
        )
        for ((label, body) in variants) {
            val requests = mutableListOf<String>()
            val rejection = java.io.IOException("Owned unbound alias in $label text")
            val document = SVG.getFromString(svg(body)).apply {
                setDocumentFontResolver(object : com.caverock.androidsvg.SVGExternalFileResolver() {
                    override fun resolveFont(fontFamily: String, fontWeight: Int, fontStyle: String): android.graphics.Typeface {
                        requests += fontFamily
                        if (fontFamily != alias) throw rejection
                        return android.graphics.Typeface.MONOSPACE
                    }
                })
            }
            val failure = runCatching { render(document) }.exceptionOrNull()
            assertTrue("Actual $label text must propagate strict binding rejection rather than silently draw", failure === rejection)
            assertTrue("The real unbound $label run must reach the resolver", requests.any { it != alias })
            when (label) {
                "generic" -> assertEquals("sans-serif", requests.last())
                "unknown" -> assertEquals("alldoc-font-" + "b".repeat(64), requests.last())
                "inherited-generic" -> assertEquals("serif", requests.last())
                "overridden-tspan" -> {
                    assertEquals("serif", requests.last())
                    assertTrue("The bound prefix must resolve before its unbound child run", requests.indexOf(alias) in 0 until requests.lastIndex)
                }
            }
        }
    }

    @Test fun documentFontResolversStaySeparateAndOverrideOnlyTheirOwnGenericTextFamilies() {
        val text = """<text x="12" y="64" font-size="32" font-family="sans-serif" fill="#18212b">WWW iii</text>"""
        val source = svg(text)
        val monoRequests = mutableListOf<String>()
        val serifRequests = mutableListOf<String>()
        fun resolver(face: android.graphics.Typeface, requests: MutableList<String>) =
            object : com.caverock.androidsvg.SVGExternalFileResolver() {
                override fun resolveFont(fontFamily: String, fontWeight: Int, fontStyle: String): android.graphics.Typeface {
                    requests += fontFamily
                    return face
                }
            }
        val mono = SVG.getFromString(source).apply { setDocumentFontResolver(resolver(android.graphics.Typeface.MONOSPACE, monoRequests)) }
        val serif = SVG.getFromString(source).apply { setDocumentFontResolver(resolver(android.graphics.Typeface.SERIF, serifRequests)) }
        val expectedMono = render(svg(text.replace("sans-serif", "monospace")))
        val expectedSerif = render(svg(text.replace("sans-serif", "serif")))
        assertFalse("The selected platform faces must produce a meaningful visual distinction", expectedMono.contentEquals(expectedSerif))
        assertArrayEquals(expectedMono, render(mono))
        assertArrayEquals(expectedSerif, render(serif))
        assertArrayEquals("Rendering another document must not replace this document's font binding", expectedMono, render(mono))
        assertTrue("Generic family requests must reach the document resolver", "sans-serif" in monoRequests)
        assertTrue("Each document must own its own resolver calls", "sans-serif" in serifRequests)
    }

    @Test fun oneRenderCapturesItsFontResolverForTextAndRequiredFontsTogether() {
        val text = """<text x="12" y="64" font-size="32" font-family="sans-serif" fill="#18212b">WWW iii</text>"""
        val source = svg("""<switch><g requiredFonts="OwnedFace">$text</g><rect width="100" height="80" fill="#e04020"/></switch>""")
        val document = SVG.getFromString(source)
        val originalRequests = mutableListOf<String>()
        val nextRequests = mutableListOf<String>()
        val next = object : com.caverock.androidsvg.SVGExternalFileResolver() {
            override fun resolveFont(fontFamily: String, fontWeight: Int, fontStyle: String): android.graphics.Typeface {
                nextRequests += fontFamily
                return android.graphics.Typeface.SERIF
            }
        }
        document.setDocumentFontResolver(object : com.caverock.androidsvg.SVGExternalFileResolver() {
            override fun resolveFont(fontFamily: String, fontWeight: Int, fontStyle: String): android.graphics.Typeface {
                originalRequests += fontFamily
                document.setDocumentFontResolver(next)
                return android.graphics.Typeface.MONOSPACE
            }
        })
        val expectedMono = render(svg(text.replace("sans-serif", "monospace")))
        val expectedSerif = render(svg(text.replace("sans-serif", "serif")))
        assertArrayEquals("A later binding must not change this render's already captured resolver", expectedMono, render(document))
        assertTrue("Conditional font admission must use that same captured resolver", "OwnedFace" in originalRequests)
        assertTrue("The replacement resolver must remain unused until the next render", nextRequests.isEmpty())
        assertArrayEquals("A subsequent render may capture the new document binding", expectedSerif, render(document))
        assertTrue("The next render's conditional admission must use its own binding", "OwnedFace" in nextRequests)
    }

    @Test fun documentFontConditionalAdmissionUsesTheSameGenericFallbackAsText() {
        val text = """<text x="12" y="64" font-size="32" font-family="sans-serif" fill="#18212b">WWW iii</text>"""
        val fallback = """<rect width="100" height="80" fill="#e04020"/>"""
        val requests = mutableListOf<String>()
        val resolver = object : com.caverock.androidsvg.SVGExternalFileResolver() {
            override fun resolveFont(fontFamily: String, fontWeight: Int, fontStyle: String): android.graphics.Typeface? {
                requests += fontFamily
                return null
            }
        }
        fun conditional(required: String) = SVG.getFromString(
            svg("""<switch><g requiredFonts="$required">$text</g>$fallback</switch>"""),
        ).apply { setDocumentFontResolver(resolver) }
        assertArrayEquals("An unmanaged generic family must have the same built-in fallback in both paths", render(svg(text)), render(conditional("sans-serif")))
        assertTrue("The bound resolver must still receive the requested generic name", "sans-serif" in requests)
        assertArrayEquals("A missing non-generic required face must not be invented", render(svg(fallback)), render(conditional("AllDocMissingFace")))
    }

}
