package app.smallthingz.alldoc.pdf

import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.InterruptedIOException
import java.util.concurrent.CancellationException

internal data class PdfReaderDerivativeKey(val page: Int, val paper: Int, val ink: Int, val roughness: Int = 0)

internal fun pdfReaderCancelled(failure: Throwable, signal: CancellationSignal): Boolean =
    signal.isCanceled || failure is OperationCanceledException || failure is CancellationException ||
        failure is InterruptedIOException || Thread.currentThread().isInterrupted

/** Under the owning PdfDocument monitor. One row and one byte charge per derivative file. */
internal class PdfReaderDerivatives<R : Closeable>(private val immutableSnapshot: Boolean) : Closeable {
    class Live<R>(val renderer: R) {
        // A UI token never holds the renderer or its backing descriptor.
        val selection = Any()
    }

    private class Entry<R>(val bytes: Long, val backing: ParcelFileDescriptor?, var live: Live<R>?)

    private val entries = LinkedHashMap<PdfReaderDerivativeKey, Entry<R>>(16, .75f, true)
    private var closed = false

    fun hasEntry(key: PdfReaderDerivativeKey): Boolean = entries.containsKey(key)

    /**
     * The producer transfers its newly generated fd. Each opener owns its fd even on failure.
     * [openValidatedBacking] receives a duplicate of the exact retained fd already admitted by [open].
     */
    fun acquire(key: PdfReaderDerivativeKey, signal: CancellationSignal,
        produce: () -> ParcelFileDescriptor?,
        openValidatedBacking: ((ParcelFileDescriptor) -> R)? = null,
        open: (ParcelFileDescriptor) -> R): Live<R>? {
        signal.throwIfCanceled()
        check(!closed) { "PDF derivatives are closed" }
        entries[key]?.let { entry ->
            return entry.live ?: reopen(key, entry, signal, openValidatedBacking ?: open)
        }

        val prepared = produce()
        if (prepared == null) {
            signal.throwIfCanceled()
            return null
        }
        var owned: ParcelFileDescriptor? = prepared
        try {
            signal.throwIfCanceled()
            val bytes = prepared.statSize
            require(bytes in 1..MAX_BYTES)
            if (!immutableSnapshot) evictForAdmission(bytes, MAX_RENDERERS, signal)
            reserveRenderer(signal)
            val input = if (immutableSnapshot) duplicate(prepared) else prepared.also { owned = null }
            val live = openLive(input, signal, open)
            try {
                if (immutableSnapshot) {
                    // Keep validated backings until the replacement renderer has opened successfully.
                    evictForAdmission(bytes, MAX_BACKINGS, signal)
                    signal.throwIfCanceled()
                }
                entries[key] = Entry(bytes, owned, live)
                owned = null
                return live
            } catch (failure: Throwable) {
                suppressCleanup(failure) { live.renderer.close() }
                throw failure
            }
        } catch (failure: Throwable) {
            suppressCleanup(failure) { owned?.close() }
            throw failure
        }
    }

    fun rendererFor(key: PdfReaderDerivativeKey, selection: Any?): R? {
        if (selection == null) return null
        // An access-order get promotes the entry even when no renderer can serve the token.
        val live = entries.entries.firstOrNull { it.key == key }?.value?.live ?: return null
        if (live.selection !== selection) return null
        return entries[key]?.live?.renderer
    }

    fun discard(key: PdfReaderDerivativeKey) {
        val entry = entries.remove(key) ?: return
        try { entry.live?.renderer?.close() } catch (failure: Throwable) {
            suppressCleanup(failure) { entry.backing?.close() }
            throw failure
        }
        entry.backing?.close()
    }

    private fun reopen(key: PdfReaderDerivativeKey, entry: Entry<R>, signal: CancellationSignal,
        open: (ParcelFileDescriptor) -> R): Live<R> {
        try {
            reserveRenderer(signal)
            return openLive(duplicate(checkNotNull(entry.backing)), signal, open).also { entry.live = it }
        } catch (failure: Throwable) {
            // A cancelled request can retry an already validated backing. An invalid
            // backing is released so the next normal request asks the worker again.
            if (!pdfReaderCancelled(failure, signal)) suppressCleanup(failure) { discard(key) }
            throw failure
        }
    }

    private fun evictForAdmission(bytes: Long, maxEntries: Int, signal: CancellationSignal) {
        while (entries.size >= maxEntries || entries.values.sumOf { it.bytes } + bytes > MAX_BYTES) {
            signal.throwIfCanceled()
            discard(entries.keys.first())
        }
    }

    private fun reserveRenderer(signal: CancellationSignal) {
        signal.throwIfCanceled()
        if (entries.values.count { it.live != null } >= MAX_RENDERERS) {
            val oldest = entries.entries.first { it.value.live != null }
            val live = checkNotNull(oldest.value.live)
            oldest.value.live = null
            if (oldest.value.backing == null) entries.remove(oldest.key)
            live.renderer.close()
        }
        signal.throwIfCanceled()
    }

    private fun duplicate(backing: ParcelFileDescriptor): ParcelFileDescriptor {
        val descriptor = ParcelFileDescriptor.dup(backing.fileDescriptor)
        try {
            // No other live renderer uses this backing. dup shares the file offset.
            Os.lseek(descriptor.fileDescriptor, 0, OsConstants.SEEK_SET)
            return descriptor
        } catch (failure: Throwable) {
            suppressCleanup(failure) { descriptor.close() }
            throw failure
        }
    }

    private fun openLive(fd: ParcelFileDescriptor, signal: CancellationSignal,
        open: (ParcelFileDescriptor) -> R): Live<R> {
        val renderer = open(fd)
        try {
            signal.throwIfCanceled()
            return Live(renderer)
        } catch (failure: Throwable) {
            suppressCleanup(failure) { renderer.close() }
            throw failure
        }
    }

    private inline fun suppressCleanup(failure: Throwable, cleanup: () -> Unit) {
        try { cleanup() } catch (closing: Throwable) {
            if (closing !== failure) failure.addSuppressed(closing)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        var failure: Throwable? = null
        while (entries.isNotEmpty()) {
            try { discard(entries.keys.first()) } catch (closing: Throwable) {
                val first = failure
                if (first == null) failure = closing else if (first !== closing) first.addSuppressed(closing)
            }
        }
        failure?.let { throw it }
    }

    private companion object {
        const val MAX_BACKINGS = 12
        const val MAX_RENDERERS = 3
        const val MAX_BYTES = 16L * 1024 * 1024
    }
}
