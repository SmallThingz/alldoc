package app.smallthingz.alldoc.ui

import android.graphics.PointF
import android.graphics.Bitmap
import android.graphics.RectF
import android.os.Bundle
import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.engine.PageSearchBounds
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextSelection
import app.smallthingz.alldoc.fonts.DocumentFontUsage
import app.smallthingz.alldoc.state.ViewportState
import java.lang.ref.WeakReference

/** Published bitmaps remain owned by the render pool. */
internal data class ReaderPageImage(val bitmap: Bitmap, val crop: RectF? = null, val renderWidth: Int = bitmap.width,
    val themeContext: app.smallthingz.alldoc.theme.RegionThemeContext? = null,
    val themeContextRequired: Boolean = themeContext != null,
    val renderedLabels: PageText? = null,
    val fontUsage: DocumentFontUsage? = null,
    val wordFit: WordPageFit? = null,
    val wordBase: app.smallthingz.alldoc.render.WordReaderRetainedBase? = null,
    val pdfSource: app.smallthingz.alldoc.engine.PdfReaderSource? = null,
    val pdfSourceRequired: Boolean = pdfSource != null,
    val slideBaseExpired: Boolean = false,
    val unscaledAuthoredPdf: Boolean = false,
    // Survives copy(pdfSource = null); only a published positive immutable base sets it.
    val pdfAppliedSource: app.smallthingz.alldoc.engine.PdfReaderSource? =
        pdfSource?.takeIf { it.applied && it.immutableSnapshot },
    // Model-owned request provenance survives detail-token eviction without caching a failure.
    val pdfAuthoredSource: app.smallthingz.alldoc.engine.PdfReaderSource? =
        pdfSource?.takeIf { !it.applied && it.immutableSnapshot },
    val pdfRequestedRoughness: Int = pdfSource?.roughness ?: 0,
    val pdfAuthoredRetry: Boolean = false) {
    val missingThemeContext get() = slideBaseExpired || themeContextRequired && themeContext == null || pdfSourceRequired && pdfSource == null
    // Charge the retained report's UTF-16 payload to the existing page budget, without copying it.
    val retainedBytes: Long = bitmap.allocationByteCount.toLong() + (fontUsage?.let { usage ->
        2L * (usage.generation.length.toLong() + usage.observations.sumOf {
            it.requestedFamily.length.toLong() + it.resolvedFamily.length + it.resolvedStyle.length + it.sha256.length
        })
    } ?: 0L)
}
internal data class ReaderPageDetail(val bitmap: Bitmap, val region: PageRegion)
internal data class ReaderPageSearchHighlight(val page: Int, val boxes: List<PageSearchBounds>,
    val revision: Any? = null, val reveal: Boolean = true, val geometryRevision: Long = 0) {
    fun matchesGeometry(bound: Long, current: Long) = geometryRevision == bound && bound == current
}
internal data class ReaderSelectionToolbarInsets(
    val left: Int = 0, val top: Int = 0, val right: Int = 0, val bottom: Int = 0,
)

/** Immutable model snapshot. The identity also guards callbacks from a displaced document. */
internal data class NativeReaderPagesState(
    val identity: Long,
    val count: Int,
    val page: Int,
    val fraction: Float,
    val viewport: ViewportState,
    val positionRevision: Long,
    val images: Map<Int, ReaderPageImage>,
    val aspects: Map<Int, Float>,
    val details: Map<Int, ReaderPageDetail>,
    val text: Map<Int, PageText>,
    val failedPages: Set<Int>,
    val searchHighlight: ReaderPageSearchHighlight?,
    val horizontal: Boolean,
    val active: Boolean,
    val accessiblePageText: Boolean,
    val retainInactiveRegions: Boolean,
    val paper: Int,
    val leadingInset: Int,
    val trailingInset: Int,
    val selectionInsets: ReaderSelectionToolbarInsets,
    val supportsPointSelection: Boolean = false,
    val supportsRenderedLabels: Boolean = false,
    val explicitJump: Boolean = false,
    val restoredReadingPage: Int? = null,
    val standaloneDiagram: Boolean = false,
    val appearanceDiagram: WeakReference<Bitmap>? = null,
    val canReadDocumentText: Boolean = false,
    val slideGeometryRevisions: Map<Int, Long> = emptyMap(),
    val normalCutoutReclaimed: Boolean = false,
    val pageTextGeneration: Long = 0L,
) {
    fun selectionText(index: Int): PageText? {
        images[index]?.renderedLabels?.let { return it }
        return text[index]
    }
}

