package app.smallthingz.alldoc.engine

import android.content.Context
import android.os.CancellationSignal
import android.os.Looper
import android.os.OperationCanceledException
import app.smallthingz.alldoc.fonts.DocumentFontSnapshot
import app.smallthingz.alldoc.fonts.DocumentFontStores
import java.io.Closeable
import java.io.IOException

/** Borrowed capability; the document session, not a text row, owns its lifetime. */
internal interface NativeDiagramSessionOwner {
    val nativeDiagramSession: NativeDiagramRenderSession?
}

internal val DocumentSession.nativeDiagramSession: NativeDiagramRenderSession?
    get() = (this as? NativeDiagramSessionOwner)?.nativeDiagramSession

/** One document's native routes and immutable font environment; construction performs no I/O. */
internal class NativeDiagramRenderSession(
    context: Context,
    managed: DocumentFontSnapshot? = null,
    private val acquirePlan: ((CancellationSignal) -> DiagramFontPlan)? = null,
    private val renderNative: ((Context, String, String, CancellationSignal, DiagramFontPlan, DiagramSelectionMode) -> DiagramGraphic)? = null,
    preparedPlan: DiagramFontPlan? = null,
    val requiresFontPlan: Boolean = true,
) : Closeable {
    private val appContext = context.applicationContext
    private val state = Any()
    private val acquisition = Any()
    private var closed = false
    private var plan: DiagramFontPlan? = preparedPlan?.also {
        require(managed == null || managed.generation == it.managedGeneration) {
            "Prepared diagram fonts do not match the admitted managed inventory"
        }
    }?.retain()
    private var input: DocumentFontSnapshot? = if (plan == null) managed?.retain() else null

    /** Identity only: callers still need an owned preparePlan loan before using this environment. */
    val preparedPlanFingerprint: String? get() = synchronized(state) { plan?.fingerprint }

    /** Returns an independent environment loan for cache admission and synchronous source opening. */
    fun preparePlan(signal: CancellationSignal): DiagramFontPlan {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Diagram font preparation must run on a worker." }
        return borrowPlan(signal)
    }

    fun render(source: String, engine: String, signal: CancellationSignal,
        selectionMode: DiagramSelectionMode = DiagramSelectionMode.NONE,
        readerPaper: DiagramReaderPaper? = null): DiagramGraphic {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Diagram layout must run on a worker." }
        signal.throwIfCanceled()
        synchronized(state) { if (closed) throw OperationCanceledException() }
        val math = engine == "math"
        if (!math && engine != "mermaid" && engine != "dot") throw IOException("Unsupported diagram language: $engine")
        val cohort = DiagramReaderCohort.resolve(source, engine, selectionMode, readerPaper)
        val loan = if (math) null else borrowPlan(signal)
        var result: DiagramGraphic? = null
        var primary: Throwable? = null
        try {
            signal.throwIfCanceled()
            result = if (loan == null) NativeDiagramWorkerBinding.renderMath(appContext, source, signal, selectionMode)
                else renderNative?.invoke(appContext, source, engine, signal, loan, cohort.selection)
                    ?: NativeDiagramWorkerBinding.renderWithFonts(appContext, source, engine, signal, loan, cohort.selection, cohort.paper)
            signal.throwIfCanceled()
            synchronized(state) { if (closed) throw OperationCanceledException() }
            return result
        } catch (failure: Throwable) {
            primary = failure
            try { result?.close() } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
            throw failure
        } finally {
            try { loan?.close() } catch (cleanup: Throwable) {
                if (primary != null) {
                    if (cleanup !== primary) primary.addSuppressed(cleanup)
                } else {
                    // The caller cannot own a successful result when retiring its request loan fails.
                    try { result?.close() } catch (closing: Throwable) { if (closing !== cleanup) cleanup.addSuppressed(closing) }
                    throw cleanup
                }
            }
        }
    }

    private fun borrowPlan(signal: CancellationSignal): DiagramFontPlan = synchronized(acquisition) acquire@ {
        signal.throwIfCanceled()
        synchronized(state) {
            if (closed) throw OperationCanceledException()
            plan?.let { return@acquire it.retain() }
        }
        var candidate: DiagramFontPlan? = null
        try {
            candidate = acquirePlan?.invoke(signal) ?: acquireDefaultPlan(signal)
            signal.throwIfCanceled()
            synchronized(state) {
                if (closed) throw OperationCanceledException()
                plan = candidate
                candidate = null
                requireNotNull(plan).retain()
            }
        } catch (failure: Throwable) {
            try { candidate?.close() } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private fun acquireDefaultPlan(signal: CancellationSignal): DiagramFontPlan {
        val store = DocumentFontStores.forApplication(appContext)
        val managed = synchronized(state) {
            if (closed) throw OperationCanceledException()
            input?.retain()
        } ?: store.acquire { signal.throwIfCanceled() }
        var result: DiagramFontPlan? = null
        var primary: Throwable? = null
        try {
            result = NativeDiagramFontPlan.acquireOrdinary(appContext, store, managed, signal)
            return result
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            try { managed.close() } catch (cleanup: Throwable) {
                if (primary != null) {
                    if (cleanup !== primary) primary.addSuppressed(cleanup)
                } else {
                    try { result?.close() } catch (closing: Throwable) { if (closing !== cleanup) cleanup.addSuppressed(closing) }
                    throw cleanup
                }
            }
        }
    }

    override fun close() {
        val ownedPlan: DiagramFontPlan?
        val ownedInput: DocumentFontSnapshot?
        synchronized(state) {
            if (closed) return
            closed = true
            ownedPlan = plan; plan = null
            ownedInput = input; input = null
        }
        // Never wait for worker acquisition on Main. Late candidates retire before publication.
        var planFailure: Throwable? = null
        var inputFailure: Throwable? = null
        try { ownedPlan?.close() } catch (failure: Throwable) { planFailure = failure }
        try { ownedInput?.close() } catch (failure: Throwable) { inputFailure = failure }
        val failure = planFailure ?: inputFailure
        if (failure != null) {
            if (inputFailure != null && inputFailure !== failure) failure.addSuppressed(inputFailure)
            throw failure
        }
    }
}
