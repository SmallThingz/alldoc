package app.smallthingz.alldoc.oacp

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.system.Os
import androidx.core.content.FileProvider
import app.smallthingz.alldoc.api.MarkdownEditWire
import app.smallthingz.alldoc.editing.MarkdownEditResultFiles
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** Only generated outputs live here. Inputs and document history never enter this provider. */
internal object CapabilityFiles {
    const val OUTPUT_LIMIT = 32L * 1024 * 1024
    private const val CACHE_LIMIT = 64L * 1024 * 1024
    private const val LIFETIME = 60L * 60 * 1000
    private val active = HashSet<File>()
    private fun directory(context: Context) = File(context.cacheDir, "oacp-results").also {
        if (!it.isDirectory && !it.mkdirs()) throw IOException("Cannot create result storage.")
    }
    fun uri(context: Context, file: File): Uri = FileProvider.getUriForFile(context, "${context.packageName}.oacp.results", file)

    @Synchronized fun create(context: Context): File {
        prune(context)
        return File.createTempFile("pending-", ".part", directory(context)).also { active.add(it) }
    }
    @Synchronized fun publish(context: Context, pending: File, extension: String): File {
        val target = File(pending.parentFile, pending.name.removeSuffix(".part") + ".$extension")
        if (!pending.renameTo(target)) throw IOException("Cannot save the result.")
        active.remove(pending)
        target.setLastModified(System.currentTimeMillis())
        prune(context, target)
        if (!target.exists()) throw IOException("Result storage is full.")
        return target
    }
    @Synchronized fun discard(file: File) { active.remove(file); file.delete() }

    fun openResult(mode: String, open: () -> ParcelFileDescriptor): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Results are read-only.")
        val descriptor = open()
        try {
            // Export workers prune at create/publish; an open checks only its own result.
            requireFresh(descriptor)
            return descriptor
        } catch (error: Throwable) {
            try { descriptor.close() } catch (closing: Throwable) { error.addSuppressed(closing) }
            throw error
        }
    }

    private fun requireFresh(descriptor: ParcelFileDescriptor) {
        val modified = try {
            val stamp = Os.fstat(descriptor.fileDescriptor).st_mtim
            Math.addExact(Math.multiplyExact(stamp.tv_sec, 1000L), stamp.tv_nsec / 1_000_000L)
        } catch (error: Exception) {
            throw FileNotFoundException("Could not inspect the result.").apply { initCause(error) }
        }
        val age = try { Math.subtractExact(System.currentTimeMillis(), modified) }
            catch (_: ArithmeticException) { throw FileNotFoundException("Result expired.") }
        if (age < 0 || age >= LIFETIME) throw FileNotFoundException("Result expired.")
    }

    @Synchronized fun prune(context: Context, keep: File? = null) {
        val now = System.currentTimeMillis()
        val files = directory(context).listFiles().orEmpty().filter { it.isFile && it !in active }
        val ready = files.filter { file ->
            if (file.extension == "part" || now - file.lastModified() >= LIFETIME || file.lastModified() > now) {
                remove(context, file); false
            } else true
        }.sortedBy { it.lastModified() }.toMutableList()
        var bytes = ready.sumOf { it.length() }
        while (ready.size > 8 || bytes > CACHE_LIMIT) {
            val file = ready.firstOrNull { it != keep } ?: ready.first()
            ready.remove(file); bytes -= file.length(); remove(context, file)
        }
    }
    private fun remove(context: Context, file: File) {
        context.revokeUriPermission(uri(context, file), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        file.delete()
    }
}

/** FileProvider performs grant/path checks; expiry and read-only mode are enforced here too. */
class CapabilityResultProvider : FileProvider() {
    private fun editCaller() = MarkdownEditResultFiles.Caller(Binder.getCallingUid(), Binder.getCallingPid(),
        callingPackage ?: throw SecurityException("Missing Markdown result caller."))

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        if (MarkdownEditResultFiles.handles(uri)) MarkdownEditResultFiles.open(requireNotNull(context), uri, mode, editCaller())
        else CapabilityFiles.openResult(mode) {
            super.openFile(uri, mode) ?: throw FileNotFoundException("Result unavailable.")
        }

    override fun openFile(uri: Uri, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
        if (MarkdownEditResultFiles.handles(uri)) MarkdownEditResultFiles.open(requireNotNull(context), uri, mode, editCaller(), signal)
        else super.openFile(uri, mode, signal) ?: throw FileNotFoundException("Result unavailable.")

    override fun getType(uri: Uri): String? =
        if (MarkdownEditResultFiles.handles(uri)) MarkdownEditResultFiles.type(requireNotNull(context), uri, editCaller())
        else super.getType(uri)

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor =
        if (MarkdownEditResultFiles.handles(uri)) MarkdownEditResultFiles.query(requireNotNull(context), uri,
            projection, selection, selectionArgs, sortOrder, editCaller())
        else super.query(uri, projection, selection, selectionArgs, sortOrder)

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? =
        if (method == MarkdownEditWire.ACK_METHOD) MarkdownEditResultFiles.acknowledge(requireNotNull(context), arg, extras, editCaller())
        else super.call(method, arg, extras)

    override fun insert(uri: Uri, values: ContentValues): Uri? {
        if (MarkdownEditResultFiles.handles(uri)) throw UnsupportedOperationException("Markdown results are read-only.")
        return super.insert(uri, values)
    }

    override fun update(uri: Uri, values: ContentValues, selection: String?, selectionArgs: Array<out String>?): Int {
        if (MarkdownEditResultFiles.handles(uri)) throw UnsupportedOperationException("Markdown results are read-only.")
        return super.update(uri, values, selection, selectionArgs)
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        if (MarkdownEditResultFiles.handles(uri)) throw UnsupportedOperationException("Markdown results are read-only.")
        return super.delete(uri, selection, selectionArgs)
    }
}
