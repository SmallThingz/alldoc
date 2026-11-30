package app.smallthingz.alldoc.theme

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

// Opaque ARGB colors are negative; this sentinel latches an unknown ink family without a palette.
private const val MIXED_NEUTRAL_INK = 1

/** Bounded streaming recognition of closed, flat plates; never a text/image segmentation claim. */
internal class BackdropRegions(
    private val width: Int,
    private val allowNeutralColoredInk: Boolean = false,
) {
    // Optional operation-owned diagnostics. The ordinary constructor allocates no trace state.
    constructor(width: Int, allowNeutralColoredInk: Boolean, trace: Trace) : this(width, allowNeutralColoredInk) {
        this.trace = trace
    }
    private var trace: Trace? = null

    // Only the caller with authoritative empty image bounds may enable interior discovery.
    // Ordinary constructors keep their existing allocation and recognition behavior.
    constructor(width: Int, allowNeutralColoredInk: Boolean, allowEnclosedFill: Boolean,
        trace: Trace? = null) : this(width, allowNeutralColoredInk) {
        this.trace = trace
        if (allowEnclosedFill) {
            enclosed = EnclosedFillState()
        }
    }
    private var enclosed: EnclosedFillState? = null
    private class EnclosedFillState {
        // A normal candidate owns at most one provisional slot. Promoted slots cannot own one.
        val owners = IntArray(32) { NORMAL }
        val processedRows = IntArray(32) { -1 }
        val optionalRegions = BooleanArray(64)
        val byteCount get() = 128L + owners.size * 4L + processedRows.size * 4L + optionalRegions.size
    }

    /** Bounded diagnostic metadata and sample colors; snapshots are allocated only after scanning. */
    class Trace(val operationId: Long = 0L) {
        enum class Kind { BIRTH, GROW, ADMIT, DROP, PROMOTE }
        enum class Trigger { NONE, ENDPOINT, INTERIOR, EOF }
        enum class GrowthGuard { NOT_ATTEMPTED, ACCEPTED, SEED_STATE, EXTENT, CORNER, NEW_ROW_NONFLAT, ACTIVE_OVERLAP, COMPLETED_OVERLAP }
        enum class FinishGuard { NOT_ATTEMPTED, ACCEPTED, CAPACITY, HEIGHT, LAST_ROW_NONFLAT, FILL_RATIO, DETAIL_RATIO, NEUTRAL_GEOMETRY, PROVISIONAL, COLORED_INK_REQUIRED, PARENT_ACCEPTED, SUPERSEDED, ORDINARY_PRIORITY }
        enum class ColoredInkReject { NOT_APPLICABLE, VALUE_ALPHA, BACKGROUND_ALPHA, NEUTRAL_POLICY, INCOMPATIBLE_FAMILY }
        enum class InkFamilyState { NOT_APPLICABLE, EMPTY, SEEDED, MIXED_NEUTRAL }
        data class Event(val id: Int, val kind: Kind, val left: Int, val right: Int,
            val top: Int, val bottom: Int, val row: Int, val trigger: Trigger,
            val growthGuard: GrowthGuard, val finishGuard: FinishGuard,
            val coloredInkReject: ColoredInkReject, val inkFamilyState: InkFamilyState,
            val rejectedColumn: Int, val backgroundArgb: Int, val representativeArgb: Int, val rejectedArgb: Int,
            val representativeRow: Int, val representativeColumn: Int)

        private val events = IntArray(16 * 18)
        private val ids = IntArray(32)
        private val representativeRows = IntArray(32) { -1 }
        private val representativeColumns = IntArray(32) { -1 }
        var eventCount = 0; private set
        var omittedEvents = 0; private set
        var births = 0; private set
        var qualifiedSeeds = 0; private set
        var previousRowBlockedSeeds = 0; private set
        var activeOverlapBlockedSeeds = 0; private set
        var peakPending = 0; private set
        var admissions = 0; private set
        var drops = 0; private set
        var capacityClearedCandidates = 0; private set
        var transparencyClearedCandidates = 0; private set
        var finalRegions = 0; private set
        var optionalRegionEvictions = 0; private set
        var completed = false; private set
        internal var growthGuard = GROWTH_NOT_ATTEMPTED
        internal var coloredInkReject = INK_REJECT_NOT_APPLICABLE
        private var rejectedColumn = -1
        private var rejectedArgb = 0

        fun event(index: Int): Event {
            require(index in 0 until eventCount)
            val at = index * 18
            return Event(events[at], Kind.entries[events[at + 1]], events[at + 2], events[at + 3],
                events[at + 4], events[at + 5], events[at + 6], Trigger.entries[events[at + 7]],
                GrowthGuard.entries[events[at + 8]], FinishGuard.entries[events[at + 9]],
                ColoredInkReject.entries[events[at + 10]], InkFamilyState.entries[events[at + 11]],
                events[at + 12], events[at + 13], events[at + 14], events[at + 15],
                events[at + 16], events[at + 17])
        }

        internal fun birth(active: IntArray, at: Int, row: Int, pending: Int) {
            ids[at / 9] = ++births
            representativeRows[at / 9] = -1
            representativeColumns[at / 9] = -1
            peakPending = max(peakPending, pending)
            record(active, at, row, KIND_BIRTH, TRIGGER_NONE, GROWTH_NOT_ATTEMPTED, FINISH_NOT_ATTEMPTED)
        }

        internal fun grown(active: IntArray, at: Int, row: Int) {
            growthGuard = GROWTH_ACCEPTED
            record(active, at, row, KIND_GROW, TRIGGER_ENDPOINT, growthGuard, FINISH_NOT_ATTEMPTED)
        }

        internal fun promoted(active: IntArray, at: Int, row: Int) {
            record(active, at, row, KIND_PROMOTE, TRIGGER_NONE, GROWTH_NOT_ATTEMPTED, FINISH_NOT_ATTEMPTED)
        }

        internal fun terminal(active: IntArray, at: Int, row: Int, trigger: Int, guard: Int) {
            val accepted = guard == FINISH_ACCEPTED
            if (accepted) admissions++ else drops++
            record(active, at, row, if (accepted) KIND_ADMIT else KIND_DROP, trigger,
                if (trigger == TRIGGER_EOF) GROWTH_NOT_ATTEMPTED else growthGuard, guard)
        }

        internal fun removed(index: Int, last: Int) {
            ids[index] = ids[last]
            representativeRows[index] = representativeRows[last]
            representativeColumns[index] = representativeColumns[last]
        }
        internal fun representativeChanged(index: Int, row: Int, column: Int) {
            representativeRows[index] = row
            representativeColumns[index] = column
        }
        internal fun interiorRejected(column: Int, argb: Int) {
            rejectedColumn = column
            rejectedArgb = argb
        }
        internal fun seedQualified() { qualifiedSeeds++ }
        internal fun seedBlockedByPreviousRow() { previousRowBlockedSeeds++ }
        internal fun seedBlockedByActiveOverlap() { activeOverlapBlockedSeeds++ }
        internal fun capacityCleared(pending: Int) { capacityClearedCandidates += pending }
        internal fun transparencyCleared(pending: Int) { transparencyClearedCandidates += pending }
        // Admissions count historical successes; evictions explain a smaller final set,
        // including when detailed candidate events have reached their fixed budget.
        internal fun regionEvicted() { optionalRegionEvictions++ }
        internal fun complete(count: Int) { finalRegions = count; completed = true }

        private fun record(active: IntArray, at: Int, row: Int, kind: Int, trigger: Int, growth: Int, finish: Int) {
            if (eventCount == 16) { omittedEvents++; return }
            val to = eventCount++ * 18
            events[to] = ids[at / 9]; events[to + 1] = kind
            events[to + 2] = active[at]; events[to + 3] = active[at + 1]; events[to + 4] = active[at + 2]
            events[to + 5] = if (kind == KIND_BIRTH || kind == KIND_GROW) row + 1 else row
            events[to + 6] = row; events[to + 7] = trigger; events[to + 8] = growth; events[to + 9] = finish
            events[to + 12] = -1; events[to + 16] = -1; events[to + 17] = -1
            if (kind == KIND_DROP && trigger == TRIGGER_INTERIOR) {
                events[to + 10] = coloredInkReject
                events[to + 11] = when (active[at + 8]) {
                    0 -> INK_FAMILY_EMPTY
                    MIXED_NEUTRAL_INK -> INK_FAMILY_MIXED_NEUTRAL
                    else -> INK_FAMILY_SEEDED
                }
                events[to + 12] = rejectedColumn
                events[to + 13] = active[at + 3]
                events[to + 15] = rejectedArgb
                if (events[to + 11] == INK_FAMILY_SEEDED) {
                    events[to + 14] = active[at + 8]
                    events[to + 16] = representativeRows[at / 9]
                    events[to + 17] = representativeColumns[at / 9]
                }
            }
        }

        internal companion object {
            const val KIND_BIRTH = 0; const val KIND_GROW = 1; const val KIND_ADMIT = 2; const val KIND_DROP = 3; const val KIND_PROMOTE = 4
            const val TRIGGER_NONE = 0; const val TRIGGER_ENDPOINT = 1; const val TRIGGER_INTERIOR = 2; const val TRIGGER_EOF = 3
            const val GROWTH_NOT_ATTEMPTED = 0; const val GROWTH_ACCEPTED = 1; const val GROWTH_SEED_STATE = 2
            const val GROWTH_EXTENT = 3; const val GROWTH_CORNER = 4; const val GROWTH_NEW_ROW_NONFLAT = 5
            const val GROWTH_ACTIVE_OVERLAP = 6; const val GROWTH_COMPLETED_OVERLAP = 7
            const val FINISH_NOT_ATTEMPTED = 0; const val FINISH_ACCEPTED = 1; const val FINISH_CAPACITY = 2
            const val FINISH_HEIGHT = 3; const val FINISH_LAST_ROW_NONFLAT = 4; const val FINISH_FILL_RATIO = 5
            const val FINISH_DETAIL_RATIO = 6; const val FINISH_NEUTRAL_GEOMETRY = 7
            const val FINISH_PROVISIONAL = 8; const val FINISH_COLORED_INK_REQUIRED = 9
            const val FINISH_PARENT_ACCEPTED = 10; const val FINISH_SUPERSEDED = 11
            const val FINISH_ORDINARY_PRIORITY = 12
            const val INK_REJECT_NOT_APPLICABLE = 0; const val INK_REJECT_VALUE_ALPHA = 1
            const val INK_REJECT_BACKGROUND_ALPHA = 2; const val INK_REJECT_NEUTRAL_POLICY = 3
            const val INK_REJECT_INCOMPATIBLE_FAMILY = 4
            const val INK_FAMILY_EMPTY = 1; const val INK_FAMILY_SEEDED = 2; const val INK_FAMILY_MIXED_NEUTRAL = 3
        }
    }

    private val active = IntArray(32 * 9)
    private val regions = IntArray(64 * 7)
    private val previous = IntArray(width)
    private val inkRamps = arrayOfNulls<IntArray>(64)
    private var mappedInkPrepared = false
    private var pending = 0
    private var count = 0
    private var y = 0
    var transparent = false
        private set
    val isEmpty get() = count == 0
    val byteCount: Long get() = 256L + active.size * 4L + regions.size * 4L + previous.size * 4L +
        inkRamps.size * 8L + inkRamps.sumOf { if (it == null) 0L else 24L + it.size * 4L } +
        (enclosed?.byteCount ?: 0L)
    private val radius = (width / 32).coerceAtLeast(4)

    /** Project recognized page plates; a crop boundary must not reclassify a plate as paper or ink. */
    fun project(sourceHeight: Int, outputWidth: Int, outputHeight: Int,
        left: Float, top: Float, widthFraction: Float, heightFraction: Float): BackdropRegions {
        val output = BackdropRegions(outputWidth, allowNeutralColoredInk)
        output.transparent = transparent
        output.mappedInkPrepared = mappedInkPrepared
        for (index in 0 until count) {
            val at = index * 7
            val x0 = projectedEdge(regions[at], width, left, widthFraction, outputWidth, false)
            val x1 = projectedEdge(regions[at + 1], width, left, widthFraction, outputWidth, true)
            val y0 = projectedEdge(regions[at + 2], sourceHeight, top, heightFraction, outputHeight, false)
            val y1 = projectedEdge(regions[at + 3], sourceHeight, top, heightFraction, outputHeight, true)
            if (x0 >= x1 || y0 >= y1) continue
            val target = output.count++ * 7
            output.regions[target] = x0; output.regions[target + 1] = x1
            output.regions[target + 2] = y0; output.regions[target + 3] = y1
            output.regions[target + 4] = regions[at + 4]
            output.regions[target + 5] = regions[at + 5]
            output.regions[target + 6] = regions[at + 6]
            output.inkRamps[target / 7] = inkRamps[index]
        }
        return output
    }

    private fun projectedEdge(value: Int, sourceSize: Int, start: Float, fraction: Float, outputSize: Int, upper: Boolean): Int {
        return projectRasterEdge(value.toDouble() / sourceSize, 0.0, start, fraction, outputSize, upper)
    }

    fun scan(pixels: IntArray, rows: Int, checkCancelled: () -> Unit) {
        for (row in 0 until rows) {
            checkCancelled()
            val offset = row * width
            if (count == 64 && optionalRegion() < 0) {
                trace?.capacityCleared(pending)
                pending = 0
                for (x in 0 until width) if (pixels[offset + x] ushr 24 < 230) {
                    transparent = true; count = 0; return
                }
                y++
                continue
            }
            // Original candidates run first. A provisional interior cannot alter its parent;
            // it becomes ordinary work only after that parent has actually been rejected.
            val state = enclosed
            for (phase in 0 until if (state == null) 1 else 2) {
                var index = 0
                while (index < pending) {
                    if (state != null) {
                        if (state.processedRows[index] == y || (state.owners[index] >= 0) != (phase == 1)) {
                            index++; continue
                        }
                        if (state.owners[index] == PROMOTED && ordinaryOverlap(index)) {
                            dropOptional(index, Trace.FINISH_ORDINARY_PRIORITY)
                            index = 0; continue
                        }
                        state.processedRows[index] = y
                    }
                    val at = index * 9
                    var left = active[at]
                    var right = active[at + 1]
                    val color = active[at + 3]
                    var same = 0
                    var detail = 0
                    var trigger = Trace.TRIGGER_ENDPOINT
                    trace?.growthGuard = Trace.GROWTH_NOT_ATTEMPTED
                    trace?.coloredInkReject = Trace.INK_REJECT_NOT_APPLICABLE
                    var valid = pixels[offset + left] == color && pixels[offset + right - 1] == color &&
                        (left == 0 || pixels[offset + left - 1] != color) && (right == width || pixels[offset + right] != color)
                    if (!valid && expandFlatFirstRow(at, pixels, offset)) {
                        left = active[at]; right = active[at + 1]
                        valid = true
                    }
                    if (valid) for (x in left until right) {
                        val value = pixels[offset + x]
                        if (value == color) same++ else {
                            if (!ink(value, color) && !coloredInk(at, value, color, x)) {
                                trace?.interiorRejected(x, value)
                                trigger = Trace.TRIGGER_INTERIOR
                                valid = false; break
                            }
                            if (lightness(value) < 210) detail++
                        }
                    }
                    if (valid) {
                        active[at + 4] += same
                        active[at + 5] += right - left
                        active[at + 6] = if (same == right - left) 1 else 0
                        active[at + 7] += detail
                        index++
                    } else {
                        var continuation = false
                        for (x in left until right) if (pixels[offset + x] == color) { continuation = true; break }
                        val guard = if (!continuation) finish(at, trigger) else {
                            trace?.terminal(active, at, y, trigger, Trace.FINISH_NOT_ATTEMPTED)
                            Trace.FINISH_NOT_ATTEMPTED
                        }
                        retireCandidate(index, guard)
                        // Compaction may move a processed parent or an unprocessed promoted
                        // child behind this cursor. The row stamp prevents a second scan.
                        if (state != null) index = 0
                    }
                }
            }
            var left = 0
            while (left < width) {
                val color = pixels[offset + left]
                if (color ushr 24 < 230) {
                    trace?.transparencyCleared(pending)
                    transparent = true; pending = 0; count = 0; return
                }
                var right = left + 1
                while (right < width && pixels[offset + right] == color) right++
                if ((pending < 32 || optionalSlot() >= 0) && right - left >= radius * 2 && backdrop(color)) {
                    trace?.seedQualified()
                    var clear = true
                    if (y > 0) for (x in left until right) if (previous[x] == color) {
                        trace?.seedBlockedByPreviousRow()
                        clear = false; break
                    }
                    var owner = NORMAL
                    if (clear) {
                        var overlaps = false
                        var ordinaryOverlap = false
                        for (candidate in 0 until pending) {
                            val at = candidate * 9
                            if (left < active[at + 1] && right > active[at]) {
                                overlaps = true
                                if (state == null || state.owners[candidate] == NORMAL) ordinaryOverlap = true
                            }
                        }
                        if (overlaps && state != null && !ordinaryOverlap) {
                            // A baseline seed has priority over optional work after its
                            // original geometric eligibility has been established.
                            var candidate = 0
                            while (candidate < pending) {
                                val at = candidate * 9
                                if (state.owners[candidate] == PROMOTED && left < active[at + 1] && right > active[at])
                                    dropOptional(candidate, Trace.FINISH_ORDINARY_PRIORITY)
                                else candidate++
                            }
                            overlaps = false
                            for (candidate in 0 until pending) {
                                val at = candidate * 9
                                if (left < active[at + 1] && right > active[at]) { overlaps = true; break }
                            }
                        }
                        if (overlaps) {
                            owner = if (count < 64) enclosedOwner(left, right, color, pixels, offset) else -1
                            if (owner < 0) {
                                trace?.seedBlockedByActiveOverlap()
                                clear = false
                            }
                        }
                    }
                    if (clear) {
                        if (owner >= 0) {
                            val old = alternateOf(owner)
                            if (old >= 0) {
                                // A sampled stroke fringe may precede the true flat fill.
                                // Replace only the uncommitted interior, never the parent.
                                // A later invalid decoration can lose this optional discovery;
                                // the original parent's recognition is still preserved.
                                val last = pending - 1
                                dropOptional(old, Trace.FINISH_SUPERSEDED)
                                if (owner == last) owner = old
                            } else if (pending == 32) {
                                trace?.seedBlockedByActiveOverlap()
                                clear = false
                            }
                        } else if (pending == 32) {
                            // Optional work, including promoted but unfinished interiors,
                            // must never deny an ordinary candidate a slot.
                            dropOptional(optionalSlot(), Trace.FINISH_CAPACITY)
                        }
                        if (clear) birth(left, right, color, owner)
                    }
                }
                left = right
            }
            pixels.copyInto(previous, 0, offset, offset + width)
            y++
        }
    }

    private fun birth(left: Int, right: Int, color: Int, owner: Int) {
        val index = pending++
        val at = index * 9
        active[at] = left; active[at + 1] = right; active[at + 2] = y; active[at + 3] = color
        active[at + 4] = right - left; active[at + 5] = right - left; active[at + 6] = 1; active[at + 7] = 0; active[at + 8] = 0
        enclosed?.let { it.owners[index] = owner; it.processedRows[index] = y }
        trace?.birth(active, at, y, pending)
    }

    private fun optionalSlot(): Int {
        val state = enclosed ?: return -1
        for (index in pending - 1 downTo 0) if (state.owners[index] != NORMAL) return index
        return -1
    }

    private fun alternateOf(parent: Int): Int {
        val state = enclosed ?: return -1
        for (index in 0 until pending) if (state.owners[index] == parent) return index
        return -1
    }

    private fun enclosedOwner(left: Int, right: Int, color: Int, pixels: IntArray, offset: Int): Int {
        val state = enclosed ?: return -1
        if (color ushr 24 != 255) return -1
        var parent = -1
        for (index in 0 until pending) {
            val at = index * 9
            if (left >= active[at + 1] || right <= active[at]) continue
            if (state.owners[index] == NORMAL) {
                if (parent >= 0 || left <= active[at] || right >= active[at + 1]) return -1
                parent = index
            }
        }
        if (parent < 0) return -1
        for (index in 0 until pending) {
            if (index == parent) continue
            val at = index * 9
            if (state.owners[index] == parent) {
                // Check the owned alternate even when disjoint: lateral replacement
                // would violate the strictly narrowing, one-alternate contract.
                if (left <= active[at] || right >= active[at + 1]) return -1
            } else if (left < active[at + 1] && right > active[at]) return -1
        }
        val at = parent * 9
        val background = active[at + 3]
        if (background ushr 24 != 255 || !ink(background, color)) return -1
        val representative = active[at + 8]
        if (representative != 0 && (representative == MIXED_NEUTRAL_INK ||
                DocumentColors.inkCoverage(representative, background, color) < 0)) return -1
        if (pixels[offset + active[at]] != background || pixels[offset + active[at + 1] - 1] != background) return -1
        if (!frameCompatible(pixels, offset, active[at], left, background, color) ||
            !frameCompatible(pixels, offset, right, active[at + 1], background, color)) return -1
        for (region in 0 until count) {
            val other = region * 7
            if (y < regions[other + 3] && y + 1 > regions[other + 2] &&
                left < regions[other + 1] && right > regions[other]) return -1
        }
        return parent
    }

    private fun frameCompatible(pixels: IntArray, offset: Int, left: Int, right: Int, background: Int, fill: Int): Boolean {
        for (x in left until right) {
            val value = pixels[offset + x]
            if (value ushr 24 != 255 || DocumentColors.inkCoverage(value, background, fill) < 0) return false
        }
        return true
    }

    private fun ordinaryOverlap(index: Int): Boolean {
        val state = enclosed ?: return false
        val at = index * 9
        for (candidate in 0 until pending) {
            val other = candidate * 9
            if (candidate != index && state.owners[candidate] == NORMAL &&
                active[at] < active[other + 1] && active[at + 1] > active[other]) return true
        }
        for (region in 0 until count) {
            val other = region * 7
            if (!state.optionalRegions[region] && active[at + 2] < regions[other + 3] && y > regions[other + 2] &&
                active[at] < regions[other + 1] && active[at + 1] > regions[other]) return true
        }
        return false
    }

    private fun optionalRegion(): Int {
        val state = enclosed ?: return -1
        for (index in count - 1 downTo 0) if (state.optionalRegions[index]) return index
        return -1
    }

    private fun removeOptionalRegion(index: Int) {
        val last = --count
        trace?.regionEvicted()
        regions.copyInto(regions, index * 7, last * 7, last * 7 + 7)
        inkRamps[index] = inkRamps[last]; inkRamps[last] = null
        enclosed?.let { it.optionalRegions[index] = it.optionalRegions[last]; it.optionalRegions[last] = false }
    }

    private fun removeOptionalRegions(left: Int, right: Int, top: Int, bottom: Int) {
        val state = enclosed ?: return
        var index = 0
        while (index < count) {
            val at = index * 7
            if (state.optionalRegions[index] && top < regions[at + 3] && bottom > regions[at + 2] &&
                left < regions[at + 1] && right > regions[at]) removeOptionalRegion(index)
            else index++
        }
    }

    private fun dropOptional(index: Int, guard: Int) {
        trace?.growthGuard = Trace.GROWTH_NOT_ATTEMPTED
        trace?.terminal(active, index * 9, y, Trace.TRIGGER_NONE, guard)
        removeCandidate(index)
    }

    private fun retireCandidate(index: Int, guard: Int) {
        var target = index
        val state = enclosed
        val alternate = if (state?.owners?.get(index) == NORMAL) alternateOf(index) else -1
        if (alternate >= 0) {
            if (guard != Trace.FINISH_ACCEPTED && guard != Trace.FINISH_CAPACITY && count < 64) {
                state!!.owners[alternate] = PROMOTED
                trace?.promoted(active, alternate * 9, y)
            } else {
                val last = pending - 1
                dropOptional(alternate, if (guard == Trace.FINISH_ACCEPTED) Trace.FINISH_PARENT_ACCEPTED else Trace.FINISH_CAPACITY)
                if (target == last) target = alternate
            }
        }
        removeCandidate(target)
    }

    private fun removeCandidate(index: Int) {
        val last = --pending
        trace?.removed(index, last)
        active.copyInto(active, index * 9, last * 9, last * 9 + 9)
        enclosed?.let { state ->
            state.owners[index] = state.owners[last]
            state.processedRows[index] = state.processedRows[last]
            for (candidate in 0 until pending) if (state.owners[candidate] == last) state.owners[candidate] = index
            state.owners[last] = NORMAL
            state.processedRows[last] = -1
        }
    }

    // Resampling can leave a one-byte corner fringe on the first otherwise flat row.
    // Keep the original birth row: a later or repeated widening is still rejected.
    private fun expandFlatFirstRow(at: Int, pixels: IntArray, offset: Int): Boolean {
        val left = active[at]
        val right = active[at + 1]
        val color = active[at + 3]
        if (y != active[at + 2] + 1 || color ushr 24 != 255 ||
            active[at + 4] != right - left || active[at + 5] != right - left ||
            active[at + 6] != 1 || active[at + 7] != 0 || active[at + 8] != 0) return growthRejected(Trace.GROWTH_SEED_STATE)
        val first = if (left > 0 && pixels[offset + left - 1] == color) left - 1 else left
        val last = if (right < width && pixels[offset + right] == color) right + 1 else right
        if (first == left && last == right ||
            first > 0 && pixels[offset + first - 1] == color ||
            last < width && pixels[offset + last] == color) return growthRejected(Trace.GROWTH_EXTENT)
        if (first < left && !quantizedCorner(previous[first], color) ||
            last > right && !quantizedCorner(previous[last - 1], color)) return growthRejected(Trace.GROWTH_CORNER)
        for (x in first until last) if (pixels[offset + x] != color) return growthRejected(Trace.GROWTH_NEW_ROW_NONFLAT)
        val owner = enclosed?.owners?.get(at / 9) ?: NORMAL
        if (owner >= 0 && (first <= active[owner * 9] || last >= active[owner * 9 + 1]))
            return growthRejected(Trace.GROWTH_ACTIVE_OVERLAP)
        for (candidate in 0 until pending) {
            val other = candidate * 9
            val related = owner == candidate || enclosed?.owners?.get(candidate) == at / 9
            if (other != at && !related && first < active[other + 1] && last > active[other] &&
                !(owner == NORMAL && enclosed?.owners?.get(candidate) == PROMOTED))
                return growthRejected(Trace.GROWTH_ACTIVE_OVERLAP)
        }
        // Another candidate may have finished earlier in this row. Its previous-row
        // pixels remain owned even though it has already left the active array.
        for (region in 0 until count) {
            val other = region * 7
            if (active[at + 2] < regions[other + 3] && y + 1 > regions[other + 2] &&
                first < regions[other + 1] && last > regions[other] &&
                !(owner == NORMAL && enclosed?.optionalRegions?.get(region) == true))
                return growthRejected(Trace.GROWTH_COMPLETED_OVERLAP)
        }
        // The ordinary growth is now proven. Optional pending work yields on its next
        // processing/admission check; finalized optional masks can be removed immediately.
        if (owner == NORMAL) removeOptionalRegions(first, last, active[at + 2], y + 1)
        active[at] = first; active[at + 1] = last
        if (first < left) includeCorner(at, previous[first], color)
        if (last > right) includeCorner(at, previous[last - 1], color)
        trace?.grown(active, at, y)
        return true
    }

    private fun growthRejected(guard: Int): Boolean {
        trace?.growthGuard = guard
        return false
    }

    private fun quantizedCorner(value: Int, color: Int): Boolean {
        if (value ushr 24 != 255) return false
        for (shift in 16 downTo 0 step 8)
            if (abs((value ushr shift and 255) - (color ushr shift and 255)) > 1) return false
        return true
    }

    private fun includeCorner(at: Int, value: Int, color: Int) {
        active[at + 5]++
        if (value == color) active[at + 4]++ else if (lightness(value) < 210) active[at + 7]++
    }

    fun finish() {
        val state = enclosed
        if (state == null) {
            for (index in 0 until pending) finish(index * 9, Trace.TRIGGER_EOF)
            pending = 0
        } else while (pending > 0) {
            var index = 0
            while (index < pending && state.owners[index] >= 0) index++
            if (index == pending) index = 0
            retireCandidate(index, finish(index * 9, Trace.TRIGGER_EOF))
        }
        enclosed = null
        trace?.complete(count)
        // The recognized regions may be cached, but diagnostics belong only to this scan.
        trace = null
    }

    private fun finish(at: Int, trigger: Int): Int {
        val columns = active[at + 1] - active[at]
        val rows = y - active[at + 2]
        val total = active[at + 5]
        val neutral = chroma(active[at + 3]) <= 40
        val origin = enclosed?.owners?.get(at / 9) ?: NORMAL
        // Small/thin neutral rectangles can be ordinary glyph strokes or rules, not paper.
        val guard = when {
            count == 64 && (origin != NORMAL || optionalRegion() < 0) -> Trace.FINISH_CAPACITY
            rows < radius -> Trace.FINISH_HEIGHT
            active[at + 6] == 0 -> Trace.FINISH_LAST_ROW_NONFLAT
            active[at + 4].toLong() * 5 < total.toLong() * 3 -> Trace.FINISH_FILL_RATIO
            active[at + 7].toLong() * 5 > total -> Trace.FINISH_DETAIL_RATIO
            neutral && (total.toLong() * 32 < width.toLong() * width || columns > rows * 8 || rows > columns * 8) -> Trace.FINISH_NEUTRAL_GEOMETRY
            origin >= 0 -> Trace.FINISH_PROVISIONAL
            origin == PROMOTED && ordinaryOverlap(at / 9) -> Trace.FINISH_ORDINARY_PRIORITY
            origin == PROMOTED && (active[at + 8] == 0 || active[at + 8] == MIXED_NEUTRAL_INK) -> Trace.FINISH_COLORED_INK_REQUIRED
            else -> Trace.FINISH_ACCEPTED
        }
        trace?.terminal(active, at, y, trigger, guard)
        if (guard != Trace.FINISH_ACCEPTED) return guard
        if (origin == NORMAL) {
            removeOptionalRegions(active[at], active[at + 1], active[at + 2], y)
            if (count == 64) removeOptionalRegion(optionalRegion())
        }
        val regionIndex = count++
        enclosed?.optionalRegions?.set(regionIndex, origin != NORMAL)
        val to = regionIndex * 7
        regions[to] = active[at]; regions[to + 1] = active[at + 1]; regions[to + 2] = active[at + 2]
        regions[to + 3] = y
        regions[to + 5] = active[at + 3]
        regions[to + 6] = if (active[at + 8] == MIXED_NEUTRAL_INK) 0 else active[at + 8]
        val kind = if (neutral) 1 else if (active[at + 8] != 0) 0 else if (chroma(active[at + 3]) <= 96 && lightness(active[at + 3]) < 96) 2 else 0
        regions[to + 4] = kind or if (origin == PROMOTED) MAPPED_INK else 0
        return guard
    }

    /** Default masks describe recognition; preservation-only masks exclude enclosed ink roles. */
    fun masks(top: Int, rows: Int, all: LongArray, neutral: LongArray, muted: LongArray? = null,
        preserveOnly: Boolean = false): Boolean {
        all.fill(0L); neutral.fill(0L); muted?.fill(0L)
        var present = false
        for (index in 0 until count) {
            val at = index * 7
            if (preserveOnly && regions[at + 4] and MAPPED_INK != 0) continue
            val kind = regions[at + 4] and KIND_MASK
            val first = max(top, regions[at + 2])
            val last = min(top + rows, regions[at + 3])
            if (first >= last) continue
            present = true
            for (row in first until last) {
                val start = (row - top) * width + regions[at]
                val end = (row - top) * width + regions[at + 1]
                mark(all, start, end)
                if (kind == 1) mark(neutral, start, end)
                if (kind == 2 && muted != null) mark(muted, start, end)
            }
        }
        return present
    }

    /** A null theme preserves the existing source-space detector/test contract. */
    fun prepareInk(theme: PixelTheme? = null) {
        // Any supplied theme requests final-output semantics; unsupported policies keep null ramps.
        mappedInkPrepared = theme != null
        for (index in 0 until count) {
            val at = index * 7
            val ink = regions[at + 6]
            if (ink == 0) {
                inkRamps[index] = null
                continue
            }
            val paper = regions[at + 5]
            val mapped = mappedInkPrepared && regions[at + 4] and MAPPED_INK != 0
            var previous = 0
            while (previous < index && (regions[previous * 7 + 6] != ink || regions[previous * 7 + 5] != paper ||
                    (mappedInkPrepared && regions[previous * 7 + 4] and MAPPED_INK != 0) != mapped)) previous++
            // Ramps and proven null results share only the same pair AND output space.
            inkRamps[index] = if (previous < index) inkRamps[previous]
                else if (mapped) DocumentColors.mappedInkRamp(ink, paper, requireNotNull(theme))
                else DocumentColors.inkRamp(ink, paper)
        }
    }

    /** Correct identified opaque lettering; weak antialias edges keep at least their original contrast. */
    fun adaptInk(pixels: IntArray, offset: Int, y: Int, images: LongArray?) {
        for (index in 0 until count) {
            val at = index * 7
            if (mappedInkPrepared && regions[at + 4] and MAPPED_INK != 0) continue
            val ink = regions[at + 6]
            val ramp = inkRamps[index] ?: continue
            if (y < regions[at + 2] || y >= regions[at + 3]) continue
            val paper = regions[at + 5]
            for (x in regions[at] until regions[at + 1]) {
                val pixel = offset + x
                if (pixels[pixel] ushr 24 != 255 || images != null && PixelTheme.marked(images, pixel)) continue
                val coverage = DocumentColors.inkCoverage(pixels[pixel], paper, ink)
                if (coverage > 0) pixels[pixel] = (pixels[pixel] and -0x1000000) or
                    (ramp[coverage] and 0x00ffffff)
            }
        }
    }

    /** Write final themed ink into the existing row-local override buffer, never into source pixels.
     * Coverage uses the original pair; unmatched/fill/shadow pixels keep ordinary mapping. */
    fun writeMappedInk(pixels: IntArray, offset: Int, y: Int, images: LongArray?, colors: IntArray,
        shadow: IntArray? = null) {
        if (!mappedInkPrepared) return
        for (index in 0 until count) {
            val at = index * 7
            if (regions[at + 4] and MAPPED_INK == 0 || y < regions[at + 2] || y >= regions[at + 3]) continue
            val ramp = inkRamps[index] ?: continue
            val paper = regions[at + 5]
            val ink = regions[at + 6]
            for (x in regions[at] until regions[at + 1]) {
                val pixel = offset + x
                if (pixels[pixel] ushr 24 != 255 || images != null && PixelTheme.marked(images, pixel) ||
                    shadow != null && shadow[pixel] ushr 24 > 0) continue
                val coverage = DocumentColors.inkCoverage(pixels[pixel], paper, ink)
                if (coverage > 0) colors[x] = ramp[coverage]
            }
        }
    }

    private fun coloredInk(at: Int, value: Int, background: Int, column: Int): Boolean {
        if (value ushr 24 != 255) return coloredInkRejected(Trace.INK_REJECT_VALUE_ALPHA)
        if (background ushr 24 != 255) return coloredInkRejected(Trace.INK_REJECT_BACKGROUND_ALPHA)
        if (chroma(background) <= 40 && !allowNeutralColoredInk) return coloredInkRejected(Trace.INK_REJECT_NEUTRAL_POLICY)
        val ink = active[at + 8]
        if (ink == MIXED_NEUTRAL_INK || ink == value) return true
        if (ink == 0 || DocumentColors.inkCoverage(ink, background, value) >= 0) {
            active[at + 8] = value
            trace?.representativeChanged(at / 9, y, column)
            return true
        }
        if (DocumentColors.inkCoverage(value, background, ink) >= 0) return true
        if (chroma(background) <= 40 && allowNeutralColoredInk) {
            // Complete image bounds protect photos. Keep dark paper with mixed vector ink,
            // but leave all its colors untouched when one AA family cannot be established.
            active[at + 8] = MIXED_NEUTRAL_INK
            return true
        }
        // Both existing coverage checks rejected this already-seeded family.
        return coloredInkRejected(Trace.INK_REJECT_INCOMPATIBLE_FAMILY)
    }

    private fun coloredInkRejected(reason: Int): Boolean {
        trace?.coloredInkReject = reason
        return false
    }

    private fun backdrop(value: Int): Boolean {
        val chroma = chroma(value)
        val light = lightness(value)
        return if (chroma <= 40) light < 96 else chroma > 96 || light < 160
    }

    private fun ink(value: Int, background: Int): Boolean {
        if (value ushr 24 < 230) return false
        val spread = chroma(value)
        if (spread <= 40) return true
        val baseSpread = chroma(background)
        if (baseSpread <= 40 || spread > baseSpread + 3) return false
        val low = min(value ushr 16 and 255, min(value ushr 8 and 255, value and 255))
        val baseLow = min(background ushr 16 and 255, min(background ushr 8 and 255, background and 255))
        val neutralOffset = low * baseSpread - baseLow * spread
        if (neutralOffset < -3 * baseSpread || neutralOffset > 255 * (baseSpread - spread) + 3 * baseSpread) return false
        for (shift in 16 downTo 0 step 8) if (abs(((value ushr shift and 255) - low) * baseSpread -
                ((background ushr shift and 255) - baseLow) * spread) > baseSpread * 3) return false
        return true
    }

    private fun chroma(value: Int): Int {
        val r = value ushr 16 and 255; val g = value ushr 8 and 255; val b = value and 255
        return max(r, max(g, b)) - min(r, min(g, b))
    }
    private fun lightness(value: Int) = (54 * (value ushr 16 and 255) + 183 * (value ushr 8 and 255) + 19 * (value and 255)) ushr 8

    private fun mark(mask: LongArray, start: Int, end: Int) {
        var index = start
        while (index < end) {
            val size = min(64 - (index and 63), end - index)
            val bits = if (size == 64) -1L else ((1L shl size) - 1) shl (index and 63)
            mask[index ushr 6] = mask[index ushr 6] or bits
            index += size
        }
    }
    private companion object {
        const val NORMAL = -1
        const val PROMOTED = -2
        const val KIND_MASK = 3
        const val MAPPED_INK = 4
    }

}
