package app.smallthingz.alldoc.editing

import app.smallthingz.alldoc.api.MarkdownEditWire as Wire
import app.smallthingz.alldoc.editing.MarkdownEditTransferRecords as Records
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test

/**
 * Private proposal tests. Fault callbacks exercise observable I/O boundaries, not real power loss.
 * Gradle supplies a stable build-owned root; each invocation retains its own exclusive fixtures.
 * There is deliberately no TemporaryFolder, @After hook, deletion, URI grant or Android action.
 */
class MarkdownEditTransferIoTest {
    @Test fun durableInputAndEditedDraftResumeWithoutReopeningTheGrant() {
        val original = MarkdownSourceCodec(true, MarkdownNewline.CRLF).encode("# Original\nline two\n")
        val fixture = fixture("grantless-resume", original)
        var supplierCalls = 0
        var inputClosed = false
        val edited = MarkdownEditTransferIo(fixture.root).open(fixture.binding) {
            supplierCalls++
            object : ByteArrayInputStream(original) {
                override fun close() { inputClosed = true; super.close() }
            }
        }.use { session ->
            assertArrayEquals(original, session.source.bytes)
            assertNull(session.published())
            session.draftStore.checkpoint(session.draft.id, session.draft.revision, "# Edited\nkept locally\n")
        }
        assertEquals(1, supplierCalls)
        assertTrue(inputClosed)
        val before = files(fixture.root)

        MarkdownEditTransferIo(fixture.root).open(fixture.binding) {
            throw AssertionError("A retained request must not reopen its former input grant")
        }.use { resumed ->
            assertEquals(edited.id, resumed.draft.id)
            assertEquals(edited.revision, resumed.draft.revision)
            assertEquals(edited.text, resumed.draft.text)
            assertEquals(MarkdownSourceCodec(true, MarkdownNewline.CRLF), resumed.draft.codec)
            assertArrayEquals(original, resumed.source.bytes)
            assertNull(resumed.published())
        }
        assertEquals(before, files(fixture.root))
        assertArrayEquals(original, fixture.file("input.md").readBytes())
    }

    @Test fun bomlessReturnPublishesAndRecoversLeadingFeffAsContent() {
        val fixture = fixture("bomless-leading-feff", "# Original\n".toByteArray(Charsets.UTF_8))
        val io = MarkdownEditTransferIo(fixture.root)
        val text = "\uFEFF# Edited\n"
        val result = io.open(fixture.binding) { fixture.input.inputStream() }.use { session ->
            val draft = edit(session, text)
            val result = publish(session, draft)
            assertResult(fixture, draft, result)
            assertFalse(result.codec.bom)
            assertArrayEquals(text.toByteArray(Charsets.UTF_8), fixture.file("edited.md").readBytes())
            result
        }
        io.open(fixture.binding) { throw AssertionError("Retained input is already available") }.use { reopened ->
            assertEquals(text, reopened.draft.text)
            assertEquals(Wire.resultFields(result), Wire.resultFields(edited(reopened.published())))
            assertArrayEquals(fixture.input, reopened.source.bytes)
        }
        assertArrayEquals(fixture.input, fixture.file("input.md").readBytes())
    }

    @Test fun overlappingOwnersAreRefusedUntilTheOriginalSessionCloses() {
        val fixture = fixture("overlapping-owner")
        val first = MarkdownEditTransferIo(fixture.root).open(fixture.binding) { fixture.input.inputStream() }
        val supplierCalls = AtomicInteger()
        val failure = AtomicReference<Throwable?>()
        try {
            val contender = Thread {
                try {
                    MarkdownEditTransferIo(fixture.root).open(fixture.binding) {
                        supplierCalls.incrementAndGet()
                        fixture.input.inputStream()
                    }.use { throw AssertionError("A second request owner was admitted") }
                } catch (caught: Throwable) { failure.set(caught) }
            }
            contender.start()
            contender.join()
            assertTrue("Expected a concrete ownership refusal, got ${failure.get()}",
                failure.get() is MarkdownEditTransferIo.RequestBusy)
            assertEquals(0, supplierCalls.get())
            assertNull(first.published())
        } finally { first.close() }
        expectIo("Closed sessions must not retain publication authority") { first.published() }
        MarkdownEditTransferIo(fixture.root).open(fixture.binding) {
            throw AssertionError("Releasing an owner must preserve the retained input")
        }.use { assertEquals(first.draft.id, it.draft.id) }
    }

