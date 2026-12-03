package app.smallthingz.alldoc.engine

import android.content.Context
import android.graphics.Bitmap
import android.os.CancellationSignal
import app.smallthingz.alldoc.core.Document
import app.smallthingz.alldoc.fonts.DocumentFontSnapshot
import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.RegionThemeContext
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.IOException
import java.lang.ref.WeakReference
import kotlin.math.ceil

internal const val DIAGRAM_PAGE_RASTER_WIDTH_LIMIT = 1600

/** A single complete diagram page. Parsing and rasterization are worker-only and fully offline. */
internal class DiagramSession(context: Context, name: String, mime: String, document: Document,
    signal: CancellationSignal,
    private val renderDiagram: ((Context, String, String, CancellationSignal) -> DiagramGraphic)? = null,
    fonts: DocumentFontSnapshot? = null,
    preparedDiagramFonts: DiagramFontPlan? = null,
    // Internal dependency seam; the created owner has this document session's lifetime.
    nativeSessionFactory: ((Context) -> NativeDiagramRenderSession)? = null,
) : DocumentSession, NativeDiagramSessionOwner {
    private val source = document.copy(markdown = null)
    private val appContext = context.applicationContext
    private val sourceText = requireNotNull(document.markdown).plainText
    private val engine = if (document.format == "graphviz") "dot" else "mermaid"
    private var closed = false
    private var cached: DiagramGraphic? = null
    private var cachedPaper: DiagramReaderPaper? = null
    private val vectorSource = Any()
    private class VectorPaint(val owner: Any, val paper: DiagramReaderPaper?)
    private var rasterVectorPaint: VectorPaint? = null
    private var rasterIdentity: WeakReference<Bitmap>? = null
    private var themeContext: RegionThemeContext? = null
    private var themeContextSettings: ThemeSettings? = null
    init { signal.throwIfCanceled() }
    override val info = DocumentInfo(name, mime, document.format, 1, true, "DIAGRAM",
        document.warnings, supportsPageText = false, supportsRenderedLabels = renderDiagram == null)
    override val textInfo get() = info.copy(fidelity = "SOURCE_TEXT")
    private val nativeDiagrams = if (renderDiagram == null)
        nativeSessionFactory?.invoke(appContext) ?: NativeDiagramRenderSession(appContext, fonts, preparedPlan = preparedDiagramFonts) else null
    override val nativeDiagramSession get() = nativeDiagrams
    override val fittedPageRasterWidthLimit = if (renderDiagram == null) DIAGRAM_PAGE_RASTER_WIDTH_LIMIT else null

    @Synchronized override fun bodyText(signal: CancellationSignal): String { ready(signal); return source.toPlainText() }
    @Synchronized override fun text(signal: CancellationSignal): String { ready(signal); return source.toPlainText() }
    @Synchronized override fun json(signal: CancellationSignal): String { ready(signal); return source.toJson() }
    @Synchronized override fun pageCount(signal: CancellationSignal): Int { ready(signal); return 1 }
    @Synchronized override fun pageAspect(index: Int, signal: CancellationSignal): Float {
        ready(signal); require(index == 0) { "Invalid diagram page" }
        val graphic = cached ?: graphic(signal)
        return graphic.height / graphic.width
    }
    @Synchronized override fun pageAspect(index: Int, appearance: ThemeSettings, signal: CancellationSignal): Float {
        ready(signal); require(index == 0) { "Invalid diagram page" }
        val graphic = graphic(signal, appearance)
        return graphic.height / graphic.width
    }
    @Synchronized override fun rasterRegions(index: Int, signal: CancellationSignal): List<RasterRegion> {
        ready(signal); require(index == 0) { "Invalid diagram page" }
        return emptyList()
    }
    @Synchronized override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
        val bitmap = rasterSource(index, width, settings, signal)
        return themePage(index, bitmap, settings, signal)
    }

    @Synchronized override fun renderDiagramSourceBeforeTheme(index: Int, width: Int, appearance: ThemeSettings,
        signal: CancellationSignal): Bitmap? =
        if (appearance.mode == ReadingMode.ADAPTIVE) rasterSource(index, width, appearance, signal) else null

    private fun rasterSource(index: Int, width: Int, appearance: ThemeSettings, signal: CancellationSignal): Bitmap {
        ready(signal); require(index == 0 && width in 1..4096) { "Invalid diagram page or preview width" }
        rasterIdentity = null
        rasterVectorPaint = null
        themeContext = null
        themeContextSettings = null
        val graphic = graphic(signal, appearance)
        val actualWidth = minOf(width, DIAGRAM_PAGE_RASTER_WIDTH_LIMIT)
        val height = ceil(actualWidth.toDouble() * graphic.height / graphic.width).toLong().coerceAtLeast(1)
        if (height > 8192 || actualWidth.toLong() * height > 8_000_000L)
            throw IOException("This diagram exceeds its image size limit. Export its source text or JSON instead.")
        val bitmap = graphic.raster(actualWidth, signal, appearance)
        rasterIdentity = try { WeakReference(bitmap) } catch (_: OutOfMemoryError) { null }
        rasterVectorPaint = try {
            if (rasterIdentity != null) VectorPaint(vectorSource, graphic.appliedReaderPaper) else null
        } catch (_: OutOfMemoryError) { rasterIdentity = null; null }
        return bitmap
    }

    @Synchronized override fun renderPageWithLabels(index: Int, width: Int, appearance: ThemeSettings,
        signal: CancellationSignal): RenderedLabelPage? {
        ready(signal); require(index == 0 && width in 1..DIAGRAM_PAGE_RASTER_WIDTH_LIMIT)
        if (!info.supportsRenderedLabels) return null
        val paper = DiagramReaderPaper.from(appearance)
        val cohort = DiagramReaderCohort.resolve(sourceText, engine, DiagramSelectionMode.NONE, paper)
        val fitted = if (cohort.paper != null) graphic(signal, appearance) else null
        // Declined automatic DOT paint uses the ordinary fit. Explicit Copy still requests
        // its selected SVG and geometry, just as it does in Original appearance.
        val request = if (fitted != null && (engine != "dot" || fitted.appliedReaderPaper != null)) fitted.retain()
            else requireNotNull(nativeDiagrams).render(sourceText, engine, signal, DiagramSelectionMode.SELECTION)
        var output: RenderedLabelPage? = null
        try {
            return request.use { graphic ->
                val raster = graphic.rasterWithLabels(width, signal, appearance)
                try {
                    val labels = raster.labels ?: return@use null
                    ready(signal)
                    RenderedLabelPage(raster.bitmap, labels).also { output = it }
                } finally {
                    if (output == null) raster.bitmap.recycle()
                }
            }
        } catch (failure: Throwable) {
            output?.bitmap?.recycle()
            throw failure
        }
    }

    @Synchronized override fun themePage(index: Int, bitmap: Bitmap, settings: ThemeSettings,
        signal: CancellationSignal): Bitmap {
        themeContext = null
        themeContextSettings = null
        try {
            ready(signal); require(index == 0) { "Invalid diagram page" }
            // A resized or copied bitmap no longer proves the SVG viewport used for layout.
            // Retained fits from this source keep their own dimensions across later renders.
            val context = if (rasterIdentity?.get() === bitmap && validViewport(bitmap.width, bitmap.height)) {
                try {
                    RegionThemeContext(settings, bitmap.width, bitmap.height, null, null, false,
                        null, null, emptyArray(), null, vectorSource = rasterVectorPaint)
                } catch (_: OutOfMemoryError) { null }
            } else null
            ready(signal)
            themeContext = context
            themeContextSettings = settings.takeIf { context != null }
            return bitmap
        } catch (failure: Throwable) {
            if (rasterIdentity?.get() === bitmap) rasterIdentity = null
            if (!bitmap.isRecycled) bitmap.recycle()
            throw failure
        }
    }

    @Synchronized override fun pageThemeContext(index: Int, settings: ThemeSettings,
        signal: CancellationSignal): RegionThemeContext? {
        ready(signal); require(index == 0) { "Invalid diagram page" }
        return themeContext.takeIf { themeContextSettings == settings }
    }

    @Synchronized override fun renderRegion(index: Int, region: PageRegion, settings: ThemeSettings,
        signal: CancellationSignal): Bitmap? = renderRegionWithContext(index, region, settings, signal, null)

    @Synchronized override fun renderRegionWithContext(index: Int, region: PageRegion, settings: ThemeSettings,
        signal: CancellationSignal, context: RegionThemeContext?): Bitmap? {
        ready(signal); require(index == 0) { "Invalid diagram page" }
        val supplied = context ?: return null
        val paint = supplied.vectorSource as? VectorPaint ?: return null
        val fitted = supplied.takeIf { paint.owner === vectorSource && it.settings == settings &&
            validViewport(it.width, it.height) } ?: return null
        val graphic = graphic(signal, settings)
        if (graphic.appliedReaderPaper != paint.paper) return null
        val bitmap = graphic.rasterRegion(region, fitted.width, fitted.height, signal, settings)
        try { ready(signal); return bitmap }
        catch (failure: Throwable) { if (!bitmap.isRecycled) bitmap.recycle(); throw failure }
    }

    private fun validViewport(width: Int, height: Int) = width in 1..DIAGRAM_PAGE_RASTER_WIDTH_LIMIT && height in 1..8192 &&
        width.toLong() * height <= 8_000_000L
    private fun graphic(signal: CancellationSignal, appearance: ThemeSettings? = null): DiagramGraphic {
        ready(signal)
        val paper = if (renderDiagram == null) DiagramReaderPaper.from(appearance) else null
        cached?.takeIf { cachedPaper == paper }?.let { return it }
        val rendered = renderDiagram?.invoke(appContext, sourceText, engine, signal)
            ?: automaticGraphic(signal, paper)
        try {
            ready(signal)
            if (!rendered.width.isFinite() || !rendered.height.isFinite() || rendered.width <= 0 || rendered.height <= 0)
                throw IOException("The diagram has invalid dimensions.")
            val previous = cached
            cached = null; cachedPaper = null
            previous?.close()
            cached = rendered; cachedPaper = paper
            return rendered
        } catch (failure: Throwable) {
            try { rendered.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }
    private fun automaticGraphic(signal: CancellationSignal, paper: DiagramReaderPaper?): DiagramGraphic {
        val native = requireNotNull(nativeDiagrams)
        val rendered = native.render(sourceText, engine, signal, readerPaper = paper)
        if (engine != "dot" || paper == null || rendered.appliedReaderPaper != null) return rendered
        // Automatic dark DOT selected a glyph-outline plan before paint was declined.
        // Retire that candidate before acquiring the ordinary authored fit/detail owner.
        // Explicit selection requests remain untouched in renderPageWithLabels.
        rendered.close()
        ready(signal)
        return native.render(sourceText, engine, signal)
    }
    private fun ready(signal: CancellationSignal) { signal.throwIfCanceled(); check(!closed) { "Document is closed" } }
    @Synchronized override fun close() {
        val owned = cached
        closed = true; cached = null; cachedPaper = null; rasterIdentity = null; rasterVectorPaint = null; themeContext = null; themeContextSettings = null
        var primary: Throwable? = null
        try { owned?.close() } catch (failure: Throwable) { primary = failure }
        try { nativeDiagrams?.close() } catch (failure: Throwable) {
            if (primary == null) primary = failure else if (primary !== failure) primary.addSuppressed(failure)
        }
        primary?.let { throw it }
    }
}
