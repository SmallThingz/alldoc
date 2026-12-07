package app.smallthingz.alldoc.engine

import android.content.Context
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

/** One app-owned snapshot store and bounded copy for both document hosts. */
internal object DocumentInputCustody {
    const val PDF_INPUT_LIMIT = 128L * 1024 * 1024
    private val PDF_HEADER = "%PDF-".toByteArray(Charsets.US_ASCII)
    fun isPdfHeader(bytes: ByteArray): Boolean = bytes.contentEquals(PDF_HEADER)

    class RichPrefix(val bytes: Int, val excludedName: () -> Boolean, val excludedContent: (ByteArray, Boolean) -> Boolean)

    fun newSnapshot(context: Context, prefix: String = "document-"): File = File.createTempFile(prefix, ".bin", storage(context))

    private var storage: File? = null
    @Synchronized private fun storage(context: Context): File {
        storage?.let {
            check(it.isDirectory || it.mkdirs()) { "Cannot prepare private document storage" }
            return it
        }
        val directory = File(context.cacheDir, "documents-${android.os.Process.myPid()}")
        context.cacheDir.listFiles()?.filter { it.name.matches(Regex("documents-[0-9]+")) }?.forEach {
            if (it == directory || !File("/proc/${it.name.substringAfter('-')}").exists()) it.deleteRecursively()
        }
        check(directory.isDirectory || directory.mkdirs()) { "Cannot prepare private document storage" }
        storage = directory
        return directory
    }

    /** Rich opens identify their bounded prefix within this single copy. Null metadata retains the
     * caller's explicit/provisional raw-text or fingerprint-only budget without selecting a decoder. */
    internal fun copyInput(fd: ParcelFileDescriptor, file: File?, limit: Long, seekable: Boolean, signal: CancellationSignal,
        digest: MessageDigest? = null, pdfHeaderLimit: Long = limit, prefix: ByteArray? = null, idleTimeout: Boolean = false,
        rich: RichPrefix? = null, descriptorFlags: ((Int, Int) -> Int)? = null,
        checkCurrent: () -> Unit = {}): Long {
        checkCurrent()
        var inputLimit = limit
        val header = if (pdfHeaderLimit > limit) ByteArray(5) else null
        var headerSize = 0
        val richPrefix = rich?.let { ByteArray(it.bytes) }
        var richPrefixSize = 0
        var richPrefixResolved = richPrefix == null
        val size = fd.statSize
        val ceiling = maxOf(limit, pdfHeaderLimit)
        if (size > ceiling) throw IOException("This document exceeds the ${ceiling / (1024 * 1024)} MiB input limit.")
        var deadline = SystemClock.elapsedRealtime() + 30_000
        val poll = arrayOf(StructPollfd().apply { this.fd = fd.fileDescriptor; events = OsConstants.POLLIN.toShort() })
        fun fcntl(command: Int, argument: Int): Int =
            descriptorFlags?.invoke(command, argument) ?: Os.fcntlInt(fd.fileDescriptor, command, argument)
        val flags = if (seekable) null else fcntl(OsConstants.F_GETFL, 0)
        if (flags != null) fcntl(OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
        var total = 0L
        fun resolveRichPrefix(truncated: Boolean) {
            if (richPrefixResolved) return
            richPrefixResolved = true
            val policy = requireNotNull(rich)
            if (policy.excludedName() || policy.excludedContent(requireNotNull(richPrefix).copyOf(richPrefixSize), truncated))
                throw IOException("This file type is not supported.")
            if (size > inputLimit) throw IOException("This document exceeds the ${inputLimit / (1024 * 1024)} MiB input limit.")
        }
        try { file?.let(::FileOutputStream).use { output ->
            val bytes = ByteArray(32 * 1024)
            while (true) {
                checkCurrent()
                signal.throwIfCanceled()
                if (SystemClock.elapsedRealtime() > deadline) throw IOException("The document provider took too long to read.")
                val requested = when {
                    !richPrefixResolved -> minOf(bytes.size, requireNotNull(richPrefix).size - richPrefixSize)
                    else -> bytes.size
                }
                val count = try {
                    if (seekable) Os.pread(fd.fileDescriptor, bytes, 0, requested, total)
                    else Os.read(fd.fileDescriptor, bytes, 0, requested)
                } catch (error: ErrnoException) {
                    if (error.errno == OsConstants.EINTR) continue
                    if (seekable || error.errno != OsConstants.EAGAIN) throw IOException("The document descriptor is not readable.", error)
                    try {
                        Os.poll(poll, 100)
                        if (poll[0].revents.toInt() and (OsConstants.POLLERR or OsConstants.POLLNVAL) != 0)
                            throw IOException("The document descriptor is not readable.")
                    } catch (interrupted: ErrnoException) {
                        if (interrupted.errno != OsConstants.EINTR) throw IOException("Could not wait for the document provider.", interrupted)
                    }
                    continue
                }
                if (count == 0) {
                    fd.checkError()
                    resolveRichPrefix(false)
                    break
                }
                if (header != null && headerSize < header.size) {
                    val copied = minOf(count, header.size - headerSize)
                    bytes.copyInto(header, headerSize, 0, copied)
                    headerSize += copied
                    if (headerSize == header.size && isPdfHeader(header)) inputLimit = pdfHeaderLimit
                }
                if (!richPrefixResolved) {
                    val target = requireNotNull(richPrefix)
                    bytes.copyInto(target, richPrefixSize, 0, count)
                    richPrefixSize += count
                    if (richPrefixSize == target.size) resolveRichPrefix(true)
                }
                if (prefix != null && total < prefix.size) {
                    val offset = total.toInt()
                    bytes.copyInto(prefix, offset, 0, minOf(count, prefix.size - offset))
                }
                if (count.toLong() > inputLimit - total || (header == null || headerSize == header.size) && size > inputLimit)
                    throw IOException("This document exceeds the ${inputLimit / (1024 * 1024)} MiB input limit.")
                total += count
                digest?.update(bytes, 0, count)
                output?.write(bytes, 0, count)
                if (idleTimeout) deadline = SystemClock.elapsedRealtime() + 30_000
            }
        } } finally {
            if (flags != null) {
                val current = fcntl(OsConstants.F_GETFL, 0)
                fcntl(OsConstants.F_SETFL,
                    (current and OsConstants.O_NONBLOCK.inv()) or (flags and OsConstants.O_NONBLOCK))
            }
        }
        checkCurrent()
        signal.throwIfCanceled()
        return total
    }
}

/** Source lifetime is independent of a backend; refreshing never retains a chain of
 * old renderers or gives two deleting owners the same input pathname. */
internal class OwnedDocumentInput(val file: File) {
    private var references = 1
    @Synchronized fun retain(): OwnedDocumentInput {
        check(references > 0) { "Document input already released" }
        references++
        return this
    }
    fun release() {
        val delete = synchronized(this) {
            check(references > 0) { "Document input already released" }
            --references == 0
        }
        if (delete) retryDelete()
    }
    /** A failed final unlink does not restore a reference; never decrement twice. */
    @Synchronized fun retryDelete() {
        check(references == 0) { "Document input is still retained" }
        if (!file.delete() && file.exists()) throw IOException("Could not release document input")
    }
}
