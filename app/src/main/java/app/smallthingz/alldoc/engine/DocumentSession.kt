package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.os.CancellationSignal
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.core.takeScalarSafe
import app.smallthingz.alldoc.fonts.DocumentFontSnapshot
import app.smallthingz.alldoc.fonts.DocumentFontUsage
import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import app.smallthingz.alldoc.theme.RegionThemeContext
import java.io.Closeable
import java.io.Writer

data class DocumentInfo(
    val title: String,
    val mimeType: String,
    val format: String,
    val pageCount: Int,
    val textAvailable: Boolean,
    val fidelity: String,
    val warnings: List<String> = emptyList(),
    val reflowable: Boolean = false,
    val supportsMargins: Boolean = false,
    val supportsOutline: Boolean = false,
    val supportsNotes: Boolean = false,
    /** One semantic document, displayed as a virtualized flow rather than artificial pages. */
    val continuous: Boolean = false,
    val supportsSheets: Boolean = false,
    val supportsPointSelection: Boolean = false,
    /** Measured page search; query-specific sources need not provide pageText geometry. */
    val supportsPageSearch: Boolean = false,
    /** File-backed complete text: use page geometry/search and streamed exports, never one String. */
    val windowedText: Boolean = false,
    /** Bounded authored page metadata; may explicitly lack measured selection/search geometry. */
    val supportsPageText: Boolean = supportsPageSearch || !supportsPointSelection && textAvailable,
    /** Query-specific platform matches with opaque IDs, independent of pageText geometry. */
    val nativePageSearch: Boolean = false,
    val supportsRenderedLabels: Boolean = false,
)

/** One measured page fragment of a complete global UTF-16 match. */
data class DocumentTextMatch(val page: Int, val start: Int, val end: Int,
    val sourceStart: Long, val sourceEnd: Long)

/** selectedOrdinal is zero-based; it is meaningful only when selected is non-null. */
data class DocumentTextSearchResult(val totalCount: Long, val selectedOrdinal: Long,
    val selected: DocumentTextMatch?)

/** The caller owns the bitmap and publishes its bitmap-normalized label layout with it. */
data class RenderedLabelPage(val bitmap: Bitmap, val labels: PageText)

data class DocumentOutlineEntry(val title: String, val page: Int, val level: Int = 0)

