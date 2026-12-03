package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.os.Looper
import app.smallthingz.alldoc.engine.PageRegion
import kotlinx.coroutines.Job
import org.json.JSONArray
import org.json.JSONObject
import java.io.PrintWriter
import java.io.StringWriter

/** Test-only observation of the existing coalesced demand; never requests or cancels work. */
internal data class DiagramPaintDetailAdmission(
    val wanted: PageRegion?, val requested: Map<Int, PageRegion>,
    val detail: ReaderPageDetail?, val workerPending: Boolean,
) {
    val ready: Boolean get() {
        val expected = wanted?.let { mapOf(0 to it) } ?: emptyMap()
        if (requested != expected || workerPending) return false
        return if (wanted == null) detail == null else detail?.let {
            !it.bitmap.isRecycled && pageDetailCovers(it.region, wanted, 1)
        } == true
    }

    fun json() = JSONObject().put("wanted", diagramPaintRegionJson(wanted))
        .put("requested", JSONArray().also { rows -> requested.forEach { (page, region) ->
            rows.put(JSONObject().put("page", page).put("region", diagramPaintRegionJson(region)))
        } }).put("workerPending", workerPending).put("ready", ready)
        .put("detailRegion", diagramPaintRegionJson(detail?.region))
        .put("detailGeneration", detail?.bitmap?.generationId ?: JSONObject.NULL)
}

private object DiagramPaintModelFields {
    val requests = ReaderModel::class.java.getDeclaredField("detailRequests").apply { isAccessible = true }
    val task = ReaderModel::class.java.getDeclaredField("detailing").apply { isAccessible = true }
    val job = task.type.getDeclaredField("job").apply { isAccessible = true }
}

internal fun diagramPaintDetailAdmission(reader: ReaderModel, wanted: PageRegion?): DiagramPaintDetailAdmission {
    check(Looper.myLooper() == Looper.getMainLooper())
    // Same private task observation used by ReaderAllocationTest; fail if the source contract changes.
    @Suppress("UNCHECKED_CAST")
    val requested = (DiagramPaintModelFields.requests.get(reader) as Map<Int, PageRegion>).toMap()
    val job = DiagramPaintModelFields.job.get(DiagramPaintModelFields.task.get(reader)) as Job?
    return DiagramPaintDetailAdmission(wanted, requested, reader.pageDetails[0], job?.isCompleted == false)
}

internal fun diagramPaintRegionJson(region: PageRegion?): Any = region?.let {
    JSONObject().put("left", it.left).put("top", it.top).put("right", it.right).put("bottom", it.bottom)
        .put("width", it.width).put("height", it.height)
} ?: JSONObject.NULL

/** CPU draw is a readiness prerequisite only. The caller still requires strict committed PixelCopy. */
internal fun diagramPaintDrawMatches(pages: NativeReaderPages, reader: ReaderModel,
    base: ReaderPageImage, detail: ReaderPageDetail?, geometry: NativePageGeometry): Boolean {
    val raw = StringWriter().also { pages.dumpPageFrame("", PrintWriter(it)) }.toString()
    if (!raw.startsWith("alldocPageFrame=")) return false
    val snapshot = JSONObject(raw.substringAfter('='))
    val rows = snapshot.getJSONArray("pages")
    if (snapshot.getLong("documentEpoch") != reader.documentId || rows.length() != 1) return false
    val row = rows.getJSONObject(0)
    if (row.getInt("page") != 0 || !row.getBoolean("shown") || !row.getBoolean("attached")) return false
    val draw = row.optJSONObject("draw") ?: return false
    if (!draw.optBoolean("currentPageCompleted") || !draw.optBoolean("latestAttemptCompleted")) return false
    val completed = draw.optJSONObject("lastCompletedImageDraw") ?: return false
    if (completed.getLong("documentEpoch") != reader.documentId || completed.getInt("page") != 0) return false
    fun bitmapMatches(value: JSONObject, bitmap: Bitmap) = !bitmap.isRecycled &&
        value.getInt("identityTag") == System.identityHashCode(bitmap) &&
        value.getInt("generationId") == bitmap.generationId
    val drawnBase = completed.getJSONObject("base")
    if (drawnBase.getInt("wrapperTag") != System.identityHashCode(base) ||
        !bitmapMatches(drawnBase.getJSONObject("bitmap"), base.bitmap)) return false
    val placed = completed.getJSONObject("geometry")
    if (placed.getInt("rotation") != geometry.rotation || listOf(
        "sourceLeft" to geometry.source.left, "sourceTop" to geometry.source.top,
        "sourceRight" to geometry.source.right, "sourceBottom" to geometry.source.bottom,
        "centerX" to geometry.centerX, "centerY" to geometry.centerY,
        "scale" to geometry.scale, "fullHeight" to geometry.fullHeight,
    ).any { (key, value) -> placed.getJSONObject(key).getInt("rawBits") != value.toRawBits() }) return false
    val pose = completed.getJSONObject("pose")
    if (pose.getInt("rotation") != reader.viewport.rotation || listOf(
        "zoom" to reader.viewport.zoom, "centerX" to reader.viewport.centerX, "centerY" to reader.viewport.centerY,
    ).any { (key, value) -> pose.getJSONObject(key).getInt("rawBits") != value.toRawBits() }) return false
    val tile = completed.optJSONObject("detail")
    if (detail == null) return tile == null
    if (tile == null || tile.getInt("wrapperTag") != System.identityHashCode(detail) ||
        !bitmapMatches(tile.getJSONObject("bitmap"), detail.bitmap) ||
        tile.getInt("regionOutputWidth") != detail.region.width ||
        tile.getInt("regionOutputHeight") != detail.region.height) return false
    val region = tile.getJSONObject("region")
    return listOf("left" to detail.region.left, "top" to detail.region.top,
        "right" to detail.region.right, "bottom" to detail.region.bottom).all { (key, value) ->
        region.getJSONObject(key).getInt("rawBits") == value.toRawBits()
    }
}
