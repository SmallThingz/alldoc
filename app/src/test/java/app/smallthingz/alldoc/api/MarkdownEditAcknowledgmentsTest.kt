package app.smallthingz.alldoc.api

import org.junit.Assert.*
import org.junit.Test

/** Direct ContentResolver.call reply shape only; no durability, permission or cleanup proof. */
class MarkdownEditAcknowledgmentsTest {
    @Test fun pendingAndCompleteRoundTripWithoutRetainingCallerMaps() {
        for (cleanup in MarkdownEditWire.Cleanup.entries) {
            val expected: Map<String, Any> = mapOf("acknowledged" to true, "cleanup" to cleanup.wire)
            val outgoing = MarkdownEditAcknowledgments.replyFields(cleanup)
            assertEquals(expected, outgoing)
            val received = outgoing.toMutableMap()
            val parsed = MarkdownEditAcknowledgments.parseReply(received)
            assertEquals(cleanup, parsed.cleanup)
            received["acknowledged"] = false
            received["cleanup"] = "invalid"
            assertEquals(cleanup, parsed.cleanup)
            assertEquals(expected, outgoing)
            assertEquals(expected, MarkdownEditAcknowledgments.replyFields(cleanup))
        }
    }

    @Test fun missingExtraMistypedAndUnacknowledgedRepliesAreRejected() {
        val invalid: List<Map<*, *>?> = listOf(
            null,
            emptyMap<String, Any>(),
            mapOf("acknowledged" to true),
            mapOf("cleanup" to "pending"),
            mapOf("acknowledged" to true, "cleanup" to "pending", "requestId" to "unexpected-echo"),
            mapOf("acknowledged" to false, "cleanup" to "pending"),
            mapOf("acknowledged" to "true", "cleanup" to "pending"),
            mapOf("acknowledged" to 1, "cleanup" to "pending"),
            mapOf("acknowledged" to null, "cleanup" to "pending"),
            mapOf("acknowledged" to true, "cleanup" to null),
            mapOf("acknowledged" to true, "cleanup" to MarkdownEditWire.Cleanup.PENDING),
            mapOf("acknowledged" to true, "cleanup" to false),
            mapOf("acknowledged" to true, "cleanup" to "PENDING"),
            mapOf("acknowledged" to true, "cleanup" to "complete "),
            mapOf("acknowledged" to true, "cleanup" to ""),
            mapOf("acknowledged" to true, "cleanup" to "unknown"),
        )
        for (fields in invalid) {
            assertThrows(MarkdownEditAcknowledgments.InvalidReply::class.java) {
                MarkdownEditAcknowledgments.parseReply(fields)
            }
        }
    }

    @Test fun activityResumeReceiptAndDirectAcknowledgmentAreNotInterchangeable() {
        val request = MarkdownEditWire.parseRequest(mapOf(
            "version" to 1,
            "requestId" to "7d4ab9cd-d9c3-4700-899f-9ce634e5bc02",
            "sourceToken" to "a2ca2ad2-ee44-4d16-a7ef-2ad876e43850",
            "inputSha256" to "a".repeat(64),
            "inputBytes" to 3L, "displayName" to "owned.md", "encoding" to "UTF-8",
            "bom" to false, "newline" to "LF", "maxResultBytes" to 131072L,
        ), "content://dev.zfm.files/shared/edit-handoffs/input")
        val resultSha = "b".repeat(64)
        val resume = MarkdownEditWire.parseResult(request, mapOf(
            "version" to 1, "requestId" to request.identity.requestId,
            "sourceToken" to request.identity.sourceToken, "inputSha256" to request.identity.inputSha256,
            "outcome" to "Error", "code" to "ALREADY_TRANSFERRED", "message" to "Transfer already acknowledged.",
            "transferReceipt" to mapOf("resultSha256" to resultSha, "disposition" to "retained", "cleanup" to "pending"),
        ), MarkdownEditWire.RESULT_ERROR, null, resultSha)
        assertTrue(resume is MarkdownEditWire.Error)
        assertThrows(MarkdownEditAcknowledgments.InvalidReply::class.java) {
            MarkdownEditAcknowledgments.parseReply(MarkdownEditWire.resultFields(resume))
        }
        for (cleanup in MarkdownEditWire.Cleanup.entries) {
            val direct = MarkdownEditAcknowledgments.replyFields(cleanup)
            assertThrows(MarkdownEditWire.InvalidMessage::class.java) {
                MarkdownEditWire.parseResult(request, direct, MarkdownEditWire.RESULT_ERROR, null, resultSha)
            }
        }
    }
}
