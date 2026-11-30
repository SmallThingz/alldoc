package app.smallthingz.alldoc.api

import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipDescription
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

/** Real Android parcel/envelope checks. Controlled permission answers are not real grant/lifetime proof. */
class MarkdownEditAndroidDeviceTest {
    private val requestId = "7d4ab9cd-d9c3-4700-899f-9ce634e5bc02"
    private val sourceToken = "a2ca2ad2-ee44-4d16-a7ef-2ad876e43850"
    private val inputSha = "a".repeat(64)
    private val resultSha = "b".repeat(64)
    private val inputUri = Uri.parse("content://dev.zfm.files/shared/edit-handoffs/$requestId/input")
    private val resultUri = Uri.parse("content://app.smallthingz.alldoc.oacp.results/edit-results/$requestId/edited.md")
    private val component = ComponentName("app.smallthingz.alldoc", MarkdownEditWire.EDIT_ACTIVITY)
    private fun identity(): Map<String, Any> = mapOf("version" to 1, "requestId" to requestId,
        "sourceToken" to sourceToken, "inputSha256" to inputSha)
    private fun request() = MarkdownEditWire.parseRequest(identity() + mapOf("inputBytes" to 7L,
        "displayName" to "owned.md", "encoding" to "UTF-8", "bom" to true, "newline" to "CRLF",
        "maxResultBytes" to 131072L), inputUri.toString())
    private fun edited() = MarkdownEditWire.parseResult(request(), identity() + mapOf("outcome" to "Edited",
        "resultSha256" to resultSha, "resultBytes" to 3L, "draftRevision" to 1L,
        "encoding" to "UTF-8", "bom" to true, "newline" to "CRLF"), -1, resultUri.toString())
    private fun requestIntent() = MarkdownEditAndroid.requestIntent(request(), component)
    private fun body(intent: Intent) = requireNotNull(intent.getBundleExtra(MarkdownEditWire.REQUEST_EXTRA))
    private fun rejected(block: () -> Unit) = assertThrows(MarkdownEditAndroid.InvalidEnvelope::class.java) { block() }

    private class GrantContext(private val grant: Boolean = true) : ContextWrapper(
        InstrumentationRegistry.getInstrumentation().targetContext,
    ) {
        data class Check(val uri: Uri, val pid: Int, val uid: Int, val flags: Int)
        val checks = ArrayList<Check>()
        var failure: RuntimeException? = null
        override fun checkUriPermission(uri: Uri, pid: Int, uid: Int, modeFlags: Int): Int {
            failure?.let { throw it }
            checks += Check(uri, pid, uid, modeFlags)
            return if (grant) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        }
    }

    private fun parcelled(intent: Intent): Intent {
        val parcel = Parcel.obtain()
        return try {
            intent.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            Intent.CREATOR.createFromParcel(parcel)
        } finally { parcel.recycle() }
    }

    @Test fun requestParcelRoundTripKeepsExactPrimitiveTypesAndReceiverCheck() {
        val context = GrantContext()
        val parsed = MarkdownEditAndroid.readRequest(context, parcelled(requestIntent()))
        assertEquals(MarkdownEditWire.requestFields(request()), MarkdownEditWire.requestFields(parsed))
        assertEquals(listOf(GrantContext.Check(inputUri, Process.myPid(), Process.myUid(),
            Intent.FLAG_GRANT_READ_URI_PERMISSION)), context.checks)
        val metadata = Bundle().apply {
            putInt(MarkdownEditWire.META_VERSION, 1)
            putInt(MarkdownEditWire.META_INPUT_BYTES, 524288)
            putInt(MarkdownEditWire.META_RESULT_BYTES, 524288)
            putString("unrelated", "retained by the manifest owner")
        }
        assertTrue(MarkdownEditWire.supportsMetadata(MarkdownEditAndroid.metadataFields(metadata)))
        metadata.putLong(MarkdownEditWire.META_VERSION, 1L)
        assertFalse(MarkdownEditWire.supportsMetadata(MarkdownEditAndroid.metadataFields(metadata)))
        assertFalse(MarkdownEditWire.supportsMetadata(MarkdownEditAndroid.metadataFields(null)))
    }

    @Test fun malformedRequestBodiesDoNotDefaultOrCoerceValues() {
        val context = GrantContext()
        rejected { MarkdownEditAndroid.readRequest(context, requestIntent().setAction(Intent.ACTION_VIEW)) }
        rejected { MarkdownEditAndroid.readRequest(context, requestIntent().setDataAndType(inputUri, "text/plain")) }
        rejected { MarkdownEditAndroid.readRequest(context, requestIntent().apply { component = null }) }
        rejected { MarkdownEditAndroid.readRequest(context, requestIntent().putExtra(MarkdownEditWire.REQUEST_EXTRA, "not a Bundle")) }
        val wrongType = requestIntent().also { body(it).putInt("inputBytes", 7) }
        rejected { MarkdownEditAndroid.readRequest(context, parcelled(wrongType)) }
        val array = requestIntent().also { body(it).putIntArray("inputBytes", intArrayOf(7)) }
        rejected { MarkdownEditAndroid.readRequest(context, parcelled(array)) }
        val nested = requestIntent().also { body(it).putBundle("displayName", Bundle().apply { putString("name", "owned.md") }) }
        rejected { MarkdownEditAndroid.readRequest(context, parcelled(nested)) }
        assertTrue(context.checks.isEmpty())
    }

