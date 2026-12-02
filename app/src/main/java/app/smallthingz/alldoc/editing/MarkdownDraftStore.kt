package app.smallthingz.alldoc.editing

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap

/** The reader proved that these bytes came from this exact app-owned retained URI. */
internal data class MarkdownOwnedImportAdmission(val uri: String)
internal class MarkdownDraftChoiceRequired(matchingDrafts: List<MarkdownStoredDraftSummary>) : IOException(
    "More than one draft matches this source. Open the intended saved draft instead.") {
    val matchingDrafts: List<MarkdownStoredDraftSummary> = matchingDrafts.toList()
}
internal data class MarkdownEditSource(val bytes: ByteArray, val name: String, val sourceHash: String,
    val sourceUri: String? = null, val importUri: String? = null, val mimeType: String = "text/markdown",
    val ownedImport: MarkdownOwnedImportAdmission? = null)
internal data class MarkdownSourceIdentity(val name: String, val sourceHash: String,
    val sourceUri: String?, val importUri: String?, val mimeType: String)
internal enum class MarkdownCopyState { AWAITING_PICKER, WRITING, COMPLETED, FAILED, CANCELLED, UNKNOWN }

/** The retained pin never exposes its byte array, even while a newer revision is edited. */
internal class MarkdownCopyAttempt(val requestId: String, val draftId: String, val revision: Long,
    val name: String, val hash: String, bytes: ByteArray, val state: MarkdownCopyState,
    val destination: String? = null, val message: String? = null, internal val writerSession: String? = null,
    val uncertaintyAcknowledged: Boolean = false) {
    private val payload = bytes.copyOf()
    val bytes: ByteArray get() = payload.copyOf()
    internal fun transition(state: MarkdownCopyState, destination: String? = this.destination,
        message: String? = null, writerSession: String? = this.writerSession,
        uncertaintyAcknowledged: Boolean = this.uncertaintyAcknowledged) =
        MarkdownCopyAttempt(requestId, draftId, revision, name, hash, payload, state, destination, message,
            writerSession, uncertaintyAcknowledged)
    internal fun summary() = MarkdownCopySummary(requestId, revision, name, hash, state, destination, message, uncertaintyAcknowledged)
}
internal data class MarkdownCopySummary(val requestId: String, val revision: Long, val name: String,
    val hash: String, val state: MarkdownCopyState, val destination: String?, val message: String?,
    val uncertaintyAcknowledged: Boolean)
internal data class MarkdownDraft(val id: String, val source: MarkdownSourceIdentity,
    val codec: MarkdownSourceCodec, val revision: Long, val text: String,
    val lastCopiedRevision: Long? = null, val attempt: MarkdownCopyAttempt? = null,
    val lastUncertainCopy: MarkdownCopySummary? = null)
internal data class MarkdownStoredDraftSummary(val id: String, val source: MarkdownSourceIdentity,
    val revision: Long, val lastCopiedRevision: Long?, val attempt: MarkdownCopySummary?,
    val lastUncertainCopy: MarkdownCopySummary?, val updatedAtMillis: Long? = null)

/** An observed committed checkpoint, never permission to edit or start another Save copy. */
internal data class MarkdownInspectedDraft(val id: String, val source: MarkdownSourceIdentity,
    val revision: Long, val recordSha256: String)
internal enum class MarkdownDraftInspectionIssueKind { PENDING, INVALID, UNAVAILABLE, CHANGED }
internal data class MarkdownDraftInspectionIssue(val entryName: String, val draftId: String?, val message: String,
    val kind: MarkdownDraftInspectionIssueKind = MarkdownDraftInspectionIssueKind.UNAVAILABLE)
internal data class MarkdownDraftInspection(val drafts: List<MarkdownInspectedDraft>,
    val issues: List<MarkdownDraftInspectionIssue>)
internal data class MarkdownReadOnlyDraft(val pin: MarkdownInspectedDraft, val codec: MarkdownSourceCodec,
    val text: String)

/** Worker-only, app-private checkpoints outside cache/import eviction. No original/output URI opens.
 * One complete checkpoint per draft, plus staging only during publication/recovery. Store instances
 * share a directory lock; writes owned by a different process recover as UNKNOWN, without a retry.
 */
