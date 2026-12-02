package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.smallthingz.alldoc.render.WorksheetReaderPalette
import app.smallthingz.alldoc.render.OfficeReaderFormat
import app.smallthingz.alldoc.render.WordReaderStamp
import app.smallthingz.alldoc.render.RetainedSlideProcess
import app.smallthingz.alldoc.render.WordReaderRetainedBase
import app.smallthingz.alldoc.theme.DocumentColors
import android.graphics.Rect
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import app.smallthingz.alldoc.core.Document
import app.smallthingz.alldoc.pdf.PdfDocument
import app.smallthingz.alldoc.render.DocRenderCore
import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.RegionThemeContext
import app.smallthingz.alldoc.theme.ThemeSettings
import app.smallthingz.alldoc.fonts.DocumentFontSnapshot
import app.smallthingz.alldoc.fonts.DocumentFontUsage
import app.smallthingz.alldoc.ui.PrintTextReceipt
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException

/** Optional admission is monotonic. Required work can become useful on a scale reversal. */
internal class SheetRenderAdmission<K>(private val admitted: Set<K>,
    private val obsoleteScale: (() -> Boolean)? = null) {
    @Volatile private var superseded = false

    val isRequired: Boolean get() = obsoleteScale != null

    fun isScaleObsolete(): Boolean = obsoleteScale?.invoke() == true

    /** Recheck before sending or allocating pixels; afterDecode still closes races. */
    fun isObsolete(): Boolean = superseded || isScaleObsolete()

    fun updateMissingVisible(missing: Set<K>) {
        if (missing.isNotEmpty() && missing.none { it in admitted }) superseded = true
    }

    /** Decoding has finished; rejected originals must be released before replanning. */
    fun <T> afterDecode(original: T, release: (T) -> Unit): T {
        if (superseded) {
            release(original)
            throw SheetRenderSuperseded()
        }
        return original
    }
}

internal class SheetRenderSuperseded : RuntimeException()