    @Test fun descriptorsAreRejectedWithoutOpeningPayloads() {
        val pipe = ParcelFileDescriptor.createPipe()
        try {
            val context = GrantContext()
            val intent = requestIntent().also { body(it).putParcelable("unexpectedDescriptor", pipe[0]) }
            rejected { MarkdownEditAndroid.readRequest(context, intent) }
            assertTrue(context.checks.isEmpty())
        } finally {
            try { pipe[0].close() } finally { pipe[1].close() }
        }
    }

    @Test fun editedAndNestedTransferReceiptSurviveActualParceling() {
        val context = GrantContext()
        val output = MarkdownEditAndroid.resultEnvelope(edited())
        val parsed = MarkdownEditAndroid.readResult(context, request(), output.resultCode, parcelled(output.intent), resultSha)
        assertEquals(MarkdownEditWire.resultFields(edited()), MarkdownEditWire.resultFields(parsed))
        assertEquals(listOf(GrantContext.Check(resultUri, Process.myPid(), Process.myUid(),
            Intent.FLAG_GRANT_READ_URI_PERMISSION)), context.checks)
        val receiptFields = identity() + mapOf("outcome" to "Error", "code" to "ALREADY_TRANSFERRED",
            "message" to "Transfer acknowledged; cleanup pending.", "transferReceipt" to mapOf(
                "resultSha256" to resultSha, "disposition" to "retained", "cleanup" to "pending"))
        val receipt = MarkdownEditWire.parseResult(request(), receiptFields, 1, null, resultSha)
        val envelope = MarkdownEditAndroid.resultEnvelope(receipt)
        val before = context.checks.size
        val restored = MarkdownEditAndroid.readResult(context, request(), envelope.resultCode, parcelled(envelope.intent), resultSha)
        assertEquals(receiptFields, MarkdownEditWire.resultFields(restored))
        assertEquals(before, context.checks.size)
        val malformed = parcelled(envelope.intent)
        val malformedBody = requireNotNull(malformed.getBundleExtra(MarkdownEditWire.RESULT_EXTRA))
        requireNotNull(malformedBody.getBundle("transferReceipt")).putBundle("cleanup", Bundle())
        rejected { MarkdownEditAndroid.readResult(context, request(), 1, malformed, resultSha) }
    }

    @Test fun clipMustContainOnlyTheSameSingleUri() {
        val context = GrantContext()
        val wrong = requestIntent().apply { clipData = ClipData.newRawUri("wrong", resultUri) }
        rejected { MarkdownEditAndroid.readRequest(context, parcelled(wrong)) }
        rejected { MarkdownEditAndroid.readRequest(context, requestIntent().apply { clipData = null }) }
        val multiple = requestIntent().apply { clipData!!.addItem(ClipData.Item(inputUri)) }
        rejected { MarkdownEditAndroid.readRequest(context, parcelled(multiple)) }
        for (item in listOf(
            ClipData.Item("alternate", null as Intent?, inputUri),
            ClipData.Item("alternate", "<b>alternate</b>", null, inputUri),
            ClipData.Item(null as CharSequence?, Intent(Intent.ACTION_VIEW), inputUri),
        )) {
            val alternative = requestIntent().apply { clipData = ClipData("input", arrayOf(ClipDescription.MIMETYPE_TEXT_URILIST), item) }
            rejected { MarkdownEditAndroid.readRequest(context, parcelled(alternative)) }
        }
        val output = MarkdownEditAndroid.resultEnvelope(edited())
        output.intent.clipData = ClipData.newRawUri("wrong", inputUri)
        rejected { MarkdownEditAndroid.readResult(context, request(), output.resultCode, parcelled(output.intent)) }
        assertTrue(context.checks.isEmpty())
    }

    @Test fun declaredReadDoesNotReplaceHeldReadAndOtherGrantsAreRejected() {
        val context = GrantContext()
        rejected { MarkdownEditAndroid.readRequest(context, requestIntent().apply { flags = 0 }) }
        for (flag in listOf(Intent.FLAG_GRANT_WRITE_URI_PERMISSION, Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
            Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)) {
            rejected { MarkdownEditAndroid.readRequest(context, requestIntent().addFlags(flag)) }
            val output = MarkdownEditAndroid.resultEnvelope(edited())
            output.intent.addFlags(flag)
            rejected { MarkdownEditAndroid.readResult(context, request(), output.resultCode, output.intent) }
        }
        assertTrue(context.checks.isEmpty())
        val denied = GrantContext(false)
        rejected { MarkdownEditAndroid.readRequest(denied, requestIntent()) }
        val output = MarkdownEditAndroid.resultEnvelope(edited())
        rejected { MarkdownEditAndroid.readResult(denied, request(), output.resultCode, output.intent) }
        assertEquals(2, denied.checks.size)
        val cancelled = CancellationException("owned caller cancellation")
        context.failure = cancelled
        assertSame(cancelled, assertThrows(CancellationException::class.java) {
            MarkdownEditAndroid.readRequest(context, requestIntent())
        })
    }

