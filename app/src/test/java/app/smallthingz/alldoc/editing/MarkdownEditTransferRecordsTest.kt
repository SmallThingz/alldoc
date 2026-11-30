package app.smallthingz.alldoc.editing

import app.smallthingz.alldoc.api.MarkdownEditWire as Wire
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

/** Synthetic metadata only. Required owned host fixtures are retained; no app drafts or payloads. */
class MarkdownEditTransferRecordsTest {
    private val caller = MarkdownEditTransferRecords.Caller(42001, "dev.zfm")
    private val activity = "dev.zfm.viewer.ViewerActivity"
    private val draftId = "e9391e53-c49e-407b-a055-beb7e00c6263"

    @Test fun publicationCrashStatesAndBindingRoundTripPreserveCheckpoints() {
        val binding = binding()
        val encodedBinding = MarkdownEditTransferRecords.encodeBinding(binding)
        val restoredBinding = MarkdownEditTransferRecords.decodeBinding(encodedBinding)
        assertArrayEquals(encodedBinding, MarkdownEditTransferRecords.encodeBinding(restoredBinding))
        val record = published(binding)
        MarkdownEditTransferRecords.requireBinding(record, restoredBinding)
        val encoded = MarkdownEditTransferRecords.encode(record)
        assertArrayEquals(encoded, MarkdownEditTransferRecords.encode(MarkdownEditTransferRecords.decode(encoded)))
        val ownedEncoded = encoded.clone()
        val decoded = MarkdownEditTransferRecords.decode(ownedEncoded)
        ownedEncoded[0] = (ownedEncoded[0].toInt() xor 1).toByte()
        assertArrayEquals(encoded, MarkdownEditTransferRecords.encode(decoded))

        assertTrue(recoverFixture("absent", null, null, binding) is MarkdownEditTransferRecords.Recovery.Absent)
        val staged = recoverFixture("publication-staged-before-rename", null, encoded, binding)
        assertTrue(staged is MarkdownEditTransferRecords.Recovery.PublishStaged)
        staged as MarkdownEditTransferRecords.Recovery.PublishStaged
        assertNull(staged.previousSha256)
        assertArrayEquals(encoded, MarkdownEditTransferRecords.encode(staged.record))
        for ((name, stage) in listOf("publication-renamed-before-sync" to null, "publication-duplicate-stage" to encoded)) {
            val recovered = recoverFixture(name, encoded, stage, binding)
            assertTrue(recovered is MarkdownEditTransferRecords.Recovery.SyncCommitted)
            recovered as MarkdownEditTransferRecords.Recovery.SyncCommitted
            assertArrayEquals(encoded, MarkdownEditTransferRecords.encode(recovered.record))
            val reply = MarkdownEditTransferRecords.reply(recovered.record)
            assertTrue(reply is Wire.Edited)
            assertEquals(record.result.resultUri, (reply as Wire.Edited).resultUri)
        }
        assertThrows(MarkdownEditTransferRecords.InvalidRecord::class.java) {
            MarkdownEditTransferRecords.requireBinding(record,
                MarkdownEditTransferRecords.decodeBinding(MarkdownEditTransferRecords.encodeBinding(
                    binding(request(mapOf("maxResultBytes" to 65536L))))))
        }
    }

