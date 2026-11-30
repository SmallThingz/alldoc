package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.text.Spanned
import android.text.StaticLayout
import android.text.style.ReplacementSpan
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MarkdownDiagramRecoveryTest {
    @Test fun mathPrintRasterKeepsMalformedSourceCodeAndSurroundingText() {
        val document = MarkdownDocument.parse("""
            Before the expression.

            ```math
            \frac{1}{2}
            ```

            ```math
            \frac{1}
            ```

            ```kotlin
            val result = 2
            ```

            After the expression.
        """.trimIndent())
        val signal = CancellationSignal()
        val calls = mutableListOf<String>()
        MarkdownSession("math.md", "text/markdown", document.toDocument(), signal, renderDiagram = { source, engine, _ ->
            assertEquals("math", engine)
            calls += source
            if (source == "\\frac{1}{2}") svg() else throw DiagramSourceException("Expected denominator.")
        }).use { session ->
            val printed = session.renderPrintPage(0, 640, signal)
            try {
                val display = layout(session)
                assertEquals(1, owned(session).size)
                assertEquals(100, owned(session).single().width)
                assertInk(printed, display, "Before the expression.")
                assertInk(printed, display, "Math expression unavailable")
                assertInk(printed, display, "\\frac{1}")
                assertInk(printed, display, "val result = 2")
                assertInk(printed, display, "After the expression.")
                assertEquals(listOf("\\frac{1}", "\\frac{1}{2}"), calls)
                canonical(session, document, signal)
            } finally { printed.recycle() }
        }
    }

    private val original = ThemeSettings(ReadingMode.ORIGINAL)
    private fun svg() = DiagramGraphic("""<svg xmlns="http://www.w3.org/2000/svg" width="100" height="20"><rect width="100" height="20" fill="#ff0000"/></svg>""", 100f, 20f)
    private fun layout(session: MarkdownSession): StaticLayout =
        MarkdownSession::class.java.getDeclaredField("cached").apply { isAccessible = true }.get(session) as StaticLayout
    @Suppress("UNCHECKED_CAST")
    private fun owned(session: MarkdownSession): List<Bitmap> =
        (MarkdownSession::class.java.getDeclaredField("diagramBitmaps").apply { isAccessible = true }.get(session) as List<Bitmap>).toList()
    private fun canonical(session: MarkdownSession, document: MarkdownDocument, signal: CancellationSignal) {
        assertSame(document, session.markdown(signal))
        assertEquals(document.plainText, session.bodyText(signal))
        assertEquals(document.exportText(), session.text(signal))
        assertEquals(document.toJson(), session.json(signal))
        for (block in document.blocks)
            assertEquals(block.content.text, document.plainText.substring(block.start, block.start + block.content.text.length))
    }
    private fun assertInk(image: Bitmap, layout: StaticLayout, phrase: String) {
        val index = layout.text.toString().indexOf(phrase)
        assertTrue("Missing actual display text: $phrase", index >= 0)
        val line = layout.getLineForOffset(index)
        // Output width 640 equals the session's layout coordinate width; the layout margin is 28.
        val top = 28 + layout.getLineTop(line)
        val bottom = 28 + layout.getLineBottom(line)
        var ink = 0
        for (y in top until bottom.coerceAtMost(image.height)) for (x in 28 until image.width - 28)
            if (image.getPixel(x, y) and 0x00ffffff != 0x00ffffff) ink++
        assertTrue("No raster ink for $phrase", ink > 5)
    }

    private fun pixels(bitmap: Bitmap) = IntArray(bitmap.width * bitmap.height).also {
        bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    }
    private fun colorBounds(bitmap: Bitmap, color: Int): Rect {
        val result = Rect(bitmap.width, bitmap.height, 0, 0)
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) if (bitmap.getPixel(x, y) == color) {
            result.left = minOf(result.left, x); result.top = minOf(result.top, y)
            result.right = maxOf(result.right, x + 1); result.bottom = maxOf(result.bottom, y + 1)
        }
        assertFalse("The fixture must paint its authored color", result.isEmpty)
        return result
    }
    private fun assertSingleDiagramSpan(session: MarkdownSession) {
        val text = layout(session).text as Spanned
        val spans = text.getSpans(0, text.length, ReplacementSpan::class.java)
            .filter { it.javaClass.simpleName == "DiagramImageSpan" }
        assertEquals(1, spans.size)
    }

    @Test fun diagramAppearanceUsesOriginalCacheAndLeavesOriginalCoverPrintAndExportsUnchanged() {
        val heading = "Reading appearance"
        val document = MarkdownDocument.parse("# $heading\n\n```mermaid\nOwned synthetic diagram\n```")
        val signal = CancellationSignal()
        var calls = 0
        lateinit var retained: Bitmap
        val graphic = DiagramGraphic("""<svg xmlns="http://www.w3.org/2000/svg" width="240" height="120">
            <rect width="240" height="120" fill="#ffffff"/>
            <rect x="16" y="16" width="48" height="4" fill="#000000"/>
            <rect x="80" y="32" width="80" height="56" fill="#ff0000"/>
        </svg>""", 240f, 120f)
        MarkdownSession("appearance.md", "text/markdown", document.toDocument(), signal, renderDiagram = { _, _, _ ->
            calls++; graphic
        }).use { session ->
            val first = session.renderPage(0, 640, original, signal)
            val originalPixels: IntArray
            val offsetX: Int
            val offsetY: Int
            val probes: List<Pair<Int, Int>>
            try {
                retained = owned(session).single()
                val sourceRed = colorBounds(retained, Color.RED)
                val pageRed = colorBounds(first, Color.RED)
                val ink = colorBounds(retained, Color.BLACK)
                assertEquals(sourceRed.width(), pageRed.width())
                assertEquals(sourceRed.height(), pageRed.height())
                offsetX = pageRed.left - sourceRed.left
                offsetY = pageRed.top - sourceRed.top
                probes = listOf(ink.centerX() to (ink.bottom + sourceRed.top) / 2,
                    ink.centerX() to ink.centerY(), sourceRed.centerX() to sourceRed.centerY())
                assertEquals(Color.WHITE, retained.getPixel(probes[0].first, probes[0].second))
                for ((x, y) in probes) assertEquals(retained.getPixel(x, y), first.getPixel(x + offsetX, y + offsetY))
                originalPixels = pixels(first)
            } finally { first.recycle() }
            val sourcePixels = pixels(retained)
            val cover = session.renderCover(0, 320, 160, signal)
            val coverPixels = try { pixels(cover) } finally { cover.recycle() }
            val printed = session.renderPrintPage(0, 640, signal)
            try { assertArrayEquals(originalPixels, pixels(printed)) } finally { printed.recycle() }
            val settings = listOf(ThemeSettings(ReadingMode.ADAPTIVE),
                ThemeSettings(ReadingMode.SEPIA, ImageTreatment.RECOLOR, paperRoughness = 0),
                ThemeSettings(ReadingMode.HIGH_CONTRAST, ImageTreatment.RECOLOR),
                ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, ImageTreatment.RECOLOR),
                ThemeSettings(ReadingMode.ADAPTIVE, ImageTreatment.KEEP),
                ThemeSettings(ReadingMode.ADAPTIVE, ImageTreatment.DIM),
                ThemeSettings(ReadingMode.INVERT))
            val headingIndex = layout(session).text.toString().indexOf(heading)
            assertTrue(headingIndex >= 0)
            val headingLine = layout(session).getLineForOffset(headingIndex)
            val headingTop = 28 + layout(session).getLineTop(headingLine)
            val headingBottom = 28 + layout(session).getLineBottom(headingLine)
            for (width in listOf(640, 320)) {
                val divisor = 640 / width
                // Compare the opaque diagram interior at this exact output scale.
                val left = (offsetX + divisor - 1) / divisor + 1
                val top = (offsetY + divisor - 1) / divisor + 1
                val right = (offsetX + retained.width) / divisor - 1
                val bottom = (offsetY + retained.height) / divisor - 1
                assertTrue(right > left && bottom > top)
                fun diagramPixels(image: Bitmap) = IntArray((right - left) * (bottom - top)).also {
                    image.getPixels(it, 0, right - left, left, top, right - left, bottom - top)
                }
                val baseline = session.renderPage(0, width, original, signal)
                val (expected, originalAtScale) = try {
                    diagramPixels(baseline) to pixels(baseline)
                } finally { baseline.recycle() }
                assertTrue("The original render must contain authored red at width $width", Color.RED in expected)
                assertTrue(Color.WHITE in expected && Color.BLACK in expected)
                repeat(2) {
                    for (setting in settings) {
                        val image = session.renderPage(0, width, setting, signal)
                        try {
                            val palette = DocumentColors.palette(setting)
                            assertArrayEquals("Embedded pixels at width $width with $setting", expected, diagramPixels(image))
                            assertEquals("Semantic paper", palette.background, image.getPixel(0, 0))
                            var ink = 0
                            for (y in headingTop / divisor until headingBottom / divisor) for (x in 0 until width)
                                if (image.getPixel(x, y) == palette.foreground) ink++
                            assertTrue("Semantic heading ink at width $width with $setting", ink > 5)
                        } finally { image.recycle() }
                        assertSame(retained, owned(session).single())
                        assertFalse(retained.isRecycled)
                        assertArrayEquals(sourcePixels, pixels(retained))
                        assertEquals("Appearance changes must not rerun the diagram engine", 1, calls)
                        assertSingleDiagramSpan(session)
                        canonical(session, document, signal)
                    }
                    val restored = session.renderPage(0, width, original, signal)
                    try { assertArrayEquals(originalAtScale, pixels(restored)) } finally { restored.recycle() }
                }
            }
            val afterCover = session.renderCover(0, 320, 160, signal)
            try { assertArrayEquals(coverPixels, pixels(afterCover)) } finally { afterCover.recycle() }
            val afterPrint = session.renderPrintPage(0, 640, signal)
            try { assertArrayEquals(originalPixels, pixels(afterPrint)) } finally { afterPrint.recycle() }
            assertSingleDiagramSpan(session)
            assertSame(retained, owned(session).single())
            assertArrayEquals(sourcePixels, pixels(retained))
            assertEquals(1, calls)
            canonical(session, document, signal)
        }
        assertTrue("Only session close retires the cached original", retained.isRecycled)
    }

    @Test fun cancelledAppearanceRequestPreservesCachedDiagramAndNextRender() {
        val document = MarkdownDocument.diagram("Owned cancellation fixture", "mermaid")
        val signal = CancellationSignal()
        var calls = 0
        lateinit var retained: Bitmap
        MarkdownSession("cancel-appearance.md", "text/markdown", document.toDocument(), signal, renderDiagram = { _, _, _ ->
            calls++; svg()
        }).use { session ->
            val first = session.renderPage(0, 640, original, signal)
            val baseline = try { pixels(first) } finally { first.recycle() }
            retained = owned(session).single()
            val sourcePixels = pixels(retained)
            val cancelled = CancellationSignal().apply { cancel() }
            // Early cancellation is deterministic; this does not claim cancellation during derivative allocation.
            assertThrows(OperationCanceledException::class.java) {
                session.renderPage(0, 640, ThemeSettings(ReadingMode.ADAPTIVE), cancelled)
            }
            assertFalse(retained.isRecycled)
            assertSame(retained, owned(session).single())
            assertArrayEquals(sourcePixels, pixels(retained))
            assertSingleDiagramSpan(session)
            val recovered = session.renderPage(0, 640, original, signal)
            try { assertArrayEquals(baseline, pixels(recovered)) } finally { recovered.recycle() }
            assertEquals(1, calls)
            canonical(session, document, signal)
        }
        assertTrue(retained.isRecycled)
    }

    @Test fun sourceFailureRetainsSurroundingMarkdownAndValidImageWithoutChangingExports() {
        val bad = "flowchart LR\nA[broken"
        val source = "# Heading kept\n\n| Key | Value |\n| --- | --- |\n| One | Two |\n\n```mermaid\nvalid\n```\n\n```mermaid\n$bad\n```\n\nFooter kept"
        val document = MarkdownDocument.parse(source)
        val signal = CancellationSignal()
        val calls = mutableListOf<String>()
        lateinit var retained: Bitmap
        MarkdownSession("mixed.md", "text/markdown", document.toDocument(), signal, renderDiagram = { text, engine, _ ->
            assertEquals("mermaid", engine); calls += text
            if (text == bad) throw DiagramSourceException("Parse error on line 2")
            svg()
        }).use { session ->
            val image = session.renderPage(0, 640, original, signal)
            try {
                val actual = layout(session)
                val shown = actual.text.toString()
                assertTrue(shown.contains("[Mermaid diagram unavailable: Parse error on line 2]\n$bad"))
                for (phrase in listOf("Heading kept", "One", "Parse error", "A[broken", "Footer kept"))
                    assertInk(image, actual, phrase)
                val images = (actual.text as Spanned).getSpans(0, actual.text.length, ReplacementSpan::class.java)
                assertTrue("Successful diagram lost its image span", images.any { it.javaClass.simpleName == "DiagramImageSpan" })
                var red = 0
                for (y in 0 until image.height) for (x in 0 until image.width) {
                    val pixel = image.getPixel(x, y)
                    if ((pixel shr 16 and 255) > 240 && (pixel shr 8 and 255) < 20 && (pixel and 255) < 20) red++
                }
                assertTrue("Valid SVG did not produce coloured raster pixels", red > 200)
                canonical(session, document, signal)
                retained = owned(session).single()
                assertFalse(retained.isRecycled)
            } finally { image.recycle() }
            val again = session.renderPage(0, 640, original, signal)
            again.recycle()
            assertEquals(listOf(bad, "valid"), calls)
        }
        assertTrue("Session close must retire the successful embedded bitmap", retained.isRecycled)
    }

    @Test fun emptyFencesBeforeTableAndAtEofStayVisibleWithoutRendering() {
        val document = MarkdownDocument.parse("```mermaid\n```\n\n| Key | Value |\n| --- | --- |\n| One | Two |\n\nFooter\n\n```dot\n```")
        assertEquals(2, document.diagrams().size)
        assertTrue(document.diagrams().all { it.source.isEmpty() && it.complete })
        val signal = CancellationSignal()
        MarkdownSession("empty.md", "text/markdown", document.toDocument(), signal, renderDiagram = { _, _, _ ->
            error("An explicitly empty fence must not invoke a renderer")
        }).use { session ->
            val image = session.renderPage(0, 640, original, signal)
            try {
                val actual = layout(session)
                val shown = actual.text.toString()
                val first = "[Mermaid diagram unavailable: The diagram source is empty.]"
                val last = "[Graphviz diagram unavailable: The diagram source is empty.]"
                assertTrue(shown.startsWith(first)); assertTrue(shown.endsWith(last))
                assertTrue(shown.indexOf("Key") > shown.indexOf(first))
                assertTrue(shown.indexOf("Footer") < shown.indexOf(last))
                for (phrase in listOf(first, "One", "Footer", last)) assertInk(image, actual, phrase)
                canonical(session, document, signal)
            } finally { image.recycle() }
        }
    }

    @Test fun retainedIncompleteFenceShowsLiteralPrefixWithoutInventingACompleteGraph() {
        val document = MarkdownDocument.parse("# Retained heading\n\n```mermaid\nflowchart LR\nA --> B\n```", truncated = true)
        assertFalse(document.diagrams().single().complete)
        val signal = CancellationSignal()
        MarkdownSession("excerpt.md", "text/markdown", document.toDocument(), signal, renderDiagram = { _, _, _ ->
            error("An incomplete retained fence must not invoke a renderer")
        }).use { session ->
            val image = session.renderPage(0, 640, original, signal)
            try {
                val actual = layout(session)
                assertTrue(actual.text.contains("The diagram is incomplete in the retained document excerpt."))
                assertTrue(actual.text.contains("flowchart LR\nA --> B"))
                assertInk(image, actual, "Retained heading")
                assertInk(image, actual, "A --> B")
                canonical(session, document, signal)
            } finally { image.recycle() }
        }
    }

    @Test fun rendererAndCancellationFailuresPropagateAndRetireEarlierBitmaps() {
        val document = MarkdownDocument.parse("```mermaid\nfails\n```\n\n```mermaid\nvalid\n```")
        for (failure in listOf(IOException("WebView unavailable"), OperationCanceledException("cancelled"), AssertionError("renderer invariant"))) {
            val signal = CancellationSignal()
            lateinit var session: MarkdownSession
            var retained: Bitmap? = null
            session = MarkdownSession("fatal.md", "text/markdown", document.toDocument(), signal, renderDiagram = { text, _, _ ->
                if (text == "fails") { retained = owned(session).single(); throw failure }
                svg()
            })
            session.use {
                val actual = assertThrows(failure.javaClass) { session.renderPage(0, 640, original, signal) }
                assertSame(failure, actual)
                assertTrue(checkNotNull(retained).isRecycled)
                assertTrue(owned(session).isEmpty())
                canonical(session, document, signal)
            }
        }
    }

    @Test fun cancellationAfterVerifiedSourceErrorStillPropagates() {
        val document = MarkdownDocument.diagram("bad", "mermaid")
        val signal = CancellationSignal()
        MarkdownSession("cancel.md", "text/markdown", document.toDocument(), signal, renderDiagram = { _, _, _ ->
            signal.cancel(); throw DiagramSourceException("syntax")
        }).use { session ->
            assertThrows(OperationCanceledException::class.java) { session.renderPage(0, 640, original, signal) }
            assertTrue(owned(session).isEmpty())
        }
    }

    @Test fun localRecoveryDoesNotBypassDiagramCountOrRasterLimits() {
        val signal = CancellationSignal()
        val tooMany = MarkdownDocument.parse((1..33).joinToString("\n\n") { "```mermaid\n```" })
        assertEquals(33, tooMany.diagrams().size)
        MarkdownSession("many.md", "text/markdown", tooMany.toDocument(), signal, renderDiagram = { _, _, _ ->
            error("Diagram admission must run first")
        }).use { session ->
            assertThrows(MarkdownDiagramImageLimitException::class.java) { session.renderPage(0, 640, original, signal) }
        }
        MarkdownSession("huge.md", "text/markdown", MarkdownDocument.diagram("valid", "mermaid").toDocument(), signal,
            renderDiagram = { _, _, _ -> DiagramGraphic("<svg/>", 1f, 10000f) }).use { session ->
            assertThrows(MarkdownDiagramImageLimitException::class.java) { session.renderPage(0, 640, original, signal) }
            assertTrue(owned(session).isEmpty())
        }
    }
}
