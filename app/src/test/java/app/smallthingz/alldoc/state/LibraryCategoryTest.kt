package app.smallthingz.alldoc.state

import app.smallthingz.alldoc.core.DocumentFormats
import app.smallthingz.alldoc.core.DocumentProbe
import org.junit.Assert.assertEquals
import org.junit.Test

class LibraryCategoryTest {
    @Test fun familySignaturesPreserveCompatibleNamesWithoutClassifyingMisleadingExtensions() {
        val compound = "application/x-ole-storage"
        for ((extension, category) in mapOf("doc" to LibraryCategory.DOCUMENTS, "dot" to LibraryCategory.DOCUMENTS,
            "xls" to LibraryCategory.SPREADSHEETS, "ppt" to LibraryCategory.PRESENTATIONS,
            "pps" to LibraryCategory.PRESENTATIONS, "pot" to LibraryCategory.PRESENTATIONS))
            assertEquals(category, LibraryCategory.of("document.$extension", compound))
        for (extension in listOf("pdf", "kt", "svg", "txt"))
            assertEquals(LibraryCategory.OTHER, LibraryCategory.of("renamed.$extension", compound))
        // Text .dot files are supported diagrams; the compound signature above still selects Word.
        assertEquals(LibraryCategory.DOCUMENTS, LibraryCategory.of("graph.dot", "text/plain"))
        assertEquals(LibraryCategory.OTHER, LibraryCategory.of("code.kt", "text/plain"))
        for ((extension, category) in mapOf("pages" to LibraryCategory.DOCUMENTS,
            "numbers" to LibraryCategory.SPREADSHEETS, "key" to LibraryCategory.PRESENTATIONS))
            assertEquals(category, LibraryCategory.of("document.$extension", "application/vnd.apple.pages"))
        assertEquals(LibraryCategory.DOCUMENTS, LibraryCategory.of("renamed.kt", "application/vnd.apple.pages"))
        assertEquals(LibraryCategory.SPREADSHEETS, LibraryCategory.of("renamed.pages", "application/vnd.apple.numbers"))
    }

    @Test fun diagramDocumentsKeepTextHintsWithoutOverridingIncompatibleSignatures() {
        fun resolvedFormat(name: String, mime: String): String? = DocumentProbe.documentName(
            name, mime, DocumentProbe.Identification(mime))?.let { DocumentFormats.find(it)?.id }
        for (extension in listOf("dot", "gv", "mmd", "mermaid")) {
            for (mime in listOf(null, "text/plain", "application/octet-stream"))
                assertEquals("diagram.$extension ($mime)", LibraryCategory.DOCUMENTS,
                    LibraryCategory.of("diagram.$extension", mime))
            assertEquals(if (extension in listOf("dot", "gv")) "graphviz" else "mermaid",
                resolvedFormat("diagram.$extension", "text/plain"))
            assertEquals("Image signatures reject diagram.$extension", LibraryCategory.OTHER,
                LibraryCategory.of("diagram.$extension", "image/png"))
            if (extension != "dot") assertEquals("Compound files are not diagram.$extension", LibraryCategory.OTHER,
                LibraryCategory.of("diagram.$extension", "application/x-ole-storage"))
        }
        for (mime in listOf("text/vnd.graphviz", "text/vnd.mermaid"))
            assertEquals(mime, LibraryCategory.DOCUMENTS, LibraryCategory.of("renamed.kt", mime))
        for (mime in listOf("application/x-ole-storage", "application/msword")) {
            assertEquals(LibraryCategory.DOCUMENTS, LibraryCategory.of("template.dot", mime))
            assertEquals("word", resolvedFormat("template.dot", mime))
        }
    }
}
