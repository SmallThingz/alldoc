package app.smallthingz.alldoc.engine

import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/** Immutable request and process-local cache identity. Null is the unchanged Original route. */
internal data class DiagramReaderPaper(val paper: Int, val ink: Int) {
    fun wire(): String = JSONObject().put("version", 1).put("paper", rgb(paper)).put("ink", rgb(ink)).toString()
    private fun rgb(color: Int) = JSONArray(listOf(color ushr 16 and 255, color ushr 8 and 255, color and 255))
    companion object {
        fun from(settings: ThemeSettings?): DiagramReaderPaper? {
            val value = settings?.normalized() ?: return null
            if (value.mode != ReadingMode.ADAPTIVE || value.imageTreatment !in setOf(ImageTreatment.AUTO, ImageTreatment.KEEP)) return null
            val palette = DocumentColors.palette(value)
            return DiagramReaderPaper(palette.background, palette.foreground).takeIf {
                it.paper ushr 24 == 255 && it.ink ushr 24 == 255 &&
                    DocumentColors.luminance(it.ink) > DocumentColors.luminance(it.paper) &&
                    DocumentColors.contrast(it.paper, it.ink) >= 4.5
            }
        }
    }
}

/** One selection-capable layout owns fit, detail and Copy for a bounded dark request.
 * This is only a routing scope, never paint authority: the producer still proves ownership.
 */
internal data class DiagramReaderCohort(val selection: DiagramSelectionMode, val paper: DiagramReaderPaper?) {
    companion object {
        fun resolve(source: String, engine: String, selection: DiagramSelectionMode,
            paper: DiagramReaderPaper?): DiagramReaderCohort {
            if (paper == null) return DiagramReaderCohort(selection, null)
            val bounded = when (engine) {
                "dot" -> true
                "mermaid" -> source.trimStart().lineSequence().firstOrNull()?.trimEnd() in
                    setOf("flowchart LR", "flowchart TB", "flowchart TD") && !source.contains("%%{")
                else -> false
            }
            return if (bounded) DiagramReaderCohort(DiagramSelectionMode.SELECTION, paper)
                else DiagramReaderCohort(selection, null)
        }
    }
}

/** Validates all edits before allocating a privately owned painted image. Never edits its input. */
internal object DiagramReaderPaint {
    const val VERSION = 1
    const val MERMAID_POLICY = "generated-flowchart-opaque-v1"
    const val DOT_POLICY = "generated-stock-dot-opaque-v1"
    private const val CSS_SHA = "8c7fd080c8010686120353e06a59afc601fa3ced0197ccdcbfa2903fffb5af2b"
    private const val SVG_NS = "http://www.w3.org/2000/svg"
    private const val MAX_BYTES = 256 * 1024
    private class Declined : RuntimeException()
    private fun need(value: Boolean) { if (!value) throw Declined() }
    private data class Span(val start: Int, val end: Int, val value: String)
    private data class Node(val name: String, val attrs: Map<String, Span>, val parent: Int,
        val contentStart: Int, var contentEnd: Int = -1) {
        fun attr(name: String) = attrs[name]?.value
    }
    private data class Slot(val start: Int, val end: Int, val paper: Boolean)
    data class Applied(val bytes: ByteArray, val request: DiagramReaderPaper, val policy: String)

