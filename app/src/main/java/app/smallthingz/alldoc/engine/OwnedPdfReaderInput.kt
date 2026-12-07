package app.smallthingz.alldoc.engine

import android.content.Context
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import app.smallthingz.alldoc.pdf.NativePdfExports
import app.smallthingz.alldoc.pdf.PdfDocument
import java.io.Closeable
import java.io.File
import java.io.IOException

/** The native reader's lease on the SAME app-owned snapshot and stock producer.
 * No renderer, Activity, URI grant, worker or second snapshot algorithm lives here. */
internal class OwnedPdfReaderInput private constructor(private var input: OwnedDocumentInput?) : Closeable {
    private enum class Phase { EMPTY, ACQUIRING, READY, FAILED, CLOSED }

    private var phase = if (input == null) Phase.EMPTY else Phase.READY
    private var admissionSource: Closeable? = null
    private var admissionRetired = false
    private var closing = false
    private var descriptorInFlight = false
    private var pendingDescriptorClose: Closeable? = null
    private var pendingDeletion: OwnedDocumentInput? = null

    val isReady: Boolean get() = synchronized(this) { phase == Phase.READY }

    /** A late result could not close. The worker must retire and explicitly close this owner. */
    val hasPendingDescriptorClose: Boolean get() = synchronized(this) { pendingDescriptorClose != null }

    /** Compatibility factory could not finish rollback. Retry only this owner. */
    class AdmissionCleanupFailure internal constructor(
        val owner: OwnedPdfReaderInput, cause: Throwable, cleanup: Throwable,
    ) : IOException("PDF input admission cleanup is unconfirmed", cause) {
        init { if (cleanup !== cause) addSuppressed(cleanup) }
    }

    companion object {
        /** Publish an empty holder before giving it any descriptor or snapshot. */
        fun empty(): OwnedPdfReaderInput = OwnedPdfReaderInput(null)

        /** Retain an already-admitted snapshot without copying or opening a second renderer. */
        fun retain(input: OwnedDocumentInput): OwnedPdfReaderInput = OwnedPdfReaderInput(input.retain())

        /** Existing Kotlin convenience; JNI should keep an empty holder and use instance admit. */
        fun admit(context: Context, fd: ParcelFileDescriptor, signal: CancellationSignal,
            checkCurrent: () -> Unit): OwnedPdfReaderInput {
            val owner = empty()
            try {
                owner.admit(context, fd, signal, checkCurrent)
            } catch (failure: Throwable) {
                try { owner.close() }
                catch (cleanup: Throwable) { throw AdmissionCleanupFailure(owner, failure, cleanup) }
                throw failure
            }
            return owner
        }
    }

    /**
     * On the existing worker, consume fd on the first call to an empty holder.
     * A nonempty holder rejects before taking custody of another descriptor.
     * On failure retain any snapshot or failed source-close for explicit close.
     * onAdopt runs exactly once after transfer, before checking or copying.
     * It must only clear the caller's ownership reference: do not throw, close, or reenter.
     */
    fun admit(context: Context, fd: ParcelFileDescriptor, signal: CancellationSignal,
        checkCurrent: () -> Unit, onAdopt: () -> Unit = {}): Unit = admitSnapshot(
        fd,
        createSnapshot = {
            PdfDocument.configure(context)
            DocumentEngine.newSnapshot(context)
        },
        copy = { snapshot, prefix ->
            val seekable = try { Os.pread(fd.fileDescriptor, ByteArray(0), 0, 0, 0); true }
                catch (_: ErrnoException) { false }
            DocumentEngine.copyInput(fd, snapshot, DocumentEngine.PDF_INPUT_LIMIT,
                seekable, signal, prefix = prefix, checkCurrent = checkCurrent)
        },
        checkCurrent = { checkCurrent(); signal.throwIfCanceled() },
        onAdopt = onAdopt,
    )

    // The shared custody path can be exercised on the JVM without an Android FD.
    // Production creates a private newSnapshot and writes only via copyInput.
    internal fun admitSnapshot(source: Closeable, createSnapshot: () -> File,
        copy: (File, ByteArray) -> Long, checkCurrent: () -> Unit = {}, onAdopt: () -> Unit = {}) {
        synchronized(this) {
            check(phase == Phase.EMPTY) { "PDF input was already used" }
            admissionSource = source
            phase = Phase.ACQUIRING
        }
        var failure: Throwable? = null
        try {
            onAdopt()
            checkCurrent()
            val snapshot = createSnapshot()
            // Install custody before any writer is opened. Close cannot take
            // the owner while this admission is in flight.
            synchronized(this) { input = OwnedDocumentInput(snapshot) }
            val prefix = ByteArray(5)
            val count = copy(snapshot, prefix)
            if (count < prefix.size || !prefix.contentEquals(byteArrayOf(37, 80, 68, 70, 45)))
                throw IOException("The admitted input is not a PDF")
        } catch (error: Throwable) {
            failure = error
        }
        try { closeAdmissionSource() }
        catch (cleanup: Throwable) {
            val first = failure
            if (first == null) failure = cleanup
            else if (cleanup !== first) first.addSuppressed(cleanup)
        }
        if (failure == null) try { checkCurrent() }
        catch (error: Throwable) { failure = error }
        synchronized(this) {
            if (failure == null && admissionRetired) failure = IOException("PDF input retired during admission")
            phase = if (failure == null) Phase.READY else Phase.FAILED
        }
        failure?.let { throw it }
    }

