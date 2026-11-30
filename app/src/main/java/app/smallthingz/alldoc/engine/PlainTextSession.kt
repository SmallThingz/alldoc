package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Typeface
import android.os.CancellationSignal
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextDirectionHeuristics
import app.smallthingz.alldoc.core.TexSource
import app.smallthingz.alldoc.pdf.PageSize
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.PaperTexture
import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.io.IOException
import java.io.Writer
import java.util.concurrent.atomic.AtomicBoolean

/** Complete text stays on disk; only two bounded page layouts remain resident. */
internal class PlainTextSession private constructor(
    name: String,
    private val directory: File,
    private val store: WindowedTextStore,
    private val pages: PlainTextIndex,
    private val directions: PlainTextBidi,
    texSource: Boolean,
) : DocumentSession {
    private class Page(val paint: TextPaint, val layout: StaticLayout, val height: Int,
        val canonical: String, val sourceOffsets: IntArray, val sourceStart: Long)
    private class Search(val index: TextSearchIndex)
    private val closed = AtomicBoolean(false)
    private val layoutLock = Any()
    private val searchLock = Any()
    private val layouts = LinkedHashMap<Int, Page>(2, .75f, true)
    private var search: Search? = null
    // A deletion error remains owned and retryable; it must not become an untracked file.
    private var pendingSearchCleanup: TextSearchIndex? = null

    override val supportsPageRegions = true
    override val rendersPageAppearanceDirectly = true
    override val info = if (texSource) DocumentInfo(name, TexSource.MIME, TexSource.FORMAT, pages.pageCount,
        true, TexSource.SOURCE_FIDELITY, listOf(TexSource.SOURCE_WARNING), supportsPageSearch = true, windowedText = true)
    else DocumentInfo(name, "text/plain", "TEXT", pages.pageCount, true, "COMPLETE_TEXT",
        supportsPageSearch = true, windowedText = true)

    override fun pageCount(signal: CancellationSignal): Int { ready(signal); return pages.pageCount }
    override fun pageAspect(index: Int, signal: CancellationSignal): Float = synchronized(layoutLock) {
        page(index, signal).height.toFloat() / PAGE_WIDTH
    }
    override fun rasterRegions(index: Int, signal: CancellationSignal): List<RasterRegion> {
        ready(signal); require(index in 0 until pages.pageCount) { "Invalid page" }
        return emptyList()
    }
    override fun pageText(index: Int, signal: CancellationSignal): PageText = synchronized(layoutLock) {
        val page = page(index, signal)
        val measured = staticLayoutPageText(page.layout, PAGE_WIDTH, page.height, MARGIN, 0, page.layout.height, signal)
        fun canonicalBoxes(boxes: List<TextBox>): List<TextBox> = boxes.mapNotNull { box ->
            val start = page.sourceOffsets[box.start]
            val end = page.sourceOffsets[box.end]
            if (start == end) null else box.copy(start = start, end = end)
        }
        val retained = page.sourceOffsets[measured.text.length]
        PageText(page.canonical.substring(0, retained), canonicalBoxes(measured.boxes),
            measured.complete && retained == page.canonical.length, canonicalBoxes(measured.glyphs),
            sourceStart = page.sourceStart)
    }

    override fun text(signal: CancellationSignal): String {
        ready(signal)
        throw UnsupportedOperationException("This complete text document requires streamed text output.")
    }
    override fun json(signal: CancellationSignal): String {
        ready(signal)
        throw UnsupportedOperationException("This complete text document requires streamed JSON output.")
    }
    override fun writeText(writer: Writer, signal: CancellationSignal) {
        ready(signal)
        store.writeText(writer) { ready(signal) }
        ready(signal)
    }
    override fun writeJson(writer: Writer, signal: CancellationSignal) {
        ready(signal)
        val metadata = org.json.JSONObject().put("version", 1).put("format", info.format)
            .put("fidelity", info.fidelity).put("truncated", false).put("warnings", org.json.JSONArray(info.warnings))
        writer.write(metadata.toString().dropLast(1))
        writer.write(",\"sections\":[{\"title\":\"\",\"kind\":\"document\",\"blocks\":[{\"kind\":\"text\",\"text\":\"")
        store.writeText(JsonTextWriter(writer, signal) { ready(signal) }) { ready(signal) }
        writer.write("\"}]}]}")
        ready(signal)
    }

    /** Query construction does not hold the layout lock or block visible page rendering. */
    override fun findText(query: String, ordinal: Long, signal: CancellationSignal): DocumentTextSearchResult =
        synchronized(searchLock) {
            ready(signal)
            require(query.length <= 256) { "Search is limited to 256 characters." }
            if (query.isEmpty()) return@synchronized DocumentTextSearchResult(0, 0, null)
            pendingSearchCleanup?.let { it.close(); pendingSearchCleanup = null }
            var current = search
            if (current?.index?.matchesQuery(query) != true) {
                val prepared = TextSearchIndex.create(store, query, directory) { ready(signal) }
                try { ready(signal) }
                catch (failure: Throwable) {
                    try { prepared.close() } catch (cleanup: Throwable) {
                        // Keep ownership when a cancelled preparation cannot yet delete its file.
                        pendingSearchCleanup = prepared
                        failure.addSuppressed(cleanup)
                    }
                    throw failure
                }
                val next = Search(prepared)
                search = next
                current?.index?.let { old ->
                    pendingSearchCleanup = old
                    old.close()
                    pendingSearchCleanup = null
                }
                current = next
            }
            val index = requireNotNull(current).index
            val count = index.totalCount
            if (count == 0L) return@synchronized DocumentTextSearchResult(0, 0, null)
            val selectedOrdinal = Math.floorMod(ordinal, count)
            val match = index.matchAt(selectedOrdinal) { ready(signal) }
            val firstPage = pages.pageAt(match.start) { ready(signal) }
            val lastPage = pages.pageAt(match.end - 1L) { ready(signal) }
            var firstFragment: DocumentTextMatch? = null
            var visibleFragment: DocumentTextMatch? = null
            for (page in firstPage..lastPage) {
                ready(signal)
                val range = pages.pageRange(page) { ready(signal) }
                val start = (maxOf(match.start, range.start) - range.start).toInt()
                val end = (minOf(match.end, range.end) - range.start).toInt()
                if (start >= end) continue
                val fragment = DocumentTextMatch(page, start, end, match.start, match.end)
                if (firstFragment == null) firstFragment = fragment
                val geometry = pageText(page, signal)
                if ((geometry.glyphs.asSequence() + geometry.boxes.asSequence()).any { it.start < end && it.end > start }) {
                    visibleFragment = fragment
                    break
                }
            }
            ready(signal)
            DocumentTextSearchResult(count, selectedOrdinal, checkNotNull(visibleFragment ?: firstFragment))
        }

    override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
        synchronized(layoutLock) {
            require(width in 1..PageSize.MAX_WIDTH) { "Invalid preview width" }
            val page = page(index, signal)
            val size = PageSize.fit(PAGE_WIDTH, page.height, width)
            render(page, size.width, size.height, null, settings, signal)
        }

    override fun renderRegion(index: Int, region: PageRegion, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
        synchronized(layoutLock) { render(page(index, signal), region.width, region.height, region, settings, signal) }

    override fun themePage(index: Int, bitmap: Bitmap, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
        synchronized(layoutLock) {
            var output: Bitmap? = null
            try {
                val page = page(index, signal)
                if (settings.mode == ReadingMode.ORIGINAL) return@synchronized bitmap
                require(bitmap.config != Bitmap.Config.HARDWARE) { "Text theming needs a software bitmap" }
                val target = if (bitmap.isMutable && bitmap.config == Bitmap.Config.ARGB_8888) bitmap else
                    requireNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, true))
                output = target
                drawInto(target, page, null, settings, signal)
                if (target !== bitmap) bitmap.recycle()
                output = null
                target
            } catch (failure: Throwable) {
                output?.takeIf { it !== bitmap }?.recycle()
                if (!bitmap.isRecycled) bitmap.recycle()
                throw failure
            }
        }

    /** Never clips to an estimated line count: shaping determines the complete logical height. */
    private fun page(index: Int, signal: CancellationSignal): Page {
        ready(signal)
        layouts[index]?.let { return it }
        val range = pages.pageRange(index) { ready(signal) }
        val text = store.readRange(range.start, range.end) { ready(signal) }
        val prepared = directions.prepare(index, range.start, text) { ready(signal) }
        val paint = TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 20f
            typeface = Typeface.MONOSPACE
        }
        val layout = StaticLayout.Builder.obtain(prepared.text, 0, prepared.text.length, paint, PAGE_WIDTH - 2 * MARGIN)
            .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR).setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false).setLineSpacing(4f, 1f).build()
        ready(signal)
        val value = Page(paint, layout, Math.addExact(layout.height.coerceAtLeast(1), 2 * MARGIN), text, prepared.sourceOffsets, range.start)
        layouts[index] = value
        while (layouts.size > 2) layouts.remove(layouts.keys.first())
        return value
    }

    private fun render(page: Page, width: Int, height: Int, region: PageRegion?, settings: ThemeSettings,
        signal: CancellationSignal): Bitmap {
        ready(signal)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try { drawInto(bitmap, page, region, settings, signal) }
        catch (failure: Throwable) { bitmap.recycle(); throw failure }
        return bitmap
    }

    private fun drawInto(bitmap: Bitmap, page: Page, region: PageRegion?, settings: ThemeSettings,
        signal: CancellationSignal) {
        ready(signal)
        val colors = DocumentColors.palette(settings)
        bitmap.eraseColor(colors.background)
        page.paint.color = colors.foreground
        val canvas = Canvas(bitmap)
        PaperTexture.background(canvas, bitmap.width, bitmap.height, settings,
            originX = (region?.left ?: 0f) * PAGE_WIDTH,
            originY = (region?.top ?: 0f) * page.height,
            scaleX = (region?.widthFraction ?: 1f) * PAGE_WIDTH / bitmap.width,
            scaleY = (region?.heightFraction ?: 1f) * page.height / bitmap.height)
        if (region == null) canvas.scale(bitmap.width.toFloat() / PAGE_WIDTH, bitmap.height.toFloat() / page.height)
        else {
            canvas.scale(bitmap.width / (PAGE_WIDTH * region.widthFraction), bitmap.height / (page.height * region.heightFraction))
            canvas.translate(-region.left * PAGE_WIDTH, -region.top * page.height)
        }
        canvas.clipRect(MARGIN.toFloat(), MARGIN.toFloat(), (PAGE_WIDTH - MARGIN).toFloat(), (page.height - MARGIN).toFloat())
        canvas.translate(MARGIN.toFloat(), MARGIN.toFloat())
        page.layout.draw(canvas)
        ready(signal)
    }

    private fun ready(signal: CancellationSignal) {
        signal.throwIfCanceled()
        if (closed.get()) throw IOException("Document is closed")
    }

    override fun close() {
        closed.set(true)
        var failure: Throwable? = null
        fun release(action: () -> Unit) {
            try { action() } catch (error: Throwable) {
                val previous = failure
                if (previous == null) failure = error else previous.addSuppressed(error)
            }
        }
        synchronized(searchLock) {
            release { pendingSearchCleanup?.close(); pendingSearchCleanup = null }
            release { search?.index?.close(); search = null }
        }
        synchronized(layoutLock) { layouts.clear() }
        release { directions.close() }
        release { pages.close() }
        release { store.close() }
        failure?.let { throw it }
    }

    companion object {
        private const val PAGE_WIDTH = 640
        private const val MARGIN = 32

        /** Adopts only its derived files. The engine retains ownership of the original snapshot. */
        fun open(snapshot: File, name: String, signal: CancellationSignal, timing: ReaderTiming? = null,
            texSource: Boolean = false): PlainTextSession {
            signal.throwIfCanceled()
            val directory = requireNotNull(snapshot.parentFile)
            var store: WindowedTextStore? = null
            var index: PlainTextIndex? = null
            var directions: PlainTextBidi? = null
            try {
                timing?.mark(ReaderTiming.Stage.TEXT_STARTED)
                store = WindowedTextStore.create(snapshot.inputStream(), directory, check = { signal.throwIfCanceled() })
                timing?.mark(ReaderTiming.Stage.SPOOL_READY)
                index = PlainTextIndex.create(store, directory) { signal.throwIfCanceled() }
                timing?.mark(ReaderTiming.Stage.PAGES_READY)
                directions = PlainTextBidi.create(store, index, directory) { signal.throwIfCanceled() }
                timing?.mark(ReaderTiming.Stage.BIDI_READY)
                signal.throwIfCanceled()
                return PlainTextSession(name, directory, store, index, directions, texSource)
            } catch (failure: Throwable) {
                try { directions?.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                try { index?.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                try { store?.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }
    }
}

/** Escapes one JSON string incrementally without owning or buffering the caller's writer. */
private class JsonTextWriter(private val target: Writer, private val signal: CancellationSignal,
    private val check: () -> Unit) : Writer() {
    override fun write(chars: CharArray, offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset <= chars.size - length)
        var start = offset
        for (index in offset until offset + length) {
            if ((index - offset) and 1023 == 0) { signal.throwIfCanceled(); check() }
            val char = chars[index]
            val escaped = when (char) {
                '"' -> "\\\""
                '\\' -> "\\\\"
                '\b' -> "\\b"
                '\u000c' -> "\\f"
                '\n' -> "\\n"
                '\r' -> "\\r"
                '\t' -> "\\t"
                else -> if (char < ' ') "\\u${char.code.toString(16).padStart(4, '0')}" else null
            }
            if (escaped != null) {
                if (index > start) target.write(chars, start, index - start)
                target.write(escaped)
                start = index + 1
            }
        }
        if (start < offset + length) target.write(chars, start, offset + length - start)
        check()
    }
    override fun flush() = Unit
    override fun close() = Unit
}
