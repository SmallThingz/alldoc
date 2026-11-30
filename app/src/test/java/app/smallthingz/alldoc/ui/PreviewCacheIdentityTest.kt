package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.core.DocumentFormats
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PreviewCacheIdentityTest {
    @get:Rule val temporary = TemporaryFolder()
    private val hash = "ab12".repeat(16)

    @Test fun normalizedInterpretationsSeparateTheSameSourceAndKeepItsDigest() {
        val markdown = PreviewCacheIdentity.key(hash, "text/markdown")
        val epub = PreviewCacheIdentity.key(hash, "application/epub+zip")
        val plain = PreviewCacheIdentity.key(hash, "text/plain")
        assertEquals("$hash-md-math2-svg5", markdown)
        assertEquals("$hash-epub", epub)
        assertEquals("", plain)
        assertEquals(3, setOf(markdown, epub, plain).size)
        val cases = listOf(
            "md-math2-svg5" to listOf("text/markdown", " TEXT/MARKDOWN ; charset=UTF-8 "),
            "epub" to listOf("application/epub+zip", " Application/Epub+Zip; charset=utf-8"),
            "tex-article1" to listOf("application/x-tex", " TEXT/X-TEX ; charset=utf-8 "),
            "rtf-emphasis1" to listOf("application/rtf", "text/rtf", "application/x-rtf", "text/x-rtf"),
            "gv" to listOf("text/vnd.graphviz"),
            "mmd-svg5" to listOf("text/vnd.mermaid"),
            "docx-vello4" to listOf("application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
            "docm-vello4" to listOf("application/vnd.ms-word.document.macroEnabled.12"),
            "pages" to listOf("application/vnd.apple.pages", "application/x-iwork-pages-sffpages"),
        )
        for ((suffix, aliases) in cases) for (mime in aliases) {
            val key = PreviewCacheIdentity.key(hash, mime)
            assertEquals(mime, "$hash-$suffix", key)
            assertEquals(mime, hash, PreviewCacheIdentity.contentHash(key))
            assertTrue(mime, PreviewCacheIdentity.validKey(key))
        }
        assertEquals("$hash:application/x-tex:tex-article1", PreviewCacheIdentity.libraryContentIdentity(hash, "application/x-tex"))
        assertTrue(PreviewCacheIdentity.CACHE_FILE_NAME.matches("$hash-tex.png"))
        val otherHash = "cd34".repeat(16)
        assertEquals("$hash:text/rtf:rtf-emphasis1", PreviewCacheIdentity.libraryContentIdentity(hash, "text/rtf"))
        assertTrue(PreviewCacheIdentity.CACHE_FILE_NAME.matches("$hash-rtf.png"))
        assertEquals("$otherHash-md-math2-svg5", PreviewCacheIdentity.key(otherHash, "text/markdown"))
        assertNotEquals(markdown, PreviewCacheIdentity.key(otherHash, "text/markdown"))
    }

    @Test fun updatedSvgPixelsGetNewMermaidAndMarkdownCoverIdentities() {
        val generation = "cd34".repeat(16)
        val current = PreviewCacheIdentity.key(hash, "text/markdown", generation)
        assertEquals("$hash-md-math2-svg5-fonts-$generation", current)
        assertEquals(generation, PreviewCacheIdentity.fontGeneration(current))
        assertTrue(PreviewCacheIdentity.CACHE_FILE_NAME.matches("$current.png"))
        assertTrue(PreviewCacheIdentity.CACHE_FILE_NAME.matches("$hash-md-fonts-$generation.png"))
        assertEquals("$hash:text/markdown:md-math2-svg5", PreviewCacheIdentity.libraryContentIdentity(hash, "text/markdown"))
        assertEquals("$hash-mmd-svg5-fonts-$generation", PreviewCacheIdentity.key(hash, "text/vnd.mermaid", generation))
        assertEquals("$hash:text/vnd.mermaid:mmd-svg5", PreviewCacheIdentity.libraryContentIdentity(hash, "text/vnd.mermaid"))
        for ((mime, prior) in listOf("text/markdown" to "md-math2-svg3", "text/vnd.mermaid" to "mmd-svg3",
            "text/markdown" to "md-math2-svg4", "text/vnd.mermaid" to "mmd-svg4")) {
            val priorKey = "$hash-$prior"
            assertTrue(PreviewCacheIdentity.validKey(priorKey))
            assertNotEquals(priorKey, PreviewCacheIdentity.key(hash, mime))
            assertEquals(generation, PreviewCacheIdentity.fontGeneration("$priorKey-fonts-$generation"))
        }
        assertTrue(PreviewCacheIdentity.CACHE_FILE_NAME.matches("$hash-md-math1.png"))
        assertTrue(PreviewCacheIdentity.CACHE_FILE_NAME.matches("$hash-mmd.png"))
        assertTrue(PreviewCacheIdentity.CACHE_FILE_NAME.matches("$hash-md-math1-shadow1.png"))
        assertTrue(PreviewCacheIdentity.CACHE_FILE_NAME.matches("$hash-mmd-shadow1-fonts-$generation.regions"))
        assertTrue(PreviewCacheIdentity.CACHE_FILE_NAME.matches("$hash-md-math1-svg2.png"))
        val oldMarkdown = "$hash-md-math1-svg3"
        val oldMarkdownWithFonts = PreviewCacheIdentity.withFontGeneration(oldMarkdown, generation)
        assertTrue(PreviewCacheIdentity.validKey(oldMarkdown))
        assertEquals("$oldMarkdown-fonts-$generation", oldMarkdownWithFonts)
        assertEquals(generation, PreviewCacheIdentity.fontGeneration(oldMarkdownWithFonts))
        assertNotEquals(oldMarkdownWithFonts, current)
        assertTrue(PreviewCacheIdentity.CACHE_FILE_NAME.matches("$oldMarkdown.png"))
        assertTrue(PreviewCacheIdentity.CACHE_FILE_NAME.matches("$oldMarkdownWithFonts.regions"))
        assertTrue(PreviewCacheIdentity.CACHE_FILE_NAME.matches("$hash-mmd-svg2-fonts-$generation.regions"))
        assertEquals("$hash:text/vnd.graphviz", PreviewCacheIdentity.libraryContentIdentity(hash, "text/vnd.graphviz"))
        assertEquals("$hash:application/pdf", PreviewCacheIdentity.libraryContentIdentity(hash, "application/pdf"))
        assertEquals("$hash:TEXT/PLAIN", PreviewCacheIdentity.libraryContentIdentity(hash, "TEXT/PLAIN"))
    }

    @Test fun missingAndUnknownMimeNeverCreateAReusableInterpretation() {
        for (mime in listOf(null, "", " ", "application/octet-stream", "image/png", "application/xml",
            "text/*", "text/markdown-extra", "text/markdown, application/epub+zip", ";text/markdown")) {
            val key = PreviewCacheIdentity.key(hash, mime)
            assertEquals("Unknown MIME $mime must not fall back to a shared key", "", key)
            assertFalse(PreviewCacheIdentity.validKey(key))
        }
    }

    @Test fun officeRasterRevisionSeparatesRecentAndLibraryCoversWhileKeepingOldFilesOwned() {
        val generation = "cd34".repeat(16)
        val formats = listOf("docx", "dotx", "docm", "dotm", "xlsx", "xltx", "xlsm", "xltm",
            "pptx", "ppsx", "potx", "pptm", "ppsm", "potm")
        for (format in formats) {
            val mime = requireNotNull(DocumentFormats.mimeTypeForExtension(format))
            val revision = if (format in setOf("xlsx", "xlsm", "xltx", "xltm")) "vello5" else "vello4"
            val current = "$hash-$format-$revision"
            assertEquals(current, PreviewCacheIdentity.key(hash, mime))
            assertEquals("$current-fonts-$generation", PreviewCacheIdentity.key(hash, mime, generation))
            assertEquals("$hash:$mime:$format-$revision", PreviewCacheIdentity.libraryContentIdentity(hash, mime))
            for (key in listOf("$hash-$format", "$hash-$format-vello4", current)) for (suffix in listOf("", "-fonts-$generation")) {
                assertTrue(PreviewCacheIdentity.FILE_NAME.matches("$key$suffix.png"))
                assertTrue(PreviewCacheIdentity.CACHE_FILE_NAME.matches("$key$suffix.regions"))
            }
        }
        for (format in listOf("odp", "otp", "fodp")) {
            val mime = requireNotNull(DocumentFormats.mimeTypeForExtension(format))
            val revision = "$format-slide-frames1"
            assertEquals("$hash-$revision", PreviewCacheIdentity.key(hash, mime))
            assertEquals("$hash:$mime:$revision", PreviewCacheIdentity.libraryContentIdentity(hash, mime))
            assertTrue(PreviewCacheIdentity.FILE_NAME.matches("$hash-$format.png"))
            assertTrue(PreviewCacheIdentity.FILE_NAME.matches("$hash-$format-slide-text1.png"))
        }
        for (format in listOf("doc", "xls", "ppt", "odt", "pages")) {
            val mime = requireNotNull(DocumentFormats.mimeTypeForExtension(format))
            assertEquals("$hash-$format", PreviewCacheIdentity.key(hash, mime))
            assertEquals("$hash:$mime", PreviewCacheIdentity.libraryContentIdentity(hash, mime))
        }
    }

    @Test fun recentKeysAreStrictWhileSharedFilenamesRetainLibraryBareDigests() {
        val valid = listOf("$hash-md", "$hash-epub", "$hash-plain", "$hash-gv", "$hash-pdf")
        for (key in valid) {
            assertTrue(key, PreviewCacheIdentity.validKey(key))
            assertTrue(key, PreviewCacheIdentity.FILE_NAME.matches("$key.png"))
            assertTrue(key, PreviewCacheIdentity.CACHE_FILE_NAME.matches("$key.png"))
            assertTrue(key, PreviewCacheIdentity.CACHE_FILE_NAME.matches("$key.regions"))
            assertFalse(key, PreviewCacheIdentity.FILE_NAME.matches("$key.regions"))
        }
        assertFalse(PreviewCacheIdentity.validKey(hash))
        assertTrue(PreviewCacheIdentity.FILE_NAME.matches("$hash.png"))
        assertTrue(PreviewCacheIdentity.CACHE_FILE_NAME.matches("$hash.regions"))
        val invalid = listOf("", "short-md", "${hash.dropLast(1)}-md", "${hash}a-md", "${"g".repeat(64)}-md",
            "${hash.uppercase()}-md", "$hash-", "$hash-MD", "$hash-txt", "$hash-markdown", "$hash-dot",
            "$hash-unknown", "$hash-md-extra", "$hash-md.png", "../$hash-md", "$hash-md/", "$hash-md\n")
        for (key in invalid) {
            assertFalse(key, PreviewCacheIdentity.validKey(key))
            assertFalse(key, PreviewCacheIdentity.FILE_NAME.matches("$key.png"))
            assertFalse(key, PreviewCacheIdentity.CACHE_FILE_NAME.matches("$key.regions"))
        }
        for (name in listOf("$hash-md.PNG", "$hash-md.png.backup", "prefix-$hash.png", "$hash-md.regions.tmp")) {
            assertFalse(name, PreviewCacheIdentity.FILE_NAME.matches(name))
            assertFalse(name, PreviewCacheIdentity.CACHE_FILE_NAME.matches(name))
        }
    }

    @Test fun initialRecentCleanupRetiresOnlyCurrentLegacyAndPendingFiles() {
        val recent = temporary.newFolder("current-recent")
        val older = temporary.newFolder("older-renderer")
        val nested = File(recent, "nested").apply { mkdirs() }
        // Cleanup owns filenames only; these deliberately distinct bytes are not decoded images.
        val retired = listOf("$hash.png", "$hash.regions", ".pending-owned.png", ".pending-owned.regions")
            .map { write(recent, it) }
        val kept = listOf("$hash-md.png", "$hash-md.regions", "$hash-epub.png", "$hash-epub.regions",
            "$hash-plain.png", "$hash-plain.regions", "$hash-unknown.png", "$hash.png.backup", "notes.txt")
            .map { write(recent, it) } + listOf(write(older, "$hash.png"), write(older, "$hash.regions"),
                write(older, ".pending-older.png"), write(nested, "$hash.png"), write(temporary.root, "source.md"))
        val original = kept.associateWith(File::readBytes)
        PreviewCacheIdentity.cleanupRecent(recent, clear = false)
        retired.forEach { assertFalse(it.name, it.exists()) }
        original.forEach { (file, bytes) -> assertArrayEquals(file.path, bytes, file.readBytes()) }
        assertEquals(kept.filter { it.parentFile == recent }.map { it.name }.toSet() + "nested",
            requireNotNull(recent.list()).toSet())
        PreviewCacheIdentity.cleanupRecent(recent, clear = false)
        original.forEach { (file, bytes) -> assertArrayEquals(file.path, bytes, file.readBytes()) }
    }

    @Test fun explicitClearRemovesOnlyOwnedCurrentCacheNames() {
        val recent = temporary.newFolder("clear-recent")
        val older = temporary.newFolder("clear-older")
        val nested = File(recent, "nested").apply { mkdirs() }
        val retired = listOf("$hash.png", "$hash.regions", "$hash-md.png", "$hash-md.regions",
            "$hash-epub.png", "$hash-epub.regions", "$hash-plain.png", "$hash-plain.regions",
            "$hash-gv.png", "$hash-gv.regions", ".pending-owned.tmp").map { write(recent, it) }
        val kept = listOf("$hash-unknown.png", "$hash-md.png.backup", "${hash.uppercase()}.png", "notes.txt")
            .map { write(recent, it) } + listOf(write(older, "$hash-md.png"), write(older, "$hash-md.regions"),
                write(nested, "$hash-md.png"), write(temporary.root, "authored.md"))
        val original = kept.associateWith(File::readBytes)
        PreviewCacheIdentity.cleanupRecent(recent, clear = true)
        retired.forEach { assertFalse(it.name, it.exists()) }
        original.forEach { (file, bytes) -> assertArrayEquals(file.path, bytes, file.readBytes()) }
        assertEquals(kept.filter { it.parentFile == recent }.map { it.name }.toSet() + "nested",
            requireNotNull(recent.list()).toSet())
    }

    @Test fun capturedFontGenerationsSeparateCoversWithoutChangingLegacyKeys() {
        val firstGeneration = "cd34".repeat(16)
        val nextGeneration = "ef56".repeat(16)
        for ((mime, suffix) in listOf("text/markdown" to "md-math2-svg5", "application/epub+zip" to "epub",
            "application/x-tex" to "tex-article1", "application/pdf" to "pdf")) {
            val legacy = PreviewCacheIdentity.key(hash, mime)
            assertEquals("$hash-$suffix", legacy)
            assertEquals(legacy, PreviewCacheIdentity.key(hash, mime, null))
            assertEquals(legacy, PreviewCacheIdentity.withFontGeneration(legacy, null))
            assertNull(PreviewCacheIdentity.fontGeneration(legacy))
            val first = PreviewCacheIdentity.key(hash, mime, firstGeneration)
            val next = PreviewCacheIdentity.key(hash, mime, nextGeneration)
            assertEquals("$legacy-fonts-$firstGeneration", first)
            assertEquals(3, setOf(legacy, first, next).size)
            assertEquals(first, PreviewCacheIdentity.withFontGeneration(legacy, firstGeneration))
            assertEquals(firstGeneration, PreviewCacheIdentity.fontGeneration(first))
            assertEquals(nextGeneration, PreviewCacheIdentity.fontGeneration(next))
            assertEquals(hash, PreviewCacheIdentity.contentHash(first))
            assertTrue(PreviewCacheIdentity.validKey(first))
            assertTrue(PreviewCacheIdentity.FILE_NAME.matches("$first.png"))
            assertTrue(PreviewCacheIdentity.CACHE_FILE_NAME.matches("$first.regions"))
        }
        // Legacy malformed metadata keeps the existing validKey rejection path.
        val malformedLegacy = PreviewCacheIdentity.key("not-a-digest", "text/markdown")
        assertEquals("not-a-digest-md-math2-svg5", malformedLegacy)
        assertFalse(PreviewCacheIdentity.validKey(malformedLegacy))
        val library = PreviewCacheIdentity.withFontGeneration(hash, firstGeneration)
        assertEquals(hash, PreviewCacheIdentity.withFontGeneration(hash, null))
        assertEquals("$hash-fonts-$firstGeneration", library)
        assertEquals(firstGeneration, PreviewCacheIdentity.fontGeneration(library))
        assertFalse("Library keys still lack Recent interpretation provenance", PreviewCacheIdentity.validKey(library))
        assertTrue(PreviewCacheIdentity.FILE_NAME.matches("$library.png"))
        assertTrue(PreviewCacheIdentity.CACHE_FILE_NAME.matches("$library.regions"))
        for (mime in listOf(null, "", "text/plain", " TEXT/PLAIN ; charset=UTF-8", "application/octet-stream", "image/png")) {
            assertEquals("", PreviewCacheIdentity.key(hash, mime, firstGeneration))
        }

        val legacyMemory = PreviewMemory.Key(hash, 180, 240, ThemeSettings())
        val firstMemory = legacyMemory.copy(fontGeneration = firstGeneration)
        val nextMemory = firstMemory.copy(fontGeneration = nextGeneration)
        assertEquals(3, setOf(legacyMemory, firstMemory, nextMemory).size)
        assertEquals(legacyMemory, legacyMemory.copy(fontGeneration = null))
        assertEquals(firstMemory, PreviewMemory.Key(hash, 180, 240, ThemeSettings(), firstGeneration))
    }

    @Test fun malformedOrRepeatedFontGenerationsNeverAliasAnOwnedCacheName() {
        val generation = "cd34".repeat(16)
        val legacy = "$hash-md"
        for (invalid in listOf("", "0", generation.dropLast(1), generation + "0", generation.uppercase(),
            "g".repeat(64), "../$generation", "$generation/", "$generation\n", "$generation.png")) {
            assertInvalid { PreviewCacheIdentity.key(hash, "text/markdown", invalid) }
            assertInvalid { PreviewCacheIdentity.key(hash, null, invalid) }
            assertInvalid { PreviewCacheIdentity.withFontGeneration(hash, invalid) }
            assertInvalid { PreviewMemory.Key(hash, 180, 240, ThemeSettings(), invalid) }
            val malformed = "$legacy-fonts-$invalid"
            assertNull(PreviewCacheIdentity.fontGeneration(malformed))
            assertFalse(PreviewCacheIdentity.validKey(malformed))
            assertFalse(PreviewCacheIdentity.FILE_NAME.matches("$malformed.png"))
            assertFalse(PreviewCacheIdentity.CACHE_FILE_NAME.matches("$malformed.regions"))
        }
        val versioned = PreviewCacheIdentity.withFontGeneration(legacy, generation)
        for (base in listOf("", "../$legacy", "$hash-unknown", "$hash-txt", versioned, "$hash-fonts-$generation")) {
            assertInvalid { PreviewCacheIdentity.withFontGeneration(base, generation) }
            assertInvalid { PreviewCacheIdentity.withFontGeneration(base, null) }
        }
        for (invalid in listOf("$versioned-fonts-$generation", "$hash-unknown-fonts-$generation",
            "../$versioned", "$versioned/", "$versioned.png", "$versioned\n")) {
            assertNull(PreviewCacheIdentity.fontGeneration(invalid))
            assertFalse(PreviewCacheIdentity.validKey(invalid))
            assertFalse(PreviewCacheIdentity.FILE_NAME.matches("$invalid.png"))
            assertFalse(PreviewCacheIdentity.CACHE_FILE_NAME.matches("$invalid.regions"))
        }
    }

    @Test fun fontAwareCleanupKeepsGenerationNamespacesUntilExplicitClear() {
        val recent = temporary.newFolder("font-generations")
        val generation = "cd34".repeat(16)
        val laterGeneration = "ef56".repeat(16)
        val oldBare = write(recent, "$hash.png")
        val owned = listOf("$hash-md.png", "$hash-md.regions", "$hash-md-fonts-$generation.png",
            "$hash-md-fonts-$generation.regions", "$hash-md-fonts-$laterGeneration.png",
            "$hash-fonts-$generation.png", "$hash-fonts-$generation.regions",
            "$hash-md-math1-svg2.png", "$hash-md-math1-svg2.regions",
            "$hash-mmd-svg2-fonts-$generation.png", "$hash-mmd-svg2-fonts-$generation.regions",
            "$hash-md-math1-svg3.png", "$hash-md-math1-svg3.regions",
            "$hash-md-math1-svg3-fonts-$generation.png", "$hash-md-math1-svg3-fonts-$generation.regions",
            "$hash-md-math2-svg3.png", "$hash-md-math2-svg3.regions",
            "$hash-md-math2-svg3-fonts-$generation.png", "$hash-md-math2-svg3-fonts-$generation.regions",
            "$hash-mmd-svg3.png", "$hash-mmd-svg3.regions",
            "$hash-mmd-svg3-fonts-$generation.png", "$hash-mmd-svg3-fonts-$generation.regions",
            "$hash-md-math2-svg4.png", "$hash-mmd-svg4-fonts-$generation.regions",
            "$hash-md-math2-svg5.png", "$hash-mmd-svg5-fonts-$generation.regions").map { write(recent, it) }
        val unrelated = listOf("$hash-md-fonts-short.png", "$hash-unknown-fonts-$generation.png",
            "$hash-md-fonts-${generation.uppercase()}.regions", "$hash-md-fonts-$generation.png.backup")
            .map { write(recent, it) }
        val original = (owned + unrelated).associateWith(File::readBytes)
        PreviewCacheIdentity.cleanupRecent(recent, clear = false)
        assertFalse(oldBare.exists())
        original.forEach { (file, bytes) -> assertArrayEquals(file.path, bytes, file.readBytes()) }
        assertEquals(original.keys.map { it.name }.toSet(), requireNotNull(recent.list()).toSet())
        PreviewCacheIdentity.cleanupRecent(recent, clear = true)
        owned.forEach { assertFalse(it.name, it.exists()) }
        unrelated.forEach { assertArrayEquals(it.path, original.getValue(it), it.readBytes()) }
        assertEquals(unrelated.map { it.name }.toSet(), requireNotNull(recent.list()).toSet())
    }

    private fun assertInvalid(action: () -> Unit) {
        try {
            action()
            fail("Expected invalid preview identity to be rejected")
        } catch (_: IllegalArgumentException) {
            // Invalid identity must not silently fall back to the legacy namespace.
        }
    }

    private fun write(folder: File, name: String) = File(folder, name).apply {
        writeText("Owned fixture: ${folder.name}/$name")
    }
}
