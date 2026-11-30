package app.smallthingz.alldoc.ui

import androidx.paging.LoadState
import app.smallthingz.alldoc.core.DocumentFormats
import app.smallthingz.alldoc.sources.LibraryScanPhase
import app.smallthingz.alldoc.sources.LibraryScanProgress
import app.smallthingz.alldoc.state.DocumentViewMode
import app.smallthingz.alldoc.state.StoredDocument
import app.smallthingz.alldoc.state.FixedPageFormat

internal data class NativeSavedPage(val label: String, val fraction: Float?)

internal fun nativeSavedPage(document: StoredDocument, displayedTitle: String = document.title,
    displayedMime: String? = document.metadata.mimeType): NativeSavedPage? {
    if (document.state.mode != DocumentViewMode.PAGES) return null
    val page = document.state.visiblePage?.takeIf { it >= 0 } ?: return null
    val format = nativeHomeFormat(document.title, document.metadata.mimeType, document.hash)
    val unit = when (format) {
        NativeHomeFormat.PDF, NativeHomeFormat.WORD -> "page"
        NativeHomeFormat.SLIDE -> "slide"
        else -> return null
    }
    if ((displayedTitle != document.title || displayedMime != document.metadata.mimeType) &&
        nativeHomeFormat(displayedTitle, displayedMime, document.hash) != format) return null

    val mimeFormat = FixedPageFormat.fromMime(document.metadata.mimeType)
    val fixed = document.fixedPageTotal
    if (mimeFormat?.isOpenDocumentPresentation == true) {
        // Semantic fallback pages are not authored slide positions.
        if (fixed == null) return null
        val displayedFormat = FixedPageFormat.fromMime(displayedMime)
        val displayedExtension = DocumentFormats.extension(displayedTitle)
        if (displayedFormat != mimeFormat && (displayedMime != null ||
                displayedExtension != if (mimeFormat == FixedPageFormat.ODP) "odp" else "fodp")) return null
    }
    if (fixed != null) {
        val expected = when (format) {
            NativeHomeFormat.PDF -> FixedPageFormat.PDF
            NativeHomeFormat.SLIDE -> mimeFormat?.takeIf { it.isOpenDocumentPresentation } ?: FixedPageFormat.PPTX
            else -> null
        }
        if (fixed.format != expected || page >= fixed.count) return null
    }
    val number = page.toLong() + 1
    val total = document.savedPageTotal
    return if (total == null) NativeSavedPage("Saved $unit $number", null)
        else NativeSavedPage("Saved $unit $number of $total", number.toFloat() / total)
}

internal fun sameNativeHomeScanStatus(previous: LibraryScanProgress?, next: LibraryScanProgress?): Boolean =
    previous === next || previous != null && next != null && previous.phase == next.phase &&
        previous.complete == next.complete && previous.visited == next.visited && previous.skipped == next.skipped

internal fun reusableLibraryRefreshWhileScanning(wasScanning: Boolean, scanning: Boolean, hasRows: Boolean,
    previous: LoadState, next: LoadState): Boolean = wasScanning && scanning && hasRows &&
        previous !is LoadState.Error && next !is LoadState.Error

/** Discovery encounters are file entries, not unique documents or verified contents. */
internal fun nativeHomeScanStatus(scanning: Boolean, record: LibraryScanProgress?): String? {
    if (!scanning && record?.phase == LibraryScanPhase.FINISHED && record.complete && record.skipped == 0L) return null
    return buildString {
        append(when {
            !scanning && record?.phase == LibraryScanPhase.FINISHED -> if (record.complete) "Scan complete" else "Scan incomplete"
            !scanning -> "Scan stopped"
            record?.phase == LibraryScanPhase.VERIFYING -> "Verifying indexed documents"
            record?.phase == LibraryScanPhase.INDEXING -> "Indexing documents"
            else -> "Discovering documents"
        })
        if (record != null) {
            append(" · "); append(record.visited)
            append(if (record.visited == 1L) " file entry seen" else " file entries seen")
            if (record.skipped > 0) { append(" · "); append(record.skipped); append(" skipped") }
        }
    }
}