    @Test fun bothAcknowledgmentDispositionsRecoverWithoutRepublishing() {
        for (disposition in Wire.Disposition.entries) {
            val binding = binding()
            val publication = published(binding)
            val publishedBytes = MarkdownEditTransferRecords.encode(publication)
            val acknowledgment = ack(publication.result, disposition)
            val acknowledged = MarkdownEditTransferRecords.acknowledge(publication, caller, acknowledgment)
            val acknowledgedBytes = MarkdownEditTransferRecords.encode(acknowledged)
            assertEquals(MarkdownEditTransferRecords.State.ACKNOWLEDGED, acknowledged.state)
            assertEquals(disposition, acknowledged.disposition)
            assertEquals(sha(publishedBytes), acknowledged.parentSha256)
            assertArrayEquals(acknowledgedBytes, MarkdownEditTransferRecords.encode(
                MarkdownEditTransferRecords.acknowledge(acknowledged, caller, acknowledgment)))
            val prefix = disposition.wire
            val staged = recoverFixture("$prefix-ack-staged", publishedBytes, acknowledgedBytes, binding)
            assertTrue(staged is MarkdownEditTransferRecords.Recovery.PublishStaged)
            staged as MarkdownEditTransferRecords.Recovery.PublishStaged
            assertEquals(sha(publishedBytes), staged.previousSha256)
            assertArrayEquals(acknowledgedBytes, MarkdownEditTransferRecords.encode(staged.record))
            for ((name, stage) in listOf("renamed-before-sync" to null, "duplicate-stage" to acknowledgedBytes)) {
                val recovered = recoverFixture("$prefix-ack-$name", acknowledgedBytes, stage, binding)
                assertTrue(recovered is MarkdownEditTransferRecords.Recovery.SyncCommitted)
                recovered as MarkdownEditTransferRecords.Recovery.SyncCommitted
                val reply = MarkdownEditTransferRecords.reply(recovered.record)
                assertTrue(reply is Wire.Error)
                reply as Wire.Error
                assertEquals(Wire.ErrorCode.ALREADY_TRANSFERRED, reply.code)
                val receipt = requireNotNull(reply.transferReceipt)
                assertEquals(publication.result.resultSha256, receipt.resultSha256)
                assertEquals(disposition, receipt.disposition)
                assertEquals(Wire.Cleanup.PENDING, receipt.cleanup)
            }
            assertThrows(MarkdownEditTransferRecords.InvalidRecord::class.java) {
                recoverFixture("$prefix-no-republish-after-ack", acknowledgedBytes, publishedBytes, binding)
            }
            assertThrows(MarkdownEditTransferRecords.InvalidRecord::class.java) {
                recoverFixture("$prefix-orphan-ack-stage", null, acknowledgedBytes, binding)
            }
            val other = Wire.Disposition.entries.single { it != disposition }
            assertThrows(MarkdownEditTransferRecords.InvalidRecord::class.java) {
                MarkdownEditTransferRecords.acknowledge(acknowledged, caller, ack(publication.result, other))
            }
        }
    }

    @Test fun incompleteChecksumAndVersionFailuresRetainEveryOwnedFile() {
        val binding = binding()
        val encoded = MarkdownEditTransferRecords.encode(published(binding))
        val badChecksum = encoded.clone().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        val unsupportedVersion = rechecksum(encoded.clone().also { bytes ->
            ByteBuffer.wrap(bytes).putInt(4, 2)
        })
        for ((name, invalid) in listOf("truncated" to encoded.copyOf(encoded.size - 1),
            "checksum" to badChecksum, "version" to unsupportedVersion)) {
            assertThrows(MarkdownEditTransferRecords.InvalidRecord::class.java) {
                recoverFixture("$name-stage-retained", encoded, invalid, binding)
            }
            assertThrows(MarkdownEditTransferRecords.InvalidRecord::class.java) {
                recoverFixture("$name-committed-retained", invalid, encoded, binding)
            }
        }
        val encodedBinding = MarkdownEditTransferRecords.encodeBinding(binding)
        encodedBinding[encodedBinding.lastIndex] = (encodedBinding.last().toInt() xor 1).toByte()
        assertThrows(MarkdownEditTransferRecords.InvalidRecord::class.java) {
            MarkdownEditTransferRecords.decodeBinding(encodedBinding)
        }
        val oversizedField = rechecksum(MarkdownEditTransferRecords.encodeBinding(binding).also { bytes ->
            // Binding header is magic + version + caller UID; package length follows at byte 12.
            ByteBuffer.wrap(bytes).putInt(12, Int.MAX_VALUE)
        })
        assertThrows(MarkdownEditTransferRecords.InvalidRecord::class.java) {
            MarkdownEditTransferRecords.decodeBinding(oversizedField)
        }
    }

