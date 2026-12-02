package app.smallthingz.alldoc.editing

import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MarkdownDraftStoreTest {
    @get:Rule val temporary = TemporaryFolder(File(".tmp/markdown-draft-store-tests").also {
        Files.createDirectories(it.toPath())
        check(it.isDirectory) { "Markdown draft test storage is not a directory." }
    })

    @Test fun createVerifiesTheCompleteSourceHashBeforeKeepingADraft() {
        val root = temporary.newFolder()
        val store = MarkdownDraftStore(root)
        val input = source("# Original\n")
        rejected { store.create(input.copy(sourceHash = "0".repeat(64))) }
        assertTrue(store.list().isEmpty())

        val draft = store.create(input)
        assertEquals(0L, draft.revision)
        assertEquals("# Original\n", draft.text)
        assertNull(draft.lastCopiedRevision)
        assertEquals(listOf(draft.id), store.list().map { it.id })
        assertEquals(draft.source, MarkdownDraftStore(root).load(draft.id).source)
    }

    @Test fun checkpointDoesNotChangeTheOriginalAndNoOpDoesNotAdvanceRevision() {
        val root = temporary.newFolder()
        val original = temporary.newFile("original.md").apply { writeText("# Source\n") }
        val originalBytes = original.readBytes()
        val store = MarkdownDraftStore(root)
        val draft = store.create(source(originalBytes, sourceUri = original.toURI().toString()))
        val unchanged = store.checkpoint(draft.id, draft.revision, draft.text)
        assertEquals(draft.revision, unchanged.revision)

        val changed = store.checkpoint(draft.id, draft.revision, "# Changed\n")
        assertEquals(draft.revision + 1, changed.revision)
        assertEquals("# Changed\n", MarkdownDraftStore(root).load(draft.id).text)
        assertArrayEquals(originalBytes, original.readBytes())
        assertEquals(changed.revision, store.checkpoint(draft.id, changed.revision, changed.text).revision)
    }

    @Test fun recordedBomAndNewlinePolicyPreserveLeadingContentInDraftAndCopyPin() {
        val editedText = "\uFEFF# Edited\nsecond line\n"
        for (bom in listOf(false, true)) {
            for (newline in MarkdownNewline.values()) {
                val root = temporary.newFolder()
                val codec = MarkdownSourceCodec(bom, newline)
                val input = source(codec.encode("# Original\nsecond line\n"))
                val store = MarkdownDraftStore(root)
                val draft = store.create(input)
                assertEquals(codec, draft.codec)
                val edited = store.checkpoint(draft.id, draft.revision, editedText)
                val reopened = MarkdownDraftStore(root)
                assertEquals(edited, reopened.load(draft.id))
                assertEquals(editedText, reopened.readInspectedDraft(reopened.inspectCommitted().drafts.single()).text)

                val pinned = reopened.beginCopy(draft.id, edited.revision)
                reopened.checkpoint(draft.id, edited.revision, "# Later text\n")
                val retained = MarkdownDraftStore(root).load(draft.id)
                val pin = requireNotNull(retained.attempt)
                val serialized = if (newline == MarkdownNewline.CRLF) editedText.replace("\n", "\r\n") else editedText
                val expected = (if (bom) "\uFEFF" + serialized else serialized).toByteArray(Charsets.UTF_8)
                assertEquals(pinned.requestId, pin.requestId)
                assertEquals(edited.revision, pin.revision)
                assertArrayEquals(expected, pin.bytes)
                assertEquals("# Later text\n", retained.text)
            }
        }
    }

    @Test fun reopeningTheExactSourceResumesItsEditedDraftWithoutReplacingText() {
        val root = temporary.newFolder()
        val store = MarkdownDraftStore(root)
        val input = source("# Original\n").copy(sourceUri = "content://owned-fixture/source.md",
            importUri = "content://owned-fixture/retained.md")
        val draft = store.create(input)
        val edited = store.checkpoint(draft.id, draft.revision, "# Work still in progress\n")
        val attempt = store.beginCopy(draft.id, edited.revision)
        val recreated = MarkdownDraftStore(root)
        val resumed = recreated.create(input.copy(bytes = input.bytes.copyOf()))

        assertEquals(draft.id, resumed.id)
        assertEquals(edited.revision, resumed.revision)
        assertEquals(edited.text, resumed.text)
        assertEquals(edited.source, resumed.source)
        assertEquals(attempt.requestId, resumed.attempt?.requestId)
        assertEquals(listOf(draft.id), recreated.list().map { it.id })
        val distinctSource = recreated.create(input.copy(sourceUri = "content://owned-fixture/other.md"))
        assertNotEquals(draft.id, distinctSource.id)
        assertEquals("# Original\n", distinctSource.text)
    }

    @Test fun verifiedOwnedImportResumesTheUniqueEditedDraftWithoutChangingItsCheckpoint() {
        val root = temporary.newFolder()
        val store = MarkdownDraftStore(root)
        val original = "content://owned-fixture/source.md"
        val retained = "content://owned-fixture/retained.md"
        val input = source("# Original\n").copy(sourceUri = original, importUri = retained)
        val draft = store.create(input)
        val edited = store.checkpoint(draft.id, draft.revision, "# Original\nQAKM731 kept in this draft\n")
        val attempt = store.beginCopy(draft.id, edited.revision)
        val record = File(root, "${draft.id}.draft")
        val before = record.readBytes()
        val recreated = MarkdownDraftStore(root)
        val token = MarkdownOwnedImportAdmission(retained)
        for (admitted in listOf(input.copy(bytes = input.bytes.copyOf(), sourceUri = retained,
                importUri = null, ownedImport = token), input.copy(ownedImport = token))) {
            val resumed = recreated.create(admitted)
            val resumedAttempt = requireNotNull(resumed.attempt)

            assertEquals(draft.id, resumed.id)
            assertEquals(edited.revision, resumed.revision)
            assertEquals(edited.text, resumed.text)
            assertEquals("Recovery must retain both recorded protected locations", edited.source, resumed.source)
            assertEquals(attempt.requestId, resumedAttempt.requestId)
            assertEquals(attempt.revision, resumedAttempt.revision)
            assertEquals(MarkdownCopyState.AWAITING_PICKER, resumedAttempt.state)
            assertArrayEquals(attempt.bytes, resumedAttempt.bytes)
            for (destination in listOf(original, retained)) rejected { recreated.markWriting(attempt.requestId, destination) }
            assertEquals(listOf(draft.id), recreated.list().map { it.id })
            assertArrayEquals("Verified import recovery must not rewrite the checkpoint", before, record.readBytes())
        }
    }

    @Test fun knownOriginalAndUnverifiedCopyDoNotAdoptAnotherOriginBySharedImport() {
        val root = temporary.newFolder()
        val store = MarkdownDraftStore(root)
        val original = "content://owned-fixture/source.md"
        val retained = "content://owned-fixture/retained.md"
        val input = source("# Same bytes\n").copy(sourceUri = original, importUri = retained)
        val draft = store.create(input)
        val edited = store.checkpoint(draft.id, draft.revision, "# Keep the first original's work\n")
        val otherInput = input.copy(sourceUri = "content://owned-fixture/other.md",
            ownedImport = MarkdownOwnedImportAdmission(retained))
        val other = store.create(otherInput)
        val resumedOther = MarkdownDraftStore(root).create(otherInput)
        val explicitOther = store.create(otherInput.copy(ownedImport = null))
        val unverified = store.create(input.copy(sourceUri = retained, importUri = null))

        assertEquals("Known C must not borrow A merely because both use the verified copy", 3,
            setOf(draft.id, other.id, unverified.id).size)
        assertEquals("A later known-origin admission reuses only its exact C/B draft", other.id, resumedOther.id)
        assertEquals("An explicit original C has the same identity as restored known C", other.id, explicitOther.id)
        for (separate in listOf(other, unverified)) {
            assertEquals(0L, separate.revision)
            assertEquals("# Same bytes\n", separate.text)
        }
        assertEquals("content://owned-fixture/other.md", other.source.sourceUri)
        assertEquals(retained, other.source.importUri)
        assertEquals(retained, unverified.source.sourceUri)
        assertNull(unverified.source.importUri)
        assertEquals(edited.text, store.load(draft.id).text)
        assertEquals(edited.revision, store.load(draft.id).revision)
    }

    @Test fun originlessVerifiedImportRejectsAmbiguityWhileKnownOriginKeepsItsExactCheckpoint() {
        val retained = "content://owned-fixture/retained.md"
        val input = source("# Original\n").copy(sourceUri = "content://owned-fixture/source.md", importUri = retained)
        val verified = input.copy(sourceUri = retained, importUri = null,
            ownedImport = MarkdownOwnedImportAdmission(retained))
        for (competing in listOf(input.copy(sourceUri = retained, importUri = null),
                input.copy(sourceUri = "content://owned-fixture/other.md"))) {
            val firstRoot = temporary.newFolder()
            val firstStore = MarkdownDraftStore(firstRoot)
            val first = firstStore.create(input).let {
                firstStore.checkpoint(it.id, it.revision, "# Original\nQAKM731 retained edit\n")
            }
            val secondRoot = temporary.newFolder()
            val second = MarkdownDraftStore(secondRoot).create(competing)
            val thirdRoot = temporary.newFolder()
            val third = MarkdownDraftStore(thirdRoot).create(input.copy(sourceUri = "content://owned-fixture/third.md"))
            val unrelatedRoot = temporary.newFolder()
            val unrelated = MarkdownDraftStore(unrelatedRoot).create(input.copy(name = "Unrelated.md",
                sourceUri = "content://owned-fixture/unrelated.md", importUri = "content://owned-fixture/another-copy.md"))
            val root = temporary.newFolder()
            // Valid independent stores model legacy duplicates; neither revision nor exact-tuple priority may choose one.
            val checkpoints = listOf(firstRoot to first, secondRoot to second, thirdRoot to third,
                unrelatedRoot to unrelated).associate { (from, draft) ->
                val file = File(root, "${draft.id}.draft")
                val bytes = File(from, file.name).readBytes()
                file.writeBytes(bytes)
                file to bytes
            }
            val recreated = MarkdownDraftStore(root)
            val failure = assertThrows(MarkdownDraftChoiceRequired::class.java) { recreated.create(verified) }
            assertTrue(failure.message.orEmpty().contains("More than one draft matches this source"))
            assertEquals(setOf(first.id, second.id, third.id), failure.matchingDrafts.map { it.id }.toSet())
            assertEquals(first.revision, failure.matchingDrafts.single { it.id == first.id }.revision)
            assertEquals(first.source, failure.matchingDrafts.single { it.id == first.id }.source)
            checkpoints.forEach { (file, bytes) -> assertArrayEquals(file.name, bytes, file.readBytes()) }
            val known = recreated.create(input.copy(ownedImport = MarkdownOwnedImportAdmission(retained)))
            assertEquals("An authoritative A must select only its exact A/B checkpoint", first.id, known.id)
            assertEquals(first.text, known.text)
            assertEquals(first.revision, known.revision)
            assertEquals(setOf(first.id, second.id, third.id, unrelated.id), recreated.list().map { it.id }.toSet())
            assertEquals(first.text, recreated.load(first.id).text)
            assertEquals(second.text, recreated.load(second.id).text)
            assertEquals(first.revision, recreated.load(first.id).revision)
            assertEquals(second.revision, recreated.load(second.id).revision)
            checkpoints.forEach { (file, bytes) -> assertArrayEquals(file.name, bytes, file.readBytes()) }
        }
    }

    @Test fun ownedImportAdmissionRejectsAMismatchedSourceTupleBeforeChangingDrafts() {
        val root = temporary.newFolder()
        val store = MarkdownDraftStore(root)
        val original = "content://owned-fixture/source.md"
        val retained = "content://owned-fixture/retained.md"
        val input = source("# Original\n").copy(sourceUri = original, importUri = retained)
        val draft = store.create(input)
        val record = File(root, "${draft.id}.draft")
        val before = record.readBytes()
        val token = MarkdownOwnedImportAdmission(retained)

        for (invalid in listOf(input.copy(sourceUri = "content://owned-fixture/other.md",
                importUri = "content://owned-fixture/unrelated.md", ownedImport = token),
                input.copy(sourceUri = retained, importUri = original, ownedImport = token),
                input.copy(sourceUri = null, importUri = retained, ownedImport = token),
                input.copy(sourceUri = "", importUri = null, ownedImport = MarkdownOwnedImportAdmission("")))) {
            rejected { store.create(invalid) }
            assertEquals(listOf(draft.id), store.list().map { it.id })
            assertArrayEquals("Rejected provenance must not alter the checkpoint", before, record.readBytes())
        }
    }

    @Test fun staleRevisionCannotReplaceANewerCheckpointOrStartItsCopy() {
        val store = MarkdownDraftStore(temporary.newFolder())
        val first = store.create(source("first"))
        val changed = store.checkpoint(first.id, first.revision, "second")

        rejected { store.checkpoint(first.id, first.revision, "stale replacement") }
        rejected { store.beginCopy(first.id, first.revision) }
        assertEquals(changed.revision, store.load(first.id).revision)
        assertEquals("second", store.load(first.id).text)
        assertNull(store.pendingCopy())
    }

    @Test fun pickerPinSurvivesLaterEditsAndStoreRecreationWithExactEncodedBytes() {
        val root = temporary.newFolder()
        val store = MarkdownDraftStore(root, sessionToken = "before-picker-recreation")
        val bytes = byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) + "# Source\r\n".toByteArray()
        val draft = store.create(source(bytes))
        val checkpoint = store.checkpoint(draft.id, draft.revision, "# Pinned\n\n```mermaid\ngraph TD\n  A --> B\n```\n")
        val attempt = store.beginCopy(draft.id, checkpoint.revision)
        val pinnedBytes = checkpoint.codec.encode(checkpoint.text)
        attempt.bytes.fill(0)
        assertArrayEquals("A caller must not be able to mutate the retained copy pin", pinnedBytes, attempt.bytes)
        val newer = store.checkpoint(draft.id, checkpoint.revision, "# Continued editing\n")
        val recreated = MarkdownDraftStore(root, sessionToken = "after-picker-recreation")
        val pending = requireNotNull(recreated.pendingCopy())

        assertEquals(attempt.requestId, pending.requestId)
        assertEquals(draft.id, pending.draftId)
        assertEquals(checkpoint.revision, pending.revision)
        assertEquals(attempt.name, pending.name)
        assertEquals(MarkdownCopyState.AWAITING_PICKER, pending.state)
        assertEquals(hash(pinnedBytes), pending.hash)
        assertArrayEquals(pinnedBytes, pending.bytes)
        assertEquals(newer.revision, recreated.load(draft.id).revision)
        assertEquals(newer.text, recreated.load(draft.id).text)
    }

    @Test fun onlyOneCopyCanOwnThePickerAcrossDrafts() {
        val store = MarkdownDraftStore(temporary.newFolder())
        val first = store.create(source("first"))
        val second = store.create(source("second", "second.md"))
        val pending = store.beginCopy(first.id, first.revision)

        rejected { store.beginCopy(first.id, first.revision) }
        rejected { store.beginCopy(second.id, second.revision) }
        assertEquals(pending.requestId, requireNotNull(store.pendingCopy()).requestId)
        store.cancelPicker(pending.requestId)
        val next = store.beginCopy(second.id, second.revision)
        assertEquals(second.id, next.draftId)
        rejected { store.markWriting(pending.requestId, "content://owned-fixture/stale-picker.md") }
        assertEquals(next.requestId, requireNotNull(store.pendingCopy()).requestId)
    }

    @Test fun saveCopyRefusesOriginalAndRetainedImportDestinations() {
        val store = MarkdownDraftStore(temporary.newFolder())
        val original = "content://owned-fixture/original.md"
        val imported = "content://owned-fixture/retained.md"
        val draft = store.create(source("preserve both sources").copy(sourceUri = original, importUri = imported))
        val attempt = store.beginCopy(draft.id, draft.revision)

        for (destination in listOf(original, imported, "")) {
            rejected { store.markWriting(attempt.requestId, destination) }
            val pending = requireNotNull(store.pendingCopy())
            assertEquals(attempt.requestId, pending.requestId)
            assertEquals(MarkdownCopyState.AWAITING_PICKER, pending.state)
            assertNull(pending.destination)
        }
        assertNull(store.load(draft.id).lastCopiedRevision)
    }

    @Test fun completedCopyRecordsItsPinnedRevisionWhileNewerTextRemainsUnsaved() {
        val store = MarkdownDraftStore(temporary.newFolder())
        val draft = store.create(source("original"))
        val pinned = store.checkpoint(draft.id, draft.revision, "copy these bytes")
        val attempt = store.beginCopy(draft.id, pinned.revision)
        val changed = store.checkpoint(draft.id, pinned.revision, "newer unsaved text")
        val writing = store.markWriting(attempt.requestId, "content://owned-fixture/copy.md")
        assertEquals(MarkdownCopyState.WRITING, writing.state)
        assertArrayEquals("copy these bytes".toByteArray(), writing.bytes)

        val completed = store.finishCopy(attempt.requestId, MarkdownCopyState.COMPLETED)
        assertEquals(pinned.revision, completed.lastCopiedRevision)
        assertEquals(changed.revision, completed.revision)
        assertEquals(changed.text, completed.text)
        assertEquals(MarkdownCopyState.COMPLETED, completed.attempt?.state)
        assertNull(store.pendingCopy())
    }

    @Test fun cancellingThePickerKeepsTheCheckpointWithoutClaimingACopy() {
        val store = MarkdownDraftStore(temporary.newFolder())
        val draft = store.create(source("kept locally"))
        val attempt = store.beginCopy(draft.id, draft.revision)
        val cancelled = store.cancelPicker(attempt.requestId)

        assertEquals(draft.text, cancelled.text)
        assertEquals(draft.revision, cancelled.revision)
        assertNull(cancelled.lastCopiedRevision)
        assertEquals(MarkdownCopyState.CANCELLED, cancelled.attempt?.state)
        assertNull(cancelled.attempt?.destination)
        assertNull(store.pendingCopy())
    }

    @Test fun uncertainPickerLaunchKeepsItsExactPendingTokenAndPinnedBytes() {
        val root = temporary.newFolder()
        val store = MarkdownDraftStore(root, sessionToken = "before-picker")
        val draft = store.create(source("pending picker source"))
        val attempt = store.beginCopy(draft.id, draft.revision)
        store.markPickerUncertain(attempt.requestId, "The picker launch result is not known")

        val recreated = MarkdownDraftStore(root, sessionToken = "after-picker")
        val pending = requireNotNull(recreated.pendingCopy())
        assertEquals(attempt.requestId, pending.requestId)
        assertEquals(attempt.revision, pending.revision)
        assertEquals(MarkdownCopyState.AWAITING_PICKER, pending.state)
        assertEquals("The picker launch result is not known", pending.message)
        assertArrayEquals(attempt.bytes, pending.bytes)
        assertNull(pending.destination)
        assertNull(recreated.load(draft.id).lastCopiedRevision)
        rejected { recreated.beginCopy(draft.id, draft.revision) }
    }

    @Test fun failedOutputRetainsTheDraftAndReportsFailureWithoutMarkingItCopied() {
        val store = MarkdownDraftStore(temporary.newFolder())
        val draft = store.create(source("recoverable draft"))
        val attempt = store.beginCopy(draft.id, draft.revision)
        val destination = "content://owned-fixture/partial.md"
        store.markWriting(attempt.requestId, destination)
        val failed = store.finishCopy(attempt.requestId, MarkdownCopyState.FAILED, "Fixture output failed")

        assertEquals(draft.text, failed.text)
        assertNull(failed.lastCopiedRevision)
        assertEquals(MarkdownCopyState.FAILED, failed.attempt?.state)
        assertEquals(destination, failed.attempt?.destination)
        assertEquals("Fixture output failed", failed.attempt?.message)
        assertNull(store.pendingCopy())
    }

    @Test fun sameProcessRecreationPreservesTheLiveWriterButNewProcessMarksItUnknown() {
        val root = temporary.newFolder()
        val first = MarkdownDraftStore(root, sessionToken = "first-process")
        val draft = first.create(source("pinned source"))
        val attempt = first.beginCopy(draft.id, draft.revision)
        val destination = "content://owned-fixture/uncertain.md"
        first.markWriting(attempt.requestId, destination)

        val sameProcess = MarkdownDraftStore(root, sessionToken = "first-process")
        assertEquals(MarkdownCopyState.WRITING, sameProcess.load(draft.id).attempt?.state)
        assertEquals(attempt.requestId, requireNotNull(sameProcess.pendingCopy()).requestId)

        val newProcess = MarkdownDraftStore(root, sessionToken = "next-process")
        val recovered = newProcess.load(draft.id)
        assertEquals(MarkdownCopyState.UNKNOWN, recovered.attempt?.state)
        assertEquals(attempt.requestId, recovered.attempt?.requestId)
        assertEquals(destination, recovered.attempt?.destination)
        assertArrayEquals(attempt.bytes, requireNotNull(recovered.attempt).bytes)
        assertEquals(draft.text, recovered.text)
        assertNull(recovered.lastCopiedRevision)
        assertEquals(attempt.requestId, requireNotNull(newProcess.pendingCopy()).requestId)
        assertEquals(MarkdownCopyState.UNKNOWN,
            MarkdownDraftStore(root, sessionToken = "later-process").load(draft.id).attempt?.state)
        rejected { newProcess.beginCopy(draft.id, recovered.revision) }
        rejected { newProcess.finishCopy(attempt.requestId, MarkdownCopyState.COMPLETED) }

        val acknowledged = newProcess.acknowledgeUncertain(attempt.requestId)
        assertTrue(requireNotNull(acknowledged.attempt).uncertaintyAcknowledged)
        assertEquals(MarkdownCopyState.UNKNOWN, acknowledged.attempt?.state)
        assertNull(acknowledged.lastCopiedRevision)
        assertNull(newProcess.pendingCopy())
        val next = newProcess.beginCopy(draft.id, recovered.revision)
        assertNotEquals(attempt.requestId, next.requestId)
        val receipt = requireNotNull(newProcess.load(draft.id).lastUncertainCopy)
        assertEquals(attempt.requestId, receipt.requestId)
        assertEquals(attempt.revision, receipt.revision)
        assertEquals(attempt.name, receipt.name)
        assertEquals(attempt.hash, receipt.hash)
        assertEquals(destination, receipt.destination)
        assertEquals(recovered.attempt?.message, receipt.message)
        assertEquals(MarkdownCopyState.UNKNOWN, receipt.state)
        assertTrue(receipt.uncertaintyAcknowledged)
        assertEquals(receipt, newProcess.list().single().lastUncertainCopy)
    }

    @Test fun onlyTheExactEndedWriterBecomesUnknownWithinTheSameProcess() {
        val root = temporary.newFolder()
        val store = MarkdownDraftStore(root)
        val draft = store.create(source("same process source"))
        val attempt = store.beginCopy(draft.id, draft.revision)
        store.markWriting(attempt.requestId, "content://owned-fixture/first.md")
        store.abandonWriter("unrelated-worker-token")
        assertEquals(MarkdownCopyState.WRITING, MarkdownDraftStore(root).load(draft.id).attempt?.state)

        store.abandonWriter(attempt.requestId)
        assertEquals(MarkdownCopyState.UNKNOWN, requireNotNull(store.pendingCopy()).state)
        assertEquals(attempt.requestId, MarkdownDraftStore(root).load(draft.id).attempt?.requestId)
        assertNull(store.load(draft.id).lastCopiedRevision)
        store.acknowledgeUncertain(attempt.requestId)
        val next = store.beginCopy(draft.id, draft.revision)
        store.markWriting(next.requestId, "content://owned-fixture/second.md")
        store.abandonWriter(attempt.requestId)
        val stillWriting = requireNotNull(MarkdownDraftStore(root).pendingCopy())
        assertEquals(next.requestId, stillWriting.requestId)
        assertEquals(MarkdownCopyState.WRITING, stillWriting.state)
    }

    @Test fun failureBeforeAtomicReplacementPreservesThePriorCheckpointBytes() {
        val root = temporary.newFolder()
        var failReplacement = false
        var replacements = 0
        val store = MarkdownDraftStore(root, replace = { pending, target ->
            replacements++
            if (failReplacement) throw IOException("Fixture failure before replacement")
            Files.move(pending.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        })
        val draft = store.create(source("prior complete text"))
        val committed = requireNotNull(root.listFiles()).single { it.extension == "draft" }
        val priorBytes = committed.readBytes()
        val before = replacements
        failReplacement = true

        assertThrows(MarkdownDraftStore.CheckpointNotPublishedException::class.java) {
            store.checkpoint(draft.id, draft.revision, "not committed")
        }
        assertEquals("A failed commit must not be retried implicitly", before + 1, replacements)
        assertFalse(File(root, "${draft.id}.pending").exists())
        assertArrayEquals(priorBytes, committed.readBytes())
        val retained = MarkdownDraftStore(root).load(draft.id)
        assertEquals(draft.revision, retained.revision)
        assertEquals(draft.text, retained.text)
    }

    @Test fun deliveredAtomicReplacementIsReconciledWhenItsCallbackThrowsAfterTheMove() {
        val root = temporary.newFolder()
        var loseReceipt = false
        var replacements = 0
        val store = MarkdownDraftStore(root, replace = { pending, target ->
            replacements++
            Files.move(pending.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            if (loseReceipt) throw IOException("Fixture lost replacement receipt")
        })
        val draft = store.create(source("before"))
        val before = replacements
        loseReceipt = true

        val changed = store.checkpoint(draft.id, draft.revision, "committed despite lost receipt")
        assertEquals("Reconciliation must not replay a delivered replacement", before + 1, replacements)
        assertEquals(draft.revision + 1, changed.revision)
        assertEquals("committed despite lost receipt", changed.text)
        val reopened = MarkdownDraftStore(root).load(draft.id)
        assertEquals(changed.revision, reopened.revision)
        assertEquals(changed.text, reopened.text)
    }

    @Test fun failedDirectorySyncBlocksDurabilityClaimsAcrossInstancesWithoutReplayingReplacement() {
        val root = temporary.newFolder()
        var failSync = false
        var replacements = 0
        val replace: (File, File) -> Unit = { pending, target ->
            replacements++
            Files.move(pending.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        }
        val sync: (File) -> Unit = { directory ->
            if (failSync) throw IOException("Fixture directory sync failure")
            FileChannel.open(directory.toPath(), READ).use { it.force(true) }
        }
        val store = MarkdownDraftStore(root, replace = replace, syncDirectory = sync)
        val draft = store.create(source("before publication"))
        val before = replacements
        failSync = true

        assertThrows(IOException::class.java) {
            store.checkpoint(draft.id, draft.revision, "published but not yet confirmed durable")
        }
        assertEquals(before + 1, replacements)
        val committed = requireNotNull(root.listFiles()).single { it.extension == "draft" }
        val publishedBytes = committed.readBytes()
        assertThrows(IOException::class.java) { store.load(draft.id) }
        assertThrows(IOException::class.java) {
            store.checkpoint(draft.id, draft.revision + 1, "published but not yet confirmed durable")
        }
        val recreated = MarkdownDraftStore(root, replace = replace, syncDirectory = sync)
        assertThrows(IOException::class.java) { recreated.load(draft.id) }
        assertEquals("A sync failure must not cause another replacement", before + 1, replacements)
        assertArrayEquals(publishedBytes, committed.readBytes())

        failSync = false
        val durable = recreated.load(draft.id)
        assertEquals(draft.revision + 1, durable.revision)
        assertEquals("published but not yet confirmed durable", durable.text)
        assertEquals(durable.revision, store.checkpoint(draft.id, durable.revision, durable.text).revision)
        assertEquals("Successful sync acknowledges the published bytes without replay", before + 1, replacements)
        assertArrayEquals(publishedBytes, committed.readBytes())
    }

    @Test fun uncertainReplacementPreservesBothObservedAndPendingBytesForRecovery() {
        val root = temporary.newFolder()
        var uncertain = false
        var replacements = 0
        val observedBytes = "Fixture publication outcome differs from both checkpoints".toByteArray()
        val store = MarkdownDraftStore(root, replace = { pending, target ->
            replacements++
            if (uncertain) {
                target.writeBytes(observedBytes)
                throw IOException("Fixture uncertain replacement outcome")
            }
            Files.move(pending.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        })
        val draft = store.create(source("original checkpoint"))
        val committed = requireNotNull(root.listFiles()).single { it.extension == "draft" }
        val priorBytes = committed.readBytes()
        uncertain = true
        rejected { store.checkpoint(draft.id, draft.revision, "pending replacement") }

        val observed = requireNotNull(root.listFiles()).single { it.extension == "draft" }
        val pending = requireNotNull(root.listFiles()).single { it.extension == "pending" }
        val pendingBytes = pending.readBytes()
        assertArrayEquals(observedBytes, observed.readBytes())
        assertTrue(pendingBytes.isNotEmpty())
        var recoveryReplacements = 0
        val recovery = MarkdownDraftStore(root, replace = { _, _ -> recoveryReplacements++ })
        rejected { recovery.load(draft.id) }
        assertEquals("Conflicting observed bytes must not trigger another replacement", 0, recoveryReplacements)
        assertArrayEquals(observedBytes, observed.readBytes())
        assertArrayEquals(pendingBytes, pending.readBytes())
        rejected { store.load(draft.id) }

        observed.writeBytes(priorBytes)
        uncertain = false
        val beforeRecovery = replacements
        val recovered = store.load(draft.id)
        assertEquals("The original store must reconcile its retained pending checkpoint", beforeRecovery + 1, replacements)
        assertEquals(draft.revision + 1, recovered.revision)
        assertEquals("pending replacement", recovered.text)
        assertFalse(pending.exists())
        assertArrayEquals(pendingBytes, observed.readBytes())
    }

    @Test fun oversizedOrCorruptCheckpointsAreRefusedWithoutChangingTheirFiles() {
        for (oversized in listOf(false, true)) {
            val root = temporary.newFolder()
            val store = MarkdownDraftStore(root)
            val draft = store.create(source("retained draft"))
            val file = requireNotNull(root.listFiles()).single { it.extension == "draft" }
            val damaged = if (oversized) ByteArray(3 * 1024 * 1024) { 'x'.code.toByte() }
                else file.readBytes().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
            file.writeBytes(damaged)

            assertThrows(IOException::class.java) { MarkdownDraftStore(root).load(draft.id) }
            assertArrayEquals(damaged, file.readBytes())
        }
    }

    @Test fun oversizedSourceAndMetadataCannotReplaceAnExistingDraft() {
        val root = temporary.newFolder()
        val store = MarkdownDraftStore(root)
        val original = store.create(source("keep this draft"))
        val file = requireNotNull(root.listFiles()).single { it.extension == "draft" }
        val retained = file.readBytes()
        rejected { store.create(source(ByteArray(MarkdownSourceCodec.TEXT_LIMIT + 1) { 'x'.code.toByte() })) }
        rejected { store.create(source("small source", "x".repeat(65_536))) }
        rejected { store.create(source("small source", "é".repeat(32_768))) }

        assertEquals(listOf(original.id), store.list().map { it.id })
        assertEquals(original.text, store.load(original.id).text)
        assertArrayEquals(retained, file.readBytes())
    }

    @Test fun committedInspectionKeepsHealthyDraftsVisibleWhileStrictRecoveryStillRefusesCorruption() {
        val root = temporary.newFolder()
        val original = temporary.newFile("inspection-original.md").apply { writeText("# Original source\n") }
        val originalBytes = original.readBytes()
        val store = MarkdownDraftStore(root)
        val healthy = store.create(source(originalBytes, "healthy.md", original.toURI().toString()))
        val broken = store.create(source("damaged checkpoint", "broken.md"))
        val healthyFile = File(root, "${healthy.id}.draft")
        val brokenFile = File(root, "${broken.id}.draft")
        val healthyBytes = healthyFile.readBytes()
        val corruptBytes = brokenFile.readBytes().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        brokenFile.writeBytes(corruptBytes)

        val restarted = MarkdownDraftStore(root)
        val inspection = restarted.inspectCommitted()
        val pin = inspection.drafts.single()
        assertEquals(healthy.id, pin.id)
        assertEquals(healthy.source, pin.source)
        assertEquals(healthy.revision, pin.revision)
        assertEquals(hash(healthyBytes), pin.recordSha256)
        assertTrue(inspection.issues.any { it.entryName == brokenFile.name && it.draftId == broken.id &&
            it.kind == MarkdownDraftInspectionIssueKind.INVALID && it.message.isNotBlank() })
        val readOnly = restarted.readInspectedDraft(pin)
        assertEquals(pin, readOnly.pin)
        assertEquals(healthy.codec, readOnly.codec)
        assertEquals(healthy.text, readOnly.text)

        assertThrows(IOException::class.java) { restarted.list() }
        assertThrows(IOException::class.java) { restarted.load(healthy.id) }
        assertThrows(IOException::class.java) { restarted.checkpoint(healthy.id, healthy.revision, "must not be accepted") }
        assertThrows(IOException::class.java) { restarted.create(source("must not create another draft", "new.md")) }
        assertThrows(IOException::class.java) { restarted.beginCopy(healthy.id, healthy.revision) }
        assertThrows(IOException::class.java) { restarted.pendingCopy() }
        assertEquals(setOf(healthyFile.name, brokenFile.name), requireNotNull(root.listFiles()).map { it.name }.toSet())
        assertArrayEquals(healthyBytes, healthyFile.readBytes())
        assertArrayEquals(corruptBytes, brokenFile.readBytes())
        assertArrayEquals(originalBytes, original.readBytes())
    }

    @Test fun inspectionExcludesBothDuplicateAndConflictingPendingCheckpointsWithoutRecoveringThem() {
        val root = temporary.newFolder()
        val store = MarkdownDraftStore(root)
        val duplicate = store.create(source("duplicate checkpoint", "duplicate.md"))
        val conflict = store.create(source("initial checkpoint", "conflict.md"))
        val duplicateFile = File(root, "${duplicate.id}.draft")
        val conflictFile = File(root, "${conflict.id}.draft")
        val duplicateBytes = duplicateFile.readBytes()
        val initialBytes = conflictFile.readBytes()
        val first = store.checkpoint(conflict.id, conflict.revision, "intermediate checkpoint")
        store.checkpoint(conflict.id, first.revision, "pending checkpoint with a different parent")
        val conflictingBytes = conflictFile.readBytes()
        conflictFile.writeBytes(initialBytes)
        val duplicatePending = File(root, "${duplicate.id}.pending").apply { writeBytes(duplicateBytes) }
        val conflictPending = File(root, "${conflict.id}.pending").apply { writeBytes(conflictingBytes) }

        val inspection = MarkdownDraftStore(root).inspectCommitted()
        assertTrue(inspection.drafts.isEmpty())
        for (id in listOf(duplicate.id, conflict.id)) {
            assertTrue(inspection.issues.any { it.draftId == id && it.entryName == "$id.pending" &&
                it.kind == MarkdownDraftInspectionIssueKind.PENDING && it.message.isNotBlank() })
        }
        assertArrayEquals(duplicateBytes, duplicateFile.readBytes())
        assertArrayEquals(initialBytes, conflictFile.readBytes())
        assertArrayEquals(duplicateBytes, duplicatePending.readBytes())
        assertArrayEquals(conflictingBytes, conflictPending.readBytes())
    }

    @Test fun inspectionEnumerationFailureDoesNotCreateMissingStorageOrReplaceANonDirectory() {
        val missing = File(temporary.root, "absent-draft-storage")
        assertFalse(missing.exists())
        assertThrows(IOException::class.java) { MarkdownDraftStore(missing).inspectCommitted() }
        assertFalse("Reading an absent catalog must not initialize storage", missing.exists())

        val file = temporary.newFile("not-a-draft-directory").apply { writeText("preserve this ordinary file") }
        val retained = file.readBytes()
        assertThrows(IOException::class.java) { MarkdownDraftStore(file).inspectCommitted() }
        assertTrue(file.isFile)
        assertArrayEquals(retained, file.readBytes())

        val root = temporary.newFolder()
        val draft = MarkdownDraftStore(root).create(source("retain the enumerated checkpoint"))
        val committed = File(root, "${draft.id}.draft")
        val committedBytes = committed.readBytes()
        val pin = MarkdownDraftStore(root).inspectCommitted().drafts.single()
        val failedEnumeration = MarkdownDraftStore(root, inspectionEntries = { _, _ ->
            throw java.nio.file.DirectoryIteratorException(IOException("Fixture enumeration failed"))
        })
        val failure = assertThrows(IOException::class.java) { failedEnumeration.inspectCommitted() }
        assertTrue(failure.cause is java.nio.file.DirectoryIteratorException)
        assertTrue(failure.cause?.cause is IOException)
        assertThrows(IOException::class.java) { failedEnumeration.readInspectedDraft(pin) }
        assertEquals(listOf(committed.name), requireNotNull(root.listFiles()).map { it.name })
        assertArrayEquals(committedBytes, committed.readBytes())
    }

    @Test fun readOnlyInspectionRevalidatesThePinAndRejectsANewPendingCheckpoint() {
        val root = temporary.newFolder()
        val store = MarkdownDraftStore(root)
        val draft = store.create(source("first immutable snapshot"))
        val inspector = MarkdownDraftStore(root)
        val initialPin = inspector.inspectCommitted().drafts.single()
        val firstRead = inspector.readInspectedDraft(initialPin)
        val changed = store.checkpoint(draft.id, draft.revision, "newer committed text")
        assertEquals("first immutable snapshot", firstRead.text)
        assertThrows(IOException::class.java) { inspector.readInspectedDraft(initialPin) }

        val currentPin = inspector.inspectCommitted().drafts.single()
        assertEquals(changed.revision, currentPin.revision)
        assertEquals(changed.text, inspector.readInspectedDraft(currentPin).text)
        val committed = File(root, "${draft.id}.draft")
        val committedBytes = committed.readBytes()
        val pending = File(root, "${draft.id}.pending").apply { writeBytes(committedBytes) }
        assertThrows(IOException::class.java) { inspector.readInspectedDraft(currentPin) }
        assertArrayEquals(committedBytes, committed.readBytes())
        assertArrayEquals(committedBytes, pending.readBytes())
        assertEquals("first immutable snapshot", firstRead.text)
    }

    @Test fun inspectionNeverInvokesMutationCallbacksOrRetiresAnotherSessionsWriter() {
        val root = temporary.newFolder()
        val owner = MarkdownDraftStore(root, sessionToken = "live-output-owner")
        val draft = owner.create(source("readable while its copy is writing"))
        val attempt = owner.beginCopy(draft.id, draft.revision)
        owner.markWriting(attempt.requestId, "content://owned-fixture/live-copy.md")
        val committed = File(root, "${draft.id}.draft")
        val retained = committed.readBytes()
        var replacements = 0
        var directorySyncs = 0
        val inspector = MarkdownDraftStore(root, sessionToken = "read-only-observer", replace = { _, _ ->
            replacements++
            throw IOException("Inspection must not replace checkpoints")
        }, syncDirectory = {
            directorySyncs++
            throw IOException("Inspection must not synchronize or initialize storage")
        })

        val inspection = inspector.inspectCommitted()
        assertTrue(inspection.issues.isEmpty())
        assertEquals(draft.text, inspector.readInspectedDraft(inspection.drafts.single()).text)
        assertEquals(0, replacements)
        assertEquals(0, directorySyncs)
        assertArrayEquals(retained, committed.readBytes())
        val stillOwned = requireNotNull(owner.load(draft.id).attempt)
        assertEquals(attempt.requestId, stillOwned.requestId)
        assertEquals(MarkdownCopyState.WRITING, stillOwned.state)
        assertNull(owner.load(draft.id).lastCopiedRevision)
    }

    @Test fun cancelledCatalogEnumerationEscapesWithoutPartialResultsOrMutation() {
        val root = temporary.newFolder()
        val owner = MarkdownDraftStore(root)
        val healthy = owner.create(source("healthy catalog text", "healthy.md"))
        val pendingDraft = owner.create(source("pending catalog text", "pending.md"))
        val healthyFile = File(root, "${healthy.id}.draft")
        val pendingFile = File(root, "${pendingDraft.id}.draft")
        val staging = File(root, "${pendingDraft.id}.pending").apply { writeBytes(pendingFile.readBytes()) }
        val entries = listOf(healthyFile, pendingFile, staging)
        val retained = entries.associateWith { it.readBytes() }
        var replacements = 0
        var directorySyncs = 0
        var enumerated = 0
        var cancel = true
        val stopped = java.util.concurrent.CancellationException("Fixture catalog cancellation")
        val checkCancelled: () -> Unit = {
            if (cancel && enumerated == 2) throw stopped
        }
        val inspector = MarkdownDraftStore(root, replace = { _, _ ->
            replacements++
            throw IOException("Cancelled inspection must not replace checkpoints")
        }, syncDirectory = {
            directorySyncs++
            throw IOException("Cancelled inspection must not synchronize storage")
        }, inspectionEntries = { _, check ->
            entries.map { file ->
                enumerated++
                check()
                file
            }
        })
        var result: MarkdownDraftInspection? = null
        val failure = assertThrows(java.util.concurrent.CancellationException::class.java) {
            result = inspector.inspectCommitted(checkCancelled)
        }
        assertSame(stopped, failure)
        assertEquals(2, enumerated)
        assertNull("Cancellation must not publish a partial catalog", result)
        assertEquals(0, replacements)
        assertEquals(0, directorySyncs)
        retained.forEach { (file, bytes) -> assertArrayEquals(file.name, bytes, file.readBytes()) }

        cancel = false
        enumerated = 0
        val resumed = inspector.inspectCommitted(checkCancelled)
        assertEquals(listOf(healthy.id), resumed.drafts.map { it.id })
        assertTrue(resumed.issues.any { it.draftId == pendingDraft.id && it.kind == MarkdownDraftInspectionIssueKind.PENDING })
        assertEquals(healthy.text, inspector.readInspectedDraft(resumed.drafts.single(), checkCancelled).text)
        assertEquals(0, replacements)
        assertEquals(0, directorySyncs)
        retained.forEach { (file, bytes) -> assertArrayEquals(file.name, bytes, file.readBytes()) }
    }

    @Test fun cancelledBoundedRecordReadEscapesAfterTwoChunksAndCanBeReadAgain() {
        val root = temporary.newFolder()
        val owner = MarkdownDraftStore(root)
        val text = "# Large draft\n" + "x".repeat(192 * 1024)
        val draft = owner.create(source(text, "large.md"))
        val pendingDraft = owner.create(source("unrelated pending text", "pending.md"))
        val pendingFile = File(root, "${pendingDraft.id}.draft")
        File(root, "${pendingDraft.id}.pending").writeBytes(pendingFile.readBytes())
        val retained = requireNotNull(root.listFiles()).associateWith { it.readBytes() }
        var replacements = 0
        var directorySyncs = 0
        val inspector = MarkdownDraftStore(root, replace = { _, _ ->
            replacements++
            throw IOException("Cancelled inspection must not replace checkpoints")
        }, syncDirectory = {
            directorySyncs++
            throw IOException("Cancelled inspection must not synchronize storage")
        })
        val pin = inspector.inspectCommitted().drafts.single()
        assertEquals(draft.id, pin.id)
        var readChecks = 0
        var cancel = true
        val stopped = java.util.concurrent.CancellationException("Fixture bounded-read cancellation")
        val checkCancelled: () -> Unit = {
            val inRead = Thread.currentThread().stackTrace.any {
                it.className == MarkdownDraftStore::class.java.name && it.methodName == "readPresent"
            }
            if (inRead) {
                readChecks++
                // Before open, then before/after each chunk: check five follows the second chunk.
                if (cancel && readChecks == 5) throw stopped
            }
        }
        var snapshot: MarkdownReadOnlyDraft? = null
        val failure = assertThrows(java.util.concurrent.CancellationException::class.java) {
            snapshot = inspector.readInspectedDraft(pin, checkCancelled)
        }
        assertSame(stopped, failure)
        assertEquals(5, readChecks)
        assertNull("Cancellation must not publish a partial draft", snapshot)
        assertEquals(0, replacements)
        assertEquals(0, directorySyncs)
        retained.forEach { (file, bytes) -> assertArrayEquals(file.name, bytes, file.readBytes()) }

        readChecks = 0
        var catalog: MarkdownDraftInspection? = null
        val catalogFailure = assertThrows(java.util.concurrent.CancellationException::class.java) {
            catalog = inspector.inspectCommitted(checkCancelled)
        }
        assertSame(stopped, catalogFailure)
        assertEquals(5, readChecks)
        assertNull("Per-record cancellation must not become a catalog issue or partial result", catalog)
        assertEquals(0, replacements)
        assertEquals(0, directorySyncs)
        retained.forEach { (file, bytes) -> assertArrayEquals(file.name, bytes, file.readBytes()) }

        cancel = false
        readChecks = 0
        val resumed = inspector.readInspectedDraft(pin, checkCancelled)
        assertEquals(pin, resumed.pin)
        assertEquals(text, resumed.text)
        assertTrue(readChecks > 5)
        assertEquals(pin, inspector.inspectCommitted(checkCancelled).drafts.single())
        assertEquals(0, replacements)
        assertEquals(0, directorySyncs)
        retained.forEach { (file, bytes) -> assertArrayEquals(file.name, bytes, file.readBytes()) }
    }

    @Test fun draftListUsesObservedUpdateTimeThenNameAndIdWithUnknownTimesLast() {
        val root = temporary.newFolder()
        val retained = linkedMapOf<File, ByteArray>()
        val expectedTimes = linkedMapOf<String, Long?>()
        fun seed(name: String, updatedAtMillis: Long): MarkdownDraft {
            // Separate valid stores allow equal names without changing the source-identity rules.
            val independentRoot = temporary.newFolder()
            val draft = MarkdownDraftStore(independentRoot).create(source("# Original\n", name))
            val bytes = File(independentRoot, "${draft.id}.draft").readBytes()
            val file = File(root, "${draft.id}.draft")
            file.writeBytes(bytes)
            assertTrue("The fixture must establish its exact file time", file.setLastModified(updatedAtMillis))
            assertEquals(updatedAtMillis, file.lastModified())
            retained[file] = bytes
            expectedTimes[draft.id] = updatedAtMillis.takeIf { it > 0 }
            return draft
        }
        val older = seed("Zeta.md", 1_000L)
        val tiedBeta = seed("Beta.md", 2_000L)
        val tiedAlphaFirst = seed("Alpha.md", 2_000L)
        val tiedAlphaSecond = seed("Alpha.md", 2_000L)
        val newest = seed("Newest.md", 3_000L)
        val unknown = seed("Aardvark.md", 0L)
        val expectedIds = listOf(newest.id) +
            listOf(tiedAlphaFirst.id, tiedAlphaSecond.id).sorted() +
            listOf(tiedBeta.id, older.id, unknown.id)

        val summaries = MarkdownDraftStore(root).list()
        assertEquals(expectedIds, summaries.map { it.id })
        summaries.forEach { assertEquals(expectedTimes[it.id], it.updatedAtMillis) }
        assertNull(summaries.last().updatedAtMillis)
        assertEquals("Listing must not create, remove or recover another file",
            retained.keys.map { it.name }.toSet(), root.list().orEmpty().toSet())
        retained.forEach { (file, bytes) ->
            assertArrayEquals(file.name, bytes, file.readBytes())
            assertEquals(expectedTimes[file.name.removeSuffix(".draft")] ?: 0L, file.lastModified())
        }
    }

    @Test fun matchingDraftRecencyOrdersEveryChoiceWithoutSelectingOrChangingAnyCheckpoint() {
        val retainedUri = "content://owned-fixture/retained.md"
        val input = source("# Original\n").copy(sourceUri = "content://owned-fixture/source.md",
            importUri = retainedUri)
        val firstRoot = temporary.newFolder()
        val firstStore = MarkdownDraftStore(firstRoot)
        val olderEdited = firstStore.create(input).let {
            firstStore.checkpoint(it.id, it.revision, "# Original\nQAKM731 retained edit\n")
        }
        val secondRoot = temporary.newFolder()
        val newerUnedited = MarkdownDraftStore(secondRoot).create(input.copy(sourceUri = retainedUri, importUri = null))
        val thirdRoot = temporary.newFolder()
        val unknownTime = MarkdownDraftStore(thirdRoot).create(input.copy(sourceUri = "content://owned-fixture/other.md"))
        val root = temporary.newFolder()
        val retained = linkedMapOf<File, ByteArray>()
        val times = mapOf(olderEdited.id to 1_000L, newerUnedited.id to 2_000L, unknownTime.id to 0L)
        for ((from, draft) in listOf(firstRoot to olderEdited, secondRoot to newerUnedited, thirdRoot to unknownTime)) {
            val bytes = File(from, "${draft.id}.draft").readBytes()
            val file = File(root, "${draft.id}.draft")
            file.writeBytes(bytes)
            val time = requireNotNull(times[draft.id])
            assertTrue("The fixture must establish its exact file time", file.setLastModified(time))
            assertEquals(time, file.lastModified())
            retained[file] = bytes
        }
        val store = MarkdownDraftStore(root)
        val expectedIds = listOf(newerUnedited.id, olderEdited.id, unknownTime.id)
        val failure = assertThrows(MarkdownDraftChoiceRequired::class.java) {
            store.create(input.copy(sourceUri = retainedUri, importUri = null,
                ownedImport = MarkdownOwnedImportAdmission(retainedUri)))
        }
        assertEquals(expectedIds, failure.matchingDrafts.map { it.id })
        assertEquals(listOf<Long?>(2_000L, 1_000L, null), failure.matchingDrafts.map { it.updatedAtMillis })
        assertEquals("The newest candidate is still unedited; a revision is not a recency rank",
            0L, failure.matchingDrafts.first().revision)
        assertEquals(olderEdited.revision, failure.matchingDrafts[1].revision)
        assertEquals(expectedIds, store.list().map { it.id })
        for (draft in listOf(olderEdited, newerUnedited, unknownTime)) {
            val unchanged = store.load(draft.id)
            assertEquals(draft.source, unchanged.source)
            assertEquals(draft.revision, unchanged.revision)
            assertEquals(draft.text, unchanged.text)
        }
        assertEquals(retained.keys.map { it.name }.toSet(), root.list().orEmpty().toSet())
        retained.forEach { (file, bytes) ->
            assertArrayEquals(file.name, bytes, file.readBytes())
            assertEquals(requireNotNull(times[file.name.removeSuffix(".draft")]), file.lastModified())
        }
    }

    private fun source(text: String, name: String = "source.md") = source(text.toByteArray(Charsets.UTF_8), name)

    private fun source(bytes: ByteArray, name: String = "source.md", sourceUri: String? = null) =
        MarkdownEditSource(bytes = bytes, name = name, sourceHash = hash(bytes), sourceUri = sourceUri,
            importUri = null, mimeType = "text/markdown")

    private fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun rejected(action: () -> Unit) {
        val failure = assertThrows(MarkdownEditException::class.java) { action() }
        assertFalse("A refused draft transition must explain why", failure.message.isNullOrBlank())
    }
}
