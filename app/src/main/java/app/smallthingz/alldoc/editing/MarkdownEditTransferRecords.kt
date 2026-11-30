package app.smallthingz.alldoc.editing

import app.smallthingz.alldoc.api.MarkdownEditWire
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.UUID

/**
 * Pure request/result metadata and recovery decisions. No text payload, file I/O, grants or cleanup.
 * A Record is a proposed value, not a durability receipt. The provider must publish immutable
 * payload bytes first, commit/sync the record, and only then deliver its reply. An acknowledgment
 * must be committed and directory-synced before any later cleanup or grant revocation is eligible.
 */
internal object MarkdownEditTransferRecords {
    enum class State { PUBLISHED, ACKNOWLEDGED }
    class Caller(val uid: Int, val packageName: String)
    class Binding internal constructor(val caller: Caller, val callingActivity: String, val request: MarkdownEditWire.Request)
    class Record internal constructor(
        val binding: Binding,
        val draftId: String,
        val result: MarkdownEditWire.Edited,
        val state: State,
        val disposition: MarkdownEditWire.Disposition?,
        val parentSha256: String?,
    )
    class InvalidRecord(message: String, cause: Throwable? = null) : IOException(message, cause)

    sealed class Recovery {
        object Absent : Recovery()
        /** Exact committed bytes were observed; the I/O owner must still confirm directory sync. */
        class SyncCommitted(val record: Record) : Recovery()
        /** Publish only against this exact previous hash, then observe and sync; no operation runs here. */
        class PublishStaged(val record: Record, val previousSha256: String?) : Recovery()
    }

    fun bind(caller: Caller, callingActivity: String, request: MarkdownEditWire.Request): Binding {
        valid(caller.uid >= 0, "Invalid caller UID")
        metadata(caller.packageName); metadata(callingActivity)
        valid(caller.packageName.isNotBlank() && callingActivity.isNotBlank(), "Missing caller component")
        val checked = wire { MarkdownEditWire.parseRequest(MarkdownEditWire.requestFields(request), request.inputUri) }
        return Binding(Caller(caller.uid, caller.packageName), callingActivity, checked)
    }

    fun publication(binding: Binding, draftId: String, result: MarkdownEditWire.Edited): Record =
        Record(binding, draftId, result, State.PUBLISHED, null, null).also(::validate)

    fun requireBinding(record: Record, expected: Binding): Record {
        validate(record)
        valid(sameBinding(record.binding, bind(expected.caller, expected.callingActivity, expected.request)),
            "The request belongs to a different caller or source")
        return record
    }

    fun acknowledge(record: Record, caller: Caller, acknowledgment: MarkdownEditWire.Acknowledgment): Record {
        validate(record)
        valid(sameCaller(record.binding.caller, caller), "The acknowledgment belongs to a different caller")
        valid(acknowledgment.identity == record.result.identity &&
            acknowledgment.resultSha256 == record.result.resultSha256, "The acknowledgment does not match this result")
        if (record.state == State.ACKNOWLEDGED) {
            valid(record.disposition == acknowledgment.disposition, "A different acknowledgment is already retained")
            return record
        }
        return Record(record.binding, record.draftId, record.result, State.ACKNOWLEDGED,
            acknowledgment.disposition, hash(encode(record))).also(::validate)
    }

    /**
     * Activity publication or same-request resume only, after the I/O owner verified commit and sync.
     * This is not the direct ContentProvider acknowledgment reply (acknowledged/cleanup).
     */
    fun reply(record: Record): MarkdownEditWire.Result {
        validate(record)
        if (record.state == State.PUBLISHED) return record.result
        val identity = record.result.identity
        return wire { MarkdownEditWire.parseResult(record.binding.request, mapOf(
            "version" to MarkdownEditWire.VERSION,
            "requestId" to identity.requestId, "sourceToken" to identity.sourceToken,
            "inputSha256" to identity.inputSha256, "outcome" to "Error", "code" to "ALREADY_TRANSFERRED",
            "message" to "This result was already acknowledged; cleanup is pending.",
            "transferReceipt" to mapOf("resultSha256" to record.result.resultSha256,
                "disposition" to checkNotNull(record.disposition).wire, "cleanup" to "pending"),
        ), MarkdownEditWire.RESULT_ERROR, null, record.result.resultSha256) }
    }

    fun encodeBinding(binding: Binding): ByteArray {
        val checked = bind(binding.caller, binding.callingActivity, binding.request)
        return envelope(BINDING_MAGIC) { writeBinding(checked) }
    }

    fun decodeBinding(bytes: ByteArray): Binding = readEnvelope(bytes, BINDING_MAGIC) { readBinding() }

    fun encode(record: Record): ByteArray {
        validate(record)
        return encodeValid(record)
    }

