package app.smallthingz.alldoc.pdf

import android.os.CancellationSignal
import app.smallthingz.alldoc.pdf.NativePdfExports.ReaderPageResult

/** One source-session owner. Only a validated immutable-source proof survives requests. */
internal class PdfReaderEligibility(private val immutableSnapshot: Boolean) {
    // Page-index metadata has its own budget; it retains no pixels, documents or descriptors.
    // Do not tie this to the three-entry/16 MiB palette-specific derivative cache.
    private val rejected = LinkedHashMap<Int, Unit>(16, .75f, true)

    // Issuing an optional probe does not change the memo's access order.
    fun hasProof(page: Int): Boolean = immutableSnapshot && rejected.containsKey(page)

    fun read(page: Int, signal: CancellationSignal, producer: () -> ReaderPageResult): ReaderPageResult {
        signal.throwIfCanceled()
        if (immutableSnapshot && rejected[page] != null) return ReaderPageResult.ProvenImmutableSourceReject
        val result = producer()
        try { signal.throwIfCanceled() }
        catch (failure: Throwable) {
            if (result is ReaderPageResult.Applied) {
                try { result.descriptor.close() }
                catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
            }
            throw failure
        }
        if (immutableSnapshot && result === ReaderPageResult.ProvenImmutableSourceReject) {
            while (rejected.size >= MAX_PROVEN_PAGES) {
                val oldest = rejected.entries.iterator()
                oldest.next(); oldest.remove()
            }
            rejected[page] = Unit
        }
        return result
    }

    fun clear() { rejected.clear() }

    private companion object { const val MAX_PROVEN_PAGES = 1024 }
}
