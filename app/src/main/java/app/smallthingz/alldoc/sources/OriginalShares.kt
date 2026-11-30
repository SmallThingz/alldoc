package app.smallthingz.alldoc.sources

import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.provider.Settings
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import java.security.MessageDigest
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/** An already admitted file. Its session lease must remain held until prepare returns. */
internal data class OriginalSnapshot(val file: File, val hash: String, val bytes: Long,
    val name: String, val mime: String)

/** Verified durable copies of admitted originals; generated exports use another provider. */
internal object OriginalShares {
    private val hashPattern = Regex("[0-9a-f]{64}")
    private val bootPattern = Regex("boot-([0-9]+|unknown)")
    private val mimePattern = Regex("[A-Za-z0-9!#$&^_.+\\-]+/[A-Za-z0-9!#$&^_.+\\-]+")
    private data class Record(val hash: String, val bytes: Long, val name: String, val mime: String,
        val claimed: Boolean)
    private class Active(val originalClaim: Boolean, val record: Record) {
        var users = 0
        var handedOff = false
    }
    internal class Ticket internal constructor(val uri: Uri, internal val recordFile: File,
        val name: String, val mime: String) {
        internal var finished = false
        fun intent(): Intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData(name, arrayOf(mime), ClipData.Item(uri))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
    private val active = HashMap<File, Active>()
    private class CopySlot { val lock = ReentrantLock(); var users = 0 }
    private val copies = HashMap<File, CopySlot>() // Short metadata monitor only; never held while copying/hashing.
    private val pending = HashSet<File>()
    private data class Stamp(val device: Long, val inode: Long, val bytes: Long,
        val modifiedSeconds: Long, val modifiedNanos: Long, val changedSeconds: Long, val changedNanos: Long)
    private fun stamp(stat: android.system.StructStat) = Stamp(stat.st_dev, stat.st_ino, stat.st_size,
        stat.st_mtim.tv_sec, stat.st_mtim.tv_nsec, stat.st_ctim.tv_sec, stat.st_ctim.tv_nsec)
    private val verified = HashMap<File, Stamp>()
    internal const val COPY_BUFFER_BYTES = 64 * 1024

    private fun worker() = check(Looper.myLooper() != Looper.getMainLooper()) { "Original sharing needs a worker." }
    private fun root(context: Context) = File(context.filesDir, "original-shares")
    private fun boot(context: Context): String = try {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT).takeIf { it >= 0 }?.toString() ?: "unknown"
    } catch (_: Exception) { "unknown" }
    private fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun recordKey(contentHash: String, bytes: Long, name: String, mime: String) =
        hash(JSONObject().put("hash", contentHash).put("bytes", bytes).put("name", name).put("mime", mime).toString())

    internal fun sourceMime(name: String, supplied: String?): String {
        val value = supplied?.substringBefore(';')?.trim()?.takeIf { mimePattern.matches(it) }
        return value?.takeUnless { it == "application/octet-stream" }
            ?: app.smallthingz.alldoc.core.DocumentFormats.mimeType(name) ?: value ?: "application/octet-stream"
    }