    fun decode(bytes: ByteArray): Record = readEnvelope(bytes, RECORD_MAGIC) {
        val parent = if (boolean()) text() else null
        val binding = readBinding()
        val draftId = text()
        val revision = readLong()
        val resultSha = text()
        val resultBytes = readLong()
        val state = when (readUnsignedByte()) {
            1 -> State.PUBLISHED
            2 -> State.ACKNOWLEDGED
            else -> throw InvalidRecord("Unknown result state")
        }
        val disposition = when (readUnsignedByte()) {
            0 -> null
            1 -> MarkdownEditWire.Disposition.RETAINED
            2 -> MarkdownEditWire.Disposition.DISCARDED
            else -> throw InvalidRecord("Unknown acknowledgment disposition")
        }
        val request = binding.request
        val identity = request.identity
        val result = wire { MarkdownEditWire.parseResult(request, mapOf(
            "version" to MarkdownEditWire.VERSION, "requestId" to identity.requestId,
            "sourceToken" to identity.sourceToken, "inputSha256" to identity.inputSha256,
            "outcome" to "Edited", "resultSha256" to resultSha, "resultBytes" to resultBytes,
            "draftRevision" to revision, "encoding" to "UTF-8", "bom" to request.codec.bom,
            "newline" to request.codec.newline.name,
        ), MarkdownEditWire.RESULT_OK, resultUri(request)) as MarkdownEditWire.Edited }
        Record(binding, draftId, result, state, disposition, parent).also(::validate)
    }

    /**
     * No missing/staged state means Cancelled. Corrupt, conflicting or foreign records throw and
     * remain owned recovery evidence. Even identical committed/staged bytes still need sync.
     */
    fun recover(committed: ByteArray?, staged: ByteArray?, expected: Binding): Recovery {
        bind(expected.caller, expected.callingActivity, expected.request)
        val current = committed?.let { requireBinding(decode(it), expected) }
        val next = staged?.let { requireBinding(decode(it), expected) }
        if (next == null) return current?.let { Recovery.SyncCommitted(it) } ?: Recovery.Absent
        if (committed != null && committed.contentEquals(staged)) return Recovery.SyncCommitted(checkNotNull(current))
        if (next.state == State.PUBLISHED) {
            valid(current == null && next.parentSha256 == null, "A published or acknowledged result cannot be replaced")
            return Recovery.PublishStaged(next, null)
        }
        valid(current != null && current.state == State.PUBLISHED, "The acknowledgment has no matching published parent")
        valid(next.parentSha256 == hash(checkNotNull(committed)) && sameResult(checkNotNull(current), next),
            "The staged acknowledgment conflicts with the committed result")
        return Recovery.PublishStaged(next, next.parentSha256)
    }

    private fun validate(record: Record) {
        bind(record.binding.caller, record.binding.callingActivity, record.binding.request)
        valid(uuid(record.draftId), "Invalid draft identity")
        wire { MarkdownEditWire.parseResult(record.binding.request, MarkdownEditWire.resultFields(record.result),
            MarkdownEditWire.RESULT_OK, record.result.resultUri) }
        when (record.state) {
            State.PUBLISHED -> valid(record.disposition == null && record.parentSha256 == null, "Invalid publication state")
            State.ACKNOWLEDGED -> {
                valid(record.disposition != null, "Missing acknowledgment disposition")
                val published = Record(record.binding, record.draftId, record.result, State.PUBLISHED, null, null)
                valid(record.parentSha256 == hash(encodeValid(published)), "The acknowledgment parent does not match")
            }
        }
    }

    private fun encodeValid(record: Record): ByteArray = envelope(RECORD_MAGIC) {
        writeBoolean(record.parentSha256 != null); record.parentSha256?.let { text(it) }
        writeBinding(record.binding); text(record.draftId)
        writeLong(record.result.draftRevision); text(record.result.resultSha256); writeLong(record.result.resultBytes)
        writeByte(if (record.state == State.PUBLISHED) 1 else 2)
        writeByte(when (record.disposition) {
            null -> 0
            MarkdownEditWire.Disposition.RETAINED -> 1
            MarkdownEditWire.Disposition.DISCARDED -> 2
        })
    }

    private fun DataOutputStream.writeBinding(binding: Binding) {
        writeInt(binding.caller.uid); text(binding.caller.packageName); text(binding.callingActivity)
        val request = binding.request
        writeInt(MarkdownEditWire.VERSION); text(request.identity.requestId); text(request.identity.sourceToken)
        text(request.identity.inputSha256); text(request.inputUri); text(request.displayName)
        writeLong(request.inputBytes); writeLong(request.maxResultBytes)
        writeBoolean(request.codec.bom); text(request.codec.newline.name)
    }

    private fun DataInputStream.readBinding(): Binding {
        val caller = Caller(readInt(), text())
        val activity = text()
        val version = readInt(); val requestId = text(); val sourceToken = text(); val inputSha = text()
        val uri = text(); val name = text(); val inputBytes = readLong(); val maximum = readLong()
        val bom = boolean(); val newline = text()
        val request = wire { MarkdownEditWire.parseRequest(mapOf(
            "version" to version, "requestId" to requestId, "sourceToken" to sourceToken,
            "inputSha256" to inputSha, "displayName" to name, "inputBytes" to inputBytes,
            "maxResultBytes" to maximum, "encoding" to "UTF-8", "bom" to bom, "newline" to newline,
        ), uri) }
        return bind(caller, activity, request)
    }

