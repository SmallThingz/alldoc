package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.os.CancellationSignal
import android.os.Looper
import android.os.OperationCanceledException
import android.os.SystemClock
import android.util.Log
import app.smallthingz.alldoc.BuildConfig
import app.smallthingz.alldoc.pdf.PdfColdPhaseProbe
import java.lang.ref.WeakReference
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger

/** Explicit QA build only. Never records document content, names, paths or source identifiers. */
internal class ReaderTiming internal constructor(
    private val origin: Origin,
    private val clock: () -> Long = SystemClock::elapsedRealtimeNanos,
    private val emit: (String) -> Unit = { Log.i("AllDocReaderTime", it) },
    private val openObservation: Open? = null,
) {
    enum class Origin { SOURCE, INDEXED }
    enum class Stage {
        OPEN_STARTED, METADATA_READY, SNAPSHOT_READY, ENGINE_STARTED, TEXT_STARTED,
        SPOOL_READY, PAGES_READY, BIDI_READY, ENGINE_READY, PREPARED, CANCELLED, FAILED,
    }

    private val id = sequence.incrementAndGet()
    private val started = try { clock() } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }

    fun mark(stage: Stage) {
        val start = started ?: return
        // Optional observation must not replace the result, cancellation or original failure.
        try {
            val now = clock()
            if (origin == Origin.SOURCE) openObservation?.markSource(stage, now)
            emit("job=$id origin=${origin.name} phase=${stage.name} elapsedUs=${(now - start) / 1_000L}")
        }
        catch (_: Exception) { } catch (_: OutOfMemoryError) { }
    }

    val recordsPdfEngine: Boolean get() = origin == Origin.SOURCE && openObservation != null && started != null

    val pdfBaseObservation: Open?
        get() = if (recordsPdfEngine) openObservation?.takeIf { it.captureFirstPdfBase } else null

    fun confirmPdfEngineRoute() {
        if (recordsPdfEngine) openObservation?.confirmPdfEngineRoute()
    }

    fun markPdfEngine(phase: Open.PdfEnginePhase, result: Open.Outcome? = null) {
        if (!recordsPdfEngine) return
        try { openObservation?.markPdfEngine(phase, clock(), result) }
        catch (_: Exception) { } catch (_: OutOfMemoryError) { }
    }

    fun <T> complete(signal: CancellationSignal, block: (ReaderTiming?) -> T): T {
        mark(Stage.OPEN_STARTED)
        val result = try { block(this) } catch (failure: Throwable) {
            mark(if (failure is OperationCanceledException && signal.isCanceled) Stage.CANCELLED else Stage.FAILED)
            throw failure
        }
        // The PreparedDocument exists; this is not a UI publication or presented-frame event.
        mark(Stage.PREPARED)
        return result
    }

    /** One test-owned async open. Fixed slots, no retained file metadata or process-wide listener. */
    internal class Open(
        val expectedEpoch: Long,
        private val expectedSourceSha256: String,
        val captureFirstPdfBase: Boolean = false,
    ) {
        enum class Phase { PREPARE, PAGINATE, RESTORE_WAIT, RESTORE }
        enum class PdfEnginePhase { DOCUMENT_PROBE, FONT_ADMISSION, PLATFORM_PDF_OPEN }
        enum class Outcome { COMPLETE, FAILED, CANCELLED, STALE }

        data class Span(val phase: Phase, val startNs: Long, val endNs: Long?, val outcome: Outcome?)
        data class PdfEngineSpan(val phase: PdfEnginePhase, val startNs: Long, val endNs: Long?, val outcome: Outcome?)
        data class SourceMark(val stage: Stage, val atNs: Long)
        class PdfBaseSample(val probe: PdfColdPhaseProbe, val startNs: Long, val endNs: Long,
            val offMain: Boolean, private val renderedBitmap: WeakReference<Bitmap>) {
            fun matches(bitmap: Bitmap) = renderedBitmap.get() === bitmap
        }
        data class Snapshot(
            val documentEpoch: Long, val epochAcceptedNs: Long, val sourceAdmittedNs: Long?,
            val sourceMatched: Boolean?, val restoredStateAvailable: Boolean?, val metadataPublishedNs: Long?,
            val finishedNs: Long?,
            val outcome: Outcome?, val spans: List<Span>, val sourceStages: List<SourceMark>,
            val pdfEngineSpans: List<PdfEngineSpan>?,
        )

        private val unset = Long.MIN_VALUE
        private var epochAcceptedNs = unset
        private var sourceAdmittedNs = unset
        private var sourceMatched: Boolean? = null
        private var restoredStateAvailable: Boolean? = null
        private var metadataPublishedNs = unset
        private var finishedNs = unset
        private var outcome: Outcome? = null
        private val starts = LongArray(Phase.entries.size) { unset }
        private val ends = LongArray(Phase.entries.size) { unset }
        private val outcomes = arrayOfNulls<Outcome>(Phase.entries.size)
        private val sourceStages = LongArray(Stage.entries.size) { unset }
        private var pdfEngineSelected = false
        private val pdfEngineStarts = LongArray(PdfEnginePhase.entries.size) { unset }
        private val pdfEngineEnds = LongArray(PdfEnginePhase.entries.size) { unset }
        private val pdfEngineOutcomes = arrayOfNulls<Outcome>(PdfEnginePhase.entries.size)
        private var firstPdfBaseClaimed = false
        private var firstPdfBaseSample: PdfBaseSample? = null
        private fun active() = epochAcceptedNs != unset && finishedNs == unset

        @Synchronized fun acceptEpoch(epoch: Long): Boolean {
            if (epoch != expectedEpoch || epochAcceptedNs != unset) return false
            epochAcceptedNs = System.nanoTime()
            return true
        }

        @Synchronized fun start(phase: Phase) {
            if (active()) starts[phase.ordinal] = System.nanoTime()
        }

        @Synchronized fun end(phase: Phase, result: Outcome) {
            if (active() && starts[phase.ordinal] != unset) {
                ends[phase.ordinal] = System.nanoTime()
                outcomes[phase.ordinal] = result
            }
        }

        @Synchronized fun markSource(stage: Stage, atNs: Long) {
            if (active()) sourceStages[stage.ordinal] = atNs
        }

        @Synchronized fun confirmPdfEngineRoute() {
            if (active()) pdfEngineSelected = true
        }

        @Synchronized fun markPdfEngine(phase: PdfEnginePhase, atNs: Long, result: Outcome?) {
            if (!active()) return
            val index = phase.ordinal
            if (result == null) pdfEngineStarts[index] = atNs
            else if (pdfEngineStarts[index] != unset) {
                pdfEngineEnds[index] = atNs
                pdfEngineOutcomes[index] = result
            }
        }

        @Synchronized fun admitSource(hash: String) {
            if (active()) {
                sourceAdmittedNs = System.nanoTime()
                sourceMatched = hash == expectedSourceSha256
            }
        }

        @Synchronized fun recordRestoredState(available: Boolean) {
            if (active()) restoredStateAvailable = available
        }

        @Synchronized fun publishMetadata() {
            if (active()) metadataPublishedNs = System.nanoTime()
        }

        @Synchronized fun finish(result: Outcome) {
            if (active()) {
                finishedNs = System.nanoTime()
                outcome = result
            }
        }

        // Page pixels can arrive after the model's existing open-stage terminal.
        @Synchronized fun claimFirstPdfBase(width: Int): PdfColdPhaseProbe? {
            if (!captureFirstPdfBase || firstPdfBaseClaimed || !pdfEngineSelected || sourceMatched != true ||
                metadataPublishedNs == unset || (outcome != null && outcome != Outcome.COMPLETE)) return null
            firstPdfBaseClaimed = true
            return try { PdfColdPhaseProbe(page = 0, width = width) } catch (_: OutOfMemoryError) { null }
        }

        @Synchronized fun recordFirstPdfBase(probe: PdfColdPhaseProbe, startNs: Long, endNs: Long, bitmap: Bitmap) {
            try {
                firstPdfBaseSample = PdfBaseSample(probe, startNs, endNs,
                    Looper.myLooper() != Looper.getMainLooper(), WeakReference(bitmap))
            } catch (_: Exception) { } catch (_: OutOfMemoryError) { }
        }

        @Synchronized fun firstPdfBase(epoch: Long, bitmap: Bitmap): PdfBaseSample? =
            if (epoch == expectedEpoch && outcome == Outcome.COMPLETE)
                firstPdfBaseSample?.takeIf { it.matches(bitmap) } else null

        @Synchronized fun snapshot(epoch: Long): Snapshot? {
            if (epoch != expectedEpoch || epochAcceptedNs == unset || sourceMatched == false) return null
            fun observed(value: Long) = value.takeUnless { it == unset }
            return Snapshot(expectedEpoch, epochAcceptedNs, observed(sourceAdmittedNs), sourceMatched,
                restoredStateAvailable, observed(metadataPublishedNs), observed(finishedNs), outcome,
                Phase.entries.mapNotNull { phase ->
                    val index = phase.ordinal
                    observed(starts[index])?.let { Span(phase, it, observed(ends[index]), outcomes[index]) }
                }, Stage.entries.mapNotNull { stage -> observed(sourceStages[stage.ordinal])?.let { SourceMark(stage, it) } },
                if (pdfEngineSelected) PdfEnginePhase.entries.mapNotNull { phase ->
                    val index = phase.ordinal
                    observed(pdfEngineStarts[index])?.let {
                        PdfEngineSpan(phase, it, observed(pdfEngineEnds[index]), pdfEngineOutcomes[index])
                    }
                } else null)
        }
    }

    companion object {
        private val sequence = AtomicInteger()

        fun observeOpen(epoch: Long, expectedSourceSha256: String, captureFirstPdfBase: Boolean = false): Open? =
            if (BuildConfig.DEBUG && BuildConfig.READER_TIMING) Open(epoch, expectedSourceSha256, captureFirstPdfBase) else null

        fun <T> measure(origin: Origin, signal: CancellationSignal, openObservation: Open? = null,
            block: (ReaderTiming?) -> T): T {
            if (!BuildConfig.READER_TIMING) return block(null)
            val timing = try {
                if (BuildConfig.DEBUG && openObservation != null)
                    ReaderTiming(origin, clock = System::nanoTime, openObservation = openObservation)
                else ReaderTiming(origin)
            } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
            return if (timing == null) block(null) else timing.complete(signal, block)
        }
    }
}