    @Test fun replayCannotChangeTheBoundCallerSourceOrLimits() {
        val fixture = fixture("binding-replay")
        MarkdownEditTransferIo(fixture.root).open(fixture.binding) { fixture.input.inputStream() }.close()
        val before = files(fixture.root)
        val alternatives = listOf(
            rebound(fixture, caller = Records.Caller(fixture.caller.uid + 1, fixture.caller.packageName)),
            rebound(fixture, caller = Records.Caller(fixture.caller.uid, "fixture.other.caller")),
            rebound(fixture, activity = "fixture.caller.OtherActivity"),
            rebound(fixture, fields = mapOf("sourceToken" to UUID.randomUUID().toString())),
            rebound(fixture, fields = mapOf("inputSha256" to "0".repeat(64))),
            rebound(fixture, fields = mapOf("displayName" to "Another.md")),
            rebound(fixture, fields = mapOf("maxResultBytes" to fixture.binding.request.maxResultBytes - 1)),
            rebound(fixture, uri = "content://fixture.caller/other-input.md"),
        )
        for (alternative in alternatives) {
            expectIo("A request ID must keep its original caller, source and limits") {
                MarkdownEditTransferIo(fixture.root).open(alternative) {
                    throw AssertionError("Binding conflicts must be rejected before opening input")
                }.close()
            }
            assertEquals(before, files(fixture.root))
        }
    }

    @Test fun interruptionAfterPayloadPublicationRetainsTheAcceptedResultForExplicitRecovery() {
        val fixture = fixture("payload-before-record")
        var recordRenameAttempts = 0
        val io = MarkdownEditTransferIo(fixture.root, replace = { stage, target ->
            if (target.name == "result.record") {
                recordRenameAttempts++
                assertTrue(fixture.file("result.record.pending").isFile)
                assertTrue(fixture.file("edited.md").isFile)
                throw IOException("Injected interruption before result-record rename")
            }
            move(stage, target)
        })
        lateinit var acceptedDraft: MarkdownDraft
        io.open(fixture.binding) { fixture.input.inputStream() }.use { session ->
            acceptedDraft = edit(session, "# Accepted Return\n")
            expectIo("Payload publication alone is not a delivered result") { publish(session, acceptedDraft) }
        }
        assertEquals(1, recordRenameAttempts)
        assertFalse(fixture.file("result.record").exists())
        assertArrayEquals(acceptedDraft.codec.encode(acceptedDraft.text), fixture.file("edited.md").readBytes())
        val accepted = fixture.file("result.record.pending").readBytes()
        assertEquals(acceptedDraft.revision, Records.decode(accepted).result.draftRevision)

        MarkdownEditTransferIo(fixture.root).open(fixture.binding) {
            throw AssertionError("Recovery must use the durable input")
        }.use { recovered -> assertResult(fixture, acceptedDraft, edited(recovered.published())) }
        assertArrayEquals(accepted, fixture.file("result.record").readBytes())
        assertArrayEquals(fixture.input, fixture.file("input.md").readBytes())
    }