    @Test fun bareCancellationIsInvalidWhileExplicitTerminalOutcomesHaveNoPayload() {
        val context = GrantContext()
        rejected { MarkdownEditAndroid.readResult(context, request(), 0, null) }
        rejected { MarkdownEditAndroid.readResult(context, request(), 0, Intent()) }
        val cancelled = MarkdownEditWire.parseResult(request(), identity() + ("outcome" to "Cancelled"), 0, null)
        val envelope = MarkdownEditAndroid.resultEnvelope(cancelled)
        assertTrue(MarkdownEditAndroid.readResult(context, request(), envelope.resultCode, parcelled(envelope.intent)) is MarkdownEditWire.Cancelled)
        envelope.intent.clipData = ClipData.newRawUri("unexpected", resultUri)
        rejected { MarkdownEditAndroid.readResult(context, request(), 0, envelope.intent) }
        val error = MarkdownEditWire.parseResult(request(), identity() + mapOf("outcome" to "Error",
            "code" to "PUBLICATION_FAILED", "message" to "The draft remains."), 1, null)
        val failure = MarkdownEditAndroid.resultEnvelope(error)
        assertTrue(MarkdownEditAndroid.readResult(context, request(), 1, parcelled(failure.intent)) is MarkdownEditWire.Error)
        failure.intent.data = resultUri
        rejected { MarkdownEditAndroid.readResult(context, request(), 1, failure.intent) }
        assertTrue(context.checks.isEmpty())
    }

    @Test fun directAcknowledgmentUsesItsOwnStrictParcelEnvelope() {
        val expected = edited() as MarkdownEditWire.Edited
        fun parcelledBundle(bundle: Bundle): Bundle = requireNotNull(
            parcelled(Intent().putExtra("ack-fixture", bundle)).getBundleExtra("ack-fixture"))
        for (disposition in MarkdownEditWire.Disposition.entries) {
            val fields = MarkdownEditAndroid.acknowledgmentBundle(expected, disposition)
            val parsed = MarkdownEditAndroid.readAcknowledgment(parcelledBundle(fields), expected)
            assertEquals(expected.identity, parsed.identity)
            assertEquals(expected.resultSha256, parsed.resultSha256)
            assertEquals(disposition, parsed.disposition)
            fields.putString("resultSha256", "c".repeat(64))
            rejected { MarkdownEditAndroid.readAcknowledgment(parcelledBundle(fields), expected) }
        }
        for (cleanup in MarkdownEditWire.Cleanup.entries) {
            val fields = MarkdownEditAndroid.acknowledgmentReplyBundle(cleanup)
            assertEquals(cleanup, MarkdownEditAndroid.readAcknowledgmentReply(parcelledBundle(fields)).cleanup)
            fields.putString("requestId", requestId)
            rejected { MarkdownEditAndroid.readAcknowledgmentReply(parcelledBundle(fields)) }
        }
        rejected { MarkdownEditAndroid.readAcknowledgment(null, expected) }
        rejected { MarkdownEditAndroid.readAcknowledgmentReply(null) }
        val mistyped = MarkdownEditAndroid.acknowledgmentReplyBundle(MarkdownEditWire.Cleanup.PENDING)
        mistyped.putString("acknowledged", "true")
        rejected { MarkdownEditAndroid.readAcknowledgmentReply(parcelledBundle(mistyped)) }
        val nested = MarkdownEditAndroid.acknowledgmentReplyBundle(MarkdownEditWire.Cleanup.PENDING)
        nested.putBundle("cleanup", Bundle().apply { putString("cleanup", "pending") })
        rejected { MarkdownEditAndroid.readAcknowledgmentReply(parcelledBundle(nested)) }
    }

    @Test @SdkSuppress(minSdkVersion = 35)
    fun immutableIntentSenderIsStillAnAlternateClipPayload() {
        if (Build.VERSION.SDK_INT < 35) return
        val context = GrantContext()
        val pending = PendingIntent.getBroadcast(context, 0,
            Intent("app.smallthingz.alldoc.test.MARKDOWN_ENVELOPE.${UUID.randomUUID()}").setPackage(context.packageName),
            PendingIntent.FLAG_IMMUTABLE)
        try {
            val item = ClipData.Item.Builder().setUri(inputUri).setIntentSender(pending.intentSender).build()
            val intent = requestIntent().apply {
                clipData = ClipData("input", arrayOf(ClipDescription.MIMETYPE_TEXT_URILIST), item)
            }
            rejected { MarkdownEditAndroid.readRequest(context, parcelled(intent)) }
            assertTrue(context.checks.isEmpty())
        } finally { pending.cancel() }
    }
}
