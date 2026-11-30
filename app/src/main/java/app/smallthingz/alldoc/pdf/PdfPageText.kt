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
    fun incomplete(): PageText {
        signal.throwIfCanceled()
        return PageText("", emptyList(), complete = false, scope = PageTextScope.WHOLE_PAGE)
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
    return PageText(value.toString(), emptyList(), scope = PageTextScope.WHOLE_PAGE).also { signal.throwIfCanceled() }
}
