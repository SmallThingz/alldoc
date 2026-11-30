package app.smallthingz.alldoc.api

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import java.util.concurrent.CancellationException

/** Android envelope conversion only: no launch, payload I/O, grant mutation, persistence or save. */
object MarkdownEditAndroid {
    private const val MIME = "text/markdown"
    private const val PACKAGE = "app.smallthingz.alldoc"
    private const val FORBIDDEN_GRANTS = Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION

    class InvalidEnvelope(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)
    data class ResultEnvelope(val resultCode: Int, val intent: Intent)

    fun requestIntent(request: MarkdownEditWire.Request, component: ComponentName): Intent = checked("Request intent") {
        valid(component == ComponentName(PACKAGE, MarkdownEditWire.EDIT_ACTIVITY), "Unexpected edit component")
        val fields = MarkdownEditWire.requestFields(request)
        MarkdownEditWire.parseRequest(fields, request.inputUri)
        val uri = Uri.parse(request.inputUri)
        Intent(Intent.ACTION_EDIT).apply {
            this.component = component
            setDataAndType(uri, MIME)
            clipData = ClipData.newRawUri("Markdown input", uri)
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            putExtra(MarkdownEditWire.REQUEST_EXTRA, toBundle(fields))
        }
    }

    fun readRequest(context: Context, intent: Intent): MarkdownEditWire.Request = checked("Request envelope") {
        valid(intent.action == Intent.ACTION_EDIT && intent.type == MIME, "Expected ACTION_EDIT Markdown input")
        valid(intent.component == ComponentName(PACKAGE, MarkdownEditWire.EDIT_ACTIVITY), "Expected explicit edit component")
        rejectForbiddenGrants(intent)
        val uri = singleUri(intent)
        val request = MarkdownEditWire.parseRequest(fields(intent, MarkdownEditWire.REQUEST_EXTRA), uri.toString())
        requireRead(context, intent, uri)
        request
    }

    fun resultEnvelope(result: MarkdownEditWire.Result): ResultEnvelope = checked("Result intent") {
        val intent = Intent().putExtra(MarkdownEditWire.RESULT_EXTRA, toBundle(MarkdownEditWire.resultFields(result)))
        val code = when (result) {
            is MarkdownEditWire.Edited -> {
                val uri = Uri.parse(result.resultUri)
                intent.setDataAndType(uri, MIME)
                intent.clipData = ClipData.newRawUri("Markdown edits", uri)
                intent.flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                MarkdownEditWire.RESULT_OK
            }
            is MarkdownEditWire.Cancelled -> MarkdownEditWire.RESULT_CANCELED
            is MarkdownEditWire.Error -> MarkdownEditWire.RESULT_ERROR
        }
        ResultEnvelope(code, intent)
    }

    /** A failed/missing envelope throws; the caller retains UNKNOWN, never inferred cancellation. */
    fun readResult(
        context: Context, expected: MarkdownEditWire.Request, resultCode: Int, intent: Intent?,
        expectedResultSha256: String? = null,
    ): MarkdownEditWire.Result = checked("Result envelope") {
        val delivered = intent ?: throw InvalidEnvelope("Missing result intent")
        rejectForbiddenGrants(delivered)
        val result = MarkdownEditWire.parseResult(expected, fields(delivered, MarkdownEditWire.RESULT_EXTRA),
            resultCode, delivered.data?.toString(), expectedResultSha256)
        if (result is MarkdownEditWire.Edited) {
            val uri = singleUri(delivered)
            valid(uri.toString() == result.resultUri, "Result URI changed")
            requireRead(context, delivered, uri)
        } else {
            valid(delivered.data == null && delivered.clipData == null, "Terminal outcome contains a URI payload")
        }
        result
    }

    /** Flat ContentProvider.call request fields; this does not grant or acknowledge custody. */
    fun acknowledgmentBundle(edited: MarkdownEditWire.Edited, disposition: MarkdownEditWire.Disposition): Bundle =
        checked("Acknowledgment request") { toBundle(MarkdownEditWire.acknowledgmentFields(edited, disposition)) }

    fun readAcknowledgment(extras: Bundle?, expected: MarkdownEditWire.Edited): MarkdownEditWire.Acknowledgment =
        checked("Acknowledgment request") {
            MarkdownEditWire.parseAcknowledgment(fromBundle(extras ?: throw InvalidEnvelope("Missing acknowledgment fields"),
                receiptAllowed = false), expected)
        }

    /** Direct ACK reply only, after the provider holds its durable committed acknowledgment receipt. */
    fun acknowledgmentReplyBundle(cleanup: MarkdownEditWire.Cleanup): Bundle =
        checked("Acknowledgment reply") { toBundle(MarkdownEditAcknowledgments.replyFields(cleanup)) }

