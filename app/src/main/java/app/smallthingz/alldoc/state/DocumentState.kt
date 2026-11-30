package app.smallthingz.alldoc.state

import app.smallthingz.alldoc.core.DocumentFormats
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings

/** Center coordinates are fractions of the unrotated document; rotation counts quarter turns. */
data class ViewportState(val zoom: Float = 1f, val centerX: Float = .5f, val centerY: Float = .5f, val rotation: Int = 0) {
    fun normalized() = copy(zoom = zoom.finite(1f).coerceIn(MIN_ZOOM, MAX_ZOOM),
        centerX = centerX.finite(.5f).coerceIn(0f, 1f), centerY = centerY.finite(.5f).coerceIn(0f, 1f),
        rotation = ((rotation % 4) + 4) % 4)
    companion object {
        const val MIN_ZOOM = .75f
        const val MAX_ZOOM = 32f
    }
}

data class TextPosition(val offset: Int = 0, val fraction: Float = 0f, val zoom: Float = 1f,
    val horizontalOffset: Int = -1, val horizontalFraction: Float = 0f) {
    fun normalized() = copy(offset = offset.coerceAtLeast(0), fraction = fraction.finite(0f).coerceIn(0f, 1f),
        zoom = zoom.finite(1f).coerceIn(MIN_ZOOM, MAX_ZOOM), horizontalOffset = horizontalOffset.coerceAtLeast(-1),
        // Signed glyph fractions preserve the leading inset and space beyond a short line.
        horizontalFraction = if (horizontalOffset < 0) 0f else horizontalFraction.finite(0f))
    companion object { const val MIN_ZOOM = .5f; const val MAX_ZOOM = 8f }
}

/** -1 selects the authored active worksheet when this document has no saved sheet. */
data class SheetPosition(val sheet: Int = -1, val x: Double = 0.0, val y: Double = 0.0, val zoom: Float = 1f) {
    fun normalized() = copy(sheet = sheet.coerceIn(-1, 1023), x = x.takeIf { it.isFinite() }?.coerceIn(0.0, 1e9) ?: 0.0,
        y = y.takeIf { it.isFinite() }?.coerceIn(0.0, 1e9) ?: 0.0, zoom = zoom.finite(1f).coerceIn(.25f, 32f))
}

enum class DocumentViewMode { PAGES, TEXT }

data class DocumentState(
    val page: Int = 0,
    val viewport: ViewportState = ViewportState(),
    val textPosition: TextPosition = TextPosition(),
    val mode: DocumentViewMode = DocumentViewMode.PAGES,
    val appearance: ThemeSettings = ThemeSettings(ReadingMode.SYSTEM),
    val hideMargins: Boolean = false,
    /** -1 marks a legacy zoomed page awaiting one-time viewport-to-scroll restoration. */
    val pageFraction: Float = 0f,
    val horizontalPages: Boolean = false,
    val notesVisible: Boolean = false,
    val sheetPosition: SheetPosition = SheetPosition(),
    /** Last displayed page. Older rows contain only the scroll anchor in page. */
    val visiblePage: Int? = null,
) {
    fun normalized() = copy(page = page.coerceAtLeast(0), viewport = viewport.normalized(), sheetPosition = sheetPosition.normalized(),
        visiblePage = visiblePage?.takeIf { it >= 0 },
        textPosition = textPosition.normalized(), appearance = appearance.normalized(), pageFraction = if (pageFraction == -1f) -1f else pageFraction.finite(0f).coerceIn(0f, 1f))
}

/** Null source fields mean no new recoverable reference; they never erase an older reference. */
data class DocumentMetadata(val title: String, val mimeType: String?, val sizeBytes: Long,
    val sourceUri: String? = null, val importUri: String? = null)

/** Only authored fixed pages/slides qualify; a text fallback has no durable page total. */
enum class FixedPageFormat(val code: Int) {
    // The on-disk code identifies the unit. Stored MIME distinguishes the slide formats.
    PDF(0), PPTX(1), ODP(1), FODP(1);

    val isOpenDocumentPresentation get() = this == ODP || this == FODP

    companion object {
        fun fromLayout(format: String, mime: String, fidelity: String): FixedPageFormat? {
            val parsed = when {
                format.equals("pdf", ignoreCase = true) && fidelity == "ORIGINAL_LAYOUT" -> PDF
                format.equals("PPTX", ignoreCase = true) && fidelity == "VISUAL_BEST_EFFORT" -> PPTX
                format.equals("ODP", ignoreCase = true) && fidelity == "POSITIONED_TEXT" ->
                    return fromMime(mime)?.takeIf { it.isOpenDocumentPresentation }
                else -> return null
            }
            return parsed.takeIf { it == fromMime(mime) }
        }

        fun fromMime(mime: String?): FixedPageFormat? = when (
            DocumentFormats.extension(DocumentFormats.routingName("", mime))) {
            "pdf" -> PDF
            "pptx", "pptm", "ppsx", "ppsm", "potx", "potm" -> PPTX
            "odp" -> ODP
            "fodp" -> FODP
            else -> null
        }
    }
}

data class FixedPageTotal(val format: FixedPageFormat, val count: Int) {
    init { require(count > 0) }
}

data class StoredDocument(val hash: String, val metadata: DocumentMetadata, val state: DocumentState, val lastOpenedAt: Long,
    val recentRevision: Long = 0, val recentVisible: Boolean = true, val fixedPageTotal: FixedPageTotal? = null) {
    val title: String get() = metadata.title
    /** Do not pair text/reinterpreted or out-of-range positions with an authored page total. */
    val savedPageTotal: Int? get() = fixedPageTotal?.takeIf {
        state.mode == DocumentViewMode.PAGES && state.visiblePage != null && state.visiblePage in 0 until it.count &&
            it.format == FixedPageFormat.fromMime(metadata.mimeType)
    }?.count
}

/** Previous membership binds a transient viewport capture to this exact accepted dismissal. */
data class RecentDismissal(val hash: String, val revision: Long, val title: String, val previousRevision: Long)

/** Emitted only by a successful Undo, never by an ordinary reopen or history refresh. */
data class RecentUndoRestoration(val dismissal: RecentDismissal, val restoredRevision: Long)

/** Enabled means retaining otherwise unrecoverable inputs, not copying every opened file. */
data class CopySettings(val enabled: Boolean = true, val maxBytes: Long = 256L * 1024 * 1024,
    val maxCount: Int = 1_000_000, val treeUri: String? = null) {
    fun validate() {
        require((maxBytes in 1..DocumentStore.MAX_COPY_BYTES || maxBytes == Long.MAX_VALUE ||
            maxBytes == 0L && !enabled) && maxCount in 1..DocumentStore.MAX_COPIES)
        require(treeUri == null || treeUri.length in 1..4096 && '\u0000' !in treeUri) { "Document reference exceeds its metadata limit" }
    }
}

private fun Float.finite(fallback: Float) = if (isFinite()) this else fallback
