package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.editing.MarkdownSourceCodec
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class MarkdownEditHistoryTest {
    private val owner = MarkdownEditHistory.Owner("owned-draft", 7L)
    private fun selection(start: Int, end: Int = start) = MarkdownEditHistory.Selection(start, end)

    private inner class Editor(
        initial: String,
        val history: MarkdownEditHistory = MarkdownEditHistory(),
        var activeOwner: MarkdownEditHistory.Owner = owner,
    ) {
        var text = initial
        var version = 0L
        var selected = selection(initial.length)
        init { history.reset(activeOwner, version, text.length) }

        fun replace(start: Int, end: Int, inserted: String,
            before: MarkdownEditHistory.Selection = selected,
            after: MarkdownEditHistory.Selection = selection(start + inserted.length),
            merge: MarkdownEditHistory.Merge = MarkdownEditHistory.Merge.NONE,
            versionStep: Long = 1L): MarkdownEditHistory.RecordResult {
            val previous = text
            val previousVersion = version
            val removed = previous.substring(start, end)
            val candidate = previous.replaceRange(start, end, inserted)
            if (candidate != previous) { text = candidate; version += versionStep }
            selected = after
            return history.recordAccepted(MarkdownEditHistory.AcceptedEdit(activeOwner,
                previousVersion, version, previous.length, start, removed, inserted, before, after, merge))
        }

        fun replay(direction: MarkdownEditHistory.Direction): MarkdownEditHistory.ReplayTicket {
            val ticket = history.prepareReplay(activeOwner, version, text, direction)
            assertNotNull(ticket)
            ticket!!
            text = text.replaceRange(ticket.start, ticket.start + ticket.removed.length, ticket.inserted)
            version++
            val proof = history.validateReplayResult(ticket, activeOwner, version, text)
            assertNotNull(proof)
            selected = ticket.selection
            assertTrue(history.completeReplay(ticket, activeOwner, version, text, selected, proof))
            assertNull(ticket.beforeText)
            assertNull(proof!!.acceptedText)
            return ticket
        }
    }

    @Test fun sameDraftReadmissionKeepsBothReplayDirectionsAndRetiresOldOwnerTickets() {
        val e = Editor("a")
        e.replace(1, 1, "b")
        e.replace(2, 2, "c")
        e.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("ab", e.text)
        assertTrue(e.history.canUndo); assertTrue(e.history.canRedo)
        val oldVersion = e.version
        val oldTicket = requireNotNull(e.history.prepareReplay(owner, oldVersion, e.text,
            MarkdownEditHistory.Direction.REDO))
        e.history.boundary() // The model retires its field before resolving the saved source.
        assertNull(oldTicket.beforeText)
        val nextOwner = owner.copy(admission = owner.admission + 1)
        assertTrue(e.history.readmit(owner, oldVersion, nextOwner, oldVersion + 1, e.text.length))
        e.activeOwner = nextOwner
        e.version = oldVersion + 1
        assertTrue(e.history.canUndo); assertTrue(e.history.canRedo)
        assertNull(e.history.prepareReplay(owner, oldVersion, e.text, MarkdownEditHistory.Direction.REDO))
        assertNull(e.history.validateReplayResult(oldTicket, owner, oldVersion + 1, "abc"))
        assertFalse(e.history.completeReplay(oldTicket, owner, oldVersion + 1, "abc", selection(3), null))
        assertEquals(MarkdownEditHistory.RecordResult.STALE, e.history.recordAccepted(
            MarkdownEditHistory.AcceptedEdit(owner, oldVersion, e.version + 1, e.text.length,
                0, "a", "X", selection(0, 1), selection(1))))
        // Actual replay proves the retained cursor, text deltas and selections on both sides.
        e.replay(MarkdownEditHistory.Direction.REDO)
        assertEquals("abc", e.text); assertEquals(selection(3), e.selected)
        e.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("ab", e.text); assertEquals(selection(2), e.selected)
        e.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("a", e.text); assertEquals(selection(1), e.selected)
        assertFalse(e.history.canUndo); assertTrue(e.history.canRedo)
        e.replay(MarkdownEditHistory.Direction.REDO)
        e.replay(MarkdownEditHistory.Direction.REDO)
        assertEquals("abc", e.text); assertEquals(selection(3), e.selected)
        assertTrue(e.history.canUndo); assertFalse(e.history.canRedo)
    }

    @Test fun rejectedReadmissionKeepsValidHistoryAndItsPendingReplay() {
        val e = Editor("a")
        e.replace(1, 1, "b")
        e.replace(2, 2, "c")
        e.replay(MarkdownEditHistory.Direction.UNDO)
        val nextOwner = owner.copy(admission = owner.admission + 1)
        assertFalse(e.history.readmit(owner.copy(admission = owner.admission - 1), e.version,
            nextOwner, e.version + 1, e.text.length))
        assertFalse(e.history.readmit(owner, e.version - 1, nextOwner, e.version, e.text.length))
        assertFalse(e.history.readmit(owner, e.version, nextOwner, e.version + 1, e.text.length + 1))
        assertFalse(e.history.readmit(owner, e.version, nextOwner.copy(draftId = "another-draft"),
            e.version + 1, e.text.length))
        assertFalse(e.history.readmit(owner, e.version, owner, e.version + 1, e.text.length))
        assertFalse(e.history.readmit(owner, e.version, nextOwner, e.version + 2, e.text.length))
        assertTrue(e.history.canUndo); assertTrue(e.history.canRedo)
        val ticket = requireNotNull(e.history.prepareReplay(owner, e.version, e.text,
            MarkdownEditHistory.Direction.REDO))
        assertFalse(e.history.readmit(owner, e.version, nextOwner, e.version + 1, e.text.length))
        // Refusal must not release or invalidate the real ticket that prevented transfer.
        assertEquals("ab", ticket.beforeText)
        e.text = e.text.replaceRange(ticket.start, ticket.start + ticket.removed.length, ticket.inserted)
        e.version++
        val proof = requireNotNull(e.history.validateReplayResult(ticket, owner, e.version, e.text))
        e.selected = ticket.selection
        assertTrue(e.history.completeReplay(ticket, owner, e.version, e.text, e.selected, proof))
        assertEquals("abc", e.text); assertEquals(selection(3), e.selected)
        e.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("ab", e.text); assertEquals(selection(2), e.selected)
        e.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("a", e.text); assertEquals(selection(1), e.selected)
        assertFalse(e.history.canUndo); assertTrue(e.history.canRedo)
    }

    @Test fun normalizedUnicodeEditsUndoToExactBomAndCrLfSourceWithReversedSelection() {
        val raw = byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) +
            "# Café 🪷\r\n東京\r\n".toByteArray(Charsets.UTF_8)
        val decoded = MarkdownSourceCodec.decode(raw)
        val e = Editor(decoded.text)
        val start = e.text.indexOf("🪷")
        val before = selection(start + 2, start)
        e.replace(start, start + 2, "e\u0301", before)
        val edited = e.text
        e.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals(before, e.selected)
        assertArrayEquals(raw, decoded.codec.encode(e.text))
        e.replay(MarkdownEditHistory.Direction.REDO)
        assertEquals(edited, e.text)
        assertEquals(selection(start + 2), e.selected)
    }

    @Test fun rejectedAndNoOpInputKeepRedoUntilAnAcceptedBranch() {
        val e = Editor("a")
        e.replace(1, 1, "b")
        e.replay(MarkdownEditHistory.Direction.UNDO)
        assertTrue(e.history.canRedo)
        assertEquals(MarkdownEditHistory.RecordResult.NO_CHANGE, e.replace(0, 1, "a"))
        assertTrue(e.history.canRedo)
        e.replace(1, 1, "c")
        assertEquals("ac", e.text)
        assertFalse(e.history.canRedo)
        e.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("a", e.text)
    }

    @Test fun contiguousTypingMergesButCaretBoundaryAndNewlineDoNot() {
        val e = Editor("")
        e.replace(0, 0, "a", merge = MarkdownEditHistory.Merge.INSERT)
        e.replace(1, 1, "b", merge = MarkdownEditHistory.Merge.INSERT)
        assertEquals(1, e.history.groupCount)
        e.history.boundary()
        e.replace(2, 2, "c", merge = MarkdownEditHistory.Merge.INSERT)
        e.replace(3, 3, "\n", merge = MarkdownEditHistory.Merge.INSERT)
        e.replace(4, 4, "d", merge = MarkdownEditHistory.Merge.INSERT)
        assertEquals(4, e.history.groupCount)
        e.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("abc\n", e.text)
        e.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("abc", e.text)
        e.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("ab", e.text)
        e.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("", e.text)
    }

    @Test fun BackspaceAndForwardDeleteMergeInTheirOriginalTextOrder() {
        val back = Editor("abcd")
        back.replace(3, 4, "", merge = MarkdownEditHistory.Merge.BACKSPACE)
        back.replace(2, 3, "", merge = MarkdownEditHistory.Merge.BACKSPACE)
        assertEquals(1, back.history.groupCount)
        back.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("abcd", back.text)
        assertEquals(selection(4), back.selected)
        val forward = Editor("abcd")
        forward.selected = selection(1)
        forward.replace(1, 2, "", merge = MarkdownEditHistory.Merge.FORWARD_DELETE)
        forward.replace(1, 2, "", merge = MarkdownEditHistory.Merge.FORWARD_DELETE)
        assertEquals(1, forward.history.groupCount)
        forward.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("abcd", forward.text)
        assertEquals(selection(1), forward.selected)
    }

    @Test fun selectedWordTypingUndoesAsOneRunWithItsOriginalSelection() {
        for (originalSelection in listOf(selection(6, 11), selection(11, 6))) {
            val e = Editor("Color amber stays.")
            e.selected = originalSelection
            e.replace(6, 11, "v", merge = MarkdownEditHistory.Merge.INSERT)
            for (character in "iolet")
                e.replace(e.selected.end, e.selected.end, character.toString(), merge = MarkdownEditHistory.Merge.INSERT)
            assertEquals("Color violet stays.", e.text)
            assertEquals(selection(12), e.selected)
            assertEquals(1, e.history.groupCount)
            assertEquals(11L, e.history.retainedUnits) // Original amber plus the complete replacement.
            e.replay(MarkdownEditHistory.Direction.UNDO)
            assertEquals("Color amber stays.", e.text)
            assertEquals(originalSelection, e.selected)
            assertFalse(e.history.canUndo); assertTrue(e.history.canRedo)
            e.replay(MarkdownEditHistory.Direction.REDO)
            assertEquals("Color violet stays.", e.text)
            assertEquals(selection(12), e.selected)
            assertTrue(e.history.canUndo); assertFalse(e.history.canRedo)
        }
    }

    @Test fun selectedReplacementStartsAfterEarlierTypingRatherThanMergingBackward() {
        val e = Editor("Color ambe stays.")
        e.selected = selection(10)
        e.replace(10, 10, "r", merge = MarkdownEditHistory.Merge.INSERT)
        e.selected = selection(11, 6)
        e.replace(6, 11, "v", merge = MarkdownEditHistory.Merge.INSERT)
        for (character in "iolet")
            e.replace(e.selected.end, e.selected.end, character.toString(), merge = MarkdownEditHistory.Merge.INSERT)
        assertEquals(2, e.history.groupCount)
        e.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("Color amber stays.", e.text)
        assertEquals(selection(11, 6), e.selected)
        e.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("Color ambe stays.", e.text)
        assertEquals(selection(10), e.selected)
        e.replay(MarkdownEditHistory.Direction.REDO)
        assertEquals("Color amber stays.", e.text)
        e.replay(MarkdownEditHistory.Direction.REDO)
        assertEquals("Color violet stays.", e.text)
        assertEquals(selection(12), e.selected)
    }

    @Test fun isolatedReplacementAndExplicitBoundaryKeepTheTypedTailSeparate() {
        for (isolated in listOf(false, true)) {
            val e = Editor("Color amber stays.")
            e.selected = selection(11, 6)
            e.replace(6, 11, "v", merge = if (isolated) MarkdownEditHistory.Merge.NONE else MarkdownEditHistory.Merge.INSERT)
            if (!isolated) e.history.boundary()
            for (character in "iolet")
                e.replace(e.selected.end, e.selected.end, character.toString(), merge = MarkdownEditHistory.Merge.INSERT)
            assertEquals("Color violet stays.", e.text)
            assertEquals(2, e.history.groupCount)
            e.replay(MarkdownEditHistory.Direction.UNDO)
            assertEquals("Color v stays.", e.text)
            assertEquals(selection(7), e.selected)
            e.replay(MarkdownEditHistory.Direction.UNDO)
            assertEquals("Color amber stays.", e.text)
            assertEquals(selection(11, 6), e.selected)
        }
    }

    @Test fun continuousTypingCreatesSeparateUndoChunksAt256Utf16Units() {
        for (unit in listOf("a", "🪷")) {
            val e = Editor("")
            val firstChunkCount = 256 / unit.length
            repeat(firstChunkCount + 1) {
                e.replace(e.text.length, e.text.length, unit, merge = MarkdownEditHistory.Merge.INSERT)
            }
            assertEquals(2, e.history.groupCount)
            assertEquals((256 + unit.length).toLong(), e.history.retainedUnits)
            e.replay(MarkdownEditHistory.Direction.UNDO)
            assertEquals(unit.repeat(firstChunkCount), e.text)
            e.replay(MarkdownEditHistory.Direction.UNDO)
            assertEquals("", e.text)
            assertFalse(e.history.canUndo)
        }
        val replaced = Editor("Color amber stays.")
        replaced.selected = selection(11, 6)
        replaced.replace(6, 11, "v", merge = MarkdownEditHistory.Merge.INSERT)
        repeat(250) {
            replaced.replace(replaced.selected.end, replaced.selected.end, "a", merge = MarkdownEditHistory.Merge.INSERT)
        }
        assertEquals(256L, replaced.history.retainedUnits) // Five removed plus 251 inserted UTF-16 units.
        assertEquals(1, replaced.history.groupCount)
        replaced.replace(replaced.selected.end, replaced.selected.end, "b", merge = MarkdownEditHistory.Merge.INSERT)
        assertEquals(2, replaced.history.groupCount)
        replaced.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("Color v" + "a".repeat(250) + " stays.", replaced.text)
        replaced.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("Color amber stays.", replaced.text)
        assertEquals(selection(11, 6), replaced.selected)

        val pasted = Editor("")
        assertEquals(MarkdownEditHistory.RecordResult.RECORDED, pasted.replace(0, 0, "x".repeat(300)))
        assertEquals(1, pasted.history.groupCount)
        pasted.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("", pasted.text)
    }

    @Test fun settledCompositionCanSpanSeveralAcceptedModelVersionsAsOneDelta() {
        val e = Editor("prefix ")
        e.replace(7, 7, "東京", versionStep = 4L)
        assertEquals(4L, e.version)
        assertEquals(1, e.history.groupCount)
        e.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("prefix ", e.text)
        e.replay(MarkdownEditHistory.Direction.REDO)
        assertEquals("prefix 東京", e.text)
    }

    @Test fun oldestGroupsAreEvictedWithoutLosingTheAcceptedBuffer() {
        val e = Editor("", MarkdownEditHistory(maxGroups = 3, maxRetainedUnits = 6))
        for (part in listOf("aa", "bb", "cc", "dd")) e.replace(e.text.length, e.text.length, part)
        assertEquals(3, e.history.groupCount)
        assertEquals(6L, e.history.retainedUnits)
        repeat(3) { e.replay(MarkdownEditHistory.Direction.UNDO) }
        assertEquals("aa", e.text)
        assertFalse(e.history.canUndo)
        repeat(3) { e.replay(MarkdownEditHistory.Direction.REDO) }
        assertEquals("aabbccdd", e.text)
    }

    @Test fun defaultGroupLimitIsOneHundredAndPayloadCountsUtf16Units() {
        val e = Editor("")
        repeat(101) { e.replace(e.text.length, e.text.length, "🪷") }
        assertEquals(100, e.history.groupCount)
        assertEquals(200L, e.history.retainedUnits)
        repeat(100) { e.replay(MarkdownEditHistory.Direction.UNDO) }
        assertEquals("🪷", e.text)
        assertFalse(e.history.canUndo)
    }

    @Test fun oversizedAcceptedReplacementClearsHistoryWithoutRejectingText() {
        val e = Editor("", MarkdownEditHistory(maxGroups = 3, maxRetainedUnits = 4))
        e.replace(0, 0, "ab")
        assertEquals(MarkdownEditHistory.RecordResult.RESET, e.replace(0, 2, "large"))
        assertEquals("large", e.text)
        assertEquals(0L, e.history.retainedUnits)
        assertFalse(e.history.canUndo)
        e.replace(5, 5, "!")
        e.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("large", e.text)
    }

    @Test fun mergedPayloadLimitDoesNotOverflowOrDiscardANewValidGroup() {
        val e = Editor("", MarkdownEditHistory(maxGroups = 3, maxRetainedUnits = 4))
        e.replace(0, 0, "abc", merge = MarkdownEditHistory.Merge.INSERT)
        e.replace(3, 3, "de", merge = MarkdownEditHistory.Merge.INSERT)
        assertEquals(1, e.history.groupCount)
        assertEquals(2L, e.history.retainedUnits)
        e.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("abc", e.text)
        val h = MarkdownEditHistory()
        h.reset(owner, 0, Int.MAX_VALUE)
        assertEquals(MarkdownEditHistory.RecordResult.RESET, h.recordAccepted(
            MarkdownEditHistory.AcceptedEdit(owner, 0, 1, Int.MAX_VALUE, Int.MAX_VALUE,
                "", "x", selection(Int.MAX_VALUE), selection(Int.MAX_VALUE))))
        assertFalse(h.canUndo)
        assertEquals(0L, h.retainedUnits)
    }

    @Test fun rejectedReplayDoesNotMoveCursorOrConsumeItsEntry() {
        val e = Editor("a")
        e.replace(1, 1, "b")
        val ticket = e.history.prepareReplay(owner, e.version, e.text, MarkdownEditHistory.Direction.UNDO)!!
        assertNull(e.history.validateReplayResult(ticket, owner, e.version, e.text))
        assertFalse(e.history.completeReplay(ticket, owner, e.version, e.text, e.selected, null))
        assertTrue(e.history.canUndo)
        assertFalse(e.history.canRedo)
        e.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("a", e.text)
    }

    @Test fun staleReplayCannotFinalizeAfterANewAcceptedEditOrOwnerAdmission() {
        val e = Editor("a")
        e.replace(1, 1, "b")
        val ticket = e.history.prepareReplay(owner, e.version, e.text, MarkdownEditHistory.Direction.UNDO)!!
        e.replace(2, 2, "c")
        assertFalse(e.history.completeReplay(ticket, owner, e.version, e.text, e.selected, null))
        assertEquals("abc", e.text)
        e.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("ab", e.text)
        val newOwner = owner.copy(admission = owner.admission + 1)
        e.history.reset(newOwner, e.version, e.text.length)
        assertEquals(MarkdownEditHistory.RecordResult.STALE, e.history.recordAccepted(
            MarkdownEditHistory.AcceptedEdit(owner, e.version, e.version + 1, e.text.length,
                0, "a", "X", selection(0, 1), selection(1))))
        assertFalse(e.history.canUndo)
    }

    @Test fun staleSameVersionRecordCannotClearNewerHistory() {
        val e = Editor("a")
        e.replace(1, 1, "b")
        assertEquals(MarkdownEditHistory.RecordResult.STALE, e.history.recordAccepted(
            MarkdownEditHistory.AcceptedEdit(owner, 0, 1, 1, 1, "", "b", selection(1), selection(2))))
        assertTrue(e.history.canUndo)
        e.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("a", e.text)
    }

    @Test fun netUnchangedCompositionAdvancesVersionWithoutLosingRedoOrKeepingAStaleTicket() {
        val e = Editor("a")
        e.replace(1, 1, "b")
        e.replay(MarkdownEditHistory.Direction.UNDO)
        val oldTicket = e.history.prepareReplay(owner, e.version, e.text, MarkdownEditHistory.Direction.REDO)!!
        val beforeVersion = e.version
        e.version += 2 // Two already-retained composition edits returned to the original text.
        assertEquals(MarkdownEditHistory.RecordResult.NO_CHANGE, e.history.recordAccepted(
            MarkdownEditHistory.AcceptedEdit(owner, beforeVersion, e.version, e.text.length,
                1, "", "", e.selected, e.selected)))
        assertFalse(e.history.completeReplay(oldTicket, owner, e.version, e.text, e.selected, null))
        assertTrue(e.history.canRedo)
        e.replay(MarkdownEditHistory.Direction.REDO)
        assertEquals("ab", e.text)
    }

    @Test fun changedBufferOutsideReplaySliceInvalidatesHistoryWithoutRollback() {
        val e = Editor("abcdef")
        e.replace(2, 4, "XY")
        val ticket = e.history.prepareReplay(owner, e.version, e.text, MarkdownEditHistory.Direction.UNDO)!!
        e.text = "Zbcdef" // Replacement slice is correct; an unrelated character is not.
        e.version++
        e.selected = ticket.selection
        val proof = e.history.validateReplayResult(ticket, owner, e.version, e.text)
        assertNull(proof)
        assertFalse(e.history.completeReplay(ticket, owner, e.version, e.text, e.selected, proof))
        assertEquals("Zbcdef", e.text)
        assertFalse(e.history.canUndo)
        assertFalse(e.history.canRedo)
    }

    @Test fun selectionFailureAfterAcceptedReplayClearsOnlyHistory() {
        val e = Editor("a")
        e.replace(1, 1, "b")
        val ticket = e.history.prepareReplay(owner, e.version, e.text, MarkdownEditHistory.Direction.UNDO)!!
        e.text = "a"
        e.version++
        val proof = e.history.validateReplayResult(ticket, owner, e.version, e.text)
        assertNotNull(proof)
        assertFalse(e.history.completeReplay(ticket, owner, e.version, e.text, selection(0), proof))
        assertEquals("a", e.text)
        assertFalse(e.history.canUndo)
        assertFalse(e.history.canRedo)
    }

    @Test fun validatedProofCannotBeTransferredToAnotherEqualContentString() {
        val e = Editor("abcdef")
        e.replace(2, 4, "XY")
        val ticket = e.history.prepareReplay(owner, e.version, e.text, MarkdownEditHistory.Direction.UNDO)!!
        e.text = e.text.replaceRange(ticket.start, ticket.start + ticket.removed.length, ticket.inserted)
        e.version++
        val proof = e.history.validateReplayResult(ticket, owner, e.version, e.text)!!
        val sameContent = String(e.text.toCharArray())
        assertEquals(e.text, sameContent)
        assertNotSame(e.text, sameContent)
        assertFalse(e.history.completeReplay(ticket, owner, e.version, sameContent, ticket.selection, proof))
        assertFalse(e.history.canUndo)
        assertNull(ticket.beforeText)
        assertNull(proof.acceptedText)
    }

    @Test fun laterAcceptedVersionInvalidatesProofWithoutRevertingItsText() {
        val e = Editor("abcdef")
        e.replace(2, 4, "XY")
        val ticket = e.history.prepareReplay(owner, e.version, e.text, MarkdownEditHistory.Direction.UNDO)!!
        e.text = e.text.replaceRange(ticket.start, ticket.start + ticket.removed.length, ticket.inserted)
        e.version++
        val proof = e.history.validateReplayResult(ticket, owner, e.version, e.text)!!
        e.text += "!"
        e.version++
        assertFalse(e.history.completeReplay(ticket, owner, e.version, e.text, ticket.selection, proof))
        assertEquals("abcdef!", e.text)
        assertFalse(e.history.canUndo)
        assertNull(ticket.beforeText)
        assertNull(proof.acceptedText)
    }

    @Test fun oldValidatedProofCannotClearAnotherAdmissionHistory() {
        val e = Editor("a")
        e.replace(1, 1, "b")
        val ticket = e.history.prepareReplay(owner, e.version, e.text, MarkdownEditHistory.Direction.UNDO)!!
        e.text = "a"
        e.version++
        val proof = e.history.validateReplayResult(ticket, owner, e.version, e.text)!!
        e.selected = ticket.selection
        e.activeOwner = owner.copy(admission = owner.admission + 1L)
        e.history.reset(e.activeOwner, e.version, e.text.length)
        assertEquals(MarkdownEditHistory.RecordResult.RECORDED, e.replace(1, 1, "new"))
        assertTrue(e.history.canUndo)
        assertFalse(e.history.completeReplay(ticket, owner, e.version, e.text, ticket.selection, proof))
        assertTrue(e.history.canUndo)
        assertNull(ticket.beforeText)
        assertNull(proof.acceptedText)
        e.replay(MarkdownEditHistory.Direction.UNDO)
        assertEquals("a", e.text)
    }

    @Test fun deterministicMixedEditsRoundTripEveryIndependentReferenceState() {
        val random = Random(57119)
        val e = Editor("seed 🪷\n", MarkdownEditHistory(maxGroups = 80, maxRetainedUnits = 4096))
        val states = mutableListOf(e.text)
        val selections = mutableListOf(e.selected)
        val fragments = listOf("", "x", "東京", "🪷", "e\u0301", "\n")
        repeat(60) {
            val boundaries = (0..e.text.length).filter {
                it == 0 || it == e.text.length || !(e.text[it - 1].isHighSurrogate() && e.text[it].isLowSurrogate())
            }
            val first = boundaries[random.nextInt(boundaries.size)]
            val second = boundaries[random.nextInt(boundaries.size)]
            val start = minOf(first, second)
            val end = maxOf(first, second)
            var replacement = fragments[random.nextInt(fragments.size)]
            if (e.text.substring(start, end) == replacement) replacement += "x"
            val before = selection(second, first)
            selections[selections.lastIndex] = before
            e.replace(start, end, replacement, before)
            states.add(e.text)
            selections.add(e.selected)
        }
        for (index in states.lastIndex - 1 downTo 0) {
            e.replay(MarkdownEditHistory.Direction.UNDO)
            assertEquals("Undo state $index", states[index], e.text)
            assertEquals("Undo selection $index", selections[index], e.selected)
        }
        for (index in 1..states.lastIndex) {
            e.replay(MarkdownEditHistory.Direction.REDO)
            assertEquals("Redo state $index", states[index], e.text)
        }
    }
}
