package app.smallthingz.alldoc.engine

import android.os.SystemClock
import android.util.Log
import app.smallthingz.alldoc.BuildConfig
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Explicit QA build only. Fixed phase names and timings; never document text, paths or identifiers. */
internal class DiagramTiming private constructor(private val engine: String) {
    private val id = sequence.incrementAndGet()
    internal val jobId: Int get() = id
    private val started = SystemClock.elapsedRealtimeNanos()
    private val rasterStarted = AtomicBoolean()
    private val themeReady = AtomicBoolean()
    private val published = AtomicBoolean()

    enum class Stage {
        QUEUED, CACHE_HIT, CACHE_HIT_WHILE_WAITING, ADMITTED, MAIN_START, STARTUP_CALLBACK,
        WEBVIEW_CONSTRUCT_START, WEBVIEW_CREATED, HOST_READY, PAGE_READY, RESULT_READY, RESPONSE_READY,
        CLEANUP_READY, WORKER_RESUMED, SVG_READY, WORKER_FINISHED, RASTER_START, SVG_PARSED,
        RASTER_READY, ROW_THEME_READY, ROW_PUBLISHED,
    }

    fun mark(stage: Stage) = observe {
        val elapsed = (SystemClock.elapsedRealtimeNanos() - started) / 1_000L
        Log.i(TAG, "job=$id engine=$engine phase=${stage.name} elapsedUs=$elapsed")
    }

    fun classShadowInspection(nanos: Long, maskBytes: Long, texels: Long, cleared: Boolean) = observe {
        Log.i(TAG, "job=$id engine=$engine phase=CLASS_SHADOW_CHECK callbackUs=${nanos / 1000} maskBytes=$maskBytes texels=$texels cleared=$cleared")
    }

    fun cacheHit(producerJobId: Int?) = observe {
        val elapsed = (SystemClock.elapsedRealtimeNanos() - started) / 1_000L
        Log.i(TAG, "job=$id engine=$engine phase=CACHE_HIT ownerJob=${producerJobId ?: 0} elapsedUs=$elapsed")
    }

    fun javascript(value: JSONObject?) = observe {
        if (value != null) for (phase in JS_PHASES) {
            val elapsed = value.optDouble(phase, Double.NaN)
            if (elapsed.isFinite() && elapsed >= 0.0) {
                // JavaScript's performance.now origin is independent of the Android clock.
                Log.i(TAG, "job=$id engine=$engine jsPhase=$phase elapsedMs=$elapsed")
            }
        }
    }

    fun firstRaster(): DiagramTiming? = takeIf { rasterStarted.compareAndSet(false, true) }
    fun firstThemeReady() { if (themeReady.compareAndSet(false, true)) mark(Stage.ROW_THEME_READY) }
    fun firstPublication() { if (published.compareAndSet(false, true)) mark(Stage.ROW_PUBLISHED) }

    private inline fun observe(action: () -> Unit) {
        // Optional diagnostics must never replace a rendering result or its actual failure.
        try { action() } catch (_: Exception) { } catch (_: OutOfMemoryError) { }
    }

    companion object {
        private const val TAG = "AllDocDiagramTime"
        private val sequence = AtomicInteger()
        private val JS_PHASES = arrayOf("library_ready", "initialized", "layout_ready", "sanitized",
            "semantics_ready", "serialized")

        fun start(engine: String): DiagramTiming? = if (BuildConfig.DIAGRAM_TIMING) {
            try { DiagramTiming(engine).also { it.mark(Stage.QUEUED) } }
            catch (_: OutOfMemoryError) { null }
        } else null
    }
}