    fun apply(original: ByteArray, plan: JSONObject?, request: DiagramReaderPaper?, engine: String,
        check: () -> Unit): Applied? {
        if (plan == null || request == null || original.size !in 1..MAX_BYTES) return null
        return try {
            check()
            val dot = engine == "dot"
            need(dot || engine == "mermaid")
            need(plan.length() == if (dot) 9 else 8)
            need(plan.opt("version") == 1 && plan.opt("status") == "planned" && plan.opt("applied") == false)
            val policy = if (dot) DOT_POLICY else MERMAID_POLICY
            need(plan.opt("backend") == if (dot) "graphviz" else "mermaid")
            need(plan.opt("policy") == policy)
            need(color(plan.optJSONArray("paper")) == request.paper && color(plan.optJSONArray("ink")) == request.ink)
            need(request.paper ushr 24 == 255 && request.ink ushr 24 == 255 &&
                DocumentColors.luminance(request.ink) > DocumentColors.luminance(request.paper) &&
                DocumentColors.contrast(request.ink, request.paper) >= 4.5)
            val digest = MessageDigest.getInstance("SHA-256")
            for (offset in original.indices step 8192) { check(); digest.update(original, offset, minOf(8192, original.size - offset)) }
            need(plan.opt("svgSha256") == digest.digest().toHexString())
            // ISO-8859-1 is deliberately a one-char-per-byte lexical view, NOT SVG decoding.
            // Every splice index below is an original UTF-8 byte offset, including after emoji.
            val wire = original.toString(Charsets.ISO_8859_1)
            val nodes = scan(wire, check)
            val slots = if (dot) dotSlots(nodes, check) else mermaidSlots(wire, nodes, check)
            need(slots.isNotEmpty() && slots.size <= if (dot) 192 else 8192)
            val sorted = slots.sortedBy { it.start }
            var end = 0
            for (slot in sorted) { need(slot.start >= end && slot.end > slot.start && slot.end <= original.size); end = slot.end }
            if (dot) {
                val offsets = plan.optJSONArray("stockInkOffsets") ?: throw Declined()
                need(offsets.length() == sorted.size)
                for (i in sorted.indices) need(integer(offsets.opt(i)) == sorted[i].start)
            }
            val output = ByteArrayOutputStream(original.size + sorted.size * 4)
            var cursor = 0
            for (slot in sorted) {
                check()
                output.write(original, cursor, slot.start - cursor)
                output.write(hex(if (slot.paper) request.paper else request.ink).toByteArray(Charsets.US_ASCII))
                cursor = slot.end
            }
            output.write(original, cursor, original.size - cursor)
            need(output.size() <= MAX_BYTES)
            check()
            Applied(output.toByteArray(), request, policy)
        } catch (_: Declined) { null }
    }

