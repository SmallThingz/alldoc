package app.smallthingz.alldoc.engine

import java.io.IOException
import org.json.JSONArray

/** Math copy punctuation describes relationships between selected painted atoms. It has no hit box. */
class MathSelectionStructure private constructor(private val groups: List<Group>, private val breaks: IntArray, private val rows: IntArray, internal val groupCount: Int,
    private val spans: List<Span> = emptyList()) {
    private class Span(val start: Int, val text: String, val structure: MathSelectionStructure) {
        val end get() = start + text.length
    }
    internal val spanCount get() = spans.size
    internal fun containsAtom(offset: Int) = spans.any { offset in it.start until it.end }
    internal val retainedUnits: Int get() = groupCount * 64 + (breaks.size + rows.size) * 2 + spans.sumOf { 32 + it.text.length + it.structure.retainedUnits }

    private data class Group(val kind: String, val start: Int, val split: Int, val lowerEnd: Int, val end: Int,
        val children: ArrayList<Group> = ArrayList())

    /** Complete measured fraction body, not just selected atoms or a page-wide bottom. */
    internal fun leadingFractionBounds(offset: Int, atoms: List<TextBox>): TextBox? {
        fun range(structure: MathSelectionStructure, at: Int, base: Int = 0): IntRange? {
            val span = structure.spans.firstOrNull { at in it.start until it.end }
            if (span != null) return range(span.structure, at - span.start, base + span.start)
            fun find(groups: List<Group>): IntRange? {
                for (group in groups) {
                    if (at !in group.start until group.end) continue
                    if (group.kind == "fraction" && at < group.split) return (base + group.start) until (base + group.end)
                    return find(group.children)
                }
                return null
            }
            return find(structure.groups)
        }
        val selected = range(this, offset) ?: return null
        var cursor = selected.first
        var left = Float.POSITIVE_INFINITY
        var top = Float.POSITIVE_INFINITY
        var right = Float.NEGATIVE_INFINITY
        var bottom = Float.NEGATIVE_INFINITY
        for (atom in atoms) {
            if (atom.end <= selected.first || atom.start > selected.last) continue
            if (atom.start != cursor || atom.end <= atom.start || atom.end > selected.last + 1 ||
                !atom.left.isFinite() || !atom.top.isFinite() || !atom.right.isFinite() || !atom.bottom.isFinite() ||
                atom.left >= atom.right || atom.top >= atom.bottom) return null
            cursor = atom.end
            left = minOf(left, atom.left); top = minOf(top, atom.top)
            right = maxOf(right, atom.right); bottom = maxOf(bottom, atom.bottom)
        }
        return if (cursor == selected.last + 1) TextBox(selected.first, cursor, left, top, right, bottom, false) else null
    }

    internal fun sameCopyRules(other: MathSelectionStructure?): Boolean = this === other || other != null &&
        groups == other.groups && breaks.contentEquals(other.breaks) && rows.contentEquals(other.rows) &&
        spans.size == other.spans.size && spans.indices.all { i ->
            val a = spans[i]
            val b = other.spans[i]
            a.start == b.start && a.text == b.text && a.structure.sameCopyRules(b.structure)
        }

    internal fun copy(text: String, start: Int, end: Int): String {
        if (spans.isNotEmpty()) return buildString {
            var cursor = start
            for (span in spans) {
                if (span.end <= cursor) continue
                if (span.start >= end) break
                if (cursor < span.start) append(text, cursor, span.start)
                append(span.structure.copy(span.text, maxOf(start, span.start)-span.start, minOf(end, span.end)-span.start))
                cursor = minOf(end, span.end)
            }
            append(text, cursor, end)
        }
        if (rows.isEmpty()) return sequence(text, groups, start, end)
        return buildString {
            var from = start
            for (cut in rows) {
                if (cut <= start) continue
                if (cut >= end) break
                append(sequence(text, groups, from, cut))
                append('\n')
                from = cut
            }
            append(sequence(text, groups, from, end))
        }
    }

    private fun sequence(text: String, groups: List<Group>, start: Int, end: Int): String = buildString {
        var cursor = start
        fun factor(code: Int): Boolean = Character.isLetterOrDigit(code) || code == '∫'.code || code == '∑'.code || code == '∞'.code || code == '√'.code
        fun beginsFactor(code: Int) = factor(code) || code == '('.code
        fun endsFactor(code: Int) = factor(code) || code == ')'.code
        fun boundary(offset: Int, next: Int) {
            if (isNotEmpty() && (breaks.binarySearch(offset) >= 0 ||
                endsFactor(Character.codePointBefore(this, length)) && beginsFactor(next))) append(' ')
        }
        fun raw(left: Int, right: Int) {
            boundary(left, text.codePointAt(left))
            var from = left
            var index = breaks.binarySearch(left + 1).let { if (it < 0) -it - 1 else it }
            while (index < breaks.size && breaks[index] < right) {
                val cut = breaks[index++]
                append(text, from, cut)
                append(' ')
                from = cut
            }
            append(text, from, right)
        }
        for (group in groups) {
            if (group.end <= cursor) continue
            if (group.start >= end) break
            if (cursor < group.start) {
                raw(cursor, group.start)
            }
            val selected = selectedGroup(text, group, maxOf(cursor, group.start), minOf(end, group.end))
            if (selected.isNotEmpty()) {
                val adjacentFactor = group.kind == "fraction" && cursor < group.split && end > group.split &&
                    ((isNotEmpty() && endsFactor(Character.codePointBefore(this, length))) ||
                        (group.end < end && beginsFactor(text.codePointAt(group.end))))
                val value = if (adjacentFactor) "($selected)" else selected
                boundary(maxOf(cursor, group.start), value.codePointAt(0))
                append(value)
            }
            cursor = minOf(end, group.end)
        }
        if (cursor < end) raw(cursor, end)
    }

    private fun selectedGroup(text: String, group: Group, start: Int, end: Int): String {
        fun part(left: Int, right: Int): String {
            val a = maxOf(start, left)
            val b = minOf(end, right)
            return if (a >= b) "" else sequence(text, group.children, a, b)
        }
        fun operand(value: String): String = if (value.codePointCount(0, value.length) == 1 || value.all { it in '0'..'9' })
            value else "($value)"
        val base = part(group.start, group.split)
        val lower = part(group.split, group.lowerEnd)
        val upper = part(group.lowerEnd, group.end)
        if (base.isEmpty() && lower.isEmpty()) return upper
        if (base.isEmpty() && upper.isEmpty()) return lower
        if (lower.isEmpty() && upper.isEmpty()) return base
        if (group.kind == "radical") return "√${operand(lower)}"
        if (group.kind == "fraction") return "${operand(base)}/${operand(lower)}"
        return buildString {
            if (base.isNotEmpty()) append(operand(base))
            if (lower.isNotEmpty()) { append('_'); append(operand(lower)) }
            if (upper.isNotEmpty()) { append('^'); append(operand(upper)) }
        }
    }

    internal companion object {
        fun readSpans(values: JSONArray, text: String, atoms: List<TextBox>): MathSelectionStructure {
            fun invalid(): Nothing = throw IOException("Invalid embedded math occurrence")
            if (values.length() !in 1..16) invalid()
            val spans = ArrayList<Span>()
            for (i in 0 until values.length()) {
                val row = values.optJSONObject(i) ?: invalid()
                val start = row.opt("start") as? Int ?: invalid()
                val end = row.opt("end") as? Int ?: invalid()
                if (start !in 0 until end || end > text.length || (spans.lastOrNull()?.end ?: -1) >= start ||
                    start > 0 && text[start-1] != '\n' || end < text.length && text[end] != '\n') invalid()
                val raw = text.substring(start, end)
                if (raw.length > 32 || '\n' in raw) invalid()
                val local = atoms.filter { it.end > start && it.start < end }
                if (local.size !in 1..16 || local.first().start != start || local.last().end != end) invalid()
                val structure = read(row.optJSONArray("mathGroups") ?: invalid(), row.optJSONArray("mathBreaks") ?: invalid(), raw,
                    local.map { it.copy(start = it.start-start, end = it.end-start) })
                spans.add(Span(start, raw, structure))
            }
            return MathSelectionStructure(emptyList(), IntArray(0), IntArray(0), 0, spans)
        }

        fun read(value: JSONArray, breakValues: JSONArray, text: String, atoms: List<TextBox>, rowValues: JSONArray? = null): MathSelectionStructure {
            fun invalid(): Nothing = throw IOException("Invalid measured math structure")
            if (value.length() > 512 || atoms.size !in 1..2048) invalid()
            val boundaries = HashSet<Int>()
            var cursor = 0
            for (atom in atoms) {
                if (atom.start != cursor || atom.resolvedRtl != false || text.codePointCount(atom.start, atom.end) != 1) invalid()
                boundaries.add(atom.start)
                cursor = atom.end
            }
            if (cursor != text.length) invalid()
            boundaries.add(cursor)
            fun cuts(values: JSONArray?): IntArray {
                if (values == null) return IntArray(0)
                if (values.length() >= atoms.size) invalid()
                val cuts = IntArray(values.length())
                for (index in cuts.indices) {
                    val cut = values.opt(index) as? Int ?: invalid()
                    if (cut !in 1 until cursor || cut !in boundaries || index > 0 && cut <= cuts[index - 1]) invalid()
                    cuts[index] = cut
                }
                return cuts
            }
            val breaks = cuts(breakValues)
            val rows = cuts(rowValues)
            if (rows.any { breaks.binarySearch(it) >= 0 }) invalid()
            val records = ArrayList<Group>(value.length())
            for (i in 0 until value.length()) {
                val row = value.optJSONObject(i) ?: invalid()
                fun offset(key: String): Int {
                    val offset = row.opt(key) as? Int ?: invalid()
                    if (offset !in boundaries) invalid()
                    return offset
                }
                val kind = row.optString("kind")
                if (kind !in setOf("fraction", "scripts", "limits", "radical")) invalid()
                val twoParts = kind == "fraction" || kind == "radical"
                val a = offset("start")
                val b = offset(if (twoParts) "split" else "baseEnd")
                val d = offset("end")
                val c = if (twoParts) d else offset("lowerEnd")
                if (a >= b || b > c || c > d || b >= d) invalid()
                if (kind == "radical" && (b != a + 1 || text[a] != '√')) invalid()
                val afterStart = rows.binarySearch(a).let { if (it >= 0) it + 1 else -it - 1 }
                if (afterStart < rows.size && rows[afterStart] < d) invalid()
                records.add(Group(kind, a, b, c, d))
            }
            records.sortWith(compareBy<Group> { it.start }.thenByDescending { it.end })
            val roots = ArrayList<Group>()
            val stack = ArrayDeque<Group>()
            for (group in records) {
                while (stack.isNotEmpty() && stack.last().end <= group.start) stack.removeLast()
                val parent = stack.lastOrNull()
                if (parent == null) roots.add(group) else {
                    if (group.end > parent.end || group.start == parent.start && group.end == parent.end ||
                        group.start < parent.split && group.end > parent.split ||
                        group.start < parent.lowerEnd && group.end > parent.lowerEnd) invalid()
                    parent.children.add(group)
                }
                if (stack.size >= 32) invalid()
                stack.addLast(group)
            }
            return MathSelectionStructure(roots, breaks, rows, records.size)
        }
    }
}
