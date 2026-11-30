package app.smallthingz.alldoc.editing

import app.smallthingz.alldoc.api.MarkdownEditWire
import app.smallthingz.alldoc.editing.MarkdownEditTransferRecords as Records
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

/** Worker-only request storage. No URI opens, grants, deletion, or result delivery occur here. */
internal class MarkdownEditTransferIo(
    private val root: File,
    private val replace: (File, File) -> Unit = { stage, target ->
        Files.move(stage.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    },
    private val syncDirectory: (File) -> Unit = { directory ->
        FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
    },
    private val syncFile: (File, FileOutputStream) -> Unit = { _, output -> output.fd.sync() },
) {
    class Acknowledged internal constructor(val record: Records.Record)
    class RequestBusy : IOException("This editing request is already open.")

    fun open(binding: Records.Binding, input: () -> InputStream): Session {
        val expected = Records.encodeBinding(binding)
        val lease = acquire(binding.request.identity.requestId)
        try {
            immutable(lease.directory, "binding.record", expected, Records.MAX_ENCODED_BYTES)
            val retained = read(File(lease.directory, "input.md"), MarkdownSourceCodec.TEXT_LIMIT)
                ?: read(File(lease.directory, "input.md.pending"), MarkdownSourceCodec.TEXT_LIMIT)
                ?: run {
                    // Without the original input, provider cancellation must not hide an accepted Return.
                    for (name in arrayOf("result.record", "result.record.pending", "edited.md", "edited.md.pending")) {
                        if (attributes(File(lease.directory, name)) != null)
                            throw IOException("A retained result is missing its original input. Recovery files were preserved.")
                    }
                    input().use { bounded(it, binding.request.inputBytes.toInt()) }
                }
            val source = checkedSource(binding, retained)
            immutable(lease.directory, "input.md", retained, MarkdownSourceCodec.TEXT_LIMIT)
            val (store, draft) = draft(lease.directory, source)
            return Session(lease.directory, lease::close, binding, source, store, draft).also { it.published() }
        } catch (failure: Throwable) {
            try { lease.close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
            throw failure
        }
    }

    /** The caller opens its descriptor inside the block, while the verified request lease is held. */
    fun <T> withPublished(requestId: String, caller: Records.Caller, block: (File, MarkdownEditWire.Result) -> T): T {
        val lease = acquire(requestId)
        var releaseAttempted = false
        try {
            val binding = retainedBinding(lease.directory, caller)
            val record = recover(lease.directory, binding) ?: throw IOException("No result has been published.")
            if (record.state != Records.State.PUBLISHED) throw IOException("This result was already acknowledged.")
            val result = block(File(lease.directory, "edited.md"), Records.reply(record))
            releaseAttempted = true
            try { lease.close() } catch (failure: Throwable) {
                // A descriptor has not transferred to the provider caller if lease release failed.
                if (result is AutoCloseable) try { result.close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
                throw failure
            }
            return result
        } catch (failure: Throwable) {
            if (!releaseAttempted) try { lease.close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
            throw failure
        }
    }

    fun acknowledge(requestId: String, caller: Records.Caller, acknowledgment: MarkdownEditWire.Acknowledgment): Acknowledged =
        acknowledge(requestId, caller) { acknowledgment }

    fun acknowledge(requestId: String, caller: Records.Caller,
        parse: (MarkdownEditWire.Edited) -> MarkdownEditWire.Acknowledgment): Acknowledged = acquire(requestId).use { lease ->
        val binding = retainedBinding(lease.directory, caller)
        acknowledge(lease.directory, binding, caller, parse)
    }

    inner class Session internal constructor(
        private val directory: File,
        private val release: () -> Unit,
        val binding: Records.Binding,
        val source: MarkdownEditSource,
        val draftStore: MarkdownDraftStore,
        val draft: MarkdownDraft,
    ) : AutoCloseable {
        private var closed = false

        @Synchronized fun published(): MarkdownEditWire.Result? {
            checkOpen()
            return recover(directory, binding)?.let(Records::reply)
        }

        @Synchronized fun publish(draftId: String, revision: Long, codec: MarkdownSourceCodec, bytes: ByteArray): MarkdownEditWire.Edited {
            checkOpen()
            val payload = bytes.copyOf()
            val current = draftStore.load(draftId)
            requireCheckpoint(binding, current, draftId, revision, codec, payload)
            val result = edited(binding, revision, payload)
            val proposed = Records.publication(binding, draftId, result)
            recover(directory, binding)?.let { existing ->
                if (!Records.encode(existing).contentEquals(Records.encode(proposed)))
                    throw IOException("A different result or acknowledgment is already retained.")
                return existing.result
            }
            val next = Records.encode(proposed)
            stage(directory, "result.record", next, Records.MAX_ENCODED_BYTES)
            syncDirectory(directory) // Retain the accepted Return identity before publishing its payload.
            immutable(directory, "edited.md", payload, MarkdownSourceCodec.TEXT_LIMIT)
            this@MarkdownEditTransferIo.publish(directory, "result.record", null, next, Records.MAX_ENCODED_BYTES)
            return checkNotNull(recover(directory, binding)).result
        }

        @Synchronized fun acknowledge(caller: Records.Caller, acknowledgment: MarkdownEditWire.Acknowledgment): Acknowledged {
            checkOpen()
            return this@MarkdownEditTransferIo.acknowledge(directory, binding, caller) { acknowledgment }
        }

        /** Serializes with accepted I/O. Call off Main; cancellation must not seize an active lease. */
        @Synchronized override fun close() {
            if (closed) return
            closed = true
            release()
        }

        private fun checkOpen() { if (closed) throw IOException("This editing session has closed.") }
    }

    private fun acknowledge(directory: File, binding: Records.Binding, caller: Records.Caller,
        parse: (MarkdownEditWire.Edited) -> MarkdownEditWire.Acknowledgment): Acknowledged {
        val current = recover(directory, binding) ?: throw IOException("No result has been published.")
        val next = Records.acknowledge(current, caller, parse(current.result))
        publish(directory, "result.record", Records.encode(current), Records.encode(next), Records.MAX_ENCODED_BYTES)
        val observed = checkNotNull(recover(directory, binding))
        if (observed.state != Records.State.ACKNOWLEDGED || !Records.encode(observed).contentEquals(Records.encode(next)))
            throw IOException("The acknowledgment could not be confirmed. Recovery files were preserved.")
        return Acknowledged(observed)
    }

    private fun recover(directory: File, binding: Records.Binding): Records.Record? {
        requireBinding(directory, binding)
        val committed = read(File(directory, "result.record"), Records.MAX_ENCODED_BYTES)
        val pending = read(File(directory, "result.record.pending"), Records.MAX_ENCODED_BYTES)
        val decision = Records.recover(committed, pending, binding)
        val record = when (decision) {
            Records.Recovery.Absent -> {
                if (read(File(directory, "edited.md"), MarkdownSourceCodec.TEXT_LIMIT) != null ||
                    read(File(directory, "edited.md.pending"), MarkdownSourceCodec.TEXT_LIMIT) != null)
                    throw IOException("Result bytes have no retained publication identity. Recovery files were preserved.")
                return null
            }
            is Records.Recovery.SyncCommitted -> decision.record
            is Records.Recovery.PublishStaged -> decision.record
        }
        var payload = read(File(directory, "edited.md"), MarkdownSourceCodec.TEXT_LIMIT)
            ?: read(File(directory, "edited.md.pending"), MarkdownSourceCodec.TEXT_LIMIT)
        if (payload == null) {
            if (decision !is Records.Recovery.PublishStaged || record.state != Records.State.PUBLISHED)
                throw IOException("The retained result is missing. No result was delivered.")
            // Resume only the exact accepted Return checkpoint, never a later edited revision.
            val checkpoint = MarkdownDraftStore(File(directory, "drafts")).load(record.draftId)
            payload = checkpoint.codec.encode(checkpoint.text)
            requireCheckpoint(binding, checkpoint, record.draftId, record.result.draftRevision, checkpoint.codec, payload)
        }
        requirePayload(binding, record.result, payload)
        immutable(directory, "edited.md", payload, MarkdownSourceCodec.TEXT_LIMIT)
        val bytes = Records.encode(record)
        if (decision is Records.Recovery.PublishStaged &&
            committed?.let(MarkdownSourceCodec::hash) != decision.previousSha256)
            throw IOException("The result parent changed before recovery.")
        publish(directory, "result.record", committed, bytes, Records.MAX_ENCODED_BYTES)
        val observed = read(File(directory, "result.record"), Records.MAX_ENCODED_BYTES)
        if (!same(observed, bytes)) throw IOException("The published result changed during confirmation.")
        return Records.requireBinding(Records.decode(checkNotNull(observed)), binding)
    }

    private fun retainedBinding(directory: File, caller: Records.Caller): Records.Binding {
        val bytes = read(File(directory, "binding.record"), Records.MAX_ENCODED_BYTES)
            ?: throw IOException("The editing request is not retained.")
        val binding = Records.decodeBinding(bytes)
        if (caller.uid != binding.caller.uid || caller.packageName != binding.caller.packageName)
            throw IOException("This editing request belongs to another caller.")
        requireBinding(directory, binding)
        val source = read(File(directory, "input.md"), MarkdownSourceCodec.TEXT_LIMIT)
            ?: throw IOException("The retained editing input is missing.")
        checkedSource(binding, source)
        return binding
    }

    private fun requireBinding(directory: File, binding: Records.Binding) {
        if (directory.name != binding.request.identity.requestId ||
            !same(read(File(directory, "binding.record"), Records.MAX_ENCODED_BYTES), Records.encodeBinding(binding)))
            throw IOException("The retained request identity changed.")
    }

    private fun checkedSource(binding: Records.Binding, bytes: ByteArray): MarkdownEditSource {
        val request = binding.request
        if (bytes.size.toLong() != request.inputBytes || MarkdownSourceCodec.hash(bytes) != request.identity.inputSha256)
            throw IOException("The editing input does not match this request.")
        val decoded = MarkdownSourceCodec.decode(bytes)
        if (decoded.codec.bom != request.codec.bom || decoded.codec.newline.name != request.codec.newline.name)
            throw IOException("The input encoding does not match this request.")
        return MarkdownEditSource(bytes.copyOf(), request.displayName, request.identity.inputSha256, sourceUri = request.inputUri)
    }

    private fun draft(directory: File, source: MarkdownEditSource): Pair<MarkdownDraftStore, MarkdownDraft> {
        val store = MarkdownDraftStore(File(directory, "drafts"))
        val existing = store.list()
        if (existing.size > 1) throw IOException("More than one checkpoint belongs to this editing request.")
        val draft = if (existing.isEmpty()) store.create(source) else store.load(existing.single().id)
        if (draft.source != MarkdownSourceIdentity(source.name, source.sourceHash, source.sourceUri, null, source.mimeType))
            throw IOException("The retained checkpoint belongs to another input.")
        return store to draft
    }

    private fun requireCheckpoint(binding: Records.Binding, draft: MarkdownDraft, id: String,
        revision: Long, codec: MarkdownSourceCodec, bytes: ByteArray) {
        val request = binding.request
        if (draft.id != id || draft.revision != revision || draft.codec != codec ||
            draft.source != MarkdownSourceIdentity(request.displayName, request.identity.inputSha256, request.inputUri, null, "text/markdown") ||
            codec.bom != request.codec.bom || codec.newline.name != request.codec.newline.name ||
            !codec.encode(draft.text).contentEquals(bytes) || bytes.size.toLong() > request.maxResultBytes)
            throw IOException("The saved editing checkpoint changed before Return could be accepted.")
    }

    private fun requirePayload(binding: Records.Binding, result: MarkdownEditWire.Edited, bytes: ByteArray) {
        if (bytes.size.toLong() != result.resultBytes || bytes.size.toLong() > binding.request.maxResultBytes ||
            MarkdownSourceCodec.hash(bytes) != result.resultSha256)
            throw IOException("The retained result bytes do not match their checkpoint.")
        val codec = MarkdownSourceCodec(binding.request.codec.bom, MarkdownNewline.valueOf(binding.request.codec.newline.name))
        if (!codec.encode(MarkdownSourceCodec.decode(bytes).text).contentEquals(bytes))
            throw IOException("The retained result encoding changed.")
    }

    private fun edited(binding: Records.Binding, revision: Long, bytes: ByteArray): MarkdownEditWire.Edited {
        val request = binding.request
        val identity = request.identity
        return MarkdownEditWire.parseResult(request, mapOf(
            "version" to MarkdownEditWire.VERSION, "requestId" to identity.requestId,
            "sourceToken" to identity.sourceToken, "inputSha256" to identity.inputSha256,
            "outcome" to "Edited", "resultSha256" to MarkdownSourceCodec.hash(bytes), "resultBytes" to bytes.size.toLong(),
            "draftRevision" to revision, "encoding" to "UTF-8", "bom" to request.codec.bom, "newline" to request.codec.newline.name,
        ), MarkdownEditWire.RESULT_OK,
            "content://${MarkdownEditWire.RESULT_AUTHORITY}/edit-results/${identity.requestId}/${MarkdownEditWire.RESULT_LEAF}") as MarkdownEditWire.Edited
    }

    private fun immutable(directory: File, name: String, bytes: ByteArray, limit: Int) {
        val current = read(File(directory, name), limit)
        if (current != null && !current.contentEquals(bytes)) throw IOException("The retained $name conflicts with this request.")
        publish(directory, name, current, bytes, limit)
    }

    private fun stage(directory: File, name: String, next: ByteArray, limit: Int): File {
        if (next.size > limit) throw IOException("The $name exceeds its format capacity.")
        val stage = File(directory, "$name.pending")
        val existing = read(stage, limit)
        if (existing == null) {
            Files.createFile(stage.toPath()) // Exclusive; never truncate unresolved staging.
            FileOutputStream(stage).use { output -> output.write(next); output.flush(); syncFile(stage, output) }
        } else {
            if (!existing.contentEquals(next)) throw IOException("An unfinished $name conflicts with this operation.")
            force(stage)
        }
        return stage
    }

    private fun publish(directory: File, name: String, previous: ByteArray?, next: ByteArray, limit: Int) {
        val target = File(directory, name)
        val current = read(target, limit)
        if (!same(current, previous)) throw IOException("The retained $name changed before publication.")
        val pending = File(directory, "$name.pending")
        if (same(current, next) && read(pending, limit) == null) {
            force(target)
            syncDirectory(directory)
            if (!same(read(target, limit), next)) throw IOException("The retained $name changed during confirmation.")
            return
        }
        val staged = stage(directory, name, next, limit)
        if (!same(read(target, limit), previous)) throw IOException("The retained $name changed during staging.")
        var failure: Exception? = null
        try { replace(staged, target) } catch (caught: Exception) { failure = caught }
        val observed = try { read(target, limit) } catch (observation: Exception) {
            failure?.let(observation::addSuppressed)
            throw IOException("The $name publication outcome is uncertain. Recovery files were preserved.", observation)
        }
        if (same(observed, next)) {
            syncDirectory(directory)
            if (!same(read(target, limit), next)) throw IOException("The published $name changed during confirmation.")
            return // A rename may commit before reporting failure.
        }
        throw IOException("The $name publication could not be confirmed. Recovery files were preserved.", failure)
    }

    private fun force(file: File) {
        FileChannel.open(file.toPath(), StandardOpenOption.WRITE, NOFOLLOW_LINKS).use { it.force(true) }
    }

    private fun read(file: File, limit: Int): ByteArray? {
        val before = attributes(file) ?: return null
        if (!before.isRegularFile || before.size() > limit) throw IOException("The retained file is invalid: ${file.name}")
        val bytes = Files.newInputStream(file.toPath(), StandardOpenOption.READ, NOFOLLOW_LINKS).use { bounded(it, limit) }
        val after = attributes(file) ?: throw IOException("The retained file disappeared: ${file.name}")
        if (before.fileKey() != after.fileKey() || before.size() != after.size() || before.lastModifiedTime() != after.lastModifiedTime())
            throw IOException("The retained file changed during reading: ${file.name}")
        return bytes
    }

    private fun bounded(input: InputStream, limit: Int): ByteArray {
        val output = ByteArrayOutputStream(minOf(limit, 8192))
        val chunk = ByteArray(8192)
        while (true) {
            var count = input.read(chunk)
            if (count < 0) break
            if (count == 0) { val one = input.read(); if (one < 0) break; chunk[0] = one.toByte(); count = 1 }
            if (count > limit - output.size()) throw IOException("The complete input exceeds its declared limit.")
            output.write(chunk, 0, count)
        }
        return output.toByteArray()
    }

    private fun attributes(file: File): BasicFileAttributes? = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (missing: NoSuchFileException) {
        if (Files.notExists(file.toPath(), NOFOLLOW_LINKS)) null else throw missing
    }

    private fun directory(file: File) {
        var value = attributes(file)
        if (value == null) { Files.createDirectory(file.toPath()); value = attributes(file) }
        if (value == null || !value.isDirectory || value.isSymbolicLink) throw IOException("Editing request storage is unavailable.")
        // A previous create may have committed before its parent sync failed, including across process loss.
        syncDirectory(checkNotNull(file.parentFile))
    }

    private fun acquire(requestId: String): Lease {
        if (!root.isAbsolute) throw IOException("Editing request storage must have an absolute root.")
        if (runCatching { UUID.fromString(requestId).toString() }.getOrNull() != requestId)
            throw IOException("The editing request identity is invalid.")
        if (attributes(checkNotNull(root.absoluteFile.parentFile))?.isDirectory != true)
            throw IOException("Editing request storage has no existing parent.")
        directory(root)
        val requestDirectory = File(root, requestId)
        directory(requestDirectory)
        val channel = FileChannel.open(File(requestDirectory, "owner.lock").toPath(),
            StandardOpenOption.CREATE, StandardOpenOption.WRITE, NOFOLLOW_LINKS)
        try {
            val lock = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                ?: throw RequestBusy()
            return Lease(requestDirectory, channel, lock)
        } catch (failure: Throwable) {
            try { channel.close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
            throw failure
        }
    }

    private class Lease(val directory: File, private val channel: FileChannel, private val lock: FileLock) : AutoCloseable {
        override fun close() {
            var failure: Throwable? = null
            try { lock.release() } catch (caught: Throwable) { failure = caught }
            try { channel.close() } catch (caught: Throwable) { if (failure == null) failure = caught else failure.addSuppressed(caught) }
            failure?.let { throw it }
        }
    }

    private fun same(first: ByteArray?, second: ByteArray?) = if (first == null || second == null) first == null && second == null
        else first.contentEquals(second)
}
