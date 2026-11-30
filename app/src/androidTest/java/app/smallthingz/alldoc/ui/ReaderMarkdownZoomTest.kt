package app.smallthingz.alldoc.ui

import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.text.Spanned
import android.text.style.ReplacementSpan
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.core.MarkdownKind
import app.smallthingz.alldoc.state.DocumentMetadata
import app.smallthingz.alldoc.state.DocumentState
import app.smallthingz.alldoc.state.DocumentStore
import app.smallthingz.alldoc.state.DocumentViewMode
import app.smallthingz.alldoc.state.TextPosition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.abs

/** Native ports of the authored-block column, reflow and durable-anchor regressions. */
class ReaderMarkdownZoomTest {
    @get:org.junit.Rule val caseDeadline = ReaderNativePortDeadline()
    @Test fun oneMarkdownBlockKeepsColumnsAcrossVisibleAndEvictedFragmentsAndReopening() {
        val deadline = deadline()
        for (table in listOf(false, true)) {
            val document = document(table, 90, extra = block(table, listOf("OTHER_00 " + "wide ".repeat(30))))
            val firstGroup = document.blocks.first().horizontalGroupStart
            val fragments = document.blocks.filter { it.horizontalGroupStart == firstGroup }
            assertTrue("Fixture crosses a parser batch", fragments.size > 1)
            val chunks = readerTextChunks(document.plainText, document, 2400).filter { it.block?.horizontalGroupStart == firstGroup }
            val firstRow = Regex("ROW_(\\d{2})").findAll(chunks.first().text).last().groupValues[1].toInt() - 1
            val siblingRow = Regex("ROW_(\\d{2})").find(chunks[1].text)!!.groupValues[1].toInt()
            val lateRow = Regex("ROW_(\\d{2})").find(chunks.first { it.start >= fragments[1].start }.text)!!.groupValues[1].toInt()
            withReader(document, "ROW_${label(firstRow)}", deadline) { h ->
                val first = "TARGET_${label(firstRow)}"
                val sibling = "TARGET_${label(siblingRow)}"
                val late = "TARGET_${label(lateRow)}"
                h.await("adjacent fragments") { h.probe(first) != null && h.probe(sibling) != null }
                h.onMain { assertNull("Later parser batch starts evicted", h.probe(late)) }
                h.panTo(first)
                h.await("mounted sibling shares column") {
                    val a = h.probe(first); val b = h.probe(sibling)
                    a != null && b != null && a.visible() && b.visible() && a.scroll > 100 &&
                        abs(a.scroll - b.scroll) <= 1 && abs(a.glyph.left - b.glyph.left) <= 2
                }
                val before = h.sample(first)
                h.goTo(late)
                h.await("evicted parser fragment inherits column") {
                    h.probe(late)?.let { it.visible() && abs(it.scroll - before.scroll) <= 1 && abs(it.glyph.left - before.glyph.left) <= 2 } == true
                }
                val saved = h.position
                h.reopen(saved)
                h.await("reopened shared column") { h.probe(late)?.let { it.visible() && abs(it.scroll - before.scroll) <= 2 } == true }
                assertEquals(saved, h.position)
                val panned = h.sample(late)
                h.zoom()
                h.await("zoomed shared glyph") { h.probe(late)?.let { it.visible() && it.glyph.height() > panned.glyph.height() * 1.1 && abs(it.column - panned.column) <= 1 } == true }
                h.goTo("OTHER_00")
                h.await("independent authored block") { h.probe("OTHER_00")?.let { it.visible() && it.scroll == 0 } == true }
            }
        }
    }

    @Test fun shortFinalCodeFragmentKeepsTheSharedColumnInsteadOfClampingLeft() {
        val rows = (0 until 15).map { ("ROW_${label(it)} " + "wide ".repeat(16) + "TARGET_${label(it)}").padEnd(159, '.') }
        val document = MarkdownDocument.parse(block(false, rows + "SHORT"))
        assertEquals(listOf(2400, 5), readerTextChunks(document.plainText, document, 2400).map { it.text.length })
        withReader(document, "ROW_13", deadline()) { h ->
            h.await("short and wide siblings") { h.probe("TARGET_13") != null && h.probe("SHORT") != null }
            h.panTo("TARGET_13")
            h.await("short sibling does not clamp shared pan") {
                val wide = h.probe("TARGET_13"); val short = h.probe("SHORT")
                wide != null && short != null && wide.scroll > 100 && abs(wide.scroll - short.scroll) <= 1
            }
        }
    }

