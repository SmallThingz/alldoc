package app.smallthingz.alldoc.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeHomeFormatTest {
    @Test fun commonDocumentsHaveDistinctReadableFallbacks() {
        val cases = mapOf(
            "Slides.pptx" to NativeHomeFormat.SLIDE,
            "Draft.docx" to NativeHomeFormat.WORD,
            "Budget.xlsx" to NativeHomeFormat.SHEET,
            "Report.pdf" to NativeHomeFormat.PDF,
            "Notes.txt" to NativeHomeFormat.OTHER,
            "Output.LOG" to NativeHomeFormat.OTHER,
            "Page.html" to NativeHomeFormat.OTHER,
        )
        for ((title, expected) in cases) {
            val actual = nativeHomeFormat(title, null, null)
            assertEquals(title, expected, actual)
            assertTrue(actual.spoken.isNotBlank())
            assertTrue(actual.glyph.length in 2..4)
        }
        assertNotEquals(NativeHomeFormat.PDF.lightTint, NativeHomeFormat.SLIDE.lightTint)
        assertNotEquals(NativeHomeFormat.WORD.darkTint, NativeHomeFormat.SHEET.darkTint)
    }

    @Test fun metadataRoutesExtensionlessFilesAndVerifiedRawViews() {
        assertEquals(NativeHomeFormat.PDF, nativeHomeFormat("download", "application/pdf", null))
        assertEquals(NativeHomeFormat.SLIDE, nativeHomeFormat("Deck.pptx", "text/plain", null))
        assertEquals(NativeHomeFormat.TEXT, nativeHomeFormat("Deck.pptx", "text/plain", "a".repeat(64)))
        assertEquals(NativeHomeFormat.OTHER, nativeHomeFormat("unknown", null, null))
    }

    @Test fun removedFormatsHaveNoReaderLabelsAndDrawingLabelsRemain() {
        fun assertLabels(title: String, mime: String?, glyph: String, spoken: String, hash: String? = null) {
            val format = nativeHomeFormat(title, mime, hash)
            assertEquals(title, glyph, format.glyph)
            assertEquals(title, spoken, format.spoken)
        }
        for (extension in listOf("vcf", "VCARD")) assertLabels("People.$extension", null, NativeHomeFormat.OTHER.glyph, NativeHomeFormat.OTHER.spoken)
        for (extension in listOf("ics", "ifb", "ICAL")) assertLabels("Dates.$extension", null, NativeHomeFormat.OTHER.glyph, NativeHomeFormat.OTHER.spoken)
        for (extension in listOf("odg", "otg", "FODG")) assertLabels("Plan.$extension", null, "ODG", "OpenDocument drawing")
        assertLabels("download", "text/vcard", NativeHomeFormat.OTHER.glyph, NativeHomeFormat.OTHER.spoken)
        assertLabels("download", "text/calendar", NativeHomeFormat.OTHER.glyph, NativeHomeFormat.OTHER.spoken)
        assertLabels("download", "application/vnd.oasis.opendocument.graphics", "ODG", "OpenDocument drawing")
        assertLabels("People.vcf", "text/plain", NativeHomeFormat.OTHER.glyph, NativeHomeFormat.OTHER.spoken, "a".repeat(64))
    }

    @Test fun wordProcessingLabelsApplyToWordOpenDocumentRtfAndPages() {
        for (extension in listOf("docx", "odt", "rtf", "pages")) {
            assertEquals(extension, "Word processing document", nativeHomeFormat("Draft.$extension", null, null).spoken)
        }
    }

    @Test fun diagramCoversIdentifyTheSelectedDocumentInterpretation() {
        for (title in listOf("example-flow.gv", "plan.DOT")) {
            assertEquals(NativeHomeFormat.GRAPHVIZ, nativeHomeFormat(title, null, null))
        }
        assertEquals("DOT", NativeHomeFormat.GRAPHVIZ.glyph)
        assertEquals("Graphviz diagram", NativeHomeFormat.GRAPHVIZ.spoken)
        for (title in listOf("chart.mmd", "chart.MERMAID")) {
            assertEquals(NativeHomeFormat.MERMAID, nativeHomeFormat(title, null, null))
        }
        assertEquals("MMD", NativeHomeFormat.MERMAID.glyph)
        assertEquals("Mermaid diagram", NativeHomeFormat.MERMAID.spoken)
        assertEquals(NativeHomeFormat.MERMAID, nativeHomeFormat("download", "text/vnd.mermaid", null))
        assertEquals(NativeHomeFormat.GRAPHVIZ, nativeHomeFormat("download", "text/vnd.graphviz", null))
        assertEquals(NativeHomeFormat.WORD, nativeHomeFormat("template.dot", "application/msword", null))
        assertEquals(NativeHomeFormat.TEXT, nativeHomeFormat("example-flow.gv", "text/plain", "owned"))
    }
}
