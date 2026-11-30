package app.smallthingz.alldoc.state

import org.junit.Assert.*
import org.junit.Test

class LibraryDocumentTest {
    @Test fun documentCategoriesUseResolvedContentAndKeepStableStorageCodes() {
        assertEquals(listOf(0, 1, 2, 3), LibraryCategory.available.map { it.code })
        for ((name, mime, expected) in listOf(
            Triple("readme.md", "text/plain", LibraryCategory.DOCUMENTS),
            Triple("readme.md", "Application/Octet-Stream; charset=UTF-8", LibraryCategory.DOCUMENTS),
            Triple("site.html", "text/html", LibraryCategory.OTHER),
            Triple("renamed.bin", "application/pdf", LibraryCategory.DOCUMENTS),
            // TXT/LOG remain excluded document inputs, including when MIME hints another format.
            Triple("renamed.txt", "application/pdf", LibraryCategory.OTHER),
            Triple("renamed.LOG", "application/pdf", LibraryCategory.OTHER),
            Triple("template.dot", "application/x-ole-storage", LibraryCategory.DOCUMENTS),
            Triple("deck.key", "application/vnd.apple.pages", LibraryCategory.PRESENTATIONS),
            Triple("sheet.numbers", "application/vnd.apple.pages", LibraryCategory.SPREADSHEETS),
            Triple("book.fb2", "text/plain", LibraryCategory.BOOKS),
            Triple("code.dot", "text/plain", LibraryCategory.DOCUMENTS),
            Triple("graph.gv", "text/vnd.graphviz", LibraryCategory.DOCUMENTS),
            Triple("flow.mmd", "text/vnd.mermaid", LibraryCategory.DOCUMENTS),
            Triple("flow.mermaid", "text/plain", LibraryCategory.DOCUMENTS),
            Triple("code.kt", "text/plain", LibraryCategory.OTHER),
            Triple("renamed.dot", "image/png", LibraryCategory.OTHER),
            Triple("renamed.gv", "application/x-ole-storage", LibraryCategory.OTHER),
            Triple("renamed.pdf", "image/png", LibraryCategory.OTHER),
            Triple("mail.eml", "text/plain", LibraryCategory.OTHER),
        )) assertEquals(name, expected, LibraryCategory.of(name, mime))
        assertEquals(LibraryCategory.IMAGES, LibraryCategory.fromCode(6))
        assertFalse(LibraryCategory.IMAGES in LibraryCategory.available)
    }
}
