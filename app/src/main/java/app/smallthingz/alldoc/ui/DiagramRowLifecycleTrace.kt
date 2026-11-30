package app.smallthingz.alldoc.ui

import android.os.SystemClock
import android.util.Log
import app.smallthingz.alldoc.BuildConfig
import java.util.concurrent.atomic.AtomicInteger

/** Main-thread QA observation only; one finite budget per reader/document binding. */
internal class DiagramRowLifecycleTrace private constructor() {
    private val reader = sequence.incrementAndGet()
    private val started = SystemClock.elapsedRealtimeNanos()
    private var events = 0

    // Inlined constants keep event arguments free of diagnostic class initialization.
    object Event {
        const val BIND_CHANGE = 0
        const val SOURCE_OR_INACTIVE = 1
        const val APPEARANCE = 2
        const val SET_INACTIVE = 3
        const val RELEASE = 4
        const val DETACH = 5
        const val ATTACH = 6
        const val WIDTH_CHANGED = 7
        const val SCHEDULE_RESTART = 8
        const val SCHEDULE_LAUNCH = 9
        const val PUBLISHED = 10
        const val PRESENTATION_RESUMED = 11
    }

    object RetentionKind {
        const val LIFECYCLE = 0
        const val DECISION = 1
        const val CANDIDATE = 2
        const val PRUNED = 3
        const val RELEASED = 4
    }
    object RetentionReason {
        const val ELIGIBLE = 0
        const val VIEWPORT = 1
        const val ROW_HIDDEN = 2
        const val IMAGE = 3
        const val CLIPPED = 4
        const val SELECTED = 5
        const val BUDGET = 6
        const val BIND = 7
        const val LAYOUT = 8
        const val CONFIG_CALLBACK = 9
        const val PRESSURE = 10
        const val LOW_MEMORY = 11
        const val DETACH = 12
        const val DISPOSE = 13
        const val PAUSE = 14
        const val RESUME = 15
        const val ADMITTED = 16
        const val REJECTED = 17
        const val HANDOFF = 18
        const val BIND_CHANGED = 19
        const val SEARCH = 20
        const val INACTIVE = 21
    }

    object PlacementEvent {
        const val REQUEST = 0
        const val PRE_DRAW = 1
        const val ADJUST_REQUEST = 2
        const val CONTENT_READY = 3
        const val OBSERVED = 4
        const val CANCELLED_BY_DRAG = 5
    }

    // Allow the one existing LIMIT_REACHED emission, then avoid further observation lookups.
    val acceptingEvents: Boolean get() = events <= MAX_EVENTS

    // All observations share the existing finite budget; no additional logger or allowance.
    private fun admitEvent(): Boolean {
        if (events > MAX_EVENTS) return false
        if (events++ != MAX_EVENTS) return true
        try { Log.i(TAG, "reader=$reader event=LIMIT_REACHED count=$MAX_EVENTS") }
        catch (_: Exception) { } catch (_: OutOfMemoryError) { }
        return false
    }

    // flags: active=1, source=2, attached=4, liveJob=8, bitmap=16, retainedGraphic=32.
    // Additional row flags: full config equal=64, available width equal=128,
    // status hidden=256, measured image equals its accepted dimensions=512.
    // BIND_CHANGE detail: different diagram/key=1, zoom=2, normalized appearance=4.
    // APPEARANCE detail: normalized settings=1, full configuration mismatch=2.
    // keep: requested SVG=1/presentation=2; actually kept SVG=4/presentation=8.
    fun record(row: Int, generation: Long, revision: Long, event: Int,
        width: Int, height: Int, renderedWidth: Int, oldWidth: Int, oldHeight: Int,
        detail: Int, bindDepth: Int, scheduleDepth: Int, flags: Int, keep: Int = 0, bytes: Long = 0L) {
        if (!admitEvent()) return
        try {
            val elapsed = (SystemClock.elapsedRealtimeNanos() - started) / 1_000L
            val name = when (event) {
                Event.BIND_CHANGE -> "BIND_CHANGE"
                Event.SOURCE_OR_INACTIVE -> "SOURCE_OR_INACTIVE"
                Event.APPEARANCE -> "APPEARANCE"
                Event.SET_INACTIVE -> "SET_INACTIVE"
                Event.RELEASE -> "RELEASE"
                Event.DETACH -> "DETACH"
                Event.ATTACH -> "ATTACH"
                Event.WIDTH_CHANGED -> "WIDTH_CHANGED"
                Event.SCHEDULE_RESTART -> "SCHEDULE_RESTART"
                Event.SCHEDULE_LAUNCH -> "SCHEDULE_LAUNCH"
                Event.PUBLISHED -> "PUBLISHED"
                Event.PRESENTATION_RESUMED -> "PRESENTATION_RESUMED"
                else -> "UNKNOWN_EVENT"
            }
            Log.i(TAG, "reader=$reader row=$row generation=$generation revision=$revision event=$name " +
                "elapsedUs=$elapsed width=$width height=$height renderedWidth=$renderedWidth " +
                "oldWidth=$oldWidth oldHeight=$oldHeight detail=$detail flags=$flags " +
                "bindDepth=$bindDepth scheduleDepth=$scheduleDepth keep=$keep bytes=$bytes")
        } catch (_: Exception) { } catch (_: OutOfMemoryError) { }
    }

