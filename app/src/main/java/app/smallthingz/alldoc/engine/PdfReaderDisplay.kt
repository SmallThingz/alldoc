package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.os.CancellationSignal
import app.smallthingz.alldoc.theme.ThemeSettings

// Keep the threshold in sync with the producer's signed offset division.
private const val MIN_PDF_PAPER_ROUGHNESS = 10

internal fun validPdfPaperRoughness(roughness: Int) =
    roughness == 0 || roughness in MIN_PDF_PAPER_ROUGHNESS..100

internal fun ThemeSettings.effectivePdfPaperRoughness(): Int =
    if (paper && allowsModifiers && paperRoughness >= MIN_PDF_PAPER_ROUGHNESS) paperRoughness else 0

internal interface PdfReaderDisplay {
    /** Optional authored raster, sized by calling [widthForAspect] synchronously while the page is open. */
    fun renderAuthoredPage(index: Int, signal: CancellationSignal, widthForAspect: (Float) -> Int): Bitmap? = null
    /** Cache-only check for the exact authored display dimensions of an immutable page. */
    fun matchesCachedAuthoredRaster(index: Int, bitmap: Bitmap, widthForAspect: (Float) -> Int): Boolean = false
    /** Optional authored margin raster for an already proven source-color page. */
    fun renderAuthoredMarginProbe(index: Int, width: Int, signal: CancellationSignal): PdfMarginProbe? = null
    fun readerBase(index: Int, width: Int, paper: Int, ink: Int, signal: CancellationSignal, roughness: Int = 0): PdfReaderBase
    /** Takes ownership of the unpublished probe, including when it cannot be reused. */
    fun readerBaseFromMarginProbe(index: Int, width: Int, paper: Int, ink: Int,
        probe: PdfMarginProbe, signal: CancellationSignal, roughness: Int = 0): PdfReaderBase {
        probe.takeBitmap().recycle()
        return readerBase(index, width, paper, ink, signal, roughness)
    }
    /** Null means this base selected a derivative that has since been evicted. */
    fun readerDetail(source: PdfReaderSource, region: PageRegion, signal: CancellationSignal): Bitmap?
}

internal class PdfMarginProbe(private val owner: Any, private val page: Int,
    private val requestedWidth: Int, bitmap: Bitmap) {
    private val pixelWidth = bitmap.width
    private val pixelHeight = bitmap.height
    private val generation = bitmap.generationId
    private var pixels: Bitmap? = bitmap

    val bitmap: Bitmap get() = checkNotNull(pixels)

    @Synchronized
    fun takeBitmap(): Bitmap = bitmap.also { pixels = null }

    fun matches(owner: Any, page: Int, width: Int, bitmap: Bitmap): Boolean =
        this.owner === owner && this.page == page && requestedWidth == width &&
            !bitmap.isRecycled && bitmap.width == pixelWidth && bitmap.height == pixelHeight &&
            bitmap.generationId == generation
}

internal class PdfReaderSource internal constructor(
    internal val owner: Any,
    internal val page: Int,
    internal val selection: Any?,
    val paper: Int,
    val ink: Int,
    val roughness: Int = 0,
    internal val immutableSnapshot: Boolean = false,
) {
    val applied get() = selection != null

    /** A failed upgrade must not change an already displayed immutable page's appearance.
     * The requested roughness matters: authored fallbacks intentionally carry roughness zero.
     * This token owns no renderer, descriptor or pixels; it can outlive detail-token eviction.
     */
    internal fun keepsAppliedAppearance(replacement: PdfReaderSource, requestedPaper: Int,
        requestedInk: Int, requestedRoughness: Int): Boolean =
        immutableSnapshot && applied && !replacement.applied &&
            owner === replacement.owner && page == replacement.page &&
            (paper and 0xffffff) == (requestedPaper and 0xffffff) &&
            (ink and 0xffffff) == (requestedInk and 0xffffff) && roughness == requestedRoughness

    /** A successful automatic upgrade must not recolor an already displayed authored page.
     * Requested paper roughness belongs to the displayed model policy, not this fallback's
     * effective roughness (zero). Explicit per-page Retry may permit one recovery attempt.
     */
    internal fun keepsAuthoredAppearance(replacement: PdfReaderSource, requestedPaper: Int,
        requestedInk: Int, requestedRoughness: Int, displayedRequestedRoughness: Int): Boolean =
        immutableSnapshot && !applied && replacement.applied &&
            owner === replacement.owner && page == replacement.page &&
            (paper and 0xffffff) == (requestedPaper and 0xffffff) &&
            (ink and 0xffffff) == (requestedInk and 0xffffff) &&
            displayedRequestedRoughness == requestedRoughness
}

internal class PdfReaderBase(val bitmap: Bitmap, val source: PdfReaderSource)

internal interface PdfReaderDisplayOwner {
    val pdfReaderDisplay: PdfReaderDisplay?
}

internal val DocumentSession.pdfReaderDisplay: PdfReaderDisplay?
    get() = (this as? PdfReaderDisplayOwner)?.pdfReaderDisplay