    private fun closeAdmissionSource() {
        val source = synchronized(this) { admissionSource } ?: return
        source.close()
        synchronized(this) { admissionSource = null }
    }

    fun openOriginal(signal: CancellationSignal, checkCurrent: () -> Unit): ParcelFileDescriptor =
        requireNotNull(withInput(signal, checkCurrent) {
            ParcelFileDescriptor.open(it.file, ParcelFileDescriptor.MODE_READ_ONLY)
        })

    fun preparePage(original: ParcelFileDescriptor, page: Int, paper: Int, ink: Int,
        roughness: Int, signal: CancellationSignal, checkCurrent: () -> Unit): ParcelFileDescriptor? =
        withInput(signal, checkCurrent) { held ->
            require(page >= 0)
            fun rgb(value: Int) = (value and 0xffffff).toString(16).padStart(6, '0')
            if (!NativePdfExports.available()) return@withInput null
            when (val result = NativePdfExports.readerOwnedPage(original, held, page,
                rgb(paper), rgb(ink), signal, roughness, checkCurrent)) {
                is NativePdfExports.ReaderPageResult.Applied -> result.descriptor
                else -> null // authored; never a different copied source
            }
        }

    private fun withInput(signal: CancellationSignal, checkCurrent: () -> Unit,
        work: (OwnedDocumentInput) -> ParcelFileDescriptor?): ParcelFileDescriptor? =
        withDescriptor({ checkCurrent(); signal.throwIfCanceled() }, work)

    // One synchronous result slot on the original worker. Close may retire
    // a blocked operation without joining it; the scoped input stays owned.
    // The Closeable bound lets JVM tests exercise this exact custody path.
    internal fun <D : Closeable> withDescriptor(checkCurrent: () -> Unit,
        work: (OwnedDocumentInput) -> D?): D? {
        val held = synchronized(this) {
            check(phase == Phase.READY) { "PDF input is not ready" }
            check(!descriptorInFlight && pendingDescriptorClose == null) { "PDF descriptor cleanup is pending" }
            checkNotNull(input).retain().also { descriptorInFlight = true }
        }
        var descriptor: D? = null
        var released = false
        try {
            checkCurrent()
            descriptor = work(held)
            checkCurrent()
            synchronized(this) {
                check(phase == Phase.READY && input === held) { "PDF input retired during work" }
                released = true
                release(held)
            }
            return descriptor
        } catch (failure: Throwable) {
            val late = descriptor
            if (late != null) try { late.close() }
            catch (cleanup: Throwable) {
                // Do not retry implicitly or let another call overwrite this
                // object. Only explicit owner close can settle this debt.
                synchronized(this) { pendingDescriptorClose = late }
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            if (!released) try { release(held) }
            catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
            throw failure
        } finally {
            synchronized(this) { descriptorInFlight = false }
        }
    }

    private fun release(held: OwnedDocumentInput) {
        try { held.release() }
        catch (failure: Throwable) {
            synchronized(this) { pendingDeletion = held }
            throw failure
        }
    }

    override fun close() {
        synchronized(this) {
            if (phase == Phase.ACQUIRING) {
                admissionRetired = true
                throw IOException("PDF input admission is still in flight; close again on its worker")
            }
            if (closing) throw IOException("PDF input close is still in flight")
            phase = Phase.CLOSED
            closing = true
        }
        try {
            val descriptorFailure = try { closeLateDescriptor(); null }
            catch (failure: Throwable) { failure }
            // Late output debt and snapshot custody are independent. Try both
            // on every explicit close; either failed owner remains retryable.
            try { closeInput() }
            catch (failure: Throwable) {
                if (descriptorFailure == null) throw failure
                if (failure !== descriptorFailure) descriptorFailure.addSuppressed(failure)
            }
            if (descriptorFailure != null) throw descriptorFailure
        } finally {
            synchronized(this) { closing = false }
        }
    }

    private fun closeLateDescriptor() {
        val pending = synchronized(this) {
            val debt = pendingDescriptorClose ?: return
            if (descriptorInFlight) throw IOException("PDF descriptor cleanup is still in flight")
            debt
        }
        pending.close()
        synchronized(this) { pendingDescriptorClose = null }
    }

    private fun closeInput() {
        closeAdmissionSource()
        val held = synchronized(this) { input.also { input = null } }
        if (held != null) { release(held); return }
        val pending = synchronized(this) { pendingDeletion } ?: return
        // The reference was already decremented by release; retry ONLY deletion.
        pending.retryDelete()
        synchronized(this) { if (pendingDeletion === pending) pendingDeletion = null }
    }
}
