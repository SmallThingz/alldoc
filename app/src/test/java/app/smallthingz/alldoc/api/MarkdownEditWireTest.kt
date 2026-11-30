package app.smallthingz.alldoc.api

import org.junit.Assert.*
import org.junit.Test

class MarkdownEditWireTest {
    private val requestId = "7d4ab9cd-d9c3-4700-899f-9ce634e5bc02"
    private val sourceToken = "a2ca2ad2-ee44-4d16-a7ef-2ad876e43850"
    private val otherId = "9fa4eb5b-4243-48d1-b80b-a053999cb8f8"
    private val inputSha = "a".repeat(64)
    private val resultSha = "b".repeat(64)
    private val otherSha = "c".repeat(64)
    private val inputUri = "content://dev.zfm.files/shared/edit-handoffs/$requestId/input"
    private val resultUri = "content://app.smallthingz.alldoc.oacp.results/edit-results/$requestId/edited.md"
    private val callerLimit = 128L * 1024

    private fun requestFields(maximum: Long = callerLimit, inputBytes: Long = 20L): Map<String, Any> = mapOf(
        "version" to 1, "requestId" to requestId, "sourceToken" to sourceToken, "inputSha256" to inputSha,
        "inputBytes" to inputBytes, "displayName" to "Notes.MD", "encoding" to "UTF-8", "bom" to true,
        "newline" to "CRLF", "maxResultBytes" to maximum,
    )
    private fun request(maximum: Long = callerLimit) = MarkdownEditWire.parseRequest(requestFields(maximum), inputUri)
    private fun common(): Map<String, Any> = mapOf("version" to 1, "requestId" to requestId,
        "sourceToken" to sourceToken, "inputSha256" to inputSha)
    private fun editedFields(bytes: Long = 7L): Map<String, Any> = common() + mapOf(
        "outcome" to "Edited", "resultSha256" to resultSha, "resultBytes" to bytes,
        "draftRevision" to 3L, "encoding" to "UTF-8", "bom" to true, "newline" to "CRLF",
    )
    private fun edited() = MarkdownEditWire.parseResult(request(), editedFields(), MarkdownEditWire.RESULT_OK, resultUri) as MarkdownEditWire.Edited
    private fun rejected(block: () -> Unit) { assertThrows(MarkdownEditWire.InvalidMessage::class.java) { block() } }

    @Test fun providerCeilingAndCallerCommitLimitAreSeparate() {
        val provider = MarkdownEditWire.PROVIDER_MAX_BYTES
        assertEquals(524288L, provider)
        val metadata = mapOf(MarkdownEditWire.META_VERSION to 1,
            MarkdownEditWire.META_INPUT_BYTES to provider.toInt(), MarkdownEditWire.META_RESULT_BYTES to provider.toInt())
        assertTrue(MarkdownEditWire.supportsMetadata(metadata))
        assertFalse(MarkdownEditWire.supportsMetadata(null))
        for (key in metadata.keys) {
            assertFalse(MarkdownEditWire.supportsMetadata(metadata - key))
            assertFalse(MarkdownEditWire.supportsMetadata(metadata + (key to metadata.getValue(key).toLong())))
        }
        assertFalse(MarkdownEditWire.supportsMetadata(metadata + (MarkdownEditWire.META_VERSION to 2)))
        assertFalse(MarkdownEditWire.supportsMetadata(metadata + (MarkdownEditWire.META_RESULT_BYTES to callerLimit.toInt())))
        val large = MarkdownEditWire.parseRequest(requestFields(provider, provider), inputUri)
        assertEquals(provider, large.inputBytes)
        assertEquals(provider, large.maxResultBytes)
        assertEquals(provider, (MarkdownEditWire.parseResult(large, editedFields(provider), -1, resultUri) as MarkdownEditWire.Edited).resultBytes)
        assertEquals(callerLimit, request().maxResultBytes)
        assertEquals(callerLimit, (MarkdownEditWire.parseResult(request(), editedFields(callerLimit), -1, resultUri) as MarkdownEditWire.Edited).resultBytes)
        rejected { MarkdownEditWire.parseResult(request(), editedFields(callerLimit + 1), -1, resultUri) }
        rejected { MarkdownEditWire.parseRequest(requestFields(provider, provider + 1), inputUri) }
        rejected { MarkdownEditWire.parseRequest(requestFields(provider + 1), inputUri) }
        rejected { MarkdownEditWire.parseRequest(requestFields(0), inputUri) }
    }