    fun prepare(context: Context, source: OriginalSnapshot, signal: CancellationSignal,
        cancellation: () -> Unit = {}): Ticket {
        worker()
        fun check() { signal.throwIfCanceled(); cancellation() }
        check()
        require(hashPattern.matches(source.hash) && source.bytes >= 0 && source.name.length in 1..256 &&
            mimePattern.matches(source.mime)) { "Invalid original metadata." }
        val currentBoot = "boot-${boot(context)}"
        val directory = File(root(context), currentBoot)
        val blobs = File(root(context), "blobs")
        val records = File(directory, "records")
        val key = recordKey(source.hash, source.bytes, source.name, source.mime)
        val recordFile = File(records, "$key.json")
        val payload = File(blobs, source.hash)
        val slot = synchronized(this) {
            prune(context, currentBoot)
            if ((!blobs.isDirectory && !blobs.mkdirs()) || (!records.isDirectory && !records.mkdirs()))
                throw IOException("Couldn’t prepare sharing storage.")
            copies.getOrPut(payload) { CopySlot() }.also { it.users++ }
        }
        var failure: Throwable? = null
        var published = false
        try {
            // Same-content callers wait for one copy. Existing provider reads use neither this lock
            // nor the copying thread. Polling is only a cancellation checkpoint, not a deadline.
            while (!slot.lock.tryLock(50, TimeUnit.MILLISECONDS)) check()
            try {
                check()
                val admitted = Os.lstat(source.file.path)
                if (!OsConstants.S_ISREG(admitted.st_mode) || admitted.st_size != source.bytes)
                    throw IOException("The admitted original is unavailable.")
                if (payload.exists()) verifyExisting(payload, source, ::check)
                else copyBlob(context, source, admitted, payload, ::check)
            } finally { slot.lock.unlock() }
            return synchronized(this) {
                check()
                var addedRecord = false
                try {
                    val value = if (recordFile.exists()) read(recordFile).also {
                        if (it.hash != source.hash || it.bytes != source.bytes || it.name != source.name || it.mime != source.mime)
                            throw IOException("Shared original metadata does not match.")
                    } else Record(source.hash, source.bytes, source.name, source.mime, false).also {
                        addedRecord = true; write(recordFile, it)
                    }
                    check()
                    val uri = Uri.Builder().scheme("content").authority("${context.packageName}.originals")
                        .appendPath(currentBoot).appendPath(key).build()
                    val ticket = Ticket(uri, recordFile, source.name, source.mime)
                    active.getOrPut(recordFile) { Active(value.claimed, value) }.users++
                    published = true
                    ticket
                } catch (caught: Throwable) {
                    if (addedRecord) try { removeRecord(recordFile) } catch (cleanup: Throwable) { caught.addSuppressed(cleanup) }
                    throw caught
                }
            }
        } catch (caught: Throwable) { failure = caught; throw caught }
        finally {
            try {
                synchronized(this) {
                    if (--slot.users == 0) {
                        copies.remove(payload)
                        if (!published && !referenced(root(context), source.hash)) {
                            verified.remove(payload); removeFile(payload)
                        }
                    }
                }
            } catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
        }
    }