    /** Invalid reply remains UNKNOWN; it is not permission to retry through a revoked URI. */
    fun readAcknowledgmentReply(extras: Bundle?): MarkdownEditAcknowledgments.Reply =
        checked("Acknowledgment reply") {
            MarkdownEditAcknowledgments.parseReply(fromBundle(extras ?: throw InvalidEnvelope("Missing acknowledgment reply"),
                receiptAllowed = false))
        }

    /** Other manifest metadata is unrelated; missing required keys remain unsupported to the wire checker. */
    fun metadataFields(metadata: Bundle?): Map<String, Any> = checked("Edit metadata") {
        if (metadata == null) return@checked emptyMap()
        val copy = copy(metadata)
        buildMap {
            for (key in listOf(MarkdownEditWire.META_VERSION, MarkdownEditWire.META_INPUT_BYTES, MarkdownEditWire.META_RESULT_BYTES)) {
                if (copy.containsKey(key)) put(key, primitive(raw(copy, key), key))
            }
        }
    }

    private fun rejectForbiddenGrants(intent: Intent) {
        valid(intent.flags and FORBIDDEN_GRANTS == 0, "Unexpected write, persistable or prefix grant")
    }

    private fun requireRead(context: Context, intent: Intent, uri: Uri) {
        valid(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0, "Missing declared read grant")
        valid(context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED, "Missing held read grant")
    }

    private fun singleUri(intent: Intent): Uri {
        val uri = intent.data ?: throw InvalidEnvelope("Missing data URI")
        val clip = intent.clipData ?: throw InvalidEnvelope("Missing URI clip")
        valid(clip.itemCount == 1, "Expected exactly one URI clip item")
        val item = clip.getItemAt(0)
        valid(item.uri?.toString() == uri.toString(), "Data and clip URI differ")
        valid(item.text == null && item.htmlText == null && item.intent == null, "Unexpected alternate clip payload")
        if (Build.VERSION.SDK_INT >= 35) valid(item.intentSender == null, "Unexpected clip IntentSender")
        return uri
    }

    private fun fields(intent: Intent, name: String): Map<String, Any> {
        val outer = copy(intent.extras ?: throw InvalidEnvelope("Missing extras"))
        val nested = raw(outer, name) as? Bundle ?: throw InvalidEnvelope("Missing or non-Bundle $name")
        return fromBundle(nested, receiptAllowed = true)
    }

    private fun fromBundle(source: Bundle, receiptAllowed: Boolean): Map<String, Any> {
        val copied = copy(source)
        return buildMap {
            for (key in copied.keySet()) {
                val value = raw(copied, key)
                if (value is Bundle) {
                    valid(receiptAllowed && key == "transferReceipt", "Unexpected nested Bundle")
                    put(key, fromBundle(value, receiptAllowed = false))
                } else put(key, primitive(value, key))
            }
        }
    }

    private fun copy(source: Bundle): Bundle = Bundle(source).apply {
        classLoader = MarkdownEditAndroid::class.java.classLoader
        valid(!hasFileDescriptors(), "File descriptors are not wire fields")
    }

    @Suppress("DEPRECATION") // Raw values preserve Int/Long/Boolean distinctions on every supported API.
    private fun raw(bundle: Bundle, key: String): Any? = bundle.get(key)

    private fun primitive(value: Any?, key: String): Any = when (value) {
        is Int, is Long, is Boolean, is String -> value
        else -> throw InvalidEnvelope("Unsupported or null wire value: $key")
    }

    private fun toBundle(fields: Map<String, Any>, receiptAllowed: Boolean = true): Bundle = Bundle().apply {
        classLoader = MarkdownEditAndroid::class.java.classLoader
        for ((key, value) in fields) when (value) {
            is Int -> putInt(key, value)
            is Long -> putLong(key, value)
            is Boolean -> putBoolean(key, value)
            is String -> putString(key, value)
            is Map<*, *> -> {
                valid(receiptAllowed && key == "transferReceipt", "Unexpected nested map")
                val receipt = buildMap<String, Any> {
                    for ((nestedKey, nestedValue) in value) {
                        val receiptKey = nestedKey as? String ?: throw InvalidEnvelope("Non-string receipt field")
                        put(receiptKey, primitive(nestedValue, receiptKey))
                    }
                }
                putBundle(key, toBundle(receipt, receiptAllowed = false))
            }
            else -> throw InvalidEnvelope("Unsupported wire value: $key")
        }
    }

    private inline fun <T> checked(label: String, block: () -> T): T = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (invalid: InvalidEnvelope) {
        throw invalid
    } catch (failure: RuntimeException) {
        throw InvalidEnvelope(label, failure)
    }

    private fun valid(condition: Boolean, message: String) { if (!condition) throw InvalidEnvelope(message) }
}