    @Test fun renameThatCommitsBeforeThrowingStillRequiresObservedBytesAndDirectorySync() {
        val fixture = fixture("rename-then-throw")
        val events = mutableListOf<String>()
        val io = MarkdownEditTransferIo(fixture.root,
            replace = { stage, target ->
                move(stage, target)
                if (target.name == "result.record") {
                    events += "committed-then-threw"
                    throw IOException("Injected lost rename acknowledgment")
                }
            },
            syncDirectory = { directory ->
                sync(directory)
                if (File(directory, "result.record").isFile) events += "committed-directory-synced"
            })
        io.open(fixture.binding) { fixture.input.inputStream() }.use { session ->
            val draft = edit(session, "# One committed result\n")
            val result = publish(session, draft)
            assertResult(fixture, draft, result)
            assertTrue(events.indexOf("committed-then-threw") >= 0)
            assertTrue(events.lastIndexOf("committed-directory-synced") > events.indexOf("committed-then-threw"))
            assertEquals(Wire.resultFields(result), Wire.resultFields(edited(session.published())))
        }
    }

    @Test fun publicationSyncFailuresRequireExplicitRecoveryOfTheExactAcceptedCheckpoint() {
        for (point in listOf("intent-directory", "payload-file", "result-directory", "intent-newer-draft")) {
            val fixture = fixture("sync-$point")
            var armed = false
            var injected = 0
            val io = MarkdownEditTransferIo(fixture.root,
                syncFile = { file, output ->
                    if (armed && point == "payload-file" && file.name == "edited.md.pending") {
                        injected++
                        throw IOException("Injected payload file-sync failure")
                    }
                    output.fd.sync()
                },
                syncDirectory = { directory ->
                    val pending = File(directory, "result.record.pending")
                    val committed = File(directory, "result.record")
                    val intentOnly = pending.isFile && !committed.exists() &&
                        !File(directory, "edited.md").exists() && !File(directory, "edited.md.pending").exists()
                    if (armed && ((point.startsWith("intent-") && intentOnly) ||
                            point == "result-directory" && committed.isFile)) {
                        injected++
                        throw IOException("Injected $point sync failure")
                    }
                    sync(directory)
                })
            lateinit var accepted: MarkdownDraft
            io.open(fixture.binding) { fixture.input.inputStream() }.use { session ->
                accepted = edit(session, "# Accepted checkpoint\n")
                armed = true
                var reply: Wire.Edited? = null
                expectIo("No success may escape a failed durability boundary") { reply = publish(session, accepted) }
                assertNull(reply)
                assertEquals(1, injected)
                if (point.startsWith("intent-")) {
                    assertTrue(fixture.file("result.record.pending").isFile)
                    assertFalse(fixture.file("edited.md").exists())
                    assertFalse(fixture.file("edited.md.pending").exists())
                }
                if (point == "intent-newer-draft")
                    session.draftStore.checkpoint(accepted.id, accepted.revision, "# Later text must not impersonate accepted Return\n")
            }
            if (point == "intent-newer-draft") {
                val retained = files(fixture.root)
                expectIo("Recovery must not substitute a newer checkpoint for accepted Return") {
                    MarkdownEditTransferIo(fixture.root).open(fixture.binding) {
                        throw AssertionError("The durable input must survive this refusal")
                    }.close()
                }
                assertEquals(retained, files(fixture.root))
                assertFalse(fixture.file("result.record").exists())
            } else {
                MarkdownEditTransferIo(fixture.root).open(fixture.binding) {
                    throw AssertionError("Explicit recovery must not reacquire the input grant")
                }.use { session -> assertResult(fixture, accepted, edited(session.published())) }
            }
            assertArrayEquals(fixture.input, fixture.file("input.md").readBytes())
        }
    }

