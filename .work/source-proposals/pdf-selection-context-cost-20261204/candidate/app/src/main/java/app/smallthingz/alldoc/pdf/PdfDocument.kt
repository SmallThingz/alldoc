package app.smallthingz.alldoc.pdf

import app.smallthingz.alldoc.engine.validPdfPaperRoughness

import androidx.annotation.RequiresExtension
import app.smallthingz.alldoc.BuildConfig
import app.smallthingz.alldoc.engine.NativePageMatchId
import app.smallthingz.alldoc.engine.NativePageSearchResult
import app.smallthingz.alldoc.engine.PdfMarginProbe
import app.smallthingz.alldoc.engine.PdfReaderBase
import app.smallthingz.alldoc.engine.PdfReaderSource
import app.smallthingz.alldoc.engine.ReaderTiming
import app.smallthingz.alldoc.engine.measurePdfEnginePhase
import android.content.Context
import org.json.JSONObject
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Point
import android.graphics.pdf.PdfRenderer
import android.graphics.pdf.models.selection.SelectionBoundary
import android.os.Build
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.system.Os
import android.util.LruCache
import android.util.JsonWriter
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.StringWriter
import java.io.InterruptedIOException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import app.smallthingz.alldoc.engine.DocumentOutlineEntry
import app.smallthingz.alldoc.engine.DocumentNote
import app.smallthingz.alldoc.engine.DocumentNotes
import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextScope
import app.smallthingz.alldoc.engine.PageTextSelection
import app.smallthingz.alldoc.engine.TextBoundary
import app.smallthingz.alldoc.engine.TextBox
import app.smallthingz.alldoc.theme.RasterRegion

class PdfTextUnavailableException : IOException("PDF text extraction is unavailable. Image pages remain available.")
class PdfPasswordUnsupportedException : IOException("Password-protected PDFs require Android 15 or newer.")
class PdfPasswordException(cause: SecurityException) : IOException("This PDF needs a password, or the password is incorrect.", cause)

/** Preserve integer platform endpoints after their normalized Float round trip. */
internal fun pdfSelectionPoint(x: Float, y: Float, width: Int, height: Int): Point = Point(
    (x * width).roundToInt().coerceIn(0, width - 1),
    (y * height).roundToInt().coerceIn(0, height - 1),
)

/**
 * Platform PDFium adapter: no bundled native engine. Call on a worker thread.
 * Owns the supplied descriptor even if opening fails. Renderer calls are serialized; close is idempotent.
 * Contents use an independent descriptor and worker so they do not block page rendering.
 * Cancellation is observed between native operations; Android cannot interrupt an ongoing render.
 */
