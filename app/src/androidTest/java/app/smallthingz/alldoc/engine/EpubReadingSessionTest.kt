package app.smallthingz.alldoc.engine

import android.graphics.PointF
import android.graphics.Typeface
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.text.Layout
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.core.Block
import app.smallthingz.alldoc.core.BlockDirection
import app.smallthingz.alldoc.core.DirectionRun
import app.smallthingz.alldoc.core.Document
import app.smallthingz.alldoc.core.InlineDirection
import app.smallthingz.alldoc.core.InlineTextStyle
import app.smallthingz.alldoc.core.NativeDocuments
import app.smallthingz.alldoc.core.ParagraphDirection
import app.smallthingz.alldoc.core.Section
import app.smallthingz.alldoc.ui.nativePageAllSelection
import app.smallthingz.alldoc.ui.nativePageWordSelection
import app.smallthingz.alldoc.ui.pageSearchHighlight
import app.smallthingz.alldoc.ui.pageSearchHits
import java.security.MessageDigest
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EpubReadingSessionTest {
    @Test fun coverExcerptKeepsReadingTextAndWholeSupplementaryCharacters() {
        val signal = CancellationSignal()
        val chapter = "Chapter"
        for ((format, mime) in listOf("EPUB" to "application/epub+zip")) {
            val label = if (format == "EPUB") "$chapter\n" else ""
            val letters = "a".repeat(767 - label.length)
            val body = "$letters😀" + "z".repeat(4096)
            val document = Document(format, sections = listOf(Section(chapter, blocks = listOf(Block("heading", body)))))
            TextSession("example", mime, document, signal).use { session ->
                assertEquals("", session.bodyTextPrefix(0, signal))
                assertEquals(label + letters, session.bodyTextPrefix(768, signal))
                assertEquals(label + letters + "😀", session.bodyTextPrefix(769, signal))
                assertEquals(label + body, session.bodyText(signal))
                assertEquals(document.toPlainText(), session.text(signal))
            }
        }
    }

    @Test fun existingEpubGuideKeepsHeadingGeometryAndExactReadingText() {
        val bytes = InstrumentationRegistry.getInstrumentation().targetContext.assets
            .open("examples/office/office-guide.epub").use { it.readBytes() }
        assertEquals("e201bf1b2bb23250bfb05c485f308b0ace04aa9396f3f2a201c6a947ceaf516d",
            MessageDigest.getInstance("SHA-256").digest(bytes).toHexString())
        val document = NativeDocuments.preview(bytes, "office-guide.epub", null)
        assertEquals(listOf(1, 2, 2), document.sections.flatMap { it.blocks }
            .filter { it.kind == "heading" }.map { it.level })
        val expected = document.toPlainText()
        val signal = CancellationSignal()
        TextSession("office-guide.epub", "application/epub+zip", document, signal).use { session ->
            assertEquals(expected, session.text(signal))
            assertEquals(document.toJson(), session.json(signal))
            assertEquals(expected, session.bodyText(signal))
            assertEquals(1, session.pageCount(signal))
            val page = session.pageText(0, signal)
            assertEquals(expected, page.text)
            assertEquals(expected, requireNotNull(nativePageAllSelection(0, page)).text)
            fun wordHeight(word: String): Float = page.boxes.first {
                page.text.substring(it.start, it.end) == word
            }.let { it.bottom - it.top }
            assertTrue("H1 must be larger than H2", wordHeight("AllDoc") > wordHeight("Find"))
            assertTrue("H2 must be larger than prose", wordHeight("Find") > wordHeight("short"))
            for (query in listOf("AllDoc field guide", "Find a page", "Keep reading")) {
                val result = pageSearchHits(0, page, query)
                assertFalse(result.geometryUnavailable)
                val hit = result.hits.single()
                assertEquals(expected.indexOf(query), hit.start)
                assertEquals(query, page.text.substring(hit.start, hit.end))
                assertTrue(pageSearchHighlight(page, hit).isNotEmpty())
            }
        }
    }

    @Test fun epubDirectionMarkupUsesMeasuredGeometryAndKeepsLogicalText() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val book = File.createTempFile("reading-direction", ".epub", context.cacheDir)
        try {
            val entries = linkedMapOf(
                    "mimetype" to """application/epub+zip""",
                    "META-INF/container.xml" to """<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0"><rootfiles><rootfile full-path="book.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""",
                    "book.opf" to """<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Direction proof</dc:title><dc:identifier id="id">urn:alldoc:test:epub-direction</dc:identifier><dc:language>he</dc:language><meta property="dcterms:modified">2026-11-20T00:00:00Z</meta></metadata><manifest><item id="chapter" href="chapter.xhtml" media-type="application/xhtml+xml"/><item id="nav" href="nav.xhtml" properties="nav" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="chapter"/></spine></package>""",
                    "nav.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><head><title>Navigation</title></head><body><nav epub:type="toc"><ol><li><a href="chapter.xhtml">Direction proof</a></li></ol></nav></body></html>""",
                    "chapter.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml" xml:lang="he"><head><title>Direction proof</title></head>
<body dir="rtl">
<p>⁢Latin 17 — שלום <bdi>SKU-23</bdi> <bdi>009-?</bdi> סוף.</p>
<p dir="auto"><bdi>Isolated Latin</bdi> — עברית <bdo dir="rtl">ABC</bdo> 🌱 45.</p>
<p dir="ltr">Outer <span dir="rtl">سلام 12</span> words<br/>Continue <bdo dir="ltr">אבג</bdo> here.</p>
<p dir="ltr">Start <bdo dir="rtl">JKL<br/>MNO</bdo> keep.</p>
<pre dir="auto">Ordinary Latin
<bdi>Direction Island</bdi> עברית 19</pre>
<p xmlns:x="urn:foreign" x:dir="ltr">Foreign <x:bdi>קטע 5</x:bdi> remains inherited.</p>
</body></html>""",
            )
            ZipOutputStream(book.outputStream().buffered()).use { zip ->
                for ((name, value) in entries) {
                    val bytes = value.toByteArray(Charsets.UTF_8)
                    val entry = ZipEntry(name)
                    if (name == "mimetype") {
                        entry.method = ZipEntry.STORED
                        entry.size = bytes.size.toLong()
                        entry.crc = CRC32().apply { update(bytes) }.value
                    }
                    zip.putNextEntry(entry)
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
            val signal = CancellationSignal()
            val descriptor = ParcelFileDescriptor.open(book, ParcelFileDescriptor.MODE_READ_ONLY)
            DocumentEngine.open(context, descriptor, book.name, "application/epub+zip", signal).use { session ->
                val page = requireNotNull(session.pageText(0, signal))
                val expectedBody = "\u2062Latin 17 — שלום SKU-23 009-? סוף.\n" +
                    "Isolated Latin — עברית ABC 🌱 45.\nOuter سلام 12 words\nContinue אבג here.\n" +
                    "Start JKL\nMNO keep.\nOrdinary Latin\nDirection Island עברית 19\nForeign קטע 5 remains inherited."
                assertEquals(expectedBody, page.text.substringAfter('\n'))
                assertEquals(page.text, session.bodyText(signal))
                assertEquals(page.text, session.text(signal))
                val json = org.json.JSONObject(session.json(signal)).getJSONArray("sections").getJSONObject(0).getJSONArray("blocks")
                assertEquals(expectedBody, (0 until json.length()).joinToString("\n") { json.getJSONObject(it).getString("text") })
                fun glyph(offset: Int) = page.glyphs.single { it.start == offset && it.end == offset + 1 }
                val abc = page.text.indexOf("ABC")
                assertTrue(glyph(abc).left > glyph(abc + 1).left && glyph(abc + 1).left > glyph(abc + 2).left)
                val hebrew = page.text.indexOf("אבג")
                assertTrue(glyph(hebrew).left < glyph(hebrew + 1).left && glyph(hebrew + 1).left < glyph(hebrew + 2).left)
                assertTrue(glyph(page.text.indexOf("Continue")).top > glyph(page.text.indexOf("Outer")).top)
                val jkl = page.text.indexOf("JKL")
                val mno = page.text.indexOf("MNO")
                assertTrue(glyph(jkl).left > glyph(jkl + 1).left && glyph(jkl + 1).left > glyph(jkl + 2).left)
                assertTrue(glyph(mno).left > glyph(mno + 1).left && glyph(mno + 1).left > glyph(mno + 2).left)
                assertTrue("The same inline override survives the forced line break", glyph(mno).top > glyph(jkl).top)
                val latin = glyph(page.text.indexOf("Latin 17"))
                val preLatin = glyph(page.text.indexOf("Ordinary Latin"))
                val preHebrew = glyph(page.text.indexOf("עברית 19"))
                val preIsolate = glyph(page.text.indexOf("Direction Island"))
                assertTrue(latin.left > preLatin.left)
                assertEquals(preHebrew.top, preIsolate.top, 0.001f)
                assertTrue("The leading Latin isolate cannot set the pre line's base", preIsolate.left > preHebrew.right)
                val hit = pageSearchHits(0, page, "ABC").hits.single()
                assertEquals(abc, hit.start)
                assertTrue(pageSearchHighlight(page, hit).isNotEmpty())
                val selected = requireNotNull(nativePageWordSelection(0, page, PointF(
                    (glyph(abc).left + glyph(abc).right) / 2f, (glyph(abc).top + glyph(abc).bottom) / 2f,
                )))
                assertEquals("ABC", selected.text)
                assertEquals(abc, selected.startOffset)
                assertEquals(abc + 3, selected.endOffset)
                assertTrue(selected.startRtl && selected.endRtl && selected.start.x > selected.end.x)
            }
        } finally { book.delete() }
    }

    @Test fun undirectedPreformattedLinesKeepExplicitRtlWithinTheDirectionBudget() {
        val rtl = "Alpha 17."
        val canonical = rtl + "\n" + "x\n".repeat(128 * 1024)
        val direction = EpubParagraphDirection(0, rtl.length, BlockDirection(ParagraphDirection.RTL, emptyList()))
        val projection = requireNotNull(EpubDirectionLayout.build(canonical, listOf(direction), CancellationSignal()))

        assertEquals(canonical.length + 1, projection.text.length)
        assertEquals(canonical, projection.text.subSequence(1, projection.text.length).toString())
        assertEquals(0, projection.sourceOffset(projection.displayStart(0)))
        assertEquals(canonical.length, projection.sourceOffset(projection.text.length))
        val layout = StaticLayout.Builder.obtain(projection.text, 0, projection.displayEnd(rtl.length),
            TextPaint().apply { textSize = 20f }, 200)
            .setTextDirection(EpubDirectionLayout.heuristic).build()
        assertEquals(Layout.DIR_RIGHT_TO_LEFT, layout.getParagraphDirection(0))
    }

    @Test fun authoredRtlMarkerKeepsFirstStrongOnAnUndirectedLine() {
        val ordinary = "\u2063Latin"
        val canonical = "$ordinary\nExplicit RTL"
        val direction = EpubParagraphDirection(ordinary.length + 1, canonical.length,
            BlockDirection(ParagraphDirection.RTL, emptyList()))
        val projection = requireNotNull(EpubDirectionLayout.build(canonical, listOf(direction), CancellationSignal()))

        assertTrue(projection.isSynthetic(0))
        assertEquals(ordinary, projection.text.subSequence(projection.displayStart(0),
            projection.displayEnd(ordinary.length)).toString())
        val layout = StaticLayout.Builder.obtain(projection.text, 0, projection.text.length,
            TextPaint().apply { textSize = 20f }, 200)
            .setTextDirection(EpubDirectionLayout.heuristic).build()
        assertEquals(Layout.DIR_LEFT_TO_RIGHT, layout.getParagraphDirection(0))
        assertEquals(Layout.DIR_RIGHT_TO_LEFT, layout.getParagraphDirection(1))
    }

    @Test fun inlineDirectionControlsStillEnforceTheirBudgetAcrossForcedBreaks() {
        val signal = CancellationSignal()
        val limit = 128 * 1024
        val atLimit = "x\n".repeat(limit / 2)
        val overLimit = atLimit + "x\n"
        fun direction(text: String) = EpubParagraphDirection(0, text.length,
            BlockDirection(ParagraphDirection.DEFAULT, listOf(DirectionRun(0, text.length, InlineDirection.RTL))))

        val projection = requireNotNull(EpubDirectionLayout.build(atLimit, listOf(direction(atLimit)), signal))
        assertEquals(limit, projection.text.length - atLimit.length)
        assertNull(EpubDirectionLayout.build(overLimit, listOf(direction(overLimit)), signal))
    }

    @Test fun epubHeadingSpansKeepAllLevelsAndExactChapterSeparators() {
        val repeated = "Repeated e\u0301 😀"
        val document = Document("EPUB", truncated = true, sections = listOf(
            Section(repeated, blocks = (1..6).map { Block("heading", repeated, level = it) }),
            Section("Chapter 2", blocks = listOf(Block("paragraph", "Body\n"), Block("paragraph", ""))),
            Section("", blocks = emptyList())))
        val value = epubReadingContent(document) as Spanned
        assertEquals(document.toPlainText(), value.toString())
        val headings = value.getSpans(0, value.length, RelativeSizeSpan::class.java)
            .sortedBy(value::getSpanStart)
        assertEquals(listOf(1.8f, 1.5f, 1.3f, 1.15f, 1f, 1f), headings.map { it.sizeChange })
        var after = value.toString().indexOf(repeated) + repeated.length
        for (heading in headings) {
            val start = value.getSpanStart(heading)
            val end = value.getSpanEnd(heading)
            assertTrue("A repeated chapter label must not receive an authored heading span", start > after)
            assertEquals(repeated, value.subSequence(start, end).toString())
            assertTrue(value.getSpans(start, end, StyleSpan::class.java).any {
                it.style == Typeface.BOLD && value.getSpanStart(it) == start && value.getSpanEnd(it) == end
            })
            after = end
        }
        for (fixture in listOf(
            Document("EPUB", sections = listOf(Section("Chapter"))),
            Document("EPUB", sections = listOf(Section("Chapter", blocks = listOf(Block("paragraph", ""))))),
            Document("EPUB", sections = listOf(Section("  Chapter  ", blocks = listOf(Block("paragraph", "Body\n"))))),
            Document("EPUB", truncated = true),
            Document("EPUB", truncated = true, sections = listOf(Section("", blocks = listOf(Block("paragraph", ""))))),
        )) assertEquals(fixture.toPlainText(), epubReadingContent(fixture).toString())
    }

    @Test fun epubHeadingsKeepFindAndSelectionOffsetsAcrossPages() {
        val tail = "Tail café e\u0301 😀"
        val document = Document("EPUB", sections = listOf(
            Section("Chapter 1", blocks = listOf(Block("heading", "Opening", level = 1),
                Block("paragraph", (0 until 90).joinToString("\n") { "Line$it follows the opening." }))),
            Section("Chapter 2", blocks = listOf(Block("heading", tail, level = 2),
                Block("paragraph", "Final sentence.\n")))))
        val signal = CancellationSignal()
        TextSession("chapters.epub", "application/epub+zip", document, signal).use { session ->
            val expected = document.toPlainText()
            val pages = (0 until session.pageCount(signal)).map { session.pageText(it, signal) }
            assertTrue(pages.size > 1)
            assertTrue(pages.all { it.complete })
            assertEquals(expected, pages.joinToString("") { it.text })
            assertEquals(expected, session.bodyText(signal))
            assertEquals(expected, session.text(signal))
            assertEquals(document.toJson(), session.json(signal))
            val found = pages.mapIndexedNotNull { index, page ->
                pageSearchHits(index, page, tail).hits.singleOrNull()?.let { index to it }
            }.single()
            val page = pages[found.first]
            val beforePage = pages.take(found.first).sumOf { it.text.length }
            assertEquals(expected.indexOf(tail), beforePage + found.second.start)
            assertEquals(tail, page.text.substring(found.second.start, found.second.end))
            assertTrue(pageSearchHighlight(page, found.second).isNotEmpty())
            val word = page.boxes.single { page.text.substring(it.start, it.end) == "café" }
            val selection = requireNotNull(nativePageWordSelection(found.first, page,
                PointF((word.left + word.right) / 2f, (word.top + word.bottom) / 2f)))
            assertEquals("café", selection.text)
            assertEquals(expected.indexOf("café"), beforePage + selection.startOffset)
            assertEquals(expected.indexOf("café") + "café".length, beforePage + selection.endOffset)
        }
    }
}
