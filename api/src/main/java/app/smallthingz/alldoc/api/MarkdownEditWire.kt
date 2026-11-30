package app.smallthingz.alldoc.api

import java.net.URI
import java.net.URISyntaxException
import java.util.Locale
import java.util.UUID

/**
 * Android-independent wire validation only. It neither reads payload bytes nor proves URI
 * ownership, grants, durability or save success. Malformed/missing delivery is not Cancelled.
 * Android adapters must validate the actual Intent/ClipData/grants before using these values.
 */
object MarkdownEditWire {
    const val VERSION = 1
    const val PROVIDER_MAX_BYTES = 512L * 1024
    const val REQUEST_EXTRA = "app.smallthingz.alldoc.extra.MARKDOWN_EDIT_REQUEST_V1"
    const val RESULT_EXTRA = "app.smallthingz.alldoc.extra.MARKDOWN_EDIT_RESULT_V1"
    const val EDIT_ACTIVITY = "app.smallthingz.alldoc.editing.MarkdownEditResultActivity"
    const val RESULT_AUTHORITY = "app.smallthingz.alldoc.oacp.results"
    const val RESULT_LEAF = "edited.md"
    const val ACK_METHOD = "ackMarkdownEditResultV1"
    const val META_VERSION = "app.smallthingz.alldoc.markdownEditResult.version"
    const val META_INPUT_BYTES = "app.smallthingz.alldoc.markdownEditResult.maxInputBytes"
    const val META_RESULT_BYTES = "app.smallthingz.alldoc.markdownEditResult.maxResultBytes"

    // Activity result values; keeping this primitive free of Android makes host tests real JVM tests.
    const val RESULT_OK = -1
    const val RESULT_CANCELED = 0
    const val RESULT_ERROR = 1 // Activity.RESULT_FIRST_USER

    enum class Newline { LF, CRLF }
    enum class Disposition(val wire: String) { RETAINED("retained"), DISCARDED("discarded") }
    enum class Cleanup(val wire: String) { COMPLETE("complete"), PENDING("pending") }
    enum class ErrorCode {
        UNSUPPORTED_INPUT, INCOMPATIBLE_CONTRACT, SOURCE_MISMATCH, PUBLICATION_FAILED,
        ALREADY_TRANSFERRED,
    }
    @ConsistentCopyVisibility
    data class Identity internal constructor(val requestId: String, val sourceToken: String, val inputSha256: String)
    @ConsistentCopyVisibility
    data class Codec internal constructor(val bom: Boolean, val newline: Newline)
    class Request internal constructor(
        val identity: Identity, val inputUri: String, val inputBytes: Long,
        val displayName: String, val codec: Codec, val maxResultBytes: Long,
    )
    sealed class Result(val identity: Identity)
    class Edited internal constructor(
        identity: Identity, val resultUri: String, val resultSha256: String,
        val resultBytes: Long, val draftRevision: Long, val codec: Codec,
    ) : Result(identity)
    class Cancelled internal constructor(identity: Identity) : Result(identity)
    class Error internal constructor(
        identity: Identity, val code: ErrorCode, val message: String, val transferReceipt: TransferReceipt?,
    ) : Result(identity)
    class TransferReceipt internal constructor(
        val resultSha256: String, val disposition: Disposition, val cleanup: Cleanup,
    )
    class Acknowledgment internal constructor(
        val identity: Identity, val resultSha256: String, val disposition: Disposition,
    )
    class InvalidMessage internal constructor(field: String) : IllegalArgumentException("Invalid Markdown edit field: $field")

    private val identityKeys = setOf("version", "requestId", "sourceToken", "inputSha256")
    private val codecKeys = setOf("encoding", "bom", "newline")
    private val requestKeys = identityKeys + codecKeys + setOf("inputBytes", "displayName", "maxResultBytes")
    private val resultKeys = identityKeys + "outcome"
    private val editedKeys = resultKeys + codecKeys + setOf("resultSha256", "resultBytes", "draftRevision")
    private val errorKeys = resultKeys + setOf("code", "message")

    /** Missing/incompatible metadata is unsupported; it must not cause a probe launch. */
    fun supportsMetadata(metadata: Map<*, *>?): Boolean = metadata != null &&
        metadata[META_VERSION] is Int && metadata[META_VERSION] == VERSION &&
        metadata[META_INPUT_BYTES] is Int && metadata[META_INPUT_BYTES] == PROVIDER_MAX_BYTES.toInt() &&
        metadata[META_RESULT_BYTES] is Int && metadata[META_RESULT_BYTES] == PROVIDER_MAX_BYTES.toInt()