internal class MarkdownDraftStore(private val root: File,
    private val replace: (File, File) -> Unit = ::replaceAtomicCheckpoint,
    private val sessionToken: String = PROCESS_TOKEN,
    private val syncDirectory: (File) -> Unit = ::syncCheckpointDirectory,
    private val inspectionEntries: (File, () -> Unit) -> List<File> = ::listCommittedInspectionEntries) {
    private val directory = DIRECTORIES.getOrPut(root.absoluteFile.normalize().path) { DirectoryState() }
    private var recovered = false

    /** The previous checkpoint was observed intact and the unused staging was durably removed. */
    internal class CheckpointNotPublishedException(cause: Exception) : IOException(
        "The draft checkpoint was not published. The previous checkpoint was preserved.", cause)

    fun create(source: MarkdownEditSource): MarkdownDraft = access {
        if (source.bytes.size > MarkdownSourceCodec.TEXT_LIMIT)
            throw MarkdownEditException("This document exceeds the complete-source limit of 512 KiB and is read-only in this editor.")
        val bytes = source.bytes.copyOf()
        val hash = MarkdownSourceCodec.hash(bytes)
        if (source.sourceHash != hash) throw MarkdownEditException("The source changed before editing could start. Reopen it and try again.")
        val decoded = MarkdownSourceCodec.decode(bytes)
        val ownedImport = source.ownedImport?.uri
        if (ownedImport != null && (ownedImport.isBlank() ||
                !(source.sourceUri == ownedImport && source.importUri == null ||
                    source.sourceUri != null && source.sourceUri != ownedImport && source.importUri == ownedImport)))
            throw MarkdownEditException("The saved-copy editing identity could not be verified. Open the intended saved draft instead.")
        val originlessOwnedImport = ownedImport?.takeIf { source.sourceUri == it && source.importUri == null }
        var existing: MarkdownDraft? = null
        val matchingDrafts = mutableListOf<MarkdownStoredDraftSummary>()
        for (candidate in summaryRecords()) {
            val identity = candidate.draft.source
            val exact = identity.sourceUri == source.sourceUri && identity.importUri == source.importUri
            val fromOwnedImport = originlessOwnedImport != null && (identity.importUri == originlessOwnedImport ||
                identity.sourceUri == originlessOwnedImport && identity.importUri == null)
            // Only originless retained inputs recover aliases; a known original keeps exact identity.
            // Include every eligible alias before choosing; never hide another edited draft.
            if (identity.sourceHash == hash && identity.name == source.name && (exact || fromOwnedImport)) {
                val draft = candidate.draft
                matchingDrafts += MarkdownStoredDraftSummary(draft.id, draft.source, draft.revision,
                    draft.lastCopiedRevision, draft.attempt?.summary(), draft.lastUncertainCopy, candidate.updatedAtMillis)
                if (existing == null) existing = draft
            }
        }
        // Finish the same identity scan so the choice contains every matching version, not unrelated drafts.
        if (matchingDrafts.size > 1) throw MarkdownDraftChoiceRequired(matchingDrafts
            .sortedWith(summaryOrder))
        existing?.let { return@access it }
        val draft = MarkdownDraft(UUID.randomUUID().toString(),
            MarkdownSourceIdentity(source.name, hash, source.sourceUri, source.importUri, source.mimeType),
            decoded.codec, 0, decoded.text)
        persist(draft, null)
        draft
    }
    fun list(): List<MarkdownStoredDraftSummary> = access {
        summaryRecords().map { record -> record.draft.let {
            MarkdownStoredDraftSummary(it.id, it.source, it.revision, it.lastCopiedRevision,
                it.attempt?.summary(), it.lastUncertainCopy, record.updatedAtMillis)
        } }.sortedWith(summaryOrder).toList()
    }
    fun load(id: String): MarkdownDraft = access { record(id).draft }

    /** Best-effort reading only: never recovers staging, retires writers, syncs, or creates storage. */
    fun inspectCommitted(checkCancelled: () -> Unit = {}): MarkdownDraftInspection = inspect(checkCancelled) { files ->
        val names = mutableSetOf<String>()
        val ids = sortedSetOf<String>()
        for (file in files) {
            checkCancelled()
            val name = file.name
            names += name
            ids += name.removeSuffix(if (name.endsWith(".draft")) ".draft" else ".pending")
        }
        val drafts = mutableListOf<MarkdownInspectedDraft>()
        val issues = mutableListOf<MarkdownDraftInspectionIssue>()
        for (id in ids) {
            checkCancelled()
            val entryName = if ("$id.pending" in names) "$id.pending" else "$id.draft"
            try {
                target(id) // Validate the filename before constructing any other per-draft path.
                if ("$id.pending" in names) throw InspectionException(MarkdownDraftInspectionIssueKind.PENDING,
                    "This draft has an unresolved recovery checkpoint. Neither version was selected.")
                drafts += inspectedRecord(id, checkCancelled).inspectionPin()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: InspectionException) {
                issues += MarkdownDraftInspectionIssue(entryName, id, failure.message.orEmpty(), failure.kind)
            } catch (failure: MarkdownEditException) {
                issues += MarkdownDraftInspectionIssue(entryName, null, failure.message.orEmpty(),
                    MarkdownDraftInspectionIssueKind.INVALID)
            } catch (failure: IOException) {
                issues += MarkdownDraftInspectionIssue(entryName, id,
                    "This draft could not be read. Its files were preserved: ${failure.message.orEmpty()}")
            } catch (failure: SecurityException) {
                issues += MarkdownDraftInspectionIssue(entryName, id,
                    "This draft is not accessible. Its files were preserved.")
            }
        }
        val order = compareBy<MarkdownInspectedDraft>({ it.source.name }, { it.id })
        drafts.sortWith { first, second ->
            checkCancelled()
            order.compare(first, second)
        }
        MarkdownDraftInspection(drafts.toList(), issues.toList())
    }

    /** Rechecks the exact observed bytes; the returned snapshot has no writable-draft authority. */
    fun readInspectedDraft(pin: MarkdownInspectedDraft, checkCancelled: () -> Unit = {}): MarkdownReadOnlyDraft = inspect(checkCancelled) { files ->
        if (files.none { checkCancelled(); it.name == "${pin.id}.draft" })
            throw InspectionException(MarkdownDraftInspectionIssueKind.CHANGED,
                "This committed draft is no longer available. Refresh the recovery list.")
        val record = inspectedRecord(pin.id, checkCancelled)
        val verified = record.inspectionPin()
        checkCancelled()
        if (verified != pin) throw InspectionException(MarkdownDraftInspectionIssueKind.CHANGED,
            "This draft changed after it was listed. Refresh the recovery list before opening it.")
        MarkdownReadOnlyDraft(verified, record.draft.codec, record.draft.text)
    }

    fun checkpoint(id: String, expectedRevision: Long, text: String): MarkdownDraft = access {
        val previous = record(id)
        val draft = previous.draft
        requireRevision(draft, expectedRevision)
        draft.codec.encodedByteCount(text)
        if (text == draft.text) return@access draft
        if (draft.revision == Long.MAX_VALUE) throw MarkdownEditException("This draft cannot accept another revision.")
        draft.copy(revision = draft.revision + 1, text = text).also { persist(it, previous.bytes) }
    }
    fun beginCopy(id: String, expectedRevision: Long): MarkdownCopyAttempt = access {
        val previous = record(id)
        val draft = previous.draft
        requireRevision(draft, expectedRevision)
        if (activeAttempt() != null) throw MarkdownEditException("Finish or cancel the pending Save copy request first.")
        val bytes = draft.codec.encode(draft.text)
        val name = draft.source.name.substringBeforeLast('.', draft.source.name).ifBlank { "Document" } + " copy.md"
        val attempt = MarkdownCopyAttempt(UUID.randomUUID().toString(), id, draft.revision, name,
            MarkdownSourceCodec.hash(bytes), bytes, MarkdownCopyState.AWAITING_PICKER)
        val reviewed = draft.attempt?.takeIf { it.state == MarkdownCopyState.UNKNOWN && it.uncertaintyAcknowledged }?.summary()
        persist(draft.copy(attempt = attempt, lastUncertainCopy = reviewed ?: draft.lastUncertainCopy), previous.bytes)
        attempt
    }
    fun pendingCopy(): MarkdownCopyAttempt? = access { activeAttempt() }
    fun markWriting(requestId: String, destination: String): MarkdownCopyAttempt = access {
        val previous = attemptRecord(requestId)
        val draft = previous.draft
        val attempt = checkNotNull(draft.attempt)
        if (attempt.state != MarkdownCopyState.AWAITING_PICKER)
            throw MarkdownEditException("This Save copy request is no longer awaiting a destination.")
        if (destination.isBlank() || destination == draft.source.sourceUri || destination == draft.source.importUri)
            throw MarkdownEditException("Choose a new copy destination. The original document will not be overwritten.")
        attempt.transition(MarkdownCopyState.WRITING, destination, writerSession = sessionToken).also {
            persist(draft.copy(attempt = it), previous.bytes)
        }
    }
    fun finishCopy(requestId: String, state: MarkdownCopyState, message: String? = null): MarkdownDraft = access {
        if (state == MarkdownCopyState.AWAITING_PICKER || state == MarkdownCopyState.WRITING)
            throw MarkdownEditException("A Save copy result must be terminal.")
        val previous = attemptRecord(requestId)
        val draft = previous.draft
        val attempt = checkNotNull(draft.attempt)
        if (!attempt.state.active()) {
            if (attempt.state == state) return@access draft
            throw MarkdownEditException("This Save copy request already has a different result.")
        }
        if (state == MarkdownCopyState.COMPLETED && attempt.state != MarkdownCopyState.WRITING)
            throw MarkdownEditException("No output was accepted for this Save copy request.")
        draft.copy(attempt = attempt.transition(state, message = message),
            lastCopiedRevision = if (state == MarkdownCopyState.COMPLETED) attempt.revision else draft.lastCopiedRevision)
            .also { persist(it, previous.bytes) }
    }
    fun cancelPicker(requestId: String): MarkdownDraft = access {
        val previous = attemptRecord(requestId)
        val attempt = checkNotNull(previous.draft.attempt)
        if (attempt.state != MarkdownCopyState.AWAITING_PICKER)
            throw MarkdownEditException("This picker request no longer owns the Save copy attempt.")
        previous.draft.copy(attempt = attempt.transition(MarkdownCopyState.CANCELLED,
            message = "Save copy was cancelled before output started.")).also { persist(it, previous.bytes) }
    }
    fun markPickerUncertain(requestId: String, message: String): MarkdownDraft = access {
        val previous = attemptRecord(requestId)
        val attempt = checkNotNull(previous.draft.attempt)
        if (attempt.state != MarkdownCopyState.AWAITING_PICKER)
            throw MarkdownEditException("This picker request no longer owns the Save copy attempt.")
        previous.draft.copy(attempt = attempt.transition(attempt.state, message = message)).also { persist(it, previous.bytes) }
    }
    fun acknowledgeUncertain(requestId: String): MarkdownDraft = access {
        val previous = attemptRecord(requestId)
        val attempt = checkNotNull(previous.draft.attempt)
        if (attempt.state != MarkdownCopyState.UNKNOWN)
            throw MarkdownEditException("Only an uncertain copy outcome can be acknowledged here.")
        if (attempt.uncertaintyAcknowledged) return@access previous.draft
        previous.draft.copy(attempt = attempt.transition(attempt.state, message = attempt.message,
            uncertaintyAcknowledged = true)).also { persist(it, previous.bytes) }
    }
    /** Only the exact output owner calls this after its worker ended without a durable result. */
    fun abandonWriter(requestId: String) = synchronized(directory) {
        directory.abandonedWriters.add(requestId)
        Unit
    }

    private fun <T> inspect(checkCancelled: () -> Unit, block: (List<File>) -> T): T {
        checkCancelled()
        return synchronized(directory) {
            checkCancelled()
            try {
                val before = inspectionAttributes(root)
                if (!before.isDirectory) throw IOException("Markdown draft storage is not a readable directory.")
                val files = inspectionEntries(root, checkCancelled)
                checkCancelled()
                val result = block(files)
                checkCancelled()
                if (!sameObservation(before, inspectionAttributes(root)))
                    throw IOException("Markdown draft storage changed while it was inspected. Refresh the recovery list.")
                checkCancelled()
                result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: DirectoryIteratorException) {
                throw IOException("Markdown draft storage could not be listed. Read-only inspection did not change any files.", failure)
            } catch (failure: SecurityException) {
                throw IOException("Markdown draft storage is not accessible. Read-only inspection did not change any files.", failure)
            }
        }
    }
    private fun inspectedRecord(id: String, checkCancelled: () -> Unit): Record {
        checkCancelled()
        val file = target(id)
        requireNoPending(id)
        val before = inspectionAttributes(file)
        if (!before.isRegularFile || before.size() > MAX_RECORD_BYTES)
            throw InspectionException(MarkdownDraftInspectionIssueKind.INVALID,
                "This committed checkpoint is not a supported draft file. Its files were preserved.")
        val bytes = readPresent(file, checkCancelled) ?: throw InspectionException(MarkdownDraftInspectionIssueKind.CHANGED,
            "This committed checkpoint disappeared while it was read. Refresh the recovery list.")
        if (!sameObservation(before, inspectionAttributes(file)))
            throw InspectionException(MarkdownDraftInspectionIssueKind.CHANGED,
                "This committed checkpoint changed while it was read. Refresh the recovery list.")
        requireNoPending(id)
        checkCancelled()
        val record = try { decode(bytes, id) }
        catch (failure: MarkdownEditException) {
            throw InspectionException(MarkdownDraftInspectionIssueKind.INVALID,
                failure.message.orEmpty(), failure)
        }
        checkCancelled()
        return record
    }
    private fun requireNoPending(id: String) {
        val path = File(root, "$id.pending").toPath()
        if (Files.exists(path, NOFOLLOW_LINKS))
            throw InspectionException(MarkdownDraftInspectionIssueKind.PENDING,
                "This draft has an unresolved recovery checkpoint. Neither version was selected.")
        if (!Files.notExists(path, NOFOLLOW_LINKS))
            throw InspectionException(MarkdownDraftInspectionIssueKind.UNAVAILABLE,
                "The recovery checkpoint could not be checked. No version was selected.")
    }
    private fun inspectionAttributes(file: File): BasicFileAttributes =
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    private fun sameObservation(first: BasicFileAttributes, second: BasicFileAttributes): Boolean =
        first.fileKey() == second.fileKey() && first.isDirectory == second.isDirectory &&
            first.isRegularFile == second.isRegularFile && first.size() == second.size() &&
            first.creationTime() == second.creationTime() && first.lastModifiedTime() == second.lastModifiedTime()
    private fun Record.inspectionPin() = MarkdownInspectedDraft(draft.id, draft.source, draft.revision,
        MarkdownSourceCodec.hash(bytes))
    private class InspectionException(val kind: MarkdownDraftInspectionIssueKind, message: String,
        cause: Exception? = null) : IOException(message, cause)

    private fun <T> access(block: () -> T): T = synchronized(directory) {
        ensureDirectory()
        if (!recovered || directory.abandonedWriters.isNotEmpty()) {
            if (!recovered) recoverStaging()
            val abandoned = directory.abandonedWriters.toSet()
            for (previous in records()) {
                val attempt = previous.draft.attempt ?: continue
                if (attempt.state == MarkdownCopyState.WRITING &&
                    (attempt.writerSession != sessionToken || attempt.requestId in abandoned)) {
                    val uncertain = attempt.transition(MarkdownCopyState.UNKNOWN,
                        message = "The save worker ended without a retained result. Its destination may be incomplete. No retry was started.")
                    persist(previous.draft.copy(attempt = uncertain), previous.bytes)
                }
            }
            directory.abandonedWriters.removeAll(abandoned)
            recovered = true
        }
        block()
    }
    private fun ensureDirectory() {
        val path = root.toPath()
        if (Files.notExists(path)) Files.createDirectories(path)
        if (!Files.isDirectory(path)) throw IOException("Markdown draft storage is unavailable.")
        if (directory.parentNeedsSync) {
            root.absoluteFile.parentFile?.let(syncDirectory)
            directory.parentNeedsSync = false
        }
        if (directory.needsSync) synchronizeCheckpointDirectory()
    }
    private fun entries(suffix: String): List<File> = Files.newDirectoryStream(root.toPath()).use { paths ->
        paths.filter { it.fileName.toString().endsWith(suffix) }.map { it.toFile() }.toList()
    }
    private fun records() = entries(".draft").asSequence().map { record(it.name.removeSuffix(".draft")) }
    private fun record(id: String): Record {
        val bytes = readPresent(target(id)) ?: throw MarkdownEditException("This Markdown draft is no longer available.")
        return decode(bytes, id)
    }
    private fun summaryRecords() = entries(".draft").asSequence().map { summaryRecord(it.name.removeSuffix(".draft")) }
    private fun summaryRecord(id: String): Record {
        val file = target(id)
        val before = summaryAttributes(file)
        val bytes = readPresent(file) ?: throw MarkdownEditException("This Markdown draft is no longer available.")
        val after = summaryAttributes(file)
        // Advisory file-update context only: copy-status writes can update this time too.
        val updatedAt = if (before != null && after != null && before.isRegularFile &&
            after.isRegularFile && sameObservation(before, after))
            after.lastModifiedTime().toMillis().takeIf { it > 0L } else null
        return decode(bytes, id).copy(updatedAtMillis = updatedAt)
    }
    private fun summaryAttributes(file: File): BasicFileAttributes? = try { inspectionAttributes(file) }
        catch (_: IOException) { null }
        catch (_: SecurityException) { null }
    private fun attemptRecord(requestId: String): Record = records().singleOrNull { it.draft.attempt?.requestId == requestId }
        ?: throw MarkdownEditException("This Save copy result does not match a retained request.")
    private fun activeAttempt(): MarkdownCopyAttempt? {
        var active: MarkdownCopyAttempt? = null
        for (record in records()) {
            val attempt = record.draft.attempt ?: continue
            if (!attempt.state.active() && (attempt.state != MarkdownCopyState.UNKNOWN || attempt.uncertaintyAcknowledged)) continue
            if (active != null) throw MarkdownEditException("More than one Save copy request needs recovery. No output will be started.")
            active = attempt
        }
        return active
    }
    private fun requireRevision(draft: MarkdownDraft, expected: Long) {
        if (draft.revision != expected) throw MarkdownEditException("This draft changed before the operation could be accepted. Your current text has not been replaced.")
    }
    private fun target(id: String): File {
        if (runCatching { UUID.fromString(id).toString() }.getOrNull() != id)
            throw MarkdownEditException("The Markdown draft identity is invalid.")
        return File(root, "$id.draft")
    }
    /** A missing-read exception is absence only when the backing path is positively missing. */
    private fun readPresent(file: File, checkCancelled: () -> Unit = {}): ByteArray? = try {
        checkCancelled()
        Files.newInputStream(file.toPath()).use { input ->
            val output = ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            var total = 0L
            while (true) {
                checkCancelled()
                val count = input.read(chunk)
                checkCancelled()
                if (count < 0) break
                total += count
                if (total > MAX_RECORD_BYTES) throw IOException("The draft checkpoint exceeds its format capacity. Its files were preserved.")
                output.write(chunk, 0, count)
            }
            checkCancelled()
            output.toByteArray()
        }
    } catch (missing: NoSuchFileException) {
        if (Files.notExists(file.toPath())) null else throw missing
    }

    private fun persist(draft: MarkdownDraft, expected: ByteArray?) {
        val destination = target(draft.id)
        if (!same(readPresent(destination), expected))
            throw MarkdownEditException("The durable draft changed unexpectedly. No checkpoint was replaced.")
        val staging = File(root, "${draft.id}.pending")
        if (!Files.notExists(staging.toPath())) {
            recovered = false
            throw MarkdownEditException("An unfinished draft checkpoint needs recovery. Its files have been preserved.")
        }
        val next = encode(draft, expected?.let { MarkdownSourceCodec.hash(it) })
        var created = false
        try {
            Files.createFile(staging.toPath()) // Never truncate unresolved staging.
            created = true
            FileOutputStream(staging).use { output -> output.write(next); output.fd.sync() }
            publish(staging, destination, expected, next)
        } catch (failure: Exception) {
            if (failure is CheckpointDurabilityException) throw failure
            if (created) {
                val observed = try { readPresent(destination) } catch (observation: Exception) {
                    failure.addSuppressed(observation)
                    recovered = false
                    throw MarkdownEditException("The draft checkpoint outcome is uncertain. Recovery files were preserved.", failure)
                }
                if (same(observed, next)) {
                    directory.needsSync = true
                    synchronizeCheckpointDirectory()
                    return // A move may commit before reporting failure.
                }
                if (same(observed, expected)) {
                    try {
                        Files.deleteIfExists(staging.toPath())
                        directory.needsSync = true
                        syncDirectory(root)
                        directory.needsSync = false
                    } catch (cleanup: Exception) {
                        recovered = false
                        if (cleanup !== failure) failure.addSuppressed(cleanup)
                        throw failure
                    }
                    if (failure is CancellationException) throw failure
                    throw CheckpointNotPublishedException(failure)
                }
            }
            recovered = false
            throw MarkdownEditException("The draft checkpoint could not be confirmed. Recovery files were preserved.", failure)
        }
    }
    private fun publish(staging: File, destination: File, previous: ByteArray?, next: ByteArray) {
        var failure: Exception? = null
        try { replace(staging, destination) } catch (caught: Exception) { failure = caught }
        val observed = try { readPresent(destination) } catch (observation: Exception) {
            failure?.let(observation::addSuppressed)
            throw MarkdownEditException("The draft checkpoint outcome is uncertain. Recovery files were preserved.", observation)
        }
        if (same(observed, next)) {
            directory.needsSync = true
            synchronizeCheckpointDirectory()
            return
        }
        if (failure != null && same(observed, previous)) throw failure
        throw MarkdownEditException("The draft checkpoint outcome is uncertain. Recovery files were preserved.", failure)
    }
    private fun recoverStaging() {
        for (staging in entries(".pending")) {
            val id = staging.name.removeSuffix(".pending")
            val destination = target(id)
            val bytes = readPresent(staging) ?: throw IOException("A draft recovery checkpoint disappeared.")
            val pending = decode(bytes, id) // Incomplete/unknown files stay untouched.
            val current = readPresent(destination)
            if (same(current, bytes)) {
                directory.needsSync = true
                synchronizeCheckpointDirectory()
                Files.delete(staging.toPath())
                continue
            }
            if (current?.let { MarkdownSourceCodec.hash(it) } != pending.parentHash)
                throw MarkdownEditException("A draft has conflicting recovery checkpoints. Its files were preserved.")
            publish(staging, destination, current, bytes)
        }
    }

    private data class Record(val draft: MarkdownDraft, val bytes: ByteArray, val parentHash: String?,
        val updatedAtMillis: Long? = null)
    private class DirectoryState(var parentNeedsSync: Boolean = true, var needsSync: Boolean = true,
        val abandonedWriters: MutableSet<String> = mutableSetOf())
    private class CheckpointDurabilityException(cause: Exception) : IOException(
        "The checkpoint bytes were published, but their durability could not be confirmed. Your text and recovery files were preserved.", cause)
    private fun synchronizeCheckpointDirectory() {
        try { syncDirectory(root) }
        catch (failure: Exception) { throw CheckpointDurabilityException(failure) }
        directory.needsSync = false
    }

    private fun encode(draft: MarkdownDraft, parentHash: String?): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeInt(MAGIC); out.writeInt(1); out.optional(parentHash)
            out.text(draft.id); out.text(draft.source.name); out.text(draft.source.sourceHash)
            out.optional(draft.source.sourceUri); out.optional(draft.source.importUri); out.text(draft.source.mimeType)
            out.writeBoolean(draft.codec.bom); out.text(draft.codec.newline.name); out.writeLong(draft.revision)
            out.writeBoolean(draft.lastCopiedRevision != null); draft.lastCopiedRevision?.let(out::writeLong)
            out.payload(draft.codec.encode(draft.text)); out.writeBoolean(draft.attempt != null)
            draft.attempt?.let { attempt ->
                out.text(attempt.requestId); out.text(attempt.draftId); out.writeLong(attempt.revision)
                out.text(attempt.name); out.text(attempt.hash); out.payload(attempt.bytes); out.text(attempt.state.name)
                out.optional(attempt.destination); out.optional(attempt.message); out.optional(attempt.writerSession)
                out.writeBoolean(attempt.uncertaintyAcknowledged)
            }
            out.writeBoolean(draft.lastUncertainCopy != null)
            draft.lastUncertainCopy?.let { out.summary(it) }
        }
        val body = buffer.toByteArray()
        return body + MessageDigest.getInstance("SHA-256").digest(body)
    }

    private fun decode(bytes: ByteArray, expectedId: String): Record {
        try {
            if (bytes.size < 40) throw IOException("The checkpoint is incomplete.")
            val bodySize = bytes.size - 32
            val digest = MessageDigest.getInstance("SHA-256").apply { update(bytes, 0, bodySize) }.digest()
            if (!MessageDigest.isEqual(digest, bytes.copyOfRange(bodySize, bytes.size)))
                throw IOException("The checkpoint checksum does not match.")
            DataInputStream(ByteArrayInputStream(bytes, 0, bodySize)).use { input ->
                if (input.readInt() != MAGIC || input.readInt() != 1) throw IOException("The checkpoint format is unsupported.")
                val parent = input.optional()
                val id = input.text()
                if (id != expectedId) throw IOException("The checkpoint belongs to another draft.")
                val source = MarkdownSourceIdentity(input.text(), input.text(), input.optional(), input.optional(), input.text())
                val codec = MarkdownSourceCodec(input.readBoolean(), MarkdownNewline.valueOf(input.text()))
                val revision = input.readLong()
                val copied = if (input.readBoolean()) input.readLong() else null
                val text = codec.decodeRecorded(input.payload(MarkdownSourceCodec.TEXT_LIMIT))
                if (revision < 0 || copied != null && copied !in 0..revision)
                    throw IOException("The checkpoint source metadata is inconsistent.")
                val attempt = if (input.readBoolean()) {
                    val requestId = input.text(); val draftId = input.text(); val pinnedRevision = input.readLong()
                    val name = input.text(); val hash = input.text(); val payload = input.payload(MarkdownSourceCodec.TEXT_LIMIT)
                    val state = MarkdownCopyState.valueOf(input.text())
                    val destination = input.optional(); val message = input.optional(); val writer = input.optional()
                    val acknowledged = input.readBoolean()
                    if (draftId != id || pinnedRevision !in 0..revision || MarkdownSourceCodec.hash(payload) != hash ||
                        state == MarkdownCopyState.WRITING && (destination == null || writer == null))
                        throw IOException("The pinned Save copy request is inconsistent.")
                    codec.decodeRecorded(payload)
                    MarkdownCopyAttempt(requestId, draftId, pinnedRevision, name, hash, payload, state, destination, message, writer, acknowledged)
                } else null
                val reviewed = if (input.readBoolean()) input.summary() else null
                if (reviewed != null && (reviewed.revision !in 0..revision || reviewed.state != MarkdownCopyState.UNKNOWN ||
                    !reviewed.uncertaintyAcknowledged)) throw IOException("The retained copy receipt is inconsistent.")
                if (input.available() != 0) throw IOException("The checkpoint contains unexpected data.")
                return Record(MarkdownDraft(id, source, codec, revision, text, copied, attempt, reviewed), bytes, parent)
            }
        } catch (failure: Exception) {
            if (failure is MarkdownEditException) throw failure
            throw MarkdownEditException("This draft checkpoint could not be recovered. Its files have been preserved.", failure)
        }
    }

    private fun DataOutputStream.text(value: String) {
        if (value.length > MAX_METADATA_BYTES)
            throw MarkdownEditException("A metadata field exceeds the draft checkpoint format capacity. No checkpoint was replaced.")
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_METADATA_BYTES)
            throw MarkdownEditException("A metadata field exceeds the draft checkpoint format capacity. No checkpoint was replaced.")
        payload(bytes)
    }
    private fun DataOutputStream.optional(value: String?) { writeBoolean(value != null); if (value != null) text(value) }
    private fun DataOutputStream.summary(value: MarkdownCopySummary) {
        text(value.requestId); writeLong(value.revision); text(value.name); text(value.hash); text(value.state.name)
        optional(value.destination); optional(value.message); writeBoolean(value.uncertaintyAcknowledged)
    }
    private fun DataOutputStream.payload(value: ByteArray) { writeInt(value.size); write(value) }
    private fun DataInputStream.payload(limit: Int): ByteArray {
        val size = readInt()
        if (size < 0 || size > limit || size > available()) throw IOException("The checkpoint field is incomplete.")
        return ByteArray(size).also(::readFully)
    }
    private fun DataInputStream.text() = payload(MAX_METADATA_BYTES).toString(Charsets.UTF_8)
    private fun DataInputStream.optional(): String? = if (readBoolean()) text() else null
    private fun DataInputStream.summary() = MarkdownCopySummary(text(), readLong(), text(), text(),
        MarkdownCopyState.valueOf(text()), optional(), optional(), readBoolean())

    companion object {
        private val summaryOrder = compareByDescending<MarkdownStoredDraftSummary> {
            it.updatedAtMillis?.takeIf { time -> time > 0L } ?: 0L
        }.thenBy { it.source.name }.thenBy { it.id }
        private const val MAGIC = 0x41444d44
        // Version 1 has at most 28 metadata fields and two complete source payloads.
        private const val MAX_METADATA_BYTES = 65_535
        private const val MAX_RECORD_BYTES = 2L * MarkdownSourceCodec.TEXT_LIMIT + 28L * (MAX_METADATA_BYTES + 4) + 256
        private val PROCESS_TOKEN = UUID.randomUUID().toString()
        private val DIRECTORIES = ConcurrentHashMap<String, DirectoryState>()
        private fun same(first: ByteArray?, second: ByteArray?) = when {
            first == null || second == null -> first == null && second == null
            else -> first.contentEquals(second)
        }
    }
}

private fun MarkdownCopyState.active() = this == MarkdownCopyState.AWAITING_PICKER || this == MarkdownCopyState.WRITING
private fun replaceAtomicCheckpoint(staging: File, destination: File) {
    Files.move(staging.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}
private fun syncCheckpointDirectory(directory: File) {
    FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
}

private fun listCommittedInspectionEntries(directory: File, checkCancelled: () -> Unit): List<File> {
    checkCancelled()
    return Files.newDirectoryStream(directory.toPath()).use { paths ->
        val files = mutableListOf<File>()
        for (path in paths) {
            checkCancelled()
            val name = path.fileName.toString()
            if (name.endsWith(".draft") || name.endsWith(".pending")) files += path.toFile()
        }
        checkCancelled()
        files
    }
}
