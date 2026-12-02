package app.smallthingz.alldoc.ui

import android.os.Build
import android.os.Trace
import app.smallthingz.alldoc.BuildConfig

/** Optional fixed-name system-trace slices; never include document content or persistent logs. */
internal inline fun <T> traceReaderUi(section: String, block: () -> T): T {
    val enabled = Build.VERSION.SDK_INT >= 29 && Trace.isEnabled()
    if (enabled) Trace.beginSection(section)
    try {
        // No collector lookup or clock reads in ordinary/release builds. System traces
        // retain their existing independent behavior.
        val observer = if (BuildConfig.DEBUG && BuildConfig.READER_TIMING) ReaderUiObservation.current() else null
        val token = observer?.begin(section) ?: -1
        try { return block() }
        finally { if (token >= 0) observer?.end(token) }
    } finally { if (enabled) Trace.endSection() }
}

/** Implemented only by the owned Android test's fixed buffer; no document values. */
internal interface ReaderUiSpanObserver {
    // Implementations must absorb observation failures, preserving the real body result.
    fun begin(section: String): Int
    fun end(token: Int)
}

/** A fullscreen phase may propagate its own observer to its occupied-height render. */
internal interface FullscreenTransitionSpanObserver : ReaderUiSpanObserver {
    val isActive: Boolean
}

/** Synchronous thread-local lease. Only the fullscreen observer permits that specific posted continuation. */
internal object ReaderUiObservation {
    private val observer = ThreadLocal<ReaderUiSpanObserver?>()
    fun current(): ReaderUiSpanObserver? = observer.get()
    fun activeFullscreenTransition(): FullscreenTransitionSpanObserver? =
        (current() as? FullscreenTransitionSpanObserver)?.takeIf { it.isActive }
    fun replace(next: ReaderUiSpanObserver?): ReaderUiSpanObserver? {
        val previous = observer.get()
        if (next == null) observer.remove() else observer.set(next)
        return previous
    }
}

internal inline fun <T> withReaderUiObservation(observer: ReaderUiSpanObserver?, block: () -> T): T {
    if (!BuildConfig.DEBUG || !BuildConfig.READER_TIMING) return block()
    val previous = ReaderUiObservation.replace(observer)
    try { return block() } finally { ReaderUiObservation.replace(previous) }
}

/** Additional worksheet slices exist only in an explicitly opted-in debug measurement. */
internal inline fun <T> timeWorksheetStage(section: String, block: () -> T): T =
    if (BuildConfig.DEBUG && BuildConfig.READER_TIMING && ReaderUiObservation.current() != null)
        traceReaderUi(section, block) else block()

/** Synchronous fullscreen attribution only; release and unobserved binds call the body directly. */
internal inline fun <T> timeFullscreenStage(section: String, block: () -> T): T =
    if (BuildConfig.DEBUG && BuildConfig.READER_TIMING && ReaderUiObservation.activeFullscreenTransition() != null)
        traceReaderUi(section, block)
    else block()
