package app.smallthingz.alldoc.pdf

import android.graphics.pdf.models.PageMatchBounds
import android.os.Build
import android.os.CancellationSignal
import androidx.annotation.RequiresExtension
import app.smallthingz.alldoc.engine.NativePageMatchId
import app.smallthingz.alldoc.engine.NativePageSearchResult
import app.smallthingz.alldoc.engine.PageSearchBounds
import app.smallthingz.alldoc.engine.PageText
import java.io.IOException

/** Native search has already allocated its full page result. These limits bound only conversion
 * and retained metadata. Never infer UTF-16 spans or split a measured multiline match. */
@RequiresExtension(extension = 0, version = 35)
@RequiresExtension(extension = Build.VERSION_CODES.S, version = 13)
internal fun pdfPageSearch(
    matches: List<PageMatchBounds>, width: Int, height: Int, remaining: Int,
    selected: NativePageMatchId?, signal: CancellationSignal,
): NativePageSearchResult {
    require(width > 0 && height > 0 && remaining in 1..NativePageSearchResult.MAX_MATCHES)
    signal.throwIfCanceled()
    var rectangles = 0
    fun bounds(match: PageMatchBounds, retain: Boolean): List<PageSearchBounds> {
        if (match.textStartIndex < 0 || match.bounds.isEmpty()) throw IOException("PDF match has no page location")
        val result = if (retain) ArrayList<PageSearchBounds>() else null
        for (raw in match.bounds) {
            signal.throwIfCanceled()
            if (++rectangles > PageText.MAX_BOXES) throw IOException("PDF page matches exceed the geometry limit")
            if (!raw.left.isFinite() || !raw.top.isFinite() || !raw.right.isFinite() || !raw.bottom.isFinite() ||
                raw.left < 0f || raw.top < 0f || raw.right > width || raw.bottom > height ||
                raw.right <= raw.left || raw.bottom <= raw.top) {
                throw IOException("PDF match has invalid page bounds")
            }
            result?.add(PageSearchBounds(raw.left / width, raw.top / height, raw.right / width, raw.bottom / height))
        }
        return result?.toList().orEmpty()
    }
    if (selected != null) {
        val match = matches.getOrNull(selected.ordinal)
        if (selected.ordinal >= NativePageSearchResult.MAX_MATCHES || match?.textStartIndex != selected.textStartIndex) {
            throw IOException("PDF page match changed; search again")
        }
        // A scan may have retained only a short prefix on this page. Unrelated matches beyond
        // that prefix must not consume the selected match's budget or invalidate its geometry.
        val selectedBounds = bounds(requireNotNull(match), retain = true)
        signal.throwIfCanceled()
        return NativePageSearchResult(emptyList(), truncated = false, selectedBounds = selectedBounds)
    }
    val count = minOf(matches.size, remaining)
    val ids = ArrayList<NativePageMatchId>(count)
    for (ordinal in 0 until count) {
        signal.throwIfCanceled()
        val match = matches[ordinal]
        bounds(match, retain = false)
        ids += NativePageMatchId(ordinal, match.textStartIndex)
    }
    signal.throwIfCanceled()
    return NativePageSearchResult(ids.toList(), matches.size > count)
}