    @Test fun mixedWidthCodeFragmentsShareParagraphEdgesInRtlUi() {
        val deadline = deadline()
        for (rtlText in listOf(true, false)) {
            fun rowLabel(index: Int) = if (rtlText) "אבג" + ('א'.code + index).toChar() else "ROW_${label(index)}"
            val shortLabel = if (rtlText) "אבגדהוזחטיךת" else "ROW_END"
            val lines = (0 until 15).map { rowLabel(it).padEnd(159, if (rtlText) 'מ' else 'x') }
            val document = MarkdownDocument.parse(block(false, lines + shortLabel) + "\n\n" + "AFTER ".repeat(80))
            withReader(document, rowLabel(13), deadline, rtl = true) { h ->
                h.await("mixed-width RTL UI fragments") { h.probe(rowLabel(13)) != null && h.probe(shortLabel) != null }
                h.onMain {
                    val scroll = h.probe(rowLabel(13))!!.scroller
                    val maximum = scroll.getChildAt(0).width - scroll.width
                    assertTrue(maximum > 100)
                    scroll.scrollTo(if (rtlText) maximum else 0, 0)
                }
                h.await("paragraph edges share the authored width") {
                    val wide = h.probe(rowLabel(13)); val short = h.probe(shortLabel)
                    wide != null && short != null && wide.visible() && short.visible() && abs(wide.scroll - short.scroll) <= 1 &&
                        abs((if (rtlText) wide.glyph.right else wide.glyph.left) - (if (rtlText) short.glyph.right else short.glyph.left)) <= 2
                }
                h.onMain {
                    val scroll = h.probe(shortLabel)!!.scroller
                    scroll.scrollTo((scroll.scrollX + if (rtlText) -16 else 16).coerceAtLeast(0), 0)
                }
                h.await("short fragment publishes its own source anchor") {
                    h.position.horizontalOffset in document.plainText.indexOf(shortLabel) until document.plainText.indexOf(shortLabel) + shortLabel.length
                }
                val before = h.sample(shortLabel)
                val saved = h.position
                h.reopen(saved)
                h.await("short RTL paragraph restores its edge") { h.probe(shortLabel)?.let { abs(it.glyph.left - before.glyph.left) <= 2 && abs(it.glyph.top - before.glyph.top) <= 2 } == true }
                assertEquals(saved, h.position)
                h.goTo(shortLabel)
                val beforeZoom = h.sample(shortLabel)
                h.zoom()
                h.await("short row column survives zoom") { h.probe(shortLabel)?.let { it.glyph.height() > beforeZoom.glyph.height() * 1.1 && abs(it.column - beforeZoom.column) <= 1 } == true }
            }
        }
    }

    @Test fun laterCodeAndTableLinesKeepTheirVisibleSourceColumnAcrossZoomChunks() = verifyZoom(readDown = false, reopen = false)
    @Test fun verticalReadingKeepsThePannedCodeAndTableColumnWhenZoomChangesChunks() = verifyZoom(readDown = true, reopen = false)
    @Test fun disposedCodeAndTableRestoreHashPositionUnderNewIdentity() = verifyZoom(readDown = false, reopen = true)