internal open class OfficeSession private constructor(protected val file: File, protected val name: String,
    protected val mime: String, protected val document: Document, signal: CancellationSignal,
    protected val renderName: String, protected val renderingFonts: DocumentFontSnapshot?,
    private val wordLayoutOnly: Boolean = false) :
    DocumentSession, OfficeRasterDiagnostics, NativeSheetRaster, NativeSheetRasterSource {
    internal constructor(file: File, name: String, mime: String, document: Document,
        signal: CancellationSignal, renderName: String = name) : this(file, name, mime, document, signal, renderName, null)
    // Borrowed for the lifetime of OwnedSession. Each resident child retains its own handle.
    private var readerInput: OwnedDocumentInput? = null
    private val slideLock = Any()
    @Volatile private var slideWorker: RetainedSlideProcess? = null
    // Source, reader identity and font generation are immutable on this OfficeSession.
    private data class DeclinedSlide(val page: Int, val palette: DocRenderCore.WordReaderPalette)
    private var declinedSlide: DeclinedSlide? = null

    internal fun bindReaderInput(input: OwnedDocumentInput) {
        require(input.file == file && readerInput == null)
        readerInput = input
    }

    private var fontOwner: DocumentFontSnapshot? = null
    protected var latestFontUsage: DocumentFontUsage? = null

    companion object {
        /** Consumes fonts immediately, including allocation/constructor failure. */
        fun open(file: File, name: String, mime: String, document: Document,
            signal: CancellationSignal, renderName: String = name, fonts: DocumentFontSnapshot? = null,
            wordLayoutOnly: Boolean = false): DocumentSession {
            var pending = fonts
            try {
                val session: OfficeSession = when (DocRenderCore.kind(renderName)) {
                    1 -> ReportingOfficeSession(file, name, mime, document, signal, renderName, fonts,
                        wordLayoutOnly && DocRenderCore.packagedOfficeReaderAvailable)
                    2 -> ReportingOfficeSession(file, name, mime, document, signal, renderName, fonts)
                    3 -> ManagedOfficeSession(file, name, mime, document, signal, renderName, fonts)
                    else -> {
                        pending = null
                        fonts?.close()
                        return OfficeSession(file, name, mime, document, signal, renderName)
                    }
                }
                session.fontOwner = fonts
                pending = null
                return session
            } catch (failure: Throwable) {
                try { pending?.close() } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
                throw failure
            }
        }
    }
    private open class ManagedOfficeSession(file: File, name: String, mime: String, document: Document,
        signal: CancellationSignal, renderName: String, fonts: DocumentFontSnapshot?, wordLayoutOnly: Boolean = false) :
        OfficeSession(file, name, mime, document, signal, renderName, fonts, wordLayoutOnly), DocumentFontRefreshableSession {
        override val documentFontGeneration: String = fonts?.generation ?: "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        @Synchronized override fun prepareFontRefresh(fonts: DocumentFontSnapshot, signal: CancellationSignal): PreparedFontSession {
            try { ready(signal) } catch (failure: Throwable) {
                try { fonts.close() } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
                throw failure
            }
            val candidate = open(file, name, mime, document, signal, renderName, fonts)
            try {
                signal.throwIfCanceled()
                return PreparedFontSession(candidate, candidate.info, fonts.generation)
            } catch (failure: Throwable) {
                try { candidate.close() } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
                throw failure
            }
        }
    }

    private class ReportingOfficeSession(file: File, name: String, mime: String, document: Document,
        signal: CancellationSignal, renderName: String, fonts: DocumentFontSnapshot?, wordLayoutOnly: Boolean = false) :
        ManagedOfficeSession(file, name, mime, document, signal, renderName, fonts, wordLayoutOnly),
        DocumentFontReportingSession, DocumentFontPageRenderingSession, WordFitPageRenderer, WordDisplayRenderer, AdaptiveSlideTextRenderer {
        private val readerIdentity = Any()
        override val readerFormat = if (DocRenderCore.kind(renderName) == 2) OfficeReaderFormat.PPTX else OfficeReaderFormat.WORD
        override fun captureSlideRetirement() = captureSlideWorker()
        override val officeDisplayRenderer get() = if (supportsPageRegions) this else null

        @Synchronized override fun readerBase(index: Int, width: Int, settings: ThemeSettings,
            generation: Long, fit: Boolean, signal: CancellationSignal): RenderedFontPage {
            if (readerFormat == OfficeReaderFormat.PPTX) require(readerFormat.admits(settings))
            require(!fit || readerFormat == OfficeReaderFormat.WORD)
            val colors = DocumentColors.palette(settings)
            val stamp = WordReaderStamp(file.absolutePath, DocRenderCore.ViewState(index, generation, file.absolutePath),
                readerIdentity, documentFontGeneration, DocRenderCore.WordReaderPalette(colors.background, colors.foreground), readerFormat)
            return renderPageObserved(index, width, settings, signal, wordFit = fit, reader = stamp)
        }

        @Synchronized override fun readerDetail(base: WordReaderRetainedBase, region: PageRegion,
            signal: CancellationSignal): Bitmap {
            ready(signal)
            val stamp = base.full.stamp
            require(stamp.format == readerFormat && stamp.owner === readerIdentity && stamp.fontGeneration == documentFontGeneration)
            val deadline = if (base.retained != null) RetainedSlideProcess.deadline() else null
            val page = renderReaderDetail(base, region, signal, deadline)
            val bitmap = completePage(decodeRegionRaster(page, region, signal, false).bitmap, page.note, signal)
            checkReaderDeadline(bitmap, deadline)
            latestFontUsage = page.fontUsage
            return bitmap
        }
        private fun checkSlideBase(base: WordReaderRetainedBase, signal: CancellationSignal): WordReaderStamp {
            ready(signal)
            val stamp = base.full.stamp
            require(readerFormat == OfficeReaderFormat.PPTX && stamp.format == readerFormat &&
                stamp.inputPath == file.absolutePath && stamp.owner === readerIdentity &&
                stamp.fontGeneration == documentFontGeneration && stamp.matches(base.context))
            return stamp
        }

        @Synchronized override fun pageText(base: WordReaderRetainedBase, signal: CancellationSignal): PageText? {
            val stamp = checkSlideBase(base, signal)
            adaptiveText[base]?.let { return it }
            val text = DocRenderCore.textFile(file, renderName, stamp.state, base.context.pageCount,
                DocRenderCore.Check { signal.isCanceled }, renderingFonts, base) ?: return null
            ready(signal)
            rememberAdaptiveText(base, text)
            return text
        }

        @Synchronized override fun selectPageText(base: WordReaderRetainedBase, startX: Float, startY: Float,
            endX: Float, endY: Float, signal: CancellationSignal): PageTextSelection? {
            val stamp = checkSlideBase(base, signal)
            val all = startX == 0f && startY == 0f && endX == 1f && endY == 1f
            val cached = adaptiveSelection?.takeIf { it.first === base }?.second
            val context = cached?.takeIf { if (all) it.complete else it.reusable(startX, startY, endX, endY) }
                ?: DocRenderCore.selectionFile(file, renderName, stamp.state, base.context.pageCount,
                    startX, startY, endX, endY, DocRenderCore.Check { signal.isCanceled }, renderingFonts, base)
            ready(signal)
            adaptiveSelection = base to context
            return context.selection(startX, startY, endX, endY)
        }
        override val wordFitRenderer = if (DocRenderCore.kind(renderName) == 1 && supportsPageRegions) this else null
        @Synchronized override fun fitPageAspect(index: Int, signal: CancellationSignal): Float {
            ready(signal)
            require(index in 0 until pageCount(signal)) { "Invalid page" }
            val size = wordBaseSize(index, signal)
            return size.height.toFloat() / size.width
        }
        @Synchronized override fun renderFitPage(index: Int, width: Int, settings: ThemeSettings,
            signal: CancellationSignal) = renderPageObserved(index, width, settings, signal, wordFit = true)
        @Synchronized override fun renderPageWithFontUsage(index: Int, width: Int, settings: ThemeSettings,
            signal: CancellationSignal): RenderedFontPage = renderPageObserved(index, width, settings, signal)
        @Synchronized override fun documentFontUsage(signal: CancellationSignal): DocumentFontUsage? {
            ready(signal)
            return latestFontUsage
        }
        @Synchronized override fun documentFontUsage(preferredPage: Int, signal: CancellationSignal): DocumentFontUsage? {
            ready(signal)
            return observedFontUsage(preferredPage)
        }
    }

    private class CachedPage(val side: Int, val page: DocRenderCore.RenderedPage)
    private val pages = LinkedHashMap<Int, CachedPage>(3, 0.75f, true)
    // Keep reference dimensions for this immutable source/font session, independently of
    // the three-page raster LRU. A fit revisit must not rasterize just to recover its size.
    // Metadata is bounded by the native document page limit; encoded pixels keep their own budget.
    private val wordBaseSizes = LinkedHashMap<Int, android.util.Size>(3, 0.75f, true)
    private data class PageRaster(val side: Int, val nativeWidth: Int, val nativeHeight: Int,
        val sample: Int, val decodedWidth: Int, val decodedHeight: Int, val width: Int, val height: Int, val shadow: Boolean)
    // The optional private copy never borrows a returned/published bitmap.
    private class AuthoredRaster(val receipt: CachedPage, val requestedWidth: Int, val side: Int,
        val geometry: PageRaster, val bitmap: Bitmap)
    private var authoredRaster: AuthoredRaster? = null
    // Only decode geometry is retained here; compressed role bytes share the existing page-cache limit.
    private val pageRasters = LinkedHashMap<Int, PageRaster>(3, 0.75f, true)
    // Tiny metadata cache remains available even when a PNG exceeds the encoded-cache budget.
    private val regions = LinkedHashMap<Int, List<RasterRegion>?>(3, 0.75f, true)
    private val textPages = LinkedHashMap<Int, PageText>(3, 0.75f, true)
    protected val adaptiveText = LinkedHashMap<WordReaderRetainedBase, PageText>(3, 0.75f, true)
    protected var adaptiveSelection: Pair<WordReaderRetainedBase, PageSelectionContext>? = null

    protected fun rememberAdaptiveText(base: WordReaderRetainedBase, text: PageText) {
        adaptiveText[base] = text
        while (adaptiveText.size > 3) adaptiveText.remove(adaptiveText.keys.first())
    }

    private var selectionPage = -1
    private var selectionContext: PageSelectionContext? = null
    private var aspect = 1.4142135f
    private var pdf: PdfDocument? = null
    private var pdfFile: File? = null
    override val supportsPageRegions: Boolean get() = pdf == null
    override val nativeSheetRaster: NativeSheetRaster? get() = if (info.supportsSheets) this else null
    private var closed = false
    private var sheets: app.smallthingz.alldoc.render.WorkbookProcess? = null
    private var sheetViewport: SheetViewport? = null
    private var sheetRegions: List<RasterRegion>? = null
    private fun sheets() = sheets ?: DocRenderCore.workbook(file, renderingFonts).also { sheets = it }
    @Synchronized override fun workbook(signal: CancellationSignal): WorkbookInfo? {
        ready(signal); return if (info.supportsSheets) sheets().workbook(signal) else null
    }
    @Synchronized override fun sheetGeometry(index: Int, signal: CancellationSignal): SheetGeometry? {
        ready(signal); return if (info.supportsSheets) sheets().sheet(index, signal) else null
    }
    @Synchronized override fun sheetText(range: SheetCellRange, signal: CancellationSignal): String? {
        ready(signal); return if (info.supportsSheets) sheets().sheetText(range, signal) else null
    }
    override fun supportsOriginalSheetCapture(settings: ThemeSettings): Boolean =
        WorksheetReaderPalette.forSettings(settings) == null

    @Synchronized override fun renderSheet(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
        renderSheetWithOriginal(viewport, settings, signal, null)

    /** The callback borrows the original pixels until it returns. The caller owns the returned bitmap. */
    @Synchronized internal fun renderSheetWithOriginal(viewport: SheetViewport, settings: ThemeSettings,
        signal: CancellationSignal, onOriginal: ((Bitmap, List<RasterRegion>?) -> Unit)?): Bitmap =
        renderSheetWithOriginal(viewport, settings, signal, null, onOriginal)

    @Synchronized override fun renderSheetWithOriginal(viewport: SheetViewport, settings: ThemeSettings,
        signal: CancellationSignal, admitted: List<Rect>?, onOriginal: ((Bitmap, List<RasterRegion>?) -> Unit)?,
        admission: SheetRenderAdmission<*>?): Bitmap =
        renderSheetWithOriginalLifetime(viewport, settings, signal, admitted,
            onOriginal?.let { capture -> { bitmap, regions, _ -> capture(bitmap, regions) } }, admission)

    @Synchronized override fun renderSheetWithOriginalLifetime(viewport: SheetViewport, settings: ThemeSettings,
        signal: CancellationSignal, admitted: List<Rect>?,
        onOriginal: ((Bitmap, List<RasterRegion>?, SheetOriginalLifetime) -> Unit)?,
        admission: SheetRenderAdmission<*>?): Bitmap {
        ready(signal); check(info.supportsSheets)
        sheetViewport = null; sheetRegions = null
        val palette = WorksheetReaderPalette.forSettings(settings)
        val image = sheets().render(viewport, signal, admission, palette) ?: run {
            // Convert the successful skip to a replan outside the workbook request.
            ready(signal)
            throw SheetRenderSuperseded()
        }
        admission?.afterDecode(image) { it.bitmap.recycle() }
        try {
            ready(signal)
            if (onOriginal != null) {
                if (!image.semanticApplied) {
                    // No later branch mutates or replaces this image; successful return owns it.
                    onOriginal(image.bitmap, image.regions, SheetOriginalLifetime.RETURNED_UNCHANGED)
                }
                else {
                    // Explicit borrowers still get genuine original pixels. ReaderModel avoids
                    // this extra pass and lets its existing deferred ORIGINAL cover path run.
                    val original = sheets().render(viewport, signal, admission) ?: throw SheetRenderSuperseded()
                    try {
                        admission?.afterDecode(original) { it.bitmap.recycle() }
                        ready(signal)
                        onOriginal(original.bitmap, original.regions, SheetOriginalLifetime.CALLBACK_ONLY)
                    } finally { if (!original.bitmap.isRecycled) original.bitmap.recycle() }
                }
            }
            if (admitted != null) {
                require(admitted.isNotEmpty() && admitted.all {
                    it.left >= 0 && it.top >= 0 && it.right <= image.bitmap.width && it.bottom <= image.bitmap.height &&
                        it.left < it.right && it.top < it.bottom
                }) { "Invalid admitted theme rectangles" }
                for (i in admitted.indices) for (j in 0 until i)
                    require(!Rect.intersects(admitted[i], admitted[j])) { "Admitted theme rectangles overlap" }
            }
            ready(signal)
        } catch (failure: Throwable) { image.bitmap.recycle(); throw failure }
        sheetViewport = viewport; sheetRegions = image.regions
        return image.bitmap
    }
    @Synchronized override fun renderSheetPatch(viewport: SheetViewport, settings: ThemeSettings,
        signal: CancellationSignal, crops: List<Rect>, admission: SheetRenderAdmission<*>?): WorksheetPatchPixels {
        ready(signal); check(info.supportsSheets)
        sheetViewport = null; sheetRegions = null
        val patch = sheets().renderPatch(viewport, signal, admission, WorksheetReaderPalette.forSettings(settings), crops)
            ?: run {
                ready(signal)
                throw SheetRenderSuperseded()
            }
        admission?.afterDecode(patch.pixels) { it.close() }
        try {
            ready(signal)
            sheetViewport = viewport; sheetRegions = patch.regions
            return patch.pixels
        } catch (failure: Throwable) { patch.pixels.close(); throw failure }
    }

    @Synchronized override fun sheetRasterRegions(viewport: SheetViewport, signal: CancellationSignal): List<RasterRegion>? {
        ready(signal)
        return if (viewport == sheetViewport) sheetRegions else null
    }
    @Synchronized override fun pauseSheets() { sheets?.pause() }
    // Visual rendering reads the original file; its warnings come from workbook/page results.
    // Semantic-parser limitations remain in textInfo and the text/JSON exports.
    @Volatile final override var info = DocumentInfo(name, mime, document.format, 0,
        document.sections.any { it.blocks.any { block -> block.text.isNotBlank() } }, "VISUAL_BEST_EFFORT",
        supportsMargins = true, supportsSheets = document.format.equals("XLSX", ignoreCase = true),
        supportsPointSelection = DocRenderCore.kind(renderName) in 1..2,
        supportsPageSearch = DocRenderCore.kind(renderName) in 1..2,
        supportsPageText = DocRenderCore.kind(renderName) in 1..2)
        private set
    override val textInfo get() = info.copy(fidelity = document.fidelity,
        warnings = document.warnings + if (document.truncated) listOf("Document excerpt: remaining content omitted.") else emptyList())
    init {
        try {
            if (info.supportsSheets) {
                val workbook = sheets().workbook(signal)
                info = info.copy(warnings = (info.warnings + workbook.warnings).distinct())
            } else if (wordLayoutOnly) {
                val page = DocRenderCore.wordBootstrap(file, renderingFonts, DocRenderCore.Check { signal.isCanceled }) {
                    latestFontUsage = it
                }
                signal.throwIfCanceled()
                wordBaseSizes[0] = android.util.Size(page.width, page.height)
                rememberText(0, page.text)
                aspect = page.height.toFloat() / page.width
                info = info.copy(pageCount = page.pageCount, fidelity = "VISUAL_BEST_EFFORT",
                    warnings = info.withPageNote(page.note).warnings)
            } else loadPrintInfo(signal)
        } catch (failure: Throwable) {
            try { close() } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
            throw failure
        }
    }
    @Synchronized override fun printInfo(signal: CancellationSignal): DocumentInfo {
        ready(signal)
        return loadPrintInfo(signal)
    }
    @Synchronized override fun pageCount(signal: CancellationSignal): Int = printInfo(signal).pageCount
    private fun loadPrintInfo(signal: CancellationSignal): DocumentInfo {
        if (info.pageCount > 0) return info
        sheets?.pause()
        val page = native(0, OFFICE_BASE_SIDE, signal)
        var preview: File? = null
        var opened: PdfDocument? = null
        try {
            if (page.format == DocRenderCore.RenderedPage.PDF) {
                preview = File.createTempFile("office-", ".pdf", file.parentFile)
                preview.writeBytes(page.cachedBytes())
                opened = PdfDocument.open(ParcelFileDescriptor.open(preview, ParcelFileDescriptor.MODE_READ_ONLY), name, null, signal)
            }
            signal.throwIfCanceled()
            val next = info.copy(pageCount = opened?.pageCount ?: page.pageCount, fidelity = page.fidelity,
                supportsPointSelection = opened?.supportsPointSelection ?: info.supportsPointSelection,
                supportsPageSearch = opened?.supportsPageSearch ?: info.supportsPageSearch,
                nativePageSearch = opened?.supportsPageSearch == true,
                supportsPageText = opened?.supportsPageText ?: info.supportsPageText,
                warnings = info.withPageNote(page.note).warnings)
            check(next.pageCount > 0) { "Print layout has no pages" }
            if (page.format == DocRenderCore.RenderedPage.PNG) remember(0, OFFICE_BASE_SIDE, page)
            pdf = opened; pdfFile = preview
            aspect = page.height.toFloat() / page.width
            info = next
            return next
        } catch (failure: Throwable) { try { opened?.close() } finally { preview?.delete() }; throw failure }
    }
    private fun native(index: Int, side: Int, signal: CancellationSignal, printWidth: Int = 0, printText: ((ByteArray) -> Unit)? = null): DocRenderCore.RenderedPage =
        DocRenderCore.renderFileWithFonts(file, renderName, DocRenderCore.ViewState(index, 0, file.name), side,
            DocRenderCore.Check { signal.isCanceled }, renderingFonts, printWidth, printText).also { latestFontUsage = it.fontUsage }
    @Synchronized override fun pageAspect(index: Int, signal: CancellationSignal): Float {
        ready(signal); require(index in 0 until loadPrintInfo(signal).pageCount) { "Invalid page" }
        pdf?.let { return it.pageAspect(index, signal) }
        // Word layout keeps its reference aspect across raster eviction, zoom tiers and reader palettes.
        wordBaseSizes[index]?.let { return it.height.toFloat() / it.width }
        val page = pages[index]?.page ?: return aspect
        return page.height.toFloat() / page.width
    }
    @Synchronized override fun rasterRegions(index: Int, signal: CancellationSignal): List<RasterRegion>? {
        ready(signal); require(index in 0 until loadPrintInfo(signal).pageCount) { "Invalid page" }
        return regions[index]
    }
    @Synchronized override fun text(signal: CancellationSignal): String { ready(signal); return document.toPlainText() }
    @Synchronized override fun pageText(index: Int, signal: CancellationSignal): PageText? {
        ready(signal)
        val count = loadPrintInfo(signal).pageCount
        require(index in 0 until count) { "Invalid page" }
        textPages[index]?.let { return it }
        pdf?.let { return it.pageText(index, signal) }
        val text = DocRenderCore.textFile(file, renderName, DocRenderCore.ViewState(index, 0, file.name), count,
            DocRenderCore.Check { signal.isCanceled }, renderingFonts) ?: return null
        ready(signal)
        rememberText(index, text)
        return text
    }
    @Synchronized override fun searchPage(index: Int, query: String, remaining: Int, selected: NativePageMatchId?,
        signal: CancellationSignal): NativePageSearchResult? {
        ready(signal); require(index in 0 until loadPrintInfo(signal).pageCount) { "Invalid page" }
        return pdf?.searchPage(index, query, remaining, selected, signal)
    }
    @Synchronized override fun selectPageText(index: Int, startX: Float, startY: Float, endX: Float, endY: Float,
        signal: CancellationSignal,
    ): PageTextSelection? {
        ready(signal)
        val count = loadPrintInfo(signal).pageCount
        require(index in 0 until count) { "Invalid page" }
        if (!info.supportsPointSelection) return null
        pdf?.let { return it.selectPageText(index, startX, startY, endX, endY, signal) }
        val cached = selectionContext?.takeIf { selectionPage == index } ?: run {
            val page = pages[index]?.page
            val size = if (page != null) android.util.Size(page.width, page.height)
                else if (wordLayoutOnly && index == 0) wordBaseSizes[index] else null
            size?.let { bounds ->
                textPages[index]?.let { PageSelectionContext.fromPage(it, bounds.width.toFloat(), bounds.height.toFloat()) }
            }?.also { selectionContext = it; selectionPage = index }
        }
        val all = startX == 0f && startY == 0f && endX == 1f && endY == 1f
        val context = cached?.takeIf { if (all) it.complete else it.reusable(startX, startY, endX, endY) }
            ?: DocRenderCore.selectionFile(file, renderName, DocRenderCore.ViewState(index, 0, file.name), count,
                startX, startY, endX, endY, DocRenderCore.Check { signal.isCanceled }, renderingFonts).also {
                ready(signal)
                selectionContext = it; selectionPage = index
            }
        ready(signal)
        return context.selection(startX, startY, endX, endY)
    }
    @Synchronized override fun json(signal: CancellationSignal): String { ready(signal); return document.toJson() }
    @Synchronized override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
        renderPageObserved(index, width, settings, signal).bitmap

    @Synchronized override fun renderPrintPage(index: Int, width: Int, signal: CancellationSignal): Bitmap =
        renderPageObserved(index, width, ThemeSettings(ReadingMode.ORIGINAL), signal, false, null, null, false).bitmap

    @Synchronized override fun renderPrintPageWithText(index: Int, width: Int, monochrome: Boolean, signal: CancellationSignal): PrintPage {
        if (DocRenderCore.kind(renderName) != 1) return PrintPage(renderPrintPage(index, width, signal), null)
        var receipt: ByteArray? = null
        val rendered = renderPageObserved(index, width, ThemeSettings(ReadingMode.ORIGINAL), signal) { receipt = it }
        try {
            val text = receipt?.let { PrintTextReceipt.read(it, index, rendered.bitmap.width, rendered.bitmap.height, monochrome, rendered.bitmap::getPixel, signal::throwIfCanceled) }
            return PrintPage(rendered.bitmap, text)
        } catch (failure: Throwable) { rendered.bitmap.recycle(); throw failure }
    }

    /** Both entry points hold this session's monitor until the bitmap/report pair is complete. */
    protected fun captureSlideWorker(): (() -> Unit)? = synchronized(slideLock) {
        slideWorker?.let { worker ->
            slideWorker = null
            worker::close
        }
    }

    protected fun checkReaderDeadline(bitmap: Bitmap, deadline: Long?) {
        if (deadline != null && System.nanoTime() >= deadline) {
            bitmap.recycle()
            throw IOException("Slide request timed out")
        }
    }

    protected fun renderReaderDetail(base: WordReaderRetainedBase, region: PageRegion,
        signal: CancellationSignal, deadline: Long?): DocRenderCore.RenderedPage {
        val token = base.retained
        if (token != null) {
            val worker = slideWorker ?: throw RetainedSlideProcess.BaseUnavailable()
            return worker.detail(token, region, signal, requireNotNull(deadline))
        }
        return DocRenderCore.renderWordReader(base.full.stamp, 0, region, base, renderingFonts,
            DocRenderCore.Check { signal.isCanceled || Thread.currentThread().isInterrupted }).first
    }

    protected fun renderPageObserved(index: Int, width: Int, settings: ThemeSettings,
        signal: CancellationSignal, wordFit: Boolean = false, reader: WordReaderStamp? = null, printText: ((ByteArray?) -> Unit)? = null): RenderedFontPage =
        renderPageObserved(index, width, settings, signal, wordFit, reader, printText, true)

    private fun renderPageObserved(index: Int, width: Int, settings: ThemeSettings,
        signal: CancellationSignal, wordFit: Boolean, reader: WordReaderStamp?, printText: ((ByteArray?) -> Unit)?,
        allowAuthoredRaster: Boolean): RenderedFontPage {
        val stageProbe = OfficePageStageProbe.current()
        val stage = stageProbe?.begin(index, width, android.os.SystemClock.elapsedRealtimeNanos())
        var pendingPageBitmap: Bitmap? = null
        var pendingAuthoredRaster: AuthoredRaster? = null
        try {
            val module = DocRenderCore.retainedSlideModule
            val input = readerInput
            val retainedDeadline = if (reader?.format == OfficeReaderFormat.PPTX && input != null && module != null)
                RetainedSlideProcess.deadline() else null
            stage?.path = when { reader != null -> 4; printText != null -> 5; wordFit -> 3; else -> 1 }
            ready(signal); require(width in 1..4096 && index >= 0) { "Invalid page or preview width" }
            require(index < loadPrintInfo(signal).pageCount) { "Invalid page" }
            pdf?.let {
                stage?.path = 2
                return completedFontPage(themePage(index, it.renderPage(index, width, signal), settings, signal), null)
                    .also { stage?.status = OfficePageStageProbe.SUCCESS }
            }
            // Native tiers bound the long edge, while callers request source-pixel width.
            val baseSize = if (wordFit) wordBaseSize(index, signal) else null
            val cached = pages[index]
            val side = if (baseSize != null) wordFitRasterSide(width, baseSize.width)
                else officeRasterSide(width, cached?.page?.width ?: 0, cached?.page?.height ?: 0, aspect)
            val decisionKey = reader?.takeIf { retainedDeadline != null }?.let { DeclinedSlide(it.state.page, it.palette) }
            fun readerFull(stamp: WordReaderStamp, size: Int): Pair<DocRenderCore.RenderedPage, WordReaderRetainedBase> {
                if (retainedDeadline != null && decisionKey != declinedSlide) {
                    val worker = synchronized(slideLock) {
                        signal.throwIfCanceled()
                        slideWorker?.takeIf { it.acceptsPublication(stamp) }
                            ?: RetainedSlideProcess(requireNotNull(module), requireNotNull(input), renderingFonts, stamp)
                                .also { slideWorker = it }
                    }
                    val token = worker.full(size, signal, retainedDeadline, stamp)
                    if (token != null) {
                        val base = WordReaderRetainedBase.bindRetained(stamp, size, token)
                        return token.takePage() to base
                    }
                    signal.throwIfCanceled()
                    if (Thread.currentThread().isInterrupted || System.nanoTime() >= retainedDeadline)
                        throw InterruptedIOException("Slide decline arrived after cancellation or deadline")
                    declinedSlide = decisionKey
                }
                return DocRenderCore.renderWordReader(stamp, size, null, null, renderingFonts,
                    DocRenderCore.Check { signal.isCanceled || Thread.currentThread().isInterrupted }, retainedDeadline)
            }
            var wordBase: WordReaderRetainedBase? = null
            fun render(side: Int): DocRenderCore.RenderedPage {
                if (reader != null) {
                    val (page, base) = readerFull(reader, side)
                    wordBase = base
                    if (reader.format == OfficeReaderFormat.PPTX) {
                        rememberRegions(index, page, rememberPageText = false)
                        page.pageText?.let { rememberAdaptiveText(base, it) }
                    } else rememberRegions(index, page)
                    return page
                }
                printText?.invoke(null)
                val nativeStart = if (stage != null) {
                    stage.nativeStarted++
                    android.os.SystemClock.elapsedRealtimeNanos()
                } else 0L
                val nativePage = try {
                    native(index, side, signal, if (printText == null) 0 else width, printText)
                        .also { if (stage != null) stage.nativeCompleted++ }
                } finally {
                    if (stage != null) stage.nativeElapsedNs += android.os.SystemClock.elapsedRealtimeNanos() - nativeStart
                }
                return nativePage.also {
                    if (it.format != DocRenderCore.RenderedPage.PNG) throw IOException("Unexpected visual page encoding")
                    if (printText == null) remember(index, side, it)
                }
            }
            var reused = cached?.takeIf { reader == null && printText == null && officeRasterCanServe(it.side, side, wordFit) }
            var usedSide = reused?.side ?: side
            var page = reused?.page ?: render(usedSide)
            // A mixed-size document can differ from its first page. Upgrade at most once.
            if (page.width < width && usedSide < DocRenderCore.SIDE_LIMIT) {
                usedSide = DocRenderCore.SIDE_LIMIT
                page = render(usedSide)
                reused = null
            }
            stage?.let {
                it.finalHitKnown = true
                it.finalHit = reused != null
                it.side = usedSide
            }
            // Fresh cacheable-path renders already recorded this metadata, including oversize PNGs.
            if (reused != null || printText != null) rememberRegions(index, page)
            latestFontUsage = page.fontUsage
            val data = page.cachedBytes()
            val cacheable = allowAuthoredRaster && reader == null && printText == null && !wordFit && DocRenderCore.kind(renderName) == 2
            // Observe the retained receipt without adding an LRU touch after the normal hit decision.
            val retained = if (cacheable) pages.entries.firstOrNull { it.key == index }?.value
                ?.takeIf { it.page === page && it.side == usedSide } else null
            val saved = authoredRaster
            if (saved != null && pages.values.none { it === saved.receipt }) clearAuthoredRaster()
            val reusable = authoredRaster?.takeIf { retained === it.receipt && it.requestedWidth == width && it.side == usedSide }
            val copied = reusable?.let { copyAuthoredRaster(it.bitmap, signal, stage, copyIn = false) }
            pendingPageBitmap = copied
            if (reusable != null && copied == null) clearAuthoredRaster()
            val bitmap = if (copied != null) {
                stage?.let {
                    it.authoredRasterHit = true
                    it.pngBytes = data.size
                    it.sample = requireNotNull(reusable).geometry.sample
                }
                pageRasters[index] = requireNotNull(reusable).geometry
                copied
            } else {
                val actual = width.coerceAtMost(DocRenderCore.SIDE_LIMIT)
                val options = BitmapFactory.Options()
                while (page.width / (options.inSampleSize.coerceAtLeast(1) * 2) >= actual) options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
                val decodeStart = if (stage != null) {
                    stage.pngBytes = data.size
                    stage.sample = options.inSampleSize.coerceAtLeast(1)
                    stage.decodeAttempted = true
                    android.os.SystemClock.elapsedRealtimeNanos()
                } else 0L
                val decoded = try { BitmapFactory.decodeByteArray(data, 0, data.size, options) }
                finally { if (stage != null) stage.decodeElapsedNs = android.os.SystemClock.elapsedRealtimeNanos() - decodeStart }
                    ?: throw IOException("Cannot decode the rendered page")
                stage?.let {
                    it.decodeCompleted = true
                    it.decodedWidth = decoded.width; it.decodedHeight = decoded.height
                    it.decodedConfig = decoded.config?.ordinal ?: -1
                    it.decodedDensity = decoded.density; it.decodedAllocationBytes = decoded.allocationByteCount
                }
                val decodedWidth = decoded.width; val decodedHeight = decoded.height
                val rendered = if (decoded.width > actual) {
                    val scaleStart = if (stage != null) {
                        stage.scaleAttempted = true
                        android.os.SystemClock.elapsedRealtimeNanos()
                    } else 0L
                    try {
                        val scaled = try {
                            Bitmap.createScaledBitmap(decoded, actual, maxOf(1, (decoded.height.toLong() * actual / decoded.width).toInt()), true)
                        } finally { if (stage != null) stage.scaleElapsedNs = android.os.SystemClock.elapsedRealtimeNanos() - scaleStart }
                        stage?.let { it.scaleCompleted = true; it.separateScaledBitmap = scaled !== decoded }
                        scaled
                    } finally { decoded.recycle() }
                } else decoded
                pageRasters[index] = PageRaster(usedSide, page.width, page.height, options.inSampleSize.coerceAtLeast(1),
                    decodedWidth, decodedHeight, rendered.width, rendered.height, page.cachedShadowBytes() != null)
                rendered
            }
            while (pageRasters.size > 3) pageRasters.remove(pageRasters.keys.first())
            pendingPageBitmap = bitmap
            if (retained != null && copied == null) {
                pendingAuthoredRaster = prepareAuthoredRaster(retained, width, usedSide,
                    requireNotNull(pageRasters[index]), bitmap, signal, stage)
            }
            val result = completedFontPage(
                completePage(themePage(index, bitmap, settings, signal), page.note, signal), page.fontUsage, wordBase)
            pendingPageBitmap = result.bitmap
            checkReaderDeadline(result.bitmap, retainedDeadline)
            stage?.let {
                it.outputWidth = result.bitmap.width; it.outputHeight = result.bitmap.height
                it.outputConfig = result.bitmap.config?.ordinal ?: -1
                it.outputDensity = result.bitmap.density; it.outputAllocationBytes = result.bitmap.allocationByteCount
                it.status = OfficePageStageProbe.SUCCESS
            }
            pendingAuthoredRaster?.let { candidate ->
                ready(signal)
                // A virtual theme/completion may have reentered the session. Recheck exact ownership and room.
                if (pages.values.any { it === candidate.receipt } &&
                    pages.values.sumOf { it.page.encodedBytes().toLong() } + candidate.bitmap.allocationByteCount <= 4L * 1024 * 1024) {
                    clearAuthoredRaster()
                    authoredRaster = candidate
                    pendingAuthoredRaster = null
                    stage?.authoredRasterStored = true
                }
            }
            pendingPageBitmap = null // Transfer only after completion and diagnostic metadata succeed.
            return result
        } catch (failure: Throwable) {
            pendingPageBitmap?.takeUnless { it.isRecycled }?.recycle()
            stage?.status = if (signal.isCanceled || failure is android.os.OperationCanceledException ||
                failure is java.util.concurrent.CancellationException || failure is InterruptedIOException)
                OfficePageStageProbe.CANCELLED else OfficePageStageProbe.FAILED
            throw failure
        } finally {
            pendingAuthoredRaster?.bitmap?.recycle()
            if (stage != null) stageProbe?.finish(stage, android.os.SystemClock.elapsedRealtimeNanos())
        }
    }
    /** Transfer bitmap ownership only after the result allocation succeeds. */
    private fun completedFontPage(bitmap: Bitmap, fontUsage: DocumentFontUsage?, wordBase: WordReaderRetainedBase? = null): RenderedFontPage {
        try {
            return RenderedFontPage(bitmap, fontUsage, wordBase)
        } catch (failure: Throwable) {
            if (!bitmap.isRecycled) bitmap.recycle()
            throw failure
        }
    }

    @Synchronized override fun themePage(index: Int, bitmap: Bitmap, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
        try {
            ready(signal); require(index in 0 until loadPrintInfo(signal).pageCount) { "Invalid page" }
            ready(signal)
            return bitmap
        } catch (failure: Throwable) { if (!bitmap.isRecycled) bitmap.recycle(); throw failure }
    }

    @Synchronized override fun pageThemeContext(index: Int, settings: ThemeSettings, signal: CancellationSignal): RegionThemeContext? {
        ready(signal)
        return null
    }

    /** The caller owns the temporary coverage mask used by covers and diagnostics. */
    @Synchronized override fun pageShadow(index: Int, bitmap: Bitmap, signal: CancellationSignal): Bitmap? {
        ready(signal)
        val raster = pageRasters[index]?.takeIf { it.shadow } ?: return null
        // Oversize receipts are not retained outside the existing 4MiB cache. Recreate
        // only when a caller explicitly requests its mask, at the exact original native tier.
        val page = pages[index]?.takeIf { it.side == raster.side }?.page
            ?: native(index, raster.side, signal)
        if (page.width != raster.nativeWidth || page.height != raster.nativeHeight || page.cachedShadowBytes() == null)
            throw IOException("Shadow coverage changed from the rendered page")
        return decodeShadow(page, raster.sample, raster.decodedWidth, raster.decodedHeight,
            raster.width, raster.height, bitmap.width, bitmap.height, signal)
    }

    private fun decodeShadow(page: DocRenderCore.RenderedPage, sample: Int, decodedWidth: Int, decodedHeight: Int,
        width: Int, height: Int, finalWidth: Int, finalHeight: Int, signal: CancellationSignal): Bitmap? {
        val data = page.cachedShadowBytes() ?: return null
        signal.throwIfCanceled()
        val decoded = BitmapFactory.decodeByteArray(data, 0, data.size,
            BitmapFactory.Options().apply { inSampleSize = sample }) ?: throw IOException("Cannot decode shadow coverage")
        var mask: Bitmap? = null
        try {
            if (decoded.width != decodedWidth || decoded.height != decodedHeight)
                throw IOException("Shadow coverage sampling changed")
            mask = decoded.extractAlpha()
        } finally { decoded.recycle() }
        try {
            fun scale(w: Int, h: Int) {
                val previous = requireNotNull(mask)
                if (previous.width != w || previous.height != h) {
                    val scaled = Bitmap.createScaledBitmap(previous, w, h, true)
                    if (scaled !== previous) previous.recycle()
                    mask = scaled
                }
                signal.throwIfCanceled()
            }
            // Match the page decoder and then any additional reader memory-budget scaling.
            scale(width, height)
            scale(finalWidth, finalHeight)
            return requireNotNull(mask).also { mask = null }
        } finally { mask?.recycle() }
    }
    @Synchronized override fun renderRegion(index: Int, region: PageRegion, settings: ThemeSettings, signal: CancellationSignal): Bitmap? {
        val raster = renderRegionRaster(index, region, signal, withShadow = false) ?: return null
        return completePage(raster.bitmap, raster.note, signal)
    }

    internal class RegionRaster(val bitmap: Bitmap, val shadow: Bitmap?, val regions: List<RasterRegion>?, val note: String)

    /** One native region render; its semantic mask remains paired with the exact raw pixels. */
    @Synchronized override fun renderRegionRaster(index: Int, region: PageRegion, signal: CancellationSignal,
        withShadow: Boolean): RegionRaster? {
        ready(signal); require(index in 0 until loadPrintInfo(signal).pageCount) { "Invalid page" }
        if (pdf != null) return null
        val page = DocRenderCore.renderRegionFileWithFonts(file, renderName, DocRenderCore.ViewState(index, 0, file.name),
            region, DocRenderCore.Check { signal.isCanceled }, renderingFonts).also { latestFontUsage = it.fontUsage }
        return decodeRegionRaster(page, region, signal, withShadow)
    }

    protected fun decodeRegionRaster(page: DocRenderCore.RenderedPage, region: PageRegion,
        signal: CancellationSignal, withShadow: Boolean): RegionRaster {
        signal.throwIfCanceled()
        val data = page.cachedBytes()
        val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size) ?: throw IOException("Cannot decode the rendered region")
        try {
            signal.throwIfCanceled()
            if (bitmap.width != region.width || bitmap.height != region.height) throw IOException("Rendered region dimensions changed")
        } catch (failure: Throwable) { bitmap.recycle(); throw failure }
        // Region receipts already carry image enclosures transformed into this raster.
        // Do not replace full-page geometry/cache entries with a viewport's dimensions.
        try {
            val shadow = if (withShadow) decodeShadow(page, 1, region.width, region.height, region.width, region.height,
                region.width, region.height, signal) else null
            return RegionRaster(bitmap, shadow, page.rasterRegions, page.note)
        } catch (failure: Throwable) { bitmap.recycle(); throw failure }
    }
    // Publish the receipt note only after decoding and cancellation checks succeed.
    protected fun completePage(bitmap: Bitmap, note: String, signal: CancellationSignal): Bitmap {
        try {
            ready(signal)
            info = info.withPageNote(note)
            return bitmap
        } catch (failure: Throwable) {
            if (!bitmap.isRecycled) bitmap.recycle()
            throw failure
        }
    }
    private fun rememberRegions(index: Int, page: DocRenderCore.RenderedPage, rememberPageText: Boolean = true) {
        regions[index] = page.rasterRegions
        while (regions.size > 3) regions.remove(regions.keys.first())
        if (rememberPageText) page.pageText?.let { rememberText(index, it) }
    }
    private fun rememberText(index: Int, text: PageText) {
        textPages[index] = text
        while (textPages.size > 3) textPages.remove(textPages.keys.first())
    }
    protected fun wordBaseSize(index: Int, signal: CancellationSignal): android.util.Size {
        wordBaseSizes[index]?.let { return it }
        val base = pages[index]?.takeIf { it.side == OFFICE_BASE_SIDE }?.page ?: native(index, OFFICE_BASE_SIDE, signal)
        if (base.format != DocRenderCore.RenderedPage.PNG) throw IOException("Unexpected visual page encoding")
        remember(index, OFFICE_BASE_SIDE, base)
        return wordBaseSizes.getValue(index)
    }

    private fun clearAuthoredRaster() {
        val old = authoredRaster
        authoredRaster = null
        old?.bitmap?.recycle()
    }

    /** Only ordinary software ARGB copies are admitted; unsupported shapes use the existing decoder. */
    private fun copyAuthoredRaster(source: Bitmap, signal: CancellationSignal, stage: OfficePageStageProbe.Call?,
        copyIn: Boolean): Bitmap? {
        ready(signal)
        if (source.isRecycled || source.config != Bitmap.Config.ARGB_8888) return null
        var result: Bitmap? = null
        if (copyIn) stage?.copyInAttempted = true else stage?.copyOutAttempted = true
        val start = if (stage != null) android.os.SystemClock.elapsedRealtimeNanos() else 0L
        try {
            try {
                result = source.copy(Bitmap.Config.ARGB_8888, source.isMutable)
                if (result != null) {
                    if (copyIn) stage?.copyInCompleted = true else stage?.copyOutCompleted = true
                }
            } catch (_: OutOfMemoryError) { /* Optional copy; the original decode path remains available. */ }
            finally {
                if (stage != null) {
                    val elapsed = android.os.SystemClock.elapsedRealtimeNanos() - start
                    if (copyIn) stage.copyInElapsedNs = elapsed else stage.copyOutElapsedNs = elapsed
                }
            }
            ready(signal)
            val copy = result ?: return null
            copy.density = source.density
            if (copy === source || copy.width != source.width || copy.height != source.height ||
                copy.config != source.config || copy.isMutable != source.isMutable ||
                copy.colorSpace != source.colorSpace || copy.hasAlpha() != source.hasAlpha() ||
                copy.isPremultiplied != source.isPremultiplied) return null
            result = null
            return copy
        } finally {
            // Defensive identity check: an observation failure must never recycle the caller's source.
            result?.takeIf { it !== source }?.recycle()
        }
    }

    /** Build a private authored snapshot before virtual theming; publication is a separate successful step. */
    private fun prepareAuthoredRaster(receipt: CachedPage, width: Int, side: Int, geometry: PageRaster,
        source: Bitmap, signal: CancellationSignal, stage: OfficePageStageProbe.Call?): AuthoredRaster? {
        ready(signal)
        val encoded = pages.values.sumOf { it.page.encodedBytes().toLong() }
        if (pages.values.none { it === receipt } || encoded + source.allocationByteCount > 4L * 1024 * 1024) return null
        clearAuthoredRaster()
        val copy = copyAuthoredRaster(source, signal, stage, copyIn = true) ?: return null
        var prepared = false
        try {
            ready(signal)
            // Actual copy allocation may differ; admission cannot evict an encoded receipt.
            if (encoded + copy.allocationByteCount > 4L * 1024 * 1024) return null
            val candidate = AuthoredRaster(receipt, width, side, geometry, copy)
            prepared = true
            return candidate
        } catch (_: OutOfMemoryError) { return null /* Optional wrapper allocation. */ }
        finally { if (!prepared) copy.recycle() }
    }


    private fun remember(index: Int, side: Int, page: DocRenderCore.RenderedPage) {
        clearAuthoredRaster() // Encoded insertion/eviction always has priority within the same 4MiB total.
        rememberRegions(index, page)
        if (side == OFFICE_BASE_SIDE && DocRenderCore.kind(renderName) == 1) {
            wordBaseSizes[index] = android.util.Size(page.width, page.height)
            while (wordBaseSizes.size > DocRenderCore.PAGE_LIMIT) wordBaseSizes.remove(wordBaseSizes.keys.first())
        }
        if (page.encodedBytes() > 4 * 1024 * 1024) return
        pages[index] = CachedPage(side, page)
        while (pages.size > 3 || pages.values.sumOf { it.page.encodedBytes() } > 4 * 1024 * 1024) pages.remove(pages.keys.first())
    }
    protected fun observedFontUsage(preferredPage: Int): DocumentFontUsage? {
        latestFontUsage?.takeIf { it.page == preferredPage }?.let { return it }
        // Observe the existing page cache without changing raster eviction order or starting layout.
        return pages.entries.firstOrNull { it.key == preferredPage }?.value?.page?.fontUsage
            ?.takeIf { it.page == preferredPage } ?: latestFontUsage
    }
    protected fun ready(signal: CancellationSignal) { signal.throwIfCanceled(); check(!closed) { "Document is closed" } }
    @Synchronized override fun close() {
        if (closed) return
        clearAuthoredRaster()
        closed = true; pages.clear(); wordBaseSizes.clear(); pageRasters.clear(); regions.clear(); textPages.clear(); sheetViewport = null; sheetRegions = null
        latestFontUsage = null
        adaptiveText.clear(); adaptiveSelection = null
        selectionContext = null; selectionPage = -1
        val workbook = sheets; sheets = null
        val print = pdf; pdf = null
        val preview = pdfFile; pdfFile = null
        val fonts = fontOwner; fontOwner = null
        var failure: Throwable? = null
        fun release(action: () -> Unit) { try { action() } catch (error: Throwable) {
            if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error)
        } }
        release { captureSlideWorker()?.invoke() }
        readerInput = null
        release { workbook?.close() }; release { print?.close() }
        release { preview?.delete() }; release { fonts?.close() }
        failure?.let { throw it }
    }
}

/** Native page notes repeat shared clauses; retain each clause once across pages and regions. */
internal fun DocumentInfo.withPageNote(note: String): DocumentInfo {
    val seen = warnings.flatMap { it.split(';') }.map { it.trim() }.filter { it.isNotEmpty() }.toMutableSet()
    val added = note.split(';').map { it.trim() }.filter { it.isNotEmpty() && seen.add(it) }
    return if (added.isEmpty()) this else copy(warnings = warnings + added.joinToString("; "))
}