    private fun sameCaller(a: Caller, b: Caller) = a.uid == b.uid && a.packageName == b.packageName
    private fun sameBinding(a: Binding, b: Binding) = sameCaller(a.caller, b.caller) &&
        a.callingActivity == b.callingActivity && a.request.inputUri == b.request.inputUri &&
        MarkdownEditWire.requestFields(a.request) == MarkdownEditWire.requestFields(b.request)
    private fun sameResult(a: Record, b: Record) = sameBinding(a.binding, b.binding) && a.draftId == b.draftId &&
        a.result.resultUri == b.result.resultUri && MarkdownEditWire.resultFields(a.result) == MarkdownEditWire.resultFields(b.result)

    private fun resultUri(request: MarkdownEditWire.Request) =
        "content://${MarkdownEditWire.RESULT_AUTHORITY}/edit-results/${request.identity.requestId}/${MarkdownEditWire.RESULT_LEAF}"
    private fun uuid(value: String) = try { value.length == 36 && UUID.fromString(value).toString() == value }
        catch (_: IllegalArgumentException) { false }
    private fun valid(value: Boolean, message: String) { if (!value) throw InvalidRecord(message) }
    private inline fun <T> wire(block: () -> T): T = try { block() }
        catch (failure: IllegalArgumentException) { throw InvalidRecord("Invalid transfer protocol fields", failure) }

    private fun envelope(magic: Int, body: DataOutputStream.() -> Unit): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out -> out.writeInt(magic); out.writeInt(1); out.body() }
        val bytes = buffer.toByteArray()
        valid(bytes.size <= MAX_ENCODED_BYTES - 32, "Transfer metadata exceeds format capacity")
        return bytes + MessageDigest.getInstance("SHA-256").digest(bytes)
    }

    private fun <T> readEnvelope(bytes: ByteArray, magic: Int, body: DataInputStream.() -> T): T {
        valid(bytes.size in 40..MAX_ENCODED_BYTES, "Incomplete or oversized transfer metadata")
        val bodySize = bytes.size - 32
        val digest = MessageDigest.getInstance("SHA-256").apply { update(bytes, 0, bodySize) }.digest()
        valid(MessageDigest.isEqual(digest, bytes.copyOfRange(bodySize, bytes.size)), "Transfer metadata checksum mismatch")
        try {
            return DataInputStream(ByteArrayInputStream(bytes, 0, bodySize)).use { input ->
                valid(input.readInt() == magic && input.readInt() == 1, "Unsupported transfer metadata format")
                val value = input.body()
                valid(input.available() == 0, "Unexpected trailing transfer metadata")
                value
            }
        } catch (failure: InvalidRecord) { throw failure }
        catch (failure: IOException) { throw InvalidRecord("Incomplete or invalid transfer metadata", failure) }
    }

    private fun metadata(value: String): ByteArray {
        valid(value.length <= MAX_METADATA_BYTES && '\u0000' !in value, "Invalid metadata field")
        val encoded = try { Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value)) }
        catch (failure: IOException) { throw InvalidRecord("Invalid metadata encoding", failure) }
        valid(encoded.remaining() <= MAX_METADATA_BYTES, "Metadata field exceeds format capacity")
        return ByteArray(encoded.remaining()).also(encoded::get)
    }
    private fun DataOutputStream.text(value: String) { val bytes = metadata(value); writeInt(bytes.size); write(bytes) }
    private fun DataInputStream.text(): String {
        val size = readInt()
        valid(size in 0..MAX_METADATA_BYTES && size <= available(), "Incomplete metadata field")
        val bytes = ByteArray(size).also(::readFully)
        val value = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        valid('\u0000' !in value, "Invalid metadata field")
        return value
    }
    private fun DataInputStream.boolean(): Boolean = when (readUnsignedByte()) {
        0 -> false; 1 -> true; else -> throw InvalidRecord("Invalid metadata boolean")
    }
    private fun hash(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        return buildString(64) { for (byte in MessageDigest.getInstance("SHA-256").digest(bytes)) {
            val value = byte.toInt() and 0xff; append(digits[value ushr 4]); append(digits[value and 15])
        } }
    }

    private const val RECORD_MAGIC = 0x41444554
    private const val BINDING_MAGIC = 0x41444542
    // Same per-field UTF-8 capacity as existing draft checkpoints; no document payload is stored here.
    private const val MAX_METADATA_BYTES = 65_535
    /** Upper bound for either encoded binding or result, so the I/O owner can bound reads before decoding. */
    const val MAX_ENCODED_BYTES = 11 * (MAX_METADATA_BYTES + 4) + 128
}