    fun parseRequest(fields: Map<*, *>, inputUri: String): Request {
        keys(fields, requestKeys)
        val identity = identity(fields)
        val inputBytes = bytes(fields, "inputBytes", PROVIDER_MAX_BYTES)
        val name = string(fields, "displayName")
        val lower = name.lowercase(Locale.ROOT)
        valid(name.isNotEmpty() && '\u0000' !in name &&
            (lower.endsWith(".md") || lower.endsWith(".markdown")), "displayName")
        val maxResult = bytes(fields, "maxResultBytes", PROVIDER_MAX_BYTES)
        valid(maxResult > 0, "maxResultBytes")
        val codec = codec(fields)
        encodedSize(inputBytes, codec, "inputBytes")
        encodedSize(maxResult, codec, "maxResultBytes")
        contentUri(inputUri, "inputUri")
        return Request(identity, inputUri, inputBytes, name, codec, maxResult)
    }

    /**
     * Missing fields, unknown versions and bare cancellation throw: the adapter must retain UNKNOWN.
     * expectedResultSha256 is required to reconcile an already-transferred result, and can also pin
     * a redelivered Edited result. A receipt is descriptive; it is not proof of actual local custody.
     */
    fun parseResult(
        expected: Request, fields: Map<*, *>?, resultCode: Int, resultUri: String?,
        expectedResultSha256: String? = null,
    ): Result {
        val raw = fields ?: throw InvalidMessage("result")
        expectedResultSha256?.let { sha(it, "expectedResultSha256") }
        val identity = identity(raw)
        valid(identity == expected.identity, "sourceIdentity")
        return when (string(raw, "outcome")) {
            "Edited" -> {
                keys(raw, editedKeys)
                valid(resultCode == RESULT_OK, "resultCode")
                val uri = resultUri ?: throw InvalidMessage("resultUri")
                val parsedUri = contentUri(uri, "resultUri")
                val namespace = "/edit-results/${expected.identity.requestId}/"
                valid(parsedUri.rawAuthority == RESULT_AUTHORITY &&
                    parsedUri.rawPath == namespace + RESULT_LEAF && uri != expected.inputUri, "resultUri")
                val resultSha = sha(string(raw, "resultSha256"), "resultSha256")
                valid(expectedResultSha256 == null || expectedResultSha256 == resultSha, "resultSha256")
                val codec = codec(raw)
                valid(codec == expected.codec, "codec")
                val revision = long(raw, "draftRevision")
                valid(revision >= 0, "draftRevision")
                val resultBytes = bytes(raw, "resultBytes", expected.maxResultBytes)
                encodedSize(resultBytes, codec, "resultBytes")
                Edited(identity, uri, resultSha, resultBytes, revision, codec)
            }
            "Cancelled" -> {
                keys(raw, resultKeys)
                valid(resultCode == RESULT_CANCELED && resultUri == null, "cancelledEnvelope")
                Cancelled(identity)
            }
            "Error" -> {
                val code = enumValue<ErrorCode>(string(raw, "code"), "code")
                keys(raw, if (code == ErrorCode.ALREADY_TRANSFERRED) errorKeys + "transferReceipt" else errorKeys)
                valid(resultCode == RESULT_ERROR && resultUri == null, "errorEnvelope")
                val message = string(raw, "message")
                valid(message.isNotBlank() && '\u0000' !in message, "message")
                val receipt = if (code == ErrorCode.ALREADY_TRANSFERRED) {
                    val expectedSha = expectedResultSha256 ?: throw InvalidMessage("expectedResultSha256")
                    val value = raw["transferReceipt"] as? Map<*, *> ?: throw InvalidMessage("transferReceipt")
                    keys(value, setOf("resultSha256", "disposition", "cleanup"))
                    val receiptSha = sha(string(value, "resultSha256"), "resultSha256")
                    valid(receiptSha == expectedSha, "resultSha256")
                    TransferReceipt(receiptSha, disposition(value), cleanup(value))
                } else null
                Error(identity, code, message, receipt)
            }
            else -> throw InvalidMessage("outcome")
        }
    }

    /** Parses intent to acknowledge; it does not establish permission, retention or discard consent. */
    fun parseAcknowledgment(fields: Map<*, *>, expected: Edited): Acknowledgment {
        keys(fields, identityKeys + setOf("resultSha256", "disposition"))
        val identity = identity(fields)
        valid(identity == expected.identity, "sourceIdentity")
        val resultSha = sha(string(fields, "resultSha256"), "resultSha256")
        valid(resultSha == expected.resultSha256, "resultSha256")
        return Acknowledgment(identity, resultSha, disposition(fields))
    }