/** Times the existing stage body, with identical return, exception and cancellation propagation. */
internal inline fun <T> ReaderTiming.Open?.measureOpenStage(
    phase: ReaderTiming.Open.Phase, signal: CancellationSignal, block: () -> T,
): T {
    if (this == null) return block()
    start(phase)
    var result = ReaderTiming.Open.Outcome.FAILED
    try {
        return block().also { result = ReaderTiming.Open.Outcome.COMPLETE }
    } catch (failure: Throwable) {
        if (signal.isCanceled || failure is CancellationException) result = ReaderTiming.Open.Outcome.CANCELLED
        throw failure
    } finally {
        end(phase, result)
    }
}

/** Adds wall-clock detail only to the existing owned SOURCE observation. */
internal inline fun <T> ReaderTiming?.measurePdfEnginePhase(
    phase: ReaderTiming.Open.PdfEnginePhase, signal: CancellationSignal, block: () -> T,
): T {
    if (this?.recordsPdfEngine != true) return block()
    markPdfEngine(phase)
    var result = ReaderTiming.Open.Outcome.FAILED
    try {
        return block().also { result = ReaderTiming.Open.Outcome.COMPLETE }
    } catch (failure: Throwable) {
        if (failure is OperationCanceledException && signal.isCanceled) result = ReaderTiming.Open.Outcome.CANCELLED
        throw failure
    } finally {
        markPdfEngine(phase, result)
    }
}
