package app.smallthingz.alldoc.ui

import android.graphics.Rect
import org.json.JSONObject

/** Positive-area intersection; an attached prefetch child or an edge touch is not visible content. */
internal fun readerExposedPageIndexes(viewport: Rect, children: List<Pair<Int, Rect>>): List<Int> =
    children.filter { (_, bounds) -> !bounds.isEmpty && Rect.intersects(viewport, bounds) }
        .map { it.first }.sorted()

/** CPU draw provenance only; the caller separately captures the actual window with PixelCopy. */
internal fun readerVisibleDrawsCompleted(frame: JSONObject, epoch: Long, visible: List<Int>): Boolean {
    if (visible.isEmpty() || visible.any { it < 0 } || visible.distinct().size != visible.size ||
        frame.optLong("documentEpoch", -1) != epoch || frame.optBoolean("disposed") ||
        !frame.optBoolean("shown") || !frame.optBoolean("attached")) return false
    val rows = frame.getJSONArray("pages")
    val byPage = (0 until rows.length()).map { rows.getJSONObject(it) }.groupBy { it.getInt("page") }
    return visible.all { page ->
        val row = byPage[page]?.singleOrNull() ?: return@all false
        val draw = row.optJSONObject("draw") ?: return@all false
        val completed = draw.optJSONObject("lastCompletedImageDraw") ?: return@all false
        val published = row.optJSONObject("publishedBase") ?: return@all false
        val base = completed.getJSONObject("base")
        val bitmap = base.getJSONObject("bitmap")
        val publishedBitmap = published.getJSONObject("bitmap")
        row.optBoolean("shown") && row.optBoolean("attached") &&
            draw.optBoolean("currentPageCompleted") && draw.optBoolean("latestAttemptCompleted") &&
            completed.getLong("documentEpoch") == epoch && completed.getInt("page") == page &&
            completed.getLong("publicationEpoch") == frame.getLong("publicationEpoch") &&
            base.getInt("wrapperTag") == published.getInt("wrapperTag") &&
            !bitmap.getBoolean("recycled") && !publishedBitmap.getBoolean("recycled") &&
            bitmap.getInt("width") > 0 && bitmap.getInt("height") > 0 &&
            listOf("identityTag", "generationId", "width", "height", "config").all {
                bitmap.get(it) == publishedBitmap.get(it)
            }
    }
}
