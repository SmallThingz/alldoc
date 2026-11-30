package app.smallthingz.alldoc.engine

import android.content.Context
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.text.StaticLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.core.DocumentParser
import app.smallthingz.alldoc.state.LibraryCategory
import app.smallthingz.alldoc.ui.searchOffsets
import java.io.File
import java.io.StringWriter
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TexSessionTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val source = """
        \documentclass{article}
        \begin{document}
        Before the first fraction.

        \[\frac{1}{2}\]

        \[\frac{1}\]

        \[x+1\]

        The source after every equation stays searchable.
        \end{document}
    """.trimIndent() + "\n"

    @Test fun ordinaryOpenKeepsTexIdentityAndSourceSearch() = withTex(source) { file ->
        val signal = CancellationSignal()
        open(file, "text/plain", signal).use { session ->
            assertEquals("tex", session.info.format)
            assertEquals("application/x-tex", session.info.mimeType)
            assertEquals("MINIMAL_ARTICLE_PREVIEW", session.info.fidelity)
            assertTrue(session.info.continuous)
            assertEquals(LibraryCategory.DOCUMENTS, LibraryCategory.of(file.name, session.info.mimeType))
            val flow = requireNotNull(session.markdown(signal))
            assertEquals(listOf("\\frac{1}{2}", "\\frac{1}", "x+1"), flow.diagrams().map { it.renderSource })
            for (query in listOf("Before the first fraction.", "\\[\\frac{1}\\]", "stays searchable."))
                assertArrayEquals(intArrayOf(source.indexOf(query)), searchOffsets(flow.plainText, query))
            assertEquals(source, StringWriter().also { session.writeText(it, signal) }.toString())
            val json = JSONObject(StringWriter().also { session.writeJson(it, signal) }.toString())
            assertEquals("tex", json.getString("format"))
            val blocks = json.getJSONArray("sections").getJSONObject(0).getJSONArray("blocks")
            assertEquals(source, (0 until blocks.length()).joinToString("") { blocks.getJSONObject(it).getString("text") })
        }
    }

    @Test fun ordinaryOpenUsesContinuousPreviewForAnArticleWithoutEquations() {
        val body = "An article with ordinary prose.\n\nA second paragraph."
        val original = "\\documentclass{article}\n\\begin{document}\n$body\n\\end{document}\n"
        withTex(original) { file ->
            val signal = CancellationSignal()
            open(file, "application/x-tex", signal).use { session ->
                assertEquals("MINIMAL_ARTICLE_PREVIEW", session.info.fidelity)
                assertTrue(session.info.continuous)
                val flow = requireNotNull(session.markdown(signal))
                assertEquals(body, flow.plainText.substring(requireNotNull(flow.texArticleBody)))
                assertTrue(flow.diagrams().isEmpty())
                assertEquals(original, StringWriter().also { session.writeText(it, signal) }.toString())
            }
        }
    }

    @Test fun bundledArticleCoverUsesTheAdmittedBodyAndBothEquationSpans() {
        val original = context.assets.open("examples/text/integral-and-series.tex").bufferedReader().use { it.readText() }
        withTex(original) { file ->
            val signal = CancellationSignal()
            MarkdownSession(file.name, "application/x-tex", DocumentParser.parse(file), signal, context).use { session ->
                val cover = session.renderCover(0, 144, 192, signal)
                try {
                    assertEquals("An integral measures the area under the curve on the unit interval.\n\n\ufffc\n\n" +
                        "This sum gives the same value as a convergent series.\n\n\ufffc", printedText(session))
                    assertEquals(original, session.bodyText(signal))
                } finally { cover.recycle() }
            }
        }
    }

    @Test fun nativePrintRendersBothValidEquationsAndKeepsMalformedSource() = withTex(source) { file ->
        val signal = CancellationSignal()
        MarkdownSession(file.name, "application/x-tex", DocumentParser.parse(file), signal, context).use { session ->
            val printed = session.renderPrintPage(0, 640, signal)
            try {
                val display = printedText(session)
                assertEquals(2, display.count { it == '\ufffc' })
                assertEquals(1, "[Math expression unavailable:".toRegex(RegexOption.LITERAL).findAll(display).count())
                assertFalse(display.contains("\\documentclass"))
                assertTrue(display.contains("\n\\[\\frac{1}\\]"))
                assertTrue(display.substringAfterLast('\ufffc').contains("The source after every equation stays searchable."))
            } finally { printed.recycle() }
        }
    }

    @Test fun localPrintFailureKeepsItsLiteralSpanAndTheLaterEquation() = withTex(source) { file ->
        val signal = CancellationSignal()
        val calls = mutableListOf<String>()
        val document = DocumentParser.parse(file)
        MarkdownSession(file.name, "application/x-tex", document, signal, renderDiagram = { equation, engine, _ ->
            assertEquals("math", engine)
            calls += equation
            if (equation == "\\frac{1}") throw DiagramSourceException("Expected a denominator.")
            DiagramGraphic("""<svg xmlns="http://www.w3.org/2000/svg" width="100" height="20"><rect width="100" height="20" fill="#ff0000"/></svg>""", 100f, 20f)
        }).use { session ->
            val printed = session.renderPrintPage(0, 640, signal)
            try {
                val display = printedText(session)
                assertEquals(listOf("x+1", "\\frac{1}", "\\frac{1}{2}"), calls)
                assertTrue(display.contains("[Math expression unavailable: Expected a denominator.]\n\\[\\frac{1}\\]"))
                assertTrue(display.contains("Before the first fraction."))
                assertTrue(display.contains("The source after every equation stays searchable."))
                assertEquals(2, display.count { it == '\ufffc' })
                assertEquals(source, session.text(signal))
            } finally { printed.recycle() }
        }
    }

    @Test fun paperWithPreambleRetainsCompleteWindowedTextAndTailSearch() {
        val marker = "Canonical tail marker"
        val literal = "\\documentclass{article}\n\\usepackage{amsmath}\n\\begin{document}\n" +
            ("The original text stays accessible in source mode.\n").repeat(1500) +
            "\\[\\frac{1}{2}\\]\n$marker\n\\end{document}\n"
        withTex(literal) { file ->
            val signal = CancellationSignal()
            open(file, "application/x-tex", signal).use { session ->
                assertEquals("tex", session.info.format)
                assertEquals("SOURCE_TEXT", session.info.fidelity)
                assertTrue(session.info.windowedText)
                assertNull(session.markdown(signal))
                assertEquals(literal, StringWriter().also { session.writeText(it, signal) }.toString())
                assertEquals(1L, requireNotNull(session.findText(marker, 0, signal)).totalCount)
            }
        }
    }

    private fun open(file: File, mime: String, signal: CancellationSignal): DocumentSession =
        DocumentEngine.open(context, ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), file.name, mime, signal)

    private fun printedText(session: MarkdownSession): String =
        (MarkdownSession::class.java.getDeclaredField("cached").apply { isAccessible = true }
            .get(session) as StaticLayout).text.toString()

    private fun withTex(text: String, action: (File) -> Unit) {
        val file = File.createTempFile("tex-session-", ".tex", context.cacheDir)
        try { file.writeText(text); action(file) }
        finally { file.delete() }
    }
}
