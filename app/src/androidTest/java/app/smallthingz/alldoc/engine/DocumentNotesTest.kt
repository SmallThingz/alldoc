package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.os.CancellationSignal
import android.os.OperationCanceledException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.theme.ThemeSettings
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class DocumentNotesTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val rel = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    private val p = "http://schemas.openxmlformats.org/presentationml/2006/main"
    private val a = "http://schemas.openxmlformats.org/drawingml/2006/main"
    private val w = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private val s = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    private fun relationships(vararg entries: Triple<String, String, String>) =
        "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" + entries.joinToString("") {
            "<Relationship Id=\"${it.first}\" Type=\"$rel/${it.second}\" Target=\"${it.third}\"/>"
        } + "</Relationships>"
    private fun <T> archive(parts: Map<String, String>, block: (File) -> T): T {
        val file = File(context.cacheDir, "notes-${UUID.randomUUID()}.zip")
        try {
            ZipOutputStream(file.outputStream()).use { zip -> parts.forEach { (name, xml) ->
                zip.putNextEntry(ZipEntry(name)); zip.write(xml.toByteArray()); zip.closeEntry()
            } }
            return block(file)
        } finally { file.delete() }
    }

    @Test fun presentationNotesFollowSlideRelationshipsAndExcludePlaceholderText() = archive(mapOf(
        "ppt/presentation.xml" to "<p:presentation xmlns:p=\"$p\" xmlns:r=\"$rel\"><p:sldIdLst><p:sldId id=\"9\" r:id=\"second\"/><p:sldId id=\"4\" r:id=\"first\"/></p:sldIdLst></p:presentation>",
        "ppt/_rels/presentation.xml.rels" to relationships(Triple("first", "slide", "slides/slide1.xml"), Triple("second", "slide", "slides/slide2.xml"), Triple("authors", "commentAuthors", "commentAuthors.xml")),
        "ppt/commentAuthors.xml" to "<p:cmAuthorLst xmlns:p=\"$p\"><p:cmAuthor id=\"3\" name=\"Ava\"/></p:cmAuthorLst>",
        "ppt/slides/_rels/slide2.xml.rels" to relationships(Triple("notes", "notesSlide", "../notesSlides/note9.xml"), Triple("comments", "comments", "../comments/comment2.xml")),
        "ppt/notesSlides/note9.xml" to "<p:notes xmlns:p=\"$p\" xmlns:a=\"$a\"><p:cSld><p:spTree><p:sp><p:nvSpPr><p:nvPr><p:ph type=\"sldNum\"/></p:nvPr></p:nvSpPr><a:p><a:r><a:t>99</a:t></a:r></a:p></p:sp><p:sp><p:nvSpPr><p:nvPr><p:ph type=\"body\"/></p:nvPr></p:nvSpPr><a:p><a:r><a:t>Discuss A &amp; B &#x1F600;</a:t></a:r></a:p><a:p><a:r><a:t>Then questions.</a:t></a:r></a:p></p:sp></p:spTree></p:cSld></p:notes>",
        "ppt/comments/comment2.xml" to "<p:cmLst xmlns:p=\"$p\"><p:cm authorId=\"3\"><p:text>Check figure.</p:text></p:cm></p:cmLst>",
        "ppt/notesSlides/orphan.xml" to "<p:notes xmlns:p=\"$p\">Not linked.</p:notes>"
    )) { file ->
        val notes = OfficeNotes.read(file, "PPTX", CancellationSignal())
        assertFalse(notes.truncated)
        assertEquals(2, notes.entries.size)
        assertEquals("Discuss A & B 😀\nThen questions.", notes.entries[0].text)
        assertEquals("speaker-note", notes.entries[0].kind)
        assertEquals(0, notes.entries[0].page)
        assertEquals("Ava", notes.entries[1].author)
        assertEquals(0, notes.entries[1].page)
        assertFalse(notes.appendToText("Body").contains("99"))
        val json = JSONObject(notes.appendTo("{\"sections\":[]}"))
        assertEquals(0, json.getJSONArray("notes").getJSONObject(0).getInt("page"))
        assertEquals(0, json.getJSONArray("sections").length())
        for (body in listOf("{}", " { \n }\t\r\n", "{\"sections\":[]} \n")) {
            val exported = JSONObject(notes.appendTo(body))
            assertEquals(2, exported.getJSONArray("notes").length())
            assertEquals("Discuss A & B 😀\nThen questions.", exported.getJSONArray("notes").getJSONObject(0).getString("text"))
            if (body.contains("sections")) assertEquals(0, exported.getJSONArray("sections").length())
        }
    }

    @Test fun wordExportsOnlyReferencedCommentsAndDoesNotInventPageNumbers(): Unit = archive(mapOf(
        "word/document.xml" to "<w:document xmlns:w=\"$w\"><w:body><w:p><w:commentRangeStart w:id=\"7\"/><w:r><w:t>Visible.</w:t></w:r></w:p></w:body></w:document>",
        "word/_rels/document.xml.rels" to relationships(Triple("comments", "comments", "comments.xml")),
        "word/comments.xml" to "<w:comments xmlns:w=\"$w\"><w:comment w:id=\"7\" w:author=\"Jo\"><w:p><w:r><w:t>Revise this.</w:t></w:r></w:p></w:comment><w:comment w:id=\"8\"><w:p><w:r><w:t>Unreferenced.</w:t></w:r></w:p></w:comment></w:comments>"
    )) { file ->
        val note = OfficeNotes.read(file, "DOCX", CancellationSignal()).entries.single()
        assertEquals("Revise this.", note.text)
        assertEquals("Jo", note.author)
        assertNull(note.page)
        var closed = false
        var body = "Visible."
        val delegate = object : DocumentSession {
            override val info = DocumentInfo("Report", "application/docx", "DOCX", 1, true, "TEXT_STRUCTURE", reflowable = true)
            override fun text(signal: CancellationSignal) = body
            override fun json(signal: CancellationSignal) = "{\"sections\":[]}"
            override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap = error("No rendering needed")
            override fun close() { closed = true }
        }
        val session = withDocumentNotes(delegate, file)
        assertTrue(session.info.supportsNotes)
        assertEquals("Visible.", session.bodyText(CancellationSignal()))
        assertEquals(note, session.notes(CancellationSignal()).entries.single())
        for (value in listOf("", "Visible.", "First\r\n\nSecond\t\n")) {
            body = value
            val target = java.io.StringWriter()
            session.writeText(target, CancellationSignal())
            assertEquals(value + "\n\nNotes\nJo\nRevise this.", target.toString())
            assertEquals(session.text(CancellationSignal()), target.toString())
        }
        session.close()
        assertTrue(closed)
        assertThrows(IllegalStateException::class.java) { session.notes(CancellationSignal()) }
    }

    @Test fun longNoteMetadataIsBoundedAndDisclosedInTextAndJson() {
        val warning = "Some note authors or locations were shortened."
        val author = "a".repeat(127) + "😀" + "TAIL"
        fun verify(notes: DocumentNotes, expectedAuthors: List<String>, expectedLocations: List<String>) {
            assertEquals(expectedAuthors, notes.entries.map { it.author })
            assertEquals(expectedLocations, notes.entries.map { it.location })
            assertTrue(notes.truncated)
            assertEquals(listOf(warning), notes.warnings)
            // The entry count remains a retained count; metadata loss does not invent omitted notes.
            val json = JSONObject(notes.appendTo("{}"))
            assertEquals(notes.entries.size, json.getJSONArray("notes").length())
            assertTrue(json.getBoolean("notesTruncated"))
            assertEquals(warning, json.getJSONArray("notesWarnings").getString(0))
            notes.entries.forEachIndexed { index, note ->
                val exported = json.getJSONArray("notes").getJSONObject(index)
                assertEquals(note.author, exported.optString("author"))
                assertEquals(note.location, exported.optString("location"))
            }
            val text = notes.appendToText("Body")
            assertTrue(text.contains("[Some note content was omitted.]"))
            assertTrue(text.contains("[$warning]"))
            assertFalse(text.contains("TAIL"))
        }
        archive(mapOf(
            "word/document.xml" to "<w:document xmlns:w=\"$w\"><w:body><w:p><w:commentReference w:id=\"1\"/><w:commentReference w:id=\"2\"/></w:p></w:body></w:document>",
            "word/_rels/document.xml.rels" to relationships(Triple("comments", "comments", "comments.xml")),
            "word/comments.xml" to "<w:comments xmlns:w=\"$w\"><w:comment w:id=\"1\" w:author=\"$author\"><w:p><w:r><w:t>First.</w:t></w:r></w:p></w:comment><w:comment w:id=\"2\" w:author=\"${"a".repeat(127)}😀OTHER\"><w:p><w:r><w:t>Second.</w:t></w:r></w:p></w:comment></w:comments>"
        )) { file ->
            verify(OfficeNotes.read(file, "DOCX", CancellationSignal()), listOf("a".repeat(127), "a".repeat(127)), listOf("", ""))
        }
        archive(mapOf(
            "ppt/presentation.xml" to "<p:presentation xmlns:p=\"$p\" xmlns:r=\"$rel\"><p:sldIdLst><p:sldId id=\"1\" r:id=\"slide\"/></p:sldIdLst></p:presentation>",
            "ppt/_rels/presentation.xml.rels" to relationships(Triple("slide", "slide", "slides/slide1.xml"), Triple("authors", "commentAuthors", "commentAuthors.xml")),
            "ppt/commentAuthors.xml" to "<p:cmAuthorLst xmlns:p=\"$p\"><p:cmAuthor id=\"7\" name=\"$author\"/></p:cmAuthorLst>",
            "ppt/slides/_rels/slide1.xml.rels" to relationships(Triple("comments", "comments", "../comments/comment1.xml")),
            "ppt/comments/comment1.xml" to "<p:cmLst xmlns:p=\"$p\"><p:cm authorId=\"7\"><p:text>Comment.</p:text></p:cm></p:cmLst>"
        )) { file ->
            verify(OfficeNotes.read(file, "PPTX", CancellationSignal()), listOf("a".repeat(127)), listOf("Slide 1"))
        }
        val sheet = "s".repeat(127) + "😀TAIL"
        val ref = "r".repeat(31) + "😀TAIL"
        val chunkedAuthor = "${"a".repeat(127)}<![CDATA[😀]]>TAIL"
        // Isolate every shortening path: another long field must not mask a missing warning.
        // Overlong sheet/ref cases are defensive inputs, not claimed valid Excel coordinates.
        for ((sourceSheet, sourceRef, sourceAuthor) in listOf(
            Triple(sheet, "A1", "Lee"), Triple("Budget", ref, "Lee"),
            Triple("Budget", "A1", chunkedAuthor), Triple(sheet, ref, chunkedAuthor),
        )) archive(mapOf(
            "xl/workbook.xml" to "<workbook xmlns=\"$s\" xmlns:r=\"$rel\"><sheets><sheet name=\"$sourceSheet\" r:id=\"one\"/></sheets></workbook>",
            "xl/_rels/workbook.xml.rels" to relationships(Triple("one", "worksheet", "worksheets/sheet1.xml")),
            "xl/worksheets/_rels/sheet1.xml.rels" to relationships(Triple("comments", "comments", "../comments1.xml")),
            "xl/comments1.xml" to "<comments xmlns=\"$s\"><authors><author>$sourceAuthor</author></authors><commentList><comment ref=\"$sourceRef\" authorId=\"0\"><text><t>Comment.</t></text></comment></commentList></comments>"
        )) { file ->
            val expectedAuthor = if (sourceAuthor == chunkedAuthor) "a".repeat(127) else sourceAuthor
            val expectedSheet = if (sourceSheet == sheet) "s".repeat(127) else sourceSheet
            val expectedRef = if (sourceRef == ref) "r".repeat(31) else sourceRef
            verify(OfficeNotes.read(file, "XLSX", CancellationSignal()), listOf(expectedAuthor), listOf("$expectedSheet!$expectedRef"))
        }
        val location = "l".repeat(255) + "😀TAIL"
        val odf = """<office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0" xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0" xmlns:draw="urn:oasis:names:tc:opendocument:xmlns:drawing:1.0" xmlns:dc="http://purl.org/dc/elements/1.1/"><office:body><office:presentation><draw:page draw:name="$location"><office:annotation><dc:creator>$chunkedAuthor</dc:creator><text:p>Comment.</text:p></office:annotation></draw:page></office:presentation></office:body></office:document-content>"""
        for ((sourceLocation, sourceAuthor) in listOf(location to "Sam", "Page" to chunkedAuthor, location to chunkedAuthor)) {
            val xml = odf.replace(location, sourceLocation).replace(chunkedAuthor, sourceAuthor)
            archive(mapOf("content.xml" to xml)) { file ->
                val expectedAuthor = if (sourceAuthor == chunkedAuthor) "a".repeat(127) else sourceAuthor
                val expectedLocation = if (sourceLocation == location) "l".repeat(255) else sourceLocation
                verify(OfficeNotes.read(file, "ODP", CancellationSignal()), listOf(expectedAuthor), listOf(expectedLocation))
            }
        }
        // Exactly bounded values are complete and must not acquire a truncation warning.
        val exact = odf.replace(location, "l".repeat(256))
            .replace("${"a".repeat(127)}<![CDATA[😀]]>TAIL", "a".repeat(128))
        archive(mapOf("content.xml" to exact)) { file ->
            val notes = OfficeNotes.read(file, "ODP", CancellationSignal())
            assertFalse(notes.truncated)
            assertTrue(notes.warnings.isEmpty())
            assertEquals("a".repeat(128), notes.entries.single().author)
            assertEquals("l".repeat(256), notes.entries.single().location)
        }
    }

    @Test fun unusedMetadataDoesNotMarkRetainedNotesIncomplete() {
        val longValue = "x".repeat(300)
        fun verify(notes: DocumentNotes, expected: List<DocumentNote>) {
            assertEquals(expected, notes.entries)
            assertFalse(notes.truncated)
            assertTrue(notes.warnings.isEmpty())
            val json = JSONObject(notes.appendTo("{}"))
            assertFalse(json.optBoolean("notesTruncated"))
            assertEquals(expected.size, json.optJSONArray("notes")?.length() ?: 0)
            assertEquals(0, json.optJSONArray("notesWarnings")?.length() ?: 0)
            assertFalse(notes.appendToText("Body").contains("omitted"))
            assertFalse(notes.appendToText("Body").contains("shortened"))
        }
        archive(mapOf(
            "ppt/presentation.xml" to "<p:presentation xmlns:p=\"$p\" xmlns:r=\"$rel\"><p:sldIdLst><p:sldId id=\"1\" r:id=\"slide\"/></p:sldIdLst></p:presentation>",
            "ppt/_rels/presentation.xml.rels" to relationships(Triple("slide", "slide", "slides/slide1.xml"), Triple("authors", "commentAuthors", "commentAuthors.xml")),
            "ppt/commentAuthors.xml" to "<p:cmAuthorLst xmlns:p=\"$p\"><p:cmAuthor id=\"0\" name=\"$longValue\"/><p:cmAuthor id=\"7\" name=\"Sam\"/></p:cmAuthorLst>",
            "ppt/slides/_rels/slide1.xml.rels" to relationships(Triple("comments", "comments", "../comments/comment1.xml")),
            "ppt/comments/comment1.xml" to "<p:cmLst xmlns:p=\"$p\"><p:cm authorId=\"7\"><p:text>Kept.</p:text></p:cm></p:cmLst>"
        )) { file ->
            verify(OfficeNotes.read(file, "PPTX", CancellationSignal()), listOf(DocumentNote("Kept.", author = "Sam", location = "Slide 1", page = 0)))
        }
        archive(mapOf(
            "xl/workbook.xml" to "<workbook xmlns=\"$s\" xmlns:r=\"$rel\"><sheets><sheet name=\"$longValue\" r:id=\"empty\"/><sheet name=\"Budget\" r:id=\"one\"/></sheets></workbook>",
            "xl/_rels/workbook.xml.rels" to relationships(Triple("empty", "worksheet", "worksheets/empty.xml"), Triple("one", "worksheet", "worksheets/sheet1.xml")),
            "xl/worksheets/_rels/sheet1.xml.rels" to relationships(Triple("comments", "comments", "../comments1.xml")),
            "xl/comments1.xml" to "<comments xmlns=\"$s\"><authors><author>$longValue</author><author>Sam</author></authors><commentList><comment ref=\"A1\" authorId=\"1\"><text><t>Kept.</t></text></comment></commentList></comments>"
        )) { file ->
            verify(OfficeNotes.read(file, "XLSX", CancellationSignal()), listOf(DocumentNote("Kept.", author = "Sam", location = "Budget!A1")))
        }
        archive(mapOf(
            "word/document.xml" to "<w:document xmlns:w=\"$w\"><w:body><w:p><w:commentReference w:id=\"1\"/></w:p></w:body></w:document>",
            "word/_rels/document.xml.rels" to relationships(Triple("comments", "comments", "comments.xml")),
            // Orphan comment metadata, including a defensive nonstandard ref, cannot qualify the retained comment.
            "word/comments.xml" to "<w:comments xmlns:w=\"$w\"><w:comment w:id=\"2\" w:author=\"$longValue\" ref=\"$longValue\"><w:p><w:r><w:t>Orphan.</w:t></w:r></w:p></w:comment><w:comment w:id=\"1\" w:author=\"Sam\"><w:p><w:r><w:t>Kept.</w:t></w:r></w:p></w:comment></w:comments>"
        )) { file ->
            verify(OfficeNotes.read(file, "DOCX", CancellationSignal()), listOf(DocumentNote("Kept.", author = "Sam")))
        }
        val odf = """<office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0" xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0" xmlns:dc="http://purl.org/dc/elements/1.1/"><office:body><office:text><office:annotation><dc:creator>$longValue</dc:creator><text:p/></office:annotation></office:text></office:body></office:document-content>"""
        archive(mapOf("content.xml" to odf)) { file ->
            verify(OfficeNotes.read(file, "ODT", CancellationSignal()), emptyList())
        }
    }

    @Test fun shortenedAuthorTableCannotProveTwoCommentsAreDuplicates() {
        val prefix = "a".repeat(128)
        archive(mapOf(
            "xl/workbook.xml" to "<workbook xmlns=\"$s\" xmlns:r=\"$rel\"><sheets><sheet name=\"Budget\" r:id=\"one\"/></sheets></workbook>",
            "xl/_rels/workbook.xml.rels" to relationships(Triple("one", "worksheet", "worksheets/sheet1.xml")),
            "xl/worksheets/_rels/sheet1.xml.rels" to relationships(Triple("threaded", "threadedComment", "../threaded.xml"), Triple("comments", "comments", "../comments1.xml")),
            "xl/threaded.xml" to "<ThreadedComments><threadedComment ref=\"A1\" author=\"$prefix\"><text>Same body.</text></threadedComment></ThreadedComments>",
            "xl/comments1.xml" to "<comments xmlns=\"$s\"><authors><author>${prefix}Tail</author></authors><commentList><comment ref=\"A1\" authorId=\"0\"><text><t>Same body.</t></text></comment></commentList></comments>"
        )) { file ->
            val notes = OfficeNotes.read(file, "XLSX", CancellationSignal())
            assertEquals(2, notes.entries.size)
            assertEquals(listOf(prefix, prefix), notes.entries.map { it.author })
            assertTrue(notes.truncated)
            assertEquals(listOf("Some note authors or locations were shortened."), notes.warnings)
            val json = JSONObject(notes.appendTo("{}"))
            assertEquals(2, json.getJSONArray("notes").length())
            assertTrue(json.getBoolean("notesTruncated"))
            assertTrue(notes.appendToText("Body").contains("Some note authors or locations were shortened."))
        }
    }

    @Test fun directAuthorAttributesKeepTheirIdentityUntilDuplicateAdmission() {
        val prefix = "a".repeat(128)
        archive(mapOf(
            "xl/workbook.xml" to "<workbook xmlns=\"$s\" xmlns:r=\"$rel\"><sheets><sheet name=\"Budget\" r:id=\"one\"/></sheets></workbook>",
            "xl/_rels/workbook.xml.rels" to relationships(Triple("one", "worksheet", "worksheets/sheet1.xml")),
            "xl/worksheets/_rels/sheet1.xml.rels" to relationships(Triple("threaded", "threadedComment", "../threaded.xml"), Triple("comments", "comments", "../comments1.xml")),
            // Different complete author attributes must not match merely because their retained prefixes do.
            "xl/threaded.xml" to "<ThreadedComments><threadedComment ref=\"A1\" author=\"${prefix}First\"><text>Same body.</text></threadedComment></ThreadedComments>",
            "xl/comments1.xml" to "<comments xmlns=\"$s\"><commentList><comment ref=\"A1\" author=\"${prefix}Second\"><text><t>Same body.</t></text></comment></commentList></comments>"
        )) { file ->
            val notes = OfficeNotes.read(file, "XLSX", CancellationSignal())
            assertEquals(2, notes.entries.size)
            assertEquals(listOf(prefix, prefix), notes.entries.map { it.author })
            assertTrue(notes.truncated)
            assertEquals(listOf("Some note authors or locations were shortened."), notes.warnings)
        }
    }

    private fun spreadsheetDuplicateParts(primary: String, legacy: String, people: String = "") = mapOf(
        "xl/workbook.xml" to "<workbook xmlns=\"$s\" xmlns:r=\"$rel\"><sheets><sheet name=\"Budget\" r:id=\"one\"/></sheets></workbook>",
        "xl/_rels/workbook.xml.rels" to relationships(Triple("one", "worksheet", "worksheets/sheet1.xml"), Triple("people", "person", "people.xml")),
        "xl/people.xml" to "<personList>$people</personList>",
        "xl/worksheets/_rels/sheet1.xml.rels" to relationships(Triple("threaded", "threadedComment", "../threaded.xml"), Triple("comments", "comments", "../comments1.xml")),
        "xl/threaded.xml" to "<ThreadedComments>$primary</ThreadedComments>",
        "xl/comments1.xml" to "<comments xmlns=\"$s\">$legacy</comments>"
    )

    @Test fun duplicateAdmissionRequiresCompletePrimaryAndLegacyAuthors() {
        val prefix = "a".repeat(128)
        for (table in listOf(false, true)) for (primaryLong in listOf(false, true)) {
            val primaryAuthor = prefix + if (primaryLong) "Tail" else ""
            val legacyAuthor = prefix + if (primaryLong) "" else "Tail"
            val primaryIdentity = if (table) "personId=\"p\"" else "author=\"$primaryAuthor\""
            val legacyIdentity = if (table) "authorId=\"0\"" else "author=\"$legacyAuthor\""
            archive(spreadsheetDuplicateParts(
                "<threadedComment ref=\"A1\" $primaryIdentity><text>Same body.</text></threadedComment>",
                "<authors><author>$legacyAuthor</author></authors><commentList><comment ref=\"A1\" $legacyIdentity><text><t>Same body.</t></text></comment></commentList>",
                "<person id=\"p\" displayName=\"$primaryAuthor\"/>"
            )) { file ->
                val notes = OfficeNotes.read(file, "XLSX", CancellationSignal())
                assertEquals("table=$table primaryLong=$primaryLong", listOf(
                    DocumentNote("Same body.", author = prefix, location = "Budget!A1"),
                    DocumentNote("Same body.", author = prefix, location = "Budget!A1")
                ), notes.entries)
                assertTrue(notes.truncated)
                assertEquals(listOf("Some note authors or locations were shortened."), notes.warnings)
                assertEquals(2, JSONObject(notes.appendTo("{}")).getJSONArray("notes").length())
            }
        }
        // Complete identical notes are still redundant.
        archive(spreadsheetDuplicateParts(
            "<threadedComment ref=\"A1\" author=\"Sam\"><text>Same body.</text></threadedComment>",
            "<commentList><comment ref=\"A1\" author=\"Sam\"><text><t>Same body.</t></text></comment></commentList>"
        )) { file ->
            val notes = OfficeNotes.read(file, "XLSX", CancellationSignal())
            assertEquals(listOf(DocumentNote("Same body.", author = "Sam", location = "Budget!A1")), notes.entries)
            assertFalse(notes.truncated)
            assertTrue(notes.warnings.isEmpty())
        }
    }

    @Test fun shortenedPrimaryBodyAndMixedWrapperGroupCannotProveDuplicates() {
        val prefix = "x".repeat(16 * 1024)
        archive(spreadsheetDuplicateParts(
            "<threadedComment ref=\"A1\"><text>${prefix}Tail</text></threadedComment>",
            "<commentList><comment ref=\"A1\"><text><t>$prefix</t></text></comment></commentList>"
        )) { file ->
            val notes = OfficeNotes.read(file, "XLSX", CancellationSignal())
            assertEquals(listOf(DocumentNote(prefix, location = "Budget!A1"), DocumentNote(prefix, location = "Budget!A1")), notes.entries)
            assertTrue(notes.truncated)
            assertTrue(notes.warnings.isEmpty())
        }
        val longAuthor = "a".repeat(128) + "Tail"
        val wrapper = "[Threaded comment]\nComplete.\nOther."
        archive(spreadsheetDuplicateParts(
            "<threadedComment ref=\"A1\" author=\"Sam\"><text>Complete.</text></threadedComment>" +
                "<threadedComment ref=\"A1\" author=\"$longAuthor\"><text>Other.</text></threadedComment>",
            "<commentList><comment ref=\"A1\"><text><t>$wrapper</t></text></comment></commentList>"
        )) { file ->
            val notes = OfficeNotes.read(file, "XLSX", CancellationSignal())
            assertEquals(listOf("Complete.", "Other.", wrapper), notes.entries.map { it.text })
            assertEquals(listOf("Sam", longAuthor.take(128), ""), notes.entries.map { it.author })
            assertTrue(notes.entries.all { it.location == "Budget!A1" })
            assertTrue(notes.truncated)
            assertEquals(listOf("Some note authors or locations were shortened."), notes.warnings)
        }
    }

    @Test fun threadedWrapperSuppressionRequiresExactAnonymousSerialization() {
        val exact = "[Threaded comment]\nBody.\nReply."
        for ((legacyText, author) in listOf(
            exact to "",
            "$exact\nLegacy-only sentence." to "",
            "[Threaded comment]\nLegacy-only sentence.\nBody.\nReply." to "",
            "[Threaded comment]\nBody.\nLegacy-only sentence.\nReply." to "",
            "[Threaded comment]\nReply.\nBody." to "",
            exact to "Different legacy author"
        )) archive(spreadsheetDuplicateParts(
            "<threadedComment ref=\"A1\" author=\"Sam\"><text>Body.</text></threadedComment>" +
                "<threadedComment ref=\"A1\" author=\"Lee\"><text>Reply.</text></threadedComment>",
            "<commentList><comment ref=\"A1\" author=\"$author\"><text><t>$legacyText</t></text></comment></commentList>"
        )) { file ->
            val notes = OfficeNotes.read(file, "XLSX", CancellationSignal())
            val expected = listOf(DocumentNote("Body.", author = "Sam", location = "Budget!A1"),
                DocumentNote("Reply.", author = "Lee", location = "Budget!A1")) +
                if (legacyText == exact && author.isEmpty()) emptyList() else listOf(DocumentNote(legacyText, author = author, location = "Budget!A1"))
            assertEquals("legacy=$legacyText author=$author", expected, notes.entries)
            assertFalse(notes.truncated)
            assertTrue(notes.warnings.isEmpty())
            val json = JSONObject(notes.appendTo("{}")).getJSONArray("notes")
            assertEquals(expected.size, json.length())
            if (expected.size == 3) {
                assertEquals(legacyText, json.getJSONObject(2).getString("text"))
                assertTrue(notes.appendToText("Document body").endsWith(legacyText))
                if (author.isNotEmpty()) assertEquals(author, json.getJSONObject(2).getString("author"))
            }
        }
    }

    @Test fun shortenedLocationsCannotSuppressExactOrWrappedLegacyNotes() {
        val prefix = "A".repeat(32)
        for (primaryLong in listOf(false, true)) for (wrapped in listOf(false, true)) {
            val primaryRef = prefix + if (primaryLong) "1" else ""
            val legacyRef = prefix + if (primaryLong) "" else "2"
            val legacyText = if (wrapped) "[Threaded comment]\nBody." else "Body."
            archive(spreadsheetDuplicateParts(
                "<threadedComment ref=\"$primaryRef\"><text>Body.</text></threadedComment>",
                "<commentList><comment ref=\"$legacyRef\"><text><t>$legacyText</t></text></comment></commentList>"
            )) { file ->
                val notes = OfficeNotes.read(file, "XLSX", CancellationSignal())
                assertEquals("primaryLong=$primaryLong wrapped=$wrapped", listOf(
                    DocumentNote("Body.", location = "Budget!$prefix"), DocumentNote(legacyText, location = "Budget!$prefix")
                ), notes.entries)
                assertTrue(notes.truncated)
                assertEquals(listOf("Some note authors or locations were shortened."), notes.warnings)
            }
        }
    }

    private fun wordNoteParts(paragraphs: String) = mapOf(
        "word/document.xml" to "<w:document xmlns:w=\"$w\"><w:body><w:p><w:commentReference w:id=\"1\"/></w:p></w:body></w:document>",
        "word/_rels/document.xml.rels" to relationships(Triple("comments", "comments", "comments.xml")),
        "word/comments.xml" to "<w:comments xmlns:w=\"$w\"><w:comment w:id=\"1\">$paragraphs</w:comment></w:comments>"
    )

    private fun speakerNoteParts(paragraphs: String) = mapOf(
        "ppt/presentation.xml" to "<p:presentation xmlns:p=\"$p\" xmlns:r=\"$rel\"><p:sldIdLst><p:sldId id=\"1\" r:id=\"slide\"/></p:sldIdLst></p:presentation>",
        "ppt/_rels/presentation.xml.rels" to relationships(Triple("slide", "slide", "slides/slide1.xml")),
        "ppt/slides/_rels/slide1.xml.rels" to relationships(Triple("notes", "notesSlide", "../notesSlides/note1.xml")),
        "ppt/notesSlides/note1.xml" to "<p:notes xmlns:p=\"$p\" xmlns:a=\"$a\"><p:cSld><p:spTree><p:sp><p:nvSpPr><p:nvPr><p:ph type=\"body\"/></p:nvPr></p:nvSpPr>$paragraphs</p:sp></p:spTree></p:cSld></p:notes>"
    )

    @Test fun ooxmlNotesPreserveAuthoredEdgesAndEmptyParagraphsInPayloadAndExports() {
        val expected = "\n\n\t x \t\n\n\n"
        val word = "<w:p/><w:p/><w:p><w:r><w:tab/><w:t xml:space=\"preserve\"> x </w:t><w:tab/><w:br/></w:r></w:p><w:p/><w:p/>"
        val slide = "<a:p/><a:p/><a:p><a:r><a:t xml:space=\"preserve\">&#9; x &#9;</a:t></a:r><a:br/></a:p><a:p/><a:p/>"
        for ((format, parts) in listOf("DOCX" to wordNoteParts(word), "PPTX" to speakerNoteParts(slide))) archive(parts) { file ->
            val notes = OfficeNotes.read(file, format, CancellationSignal())
            val expectedNote = if (format == "DOCX") DocumentNote(expected) else DocumentNote(expected, "speaker-note", location = "Slide 1", page = 0)
            assertEquals(format, listOf(expectedNote), notes.entries)
            assertFalse(notes.truncated)
            assertTrue(notes.warnings.isEmpty())
            assertEquals(expected, JSONObject(notes.appendTo("{}")).getJSONArray("notes").getJSONObject(0).getString("text"))
            assertEquals("Body\n\nNotes\n" + (if (format == "PPTX") "Slide 1\n" else "") + expected, notes.appendToText("Body"))
        }
        for ((format, parts) in listOf(
            "DOCX" to wordNoteParts("<w:p><w:r><w:tab/><w:t xml:space=\"preserve\"> </w:t><w:br/></w:r></w:p>"),
            "PPTX" to speakerNoteParts("<a:p><a:r><a:t xml:space=\"preserve\">&#9; </a:t></a:r><a:br/></a:p>")
        )) archive(parts) { file ->
            val notes = OfficeNotes.read(file, format, CancellationSignal())
            assertEquals(format, "\t \n", notes.entries.single().text)
            assertFalse(notes.truncated)
        }
    }

    @Test fun ooxmlNoteLimitsCountAuthoredWhitespaceButNotSyntheticTerminalSeparators() {
        val full = "x".repeat(16 * 1024)
        for (suffix in listOf("", " ", "&#9;", "&#10;")) {
            for ((format, parts) in listOf(
                "DOCX" to wordNoteParts("<w:p><w:r><w:t xml:space=\"preserve\">$full$suffix</w:t></w:r></w:p>"),
                "PPTX" to speakerNoteParts("<a:p><a:r><a:t xml:space=\"preserve\">$full$suffix</a:t></a:r></a:p>")
            )) archive(parts) { file ->
                val notes = OfficeNotes.read(file, format, CancellationSignal())
                assertEquals(format, full, notes.entries.single().text)
                assertEquals("$format suffix=$suffix", suffix.isNotEmpty(), notes.truncated)
                assertTrue(notes.warnings.isEmpty())
            }
        }
        for ((format, parts) in listOf(
            "DOCX" to wordNoteParts("<w:p><w:r><w:t>$full</w:t><w:br/></w:r></w:p>"),
            "PPTX" to speakerNoteParts("<a:p><a:r><a:t>$full</a:t></a:r><a:br/></a:p>")
        )) archive(parts) { file ->
            val notes = OfficeNotes.read(file, format, CancellationSignal())
            assertEquals(full, notes.entries.single().text)
            assertTrue(notes.truncated)
        }
    }

    @Test fun spreadsheetRichTextIgnoresContainerIndentationButKeepsLeafEdges() {
        val expected = "\t first \nlast \t"
        archive(spreadsheetDuplicateParts(
            "<threadedComment ref=\"A1\"><text xml:space=\"preserve\">$expected</text></threadedComment>",
            """<commentList><comment ref="B2"><text>
                <r><t xml:space="preserve">&#9; first </t></r>
                <r><t xml:space="preserve">&#10;last &#9;</t></r>
            </text></comment></commentList>"""
        )) { file ->
            val notes = OfficeNotes.read(file, "XLSX", CancellationSignal())
            assertEquals(listOf(DocumentNote(expected, location = "Budget!A1"), DocumentNote(expected, location = "Budget!B2")), notes.entries)
            assertFalse(notes.truncated)
            assertTrue(notes.warnings.isEmpty())
            val json = JSONObject(notes.appendTo("{}")).getJSONArray("notes")
            assertEquals(expected, json.getJSONObject(0).getString("text"))
            assertEquals(expected, json.getJSONObject(1).getString("text"))
            assertEquals("Body\n\nNotes\nBudget!A1\n$expected\n\nBudget!B2\n$expected", notes.appendToText("Body"))
        }
    }

    @Test fun wordRepliesFollowFinalParagraphLinksWithoutAdmittingOrphansOrCycling() {
        val w14 = "http://schemas.microsoft.com/office/word/2010/wordml"
        val w15 = "http://schemas.microsoft.com/office/word/2012/wordml"
        fun comment(id: Int, paragraph: String, text: String) =
            "<w:comment w:id=\"$id\"><w:p w14:paraId=\"$paragraph\"><w:r><w:t>$text</w:t></w:r></w:p></w:comment>"
        fun reply(paragraph: String, parent: String) = "<w15:commentEx w15:paraId=\"$paragraph\" w15:paraIdParent=\"$parent\"/>"
        val parts = mapOf(
            "word/document.xml" to "<w:document xmlns:w=\"$w\"><w:body><w:p><w:commentRangeStart w:id=\"7\"/></w:p></w:body></w:document>",
            "word/_rels/document.xml.rels" to relationships(Triple("comments", "comments", "comments.xml"), Triple("threads", "commentsExtended", "commentsExtended.xml")),
            "word/comments.xml" to "<w:comments xmlns:w=\"$w\" xmlns:w14=\"$w14\">" +
                "<w:comment w:id=\"7\"><w:p w14:paraId=\"11111111\"><w:r><w:t>Opening.</w:t></w:r></w:p><w:p w14:paraId=\"22222222\"><w:r><w:t>Root.</w:t></w:r></w:p></w:comment>" +
                comment(9, "44444444", "Nested reply.") + comment(8, "33333333", "First reply.") +
                comment(10, "AAAAAAAA", "Orphan.") + comment(11, "BBBBBBBB", "Cycle one.") + comment(12, "CCCCCCCC", "Cycle two.") +
                "<w:comment w:id=\"13\"><w:p xmlns:other=\"urn:unrelated\" other:paraId=\"EEEEEEEE\"><w:r><w:t>Wrong namespace.</w:t></w:r></w:p></w:comment></w:comments>",
            "word/commentsExtended.xml" to "<w15:commentsEx xmlns:w15=\"$w15\">" +
                reply("44444444", "33333333") + reply("33333333", "22222222") +
                reply("AAAAAAAA", "DDDDDDDD") + reply("BBBBBBBB", "CCCCCCCC") + reply("CCCCCCCC", "BBBBBBBB") +
                reply("EEEEEEEE", "22222222") + "</w15:commentsEx>"
        )
        archive(parts) { file ->
            val notes = OfficeNotes.read(file, "DOCX", CancellationSignal())
            assertFalse(notes.truncated)
            assertEquals(listOf("Opening.\nRoot.", "Nested reply.", "First reply."), notes.entries.map { it.text })
            assertTrue(notes.entries.all { it.page == null })
            assertEquals(3, JSONObject(notes.appendTo("{}")).getJSONArray("notes").length())
        }
        val cycle = parts.getValue("word/commentsExtended.xml").replace("</w15:commentsEx>", reply("22222222", "44444444") + "</w15:commentsEx>")
        archive(parts + ("word/commentsExtended.xml" to cycle)) { file ->
            assertEquals(3, OfficeNotes.read(file, "DOCX", CancellationSignal()).entries.size)
        }
    }

    @Test fun spreadsheetSeparatesSheetAndCellAndPrefersThreadedComments() = archive(mapOf(
        "xl/workbook.xml" to "<workbook xmlns=\"$s\" xmlns:r=\"$rel\"><sheets><sheet name=\"Budget\" r:id=\"one\"/><sheet name=\"Forecast\" r:id=\"two\"/></sheets></workbook>",
        "xl/_rels/workbook.xml.rels" to relationships(Triple("one", "worksheet", "worksheets/sheet1.xml"), Triple("two", "worksheet", "worksheets/sheet2.xml"), Triple("person", "person", "persons/person.xml")),
        "xl/persons/person.xml" to "<personList xmlns=\"http://schemas.microsoft.com/office/spreadsheetml/2018/threadedcomments\"><person id=\"person-1\" displayName=\"Mina\"/></personList>",
        "xl/worksheets/_rels/sheet1.xml.rels" to relationships(Triple("comments", "comments", "../comments1.xml")),
        "xl/worksheets/_rels/sheet2.xml.rels" to relationships(Triple("comments", "comments", "../comments2.xml"), Triple("threaded", "threadedComment", "../threadedComments/threaded.xml")),
        "xl/comments1.xml" to "<comments xmlns=\"$s\"><authors><author>Lee</author></authors><commentList><comment ref=\"C4\" authorId=\"0\"><text><r><t>Confirm costs.</t></r></text></comment></commentList></comments>",
        "xl/comments2.xml" to "<comments xmlns=\"$s\"><commentList><comment ref=\"A1\"><text><t>[Threaded comment]&#10;Discuss forecast.</t></text></comment><comment ref=\"C2\"><text><t>Legacy-only note.</t></text></comment></commentList></comments>",
        "xl/threadedComments/threaded.xml" to "<ThreadedComments xmlns=\"http://schemas.microsoft.com/office/spreadsheetml/2018/threadedcomments\"><threadedComment ref=\"A1\" personId=\"person-1\"><text>Discuss forecast.</text></threadedComment></ThreadedComments>"
    )) { file ->
        val notes = OfficeNotes.read(file, "XLSX", CancellationSignal()).entries
        assertEquals(3, notes.size)
        assertEquals("Budget!C4", notes[0].location)
        assertEquals("Lee", notes[0].author)
        assertEquals("Forecast!A1", notes[1].location)
        assertEquals("Mina", notes[1].author)
        assertEquals("Discuss forecast.", notes[1].text)
        assertEquals("Forecast!C2", notes[2].location)
        assertEquals("Legacy-only note.", notes[2].text)
        assertTrue(notes.all { it.page == null })
    }

    @Test fun odfAnnotationsAndSpeakerNotesKeepOwnershipAndBoundLongNotes() {
        val xml = """<office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0" xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0" xmlns:draw="urn:oasis:names:tc:opendocument:xmlns:drawing:1.0" xmlns:presentation="urn:oasis:names:tc:opendocument:xmlns:presentation:1.0" xmlns:dc="http://purl.org/dc/elements/1.1/"><office:body><office:presentation><draw:page draw:name="Results"><text:p>Body<office:annotation><dc:creator>Sam</dc:creator><text:p>Comment.</text:p></office:annotation></text:p><presentation:notes><text:p>${"Note ".repeat(4000)}</text:p></presentation:notes></draw:page></office:presentation></office:body></office:document-content>"""
        archive(mapOf("content.xml" to xml)) { file ->
            val notes = OfficeNotes.read(file, "ODP", CancellationSignal())
            assertEquals(2, notes.entries.size)
            assertEquals("Comment.", notes.entries[0].text)
            assertEquals("Sam", notes.entries[0].author)
            assertEquals("Results", notes.entries[0].location)
            assertEquals(0, notes.entries[1].page)
            assertEquals("speaker-note", notes.entries[1].kind)
            assertTrue(notes.truncated)
            assertTrue(notes.entries[1].text.length <= 16 * 1024)
        }
        fun annotation(value: String) = "<office:annotation><text:p>$value</text:p></office:annotation>"
        val chunk = "x".repeat(16 * 1024)
        val boundary = xml.substringBefore("<office:body>") + "<office:body><office:text>" + buildString {
            repeat(31) { append(annotation(chunk)) }
            append(annotation(chunk.dropLast(1)))
            append(annotation("😀"))
        } + "</office:text></office:body></office:document-content>"
        archive(mapOf("content.xml" to boundary)) { source ->
            val notes = OfficeNotes.read(source, "ODT", CancellationSignal())
            assertEquals(32, notes.entries.size)
            assertEquals(512 * 1024 - 1, notes.entries.sumOf { it.text.length })
            assertTrue(notes.entries.all { it.text.isNotEmpty() })
            assertEquals(chunk.dropLast(1), notes.entries.last().text)
            assertTrue(notes.truncated)
            assertEquals(32, JSONObject(notes.appendTo("{}")).getJSONArray("notes").length())
        }
        val table = """<table:table table:name="Outer"><table:table-row><table:table-cell>${annotation("Outer cell")}<table:table table:name="Inner"><table:table-row><table:table-cell>${annotation("Inner cell")}</table:table-cell></table:table-row></table:table>${annotation("After inner")}</table:table-cell><table:table-cell>${annotation("Next cell")}</table:table-cell></table:table-row></table:table>${annotation("After table")}"""
        val scoped = xml.replace("<office:body>", "<office:body xmlns:table=\"urn:oasis:names:tc:opendocument:xmlns:table:1.0\">")
            .replace("<text:p>Body", table + "<text:p>Body")
            .replace("</draw:page>", "</draw:page>" + annotation("After page") + "<draw:page draw:name=\"Next\">" + annotation("Next page") + "</draw:page>")
        archive(mapOf("content.xml" to scoped)) { source ->
            val locations = OfficeNotes.read(source, "ODP", CancellationSignal()).entries.associateBy { it.text }
            assertEquals("Outer!R1C1", locations.getValue("Outer cell").location)
            assertEquals("Inner!R1C1", locations.getValue("Inner cell").location)
            assertEquals("Outer!R1C1", locations.getValue("After inner").location)
            assertEquals("Outer!R1C2", locations.getValue("Next cell").location)
            assertEquals("Results", locations.getValue("After table").location)
            assertEquals("Document", locations.getValue("After page").location)
            assertNull(locations.getValue("After page").page)
            assertEquals(1, locations.getValue("Next page").page)
        }
        val file = File(context.cacheDir, "notes-${UUID.randomUUID()}.fodp")
        try {
            file.writeText(xml)
            assertEquals(2, OfficeNotes.read(file, "FODP", CancellationSignal()).entries.size)
        } finally { file.delete() }
    }

    @Test fun odfNotesExcludeDeletedHistoryAndKeepLiveCommentsInExports() {
        val xml = """<office:document xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
            xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0"
            xmlns:dc="http://purl.org/dc/elements/1.1/"><office:body><office:text>
            <text:tracked-changes><text:changed-region text:id="d1"><text:deletion>
                <office:change-info><dc:creator>Jo</dc:creator><dc:date>2026-10-20T10:00:00</dc:date></office:change-info>
                <text:p>Old paragraph<office:annotation office:name="old">
                    <dc:creator>Jo</dc:creator><text:p>Approve the old amount.</text:p>
                </office:annotation></text:p>
            </text:deletion></text:changed-region></text:tracked-changes>
            <text:p>Current paragraph.<text:change text:change-id="d1"/>
                <office:annotation office:name="live"><dc:creator>Sam</dc:creator>
                    <text:p>Check the current amount.</text:p>
                </office:annotation>
            </text:p>
            <text:p>Next paragraph.<office:annotation office:name="next"><text:p>Keep this note.</text:p></office:annotation></text:p>
            </office:text></office:body></office:document>"""
        fun verify(file: File, format: String) {
            val notes = OfficeNotes.read(file, format, CancellationSignal())
            assertFalse(notes.truncated)
            assertEquals(listOf("Check the current amount.", "Keep this note."), notes.entries.map { it.text })
            assertEquals(listOf("Sam", ""), notes.entries.map { it.author })
            assertTrue(notes.entries.all { it.kind == "comment" && it.location == "Document" && it.page == null })
            val exported = notes.appendToText("Current paragraph.")
            assertFalse(exported.contains("old amount"))
            assertTrue(exported.contains("Check the current amount."))
            val json = JSONObject(notes.appendTo("{}")).getJSONArray("notes")
            assertEquals(2, json.length())
            assertEquals("Check the current amount.", json.getJSONObject(0).getString("text"))
        }
        archive(mapOf("content.xml" to xml)) { verify(it, "ODT") }
        val file = File(context.cacheDir, "notes-${UUID.randomUUID()}.fodt")
        try {
            file.writeText(xml)
            verify(file, "FODT")
        } finally { file.delete() }
    }

    @Test fun odfNoteParagraphsNormalizeProseAndPreserveExplicitSpacing() {
        val xml = """<office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0" xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0" xmlns:draw="urn:oasis:names:tc:opendocument:xmlns:drawing:1.0" xmlns:presentation="urn:oasis:names:tc:opendocument:xmlns:presentation:1.0"><office:body><office:presentation><draw:page draw:name="Page"><presentation:notes>
            <text:p>  Alpha
                <text:span> beta </text:span>   gamma  </text:p>
            <text:p><text:s text:c="2"/>A<text:s/> <text:span>B</text:span><text:tab/>C<text:line-break/>D<text:s text:c="2"/></text:p>
            <text:p> &#160; <text:span>X</text:span> &#160; </text:p>
            <text:p><text:line-break/>Last<text:line-break/><text:line-break/></text:p>
        </presentation:notes><office:annotation><text:p> Next <text:span> note </text:span> </text:p></office:annotation></draw:page></office:presentation></office:body></office:document-content>"""
        archive(mapOf("content.xml" to xml)) { file ->
            val notes = OfficeNotes.read(file, "ODP", CancellationSignal())
            val expected = "Alpha beta gamma\n  A  B\tC\nD  \n\u00a0 X \u00a0\n\nLast\n\n"
            assertEquals(listOf(expected, "Next note"), notes.entries.map { it.text })
            assertEquals(0, notes.entries.first().page)
            assertEquals("speaker-note", notes.entries.first().kind)
            assertFalse(notes.truncated)
            assertEquals(expected, JSONObject(notes.appendTo("{}")).getJSONArray("notes").getJSONObject(0).getString("text"))
            val last = notes.copy(entries = listOf(notes.entries.first()))
            assertEquals("Body\n\nNotes\nPage\n$expected", last.appendToText("Body"))
            assertEquals("Body\n\nNotes\nPage\n$expected\n\n[Some note content was omitted.]\n[Warning]",
                last.copy(truncated = true, warnings = listOf("Warning")).appendToText("Body"))
            val spaced = last.copy(entries = listOf(last.entries.single().copy(text = "End \u00a0\t")))
            assertEquals("Body\n\nNotes\nPage\nEnd \u00a0\t", spaced.appendToText("Body"))
        }
        val prefix = "x".repeat(16 * 1024 - 1)
        val limited = xml.substringBefore("<office:body>") + "<office:body><office:text>" +
            "<office:annotation><text:p>$prefix<text:s text:c='2'/></text:p></office:annotation>" +
            "<office:annotation><text:p>Next</text:p></office:annotation></office:text></office:body></office:document-content>"
        archive(mapOf("content.xml" to limited)) { file ->
            val notes = OfficeNotes.read(file, "ODT", CancellationSignal())
            assertEquals(listOf(prefix + " ", "Next"), notes.entries.map { it.text })
            assertTrue(notes.truncated)
        }
    }

    @Test fun noteExcerptsStayPrefixesAcrossRunsAndResetForTheNextNote() {
        val prefix = "x".repeat(16 * 1024 - 1)
        fun verify(file: File, format: String) {
            val notes = OfficeNotes.read(file, format, CancellationSignal())
            assertEquals(listOf(prefix, "Next note"), notes.entries.map { it.text })
            assertTrue(notes.truncated)
            val exported = JSONObject(notes.appendTo("{}")).getJSONArray("notes")
            assertEquals(prefix, exported.getJSONObject(0).getString("text"))
            assertEquals("Next note", exported.getJSONObject(1).getString("text"))
        }
        for (pieces in listOf(listOf(prefix, "😀", "Z"), listOf(prefix + "😀Z"), listOf(prefix + "😀", "Z"))) {
            val runs = pieces.joinToString("") { "<w:r><w:t>$it</w:t></w:r>" }
            archive(mapOf(
                "word/document.xml" to "<w:document xmlns:w=\"$w\"><w:body><w:p><w:commentRangeStart w:id=\"7\"/><w:commentRangeStart w:id=\"8\"/></w:p></w:body></w:document>",
                "word/_rels/document.xml.rels" to relationships(Triple("comments", "comments", "comments.xml")),
                "word/comments.xml" to "<w:comments xmlns:w=\"$w\"><w:comment w:id=\"7\"><w:p>$runs</w:p></w:comment><w:comment w:id=\"8\"><w:p><w:r><w:t>Next note</w:t></w:r></w:p></w:comment></w:comments>"
            )) { verify(it, "DOCX") }

            val spans = pieces.joinToString("") { "<text:span>$it</text:span>" }
            archive(mapOf("content.xml" to """<office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0" xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0"><office:body><office:text><text:p>Body<office:annotation><text:p>$spans</text:p></office:annotation><office:annotation><text:p>Next note</text:p></office:annotation></text:p></office:text></office:body></office:document-content>""")) {
                verify(it, "ODT")
            }

            val slideRuns = pieces.joinToString("") { "<a:r><a:t>$it</a:t></a:r>" }
            archive(mapOf(
                "ppt/presentation.xml" to "<p:presentation xmlns:p=\"$p\" xmlns:r=\"$rel\"><p:sldIdLst><p:sldId id=\"1\" r:id=\"slide\"/></p:sldIdLst></p:presentation>",
                "ppt/_rels/presentation.xml.rels" to relationships(Triple("slide", "slide", "slides/slide1.xml")),
                "ppt/slides/_rels/slide1.xml.rels" to relationships(Triple("notes", "notesSlide", "../notesSlides/notes1.xml")),
                "ppt/notesSlides/notes1.xml" to "<p:notes xmlns:p=\"$p\" xmlns:a=\"$a\"><p:cSld><p:spTree><p:sp><a:p>$slideRuns</a:p></p:sp><p:sp><a:p><a:r><a:t>Next note</a:t></a:r></a:p></p:sp></p:spTree></p:cSld></p:notes>"
            )) { verify(it, "PPTX") }
        }
    }

    @Test fun maliciousRelationshipsEntitiesAndCancellationDoNotReadExternalContent() {
        for (target in listOf("../../../secret.xml", "https://example.invalid/comments.xml", "%2e%2e/%2e%2e/secret.xml"))
            archive(mapOf("word/_rels/document.xml.rels" to relationships(Triple("comments", "comments", target)))) { file ->
                assertThrows(IOException::class.java) { OfficeNotes.read(file, "DOCX", CancellationSignal()) }
            }
        archive(mapOf("word/_rels/document.xml.rels" to "<!DOCTYPE x [<!ENTITY content SYSTEM 'file:///proc/self/status'>]><Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">&content;</Relationships>")) { file ->
            assertThrows(IOException::class.java) { OfficeNotes.read(file, "DOCX", CancellationSignal()) }
            assertThrows(OperationCanceledException::class.java) { OfficeNotes.read(file, "DOCX", CancellationSignal().also { it.cancel() }) }
        }
    }
}