    @Test fun callerAndRequestBindingsCannotBeSubstitutedDuringRecovery() {
        val original = binding()
        val record = published(original)
        val encoded = MarkdownEditTransferRecords.encode(record)
        val foreign = listOf(
            "uid" to binding(owner = MarkdownEditTransferRecords.Caller(caller.uid + 1, caller.packageName)),
            "package" to binding(owner = MarkdownEditTransferRecords.Caller(caller.uid, "dev.other")),
            "activity" to binding(className = "dev.zfm.viewer.OtherActivity"),
            "request" to binding(request(mapOf("requestId" to "409b5a5f-03ee-4fc2-b606-432731223c6a"))),
            "source-token" to binding(request(mapOf("sourceToken" to "909e9e15-5ec5-4e9b-8181-69f90d7dc28a"))),
            "input-hash" to binding(request(mapOf("inputSha256" to "c".repeat(64)))),
            "input-size" to binding(request(mapOf("inputBytes" to 4L))),
            "result-limit" to binding(request(mapOf("maxResultBytes" to 65536L))),
            "display-name" to binding(request(mapOf("displayName" to "another.md"))),
            "bom" to binding(request(mapOf("bom" to true))),
            "newline" to binding(request(mapOf("newline" to "CRLF"))),
            "source-uri" to binding(request(inputUri = "content://dev.zfm.files/shared/other-input")),
        )
        for ((name, expected) in foreign) {
            assertThrows(MarkdownEditTransferRecords.InvalidRecord::class.java) {
                recoverFixture("foreign-$name", encoded, null, expected)
            }
        }
        val foreignRequest = request(mapOf("requestId" to "409b5a5f-03ee-4fc2-b606-432731223c6a"))
        assertThrows(MarkdownEditTransferRecords.InvalidRecord::class.java) {
            MarkdownEditTransferRecords.publication(original, draftId, edited(foreignRequest))
        }
        assertThrows(MarkdownEditTransferRecords.InvalidRecord::class.java) {
            MarkdownEditTransferRecords.publication(binding(request(mapOf("maxResultBytes" to 2L))), draftId, record.result)
        }
    }

    @Test fun foreignAcknowledgmentAndChangedPublicationNeverReplaceAnOwnedRecord() {
        val binding = binding()
        val publication = published(binding)
        val encoded = MarkdownEditTransferRecords.encode(publication)
        val retained = ack(publication.result, Wire.Disposition.RETAINED)
        for (otherCaller in listOf(MarkdownEditTransferRecords.Caller(caller.uid + 1, caller.packageName),
            MarkdownEditTransferRecords.Caller(caller.uid, "dev.other"))) {
            assertThrows(MarkdownEditTransferRecords.InvalidRecord::class.java) {
                MarkdownEditTransferRecords.acknowledge(publication, otherCaller, retained)
            }
        }
        for ((name, different) in listOf(
            "result-hash" to edited(request(), hash = "d".repeat(64)),
            "revision" to edited(request(), revision = 8L),
        )) {
            val replacement = MarkdownEditTransferRecords.publication(binding, draftId, different)
            assertThrows(MarkdownEditTransferRecords.InvalidRecord::class.java) {
                recoverFixture("conflicting-$name", encoded, MarkdownEditTransferRecords.encode(replacement), binding)
            }
        }
        val otherDraft = MarkdownEditTransferRecords.publication(binding,
            "0339c112-6ee7-4491-a715-b0145399f27a", publication.result)
        val otherDraftAck = MarkdownEditTransferRecords.acknowledge(otherDraft, caller, retained)
        assertThrows(MarkdownEditTransferRecords.InvalidRecord::class.java) {
            recoverFixture("ack-from-another-draft", encoded, MarkdownEditTransferRecords.encode(otherDraftAck), binding)
        }
        val wrongHash = edited(request(), hash = "d".repeat(64))
        val wrongRequest = edited(request(mapOf("requestId" to "409b5a5f-03ee-4fc2-b606-432731223c6a")))
        for (foreignResult in listOf(wrongHash, wrongRequest)) {
            assertThrows(MarkdownEditTransferRecords.InvalidRecord::class.java) {
                MarkdownEditTransferRecords.acknowledge(publication, caller, ack(foreignResult, Wire.Disposition.RETAINED))
            }
        }
    }