    @Test fun identicalPublicationReplaysButDifferentBytesRevisionDraftOrCodecCannotReplaceIt() {
        val fixture = fixture("result-replay")
        MarkdownEditTransferIo(fixture.root).open(fixture.binding) { fixture.input.inputStream() }.use { session ->
            val draft = edit(session, "# Published once\n")
            val result = publish(session, draft)
            val record = fixture.file("result.record").readBytes()
            val payload = fixture.file("edited.md").readBytes()
            assertEquals(Wire.resultFields(result), Wire.resultFields(publish(session, draft)))
            expectIo("Different bytes cannot reuse a checkpoint") {
                session.publish(draft.id, draft.revision, draft.codec, draft.codec.encode("# Other bytes\n"))
            }
            expectIo("A different revision is not the accepted checkpoint") {
                session.publish(draft.id, draft.revision + 1, draft.codec, payload)
            }
            expectIo("A different draft is not the accepted checkpoint") {
                session.publish(UUID.randomUUID().toString(), draft.revision, draft.codec, payload)
            }
            expectIo("A different codec cannot reinterpret the checkpoint") {
                session.publish(draft.id, draft.revision, draft.codec.copy(bom = !draft.codec.bom), payload)
            }
            val later = session.draftStore.checkpoint(draft.id, draft.revision, "# A legitimate later revision\n")
            expectIo("Even a valid later revision cannot replace an already published result") { publish(session, later) }
            assertEquals(Wire.resultFields(result), Wire.resultFields(edited(session.published())))
            assertArrayEquals(record, fixture.file("result.record").readBytes())
            assertArrayEquals(payload, fixture.file("edited.md").readBytes())
        }
    }

    @Test fun inputHashAndReturnCheckpointLimitsAreEnforcedWithoutPublishingPartialResults() {
        val fixture = fixture("input-and-result-validation", maximum = 16)
        val badInput = fixture.input.copyOf().also { it[2] = 'X'.code.toByte() }
        expectIo("Matching length does not establish the original input hash") {
            MarkdownEditTransferIo(fixture.root).open(fixture.binding) { badInput.inputStream() }.close()
        }
        assertFalse(fixture.file("input.md").exists())
        assertFalse(fixture.file("drafts").exists())

        MarkdownEditTransferIo(fixture.root).open(fixture.binding) { fixture.input.inputStream() }.use { session ->
            val small = edit(session, "# Small\n")
            expectIo("Return must match the committed draft, not arbitrary caller bytes") {
                session.publish(small.id, small.revision, small.codec, small.codec.encode("# Other\n"))
            }
            val large = session.draftStore.checkpoint(small.id, small.revision,
                "# This accepted draft exceeds the caller's sixteen-byte result limit\n")
            expectIo("A valid editor draft may still exceed this request's result limit") { publish(session, large) }
            assertNull(session.published())
            for (name in listOf("result.record", "result.record.pending", "edited.md", "edited.md.pending"))
                assertFalse("Rejected publication must not create $name", fixture.file(name).exists())
            assertEquals(large.text, session.draftStore.load(large.id).text)
        }
        assertArrayEquals(fixture.input, fixture.file("input.md").readBytes())
    }

    @Test fun acknowledgmentSyncFailureReturnsNoSuccessAndResumesAsTransferredWithCleanupPending() {
        val fixture = fixture("ack-sync-failure")
        var armed = false
        var injected = 0
        val io = MarkdownEditTransferIo(fixture.root, syncDirectory = { directory ->
            val file = File(directory, "result.record")
            if (armed && file.isFile && Records.decode(file.readBytes()).state == Records.State.ACKNOWLEDGED) {
                injected++
                throw IOException("Injected acknowledgment directory-sync failure")
            }
            sync(directory)
        })
        lateinit var result: Wire.Edited
        lateinit var acceptedAck: Wire.Acknowledgment
        io.open(fixture.binding) { fixture.input.inputStream() }.use { session ->
            result = publish(session, edit(session, "# Caller retained this\n"))
            acceptedAck = acknowledgment(result, Wire.Disposition.RETAINED)
            armed = true
            var returned: MarkdownEditTransferIo.Acknowledged? = null
            expectIo("A committed but unsynced acknowledgment is not a confirmed reply") {
                returned = session.acknowledge(fixture.caller, acceptedAck)
            }
            assertNull(returned)
            assertEquals(1, injected)
        }
        val payload = fixture.file("edited.md").readBytes()
        val recovered = MarkdownEditTransferIo(fixture.root)
            .acknowledge(fixture.requestId, fixture.caller, acceptedAck)
        assertEquals(Records.State.ACKNOWLEDGED, recovered.record.state)
        assertEquals(Wire.Disposition.RETAINED, recovered.record.disposition)
        MarkdownEditTransferIo(fixture.root).open(fixture.binding) {
            throw AssertionError("Acknowledged requests must still use retained input")
        }.use { assertTransferred(it.published(), result, Wire.Disposition.RETAINED) }
        assertArrayEquals(payload, fixture.file("edited.md").readBytes())
        assertArrayEquals(fixture.input, fixture.file("input.md").readBytes())
    }