    private fun integer(value: Any?): Int? = when (value) {
        is Int -> value
        is Long -> value.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }?.toInt()
        else -> null
    }
    private fun color(array: JSONArray?): Int? {
        if (array == null || array.length() != 3) return null
        val channels = (0..2).map { integer(array.opt(it))?.takeIf { n -> n in 0..255 } ?: return null }
        return -0x1000000 or (channels[0] shl 16) or (channels[1] shl 8) or channels[2]
    }
    private fun hex(color: Int) = "#" + (color and 0xffffff).toString(16).padStart(6, '0')

    /** Finite lexical XML reader for certificate inspection, not a general SVG renderer. */
    private fun scan(s: String, check: () -> Unit): List<Node> {
        val nodes = ArrayList<Node>(); val stack = ArrayList<Int>(); var p = 0
        fun ws() { while (p < s.length && s[p] in " \r\n\t") p++ }
        fun name(): String { val start = p; while (p < s.length && (s[p].isLetterOrDigit() && s[p].code < 128 || s[p] in "_:-.")) p++; need(p > start); return s.substring(start, p) }
        while (p < s.length) {
            check()
            if (s[p] != '<') { val next = s.indexOf('<', p).let { if (it < 0) s.length else it }; need(stack.isNotEmpty() || s.substring(p, next).isBlank()); p = next; continue }
            if (s.startsWith("<!--", p)) { val end = s.indexOf("-->", p + 4); need(end >= 0); p = end + 3; continue }
            if (s.startsWith("<?xml ", p)) { need(nodes.isEmpty() && p == 0); val end = s.indexOf("?>", p); need(end >= 0); p = end + 2; continue }
            val start = p++
            if (p < s.length && s[p] == '/') {
                p++; val close = name(); ws(); need(p < s.length && s[p++] == '>' && stack.isNotEmpty())
                val node = nodes[stack.removeAt(stack.lastIndex)]; need(node.name == close); node.contentEnd = start; continue
            }
            need(p < s.length && s[p] !in "!?")
            val tag = name(); val attrs = LinkedHashMap<String, Span>()
            while (true) {
                val before = p; ws(); need(p < s.length)
                if (s[p] == '/' || s[p] == '>') break
                need(p > before); val key = name(); ws(); need(p < s.length && s[p++] == '='); ws()
                need(p < s.length && s[p] in "\"'"); val quote = s[p++]; val at = p
                val stop = s.indexOf(quote, p); need(stop >= p && '<' !in s.substring(p, stop))
                need(attrs.put(key, Span(at, stop, s.substring(at, stop))) == null); p = stop + 1
            }
            val empty = s[p] == '/'; if (empty) p++
            need(p < s.length && s[p++] == '>'); need(nodes.size < 4096 && stack.size < 64)
            val parent = stack.lastOrNull() ?: -1
            need(parent >= 0 || nodes.isEmpty())
            nodes += Node(tag, attrs, parent, p, if (empty) p else -1)
            if (!empty) stack += nodes.lastIndex
        }
        need(stack.isEmpty() && nodes.isNotEmpty() && nodes[0].name == "svg" && nodes[0].attr("xmlns") == SVG_NS)
        // Captured Mermaid labels nest SVG viewports that repeat the inherited SVG namespace.
        // That exact declaration changes no vocabulary; other rebinding remains unsupported.
        for ((i, node) in nodes.withIndex()) for ((key, value) in node.attrs) if (key.startsWith("xmlns")) {
            need(key == "xmlns" && node.name == "svg" && value.value == SVG_NS ||
                i == 0 && key == "xmlns:xlink" && value.value == "http://www.w3.org/1999/xlink")
        }
        return nodes
    }

    private fun dotSlots(nodes: List<Node>, check: () -> Unit): List<Slot> {
        val top = nodes.indices.filter { nodes[it].parent == 0 }; need(top.size == 1)
        val graph = top.single(); need(nodes[graph].name == "g" && nodes[graph].attr("class") == "graph")
        val result = ArrayList<Slot>()
        for ((i, n) in nodes.withIndex()) {
            check()
            val parent = nodes.getOrNull(n.parent)
            val allowed = when {
                i == 0 -> setOf("xmlns", "xmlns:xlink", "viewBox", "width", "height")
                i == graph -> setOf("id", "class", "transform")
                n.name == "g" && n.parent == graph && n.attr("class") in setOf("node", "edge") -> setOf("id", "class")
                n.name == "title" && parent?.name == "g" -> emptySet()
                parent?.name != "g" -> throw Declined()
                n.name == "ellipse" -> setOf("cx", "cy", "rx", "ry")
                n.name in setOf("polygon", "polyline") -> setOf("points")
                n.name == "path" -> setOf("d", "transform", "fill-opacity")
                n.name == "text" -> setOf("x", "y", "text-anchor", "font-family", "font-weight", "font-style", "font-stretch", "font-size", "xml:space")
                else -> throw Declined()
            }
            val paints = n.name in setOf("ellipse", "polygon", "polyline", "path", "text")
            if (paints) need(n.attr("fill") != null && (n.name == "text" || n.attr("stroke") != null))
            for ((key, attr) in n.attrs) {
                if (paints && key in setOf("fill", "stroke")) {
                    if (attr.value == "#20232a") result += Slot(attr.start, attr.end, false)
                    else need(attr.value == "none" && (n.name != "text" || key == "stroke"))
                } else {
                    need(key in allowed)
                    if (key == "fill-opacity") need(attr.value == "1")
                    if (key == "xml:space") need(attr.value == "preserve")
                }
            }
        }
        return result
    }

    private val cssRoles = mapOf(
        "#merman" to mapOf("fill" to false),
        "#merman .marker" to mapOf("fill" to false, "stroke" to false),
        "#merman .marker.cross" to mapOf("stroke" to false),
        "#merman .label" to mapOf("color" to false),
        "#merman .label text,#merman span" to mapOf("fill" to false, "color" to false),
        "#merman .node rect,#merman .node circle,#merman .node ellipse,#merman .node polygon,#merman .node path" to mapOf("fill" to true, "stroke" to false),
        "#merman .flowchart-link" to mapOf("stroke" to false),
        "#merman .node .neo-node" to mapOf("stroke" to false),
        "#merman [data-look=\"neo\"].node rect,#merman [data-look=\"neo\"].cluster rect,#merman [data-look=\"neo\"].node polygon" to mapOf("stroke" to false),
        "#merman [data-look=\"neo\"].node path" to mapOf("stroke" to false),
    )

    private fun mermaidSlots(wire: String, nodes: List<Node>, check: () -> Unit): List<Slot> {
        need(nodes[0].attr("id") == "merman" && nodes[0].attr("class") == "flowchart")
        val styles = nodes.filter { it.name == "style" }; need(styles.size == 1)
        val style = styles.single(); need(style.parent == 0 && style.attrs.isEmpty())
        val css = wire.substring(style.contentStart, style.contentEnd)
        need(css.length == 4194 && MessageDigest.getInstance("SHA-256").digest(css.toByteArray(Charsets.ISO_8859_1)).toHexString() == CSS_SHA)
        val result = ArrayList<Slot>(); val seen = HashSet<Pair<String, String>>()
        var p = 0
        while (p < css.length) {
            check()
            val brace = css.indexOf('{', p); val end = css.indexOf('}', brace + 1); need(brace >= p && end > brace)
            val selector = css.substring(p, brace)
            val roles = cssRoles[selector]
            if (roles != null) declarations(css.substring(brace + 1, end), style.contentStart + brace + 1) { key, span ->
                if (key in roles) {
                    need(seen.add(selector to key)); need(solid(span.value))
                    result += Slot(span.start, span.end, roles.getValue(key))
                }
            }
            p = end + 1
        }
        need(seen.size == cssRoles.values.sumOf { it.size })
        var glyphs = 0; var shells = 0
        for ((i, n) in nodes.withIndex()) {
            check()
            need(n.name in setOf("svg", "g", "style", "defs", "path", "rect", "marker", "use", "circle", "polygon", "filter", "feDropShadow"))
            var parent = n.parent; var captured = false; var marker = false; var definition = false
            while (parent >= 0) {
                if (nodes[parent].attr("data-merman-prepared-paint") != null) captured = true
                if (nodes[parent].name == "marker") marker = true
                if (nodes[parent].name == "defs") definition = true
                parent = nodes[parent].parent
            }
            // The stock emitter retains unused marker/filter definitions. Account for them
            // explicitly; no URL filter or other unknown resource becomes active here.
            if (n.name in setOf("circle", "polygon")) need(marker && n.attr("class") == "arrowMarkerPath")
            if (n.name == "filter") need(definition)
            if (n.name == "feDropShadow") need(definition && nodes.getOrNull(n.parent)?.name == "filter")
            val glyph = n.name == "path" && captured
            if (glyph) glyphs++
            if (n.name == "rect" && n.attr("class") == "basic label-container") shells++
            if (n.name == "path" && !glyph) need(n.attr("data-edge") == "true" || marker && n.attr("class") == "arrowMarkerPath")
            val invisibleBaseline = n.name == "rect" && n.attr("class") != "basic label-container"
            if (invisibleBaseline) need(n.attr("style")?.split(';')?.any { it == "opacity:0" } == true)
            fun paint(key: String, span: Span) {
                if (key in setOf("opacity", "fill-opacity", "stroke-opacity")) need(span.value == "1" || invisibleBaseline && span.value == "0")
                if (key in setOf("mask", "filter", "clip-path")) need(span.value == "none")
                if (key !in setOf("fill", "stroke", "color", "background", "background-color", "stop-color")) return
                if (span.value == "none" || span.value == "transparent") return
                need(glyph && key == "fill" && solid(span.value))
                result += Slot(span.start, span.end, false)
            }
            for ((key, span) in n.attrs) {
                if ("url(" in span.value) need(key == "marker-end" && span.value == "url(#merman-merman-flowchart-document_flowchart-v2-pointEnd-margin)")
                if (key == "style") declarations(span.value, span.start, ::paint) else paint(key, span)
            }
            if (glyph) need(n.attr("fill") != null && n.attr("stroke") == "none")
        }
        need(shells in 2..8 && glyphs > 0)
        return result
    }

    private fun solid(value: String) = value.length in setOf(4, 7) && value[0] == '#' && value.drop(1).all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }
    private fun declarations(value: String, offset: Int, consume: (String, Span) -> Unit) {
        var p = 0
        while (p < value.length) {
            val end = value.indexOf(';', p).let { if (it < 0) value.length else it }
            if (end > p) {
                val colon = value.indexOf(':', p); need(colon in p until end)
                val key = value.substring(p, colon).trim()
                var first = colon + 1; var last = end
                while (first < last && value[first].isWhitespace()) first++
                while (last > first && value[last - 1].isWhitespace()) last--
                if (value.substring(first, last).endsWith("!important")) last -= 10
                while (last > first && value[last - 1].isWhitespace()) last--
                consume(key, Span(offset + first, offset + last, value.substring(first, last)))
            }
            p = end + 1
        }
    }
}