    /** Fresh primitive-only maps for Bundle adapters; no nested mutable source maps are retained. */
    fun requestFields(request: Request): Map<String, Any> = identityFields(request.identity) + codecFields(request.codec) + mapOf(
        "inputBytes" to request.inputBytes, "displayName" to request.displayName, "maxResultBytes" to request.maxResultBytes,
    )
    fun resultFields(result: Result): Map<String, Any> = identityFields(result.identity) + when (result) {
        is Edited -> codecFields(result.codec) + mapOf("outcome" to "Edited", "resultSha256" to result.resultSha256,
            "resultBytes" to result.resultBytes, "draftRevision" to result.draftRevision)
        is Cancelled -> mapOf("outcome" to "Cancelled")
        is Error -> buildMap {
            put("outcome", "Error"); put("code", result.code.name); put("message", result.message)
            result.transferReceipt?.let { put("transferReceipt", mapOf("resultSha256" to it.resultSha256,
                "disposition" to it.disposition.wire, "cleanup" to it.cleanup.wire)) }
        }
    }
    fun acknowledgmentFields(edited: Edited, disposition: Disposition): Map<String, Any> =
        identityFields(edited.identity) + mapOf("resultSha256" to edited.resultSha256, "disposition" to disposition.wire)

    private fun identityFields(identity: Identity): Map<String, Any> = mapOf(
        "version" to VERSION, "requestId" to identity.requestId, "sourceToken" to identity.sourceToken,
        "inputSha256" to identity.inputSha256,
    )
    private fun codecFields(codec: Codec): Map<String, Any> = mapOf("encoding" to "UTF-8", "bom" to codec.bom, "newline" to codec.newline.name)
    private fun identity(fields: Map<*, *>): Identity {
        valid(fields["version"] is Int && fields["version"] == VERSION, "version")
        return Identity(uuid(string(fields, "requestId"), "requestId"), uuid(string(fields, "sourceToken"), "sourceToken"),
            sha(string(fields, "inputSha256"), "inputSha256"))
    }
    private fun codec(fields: Map<*, *>): Codec {
        valid(string(fields, "encoding") == "UTF-8", "encoding")
        return Codec(fields["bom"] as? Boolean ?: throw InvalidMessage("bom"), enumValue(string(fields, "newline"), "newline"))
    }
    private fun disposition(fields: Map<*, *>): Disposition = Disposition.entries.firstOrNull { it.wire == string(fields, "disposition") }
        ?: throw InvalidMessage("disposition")
    private fun cleanup(fields: Map<*, *>): Cleanup = Cleanup.entries.firstOrNull { it.wire == string(fields, "cleanup") }
        ?: throw InvalidMessage("cleanup")
    private fun keys(fields: Map<*, *>, expected: Set<String>) = valid(fields.keys == expected, "keys")
    private fun string(fields: Map<*, *>, key: String): String = fields[key] as? String ?: throw InvalidMessage(key)
    private fun long(fields: Map<*, *>, key: String): Long = fields[key] as? Long ?: throw InvalidMessage(key)
    private fun bytes(fields: Map<*, *>, key: String, maximum: Long): Long = long(fields, key).also { valid(it in 0..maximum, key) }
    private fun encodedSize(size: Long, codec: Codec, key: String) = valid(!codec.bom || size >= 3, key)
    private fun sha(value: String, key: String): String = value.also {
        valid(it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' }, key)
    }
    private fun uuid(value: String, key: String): String = value.also {
        val parsed = try { UUID.fromString(it) } catch (_: IllegalArgumentException) { throw InvalidMessage(key) }
        valid(it.length == 36 && parsed.toString() == it, key)
    }
    private fun contentUri(value: String, key: String): URI {
        val uri = try { URI(value) } catch (_: URISyntaxException) { throw InvalidMessage(key) }
        valid(uri.scheme == "content" && !uri.isOpaque && !uri.rawAuthority.isNullOrEmpty() &&
            uri.rawUserInfo == null && !uri.rawPath.isNullOrEmpty() && uri.rawQuery == null && uri.rawFragment == null, key)
        return uri
    }
    private inline fun <reified T : Enum<T>> enumValue(value: String, key: String): T =
        enumValues<T>().firstOrNull { it.name == value } ?: throw InvalidMessage(key)
    private fun valid(value: Boolean, key: String) { if (!value) throw InvalidMessage(key) }
}