    private fun verifyZoom(readDown: Boolean, reopen: Boolean) {
        val deadline = deadline()
        for (table in listOf(false, true)) {
            val document = document(table, 35)
            withReader(document, "ROW_08", deadline) { h ->
                var marker = "TARGET_08"
                h.panTo(marker)
                val horizontal = h.position
                if (readDown) {
                    val before = h.sample(marker)
                    marker = "TARGET_14"
                    h.goTo(marker)
                    h.await("vertical reading retains the shared column") { h.probe(marker)?.let { it.visible() && abs(it.scroll - before.scroll) <= 1 } == true }
                    assertEquals(horizontal.horizontalOffset, h.position.horizontalOffset)
                }
                val before = h.sample(marker)
                h.zoom()
                h.await("new zoom chunks retain source column") { h.probe(marker)?.let {
                    h.position.zoom == 1.25f && it.visible() && it.glyph.height() > before.glyph.height() * 1.1 && abs(it.column - before.column) <= 1
                } == true }
                val after = h.sample(marker)
                assertNotEquals("Fixture must replace the visible chunk", before.chunkStart, after.chunkStart)
                if (reopen) {
                    val saved = h.position
                    val restored = persistedAlias(document, saved)
                    assertEquals(saved, restored)
                    h.reopen(restored)
                    h.await("hash alias restores column and line") { h.probe(marker)?.let {
                        it.visible() && abs(it.column - after.column) <= 1 && abs(it.glyph.top - after.glyph.top) <= 2 && it.glyph.height() == after.glyph.height()
                    } == true }
                    assertEquals(restored, h.position)
                }
            }
        }
    }

    @Test fun shortCodeAndTablePublishPanAfterEqualChunkZoom() = verifyShort(plainText = false)
    @Test fun plainTextZoomPreservesCodeAndTableColumnWhenReturningToNormal() = verifyShort(plainText = true)

    private fun verifyShort(plainText: Boolean) {
        val deadline = deadline()
        for (table in listOf(false, true)) {
            val document = document(table, 1)
            assertTrue(document.plainText.length < 600)
            assertEquals(readerTextChunks(document.plainText, document, 2400), readerTextChunks(document.plainText, document, 600))
            withReader(document, "ROW_00", deadline, height = 220) { h ->
                if (!plainText) h.zoom()
                h.panTo("TARGET_00")
                val before = h.sample("TARGET_00")
                val saved = h.position
                assertTrue(saved.horizontalOffset >= 0)
                if (plainText) {
                    h.mode(plain = true)
                    h.await("wrapped plain text") { h.text("TARGET_00")?.let { (it.layout?.lineCount ?: 0) > 2 } == true }
                    h.onMain { h.view.scrollBy(0, 50); h.view.captureViewport() }
                    h.await("plain text publishes vertical reading") { h.position.offset != saved.offset || h.position.fraction != saved.fraction }
                    assertEquals(saved.horizontalOffset, h.position.horizontalOffset)
                    assertEquals(saved.horizontalFraction, h.position.horizontalFraction, .0001f)
                    h.zoom()
                    assertEquals(saved.horizontalOffset, h.position.horizontalOffset)
                    assertEquals(saved.horizontalFraction, h.position.horizontalFraction, .0001f)
                    h.mode(plain = false)
                    h.await("Markdown resumes the independent column") { h.probe("TARGET_00")?.let {
                        it.visible() && it.scroll > 100 && it.glyph.height() > before.glyph.height() * 1.1 && abs(it.column - before.column) <= 1
                    } == true }
                } else {
                    h.reopen(saved)
                    h.await("equal chunks retain the newly published pan") { h.probe("TARGET_00")?.let {
                        it.visible() && abs(it.column - before.column) <= 1 && it.glyph.height() == before.glyph.height()
                    } == true }
                    assertEquals(saved.horizontalOffset, h.position.horizontalOffset)
                    assertEquals(saved.horizontalFraction, h.position.horizontalFraction, .0001f)
                }
            }
        }
    }

