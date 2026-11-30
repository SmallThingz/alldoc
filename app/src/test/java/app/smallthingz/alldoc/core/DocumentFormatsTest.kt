package app.smallthingz.alldoc.core

import org.junit.Assert.*
import org.junit.Test

class DocumentFormatsTest {
    @Test fun registryContainsOnlyTheDocumentFamiliesAndUniqueExtensions() {
        val extensions = DocumentFormats.all.flatMap { it.extensions }
        assertEquals(47, extensions.size)
        assertEquals(extensions.size, extensions.toSet().size)
        assertEquals("graphviz", DocumentFormats.find("diagram.dot")?.id)
        assertEquals("document.doc", DocumentFormats.routingName("template.dot", "application/msword"))
        assertEquals("diagram.dot", DocumentFormats.routingName("diagram.dot", "text/vnd.graphviz"))
        assertEquals("diagram.dot", DocumentFormats.routingName("diagram.dot", null))
        assertEquals("markdown", DocumentFormats.find("README.MARKDOWN")?.id)
        assertEquals("fictionbook", DocumentFormats.find("book.fb2")?.id)
        for (extension in listOf("json", "xml", "csv", "kt", "svg", "png", "psd", "tiff", "obj", "stl", "eml", "msg", "pem"))
            assertFalse(extension, DocumentFormats.supportedName("file.$extension"))
        assertTrue(DocumentFormats.pickerMimeTypes.contains("text/markdown"))
        assertTrue("Generic MIME can carry an authored document in the system picker", DocumentFormats.pickerMimeTypes.contains("text/plain"))
        assertTrue(DocumentFormats.intentMimeTypes.contains("application/vnd.ms-word.document.macroenabled.12"))
        assertTrue(DocumentFormats.intentMimeTypes.all { it == it.lowercase(java.util.Locale.ROOT) })
        assertTrue(DocumentFormats.pickerMimeTypes.contains("application/vnd.ms-word.document.macroEnabled.12"))
        assertFalse(DocumentFormats.intentMimeTypes.contains("text/plain"))
        assertNull(DocumentFormats.find("readme.txt"))
        assertNull(DocumentFormats.mimeType("output.log"))
        assertEquals("text/vnd.graphviz", DocumentFormats.mimeType("diagram.dot"))
        assertEquals("text/markdown", DocumentFormats.mimeType("README.markdown"))
        assertFalse(DocumentFormats.pickerMimeTypes.any { '*' in it || it.startsWith("image/") })
    }

    @Test fun rtfAliasesRecognizeUnnamedDocumentsAndPreserveTheCanonicalExportType() {
        for (alias in listOf("application/x-rtf", "text/x-rtf")) {
            assertTrue(alias in DocumentFormats.intentMimeTypes)
            assertTrue(alias in DocumentFormats.pickerMimeTypes)
            val hint = " ${alias.uppercase(java.util.Locale.ROOT)}; charset=windows-1252 "
            assertEquals("document.rtf", DocumentFormats.routingName("attachment", hint))
            assertEquals("notes.md", DocumentFormats.routingName("notes.md", hint))
        }
        assertEquals("application/rtf", DocumentFormats.mimeType("notes.rtf"))
    }

    @Test fun everyMacroFormatRetainsNormalizedIntentAndProviderHintRecognition() {
        val types = mapOf(
            "application/vnd.ms-word.document.macroEnabled.12" to "docm",
            "application/vnd.ms-word.template.macroEnabled.12" to "dotm",
            "application/vnd.ms-excel.sheet.macroEnabled.12" to "xlsm",
            "application/vnd.ms-excel.template.macroEnabled.12" to "xltm",
            "application/vnd.ms-powerpoint.presentation.macroEnabled.12" to "pptm",
            "application/vnd.ms-powerpoint.slideshow.macroEnabled.12" to "ppsm",
            "application/vnd.ms-powerpoint.template.macroEnabled.12" to "potm",
        )
        for ((providerType, extension) in types) {
            val normalized = providerType.lowercase(java.util.Locale.ROOT)
            assertTrue(normalized in DocumentFormats.intentMimeTypes)
            assertTrue(providerType in DocumentFormats.pickerMimeTypes)
            assertEquals(normalized, DocumentFormats.mimeType("file.$extension"))
            for (hint in listOf(providerType, normalized, " ${providerType.uppercase(java.util.Locale.ROOT)} ; charset=UTF-8 "))
                assertEquals("document.$extension", DocumentFormats.routingName("opaque", hint))
            assertTrue(DocumentFormats.supportedName("file.$extension"))
        }
    }
}