    @Test fun acknowledgmentReplayRetainsPayloadAndRejectsOtherCallersHashesOrDispositions() {
        val fixture = fixture("ack-replay")
        val io = MarkdownEditTransferIo(fixture.root)
        val result = io.open(fixture.binding) { fixture.input.inputStream() }.use { session ->
            publish(session, edit(session, "# Retained delivery\n"))
        }
        var blockCalls = 0
        val bytes = io.withPublished(fixture.requestId, fixture.caller) { file, value ->
            blockCalls++
            assertEquals(Wire.resultFields(result), Wire.resultFields(edited(value)))
            file.readBytes()
        }
        assertEquals(1, blockCalls)
        assertEquals(result.resultSha256, MarkdownSourceCodec.hash(bytes))
        val callbackFailure = AssertionError("Injected provider callback failure")
        var observedFailure: AssertionError? = null
        try {
            io.withPublished(fixture.requestId, fixture.caller) { _, _ -> throw callbackFailure }
        } catch (failure: AssertionError) { observedFailure = failure }
        assertSame("The callback failure must propagate unchanged", callbackFailure, observedFailure)
        assertArrayEquals("A failing callback must release its request ownership", bytes,
            io.withPublished(fixture.requestId, fixture.caller) { file, _ -> file.readBytes() })
        val before = files(fixture.root)
        val wrongCaller = Records.Caller(fixture.caller.uid + 1, fixture.caller.packageName)
        expectIo("A different caller cannot read the result") {
            io.withPublished(fixture.requestId, wrongCaller) { _, _ -> throw AssertionError("Foreign caller block ran") }
        }
        val retained = acknowledgment(result, Wire.Disposition.RETAINED)
        expectIo("A different caller cannot acknowledge the result") {
            io.acknowledge(fixture.requestId, wrongCaller, retained)
        }
        val wrongHashResult = Wire.parseResult(fixture.binding.request,
            Wire.resultFields(result) + ("resultSha256" to "0".repeat(64)), Wire.RESULT_OK, result.resultUri) as Wire.Edited
        expectIo("Acknowledgment must identify these exact result bytes") {
            io.acknowledge(fixture.requestId, fixture.caller, acknowledgment(wrongHashResult, Wire.Disposition.RETAINED))
        }
        assertEquals(before, files(fixture.root))

        val first = io.acknowledge(fixture.requestId, fixture.caller, retained)
        val committed = fixture.file("result.record").readBytes()
        val second = io.acknowledge(fixture.requestId, fixture.caller, retained)
        assertArrayEquals(Records.encode(first.record), Records.encode(second.record))
        assertArrayEquals(committed, fixture.file("result.record").readBytes())
        expectIo("A replay cannot change the acknowledged disposition") {
            io.acknowledge(fixture.requestId, fixture.caller, acknowledgment(result, Wire.Disposition.DISCARDED))
        }
        expectIo("An acknowledged result is no longer a readable published transfer") {
            io.withPublished(fixture.requestId, fixture.caller) { _, _ -> throw AssertionError("Acknowledged result block ran") }
        }
        assertArrayEquals(committed, fixture.file("result.record").readBytes())
        assertArrayEquals(bytes, fixture.file("edited.md").readBytes())
        io.open(fixture.binding) { throw AssertionError("No grant is required to observe acknowledged state") }
            .use { assertTransferred(it.published(), result, Wire.Disposition.RETAINED) }
    }

