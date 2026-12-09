package app.smallthingz.alldoc.engine

import android.content.Context
import android.os.CancellationSignal
import android.os.Looper
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.IOException

// Same-thread callback to the original Rust worker's scoped cancellation key.
// A missing, foreign, expired or cancelled key is always false.
private external fun pdfCallCurrent(nonce: Long): Boolean

/** JNI custody adapter only: the existing snapshot and stock PDF producer do all work.
 * Promote this EMPTY holder globally before admitting any FD. No Activity is retained. */
internal class ManagedPdfInput private constructor(private val context: Context) : Closeable {
    private val worker = Thread.currentThread()
    private val input = OwnedPdfReaderInput.empty()
    private var incoming: ParcelFileDescriptor? = null
    private var outgoing: ParcelFileDescriptor? = null
    private var admissionAttempted = false
    private var admitted = false
    private var closed = false

    companion object {
        @JvmStatic fun newEmpty(context: Context): ManagedPdfInput {
            check(Looper.myLooper() != Looper.getMainLooper()) { "PDF input requires its worker" }
            return ManagedPdfInput(checkNotNull(context.applicationContext))
        }
    }

    private fun onWorker() {
        check(Thread.currentThread() === worker) { "PDF input belongs to another worker" }
    }
    private fun current(nonce: Long) {
        onWorker()
        if (closed || !pdfCallCurrent(nonce)) throw OperationCanceledException()
    }
    private fun begin(nonce: Long) {
        current(nonce)
        check(incoming == null && outgoing == null) { "PDF descriptor handoff is still pending" }
    }
    private fun finishIncoming() {
        incoming?.close() // Failure retains this exact owner for explicit close, not another FD.
        incoming = null
    }

    /** Snapshot defaults once for this accepted flow, before PDF custody/render work.
     * No listener, write, document registration or Activity is created. */
    fun appearance(nonce: Long): IntArray {
        current(nonce)
        val saved = app.smallthingz.alldoc.state.ReaderAppearancePreferences.read {
            context.getSharedPreferences("reader", Context.MODE_PRIVATE)
        }
        current(nonce) // A blocked preference read cannot carry approval into a successor.
        return app.smallthingz.alldoc.state.ReaderAppearancePreferences.encode(saved,
            app.smallthingz.alldoc.BuildConfig.PDF_PAPER_GRAIN_QUALIFIED)
    }

    fun admit(borrowedFd: Int, nonce: Long) {
        begin(nonce)
        check(!admissionAttempted)
        admissionAttempted = true
        // Allocate setup before acquiring an FD; until the explicit adoption
        // acknowledgment this outer holder owns every failed setup path.
        val signal = CancellationSignal()
        val check: () -> Unit = { current(nonce) }
        val adopted: () -> Unit = { incoming = null }
        incoming = ParcelFileDescriptor.fromFd(borrowedFd)
        input.admit(context, checkNotNull(incoming), signal, check, adopted)
        current(nonce)
        admitted = true
    }

    fun openOriginal(nonce: Long): Int {
        begin(nonce)
        check(admitted)
        outgoing = input.openOriginal(CancellationSignal()) { current(nonce) }
        current(nonce)
        return checkNotNull(outgoing).fd
    }

    fun preparePage(borrowedOriginalFd: Int, page: Int, paper: Int, ink: Int,
        roughness: Int, nonce: Long): Int {
        begin(nonce)
        check(admitted)
        incoming = ParcelFileDescriptor.fromFd(borrowedOriginalFd)
        outgoing = input.preparePage(checkNotNull(incoming), page, paper, ink, roughness,
            CancellationSignal()) { current(nonce) }
        // finishCall performs the first close, even when the producer throws.
        current(nonce)
        return outgoing?.fd ?: -1 // Explicit stock fallback, not producer success.
    }

    private fun finishOuterDescriptors() {
        var failure: Throwable? = null
        try { finishIncoming() } catch (error: Throwable) { failure = error }
        try { outgoing?.close(); outgoing = null }
        catch (error: Throwable) {
            val first = failure
            if (first == null) failure = error else if (error !== first) first.addSuppressed(error)
        }
        failure?.let { throw it }
    }

    /** Rust calls this on success AND error, after duplicating any successful FD. */
    fun finishCall() {
        onWorker()
        finishOuterDescriptors()
        if (input.hasPendingDescriptorClose || input.hasPendingExportCleanup)
            throw IOException("PDF input cleanup is unconfirmed")
    }

    override fun close() {
        onWorker()
        closed = true
        var failure: Throwable? = null
        try { finishOuterDescriptors() } catch (error: Throwable) { failure = error }
        try { input.close() }
        catch (error: Throwable) {
            val first = failure
            if (first == null) failure = error else if (error !== first) first.addSuppressed(error)
        }
        failure?.let { throw it }
    }
}
