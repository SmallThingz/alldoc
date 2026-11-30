package app.smallthingz.alldoc.ui

import android.os.CancellationSignal
import android.os.Looper
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import org.json.JSONArray
import org.json.JSONObject

/** Fixture-only access to named, source-reviewed fields; never schedules/cancels work or acquires its lock. */
internal fun readerRenderDemandSnapshot(reader: ReaderModel): JSONObject {
    check(Looper.myLooper() == Looper.getMainLooper())
    val errors = JSONObject()
    val result = JSONObject().put("schema", 1)
        .put("scope", "named_private_fields_on_main_with_async_job_signal_mutex_samples_not_worker_stage_or_lock_owner")
    fun field(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(owner)
    fun getter(owner: Any, name: String): Any? = owner.javaClass.getDeclaredMethod(name)
        .apply { isAccessible = true }.invoke(owner)
    fun sample(name: String, read: () -> Any?) {
        try { result.put(name, read() ?: JSONObject.NULL) }
        catch (error: Exception) { errors.put(name, error.toString()) }
    }
    result.put("documentEpoch", reader.documentId).put("page", reader.page)
        .put("publishedPages", JSONArray(reader.pageImages.keys.sorted()))
        .put("failedPages", JSONArray(reader.failedPages.sorted()))
    for (name in listOf("renderGeneration", "renderWidth", "foreground")) sample(name) { field(reader, name) }
    sample("attemptedPages") { JSONArray((field(reader, "attemptedPages") as Set<*>).map { it as Int }.sorted()) }
    sample("visiblePages") {
        val range = field(reader, "visiblePages") as IntRange
        JSONObject().put("first", range.first).put("last", range.last)
    }
    // renderWork is a delegated Kotlin property; use its declared getter, not a guessed backing field.
    sample("renderWork") {
        getter(reader, "getRenderWork")?.let { work ->
            JSONObject().put("page", getter(work, "getPage")).put("preview", getter(work, "getPreview"))
                .put("signalCancelledSample", (getter(work, "getSignal") as CancellationSignal).isCanceled)
        }
    }
    sample("rendering") {
        val task = requireNotNull(field(reader, "rendering"))
        val job = field(task, "job") as Job?
        val signal = field(task, "signal") as CancellationSignal?
        fun flag(name: String): Any? = job?.let { Job::class.java.getMethod(name).invoke(it) }
        JSONObject().put("running", getter(task, "getRunning"))
            .put("jobPresent", job != null).put("jobActive", flag("isActive") ?: JSONObject.NULL)
            .put("jobCancelled", flag("isCancelled") ?: JSONObject.NULL)
            .put("jobCompleted", flag("isCompleted") ?: JSONObject.NULL)
            .put("signalCancelledSample", signal?.isCanceled ?: JSONObject.NULL)
    }
    sample("workSignalMatchesTaskSignal") {
        getter(reader, "getRenderWork")?.let { work ->
            val task = requireNotNull(field(reader, "rendering"))
            getter(work, "getSignal") === field(task, "signal")
        }
    }
    sample("exportBlocksReading") { getter(reader, "getExportBlocksReading") }
    sample("zoomAnimationStart") { field(reader, "zoomAnimationStart")?.toString() }
    sample("renderLockLockedSample") { (field(reader, "renderLock") as Mutex).isLocked }
    result.put("readerVisible", reader.readerVisible).put("textMode", reader.textMode).put("sheetMode", reader.sheetMode)
        .put("continuous", reader.info?.continuous ?: JSONObject.NULL)
        .put("status", if (errors.length() == 0) "sampled" else "partial_field_access_failure")
        .put("fieldErrors", errors)
    return result
}