class PdfDocument private constructor(
    private val renderer: PdfPlatform,
    val name: String,
    private val exportDescriptor: ParcelFileDescriptor?,
    private var metadataPassword: String?,
    private val snapshot: File?,
) : Closeable {
    private val textOps: TextOperations? = (renderer as? TextPdfPlatform)?.let { PlatformTextOperations(it) }
    val pageCount: Int = renderer.pageCount
    val textAvailable: Boolean get() = supportsPageText || NativePdfExports.available()
    val supportsPointSelection: Boolean get() = textOps != null
    val supportsPageText: Boolean get() = textOps != null
    val supportsPageSearch: Boolean get() = textOps != null
    private data class PageDimensions(val width: Int, val height: Int) {
        val aspect get() = height.toFloat() / width
    }

    private val pageDimensions = LruCache<Int, PageDimensions>(64)
    private var exportedJson: String? = null
    private var contents: List<DocumentOutlineEntry>? = null
    private val contentsLock = Semaphore(1, true)
    private var pageRasterRegions: Array<List<RasterRegion>?>? = null
    private var rasterHintsLoaded = false
    private var annotationNotes: DocumentNotes? = null
    private val notesLock = Any()
    private var closed = false

    @Synchronized
    fun pageAspect(index: Int, signal: CancellationSignal): Float {
        ready(signal)
        require(index in 0 until pageCount) { "PDF page is out of range" }
        return dimensions(index, signal).aspect
    }

    internal fun matchesCachedAuthoredRaster(index: Int, bitmap: Bitmap, widthForAspect: (Float) -> Int): Boolean {
        if (snapshot == null || bitmap.isRecycled) return false
        // LruCache synchronizes this lookup. Scheduling does not wait on the PDF renderer.
        val dimensions = pageDimensions.get(index) ?: return false
        val size = PageSize.fit(dimensions.width, dimensions.height, widthForAspect(dimensions.aspect))
        return bitmap.width == size.width && bitmap.height == size.height
    }

    private fun dimensions(index: Int, signal: CancellationSignal): PageDimensions =
        pageDimensions.get(index) ?: renderer.openPage(index).use { page ->
            signal.throwIfCanceled()
            rememberDimensions(index, page)
        }

    private fun rememberDimensions(index: Int, page: RasterPage): PageDimensions {
        val width = page.width
        val height = page.height
        require(width > 0 && height > 0) { "Invalid PDF page dimensions" }
        return PageDimensions(width, height).also { pageDimensions.put(index, it) }
    }

    /** Authored metadata for one visible page. The platform may return no measured text bounds;
     * keep its whole-page scope explicit instead of inventing crop/selection geometry. */
    @Synchronized
    fun pageText(index: Int, signal: CancellationSignal): PageText? {
        ready(signal)
        require(index in 0 until pageCount) { "PDF page is out of range" }
        return textOps?.readPageText(index, signal)
    }

    /** One page per renderer lease. Android search itself cannot be interrupted; cancellation is
     * observed immediately on return and throughout bounded result conversion. */
    @Synchronized
    fun searchPage(index: Int, query: String, remaining: Int, selected: NativePageMatchId?,
        signal: CancellationSignal): NativePageSearchResult? {
        ready(signal)
        require(index in 0 until pageCount) { "PDF page is out of range" }
        require(query.isNotBlank() && query.length <= 128) { "Invalid PDF search query" }
        require(remaining in 1..NativePageSearchResult.MAX_MATCHES)
        return textOps?.searchTextOnPage(index, query, remaining, selected, signal)
    }

    /** Exact platform-PDFium point selection. Coordinates and returned bounds are page-normalized. */
    @Synchronized
    fun selectPageText(
        index: Int,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        signal: CancellationSignal,
    ): PageTextSelection? {
        ready(signal)
        require(index in 0 until pageCount) { "PDF page is out of range" }
        require(listOf(startX, startY, endX, endY).all { it.isFinite() && it in 0f..1f }) {
            "PDF selection point is outside the page"
        }
        return textOps?.selectTextOnPage(index, startX, startY, endX, endY, signal)
    }

    private val readerOwner = Any()
    private val readerEligibility = PdfReaderEligibility(immutableSnapshot = snapshot != null)
    private val readerDerivatives = PdfReaderDerivatives<ReaderDerivative>(immutableSnapshot = snapshot != null)
    private var firstPdfBaseObservation: ReaderTiming.Open? = null

    private fun prepareReader(key: PdfReaderDerivativeKey, signal: CancellationSignal) = readerAttempt(signal) {
        readerDerivatives.acquire(key, signal, produce = {
            fun hex(rgb: Int) = rgb.toString(16).padStart(6, '0')
            val result = readerEligibility.read(key.page, signal) {
                val input = exportDescriptor
                if (input == null || metadataPassword != null)
                    NativePdfExports.ReaderPageResult.UnclassifiedFallback
                else try {
                    NativePdfExports.readerPage(input, snapshot, key.page, hex(key.paper), hex(key.ink), signal, key.roughness)
                } catch (_: PdfTextUnavailableException) {
                    NativePdfExports.ReaderPageResult.UnclassifiedFallback
                }
            }
            when (result) {
                is NativePdfExports.ReaderPageResult.Applied -> result.descriptor
                NativePdfExports.ReaderPageResult.ProvenImmutableSourceReject,
                NativePdfExports.ReaderPageResult.UnclassifiedFallback -> null
            }
        }, openValidatedBacking = { fd ->
            // The exact dormant backing already matched the immutable source on admission.
            prepareReaderEntry(openReaderDocument(fd, signal), signal) { null }
        }, open = { fd ->
            prepareReaderEntry(key.page, openReaderDocument(fd, signal), signal)
        })
    }

    private fun openReaderDocument(fd: ParcelFileDescriptor, signal: CancellationSignal): PdfDocument =
        tracePdfColdPhase(PdfColdStage.PLATFORM_OPEN) {
            open(fd, name, null, signal, null, duplicateForExport = false)
        }

    private fun prepareReaderEntry(index: Int, candidate: PdfDocument, signal: CancellationSignal): ReaderDerivative =
        prepareReaderEntry(candidate, signal) {
            // Only an owned, immutable source can reuse dimensions read for layout.
            if (snapshot != null) dimensions(index, signal)
            else renderer.openPage(index).use { item -> PageDimensions(item.width, item.height) }
        }

    /** Transfer the opened page and its renderer together for the first base draw. */
    private inline fun prepareReaderEntry(candidate: PdfDocument, signal: CancellationSignal,
        authoredDimensions: () -> PageDimensions?): ReaderDerivative {
        var opened: RasterPage? = null
        try {
            require(candidate.pageCount == 1)
            val page = tracePdfColdPhase(PdfColdStage.VALIDATE_PAGE) {
                val original = authoredDimensions()
                candidate.renderer.openPage(0).also { item ->
                    opened = item
                    if (original != null) {
                        require(item.width == original.width && item.height == original.height)
                    } else {
                        require(item.width > 0 && item.height > 0)
                    }
                    signal.throwIfCanceled()
                }
            }
            return ReaderDerivative(candidate, page)
        } catch (failure: Throwable) {
            try { candidate.use { opened?.close() } } catch (cleanup: Throwable) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    internal class ReaderDerivative(private val document: PdfDocument, page: RasterPage) : Closeable {
        // Only the admission and first draw share this lease. The owner monitor covers both.
        private var firstPage: RasterPage? = page

        fun renderBase(width: Int, signal: CancellationSignal): Bitmap {
            val page = takeFirstPage() ?: return document.renderPage(0, width, signal)
            var result: Bitmap? = null
            try {
                page.use {
                    signal.throwIfCanceled()
                    document.rememberDimensions(0, it)
                    result = document.renderOpenedPage(it, width, signal, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                }
                signal.throwIfCanceled()
                return checkNotNull(result)
            } catch (failure: Throwable) {
                result?.recycle()
                throw failure
            }
        }

        fun renderRegion(region: PageRegion, signal: CancellationSignal): Bitmap =
            document.renderRegion(0, region, signal)

        private fun takeFirstPage() = firstPage.also { firstPage = null }

        override fun close() {
            document.use { takeFirstPage()?.close() }
        }
    }

    // All acquisition, replacement, drawing and disposal run under this document's monitor.
    @Synchronized
    internal fun readerBase(index: Int, width: Int, paper: Int, ink: Int, signal: CancellationSignal,
        roughness: Int = 0): PdfReaderBase {
        require(validPdfPaperRoughness(roughness))
        if (BuildConfig.DEBUG && BuildConfig.READER_TIMING && index == 0) {
            val observation = firstPdfBaseObservation
            if (observation != null && PdfColdPhaseProbe.current() == null) {
                // The signal can be cancelled while this caller waits for the document monitor.
                ready(signal)
                require(index in 0 until pageCount && width in 1..PageSize.MAX_WIDTH)
                val probe = observation.claimFirstPdfBase(width)
                if (probe != null) {
                    firstPdfBaseObservation = null
                    // This is the synchronous caller of prepareReader and its child/paint stages.
                    val startNs = System.nanoTime()
                    return PdfColdPhaseProbe.capture(probe) { renderReaderBase(index, width, paper, ink, signal, roughness) }
                        .also { observation.recordFirstPdfBase(probe, startNs, System.nanoTime(), it.bitmap) }
                }
            }
        }
        return renderReaderBase(index, width, paper, ink, signal, roughness)
    }

    private fun renderReaderBase(index: Int, width: Int, paper: Int, ink: Int, signal: CancellationSignal,
        roughness: Int): PdfReaderBase =
        observePdfReaderBase(index, width) {
            ready(signal)
            require(index in 0 until pageCount && width in 1..PageSize.MAX_WIDTH)
            val key = PdfReaderDerivativeKey(index, paper and 0xffffff, ink and 0xffffff, roughness)
            val live = prepareReader(key, signal)
            val prepared = live?.let {
                readerAttempt(signal) {
                    tracePdfColdPhase(PdfColdStage.DRAW_DERIVATIVE) { it.renderer.renderBase(width, signal) }
                }
            }
            if (prepared == null && live != null) readerDerivatives.discard(key)
            val bitmap = prepared ?: tracePdfColdPhase(PdfColdStage.DRAW_AUTHORED) { renderPage(index, width, signal) }
            try {
                signal.throwIfCanceled()
                val selection = if (prepared != null) live?.selection else null
                val source = PdfReaderSource(readerOwner, index, selection, key.paper, key.ink,
                    if (selection == null) 0 else key.roughness, immutableSnapshot = snapshot != null)
                PdfReaderBase(bitmap, source)
            } catch (failure: Throwable) {
                bitmap.recycle()
                throw failure
            }
        }

    @Synchronized
    internal fun renderAuthoredMarginProbe(index: Int, width: Int, signal: CancellationSignal): PdfMarginProbe? {
        ready(signal)
        if (!readerEligibility.hasProof(index)) return null
        val bitmap = renderAuthoredPage(index, signal) { width }
        try {
            signal.throwIfCanceled()
            return PdfMarginProbe(readerOwner, index, width, bitmap)
        } catch (failure: Throwable) {
            bitmap.recycle()
            throw failure
        }
    }

    @Synchronized
    internal fun readerBaseFromMarginProbe(index: Int, width: Int, paper: Int, ink: Int,
        probe: PdfMarginProbe, signal: CancellationSignal, roughness: Int = 0): PdfReaderBase {
        val bitmap = probe.takeBitmap()
        var transferred = false
        try {
            ready(signal)
            require(validPdfPaperRoughness(roughness))
            val key = PdfReaderDerivativeKey(index, paper and 0xffffff, ink and 0xffffff, roughness)
            // Positive entries, including dormant backings, keep the normal derivative route.
            if (probe.matches(readerOwner, index, width, bitmap) && !readerDerivatives.hasEntry(key) &&
                readerEligibility.read(index, signal) { NativePdfExports.ReaderPageResult.UnclassifiedFallback } ==
                    NativePdfExports.ReaderPageResult.ProvenImmutableSourceReject) {
                val base = observePdfReaderBase(index, width) {
                    signal.throwIfCanceled()
                    PdfReaderBase(bitmap, PdfReaderSource(readerOwner, index, null, key.paper, key.ink))
                }
                transferred = true
                return base
            }
        } finally { if (!transferred && !bitmap.isRecycled) bitmap.recycle() }
        // Retire the probe before a possible worker launch, platform open, or fallback draw.
        return readerBase(index, width, paper, ink, signal, roughness)
    }

    @Synchronized
    internal fun readerDetail(source: PdfReaderSource, region: PageRegion, signal: CancellationSignal): Bitmap? {
        ready(signal)
        require(source.owner === readerOwner) { "Reader base belongs to another PDF" }
        if (!source.applied) return renderRegion(source.page, region, signal)
        val key = PdfReaderDerivativeKey(source.page, source.paper, source.ink, source.roughness)
        return readerDerivatives.rendererFor(key, source.selection)?.renderRegion(region, signal)
    }

    private inline fun <T> readerAttempt(signal: CancellationSignal, action: () -> T?): T? = try {
        action()
    } catch (failure: Exception) {
        signal.throwIfCanceled()
        if (pdfReaderCancelled(failure, signal)) throw failure
        null
    }

    @Synchronized
    fun renderPage(index: Int, width: Int, signal: CancellationSignal): Bitmap = render(index, width, signal, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

    @Synchronized
    fun renderPrintPage(index: Int, width: Int, signal: CancellationSignal): Bitmap = render(index, width, signal, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)

    /** Read the exact layout aspect and draw the authored page under one platform page lease. */
    @Synchronized
    internal fun renderAuthoredPage(index: Int, signal: CancellationSignal, widthForAspect: (Float) -> Int): Bitmap {
        ready(signal)
        require(index in 0 until pageCount) { "PDF page is out of range" }
        var result: Bitmap? = null
        try {
            renderer.openPage(index).use { page ->
                signal.throwIfCanceled()
                val width = widthForAspect(rememberDimensions(index, page).aspect)
                require(width in 1..PageSize.MAX_WIDTH) { "Preview width must be 1–${PageSize.MAX_WIDTH}" }
                result = renderOpenedPage(page, width, signal, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            }
            signal.throwIfCanceled()
            return checkNotNull(result)
        } catch (failure: Throwable) {
            result?.recycle()
            throw failure
        }
    }

    /** Rasterize source vectors directly into the visible region, without a whole-page intermediate. */
    @Synchronized
    fun renderRegion(index: Int, region: PageRegion, signal: CancellationSignal): Bitmap {
        ready(signal)
        require(index in 0 until pageCount) { "PDF page is out of range" }
        return renderer.openPage(index).use { page ->
            signal.throwIfCanceled()
            rememberDimensions(index, page)
            val scaleX = (region.width.toDouble() / page.width / region.widthFraction).toFloat()
            val scaleY = (region.height.toDouble() / page.height / region.heightFraction).toFloat()
            val offsetX = (-region.left.toDouble() * region.width / region.widthFraction).toFloat()
            val offsetY = (-region.top.toDouble() * region.height / region.heightFraction).toFloat()
            require(scaleX.isFinite() && scaleY.isFinite() && offsetX.isFinite() && offsetY.isFinite()) {
                "PDF region transform exceeds its coordinate limit"
            }
            val bitmap = Bitmap.createBitmap(region.width, region.height, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(Color.WHITE)
                val matrix = Matrix().apply {
                    setValues(floatArrayOf(scaleX, 0f, offsetX, 0f, scaleY, offsetY, 0f, 0f, 1f))
                }
                page.render(bitmap, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                signal.throwIfCanceled()
                bitmap
            } catch (failure: Throwable) {
                bitmap.recycle()
                throw failure
            }
        }
    }

    private fun render(index: Int, width: Int, signal: CancellationSignal, mode: Int): Bitmap {
        ready(signal)
        require(index in 0 until pageCount) { "PDF page is out of range" }
        require(width in 1..PageSize.MAX_WIDTH) { "Preview width must be 1–${PageSize.MAX_WIDTH}" }
        return renderer.openPage(index).use { page ->
            rememberDimensions(index, page)
            renderOpenedPage(page, width, signal, mode)
        }
    }

    private fun renderOpenedPage(page: RasterPage, width: Int, signal: CancellationSignal, mode: Int): Bitmap =
        renderBitmap(page, PageSize.fit(page.width, page.height, width), signal, mode)

    private fun renderBitmap(page: RasterPage, size: PageSize, signal: CancellationSignal, mode: Int): Bitmap {
        signal.throwIfCanceled()
        val bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.WHITE)
            val matrix = Matrix().apply {
                setScale(size.width.toFloat() / page.width, size.height.toFloat() / page.height)
            }
            page.render(bitmap, matrix, mode)
            signal.throwIfCanceled()
            return bitmap
        } catch (failure: Throwable) {
            bitmap.recycle()
            throw failure
        }
    }

    fun outline(signal: CancellationSignal): List<DocumentOutlineEntry> = contentsRead(signal) { readOutline(signal) }

    /** Complete source image footprints; null means the shared metadata proof was inconclusive. */
    fun rasterRegions(index: Int, signal: CancellationSignal): List<RasterRegion>? = contentsRead(signal) {
        synchronized(this) {
            ready(signal)
            require(index in 0 until pageCount) { "PDF page is out of range" }
            if (rasterHintsLoaded) return@contentsRead pageRasterRegions?.getOrNull(index)
        }
        try { readOutline(signal) }
        catch (failure: Exception) {
            signal.throwIfCanceled()
            if (failure is InterruptedIOException || Thread.currentThread().isInterrupted) throw failure
            synchronized(this) { ready(signal); rasterHintsLoaded = true }
        }
        synchronized(this) { ready(signal); pageRasterRegions?.getOrNull(index) }
    }

    private fun <T> contentsRead(signal: CancellationSignal, action: () -> T): T {
        try {
            while (!contentsLock.tryAcquire(10, TimeUnit.MILLISECONDS)) {
                synchronized(this) { ready(signal) }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("PDF contents cancelled")
        }
        try { synchronized(this) { ready(signal) }; return action() }
        finally { contentsLock.release() }
    }

    private fun parseRasterRegions(result: JSONObject, signal: CancellationSignal): Array<List<RasterRegion>?>? {
        if (result.optInt("rasterPageCount", -1) != pageCount) return null
        val entries = result.optJSONArray("rasterRegions") ?: return null
        if (entries.length() > minOf(pageCount, MAX_EXPORT_PAGES)) return null
        val proven = arrayOfNulls<List<RasterRegion>>(minOf(pageCount, MAX_EXPORT_PAGES))
        var count = 0
        for (at in 0 until entries.length()) {
            signal.throwIfCanceled()
            val entry = entries.optJSONObject(at) ?: return null
            val index = entry.optInt("page", -1)
            if (index !in proven.indices || proven[index] != null) return null
            val values = entry.optJSONArray("regions") ?: return null
            if (values.length() > 64 || count + values.length() > 4096) return null
            count += values.length()
            val regions = ArrayList<RasterRegion>(values.length())
            for (n in 0 until values.length()) {
                signal.throwIfCanceled()
                val coordinates = values.optJSONArray(n) ?: return null
                if (coordinates.length() != 4) return null
                val left = coordinates.optDouble(0, Double.NaN).toFloat()
                val top = coordinates.optDouble(1, Double.NaN).toFloat()
                val right = coordinates.optDouble(2, Double.NaN).toFloat()
                val bottom = coordinates.optDouble(3, Double.NaN).toFloat()
                if (!left.isFinite() || !top.isFinite() || !right.isFinite() || !bottom.isFinite() ||
                    left < 0f || top < 0f || right > 1f || bottom > 1f || left >= right || top >= bottom) return null
                regions += RasterRegion(left, top, right, bottom)
            }
            proven[index] = if (regions.isEmpty()) emptyList() else java.util.Collections.unmodifiableList(regions)
        }
        return proven
    }

    private fun readOutline(signal: CancellationSignal): List<DocumentOutlineEntry> {
        val source = synchronized(this) {
            ready(signal)
            contents?.let { return it }
            ParcelFileDescriptor.dup(checkNotNull(exportDescriptor).fileDescriptor) to metadataPassword
        }
        val result = source.first.use { descriptor ->
            JSONObject(NativePdfExports.outline(descriptor, source.second, signal, snapshot))
        }
        check(result.getInt("version") == 1 && result.getString("format") == "pdf-outline")
        val entries = result.getJSONArray("entries")
        require(entries.length() <= 4096) { "PDF contents exceed their entry limit" }
        val parsed = List(entries.length()) { index ->
            signal.throwIfCanceled()
            val item = entries.getJSONObject(index)
            val title = item.getString("title")
            val page = item.getInt("page")
            val level = item.getInt("level")
            require(title.isNotBlank() && title.length <= 512 && page in 0 until pageCount && level in 0..32) { "Invalid PDF contents entry" }
            DocumentOutlineEntry(title, page, level)
        }
        val proven = parseRasterRegions(result, signal)
        return synchronized(this) {
            ready(signal)
            pageRasterRegions = proven
            rasterHintsLoaded = true
            contents ?: java.util.Collections.unmodifiableList(parsed).also { contents = it }
        }
    }

    fun notes(signal: CancellationSignal): DocumentNotes = synchronized(notesLock) cached@{
        val source = synchronized(this) {
            ready(signal)
            annotationNotes?.let { return@cached it }
            ParcelFileDescriptor.dup(checkNotNull(exportDescriptor).fileDescriptor) to metadataPassword
        }
        val result = source.first.use { descriptor ->
            JSONObject(NativePdfExports.notes(descriptor, source.second, signal, snapshot))
        }
        check(result.getInt("version") == 1 && result.getString("format") == "pdf-notes")
        val entries = result.getJSONArray("entries")
        require(entries.length() <= 4096) { "PDF notes exceed their entry limit" }
        var length = 0
        val parsed = List(entries.length()) { index ->
            signal.throwIfCanceled()
            val item = entries.getJSONObject(index)
            val text = item.getString("text")
            val author = item.getString("author")
            val kind = item.getString("kind")
            val page = item.getInt("page")
            length += text.length + author.length
            require(text.isNotEmpty() && text.length <= 16_384 && author.length <= 512 &&
                kind.length in 1..32 && page in 0 until pageCount && length <= MAX_EXPORT_CHARACTERS) { "Invalid PDF note" }
            DocumentNote(text, kind, author, "Page ${page + 1}", page)
        }
        synchronized(this) {
            ready(signal)
            DocumentNotes(java.util.Collections.unmodifiableList(parsed), result.getBoolean("truncated"))
                .also { annotationNotes = it }
        }
    }

    @Synchronized
    fun text(signal: CancellationSignal): String {
        ready(signal)
        if (!textAvailable) throw PdfTextUnavailableException()
        if (textOps == null) {
            val document = JSONObject(nativeJson(signal))
            val result = StringBuilder()
            val sections = document.getJSONArray("sections")
            for (index in 0 until sections.length()) {
                signal.throwIfCanceled()
                val page = sections.getJSONObject(index)
                result.append("--- ").append(page.getString("title")).append(" ---\n")
                val blocks = page.getJSONArray("blocks")
                for (block in 0 until blocks.length()) result.append(blocks.getJSONObject(block).getString("text")).append('\n')
                result.append('\n')
            }
            if (document.optBoolean("truncated")) result.append("[Export truncated: document exceeds the text export limit.]\n")
            return result.toString()
        }
        val result = StringBuilder()
        val truncated = textOps.extract(signal) { index, blocks ->
            if (index > 0) result.append("\n\n")
            result.append("--- Page ").append(index + 1).append(" ---\n")
            blocks.forEach { result.append(it.text).append('\n') }
        }
        if (truncated) result.append("\n[Export truncated: document exceeds the text export limit.]\n")
        signal.throwIfCanceled()
        return result.toString()
    }

    @Synchronized
    fun json(signal: CancellationSignal): String {
        ready(signal)
        if (textOps == null) {
            if (textAvailable) return nativeJson(signal)
            return JSONObject().put("version", 1).put("format", "pdf").put("name", name)
                .put("pageCount", pageCount).put("textAvailable", false).put("fidelity", "metadata")
                .put("sections", org.json.JSONArray()).put("truncated", false)
                .put("warnings", org.json.JSONArray().put("PDF text extraction module unavailable. Image pages remain available.")).toString()
        }
        val output = StringWriter()
        JsonWriter(output).use { json ->
            json.beginObject().name("version").value(1L)
                .name("name").value(name).name("format").value("pdf")
                .name("pageCount").value(pageCount.toLong())
                .name("fidelity").value("extracted-text")
                .name("sections").beginArray()
            val truncated = textOps.extract(signal) { index, blocks ->
                json.beginObject().name("kind").value("page").name("index").value(index.toLong())
                    .name("title").value("Page ${index + 1}").name("blocks").beginArray()
                blocks.forEach { block ->
                    json.beginObject().name("kind").value("paragraph").name("text").value(block.text)
                        .name("bounds").beginArray()
                    block.bounds.forEach { bounds ->
                        json.beginArray().value(bounds.left.toDouble()).value(bounds.top.toDouble())
                            .value(bounds.right.toDouble()).value(bounds.bottom.toDouble()).endArray()
                    }
                    json.endArray().endObject()
                }
                json.endArray().endObject()
            }
            json.endArray().name("truncated").value(truncated).name("warnings").beginArray()
                .value("Text follows the PDF's stored reading order; visual order may differ.")
            if (truncated) json.value("Text export limit reached; remaining content is omitted.")
            json.endArray().endObject()
        }
        signal.throwIfCanceled()
        return output.toString()
    }

    // Only renderers admitted by PdfPlatform.open implement TextPdfPlatform. Callers see
    // app models through this interface, on every Android version.
    private interface TextOperations {
        fun readPageText(index: Int, signal: CancellationSignal): PageText
        fun searchTextOnPage(index: Int, query: String, remaining: Int, selected: NativePageMatchId?,
            signal: CancellationSignal): NativePageSearchResult
        fun selectTextOnPage(
            index: Int,
            startX: Float,
            startY: Float,
            endX: Float,
            endY: Float,
            signal: CancellationSignal,
        ): PageTextSelection?
        fun extract(signal: CancellationSignal, emit: (Int, List<TextBlock>) -> Unit): Boolean
    }

    private inner class PlatformTextOperations(private val pages: TextPdfPlatform) : TextOperations {
        @RequiresExtension(extension = 0, version = 35)
        @RequiresExtension(extension = Build.VERSION_CODES.S, version = 13)
        override fun readPageText(index: Int, signal: CancellationSignal): PageText = pages.openPage(index).use { page ->
            signal.throwIfCanceled()
            val contents = page.textContents
            signal.throwIfCanceled()
            pdfPageText(contents, signal)
        }

        @RequiresExtension(extension = 0, version = 35)
        @RequiresExtension(extension = Build.VERSION_CODES.S, version = 13)
        override fun searchTextOnPage(index: Int, query: String, remaining: Int, selected: NativePageMatchId?,
            signal: CancellationSignal): NativePageSearchResult = pages.openPage(index).use { page ->
            signal.throwIfCanceled()
            require(page.width > 0 && page.height > 0) { "Invalid PDF page dimensions" }
            val matches = page.searchText(query)
            signal.throwIfCanceled()
            pdfPageSearch(matches, page.width, page.height, remaining, selected, signal)
        }

        @RequiresExtension(extension = 0, version = 35)
        @RequiresExtension(extension = Build.VERSION_CODES.S, version = 13)
        override fun selectTextOnPage(
            index: Int,
            startX: Float,
            startY: Float,
            endX: Float,
            endY: Float,
            signal: CancellationSignal,
        ): PageTextSelection? = pages.openPage(index).use { page ->
            signal.throwIfCanceled()
            require(page.width > 0 && page.height > 0) { "Invalid PDF page dimensions" }
            fun point(x: Float, y: Float) = pdfSelectionPoint(x, y, page.width, page.height)
            // For page-spanning ranges, margins are not reliable hits on the first/last glyph.
            // PDFium accepts inclusive start and exclusive stop character indices at page edges.
            val range = startX != endX || startY != endY
            val from = if (range && startX == 0f && startY == 0f) SelectionBoundary(0)
                else SelectionBoundary(point(startX, startY))
            val to = if (range && endX == 1f && endY == 1f) SelectionBoundary(Int.MAX_VALUE)
                else SelectionBoundary(point(endX, endY))
            val selection = page.selectContent(from, to) ?: return@use null
            signal.throwIfCanceled()

            val value = StringBuilder()
            val boxes = ArrayList<TextBox>()
            for (content in selection.selectedTextContents) {
                signal.throwIfCanceled()
                val start = value.length
                val text = content.text
                if (start.toLong() + text.length > PageText.MAX_CHARACTERS) {
                    throw IOException("PDF selection exceeds its text limit")
                }
                value.append(text)
                val end = value.length
                if (end == start) continue
                for (bounds in content.bounds) {
                    if (boxes.size >= PageText.MAX_BOXES) throw IOException("PDF selection exceeds its bounds limit")
                    if (!bounds.left.isFinite() || !bounds.top.isFinite() ||
                        !bounds.right.isFinite() || !bounds.bottom.isFinite()) continue
                    val left = (bounds.left / page.width).coerceIn(0f, 1f)
                    val top = (bounds.top / page.height).coerceIn(0f, 1f)
                    val right = (bounds.right / page.width).coerceIn(0f, 1f)
                    val bottom = (bounds.bottom / page.height).coerceIn(0f, 1f)
                    if (right > left && bottom > top) boxes += TextBox(start, end, left, top, right, bottom)
                }
            }
            if (value.isEmpty() || boxes.isEmpty()) return@use null

            fun boundary(
                source: android.graphics.pdf.models.selection.SelectionBoundary,
                fallback: TextBox,
                start: Boolean,
            ): TextBoundary? {
                val point = source.point
                if (source.index < 0 && point == null) return null
                val x = if (point != null) (point.x.toFloat() / page.width).coerceIn(0f, 1f)
                    else if (source.isRtl == start) fallback.right else fallback.left
                val y = if (point != null) (point.y.toFloat() / page.height).coerceIn(0f, 1f) else fallback.bottom
                return TextBoundary(source.index, x, y, source.isRtl, platformIsRtl = source.isRtl)
            }
            val start = boundary(selection.start, boxes.first(), true) ?: return@use null
            val end = boundary(selection.stop, boxes.last(), false) ?: return@use null
            signal.throwIfCanceled()
            val result = PageTextSelection(value.toString(), java.util.Collections.unmodifiableList(boxes), start, end)
            pdfSelectionDirection(result, selection.start.point != null && selection.stop.point != null,
                page.width, page.height, signal) { pdfSelectionTextContext(page.textContents, signal) }
        }

        @RequiresExtension(extension = 0, version = 35)
        @RequiresExtension(extension = Build.VERSION_CODES.S, version = 13)
        override fun extract(signal: CancellationSignal, emit: (Int, List<TextBlock>) -> Unit): Boolean {
            val budget = PdfTextBudget(MAX_EXPORT_CHARACTERS)
            var blockCount = 0
            var boundsCount = 0
            var truncated = false
            for (index in 0 until minOf(pageCount, MAX_EXPORT_PAGES)) {
                signal.throwIfCanceled()
                val blocks = pages.openPage(index).use { page ->
                    page.textContents.mapNotNull { content ->
                        signal.throwIfCanceled()
                        if (budget.remaining == 0 || blockCount >= MAX_EXPORT_BLOCKS) {
                            if (content.text.isNotEmpty()) truncated = true
                            null
                        } else {
                            val value = budget.take(content.text)
                            if (value.length < content.text.length) truncated = true
                            blockCount++
                            val bounds = content.bounds.take((MAX_EXPORT_BOUNDS - boundsCount).coerceAtLeast(0))
                            if (bounds.size < content.bounds.size) truncated = true
                            boundsCount += bounds.size
                            TextBlock(value, bounds)
                        }
                    }
                }
                signal.throwIfCanceled()
                emit(index, blocks)
                if (budget.remaining == 0 || blockCount >= MAX_EXPORT_BLOCKS) {
                    return truncated || index + 1 < pageCount
                }
            }
            return truncated || pageCount > MAX_EXPORT_PAGES
        }
    }

    private fun nativeJson(signal: CancellationSignal): String {
        signal.throwIfCanceled()
        exportedJson?.let { return it }
        val raw = NativePdfExports.json(checkNotNull(exportDescriptor), signal, snapshot)
        val document = JSONObject(raw)
        check(document.getInt("version") == 1 && document.getString("format") == "pdf")
        return document.put("name", name).toString().also { exportedJson = it }
    }

    private data class TextBlock(val text: String, val bounds: List<android.graphics.RectF>)

    private fun ready(signal: CancellationSignal) {
        signal.throwIfCanceled()
        check(!closed) { "PDF is closed" }
    }

    @Synchronized
    override fun close() {
        if (!closed) {
            closed = true
            if (BuildConfig.DEBUG && BuildConfig.READER_TIMING) firstPdfBaseObservation = null
            readerEligibility.clear()
            try { try { readerDerivatives.close() } finally { renderer.close() } } finally {
                try { exportDescriptor?.close() } finally {
                    pageDimensions.evictAll()
                    exportedJson = null
                    contents = null
                    pageRasterRegions = null
                    rasterHintsLoaded = false
                    annotationNotes = null
                    metadataPassword = null
                }
            }
        }
    }

    companion object {
        private const val MAX_EXPORT_CHARACTERS = 2_000_000
        private const val MAX_EXPORT_BLOCKS = 20_000
        private const val MAX_EXPORT_BOUNDS = 50_000
        private const val MAX_EXPORT_PAGES = 2_000

        fun configure(context: Context) = NativePdfExports.configure(context)

        /** Takes ownership of fd immediately, including invalid input and cancellation. */
        fun open(
            fd: ParcelFileDescriptor,
            name: String,
            password: String? = null,
            signal: CancellationSignal = CancellationSignal(),
        ): PdfDocument = open(fd, name, password, signal, null)

        internal fun openSnapshot(fd: ParcelFileDescriptor, name: String, password: String?,
            signal: CancellationSignal, snapshot: File, timing: ReaderTiming? = null): PdfDocument =
            open(fd, name, password, signal, snapshot, timing = timing)

        private fun open(fd: ParcelFileDescriptor, name: String, password: String?,
            signal: CancellationSignal, snapshot: File?, duplicateForExport: Boolean = true,
            timing: ReaderTiming? = null): PdfDocument {
            var renderer: PdfPlatform? = null
            var exportDescriptor: ParcelFileDescriptor? = null
            try {
                signal.throwIfCanceled()
                val length = Os.fstat(fd.fileDescriptor).st_size
                require(length in 1..(128L * 1024 * 1024)) { "PDF must be a seekable file no larger than 128 MiB" }
                if (password != null && Build.VERSION.SDK_INT < 35) throw PdfPasswordUnsupportedException()
                if (duplicateForExport) exportDescriptor = ParcelFileDescriptor.dup(fd.fileDescriptor)
                val platform = timing.measurePdfEnginePhase(ReaderTiming.Open.PdfEnginePhase.PLATFORM_PDF_OPEN, signal) {
                    PdfPlatform.open(fd, password).also { renderer = it }
                }
                signal.throwIfCanceled()
                return PdfDocument(platform, name, exportDescriptor, password, snapshot).also {
                    if (BuildConfig.DEBUG && BuildConfig.READER_TIMING) it.firstPdfBaseObservation = timing?.pdfBaseObservation
                }
            } catch (failure: Throwable) {
                try {
                    try { renderer?.close() ?: fd.close() }
                    finally { exportDescriptor?.close() }
                } catch (closing: Throwable) {
                    failure.addSuppressed(closing)
                }
                if (failure is SecurityException) throw PdfPasswordException(failure)
                throw failure
            }
        }
    }
}