    /** Fixed memory; exact byte count, EOF and admission hash are all required before publication. */
    internal fun copyExact(input: InputStream, output: OutputStream?, bytes: Long, expectedHash: String, check: () -> Unit) {
        worker(); require(bytes >= 0 && hashPattern.matches(expectedHash))
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        val digest = MessageDigest.getInstance("SHA-256")
        var remaining = bytes
        while (remaining > 0) {
            check()
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count <= 0) throw IOException("The admitted original ended before its expected size.")
            check()
            output?.write(buffer, 0, count)
            digest.update(buffer, 0, count)
            remaining -= count
        }
        check()
        if (input.read() != -1) throw IOException("The admitted original exceeds its expected size.")
        val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        if (actual != expectedHash) throw IOException("The admitted original bytes do not match.")
        check()
    }

    private fun verifyExisting(payload: File, source: OriginalSnapshot, check: () -> Unit) {
        val stat = Os.lstat(payload.path)
        if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_size != source.bytes)
            throw IOException("The shared original is unavailable.")
        val before = stamp(stat)
        if (synchronized(this) { verified[payload] == before }) return
        FileInputStream(payload).use { input ->
            if (stamp(Os.fstat(input.fd)) != before) throw IOException("The shared original changed.")
            copyExact(input, null, source.bytes, source.hash, check)
            if (stamp(Os.fstat(input.fd)) != before) throw IOException("The shared original changed.")
        }
        synchronized(this) { verified[payload] = before }
    }

    private fun copyBlob(context: Context, source: OriginalSnapshot, admitted: android.system.StructStat,
        payload: File, check: () -> Unit) {
        val staging = synchronized(this) {
            val directory = File(root(context), "pending")
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Couldn’t prepare sharing storage.")
            File.createTempFile("copy-", ".part", directory).also { pending.add(it) }
        }
        var failure: Throwable? = null
        try {
            FileInputStream(source.file).use { input ->
                val opened = Os.fstat(input.fd)
                if (!OsConstants.S_ISREG(opened.st_mode) || opened.st_dev != admitted.st_dev ||
                    opened.st_ino != admitted.st_ino || opened.st_size != source.bytes)
                    throw IOException("The admitted original changed.")
                FileOutputStream(staging).use { output ->
                    copyExact(input, output, source.bytes, source.hash, check)
                    output.fd.sync()
                    if (Os.fstat(output.fd).st_size != source.bytes) throw IOException("The original copy is incomplete.")
                }
            }
            check()
            synchronized(this) {
                check()
                if (!staging.renameTo(payload)) throw IOException("Couldn’t publish the original copy.")
                verified[payload] = stamp(Os.lstat(payload.path))
            }
        } catch (caught: Throwable) { failure = caught; throw caught }
        finally {
            try { synchronized(this) { pending.remove(staging); removeFile(staging) } }
            catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
        }
    }

    /** Durable before framework dispatch: process death in the handoff window must preserve the grant. */
    @Synchronized fun claim(ticket: Ticket) {
        worker(); check(!ticket.finished)
        val state = checkNotNull(active[ticket.recordFile])
        write(ticket.recordFile, state.record.copy(claimed = true))
    }

    /** Only a known pre-dispatch failure may pass false. Unknown framework outcomes retain the URI. */
    @Synchronized fun finish(ticket: Ticket, handedOff: Boolean) {
        worker(); if (ticket.finished) return
        ticket.finished = true
        val state = checkNotNull(active[ticket.recordFile])
        state.handedOff = state.handedOff || handedOff
        if (--state.users != 0) return
        active.remove(ticket.recordFile)
        if (!state.originalClaim && !state.handedOff) {
            // If removal fails, later cleanup may retry this known unpublished record.
            write(ticket.recordFile, state.record.copy(claimed = false))
            removeRecord(ticket.recordFile)
            val root = requireNotNull(ticket.recordFile.parentFile?.parentFile?.parentFile)
            val payload = File(File(root, "blobs"), state.record.hash)
            if (payload !in copies && !referenced(root, state.record.hash)) {
                verified.remove(payload); removeFile(payload)
            }
        }
    }

    /** Transient Android grants end at reboot. Unknown boot identity never proves an old grant expired. */
    @Synchronized internal fun prune(context: Context, currentBoot: String = "boot-${boot(context)}",
        listDirectory: (File) -> Array<File>? = { it.listFiles() }) {
        worker(); require(bootPattern.matches(currentBoot))
        for (directory in shareDirectories(root(context), listDirectory)) {
            if (currentBoot != "boot-unknown" && directory.name != "boot-unknown" && directory.name != currentBoot) {
                if (!directory.deleteRecursively()) throw IOException("Couldn’t remove expired shared originals.")
                continue
            }
            val records = File(directory, "records")
            // AtomicFile's initial unfinished write has no grantable record. Do not retain its inode.
            for (temporary in directoryFiles(records, listDirectory).filter { it.name.endsWith(".json.new") }) {
                val base = File(records, temporary.name.removeSuffix(".new"))
                if (base !in active) removeFile(temporary)
            }
            for (file in directoryFiles(records, listDirectory).filter { it.name.endsWith(".json") }) {
                val record = read(file)
                if (!record.claimed && file !in active) removeRecord(file)
            }
        }
        for (file in directoryFiles(File(root(context), "pending"), listDirectory)) {
            if (file.name.startsWith("copy-") && file.extension == "part" && file !in pending) removeFile(file)
        }
        val referenced = recordFiles(root(context), listDirectory).map { read(it).hash }.toSet()
        for (file in directoryFiles(File(root(context), "blobs"), listDirectory)) {
            if (hashPattern.matches(file.name) && file.name !in referenced && file !in copies) {
                verified.remove(file); removeFile(file)
            }
        }
    }

    private fun removeFile(file: File) {
        if (file.exists() && !file.delete()) throw IOException("Couldn’t remove unused shared original.")
    }
    private fun removeRecord(file: File) {
        AtomicFile(file).delete()
        if (file.exists() || File(file.path + ".new").exists() || File(file.path + ".bak").exists())
            throw IOException("Couldn’t remove unused share metadata.")
    }

    // An unreadable inventory cannot prove that a shared blob is unreferenced.
    private fun directoryFiles(directory: File, listDirectory: (File) -> Array<File>?): Array<File> =
        listDirectory(directory) ?: if (Files.notExists(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) emptyArray()
        else throw IOException("Couldn’t inspect shared-original storage.")

    private fun shareDirectories(root: File, listDirectory: (File) -> Array<File>?) =
        directoryFiles(root, listDirectory).filter {
            bootPattern.matches(it.name) && Files.readAttributes(it.toPath(), BasicFileAttributes::class.java).isDirectory
        }

    private fun recordFiles(root: File, listDirectory: (File) -> Array<File>? = { it.listFiles() }) =
        shareDirectories(root, listDirectory)
            .flatMap { directoryFiles(File(it, "records"), listDirectory).filter { file -> file.name.endsWith(".json") } }
    private fun referenced(root: File, hash: String) = recordFiles(root).any { read(it).hash == hash }

    private fun write(file: File, record: Record) {
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            val json = JSONObject().put("hash", record.hash).put("bytes", record.bytes).put("name", record.name)
                .put("mime", record.mime).put("claimed", record.claimed)
            output.write(json.toString().toByteArray(Charsets.UTF_8))
            atomic.finishWrite(output)
            if (read(file) != record) throw IOException("Couldn’t publish shared original metadata.")
        } catch (failure: Throwable) { atomic.failWrite(output); throw failure }
    }
    private fun read(file: File): Record {
        val atomic = AtomicFile(file)
        val bytes = atomic.openRead().use { input ->
            val buffer = ByteArray(8193)
            var count = 0
            while (count < buffer.size) {
                val n = input.read(buffer, count, buffer.size - count)
                if (n < 0) break
                count += n
            }
            if (count > 8192) throw IOException("Invalid shared original metadata.")
            buffer.copyOf(count)
        }
        val json = JSONObject(String(bytes, Charsets.UTF_8))
        return Record(json.getString("hash"), json.getLong("bytes"), json.getString("name"), json.getString("mime"),
            json.getBoolean("claimed")).also {
            if (!hashPattern.matches(it.hash) || it.bytes < 0 || it.name.length !in 1..256 || !mimePattern.matches(it.mime))
                throw IOException("Invalid shared original metadata.")
        }
    }
    private fun resolve(context: Context, uri: Uri): Pair<File, Record> {
        if (uri.scheme != "content" || uri.authority != "${context.packageName}.originals" ||
            uri.query != null || uri.fragment != null || uri.pathSegments.size != 2 ||
            !bootPattern.matches(uri.pathSegments[0]) || !hashPattern.matches(uri.pathSegments[1]))
            throw FileNotFoundException("Shared original unavailable.")
        val directory = File(root(context), uri.pathSegments[0])
        val record = read(File(File(directory, "records"), "${uri.pathSegments[1]}.json"))
        if (recordKey(record.hash, record.bytes, record.name, record.mime) != uri.pathSegments[1] || !record.claimed)
            throw FileNotFoundException("Shared original is not published.")
        return File(File(root(context), "blobs"), record.hash) to record
    }
    @Synchronized fun type(context: Context, uri: Uri): String { worker(); return resolve(context, uri).second.mime }
    @Synchronized fun query(context: Context, uri: Uri, projection: Array<out String>?): Cursor {
        worker()
        val record = resolve(context, uri).second
        val columns = (projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
            .filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }
        return MatrixCursor(columns.toTypedArray(), 1).apply {
            addRow(columns.map { if (it == OpenableColumns.DISPLAY_NAME) record.name else record.bytes })
        }
    }
    @Synchronized fun open(context: Context, uri: Uri, mode: String): ParcelFileDescriptor {
        worker(); if (mode != "r") throw FileNotFoundException("Shared originals are read-only.")
        val (file, record) = resolve(context, uri)
        val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        try {
            val stat = Os.fstat(descriptor.fileDescriptor)
            if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_size != record.bytes)
                throw FileNotFoundException("Shared original unavailable.")
            return descriptor
        } catch (failure: Throwable) { descriptor.close(); throw failure }
    }
}

/** Framework grants enforce access; all storage work runs off the provider's calling/Binder thread. */
class OriginalShareProvider : ContentProvider() {
    override fun onCreate() = true
    private fun <T> worker(action: () -> T): T = try { Worker.submit<T> { action() }.get() }
        catch (failure: ExecutionException) { throw failure.cause ?: failure }
    override fun getType(uri: Uri): String = worker { OriginalShares.type(requireNotNull(context), uri) }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor =
        worker { OriginalShares.query(requireNotNull(context), uri, projection) }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = worker { OriginalShares.open(requireNotNull(context), uri, mode) }
    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException("Shared originals are read-only.")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("Shared originals are read-only.")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("Shared originals are read-only.")
    companion object {
        private val Worker = Executors.newSingleThreadExecutor { task -> Thread(task, "alldoc-share-provider").apply { isDaemon = true } }
    }
}
