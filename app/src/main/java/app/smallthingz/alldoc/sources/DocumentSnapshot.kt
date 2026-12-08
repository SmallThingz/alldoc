package app.smallthingz.alldoc.sources

import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import app.smallthingz.alldoc.core.DocumentFormats
import app.smallthingz.alldoc.core.DescriptorFlags
import app.smallthingz.alldoc.core.DocumentProbe
import app.smallthingz.alldoc.core.DocumentReadPolicy
import app.smallthingz.alldoc.engine.DocumentInputCustody
import java.io.IOException
import java.io.File
import java.security.MessageDigest

internal class UnsupportedDocumentNameException : IOException("This file type is not supported.")

/** Open once and hash the exact bounded private snapshot the reader will consume. */
internal object DocumentSnapshot {
    fun open(context: Context, uri: Uri, signal: CancellationSignal): ParcelFileDescriptor {
        signal.throwIfCanceled()
        return when (uri.scheme) {
            "file" -> try {
                val descriptor = Os.open(requireNotNull(uri.path), OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or
                    OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW, 0)
                try {
                    if (!OsConstants.S_ISREG(Os.fstat(descriptor).st_mode)) throw IOException("Choose a regular document file.")
                    signal.throwIfCanceled()
                    ParcelFileDescriptor.dup(descriptor)
                } finally { try { Os.close(descriptor) } catch (_: ErrnoException) { } }
            } catch (failure: ErrnoException) { throw IOException("The document is unavailable.", failure) }
            "content" -> context.contentResolver.openFileDescriptor(uri, "r", signal)
                ?: throw IOException("The source is unavailable.")
            else -> throw IOException("Choose a local document.")
        }
    }

    internal fun copyDocumentInput(fd: ParcelFileDescriptor, file: File?, limit: Long, seekable: Boolean, signal: CancellationSignal,
        digest: MessageDigest? = null, pdfHeaderLimit: Long = limit, prefix: ByteArray? = null, idleTimeout: Boolean = false,
        richInputName: String? = null, richInputMimeType: String? = null,
        checkCurrent: () -> Unit = {}): Long {
        return DocumentInputCustody.copyInput(fd, file, limit, seekable, signal, digest, pdfHeaderLimit, prefix,
            idleTimeout, rich = richInputName?.let { name ->
                DocumentInputCustody.RichPrefix(DocumentProbe.PREFIX_BYTES,
                    { DocumentFormats.excludedName(name) }, DocumentProbe::excludedContent)
            }, descriptorFlags = if (seekable) null else { command, argument ->
                DescriptorFlags.fcntl(fd, command, argument)
            }, checkCurrent = checkCurrent)
    }

    fun admit(context: Context, uri: Uri, name: String, mime: String?, signal: CancellationSignal): Pair<File, String> {
        if (DocumentFormats.excludedTextName(name)) throw UnsupportedDocumentNameException()
        val input = open(context, uri, signal)
        var file: File? = null
        try {
            val hash = input.use { fd ->
                file = DocumentInputCustody.newSnapshot(context)
                val digest = MessageDigest.getInstance("SHA-256")
                val prefix = ByteArray(8)
                val seekable = try { Os.pread(fd.fileDescriptor, prefix, 0, prefix.size, 0); true }
                    catch (_: android.system.ErrnoException) { false }
                val pdf = DocumentFormats.isPdf(name, mime) || prefix.copyOf(5).contentEquals("%PDF-".toByteArray())
                copyDocumentInput(fd, requireNotNull(file), if (pdf) DocumentInputCustody.PDF_INPUT_LIMIT else DocumentReadPolicy.INPUT_LIMIT.toLong(),
                    seekable, signal, digest, pdfHeaderLimit = DocumentInputCustody.PDF_INPUT_LIMIT,
                    richInputName = name, richInputMimeType = mime)
                digest.digest().toHexString()
            }
            return requireNotNull(file) to hash
        } catch (failure: Throwable) { file?.delete(); throw failure }
    }
}