    @Test fun proseZoomAndReopeningRestoreAnEvictedMarkdownColumnInAnotherFragment() {
        val deadline = deadline()
        for (table in listOf(false, true)) {
            val document = document(table, 90, extra = "PROSE_ANCHOR " + "reading ".repeat(160) + "\n\nFOLLOWING " + "ordinary ".repeat(160))
            withReader(document, "ROW_20", deadline) { h ->
                h.panTo("TARGET_20")
                val before = h.sample("TARGET_20")
                val columnWithinRow = before.column - document.plainText.indexOf("ROW_20")
                val savedColumn = h.position
                h.goTo("PROSE_ANCHOR")
                h.await("ordinary prose owns vertical anchor") { h.position.offset >= document.plainText.indexOf("PROSE_ANCHOR") && h.probe("TARGET_20") == null }
                val prose = h.position
                assertEquals(savedColumn.horizontalOffset, prose.horizontalOffset)
                h.zoom()
                val zoomed = h.position
                assertEquals(prose.offset, zoomed.offset)
                assertEquals(prose.fraction, zoomed.fraction, .0001f)
                assertEquals(savedColumn.horizontalOffset, zoomed.horizontalOffset)
                assertEquals(savedColumn.horizontalFraction, zoomed.horizontalFraction, .0001f)
                h.onMain { assertNull(h.probe("TARGET_20")) }
                for (reopen in listOf(false, true)) {
                    if (reopen) {
                        h.reopen(zoomed)
                        h.await("reopened prose anchor") { h.text("PROSE_ANCHOR") != null && h.probe("TARGET_20") == null }
                        assertEquals(zoomed, h.position)
                    }
                    h.goTo("TARGET_80")
                    h.await("remote fragment restores independently saved column") { h.probe("TARGET_80")?.let {
                        it.visible() && it.scroll > 100 && abs(it.column - document.plainText.indexOf("ROW_80") - columnWithinRow) <= 1
                    } == true }
                    h.onMain { assertNull("Remote anchor row remains evicted", h.probe("TARGET_20")) }
                }
            }
        }
    }

    private fun label(index: Int) = index.toString().padStart(2, '0')
    private fun block(table: Boolean, lines: List<String>) = if (table)
        "| Heading | Value |\n| --- | --- |\n" + lines.joinToString("\n") { "| $it | end |" }
        else "```\n" + lines.joinToString("\n") + "\n```"
    private fun document(table: Boolean, rows: Int, extra: String = "") = MarkdownDocument.parse(block(table,
        (0 until rows).map { "ROW_${label(it)} " + "wide ".repeat(16) + "TARGET_${label(it)}" + " tail".repeat(12) }) +
        if (extra.isEmpty()) "" else "\n\n$extra")

    private fun persistedAlias(document: MarkdownDocument, saved: TextPosition): TextPosition {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = "native-markdown-position-${UUID.randomUUID()}.db"
        val bytes = document.plainText.toByteArray(Charsets.UTF_8)
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        try {
            DocumentStore(context, database).use { store ->
                store.open(hash, DocumentMetadata("Original.md", "text/markdown", bytes.size.toLong(), "content://owned-markdown/original"))
                assertTrue(store.saveState(hash, DocumentState(textPosition = saved, mode = DocumentViewMode.TEXT)))
            }
            return DocumentStore(context, database).use { store ->
                val restored = store.open(hash, DocumentMetadata("Alias.md", "text/markdown", bytes.size.toLong(), "content://owned-markdown/alias"),
                    DocumentState(textPosition = TextPosition(), mode = DocumentViewMode.PAGES))
                assertEquals(1L, store.count())
                assertEquals("content://owned-markdown/alias", restored.metadata.sourceUri)
                assertEquals(DocumentViewMode.TEXT, restored.state.mode)
                restored.state.textPosition
            }
        } finally { context.deleteDatabase(database) }
    }

    private fun deadline(): Long {
        val supplied = InstrumentationRegistry.getArguments().getString("alldocDeadlineElapsedMs")?.let { requireNotNull(it.toLongOrNull()) }
        return supplied ?: Long.MAX_VALUE
    }

    private fun withReader(document: MarkdownDocument, initial: String, deadline: Long, rtl: Boolean = false,
        height: Int = 420, action: (Harness) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        launchReaderTestActivity().use { scenario ->
            val h = Harness(scenario, scope, document, deadline, rtl, height)
            try {
                h.onMain { h.mount(TextPosition(document.plainText.indexOf(initial).also { assertTrue(it >= 0) })) }
                action(h)
                h.checkDeadline()
            } finally {
                scenario.onActivity { if (h.mounted) h.view.dispose() }
                scope.cancel()
            }
        }
    }