    @Test fun retryAfterDirectoryCreationSyncFailureResyncsItsParentBeforeAcceptingInput() {
        for (level in listOf("root", "request")) {
            val fixture = fixture("directory-$level")
            val parent = if (level == "root") fixture.root.parentFile else fixture.root
            val events = mutableListOf<String>()
            var parentAttempts = 0
            val io = MarkdownEditTransferIo(fixture.root, syncDirectory = { directory ->
                if (directory == parent) {
                    parentAttempts++
                    if (parentAttempts == 1) {
                        events += "parent-sync-failed"
                        throw IOException("Injected $level directory parent-sync failure")
                    }
                    sync(directory)
                    events += "parent-synced"
                } else sync(directory)
            })
            expectIo("An existing directory does not prove its parent was synced") {
                io.open(fixture.binding) {
                    throw AssertionError("Input must not be accepted before parent durability")
                }.close()
            }
            val created = if (level == "root") fixture.root else File(fixture.root, fixture.requestId)
            assertTrue("The injected failure must follow directory creation", created.isDirectory)
            io.open(fixture.binding) {
                events += "input-supplier"
                fixture.input.inputStream()
            }.use { assertNull(it.published()) }
            assertEquals(2, parentAttempts)
            assertTrue(events.indexOf("parent-synced") > events.indexOf("parent-sync-failed"))
            assertTrue(events.indexOf("input-supplier") > events.indexOf("parent-synced"))
            assertArrayEquals(fixture.input, fixture.file("input.md").readBytes())
        }
    }

    @Test fun missingOriginalInputCannotHideRetainedReturnBehindProviderCancellation() {
        for (state in listOf("committed", "staged-record", "orphan-payload", "orphan-pending-payload")) {
            val fixture = fixture("missing-input-$state")
            val io = MarkdownEditTransferIo(fixture.root)
            io.open(fixture.binding) { fixture.input.inputStream() }.use { session ->
                publish(session, edit(session, "# Already accepted Return\n"))
            }
            // Retain every synthetic byte while modeling missing input and interrupted metadata.
            move(fixture.file("input.md"), fixture.file("input.md.test-retained"))
            when (state) {
                "staged-record" -> move(fixture.file("result.record"), fixture.file("result.record.pending"))
                "orphan-payload", "orphan-pending-payload" ->
                    move(fixture.file("result.record"), fixture.file("result.record.test-retained"))
            }
            if (state == "orphan-pending-payload")
                move(fixture.file("edited.md"), fixture.file("edited.md.pending"))
            val before = files(fixture.root)
            var supplierCalls = 0
            expectIo("Missing original input must leave retained Return state unresolved, not cancelled") {
                io.open(fixture.binding) {
                    supplierCalls++
                    throw AssertionError("Provider cancellation must not hide retained Return")
                }.close()
            }
            assertEquals(0, supplierCalls)
            assertEquals(before, files(fixture.root))
            assertArrayEquals(fixture.input, fixture.file("input.md.test-retained").readBytes())
        }
    }

    private class Fixture(val root: File, val input: ByteArray, val binding: Records.Binding) {
        val caller: Records.Caller get() = binding.caller
        val requestId: String get() = binding.request.identity.requestId
        fun file(name: String): File = File(File(root, requestId), name)
    }

