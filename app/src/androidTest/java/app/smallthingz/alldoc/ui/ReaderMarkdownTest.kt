package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.style.LeadingMarginSpan
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.core.MarkdownBlock
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.core.MarkdownKind
import app.smallthingz.alldoc.core.TexSource
import app.smallthingz.alldoc.state.TextPosition
import app.smallthingz.alldoc.theme.ReadingMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ReaderMarkdownTest {
    @get:org.junit.Rule val deadline = ReaderNativePortDeadline()
    @Test fun markdownIsOneRichFlowWithSearchAndDurableAnchorsAcrossResizeAndAliasReopen() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val file = File(fixture.context.root, "guide.md").apply { writeText(buildString {
                append("# A continuous field guide\n\nA **bold** introduction with *emphasis* and [a link](https://example.org).\n\n")
                append("- First item\n- Second item\n\n> Quoted material\n\n```kotlin\nval answer = 42\n```\n\n")
                append("| Name | Value |\n| --- | --- |\n| Sample | 42 |\n\n")
                repeat(120) { append("Paragraph $it: needle$it. ").append("A readable line with meaningful spacing. ".repeat(12)).append("\n\n") }
            }) }
            val alias = File(fixture.context.root, "renamed.md").also { file.copyTo(it) }
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(file)) }
            deadline.awaitModel(fixture) { it.markdown != null && !it.loading && !it.textLoading }
            var hash = ""
            lateinit var canonical: MarkdownDocument
            fixture.act { reader ->
                assertTrue(reader.info!!.continuous)
                assertEquals(1, reader.info!!.pageCount)
                assertFalse(reader.textMode)
                assertFalse(reader.horizontalPages)
                assertNull("Normal Markdown does not allocate a full document bitmap", reader.bitmap)
                assertTrue(reader.pageImages.isEmpty())
                val flow = requireNotNull(reader.markdown)
                canonical = flow
                assertTrue(flow.blocks.size > 120)
                assertTrue(flow.blocks.any { it.kind == MarkdownKind.TABLE })
                assertTrue(flow.blocks.any { it.content.spans.any { span -> span.bold } })
                assertFalse(reader.text!!.contains("**bold**"))
                hash = requireNotNull(reader.documentHash)
            }
            val expectedChunks = readerTextChunks(canonical.plainText, canonical, 2400)
            val paragraphIndex = expectedChunks.indexOfFirst {
                it.block?.kind == MarkdownKind.PARAGRAPH && it.text.startsWith("Paragraph 24: needle24.")
            }
            assertTrue("The authored interior prose paragraph must have a canonical row", paragraphIndex >= 0)
            val paragraph = expectedChunks[paragraphIndex]
            var anchor = TextPosition()
            launchReaderTestActivity().use { scenario ->
                lateinit var app: NativeReaderApp
                try {
                    scenario.onActivity { activity ->
                        app = nativeApp(activity, fixture.reader)
                        val frame = FrameLayout(activity)
                        val width = minOf(activity.resources.displayMetrics.widthPixels, activity.readerDp(520)) * 2 / 3
                        frame.addView(app.view, FrameLayout.LayoutParams(width, activity.readerDp(560)))
                        activity.setContentView(frame)
                        app.start()
                    }
                    await(scenario, "rich Markdown heading") {
                        all(app.view).filterIsInstance<TextView>().any { it.isShown && it.isAccessibilityHeading && it.text.toString().trim() == "A continuous field guide" }
                    }
                    lateinit var text: NativeReaderTextView
                    scenario.onActivity {
                        text = all(app.view).filterIsInstance<NativeReaderTextView>().single()
                        assertTrue(text.isShown)
                        assertFalse(all(app.view).filterIsInstance<NativeReaderPages>().any { it.isShown })
                        assertNull(find(app.view, "Jump to page"))
                        assertFalse(all(app.view).filterIsInstance<TextView>().any { it.isShown && "Paragraph 119: needle119." in it.text })
                        (text.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(paragraphIndex, 0)
                    }
                    await(scenario, "interior prose row before width change") {
                        val row = text.findViewHolderForAdapterPosition(paragraphIndex)?.itemView as? TextView
                        return@await !text.isLayoutRequested && row?.isShown == true && !row.isLayoutRequested && row.layout != null
                    }
                    scenario.onActivity {
                        val row = text.findViewHolderForAdapterPosition(paragraphIndex)?.itemView as TextView
                        val layout = requireNotNull(row.layout)
                        val expected = visibleReaderTextChunk(paragraph, paragraphIndex == expectedChunks.lastIndex)
                        assertEquals(expected, row.text.toString())
                        assertTrue("Narrow prose row must contain interior wrapped lines", layout.lineCount >= 4)
                        val line = layout.lineCount / 2
                        val local = layout.getLineStart(line)
                        val glyph = expected[local]
                        assertTrue("Choose a nonblank authored ASCII glyph", local > 0 &&
                            (glyph in 'A'..'Z' || glyph in 'a'..'z'))
                        val delta = row.top + row.paddingTop + layout.getLineTop(line) - text.paddingTop
                        assertTrue("The exact glyph must be reached by forward scrolling", delta > 0)
                        text.scrollBy(0, delta)
                        anchor = text.captureViewport()
                        assertEquals("Capture the exact interior source character", paragraph.start + local, anchor.offset)
                        assertEquals("Align the initial glyph line with the reading edge", 0f, anchor.fraction, 0f)
                        fixture.reader.flushDocumentState()
                    }
                    deadline.check(); fixture.stateBarrier(); deadline.check()
                    assertEquals(anchor, fixture.store.get(hash)?.state?.textPosition)
                    lateinit var beforeReflow: SavedGlyphGeometry
                    scenario.onActivity { activity ->
                        val block = savedGlyphBlock(app.view, anchor, expectedChunks) { beforeReflow = it }
                        assertNull("The exact saved glyph must be fully visible before reflow", block)
                        val wide = minOf((app.view.parent as View).width, activity.readerDp(520))
                        assertTrue("The requested host width must increase", wide > app.view.width)
                        app.view.layoutParams = app.view.layoutParams.apply { width = wide }
                    }
                    awaitSavedGlyph(scenario, "source anchor after width-only reflow", app.view, anchor, expectedChunks,
                        beforeReflow = beforeReflow)
                    fixture.act { assertEquals("Reflow retains the character and line-fraction anchor", anchor, it.textPosition) }
                } finally { scenario.onActivity { app.dispose() } }
            }
            deadline.check(); fixture.stateBarrier(); deadline.check()
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(alias)) }
            deadline.awaitModel(fixture) { it.documentHash == hash && it.markdown != null && !it.textLoading }
            fixture.act { assertEquals(anchor, it.textPosition); assertFalse(it.textMode); assertNull(it.bitmap) }
            launchReaderTestActivity().use { scenario ->
                lateinit var app: NativeReaderApp
                try {
                    scenario.onActivity { activity ->
                        app = nativeApp(activity, fixture.reader)
                        activity.setContentView(app.view)
                        app.start()
                    }
                    awaitSavedGlyph(scenario, "hash-alias source restoration", app.view, anchor, expectedChunks)
                    click(scenario, "Find")
                    await(scenario, "search editor") { all(app.view).filterIsInstance<EditText>().any { it.isShown && it.contentDescription == "Find in document" } }
                    scenario.onActivity { all(app.view).filterIsInstance<EditText>().single { it.isShown }.setText("needle88") }
                    await(scenario, "rich-flow match") {
                        find(app.view, "1 / 1") != null && all(app.view).filterIsInstance<TextView>().any { markerVisible(it, "needle88") }
                    }
                    scenario.onActivity { assertFalse(all(app.view).filterIsInstance<NativeReaderPages>().any { it.isShown }) }
                    click(scenario, "Close search")
                    await(scenario, "search closed") { find(app.view, "Close search") == null }
                    fixture.act { assertFalse(it.textMode); assertEquals(1, it.info!!.pageCount); assertTrue(it.pageImages.isEmpty()) }
                    click(scenario, "Reading view")
                    deadline.awaitModel(fixture) { it.textMode }
                    scenario.onActivity { activity ->
                        assertFalse("Continuous content has no redundant Present chooser", activity.testViewWindows(true).any { find(it, "Present view") != null })
                    }
                    click(scenario, "Reading view")
                    deadline.awaitModel(fixture) { !it.textMode }
                    click(scenario, "Reading appearance")
                    click(scenario, "Dark")
                    deadline.awaitModel(fixture) { it.settings.mode == ReadingMode.ADAPTIVE }
                    scenario.onActivity { activity ->
                        for (label in listOf("Images", "Auto", "Keep", "Dim", "Recolor"))
                            assertFalse("Markdown omits image-only controls: $label", activity.testViewWindows(true).any { find(it, label) != null })
                    }
                    click(scenario, "Document paper\nTexture and softer page background")
                    await(scenario, "paper controls") { activity -> activity.testViewWindows(true).any { find(it, "Paper roughness") != null } }
                    scenario.onActivity { activity ->
                        assertFalse("Raster rotation must not be offered for continuous text", activity.testViewWindows(true).any { find(it, "Rotate page") != null })
                    }
                } finally { scenario.onActivity { app.dispose() } }
            }
        }
    }

    @Test fun searchRevealsActualGlyphsInHorizontallyScrolledCodeAndTables() {
        val code = "HORIZONTAL_CODE_TARGET"
        val table = "HORIZONTAL_TABLE_TARGET"
        val prefix = "wide ".repeat(64)
        val flow = MarkdownDocument.parse("```\n$prefix$code\n```\n\n| Left | Right |\n| --- | --- |\n| $prefix | $table |\n")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var reader: NativeReaderTextView
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    reader = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks({ _, _ -> }, {}, { _, _ -> }, { _, _, _ -> }))
                    val frame = FrameLayout(activity)
                    frame.addView(reader, FrameLayout.LayoutParams(activity.readerDp(260), activity.readerDp(440)))
                    activity.setContentView(frame)
                    reader.bind(NativeReaderTextState(1, null, flow, false, TextPosition(), Color.BLACK, Color.WHITE, code, true))
                }
                for (marker in listOf(code, table)) {
                    if (marker == table) scenario.onActivity { reader.search(table) }
                    await(scenario, "every horizontally distant $marker glyph") {
                        all(reader).filterIsInstance<TextView>().any { markerVisible(it, marker, requireEntireMarker = true) }
                    }
                    scenario.onActivity { assertEquals(flow.plainText.indexOf(marker), reader.selectedSearchOffset()) }
                }
            } finally { scenario.onActivity { reader.dispose() }; scope.cancel() }
        }
    }

    @Test fun texArticlePreviewUsesProseAndFindsItsCanonicalTail() {
        val marker = "tailmarker"
        val prose = "The source stays readable after every equation. ".repeat(5) + marker
        val source = """
            \documentclass{article}
            \begin{document}
            The first equation is valid.

            \[\frac{1}{2}\]

            \[\frac{1}\]

            \[x+1\]

            $prose
            \end{document}
        """.trimIndent() + "\n"
        val document = TexSource.document(source, truncated = false, allowPreviews = true) { false }
        val flow = requireNotNull(document.markdown)
        assertEquals(TexSource.ARTICLE_FIDELITY, document.fidelity)
        assertEquals(3, flow.diagrams().size)
        assertEquals(source, document.toPlainText())
        val control = MarkdownDocument.parse("```\n$prose\n```\n")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var reader: NativeReaderTextView
        var searchCount = -1
        val previewState = NativeReaderTextState(1, source, flow, false, TextPosition(), Color.BLACK, Color.WHITE, marker, true)
        val preambleQuery = "documentclass"
        fun tail() = all(reader).filterIsInstance<TextView>().singleOrNull { marker in it.text }
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    reader = NativeReaderTextView(activity, scope,
                        NativeReaderTextCallbacks({ _, _ -> }, {}, { _, _ -> }, { _, _, count -> searchCount = count }))
                    val frame = FrameLayout(activity)
                    frame.addView(reader, FrameLayout.LayoutParams(activity.readerDp(240), activity.readerDp(440)))
                    activity.setContentView(frame)
                    reader.bind(previewState)
                }
                await(scenario, "the wrapped TeX tail glyphs") {
                    tail()?.let { markerVisible(it, marker, requireEntireMarker = true) } == true
                }
                var narrowLineCount = 0
                scenario.onActivity { activity ->
                    val row = requireNotNull(tail())
                    val layout = requireNotNull(row.layout)
                    val start = row.text.indexOf(prose)
                    assertEquals(prose, row.text.subSequence(start, start + prose.length).toString())
                    assertEquals(prose, row.text.toString())
                    assertFalse("Reading prose uses the proportional text family", row.typeface == android.graphics.Typeface.MONOSPACE)
                    assertTrue("A single prose line wraps within the portrait viewport",
                        layout.getLineForOffset(row.text.indexOf(marker)) > layout.getLineForOffset(start))
                    assertEquals(source.indexOf(marker), reader.selectedSearchOffset())
                    narrowLineCount = layout.lineCount
                    reader.layoutParams = reader.layoutParams.apply { width = activity.readerDp(360) }
                }
                await(scenario, "the TeX tail after width reflow") {
                    tail()?.let { row ->
                        (row.layout?.lineCount ?: Int.MAX_VALUE) < narrowLineCount &&
                            markerVisible(row, marker, requireEntireMarker = true)
                    } == true
                }
                scenario.onActivity {
                    assertEquals(source.indexOf(marker), reader.selectedSearchOffset())
                    val row = requireNotNull(tail())
                    val local = row.text.indexOf(marker)
                    assertTrue(row.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, local)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, local + marker.length)
                    }))
                    assertTrue(row.createAccessibilityNodeInfo().actionList.any { it.id == AccessibilityNodeInfo.ACTION_COPY })
                    reader.bind(previewState.copy(query = preambleQuery, searching = true))
                }
                await(scenario, "no hidden preamble match in Preview") {
                    searchCount == 0 && reader.selectedSearchOffset() == null
                }
                scenario.onActivity {
                    searchCount = -1
                    reader.bind(previewState.copy(markdown = null, query = preambleQuery, searching = true))
                }
                await(scenario, "the same query reaches the original preamble in Source") {
                    searchCount == 1 && reader.selectedSearchOffset() == source.indexOf(preambleQuery) &&
                        all(reader).filterIsInstance<TextView>().any { "\\documentclass{article}" in it.text }
                }
                scenario.onActivity {
                    searchCount = -1
                    reader.bind(previewState.copy(query = preambleQuery, searching = true))
                }
                await(scenario, "the hidden preamble match retires on return to Preview") {
                    searchCount == 0 && reader.selectedSearchOffset() == null &&
                        all(reader).filterIsInstance<TextView>().none { "\\documentclass{article}" in it.text }
                }
                scenario.onActivity {
                    reader.bind(NativeReaderTextState(2, null, control, false, TextPosition(), Color.BLACK, Color.WHITE, "", true))
                }
                await(scenario, "the horizontal Markdown code control") {
                    all(reader).filterIsInstance<HorizontalScrollView>().any { scroll ->
                        scroll.isShown && scroll.getChildAt(0)?.let { it.width > scroll.width } == true &&
                            all(scroll).filterIsInstance<TextView>().any { marker in it.text }
                    }
                }
            } finally { scenario.onActivity { reader.dispose() }; scope.cancel() }
        }
    }

    @Test fun wideListContinuationsKeepTheirActualGlyphGutterWithoutRepeatingMarkers() {
        data class Case(val name: String, val first: MarkdownBlock, val continuation: MarkdownBlock,
            val rtl: Boolean = false, val width: Int = 280, val fontScale: Float = 1f)
        fun pair(name: String, document: MarkdownDocument, level: Int = 0, rtl: Boolean = false): Case {
            val blocks = document.blocks.filter { it.kind == MarkdownKind.LIST_ITEM && it.level == level }
            assertTrue("$name must contain a real continuation", blocks.size >= 2)
            assertEquals("100000000.", blocks.first().marker)
            assertEquals("", blocks.last().marker)
            return Case(name, blocks.first(), blocks.last(), rtl)
        }
        val loose = MarkdownDocument.parse("100000000. First paragraph\n\n           Continuation paragraph")
        val chunked = MarkdownDocument.parse("100000000. " + "word ".repeat(1800))
        assertTrue(chunked.blocks.size >= 2)
        assertTrue(chunked.blocks.zipWithNext().all { (a, b) -> a.start + a.content.text.length == b.start })
        val nested = MarkdownDocument.parse("100000000. Outer paragraph\n\n           100000000. Nested paragraph\n\n                      Nested continuation\n\n           Outer continuation")
        val deep = MarkdownDocument.parse(buildString {
            repeat(9) { level -> append("           ".repeat(level)).append("100000000. Level $level\n\n") }
            append("           ".repeat(9)).append("Deep continuation")
        })
        val cases = listOf(pair("loose", loose), pair("chunked", chunked), pair("nested", nested, 1),
            pair("parent after nested list", nested), pair("RTL loose", loose, rtl = true),
            pair("narrow large text", loose).copy(width = 180, fontScale = 2f),
            pair("deep large text", deep, 8).copy(width = 236, fontScale = 2f),
            pair("RTL deep large text", deep, 8, rtl = true).copy(width = 236, fontScale = 2f))
        for (sample in cases) {
            deadline.check()
            val size = 16f * sample.fontScale
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = size }
            val probe = if (sample.rtl) "اب" else "Body"
            val maxMargin = sample.width - minOf(64, sample.width / 2)
            fun prepared(block: MarkdownBlock): Pair<StaticLayout, Int> {
                val content = nativeMarkdownText(block, probe, Color.BLACK, size, maxMargin) {}
                val margin = content.getSpans(0, content.length, LeadingMarginSpan::class.java).single().getLeadingMargin(true)
                return StaticLayout.Builder.obtain(content, 0, content.length, paint, sample.width)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false)
                    .setTextDirection(if (sample.rtl) TextDirectionHeuristics.RTL else TextDirectionHeuristics.LTR).build() to margin
            }
            val (first, margin) = prepared(sample.first)
            val (continuation, nextMargin) = prepared(sample.continuation)
            assertEquals("${sample.name}: continuation retains authored gutter", margin, nextMargin)
            assertEquals("${sample.name}: actual glyph origin stays aligned", first.getPrimaryHorizontal(0), continuation.getPrimaryHorizontal(0), 1f)
            assertTrue("${sample.name}: wide marker reserves more than the default gutter", margin > 48)
            assertTrue("${sample.name}: preserve body room at deep/narrow scales", margin <= maxMargin)
            fun markerInk(layout: StaticLayout): Int {
                val image = Bitmap.createBitmap(sample.width, layout.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                return try {
                    layout.draw(Canvas(image))
                    val from = if (sample.rtl) sample.width - margin else 0
                    val until = if (sample.rtl) sample.width else margin
                    var count = 0
                    for (y in 0 until image.height) for (x in from until until)
                        if (Color.alpha(image.getPixel(x, y)) != 0) count++
                    count
                } finally { image.recycle() }
            }
            assertTrue("${sample.name}: authored number is actually drawn", markerInk(first) > 0)
            assertEquals("${sample.name}: continuation must not redraw the number", 0, markerInk(continuation))
        }
    }

    // Link tap/background tap parity is retained by NativeMarkdownLinkTest#linkConsumesTapWhileBlankAreaTogglesReaderControls.
    private fun nativeApp(activity: ReaderTestActivity, model: ReaderModel) = NativeReaderApp(activity, model, null,
        onOpen = {}, onExport = { _, _ -> }, onShare = {}, onChooseStorage = {}, onPrint = {}, onLibraryAccess = {},
        onInternalOpen = {}, onFullscreen = {}, externalDocument = { false }, savedState = null)

    private fun click(scenario: ActivityScenario<ReaderTestActivity>, label: String) {
        await(scenario, "control $label") { activity ->
            activity.testViewWindows(true).firstNotNullOfOrNull { find(it, label) }?.let { target ->
                target.requestRectangleOnScreen(Rect(0, 0, target.width, target.height), true)
                target.isEnabled && target.performClick()
            } == true
        }
    }
    private fun all(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) addAll(all(view.getChildAt(index)))
    }
    private fun find(view: View, label: String): View? = all(view).firstOrNull {
        it.isShown && (it.contentDescription?.toString() == label || it is TextView && it.text.toString() == label)
    }
    private data class SavedGlyphGeometry(val reader: NativeReaderTextView, val viewport: Rect, val padding: Rect,
        val layoutWidth: Int, val line: Int, val glyph: Rect) {
        fun describe(): String = "viewport=$viewport padding=$padding layoutWidth=$layoutWidth line=$line glyph=$glyph"

        fun widthChangeBlock(before: SavedGlyphGeometry): String? = when {
            reader !== before.reader -> "reading view was replaced during reflow"
            viewport.top != before.viewport.top || viewport.bottom != before.viewport.bottom || padding != before.padding ->
                "vertical runway or reader padding changed during width-only reflow"
            viewport.width() <= before.viewport.width() || layoutWidth <= before.layoutWidth ->
                "reader viewport and actual text layout did not both widen"
            line >= before.line -> "the saved character did not move to an earlier wrapped line"
            else -> null
        }
    }

    private fun awaitSavedGlyph(scenario: ActivityScenario<ReaderTestActivity>, stage: String,
        root: View, saved: TextPosition, chunks: List<ReaderTextChunk>, beforeReflow: SavedGlyphGeometry? = null) {
        var lastObservation = "no viewport observation"
        try {
            await(scenario, stage) {
                var afterReflow: SavedGlyphGeometry? = null
                val observe: ((SavedGlyphGeometry) -> Unit)? =
                    if (beforeReflow == null) null else { geometry -> afterReflow = geometry }
                val glyphBlock = savedGlyphBlock(root, saved, chunks, observe)
                val widthBlock = beforeReflow?.let { before -> afterReflow?.widthChangeBlock(before) }
                val block = glyphBlock ?: widthBlock
                val geometry = afterReflow?.describe()?.let { ", $it" }.orEmpty()
                lastObservation = "${root.width}x${root.height}, ${block ?: "glyph visible"}$geometry"
                block == null
            }
        } catch (failure: AssertionError) {
            val baseline = beforeReflow?.let { "Before reflow: ${it.describe()}. " }.orEmpty()
            throw AssertionError("$stage at saved offset ${saved.offset}, fraction ${saved.fraction}. " +
                "${baseline}Last observation: $lastObservation.", failure)
        }
    }

    private fun savedGlyphBlock(root: View, saved: TextPosition, chunks: List<ReaderTextChunk>,
        observeGeometry: ((SavedGlyphGeometry) -> Unit)? = null): String? {
        val reader = all(root).filterIsInstance<NativeReaderTextView>().singleOrNull { it.isShown }
            ?: return "expected one shown text reader"
        if (root.isLayoutRequested || reader.isLayoutRequested) return "reader layout requested"
        if (chunks.isEmpty()) return "expected chunks are empty"
        val index = chunkIndex(chunks.map { it.start }.toIntArray(), saved.offset)
        val chunk = chunks.getOrNull(index) ?: return "no expected chunk at index $index"
        val holder = reader.findViewHolderForAdapterPosition(index) ?: return "chunk $index is not mounted"
        val row = all(holder.itemView).filterIsInstance<TextView>().singleOrNull { it.isShown }
            ?: return "expected one shown text row for chunk $index"
        val layout = row.layout ?: return "no text layout for chunk $index"
        if (row.isLayoutRequested) return "text row layout requested for chunk $index"
        val expected = visibleReaderTextChunk(chunk, index == chunks.lastIndex)
        if (row.text.toString() != expected) return "chunk $index display text differs " +
            "(kind=${chunk.block?.kind}, generatedSeparator=${chunk.generatedSeparatorLength}, " +
            "expectedLength=${expected.length}, actualLength=${row.text.length})"
        val local = saved.offset - chunk.start
        if (local !in 0 until row.text.length) return "saved offset is outside displayed chunk $index (local=$local)"
        val line = layout.getLineForOffset(local)
        val next = (local + Character.charCount(Character.codePointAt(row.text, local))).coerceAtMost(row.text.length)
        val first = layout.getPrimaryHorizontal(local)
        val last = when {
            next < row.text.length && layout.getLineForOffset(next) == line -> layout.getPrimaryHorizontal(next)
            observeGeometry == null -> first + 1f
            next == layout.getLineVisibleEnd(line) && layout.getParagraphDirection(line) == Layout.DIR_LEFT_TO_RIGHT ->
                layout.getLineRight(line)
            else -> return "cannot measure the saved prose glyph advance on line $line"
        }
        if (observeGeometry != null && last <= first) return "saved prose glyph has no positive measured advance"
        val location = IntArray(2).also(row::getLocationOnScreen)
        val horizontalOrigin = location[0] + row.totalPaddingLeft - row.scrollX
        val left = horizontalOrigin + minOf(first, last).toInt()
        val right = horizontalOrigin + if (observeGeometry == null) maxOf(first, last).toInt()
            else kotlin.math.ceil(last).toInt()
        val top = location[1] + row.totalPaddingTop - row.scrollY
        val glyph = Rect(left, top + layout.getLineTop(line), maxOf(left + 1, right), top + layout.getLineBottom(line))
        val viewport = IntArray(2).also(reader::getLocationOnScreen)
        val readingArea = Rect(viewport[0] + reader.paddingLeft, viewport[1] + reader.paddingTop,
            viewport[0] + reader.width - reader.paddingRight, viewport[1] + reader.height - reader.paddingBottom)
        observeGeometry?.invoke(SavedGlyphGeometry(reader, readingArea,
            Rect(reader.paddingLeft, reader.paddingTop, reader.paddingRight, reader.paddingBottom), layout.width, line, glyph))
        val visible = Rect()
        if (!row.getGlobalVisibleRect(visible)) return "chunk $index has no global visible rect"
        if (observeGeometry != null) {
            // Android returns this clipping rectangle in the root view's coordinates.
            val windowOrigin = IntArray(2).also(row.rootView::getLocationOnScreen)
            visible.offset(windowOrigin[0], windowOrigin[1])
        }
        if (!visible.intersect(readingArea)) return "chunk $index at $visible is outside reading area $readingArea"
        if (!Rect.intersects(visible, glyph)) return "chunk $index glyph $glyph is outside visible reading area $visible"
        if (observeGeometry != null && !visible.contains(glyph))
            return "chunk $index glyph $glyph is clipped by the visible reading area $visible"
        return null
    }
    private fun markerVisible(view: TextView, marker: String, requireEntireMarker: Boolean = false): Boolean {
        if (!view.isShown || view is EditText) return false
        val start = view.text.indexOf(marker)
        if (start < 0) return false
        val measured = view.layout ?: return false
        val origin = IntArray(2).also(view::getLocationOnScreen)
        val visible = Rect()
        if (!view.getGlobalVisibleRect(visible)) return false
        for (offset in start until start + marker.length) {
            val line = measured.getLineForOffset(offset)
            val a = measured.getPrimaryHorizontal(offset)
            val b = measured.getPrimaryHorizontal(offset + 1)
            val left = origin[0] + view.totalPaddingLeft - view.scrollX + minOf(a, b)
            val right = origin[0] + view.totalPaddingLeft - view.scrollX + maxOf(a, b)
            val top = origin[1] + view.totalPaddingTop - view.scrollY + measured.getLineTop(line)
            val bottom = origin[1] + view.totalPaddingTop - view.scrollY + measured.getLineBottom(line)
            val contained = right > left && left >= visible.left - 1 && right <= visible.right + 1 && top >= visible.top && bottom <= visible.bottom
            if (requireEntireMarker && !contained) return false
            if (!requireEntireMarker && contained) return true
        }
        return requireEntireMarker
    }
    private fun await(scenario: ActivityScenario<ReaderTestActivity>, message: String, condition: (ReaderTestActivity) -> Boolean) {
        val end = deadline.conditionDeadline()
        while (true) {
            deadline.check(end)
            var ready = false
            scenario.onActivity { ready = condition(it) }
            deadline.check(end)
            if (ready) return
            SystemClock.sleep(25)
        }
    }
}