    @Test fun requestRequiresExactTypesVersionIdentityAndSupportedCodec() {
        val fields = requestFields()
        for (key in fields.keys) rejected { MarkdownEditWire.parseRequest(fields - key, inputUri) }
        rejected { MarkdownEditWire.parseRequest(fields + ("unexpected" to true), inputUri) }
        val invalid = listOf(
            "version" to 2, "version" to 1L, "version" to "1",
            "requestId" to requestId.uppercase(), "requestId" to "1-1-1-1-1",
            "sourceToken" to "", "inputSha256" to inputSha.uppercase(), "inputSha256" to "a".repeat(63),
            "inputBytes" to -1L, "inputBytes" to Long.MAX_VALUE, "inputBytes" to 20,
            "inputBytes" to "20", "inputBytes" to true, "inputBytes" to 20.0,
            "inputBytes" to 0L, "inputBytes" to 2L,
            "maxResultBytes" to -1L, "maxResultBytes" to 131072, "maxResultBytes" to Long.MAX_VALUE,
            "maxResultBytes" to 2L,
            "displayName" to "notes.txt", "displayName" to "bad\u0000.md", "encoding" to "UTF-16LE",
            "encoding" to "utf-8", "bom" to 1, "newline" to "CR", "newline" to "MIXED",
        )
        for ((key, value) in invalid) rejected { MarkdownEditWire.parseRequest(fields + (key to value), inputUri) }
        for (uri in listOf("file:///original.md", "content:opaque", "content:///missing-authority", "content://u@dev.zfm.files/input",
            "$inputUri?replacement=1", "$inputUri#fragment", "content://dev.zfm.files/%oops")) {
            rejected { MarkdownEditWire.parseRequest(fields, uri) }
        }
    }

    @Test fun editedResultMatchesTheAdmittedSourceAndCodec() {
        val fields = editedFields()
        for (key in fields.keys) rejected { MarkdownEditWire.parseResult(request(), fields - key, -1, resultUri) }
        val invalid = listOf("version" to 2, "requestId" to otherId, "sourceToken" to otherId,
            "inputSha256" to otherSha, "encoding" to "UTF-16LE", "bom" to false, "newline" to "LF",
            "resultBytes" to -1L, "resultBytes" to Long.MAX_VALUE, "resultBytes" to 7,
            "resultBytes" to 0L, "resultBytes" to 2L,
            "draftRevision" to -1L, "draftRevision" to 3, "resultSha256" to resultSha.uppercase())
        for ((key, value) in invalid) rejected { MarkdownEditWire.parseResult(request(), fields + (key to value), -1, resultUri) }
        for (uri in listOf(null, inputUri, "file:///edited.md", "content://another.app/edit-results/result.md",
            "content://app.smallthingz.alldoc.oacp.results/results/expiring.md",
            "content://app.smallthingz.alldoc.oacp.results/edit-results/$otherId/edited.md",
            "content://app.smallthingz.alldoc.oacp.results/edit-results/$requestId/",
            "content://app.smallthingz.alldoc.oacp.results/edit-results/$requestId/nested/edited.md",
            "content://app.smallthingz.alldoc.oacp.results/edit-results/$requestId/./edited.md",
            "content://app.smallthingz.alldoc.oacp.results/edit-results/$requestId/%65dited.md",
            "content://app.smallthingz.alldoc.oacp.results/edit-results/$requestId/a%2Fedited.md")) {
            rejected { MarkdownEditWire.parseResult(request(), fields, -1, uri) }
        }
        rejected { MarkdownEditWire.parseResult(request(), fields, 0, resultUri) }
        rejected { MarkdownEditWire.parseResult(request(), fields, -1, resultUri, otherSha) }
        val result = MarkdownEditWire.parseResult(request(), fields, -1, resultUri, resultSha) as MarkdownEditWire.Edited
        assertEquals(requestId, result.identity.requestId)
        assertEquals(sourceToken, result.identity.sourceToken)
        assertEquals(inputSha, result.identity.inputSha256)
        assertEquals(resultSha, result.resultSha256)
        assertEquals(fields, MarkdownEditWire.resultFields(result))
    }

    @Test fun emptyAndSingleLineResultsDoNotReinferCrLfOwnership() {
        val emptyInput = MarkdownEditWire.parseRequest(requestFields(inputBytes = 0L) + mapOf("bom" to false, "newline" to "LF"), inputUri)
        assertEquals(0L, emptyInput.inputBytes)
        val noBomCrLf = MarkdownEditWire.parseRequest(requestFields() + ("bom" to false), inputUri)
        val empty = MarkdownEditWire.parseResult(noBomCrLf, editedFields(0) + ("bom" to false), -1, resultUri) as MarkdownEditWire.Edited
        assertEquals(0L, empty.resultBytes)
        assertFalse(empty.codec.bom)
        assertEquals(MarkdownEditWire.Newline.CRLF, empty.codec.newline)
        for (bytes in listOf(3L, 7L)) {
            val result = MarkdownEditWire.parseResult(request(), editedFields(bytes), -1, resultUri) as MarkdownEditWire.Edited
            assertEquals(bytes, result.resultBytes)
            assertTrue(result.codec.bom)
            assertEquals(MarkdownEditWire.Newline.CRLF, result.codec.newline)
        }
        // This tests metadata only; verifying a BOM and actual encoded bytes belongs to the payload adapter.
    }