/** Blocking operations: callers must use a worker and retain the session until completion. */
interface DocumentSession : Closeable {
    val info: DocumentInfo
    /** When set, a settled reader fit uses the requested width up to this renderer's limit. */
    val fittedPageRasterWidthLimit: Int? get() = null
    /** Cache-only, nonblocking proof that this owned bitmap already matches a larger page request. */
    fun matchesCachedPageRaster(index: Int, bitmap: Bitmap, width: Int): Boolean = false
    /** An uncropped page can draw its final appearance directly from semantic content. */
    val rendersPageAppearanceDirectly: Boolean get() = false
    /** Direct bounded detail for PAGE exports; no full-page enlargement substitute. */
    val supportsPageRegions: Boolean get() = false
    /** Text/JSON fidelity may differ from the original-layout page renderer. No extraction is performed. */
    val textInfo: DocumentInfo get() = info
    fun workbook(signal: CancellationSignal): WorkbookInfo? { signal.throwIfCanceled(); return null }
    fun sheetGeometry(index: Int, signal: CancellationSignal): SheetGeometry? { signal.throwIfCanceled(); return null }
    fun sheetText(range: SheetCellRange, signal: CancellationSignal): String? { signal.throwIfCanceled(); return null }
    fun renderSheet(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
        throw UnsupportedOperationException("Worksheet view unavailable")
    fun sheetRasterRegions(viewport: SheetViewport, signal: CancellationSignal): List<RasterRegion>? {
        signal.throwIfCanceled(); return null
    }
    /** Worker-only; release optional resident state before export or when the reader is hidden. */
    fun pauseSheets() = Unit
    /** Resolve print pagination on a worker; worksheet opening may deliberately leave pageCount at zero. */
    fun printInfo(signal: CancellationSignal): DocumentInfo {
        val count = pageCount(signal)
        return info.copy(pageCount = count)
    }
    fun pageCount(signal: CancellationSignal): Int { signal.throwIfCanceled(); return info.pageCount }
    /** Height / width without rendering; formats without cheap geometry use a paper-shaped placeholder. */
    fun pageAspect(index: Int, signal: CancellationSignal): Float { signal.throwIfCanceled(); return 1.4142135f }
    /** Reader geometry can share its first layout with the requested appearance. Other formats
     * retain their existing geometry route; export callers keep the appearance-free overload. */
    fun pageAspect(index: Int, appearance: ThemeSettings, signal: CancellationSignal): Float = pageAspect(index, signal)
    /** Worker-only bounded page metadata. Its explicit scope distinguishes measured runs from
     * whole-page authored text; null means this page metadata is unsupported. */
    fun pageText(index: Int, signal: CancellationSignal): PageText? { signal.throwIfCanceled(); return null }
    /** Explicit reader selection only. A null result leaves the ordinary page rendered. */
    fun renderPageWithLabels(index: Int, width: Int, appearance: ThemeSettings,
        signal: CancellationSignal): RenderedLabelPage? { signal.throwIfCanceled(); return null }
    /** Worker-only located platform matches; null means unsupported, not an empty search. */
    fun searchPage(index: Int, query: String, remaining: Int, selected: NativePageMatchId?,
        signal: CancellationSignal): NativePageSearchResult? { signal.throwIfCanceled(); return null }
    fun selectPageText(index: Int, startX: Float, startY: Float, endX: Float, endY: Float,
        signal: CancellationSignal): PageTextSelection? { signal.throwIfCanceled(); return null }
    /** Complete normalized raster enclosures, at most RasterRegion.LIMIT; null if unknown or unsupported.
     * Query on a worker after rendering when the format derives hints from its display list. */
    fun rasterRegions(index: Int, signal: CancellationSignal): List<RasterRegion>? { signal.throwIfCanceled(); return null }
    fun outline(signal: CancellationSignal): List<DocumentOutlineEntry> { signal.throwIfCanceled(); return emptyList() }
    fun notes(signal: CancellationSignal): DocumentNotes { signal.throwIfCanceled(); return DocumentNotes() }
    fun bodyText(signal: CancellationSignal): String = text(signal)
    fun bodyTextPrefix(limit: Int, signal: CancellationSignal): String = bodyText(signal).takeScalarSafe(limit)
    fun markdown(signal: CancellationSignal): MarkdownDocument? { signal.throwIfCanceled(); return null }
    fun text(signal: CancellationSignal): String
    fun json(signal: CancellationSignal): String
    /** Worker-only streaming output. The caller owns flushing/closing the writer. */
    fun writeText(writer: Writer, signal: CancellationSignal) { signal.throwIfCanceled(); writer.write(text(signal)); signal.throwIfCanceled() }
    fun writeJson(writer: Writer, signal: CancellationSignal) { signal.throwIfCanceled(); writer.write(json(signal)); signal.throwIfCanceled() }
    /** Whole-document literal search with a zero-based cyclic ordinal; null means unsupported. */
    fun findText(query: String, ordinal: Long, signal: CancellationSignal): DocumentTextSearchResult? {
        signal.throwIfCanceled(); return null
    }
    fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap
    /** Draw the source plane, optionally preparing trusted generated paint for the later theme pass. */
    fun renderDiagramSourceBeforeTheme(index: Int, width: Int, appearance: ThemeSettings, signal: CancellationSignal): Bitmap? = null
    /** Themes a caller-owned full page after margin detection, using the same policy as native detail. */
    fun themePage(index: Int, bitmap: Bitmap, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
        themed(bitmap, settings, signal, rasterRegionsFor(index, settings, signal))
    /** Snapshot the just-themed page's policy without rendering or rebuilding it. */
    fun pageThemeContext(index: Int, settings: ThemeSettings, signal: CancellationSignal): RegionThemeContext? {
        signal.throwIfCanceled(); return null
    }
    /** Optional native-detail viewport. Null means this source has no region renderer. */
    fun renderRegion(index: Int, region: PageRegion, settings: ThemeSettings, signal: CancellationSignal): Bitmap? {
        signal.throwIfCanceled(); return null
    }
    /** A retained base page supplies its exact policy even after an engine's one-entry cache changes. */
    fun renderRegionWithContext(index: Int, region: PageRegion, settings: ThemeSettings, signal: CancellationSignal,
        context: RegionThemeContext?): Bitmap? = renderRegion(index, region, settings, signal)
    /** Optional original-color top viewport for a continuous document; never a cropped export. */
    fun renderCover(index: Int, width: Int, height: Int, signal: CancellationSignal): Bitmap? { signal.throwIfCanceled(); return null }
    fun renderPrintPage(index: Int, width: Int, signal: CancellationSignal): Bitmap =
        renderPage(index, width, ThemeSettings(ReadingMode.ORIGINAL), signal)

    /** Session decorators delegate this operation together with the rendering session they own. */
    fun renderPrintPageWithText(index: Int, width: Int, monochrome: Boolean, signal: CancellationSignal): PrintPage =
        PrintPage(renderPrintPage(index, width, signal), null)
}

/** Optional worker-only replacement capability. Unsupported engines do not implement it.
 * The generation is immutable for this session, including exports that retain it.
 * Preparation consumes fonts immediately, including failure/cancellation. It leaves this
 * session unchanged and returns one independently owned, fully prepared replacement. */
internal interface DocumentFontRefreshableSession {
    val documentFontGeneration: String
    fun prepareFontRefresh(fonts: DocumentFontSnapshot, signal: CancellationSignal): PreparedFontSession
}

/** Factory return transfers ownership here; Main delivery does not. A stale/cancelled
 * recipient closes the candidate, while adoption transfers the session exactly once. */
internal class PreparedFontSession(
    session: DocumentSession,
    val info: DocumentInfo,
    val fontGeneration: String,
) : Closeable {
    private var owned: DocumentSession? = session
    val session: DocumentSession @Synchronized get() = checkNotNull(owned) { "Prepared session already transferred or closed" }
    @Synchronized fun takeSession(): DocumentSession = session.also { owned = null }
    override fun close() {
        val abandoned = synchronized(this) { owned.also { owned = null } }
        abandoned?.close()
    }
}

/** Caller owns bitmap. The optional immutable report belongs to this same page render;
 * null means exact page usage is unavailable, not permission to attach a later observation. */
internal data class RenderedFontPage(val bitmap: Bitmap, val fontUsage: DocumentFontUsage?,
    val wordBase: app.smallthingz.alldoc.render.WordReaderRetainedBase? = null)

internal interface AdaptiveSlideTextRenderer {
    fun pageText(base: app.smallthingz.alldoc.render.WordReaderRetainedBase, signal: CancellationSignal): PageText?
    fun selectPageText(base: app.smallthingz.alldoc.render.WordReaderRetainedBase, startX: Float, startY: Float,
        endX: Float, endY: Float, signal: CancellationSignal): PageTextSelection?
}

internal interface WordDisplayRenderer {
    /** Snapshot the exact retained owner on the state thread. Run retirement on a cleanup thread. */
    fun captureSlideRetirement(): (() -> Unit)? = null
    val readerFormat get() = app.smallthingz.alldoc.render.OfficeReaderFormat.WORD
    fun readerBase(index: Int, width: Int, settings: ThemeSettings, generation: Long,
        fit: Boolean, signal: CancellationSignal): RenderedFontPage
    fun readerDetail(base: app.smallthingz.alldoc.render.WordReaderRetainedBase, region: PageRegion, signal: CancellationSignal): Bitmap
}

/** Optional worker-only atomic render result; implementations keep render and metadata capture
 * under the same session lock. This adds no layout or separate reporter query. */
internal interface DocumentFontPageRenderingSession {
    val officeDisplayRenderer: WordDisplayRenderer? get() = wordFitRenderer as? WordDisplayRenderer
    val wordFitRenderer: WordFitPageRenderer? get() = null
    fun renderPageWithFontUsage(index: Int, width: Int, settings: ThemeSettings,
        signal: CancellationSignal): RenderedFontPage
}

/** Reader fit uses one reference raster size for both layout and native tier selection. */
internal interface WordFitPageRenderer {
    fun fitPageAspect(index: Int, signal: CancellationSignal): Float
    fun renderFitPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): RenderedFontPage
}

/** Optional worker-only observation of a layout that actually ran. Null is unavailable;
 * this does not request a render, inspect every page, or enumerate glyph fallback fonts. */
internal interface DocumentFontReportingSession {
    fun documentFontUsage(signal: CancellationSignal): DocumentFontUsage?
    /** Prefer an existing observation for this page; fallback retains its actual observed page. */
    fun documentFontUsage(preferredPage: Int, signal: CancellationSignal): DocumentFontUsage? =
        documentFontUsage(signal)
}