    // Reader decision flags: old active=1, incoming active=2, requested pause=4,
    // same presentation=8, searching=16, callback registration=32, shown=64,
    // window visible=128, pause eligible=256, actual admission branch=512, loading=1024.
    // Lifecycle flags: route active=1, resumed=2, same document=4, text surface=8,
    // reader visible=16. Candidate/prune flags use the row flags above.
    // detail is the failed visibility check for PRUNED, or the delivered trim level.
    // remaining=-1 means no budget subtraction was observed by this record.
    fun retention(generation: Long, revision: Long, kind: Int, reason: Int, detail: Int,
        row: Int, flags: Int, windowVisibility: Int, bytes: Long, remaining: Long, count: Int) {
        if (!admitEvent()) return
        try {
            val elapsed = (SystemClock.elapsedRealtimeNanos() - started) / 1_000L
            Log.i(TAG, "reader=$reader row=$row generation=$generation revision=$revision event=RETENTION " +
                "elapsedUs=$elapsed kind=$kind reason=$reason detail=$detail flags=$flags " +
                "windowVisibility=$windowVisibility bytes=$bytes remaining=$remaining count=$count")
        } catch (_: Exception) { } catch (_: OutOfMemoryError) { }
    }

    /** Numeric positions only. A requested offset is never reported as a realized viewport. */
    fun placement(generation: Long, revision: Long, event: Int, index: Int,
        savedOffset: Int, fraction: Float, zoom: Float, row: Int, top: Int, height: Int,
        firstIndex: Int, firstTop: Int, paddingTop: Int, requestOffset: Int, requestKnown: Boolean, restoring: Boolean) {
        if (!admitEvent()) return
        try {
            val name = when (event) {
                PlacementEvent.REQUEST -> "REQUEST"
                PlacementEvent.PRE_DRAW -> "PRE_DRAW"
                PlacementEvent.ADJUST_REQUEST -> "ADJUST_REQUEST"
                PlacementEvent.CONTENT_READY -> "CONTENT_READY"
                PlacementEvent.OBSERVED -> "OBSERVED"
                PlacementEvent.CANCELLED_BY_DRAG -> "CANCELLED_BY_DRAG"
                else -> "UNKNOWN"
            }
            val elapsed = (SystemClock.elapsedRealtimeNanos() - started) / 1_000L
            // Missing holders/first rows use -1 indices/identities and Int.MIN_VALUE geometry.
            // requestOffset is relative to the layout's padded start; View.top is not a decorated edge.
            Log.i(TAG, "reader=$reader row=$row generation=$generation placementRevision=$revision " +
                "event=PLACEMENT_$name elapsedUs=$elapsed targetIndex=$index savedOffset=$savedOffset " +
                "savedFraction=$fraction zoom=$zoom targetTop=$top targetHeight=$height " +
                "firstIndex=$firstIndex firstTop=$firstTop paddingTop=$paddingTop requestKnown=${if (requestKnown) 1 else 0} " +
                "requestOffset=$requestOffset restoring=${if (restoring) 1 else 0}")
        } catch (_: Exception) { } catch (_: OutOfMemoryError) { }
    }

    companion object {
        private const val TAG = "AllDocDiagramRow"
        private const val MAX_EVENTS = 96
        private val sequence = AtomicInteger()

        fun start(): DiagramRowLifecycleTrace? = if (BuildConfig.DIAGRAM_TIMING) {
            try { DiagramRowLifecycleTrace() } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
        } else null
    }
}
