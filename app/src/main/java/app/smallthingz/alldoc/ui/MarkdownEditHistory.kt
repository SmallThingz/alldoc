package app.smallthingz.alldoc.ui

/**
 * Session-local edit deltas. Draft revisions/checkpoints and text remain owned by MarkdownEditModel.
 * Call only on its UI thread, after the model has retained the accepted (already filtered) text.
 * Composition is one settled net delta; accepted intermediate text still follows normal persistence.
 * Retained units bound String payload, not object overhead or transient allocation during merging.
 */
internal class MarkdownEditHistory(
    private val maxGroups: Int = 100,
    private val maxRetainedUnits: Int = 1_048_576,
) {
    data class Owner(val draftId: String, val admission: Long)
    data class Selection(val start: Int, val end: Int) {
        internal fun valid(length: Int) = start in 0..length && end in 0..length
        internal val collapsed get() = start == end
    }
    enum class Direction { UNDO, REDO }
    enum class Merge { NONE, INSERT, BACKSPACE, FORWARD_DELETE }
    enum class RecordResult { RECORDED, NO_CHANGE, RESET, STALE }
    data class AcceptedEdit(
        val owner: Owner,
        val beforeVersion: Long,
        val afterVersion: Long,
        val beforeLength: Int,
        val start: Int,
        val removed: String,
        val inserted: String,
        val beforeSelection: Selection,
        val afterSelection: Selection,
        val merge: Merge = Merge.NONE,
    )

    /**
     * An owned single-replacement proposal. The existing immutable model String is borrowed only
     * while pending; there is no copy and no document snapshot in retained history entries.
     */
    class ReplayTicket internal constructor(
        val start: Int,
        val removed: String,
        val inserted: String,
        val selection: Selection,
        val expectedVersion: Long,
        internal val owner: Owner,
        internal val direction: Direction,
        internal val generation: Long,
        internal val cursor: Int,
        internal val beforeLength: Int,
        internal val afterLength: Int,
        beforeText: String,
    ) {
        internal var beforeText: String? = beforeText
            private set
        internal fun release() { beforeText = null }
    }

    /** A single exact result comparison, bound to one pending ticket and accepted String identity. */
    class ReplayProof internal constructor(
        internal val ticket: ReplayTicket,
        internal val owner: Owner,
        internal val version: Long,
        acceptedText: String,
    ) {
        internal var acceptedText: String? = acceptedText
            private set
        internal fun release() { acceptedText = null }
    }

    private data class Entry(
        val start: Int,
        val removed: String,
        val inserted: String,
        val beforeLength: Int,
        val afterLength: Int,
        val beforeSelection: Selection,
        val afterSelection: Selection,
        val merge: Merge,
    ) {
        val units get() = removed.length.toLong() + inserted.length.toLong()
    }

    private var owner: Owner? = null
    private var version = 0L
    private var textLength = 0
    private val entries = ArrayList<Entry>()
    private var cursor = 0
    private var generation = 0L
    private var mayMerge = false
    private var pending: ReplayTicket? = null
    private var pendingProof: ReplayProof? = null
    var retainedUnits: Long = 0L
        private set
    val groupCount get() = entries.size
    val canUndo get() = pending == null && cursor > 0
    val canRedo get() = pending == null && cursor < entries.size

    init {
        require(maxGroups > 0 && maxRetainedUnits > 0)
    }

    fun reset(owner: Owner?, editVersion: Long, textLength: Int) {
        require(editVersion >= 0L && textLength >= 0)
        clear()
        this.owner = owner
        version = editVersion
        this.textLength = textLength
    }

    /** Transfer settled deltas to a new admission of the same verified draft. */
    fun readmit(expectedOwner: Owner, expectedVersion: Long, nextOwner: Owner,
        nextVersion: Long, currentLength: Int): Boolean {
        if (owner != expectedOwner || version != expectedVersion || textLength != currentLength ||
            pending != null || nextOwner.draftId != expectedOwner.draftId ||
            nextOwner.admission <= expectedOwner.admission || expectedVersion == Long.MAX_VALUE ||
            nextVersion != expectedVersion + 1L) return false
        boundary()
        owner = nextOwner
        version = nextVersion
        return true
    }

    /** End typing coalescence on caret movement, paste, focus/route change or history navigation. */
    fun boundary() {
        pending?.release()
        pendingProof?.release()
        pending = null
        pendingProof = null
        mayMerge = false
        generation++
    }

    private fun clear() {
        entries.clear()
        cursor = 0
        retainedUnits = 0L
        boundary()
    }

    private fun resetAfterAccepted(edit: AcceptedEdit, afterLength: Int): RecordResult {
        clear()
        version = edit.afterVersion
        textLength = afterLength
        return RecordResult.RESET
    }

    /**
     * Rejected/no-op input does not erase Redo. Recording failure never rejects accepted text:
     * callers retain/persist text first, then use RESET to disclose loss of session history if needed.
     * Old-owner events cannot clear a newer editor's history.
     */
    fun recordAccepted(edit: AcceptedEdit): RecordResult {
        if (edit.owner != owner || edit.afterVersion < version ||
            edit.afterVersion == version && edit.beforeVersion != version) return RecordResult.STALE
        val afterLengthLong = edit.beforeLength.toLong() - edit.removed.length + edit.inserted.length
        if (afterLengthLong !in 0..Int.MAX_VALUE.toLong()) {
            clear()
            return RecordResult.RESET
        }
        val afterLength = afterLengthLong.toInt()
        if (edit.beforeVersion != version || edit.beforeLength != textLength ||
            edit.afterVersion < edit.beforeVersion || edit.start !in 0..edit.beforeLength ||
            edit.removed.length > edit.beforeLength - edit.start ||
            !edit.beforeSelection.valid(edit.beforeLength) || !edit.afterSelection.valid(afterLength)) {
            return resetAfterAccepted(edit, afterLength)
        }
        if (edit.removed == edit.inserted) {
            if (edit.beforeSelection != edit.afterSelection || edit.afterVersion != version) boundary()
            version = edit.afterVersion
            return RecordResult.NO_CHANGE
        }
        if (edit.afterVersion == edit.beforeVersion) return resetAfterAccepted(edit, afterLength)
        val units = edit.removed.length.toLong() + edit.inserted.length
        if (units > maxRetainedUnits) return resetAfterAccepted(edit, afterLength)
        try {
            val next = Entry(edit.start, edit.removed, edit.inserted, edit.beforeLength, afterLength,
                edit.beforeSelection, edit.afterSelection, edit.merge)
            val previous = entries.getOrNull(cursor - 1)
            val merged = if (pending == null && mayMerge && cursor == entries.size && previous != null)
                merge(previous, next) else null
            boundary()
            while (entries.size > cursor) retainedUnits -= entries.removeAt(entries.lastIndex).units
            if (merged != null) {
                retainedUnits += merged.units - requireNotNull(previous).units
                entries[cursor - 1] = merged
            } else {
                entries.add(next)
                cursor++
                retainedUnits += next.units
            }
            while (entries.size > maxGroups || retainedUnits > maxRetainedUnits) {
                retainedUnits -= entries.removeAt(0).units
                cursor--
            }
            version = edit.afterVersion
            textLength = afterLength
            mayMerge = edit.merge != Merge.NONE
            return RecordResult.RECORDED
        } catch (_: OutOfMemoryError) {
            return resetAfterAccepted(edit, afterLength)
        }
    }

    private fun merge(old: Entry, next: Entry): Entry? {
        if (old.merge == Merge.NONE || old.merge != next.merge || old.afterLength != next.beforeLength ||
            old.afterSelection != next.beforeSelection ||
            (!old.beforeSelection.collapsed && old.merge != Merge.INSERT) || !old.afterSelection.collapsed ||
            !next.beforeSelection.collapsed || !next.afterSelection.collapsed ||
            // Limit continuous typing/deletion chunks, not admission of a larger individual edit.
            old.units + next.units > 256L ||
            old.units + next.units > maxRetainedUnits ||
            '\n' in old.removed || '\n' in old.inserted || '\n' in next.removed || '\n' in next.inserted) return null
        val start: Int
        val removed: String
        val inserted: String
        when (next.merge) {
            Merge.INSERT -> {
                // A typed selection replacement may start a run, but cannot join an earlier run.
                // Keep its exact removed text and original (possibly reversed) selection for Undo.
                if (old.inserted.isEmpty() || next.inserted.isEmpty() || next.removed.isNotEmpty() ||
                    old.start != minOf(old.beforeSelection.start, old.beforeSelection.end) ||
                    old.removed.length != maxOf(old.beforeSelection.start, old.beforeSelection.end) - old.start ||
                    old.start + old.inserted.length != next.start || old.afterSelection.start != next.start ||
                    next.afterSelection.start != next.start + next.inserted.length) return null
                start = old.start
                removed = old.removed
                inserted = old.inserted + next.inserted
            }
            Merge.BACKSPACE -> {
                if (old.inserted.isNotEmpty() || next.inserted.isNotEmpty() ||
                    next.start + next.removed.length != old.start ||
                    old.beforeSelection.start != old.start + old.removed.length || old.afterSelection.start != old.start ||
                    next.beforeSelection.start != old.start || next.afterSelection.start != next.start) return null
                start = next.start
                removed = next.removed + old.removed
                inserted = ""
            }
            Merge.FORWARD_DELETE -> {
                if (old.inserted.isNotEmpty() || next.inserted.isNotEmpty() || old.start != next.start ||
                    old.beforeSelection.start != old.start || old.afterSelection.start != old.start ||
                    next.beforeSelection.start != next.start || next.afterSelection.start != next.start) return null
                start = old.start
                removed = old.removed + next.removed
                inserted = ""
            }
            Merge.NONE -> return null
        }
        return Entry(start, removed, inserted, old.beforeLength, next.afterLength,
            old.beforeSelection, next.afterSelection, next.merge)
    }

    fun prepareReplay(owner: Owner, editVersion: Long, currentText: String, direction: Direction): ReplayTicket? {
        if (owner != this.owner || editVersion != version || pending != null || editVersion == Long.MAX_VALUE) return null
        val entry = entries.getOrNull(if (direction == Direction.UNDO) cursor - 1 else cursor) ?: return null
        val removed = if (direction == Direction.UNDO) entry.inserted else entry.removed
        val inserted = if (direction == Direction.UNDO) entry.removed else entry.inserted
        val beforeLength = if (direction == Direction.UNDO) entry.afterLength else entry.beforeLength
        val afterLength = if (direction == Direction.UNDO) entry.beforeLength else entry.afterLength
        if (currentText.length != textLength || currentText.length != beforeLength ||
            !rangeEquals(currentText, entry.start, removed)) {
            clear()
            textLength = currentText.length
            return null
        }
        return try {
            ReplayTicket(entry.start, removed, inserted,
                if (direction == Direction.UNDO) entry.beforeSelection else entry.afterSelection,
                editVersion, owner, direction, generation, cursor, beforeLength, afterLength,
                currentText)
                .also { pending = it; mayMerge = false }
        } catch (_: OutOfMemoryError) {
            clear()
            null
        }
    }

    private fun owns(ticket: ReplayTicket, owner: Owner): Boolean = pending === ticket &&
        this.owner == owner && ticket.owner == owner && ticket.generation == generation &&
        ticket.cursor == cursor && ticket.expectedVersion == version

    /**
     * Validate the accepted model String once, before selection restoration. A proof is reusable
     * only for this exact immutable String instance, owner, version and pending ticket.
     */
    fun validateReplayResult(ticket: ReplayTicket, owner: Owner, editVersionAfter: Long,
        acceptedText: String): ReplayProof? {
        if (!owns(ticket, owner)) return null
        pendingProof?.let {
            if (it.ticket === ticket && it.owner == owner && it.version == editVersionAfter &&
                it.acceptedText === acceptedText) return it
            it.release()
        }
        pendingProof = null
        if (editVersionAfter != ticket.expectedVersion + 1L || acceptedText.length != ticket.afterLength) return null
        val before = ticket.beforeText ?: return null
        val insertedEnd = ticket.start + ticket.inserted.length
        val removedEnd = ticket.start + ticket.removed.length
        for (index in acceptedText.indices) {
            val expected = when {
                index < ticket.start -> before[index]
                index < insertedEnd -> ticket.inserted[index - ticket.start]
                else -> before[index - insertedEnd + removedEnd]
            }
            if (acceptedText[index] != expected) return null
        }
        return try {
            ReplayProof(ticket, owner, editVersionAfter, acceptedText).also { pendingProof = it }
        } catch (_: OutOfMemoryError) {
            // Accepted text is already owned by the model; completion will safely clear history.
            null
        }
    }

    /**
     * Called after one normal, filtered Editable replacement was retained by the model and its
     * selection restored. A rejected replay leaves its cursor unchanged. A partial/changed replay
     * clears only this still-owned history; it never rolls back accepted text or checkpoint state.
    */
    fun completeReplay(ticket: ReplayTicket, owner: Owner, editVersionAfter: Long,
        currentText: String, selection: Selection, proof: ReplayProof?): Boolean {
        if (!owns(ticket, owner)) return false
        val accepted = proof != null && pendingProof === proof && proof.ticket === ticket &&
            proof.owner == owner && proof.version == editVersionAfter && proof.acceptedText === currentText &&
            editVersionAfter == ticket.expectedVersion + 1L && selection == ticket.selection
        if (accepted) {
            cursor += if (ticket.direction == Direction.UNDO) -1 else 1
            version = editVersionAfter
            textLength = currentText.length
            boundary()
            return true
        }
        if (editVersionAfter == ticket.expectedVersion && currentText === ticket.beforeText) {
            boundary()
            return false
        }
        clear()
        version = maxOf(version, editVersionAfter)
        textLength = currentText.length
        return false
    }

    /** Use only when no text was accepted. Accepted partial results must go through completion. */
    fun abandonReplay(ticket: ReplayTicket) {
        if (pending === ticket) boundary()
    }

    private fun rangeEquals(text: CharSequence, start: Int, expected: String): Boolean {
        if (start < 0 || start > text.length || expected.length > text.length - start) return false
        for (index in expected.indices) if (text[start + index] != expected[index]) return false
        return true
    }

}
