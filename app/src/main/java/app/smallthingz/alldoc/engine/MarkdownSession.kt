package app.smallthingz.alldoc.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.CancellationSignal
import android.text.Layout
import android.text.Spannable
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.ReplacementSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import app.smallthingz.alldoc.core.Document
import app.smallthingz.alldoc.core.TexSource
import app.smallthingz.alldoc.fonts.DocumentFontSnapshot
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.core.MarkdownDiagram
import app.smallthingz.alldoc.core.MarkdownKind
import app.smallthingz.alldoc.core.MarkdownTableCell
import app.smallthingz.alldoc.core.MarkdownTableColumns
import app.smallthingz.alldoc.core.MarkdownTableLine
import app.smallthingz.alldoc.core.MarkdownTextProjection
import app.smallthingz.alldoc.core.forEachRoundedGap
import app.smallthingz.alldoc.core.projectMarkdownTable
import app.smallthingz.alldoc.core.isolateMarkdownCell
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.PaperTexture
import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.IOException
import android.icu.text.BreakIterator
import java.util.Locale
import kotlin.math.ceil

/** One logical document. The native reader lays out visible blocks; exports have an explicit pixel ceiling. */
internal class MarkdownSession(name: String, mime: String, document: Document, signal: CancellationSignal,
    context: Context? = null,
    private val renderDiagram: ((String, String, CancellationSignal) -> DiagramGraphic)? = null,
    fonts: DocumentFontSnapshot? = null,
    preparedDiagramFonts: DiagramFontPlan? = null,
) : DocumentSession, NativeDiagramSessionOwner {
    private val flow = requireNotNull(document.markdown)
    private var closed = false
    private var cached: StaticLayout? = null
    private var cachedPaper: DiagramReaderPaper? = null
    private val diagramBitmaps = ArrayList<Bitmap>()
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 20f; typeface = Typeface.DEFAULT }
    init { signal.throwIfCanceled() }
    override val info = DocumentInfo(name, mime, document.format, 1, flow.plainText.isNotEmpty(), document.fidelity,
        flow.warnings, reflowable = true, continuous = true)
    private val nativeDiagrams = if (renderDiagram == null && context != null) {
        val requiresPlan = flow.usesDiagramFonts
        NativeDiagramRenderSession(context, fonts.takeIf { requiresPlan },
            preparedPlan = preparedDiagramFonts.takeIf { requiresPlan }, requiresFontPlan = requiresPlan)
    } else null
    override val nativeDiagramSession get() = nativeDiagrams

    @Synchronized override fun markdown(signal: CancellationSignal): MarkdownDocument { ready(signal); return flow }
    @Synchronized override fun bodyText(signal: CancellationSignal): String { ready(signal); return flow.plainText }
    @Synchronized override fun text(signal: CancellationSignal): String { ready(signal); return flow.exportText() }
    @Synchronized override fun json(signal: CancellationSignal): String {
        ready(signal); return flow.toJson(info.format, info.fidelity)
    }
    @Synchronized override fun pageCount(signal: CancellationSignal): Int { ready(signal); return 1 }
    @Synchronized override fun rasterRegions(index: Int, signal: CancellationSignal): List<RasterRegion> {
        ready(signal); require(index == 0) { "Invalid Markdown document page" }
        return emptyList()
    }
    @Synchronized override fun pageAspect(index: Int, signal: CancellationSignal): Float {
        ready(signal); require(index == 0) { "Invalid Markdown document page" }
        return (layout(signal).height + 2 * MARGIN).toFloat() / WIDTH
    }
    private fun layout(signal: CancellationSignal, appearance: ThemeSettings? = null): StaticLayout {
        ready(signal)
        val paper = if (renderDiagram == null) DiagramReaderPaper.from(appearance) else null
        cached?.takeIf { cachedPaper == paper }?.let { return it }
        cached = null; cachedPaper = null
        recycleDiagrams()
        val article = flow.texArticleBody
        val styled = SpannableString(flow.plainText.ifEmpty { " " })
        fun span(value: Any, start: Int, end: Int) {
            if (end > start) styled.setSpan(value, start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        var leadingEnd = -1
        for ((index, block) in flow.blocks.withIndex()) {
            ready(signal)
            val start = block.start; val end = start + block.content.text.length
            when (block.kind) {
                MarkdownKind.HEADING -> {
                    span(StyleSpan(Typeface.BOLD), start, end)
                    span(RelativeSizeSpan(when (block.level) { 1 -> 1.8f; 2 -> 1.5f; else -> 1.2f }), start, end)
                }
                MarkdownKind.CODE, MarkdownKind.TABLE -> if (article == null || block.mathFenceClosed == true)
                    span(TypefaceSpan("monospace"), start, end)
                else -> Unit
            }
            if ((block.kind == MarkdownKind.QUOTE || block.kind == MarkdownKind.LIST_ITEM) && start >= leadingEnd) {
                // Parser chunks share one paragraph: Android sums all leading spans in that paragraph.
                var until = end
                var next = index + 1
                while (next < flow.blocks.size) {
                    ready(signal)
                    val continuation = flow.blocks[next]
                    if (continuation.start != until || continuation.kind != block.kind || continuation.level != block.level ||
                        (block.kind == MarkdownKind.LIST_ITEM && continuation.marker.isNotEmpty())) break
                    until += continuation.content.text.length
                    next++
                }
                leadingEnd = until
                val margin = if (block.kind == MarkdownKind.QUOTE) LeadingMarginSpan.Standard(20)
                    else MarkerSpan(block.marker, block.level, maxOf(28, ceil(paint.measureText(block.markerContext)).toInt() + 10))
                span(margin, start, until)
            }
            for (cell in block.tableCells) if (cell.header) span(StyleSpan(Typeface.BOLD), cell.start, cell.end)
            for (style in block.content.spans) {
                val from = start + style.start; val to = start + style.end
                if (style.bold || style.italic) span(StyleSpan((if (style.bold) Typeface.BOLD else 0) or
                    (if (style.italic) Typeface.ITALIC else 0)), from, to)
                if (style.strike) span(StrikethroughSpan(), from, to)
                if (style.code) span(TypefaceSpan("monospace"), from, to)
                if (style.link != null) span(UnderlineSpan(), from, to)
            }
        }
        val diagrams = flow.diagrams()
        if (diagrams.size > MAX_DIAGRAMS) throw MarkdownDiagramImageLimitException()
        for ((ordinal, diagram) in diagrams.withIndex()) {
            val flags = if (diagram.start == diagram.end) Spanned.SPAN_MARK_MARK else Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            styled.setSpan(DiagramMarker(diagram, ordinal), diagram.start, diagram.end, flags)
        }
        try {
            // Equation markers use canonical source offsets. Slicing the spanned body moves them
            // to display coordinates before each equation replaces its own marked range.
            val body = if (article != null) styled.subSequence(article.first, article.last + 1) else tableDisplay(styled, signal)
            val displayed = diagramDisplay(body, signal, appearance)
            val result = StaticLayout.Builder.obtain(displayed, 0, displayed.length, paint, WIDTH - 2 * MARGIN)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false).setLineSpacing(4f, 1f).build()
            ready(signal)
            cached = result; cachedPaper = paper
            return result
        } catch (failure: Throwable) {
            recycleDiagrams()
            throw failure
        }
    }

    /** Replace only the raster projection. A multiline ReplacementSpan cannot safely span source newlines. */
    private fun diagramDisplay(text: CharSequence, signal: CancellationSignal, appearance: ThemeSettings?): CharSequence {
        if (text !is Spanned) return text
        val markers = text.getSpans(0, text.length, DiagramMarker::class.java)
        if (markers.isEmpty()) return text
        val displayed = SpannableStringBuilder(text)
        var pixels = 0L
        for (marker in markers.sortedWith(compareByDescending<DiagramMarker> { text.getSpanStart(it) }.thenByDescending { it.ordinal })) {
            ready(signal)
            val diagram = marker.diagram
            val math = diagram.engine == "math"
            val unavailable = when {
                !diagram.complete -> if (math) "The math expression is incomplete." else "The diagram is incomplete in the retained document excerpt."
                diagram.renderSource.isEmpty() -> if (math) "The math expression is empty." else "The diagram source is empty."
                else -> null
            }
            if (unavailable != null) {
                diagramFailure(displayed, marker, unavailable)
                continue
            }
            val graphic = try {
                renderDiagram?.invoke(diagram.renderSource, diagram.engine, signal)
                    ?: (nativeDiagrams ?: throw IOException("Diagram rendering is unavailable in this document session."))
                        .render(diagram.renderSource, diagram.engine, signal, readerPaper = DiagramReaderPaper.from(appearance))
            }
            catch (failure: DiagramSourceException) {
                ready(signal)
                diagramFailure(displayed, marker, failure.message ?: if (math) "Invalid math expression." else "Invalid diagram source.")
                continue
            } catch (failure: IOException) {
                if (!math || failure is java.io.InterruptedIOException) throw failure
                ready(signal)
                diagramFailure(displayed, marker, "The native math renderer could not render this expression.")
                continue
            }
            val bitmap = try {
                graphic.use {
                    if (!it.width.isFinite() || !it.height.isFinite() || it.width <= 0 || it.height <= 0)
                        throw IOException("The diagram has invalid dimensions.")
                    val width = if (math) ceil(it.width).toInt().coerceIn(1, TABLE_WIDTH) else TABLE_WIDTH
                    val height = ceil(width.toDouble() * it.height / it.width).toLong().coerceAtLeast(1)
                    if (height > 8192 || pixels + width.toLong() * height > 8_000_000L)
                        throw MarkdownDiagramImageLimitException()
                    val rendered = it.raster(width, signal, appearance)
                    try { diagramBitmaps += rendered; pixels += width.toLong() * height; rendered }
                    catch (failure: Throwable) { rendered.recycle(); throw failure }
                }
            } catch (failure: IOException) {
                if (info.format != TexSource.FORMAT || failure is java.io.InterruptedIOException) throw failure
                ready(signal)
                diagramFailure(displayed, marker, "The equation image could not be produced.")
                continue
            }
            ready(signal)
            val start = displayed.getSpanStart(marker)
            val end = displayed.getSpanEnd(marker)
            displayed.removeSpan(marker)
            displayed.replace(start, end, "\ufffc")
            displayed.setSpan(PageBitmapSpan(bitmap), start, start + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return displayed
    }

    private fun diagramFailure(displayed: SpannableStringBuilder, marker: DiagramMarker, reason: String) {
        val start = displayed.getSpanStart(marker)
        val end = displayed.getSpanEnd(marker)
        val caption = "[${marker.diagram.displayName} unavailable: $reason]"
        val replacement = SpannableStringBuilder(caption).apply {
            setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (marker.diagram.source.isNotEmpty()) {
                append('\n')
                val sourceStart = length
                append(marker.diagram.source)
                setSpan(TypefaceSpan("monospace"), sourceStart, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        displayed.removeSpan(marker)
        displayed.replace(start, end, replacement)
    }

    private class DiagramMarker(val diagram: MarkdownDiagram, val ordinal: Int)
    private fun recycleDiagrams() { diagramBitmaps.forEach { it.recycle() }; diagramBitmaps.clear() }

    /** Keep source exports canonical; only the raster layout receives measured table positioning. */
    private fun tableDisplay(styled: SpannableString, signal: CancellationSignal): CharSequence {
        val tables = flow.blocks.filter { it.kind == MarkdownKind.TABLE && it.tableCells.isNotEmpty() }
        if (tables.isEmpty()) return styled
        val columns = HashMap<Int, MarkdownTableColumns>()
        var work = styled.getSpans(0, styled.length, Any::class.java).size
        for ((group, blocks) in tables.groupBy { it.horizontalGroupStart }) {
            ready(signal)
            // A cell can straddle parser chunks. Measure its complete retained canonical range once.
            val cells = LinkedHashMap<Pair<Int, Int>, MarkdownTableCell>()
            for (block in blocks) for (cell in block.tableCells) {
                ready(signal)
                if (++work > TABLE_WORK_LIMIT) throw MarkdownTableImageLimitException()
                val key = cell.row to cell.column
                val previous = cells[key]
                cells[key] = if (previous == null) cell else previous.copy(
                    start = minOf(previous.start, cell.start), end = maxOf(previous.end, cell.end))
            }
            val count = (cells.values.maxOfOrNull { it.column } ?: 0) + 1
            val preferred = FloatArray(count)
            for (cell in cells.values) {
                ready(signal)
                preferred[cell.column] = maxOf(preferred[cell.column], tableAdvance(styled, cell.start, cell.end))
            }
            val gap = if (count == 1) 0 else minOf(ceil(paint.measureText("  ")).toInt(),
                ((TABLE_WIDTH - count * 20) / (count - 1)).coerceAtLeast(0))
            columns[group] = MarkdownTableColumns.allocate(preferred, TABLE_WIDTH, gap, 20)
        }
        val output = SpannableStringBuilder()
        var cursor = 0
        for (block in tables) {
            ready(signal)
            output.append(styled, cursor, block.start)
            // Each projected parser fragment starts with its own measured column origin.
            // A hard chunk inside a cell continues on a fresh visual line, never at the
            // previous fragment's residual x. This is display-only, like native wrapping.
            if (block.start == cursor && cursor > 0 && styled[cursor - 1] != '\n')
                output.append('\n')
            val projection = projectMarkdownTable(block.start, block.content.text, block.tableCells,
                columns.getValue(block.horizontalGroupStart), check = { ready(signal) }) { start, end, width ->
                tableLines(styled, start, end, width, signal)
            }
            if (output.length.toLong() + projection.displayText.length +
                styled.length - block.start - block.content.text.length > TABLE_TEXT_LIMIT)
                throw MarkdownTableImageLimitException()
            work += projection.gaps.size
            if (work > TABLE_WORK_LIMIT) throw MarkdownTableImageLimitException()
            val displayed = SpannableString(projection.displayText)
            val until = block.start + block.content.text.length
            for (span in styled.getSpans(block.start, until, Any::class.java)) {
                val from = maxOf(block.start, styled.getSpanStart(span))
                val to = minOf(until, styled.getSpanEnd(span))
                if (from < to) {
                    val mapped = projection.displayRange(from - block.start, to - block.start)
                    displayed.setSpan(span, mapped.first, mapped.last + 1, styled.getSpanFlags(span))
                }
            }
            projection.forEachRoundedGap { gap, width ->
                displayed.setSpan(TableGapSpan(width), gap.start, gap.end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            // A preserved authored PDI can close a generated isolate. A generated LRM is
            // the first strong character of each table paragraph, fixing source-column order
            // without changing the direction of surrounding prose.
            val directedText = StringBuilder("\u200e")
            val directedOffsets = IntArray(displayed.length + 1)
            for (index in displayed.indices) {
                directedOffsets[index] = directedText.length
                directedText.append(displayed[index])
                if (displayed[index] == '\n') directedText.append('\u200e')
            }
            directedOffsets[displayed.length] = directedText.length
            if (output.length.toLong() + directedText.length + styled.length - until > TABLE_TEXT_LIMIT)
                throw MarkdownTableImageLimitException()
            val directed = SpannableString(directedText)
            for (span in displayed.getSpans(0, displayed.length, Any::class.java)) {
                directed.setSpan(span, directedOffsets[displayed.getSpanStart(span)],
                    directedOffsets[displayed.getSpanEnd(span)], displayed.getSpanFlags(span))
            }
            output.append(directed)
            cursor = until
        }
        output.append(styled, cursor, styled.length)
        ready(signal)
        return output
    }

    private fun isolated(styled: Spanned, start: Int, end: Int): Pair<MarkdownTextProjection, SpannableString> {
        val projection = isolateMarkdownCell(start, styled.subSequence(start, end).toString())
        val displayed = SpannableString(projection.displayText)
        for (span in styled.getSpans(start, end, Any::class.java)) {
            val from = maxOf(start, styled.getSpanStart(span))
            val to = minOf(end, styled.getSpanEnd(span))
            if (from < to) {
                val mapped = projection.displayRange(from - start, to - start)
                displayed.setSpan(span, mapped.first, mapped.last + 1, styled.getSpanFlags(span))
            }
        }
        return projection to displayed
    }

    private fun tableAdvance(styled: Spanned, start: Int, end: Int): Float =
        if (start == end) 0f else Layout.getDesiredWidth(isolated(styled, start, end).second, paint)

    private fun tableLines(styled: Spanned, start: Int, end: Int, width: Int,
        signal: CancellationSignal): List<MarkdownTableLine> {
        ready(signal)
        val (projection, text) = isolated(styled, start, end)
        val measured = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setIncludePad(false)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE).build()
        val lines = ArrayList<MarkdownTableLine>()
        val boundaries = BreakIterator.getCharacterInstance(Locale.ROOT).apply {
            setText(styled.subSequence(start, end).toString())
        }
        fun appendLine(from: Int, to: Int) {
            ready(signal)
            val contentEnd = if (styled[to - 1] == '\n') to - 1 else to
            val advance = tableAdvance(styled, from, contentEnd)
            if (!advance.isFinite()) throw MarkdownTableImageLimitException()
            if (advance <= width) {
                lines += MarkdownTableLine(from, to, advance)
                return
            }
            // StaticLayout may leave trailing authored spaces past its line width. Retain and
            // wrap those units too. Balanced grapheme splits bound retry shaping to O(n log n).
            val midpoint = (from + contentEnd) / 2 - start
            var split = boundaries.preceding(midpoint) + start
            if (split <= from) split = boundaries.following(midpoint) + start
            if (split <= from || split >= contentEnd) throw MarkdownTableImageLimitException()
            appendLine(from, split)
            appendLine(split, to)
        }
        var cursor = start
        for (line in 0 until measured.lineCount) {
            ready(signal)
            var until = start + projection.sourceBoundary(measured.getLineEnd(line))
            // Do not accept a native emergency break inside an indivisible Unicode cluster.
            // Measure the complete cluster and report a finite image limit if it cannot fit.
            if (until > cursor && !boundaries.isBoundary(until - start))
                until = (start + boundaries.following(until - start)).coerceAtMost(end)
            if (until > cursor) { appendLine(cursor, until); cursor = until }
        }
        if (cursor < end) appendLine(cursor, end)
        return lines
    }

    private class TableGapSpan(private val width: Int) : ReplacementSpan() {
        override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?) = width
        override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float,
            top: Int, y: Int, bottom: Int, paint: Paint) = Unit
    }

    @Synchronized override fun renderCover(index: Int, width: Int, height: Int, signal: CancellationSignal): Bitmap {
        require(width in 1..512 && height in 1..512)
        return render(index, width, ThemeSettings(ReadingMode.ORIGINAL), signal, height)
    }

    @Synchronized override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
        render(index, width, settings, signal)

    @Synchronized override fun themePage(index: Int, bitmap: Bitmap, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
        try {
            ready(signal); require(index == 0) { "Markdown has one continuous document page" }
            if (settings.mode == ReadingMode.ORIGINAL) return bitmap
            val width = bitmap.width
            bitmap.recycle()
            return render(index, width, settings, signal)
        } catch (failure: Throwable) { if (!bitmap.isRecycled) bitmap.recycle(); throw failure }
    }

    private fun render(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal, coverHeight: Int? = null): Bitmap {
        ready(signal); require(index == 0) { "Markdown has one continuous document page" }
        require(width in 1..4096) { "Invalid preview width" }
        val layout = layout(signal, settings)
        val actualWidth = width.coerceAtMost(1600)
        val fullHeight = ceil((layout.height.toDouble() + 2 * MARGIN) * actualWidth / WIDTH).toLong().coerceAtLeast(1)
        val height = minOf(fullHeight, coverHeight?.toLong() ?: fullHeight)
        if (height > 8192 || actualWidth.toLong() * height > 8_000_000L)
            throw ContinuousPageLimitException()
        val bitmap = Bitmap.createBitmap(actualWidth, height.toInt(), Bitmap.Config.ARGB_8888)
        try {
            val palette = DocumentColors.palette(settings)
            bitmap.eraseColor(palette.background); paint.color = palette.foreground
            val canvas = Canvas(bitmap)
            PaperTexture.background(canvas, bitmap.width, bitmap.height, settings)
            val scale = actualWidth.toFloat() / WIDTH
            canvas.scale(scale, scale); canvas.translate(MARGIN.toFloat(), MARGIN.toFloat())
            layout.draw(canvas)
            ready(signal)
        } catch (failure: Throwable) { bitmap.recycle(); throw failure }
        return bitmap
    }
    private fun ready(signal: CancellationSignal) { signal.throwIfCanceled(); check(!closed) { "Document is closed" } }
    @Synchronized override fun close() {
        closed = true; cached = null
        try { recycleDiagrams() } finally { nativeDiagrams?.close() }
    }
    private class MarkerSpan(private val marker: String, private val depth: Int, private val width: Int) : LeadingMarginSpan {
        override fun getLeadingMargin(first: Boolean) = width + 16 * depth
        override fun drawLeadingMargin(canvas: Canvas, paint: Paint, x: Int, dir: Int, top: Int, baseline: Int,
            bottom: Int, text: CharSequence, start: Int, end: Int, first: Boolean, layout: Layout?) {
            if (first && marker.isNotEmpty() && text is Spanned && text.getSpanStart(this) == start) {
                val edge = (x + dir * depth * 16).toFloat()
                canvas.drawText(marker, if (dir < 0) edge - paint.measureText(marker) else edge, baseline.toFloat(), paint)
            }
        }
    }
    private companion object {
        const val WIDTH = 640
        const val MARGIN = 28
        const val TABLE_WIDTH = WIDTH - 2 * MARGIN - 1
        const val TABLE_TEXT_LIMIT = 512 * 1024
        const val TABLE_WORK_LIMIT = 32768
        const val MAX_DIAGRAMS = 32
    }
}

/** A fixed user-facing limit, distinct from provider and renderer implementation errors. */
internal class ContinuousPageLimitException : IOException(
    "This continuous document is too tall for one image or printed page. Export text or JSON instead."
)

/** Finite native table layout failure; semantic text and JSON remain available. */
internal class MarkdownTableImageLimitException : IOException(
    "This table exceeds its image layout limit. Export text or JSON instead."
)

internal class MarkdownDiagramImageLimitException : IOException(
    "This document exceeds its diagram image limit. Export text or JSON instead."
)