    private fun binding(request: Wire.Request = request(), owner: MarkdownEditTransferRecords.Caller = caller,
        className: String = activity) = MarkdownEditTransferRecords.bind(owner, className, request)

    private fun published(binding: MarkdownEditTransferRecords.Binding) =
        MarkdownEditTransferRecords.publication(binding, draftId, edited(request()))

    private fun request(changes: Map<String, Any> = emptyMap(),
        inputUri: String = "content://dev.zfm.files/shared/edit-handoffs/input"): Wire.Request = Wire.parseRequest(mapOf(
        "version" to 1, "requestId" to "7d4ab9cd-d9c3-4700-899f-9ce634e5bc02",
        "sourceToken" to "a2ca2ad2-ee44-4d16-a7ef-2ad876e43850", "inputSha256" to "a".repeat(64),
        "inputBytes" to 3L, "displayName" to "owned.md", "encoding" to "UTF-8", "bom" to false,
        "newline" to "LF", "maxResultBytes" to 131072L,
    ) + changes, inputUri)

    private fun identity(value: Wire.Identity): Map<String, Any> = mapOf("version" to Wire.VERSION,
        "requestId" to value.requestId, "sourceToken" to value.sourceToken, "inputSha256" to value.inputSha256)

    private fun edited(request: Wire.Request, hash: String = "b".repeat(64), revision: Long = 7L): Wire.Edited =
        Wire.parseResult(request, identity(request.identity) + mapOf("outcome" to "Edited", "resultSha256" to hash,
            "resultBytes" to 3L, "draftRevision" to revision, "encoding" to "UTF-8",
            "bom" to request.codec.bom, "newline" to request.codec.newline.name), Wire.RESULT_OK,
            "content://${Wire.RESULT_AUTHORITY}/edit-results/${request.identity.requestId}/${Wire.RESULT_LEAF}") as Wire.Edited

    private fun ack(result: Wire.Edited, disposition: Wire.Disposition) = Wire.parseAcknowledgment(
        identity(result.identity) + mapOf("resultSha256" to result.resultSha256, "disposition" to disposition.wire), result)

    /** Gradle supplies a stable build-owned root; each invocation retains an exclusive fixture. */
    private fun recoverFixture(name: String, committed: ByteArray?, staged: ByteArray?,
        expected: MarkdownEditTransferRecords.Binding): MarkdownEditTransferRecords.Recovery {
        val property = requireNotNull(System.getProperty("markdown.edit.fixtureRoot")) {
            "Set markdown.edit.fixtureRoot to the build-owned test fixture directory"
        }
        val root = Paths.get(property)
        require(root.isAbsolute) { "Fixture root must be an absolute build-owned directory" }
        Files.createDirectories(root)
        val directory = Files.createTempDirectory(root, "records-$name-")
        val current = directory.resolve("record.committed")
        val pending = directory.resolve("record.staged")
        if (committed != null) Files.write(current, committed, CREATE_NEW, WRITE)
        if (staged != null) Files.write(pending, staged, CREATE_NEW, WRITE)
        try {
            return MarkdownEditTransferRecords.recover(readOwned(current), readOwned(pending), expected)
        } finally {
            assertArrayEquals("Committed fixture was mutated: $name", committed, readOwned(current))
            assertArrayEquals("Staged fixture was mutated: $name", staged, readOwned(pending))
        }
    }

    private fun readOwned(path: Path): ByteArray? = if (Files.exists(path, NOFOLLOW_LINKS)) Files.readAllBytes(path) else null
    private fun rechecksum(bytes: ByteArray): ByteArray {
        val checksum = MessageDigest.getInstance("SHA-256").digest(bytes.copyOf(bytes.size - 32))
        checksum.copyInto(bytes, bytes.size - 32)
        return bytes
    }
    private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