    private data class Probe(val scroller: HorizontalScrollView, val scroll: Int, val glyph: Rect, val clip: Rect,
        val column: Int, val chunkStart: Int) {
        fun visible() = glyph.left >= clip.left - 2 && glyph.right <= clip.right + 2 && glyph.top >= clip.top - 2 && glyph.bottom <= clip.bottom + 2
    }

    private class Harness(val scenario: ActivityScenario<ReaderTestActivity>, val scope: CoroutineScope,
        val document: MarkdownDocument, val deadline: Long, val rtl: Boolean, val height: Int) {
        lateinit var view: NativeReaderTextView
        private lateinit var host: FrameLayout
        private var key = 1L
        private var plain = false
        // All splitting is prepared on the test worker, outside Activity callbacks.
        private val preparedChunks = listOf(false, true).flatMap { asPlain ->
            listOf(1f, 1.25f).map { zoom -> (asPlain to zoom) to readerTextChunks(document.plainText,
                if (asPlain) null else document, (2400f / (zoom * zoom)).toInt().coerceIn(8, 2400)) }
        }.toMap()
        var position = TextPosition()
        val mounted get() = ::view.isInitialized
        fun checkDeadline() = assertTrue("Native Markdown case exceeded its shared deadline", SystemClock.elapsedRealtime() < deadline)
        fun onMain(block: (ReaderTestActivity) -> Unit) {
            checkDeadline(); scenario.onActivity { block(it) }; checkDeadline()
        }
        fun mount(saved: TextPosition) {
            position = saved
            view = NativeReaderTextView(scenarioActivity(), scope, NativeReaderTextCallbacks(
                onPosition = { _, value -> position = value }, onScrollEnd = {}, onLink = { _, _ -> }, onSearchResult = { _, _, _ -> },
            ))
            host = FrameLayout(view.context)
            host.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            view.layoutDirection = host.layoutDirection
            host.addView(view, FrameLayout.LayoutParams(500, height))
            scenarioActivity().setContentView(host)
            bind()
        }
        private var activity: ReaderTestActivity? = null
        private fun scenarioActivity(): ReaderTestActivity = requireNotNull(activity)
        init { scenario.onActivity { activity = it } }
        private fun bind() = view.bind(NativeReaderTextState(key, document.plainText, if (plain) null else document, false,
            position, Color.BLACK, Color.WHITE, "", true))
        fun mode(plain: Boolean) { onMain { this.plain = plain; bind() }; await("reader mode preparation") { view.adapter?.itemCount?.let { it > 0 } == true && !view.isLayoutRequested } }
        fun reopen(saved: TextPosition) { onMain { view.dispose(); key++; mount(saved) } }
        fun await(label: String, condition: () -> Boolean) {
            val conditionEnd = minOf(SystemClock.elapsedRealtime() + 10_000L, deadline)
            while (true) {
                assertTrue("Timed out waiting for $label", SystemClock.elapsedRealtime() < conditionEnd)
                var ready = false
                onMain { ready = condition() }
                assertTrue("Timed out waiting for $label", SystemClock.elapsedRealtime() < conditionEnd)
                if (ready) return
                checkDeadline(); SystemClock.sleep(20)
            }
        }
        private fun chunks() = requireNotNull(preparedChunks[plain to if (position.zoom > 1.249f) 1.25f else 1f])
        fun text(marker: String): TextView? = descendants(view).filterIsInstance<TextView>().firstOrNull { it.isShown && marker in it.text }
        fun probe(marker: String): Probe? {
            val row = text(marker) ?: return null
            val layout = row.layout ?: return null
            var parent: View? = row.parent as? View
            while (parent != null && parent !is HorizontalScrollView) parent = parent.parent as? View
            val scroll = parent as? HorizontalScrollView ?: return null
            if (scroll.width <= 0 || row.isLayoutRequested) return null
            val local = row.text.indexOf(marker)
            val line = layout.getLineForOffset(local)
            val location = IntArray(2).also(row::getLocationOnScreen)
            val first = layout.getPrimaryHorizontal(local)
            val next = layout.getPrimaryHorizontal((local + 1).coerceAtMost(row.text.length))
            val glyph = Rect(location[0] + row.totalPaddingLeft + minOf(first, next).toInt(),
                location[1] + row.totalPaddingTop + layout.getLineTop(line),
                location[0] + row.totalPaddingLeft + maxOf(first, next).toInt(),
                location[1] + row.totalPaddingTop + layout.getLineBottom(line))
            val clip = Rect()
            if (!scroll.getGlobalVisibleRect(clip)) return null
            val edge = layout.getOffsetForHorizontal(line, (scroll.scrollX - row.paddingLeft).toFloat())
            val column = document.plainText.indexOf(marker) + edge - local
            val index = view.findContainingViewHolder(row)?.bindingAdapterPosition ?: return null
            val chunk = chunks().getOrNull(index) ?: return null
            if (chunk.block?.kind == MarkdownKind.TABLE && (row.text as? Spanned)?.getSpans(0, row.text.length, ReplacementSpan::class.java).isNullOrEmpty()) return null
            val start = chunk.start
            return Probe(scroll, scroll.scrollX, glyph, clip, column, start)
        }
        fun sample(marker: String): Probe {
            var found: Probe? = null
            onMain { found = probe(marker) }
            return requireNotNull(found) { "No mounted Markdown probe for $marker" }
        }
        fun panTo(marker: String) {
            await("measured target $marker") { probe(marker)?.let { it.scroller.getChildAt(0).width > it.scroller.width + 100 } == true }
            onMain {
                val p = requireNotNull(probe(marker))
                val delta = p.glyph.left - p.clip.left - p.clip.width() * .4f
                assertTrue("Fixture requires a distant authored column", delta > 100)
                p.scroller.scrollTo(p.scroll + delta.toInt(), 0)
            }
            await("published horizontal glyph anchor") { position.horizontalOffset >= 0 && probe(marker)?.let { it.visible() && it.scroll > 100 } == true }
        }
        fun goTo(marker: String) {
            val offset = document.plainText.indexOf(marker).also { assertTrue(it >= 0) }
            onMain {
                val starts = chunks().map { it.start }.toIntArray()
                val index = chunkIndex(starts, offset)
                (view.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(index, 0)
            }
            await("mounted row $marker") {
                val row = text(marker)
                row?.layout != null && !view.isLayoutRequested &&
                    (row.parent !is HorizontalScrollView || probe(marker) != null)
            }
            onMain {
                val row = requireNotNull(text(marker)); val layout = requireNotNull(row.layout)
                val line = layout.getLineForOffset(row.text.indexOf(marker))
                val location = IntArray(2).also(row::getLocationOnScreen)
                val viewport = IntArray(2).also(view::getLocationOnScreen)
                view.scrollBy(0, location[1] + row.totalPaddingTop + layout.getLineTop(line) - viewport[1] - view.paddingTop)
                view.captureViewport()
            }
            await("vertical anchor $marker") { text(marker)?.let { row ->
                val visible = Rect(); row.getGlobalVisibleRect(visible) && visible.height() > 0
            } == true }
        }
        fun zoom() {
            val target = position.zoom * 1.25f
            onMain {
                val action = view.createAccessibilityNodeInfo().actionList.first { it.label == "Zoom in" }
                assertTrue(view.performAccessibilityAction(action.id, null))
            }
            await("settled native zoom") {
                abs(position.zoom - target) < .0001f && !view.isLayoutRequested &&
                    descendants(view).filterIsInstance<TextView>().any { row ->
                        val index = view.findContainingViewHolder(row)?.bindingAdapterPosition
                        val chunk = index?.let { chunks().getOrNull(it) }
                        val sizeSp = when (chunk?.block?.kind) {
                            MarkdownKind.CODE, MarkdownKind.TABLE -> 14f
                            else -> 16f
                        }
                        val expectedSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,
                            sizeSp * target, row.resources.displayMetrics)
                        chunk != null && row.text.isNotEmpty() && !row.isLayoutRequested &&
                            abs(row.textSize - expectedSize) < .1f
                    }
            }
        }
        companion object {
            private fun descendants(view: View): List<View> = buildList {
                add(view)
                if (view is ViewGroup) for (index in 0 until view.childCount) addAll(descendants(view.getChildAt(index)))
            }
        }
    }
}