/** A view-lifetime reading point; the durable top-page/fraction format is unchanged. */
internal data class NativeReaderPageCheckpoint(
    val identity: Long, val revision: Long, val anchorPage: Int, val anchorFraction: Float,
    val horizontal: Boolean, val viewport: ViewportState,
    val page: Int, val sourceX: Float, val sourceY: Float, val focusX: Float, val focusY: Float,
) {
    fun toBundle() = Bundle().apply {
        putInt("version", 1); putLong("identity", identity); putLong("revision", revision)
        putInt("anchorPage", anchorPage); putFloat("anchorFraction", anchorFraction); putBoolean("horizontal", horizontal)
        putFloat("zoom", viewport.zoom); putFloat("centerX", viewport.centerX); putFloat("centerY", viewport.centerY)
        putInt("rotation", viewport.rotation); putInt("page", page)
        putFloat("sourceX", sourceX); putFloat("sourceY", sourceY); putFloat("focusX", focusX); putFloat("focusY", focusY)
    }
    companion object {
        fun fromBundle(value: Bundle?): NativeReaderPageCheckpoint? {
            if (value == null || value.getInt("version") != 1 || !value.containsKey("horizontal")) return null
            return NativeReaderPageCheckpoint(value.getLong("identity", Long.MIN_VALUE), value.getLong("revision", Long.MIN_VALUE),
                value.getInt("anchorPage", -1), value.getFloat("anchorFraction", Float.NaN), value.getBoolean("horizontal"),
                ViewportState(value.getFloat("zoom", Float.NaN), value.getFloat("centerX", Float.NaN),
                    value.getFloat("centerY", Float.NaN), value.getInt("rotation", -1)),
                value.getInt("page", -1), value.getFloat("sourceX", Float.NaN), value.getFloat("sourceY", Float.NaN),
                value.getFloat("focusX", Float.NaN), value.getFloat("focusY", Float.NaN))
        }
    }
}

/** Every callback carries the identity that owned the event, including delayed work. */
internal data class NativeReaderPagesCallbacks(
    val allowed: (Long) -> Boolean,
    val visiblePages: (Long, IntRange) -> Unit,
    val position: (Long, Int, Float) -> Unit,
    val viewport: (Long, ViewportState) -> Unit,
    val gestureEnd: (Long) -> Unit,
    val zoomAnimation: (Long, Boolean) -> Unit,
    val currentPage: (Long, Int) -> Unit,
    val navigationSettled: (Long) -> Unit,
    val scrollDirection: (Long, Boolean) -> Unit,
    val tap: (Long) -> Unit,
    val revealControls: (Long) -> Boolean,
    val retryPage: (Long, Int) -> Unit,
    val readText: ((Long) -> Boolean)?,
    val requestPageText: (Long, Int) -> Unit,
    val selectPageText: (suspend (Long, Int, PointF, PointF) -> PageTextSelection?)?,
    val visibleRegions: (Long, Map<Int, PageRegion>) -> Unit,
    val restoreAfterDoubleTap: (Long) -> Unit = {},
    val requestVisiblePageText: (Long, Int) -> Unit = { _, _ -> },
    val selectionInteraction: (Any, Boolean, Long) -> Unit = { _, _, _ -> },
    val requestRenderedLabels: (Long, Int, RenderedLabelRequest) -> Unit = { _, _, owner -> owner.unavailable() },
    val pendingCurrentPage: (Long, Int) -> Unit = currentPage,
    val readSelectionPage: (suspend (Long, Int) -> PageText?)? = null,
    val visibleDockBounds: (android.graphics.Rect) -> Boolean = { false },
    val requestPageTextWithFailure: ((Long, Int, () -> Unit) -> Unit)? = null,
    val slideGeometryRevision: (Int) -> Long = { 0L },
    val measuredPageDemand: ((Long, IntRange, Int, Boolean) -> Unit)? = null,
)