    private fun fixture(label: String, input: ByteArray = "# Source\n".toByteArray(),
        maximum: Long = Wire.PROVIDER_MAX_BYTES): Fixture {
        val configured = System.getProperty("markdown.edit.fixtureRoot")
            ?: throw IllegalStateException("Set markdown.edit.fixtureRoot to the build-owned test fixture directory")
        val base = File(configured)
        require(base.isAbsolute) { "Fixture root must be an absolute build-owned directory" }
        Files.createDirectories(base.toPath())
        val ownedRun = Files.createTempDirectory(base.toPath(), "io-$label-").toFile()
        val codec = MarkdownSourceCodec.decode(input).codec
        val request = Wire.parseRequest(mapOf(
            "version" to Wire.VERSION, "requestId" to UUID.randomUUID().toString(),
            "sourceToken" to UUID.randomUUID().toString(), "inputSha256" to MarkdownSourceCodec.hash(input),
            "inputBytes" to input.size.toLong(), "displayName" to "Fixture.md", "maxResultBytes" to maximum,
            "encoding" to "UTF-8", "bom" to codec.bom, "newline" to codec.newline.name,
        ), "content://fixture.caller/input.md")
        val binding = Records.bind(Records.Caller(12001, "fixture.caller"), "fixture.caller.EditActivity", request)
        return Fixture(File(ownedRun, "requests"), input.copyOf(), binding)
    }

    private fun rebound(fixture: Fixture, fields: Map<String, Any> = emptyMap(),
        caller: Records.Caller = fixture.caller, activity: String = fixture.binding.callingActivity,
        uri: String = fixture.binding.request.inputUri): Records.Binding = Records.bind(caller, activity,
        Wire.parseRequest(Wire.requestFields(fixture.binding.request) + fields, uri))

    private fun edit(session: MarkdownEditTransferIo.Session, text: String): MarkdownDraft =
        session.draftStore.checkpoint(session.draft.id, session.draft.revision, text)

    private fun publish(session: MarkdownEditTransferIo.Session, draft: MarkdownDraft): Wire.Edited =
        session.publish(draft.id, draft.revision, draft.codec, draft.codec.encode(draft.text))

    private fun edited(result: Wire.Result?): Wire.Edited {
        assertTrue("Expected a confirmed Edited result, got $result", result is Wire.Edited)
        return result as Wire.Edited
    }

    private fun assertResult(fixture: Fixture, draft: MarkdownDraft, result: Wire.Edited) {
        val bytes = draft.codec.encode(draft.text)
        assertEquals(fixture.binding.request.identity, result.identity)
        assertEquals(draft.revision, result.draftRevision)
        assertEquals(bytes.size.toLong(), result.resultBytes)
        assertEquals(MarkdownSourceCodec.hash(bytes), result.resultSha256)
        assertEquals(fixture.binding.request.codec, result.codec)
        assertArrayEquals(bytes, fixture.file("edited.md").readBytes())
    }

    private fun acknowledgment(result: Wire.Edited, disposition: Wire.Disposition): Wire.Acknowledgment =
        Wire.parseAcknowledgment(Wire.acknowledgmentFields(result, disposition), result)

    private fun assertTransferred(result: Wire.Result?, edited: Wire.Edited, disposition: Wire.Disposition) {
        assertTrue(result is Wire.Error)
        val error = result as Wire.Error
        assertEquals(Wire.ErrorCode.ALREADY_TRANSFERRED, error.code)
        assertEquals(edited.identity, error.identity)
        val receipt = requireNotNull(error.transferReceipt)
        assertEquals(edited.resultSha256, receipt.resultSha256)
        assertEquals(disposition, receipt.disposition)
        assertEquals(Wire.Cleanup.PENDING, receipt.cleanup)
    }

    private fun expectIo(message: String, block: () -> Unit): IOException {
        try { block() } catch (failure: IOException) { return failure }
        throw AssertionError(message)
    }

    private fun files(root: File): Map<String, String> = root.walkTopDown().filter { it.isFile }
        .associate { it.relativeTo(root).invariantSeparatorsPath to MarkdownSourceCodec.hash(it.readBytes()) }

    private fun move(stage: File, target: File) {
        Files.move(stage.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    private fun sync(directory: File) {
        FileChannel.open(directory.toPath(), READ).use { it.force(true) }
    }
}
