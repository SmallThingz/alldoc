package app.smallthingz.alldoc.engine

import android.content.Context
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import app.smallthingz.alldoc.pdf.NativePdfExports
import app.smallthingz.alldoc.pdf.PdfDocument
import java.io.Closeable
import java.io.IOException

/** The native reader's lease on the SAME app-owned snapshot and stock producer.
 * No renderer, Activity, URI grant, worker or second snapshot algorithm lives here. */
internal class OwnedPdfReaderInput private constructor(private var input: OwnedDocumentInput?) : Closeable {
    private var pendingDeletion: OwnedDocumentInput? = null

    companion object {
        /** Retain an already-admitted snapshot without copying or opening a second renderer. */
        fun retain(input: OwnedDocumentInput): OwnedPdfReaderInput = OwnedPdfReaderInput(input.retain())

        /** Adopts fd immediately. Called on the existing admitted document worker. */
        fun admit(context: Context, fd: ParcelFileDescriptor, signal: CancellationSignal,
            checkCurrent: () -> Unit): OwnedPdfReaderInput {
            var admitted: OwnedPdfReaderInput? = null
            try { return fd.use {
            checkCurrent(); signal.throwIfCanceled()
            PdfDocument.configure(context)
            val seekable = try { Os.pread(fd.fileDescriptor, ByteArray(0), 0, 0, 0); true }
                catch (_: ErrnoException) { false }
            val snapshot = DocumentEngine.newSnapshot(context)
            var owner: OwnedPdfReaderInput? = null
            try {
                val prefix = ByteArray(5)
                val count = DocumentEngine.copyInput(fd, snapshot, DocumentEngine.PDF_INPUT_LIMIT,
                    seekable, signal, prefix = prefix, checkCurrent = checkCurrent)
                if (count < prefix.size || !prefix.contentEquals(byteArrayOf(37, 80, 68, 70, 45)))
                    throw IOException("The admitted input is not a PDF")
                // copyInput has closed its only writer. This input owner, not
                // a path supplied by a caller, now owns deletion and retention.
                owner = OwnedPdfReaderInput(OwnedDocumentInput(snapshot))
                checkCurrent(); signal.throwIfCanceled()
                owner.also { admitted = it }
            } catch (failure: Throwable) {
                try {
                    if (owner != null) owner.close()
                    else if (!snapshot.delete() && snapshot.exists()) throw IOException("Could not release PDF snapshot")
                } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
                throw failure
            }
            } } catch (failure: Throwable) {
                // ParcelFileDescriptor.use can itself fail while closing after
                // the snapshot was admitted. That failure must not leak it.
                try { admitted?.close() }
                catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
                throw failure
            }
        }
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

    // Close may race a blocked worker: release only this reference, never join.
    // Each synchronous operation holds its own existing input-owner reference.
    private fun withInput(signal: CancellationSignal, checkCurrent: () -> Unit,
        work: (OwnedDocumentInput) -> ParcelFileDescriptor?): ParcelFileDescriptor? {
        val held = synchronized(this) { checkNotNull(input) { "PDF input is closed" }.retain() }
        var descriptor: ParcelFileDescriptor? = null
        var released = false
        try {
            checkCurrent(); signal.throwIfCanceled()
            descriptor = work(held)
            checkCurrent(); signal.throwIfCanceled()
            synchronized(this) {
                check(input === held) { "PDF input retired during work" }
                released = true
                release(held)
            }
            return descriptor
        } catch (failure: Throwable) {
            try { descriptor?.close() }
            catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
            if (!released) try { release(held) }
            catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
            throw failure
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
        val held = synchronized(this) { input.also { input = null } }
        if (held != null) { release(held); return }
        val pending = synchronized(this) { pendingDeletion } ?: return
        // The reference was already decremented by release; retry ONLY deletion.
        pending.retryDelete()
        synchronized(this) { if (pendingDeletion === pending) pendingDeletion = null }
    }
}
