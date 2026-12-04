package app.smallthingz.alldoc.pdf

import androidx.annotation.RequiresExtension
import android.graphics.pdf.content.PdfPageTextContent
import android.os.Build
import android.os.CancellationSignal
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextScope

/** Preserve platform reading order. Bounds are intentionally unused: current PDFium returns
 * one unmeasured whole-page stream, and public per-line UTF-16 geometry is not available. */
@RequiresExtension(extension = 0, version = 35)
@RequiresExtension(extension = Build.VERSION_CODES.S, version = 13)
internal fun pdfPageText(contents: List<PdfPageTextContent>, signal: CancellationSignal): PageText {
    val value = boundedPdfPageText(contents, signal)
    return PageText(value.orEmpty(), emptyList(), complete = value != null, scope = PageTextScope.WHOLE_PAGE)
        .also { signal.throwIfCanceled() }
}

/** The same complete bounded stream, without preparing unused page-selection geometry. */
@RequiresExtension(extension = 0, version = 35)
@RequiresExtension(extension = Build.VERSION_CODES.S, version = 13)
internal fun pdfSelectionTextContext(contents: List<PdfPageTextContent>, signal: CancellationSignal): PdfSelectionTextContext {
    val value = boundedPdfPageText(contents, signal)
    return PdfSelectionTextContext(value.orEmpty(), value != null, PageTextScope.WHOLE_PAGE)
        .also { signal.throwIfCanceled() }
}

/** Null means incomplete, while the empty string is a complete empty page. */
@RequiresExtension(extension = 0, version = 35)
@RequiresExtension(extension = Build.VERSION_CODES.S, version = 13)
private fun boundedPdfPageText(contents: List<PdfPageTextContent>, signal: CancellationSignal): String? {
    fun incomplete(): String? {
        signal.throwIfCanceled()
        return null
    }
    signal.throwIfCanceled()
    if (contents.size > PageText.MAX_BOXES) return incomplete()
    val value = StringBuilder()
    for (content in contents) {
        signal.throwIfCanceled()
        val text = content.text
        if (text.isEmpty()) continue
        val separator = if (value.isEmpty()) 0 else 1
        if (value.length.toLong() + separator + text.length > PageText.MAX_CHARACTERS) return incomplete()
        if (separator != 0) value.append('\n')
        value.append(text)
    }
    signal.throwIfCanceled()
    return value.toString()
}