    @Test fun explicitCancelAndErrorCannotBeConfusedWithLostDelivery() {
        val cancelled = common() + ("outcome" to "Cancelled")
        assertTrue(MarkdownEditWire.parseResult(request(), cancelled, 0, null) is MarkdownEditWire.Cancelled)
        rejected { MarkdownEditWire.parseResult(request(), null, 0, null) }
        rejected { MarkdownEditWire.parseResult(request(), emptyMap<String, Any>(), 0, null) }
        rejected { MarkdownEditWire.parseResult(request(), cancelled, -1, null) }
        rejected { MarkdownEditWire.parseResult(request(), cancelled, 0, resultUri) }
        rejected { MarkdownEditWire.parseResult(request(), cancelled + ("resultSha256" to resultSha), 0, null) }
        rejected { MarkdownEditWire.parseResult(request(), common() + ("outcome" to "Saved"), -1, null) }
        val failure = common() + mapOf("outcome" to "Error", "code" to "PUBLICATION_FAILED", "message" to "Draft is retained.")
        val parsed = MarkdownEditWire.parseResult(request(), failure, 1, null) as MarkdownEditWire.Error
        assertEquals(MarkdownEditWire.ErrorCode.PUBLICATION_FAILED, parsed.code)
        assertNull(parsed.transferReceipt)
        assertEquals(failure, MarkdownEditWire.resultFields(parsed))
        rejected { MarkdownEditWire.parseResult(request(), failure, 0, null) }
        rejected { MarkdownEditWire.parseResult(request(), failure, 1, resultUri) }
        rejected { MarkdownEditWire.parseResult(request(), failure + ("code" to "UNRECOGNIZED"), 1, null) }
        rejected { MarkdownEditWire.parseResult(request(), failure + ("message" to ""), 1, null) }
    }

    @Test fun transferredReceiptRequiresTheCallersKnownResultPins() {
        val receipt = mapOf("resultSha256" to resultSha, "disposition" to "retained", "cleanup" to "pending")
        val fields = common() + mapOf("outcome" to "Error", "code" to "ALREADY_TRANSFERRED",
            "message" to "Transfer already acknowledged.", "transferReceipt" to receipt)
        rejected { MarkdownEditWire.parseResult(request(), fields, 1, null) }
        rejected { MarkdownEditWire.parseResult(request(), fields, 1, null, otherSha) }
        rejected { MarkdownEditWire.parseResult(request(), fields - "transferReceipt", 1, null, resultSha) }
        rejected { MarkdownEditWire.parseResult(request(), fields + ("sourceToken" to otherId), 1, null, resultSha) }
        for ((key, value) in listOf("resultSha256" to otherSha, "disposition" to "saved", "cleanup" to "unknown")) {
            rejected { MarkdownEditWire.parseResult(request(), fields + ("transferReceipt" to (receipt + (key to value))), 1, null, resultSha) }
        }
        val parsed = MarkdownEditWire.parseResult(request(), fields, 1, null, resultSha) as MarkdownEditWire.Error
        val parsedReceipt = checkNotNull(parsed.transferReceipt)
        assertEquals(resultSha, parsedReceipt.resultSha256)
        assertEquals(MarkdownEditWire.Disposition.RETAINED, parsedReceipt.disposition)
        assertEquals(MarkdownEditWire.Cleanup.PENDING, parsedReceipt.cleanup)
        assertEquals(fields, MarkdownEditWire.resultFields(parsed))
    }

    @Test fun acknowledgmentBindsTheExactResultAndDoesNotInventCustody() {
        val edited = edited()
        for (disposition in MarkdownEditWire.Disposition.entries) {
            val fields = MarkdownEditWire.acknowledgmentFields(edited, disposition)
            val parsed = MarkdownEditWire.parseAcknowledgment(fields, edited)
            assertEquals(edited.identity, parsed.identity)
            assertEquals(resultSha, parsed.resultSha256)
            assertEquals(disposition, parsed.disposition)
            for (key in fields.keys) rejected { MarkdownEditWire.parseAcknowledgment(fields - key, edited) }
            for ((key, value) in listOf("requestId" to otherId, "sourceToken" to otherId, "inputSha256" to otherSha,
                "resultSha256" to otherSha, "disposition" to "saved", "version" to 2)) {
                rejected { MarkdownEditWire.parseAcknowledgment(fields + (key to value), edited) }
            }
        }
        // The parser has no storage/permission hooks: accepted intent does not assert durable custody.
    }

    @Test fun parsedValuesDoNotRetainMutableWireMaps() {
        val raw = requestFields().toMutableMap()
        val parsed = MarkdownEditWire.parseRequest(raw, inputUri)
        raw["sourceToken"] = otherId
        raw["maxResultBytes"] = 1L
        assertEquals(sourceToken, parsed.identity.sourceToken)
        assertEquals(callerLimit, parsed.maxResultBytes)
        assertEquals(requestFields(), MarkdownEditWire.requestFields(parsed))
        val output = editedFields().toMutableMap()
        val result = MarkdownEditWire.parseResult(parsed, output, -1, resultUri) as MarkdownEditWire.Edited
        output["resultSha256"] = otherSha
        assertEquals(resultSha, result.resultSha256)
        assertEquals(editedFields(), MarkdownEditWire.resultFields(result))
    }
}
