package app.smallthingz.alldoc.core

import java.io.IOException
import java.net.URI
import java.util.UUID
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.MarkdownFlavourDescriptor
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.html.GeneratingProvider
import org.intellij.markdown.html.HtmlGenerator
import org.intellij.markdown.parser.CancellationToken
import org.intellij.markdown.parser.LinkMap
import org.intellij.markdown.parser.MarkdownParser
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Entities
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode

enum class MarkdownKind { PARAGRAPH, HEADING, QUOTE, LIST_ITEM, CODE, RULE, TABLE }
data class MarkdownSpan(val start: Int, val end: Int, val bold: Boolean = false,
    val italic: Boolean = false, val strike: Boolean = false, val code: Boolean = false, val link: String? = null)
data class MarkdownText(val text: String, val spans: List<MarkdownSpan> = emptyList())
data class MarkdownBlock(val kind: MarkdownKind, val content: MarkdownText, val start: Int,
    val level: Int = 0, val marker: String = "", val rows: List<List<MarkdownText>> = emptyList(), val language: String = "",
    val markerContext: String = marker, val horizontalGroupStart: Int = start,
    val tableCells: List<MarkdownTableCell> = emptyList(), val mathFenceClosed: Boolean? = null,
    val diagramRenderSource: String? = null, val softWrap: Boolean = false)

/** Offsets of a rendered fence address canonical source text. */
data class MarkdownDiagram(val start: Int, val end: Int, val engine: String, val source: String,
    val complete: Boolean = true, val renderSource: String = source) {
    val displayName get() = when (engine) {
        "math" -> "Math expression"
        "dot" -> "Graphviz diagram"
        else -> "Mermaid diagram"
    }
}

fun markdownDiagramEngine(language: String): String? = when (language.trim().lowercase(java.util.Locale.ROOT)) {
    "mermaid", "mmd" -> "mermaid"
    "dot", "gv", "graphviz" -> "dot"
    else -> null
}

internal fun MarkdownBlock.renderedFenceEngine(): String? = when {
    kind != MarkdownKind.CODE -> null
    mathFenceClosed != null -> "math"
    else -> markdownDiagramEngine(language)
}

/** Rendered, frontend-neutral Markdown. Offsets address plainText, never the source markup. */
data class MarkdownDocument(val blocks: List<MarkdownBlock>, val plainText: String,
    val truncated: Boolean = false, val warnings: List<String> = emptyList(),
    internal val texArticleBody: IntRange? = null, private val tableOnlyTruncation: Boolean = false) {
    val usesDiagramFonts: Boolean get() = blocks.any { block ->
        val engine = block.renderedFenceEngine()
        engine == "dot" || engine == "mermaid"
    }

    fun diagrams(): List<MarkdownDiagram> {
        val tailTruncated = truncated && !tableOnlyTruncation
        val result = ArrayList<MarkdownDiagram>()
        var index = 0
        while (index < blocks.size) {
            val first = blocks[index]
            val engine = first.renderedFenceEngine()
            if (engine == null) { index++; continue }
            var end = first.start + first.content.text.length
            index++
            while (index < blocks.size) {
                val next = blocks[index]
                if (next.kind != MarkdownKind.CODE || next.horizontalGroupStart != first.horizontalGroupStart ||
                    next.renderedFenceEngine() != engine || next.start != end) break
                end += next.content.text.length
                index++
            }
            // A retained final fence may have been cut inside an otherwise valid diagram statement.
            // Do not present that prefix as a complete graph; source export still discloses the excerpt.
            val source = plainText.substring(first.start, end)
            result += MarkdownDiagram(first.start, end, engine, source,
                complete = first.mathFenceClosed != false && (!tailTruncated || end < plainText.length),
                renderSource = first.diagramRenderSource ?: source)
        }
        return result
    }
    /** Export disclosure is separate from the unprefixed reader/search coordinate space. */
    fun exportText(): String = if (truncated) "[Document excerpt: remaining content omitted.]\n\n$plainText" else plainText

    fun toDocument() = Document("md", "SEMANTIC_LAYOUT", truncated, warnings,
        listOf(Section("", blocks = blocks.map { Block(it.kind.name.lowercase(), it.content.text, level = it.level) })), this)

    fun toJson(format: String = "md", fidelity: String = "SEMANTIC_LAYOUT", continuous: Boolean = true): String = buildString {
        append("{\"version\":1,\"format\":"); jsonString(format)
        append(",\"fidelity\":"); jsonString(fidelity)
        append(",\"continuous\":").append(continuous).append(",\"pageCount\":1,\"truncated\":")
        append(truncated).append(",\"warnings\":[")
        warnings.forEachIndexed { i, value -> if (i > 0) append(','); jsonString(value) }
        append("],\"sections\":[{\"title\":\"\",\"kind\":\"document\",\"blocks\":[")
        blocks.forEachIndexed { i, block ->
            if (i > 0) append(',')
            append("{\"kind\":"); jsonString(block.kind.name.lowercase())
            append(",\"start\":").append(block.start).append(",\"level\":").append(block.level)
            if (block.marker.isNotEmpty()) { append(",\"marker\":"); jsonString(block.marker) }
            if (block.language.isNotEmpty()) { append(",\"language\":"); jsonString(block.language) }
            append(','); richJson(block.content)
            if (block.rows.isNotEmpty()) {
                append(",\"rows\":[")
                block.rows.forEachIndexed { row, cells ->
                    if (row > 0) append(','); append('[')
                    cells.forEachIndexed { column, cell ->
                        if (column > 0) append(','); append('{'); richJson(cell); append('}')
                    }
                    append(']')
                }
                append(']')
            }
            append('}')
        }
        append("]}]}")
    }

    companion object {
        const val MAX_BLOCK_TEXT = 8192
        private const val DISPLAY_MATH = "data-alldoc-display-math"
        private const val MATH_FENCE = "data-alldoc-math-fence"
        private const val MAX_BLOCKS = 4096
        private const val MAX_SPANS = 32768
        private val whitespace = Regex("[ \\t\\r\\n\\u000c]+")

        fun diagram(source: String, engine: String): MarkdownDocument {
            require(engine == "mermaid" || engine == "dot")
            return MarkdownDocument(listOf(MarkdownBlock(MarkdownKind.CODE, MarkdownText(source), 0, language = engine)), source)
        }

        /** JetBrains owns Markdown grammar; the bounded HTML bridge reuses our existing inert DOM parser. */
        fun parse(text: String, truncated: Boolean = false, cancel: () -> Boolean = { false }): MarkdownDocument {
            fun check() = DocumentReadPolicy.check(cancel)
            check()
            val limited = text.takeScalarSafe(DocumentReadPolicy.TEXT_LIMIT)
            val source = limited.replace("\r\n", "\n").replace('\r', '\n')
            val flavour = GFMFlavourDescriptor(useSafeLinks = true, absolutizeAnchorLinks = false,
                makeHttpsAutoLinks = true, useTagFilter = false)
            val tree = MarkdownParser(flavour, true, CancellationToken { check() })
                .buildMarkdownTreeFromString(source as CharSequence)
            // Bound recursive generation before entering it, independently of the source byte limit.
            val pending = ArrayDeque<Pair<ASTNode, Int>>()
            pending.add(tree to 0)
            var nodes = 0
            var displayMath: DisplayMath? = null
            while (pending.isNotEmpty()) {
                check()
                val (node, depth) = pending.removeLast()
                if (++nodes > 100_000 || depth > 64) throw IOException("Markdown structure exceeds its reading limit.")
                if (depth == 2 && node.type == GFMElementTypes.BLOCK_MATH) {
                    displayMathPayload(source, node)?.let { payload ->
                        val displays = displayMath ?: DisplayMath().also { displayMath = it }
                        displays.payloads[node.startOffset] = payload
                    }
                }
                node.children.forEach { pending.add(it to depth + 1) }
            }
            var htmlSize = 0
            var mathFenceToken: String? = null
            val renderer = object : HtmlGenerator.DefaultTagRenderer({ _, _, attributes -> attributes }, false) {
                fun bounded(value: CharSequence): CharSequence {
                    check()
                    htmlSize += value.length
                    if (htmlSize > 2 * 1024 * 1024) throw IOException("Markdown structure exceeds its reading limit.")
                    return value
                }
                override fun openTag(node: ASTNode, tagName: CharSequence, vararg attributes: CharSequence?, autoClose: Boolean): CharSequence {
                    val info = if (node.type == MarkdownElementTypes.CODE_FENCE && tagName == "code")
                        node.children.firstOrNull { it.type == MarkdownTokenTypes.FENCE_LANG } else null
                    val language = info?.let { source.substring(it.startOffset, it.endOffset).trim().takeWhile { ch -> !ch.isWhitespace() } }
                    if (language.equals("math", ignoreCase = true)) {
                        // Only the Markdown AST may admit math; raw HTML can imitate a language class.
                        val token = mathFenceToken ?: UUID.randomUUID().toString().also { mathFenceToken = it }
                        val closed = node.children.lastOrNull()?.type == MarkdownTokenTypes.CODE_FENCE_END
                        return bounded(super.openTag(node, tagName, *attributes, "$MATH_FENCE=\"$token-$closed\"", autoClose = autoClose))
                    }
                    return bounded(super.openTag(node, tagName, *attributes, autoClose = autoClose))
                }
                override fun closeTag(tagName: CharSequence) = bounded(super.closeTag(tagName))
                override fun printHtml(html: CharSequence) = bounded(html)
            }
            val htmlFlavour = displayMath?.htmlFlavour(flavour) ?: flavour
            val html = HtmlGenerator(source, tree, htmlFlavour).generateHtml(renderer)
            check()
            val body = Jsoup.parseBodyFragment(html).body()
            check()
            DocumentReadPolicy.removeHiddenSubtrees(body, cancel)
            body.select("input[type=checkbox]").forEach { input ->
                input.replaceWith(TextNode(if (input.hasAttr("checked")) "☑ " else "☐ "))
            }
            val active = body.select("script,style,iframe,object,embed,template,noscript,form,input,button,textarea,select,svg,math")
            val omittedActive = active.isNotEmpty()
            active.remove()
            return Builder(truncated || limited.length != text.length, cancel, mathFenceToken, displayMath).apply {
                if (omittedActive) warnings.add("Active and unsupported embedded HTML is omitted.")
                visit(body, 0, 0, 0)
            }.finish()
        }

        private class DisplayMath {
            val payloads = HashMap<Int, String>()
            private val prefix = "${UUID.randomUUID()}-"

            fun payload(node: Element): String? {
                val key = node.attr(DISPLAY_MATH)
                if (!key.startsWith(prefix)) return null
                return key.substring(prefix.length).toIntOrNull()?.let(payloads::get)
            }

            fun htmlFlavour(base: MarkdownFlavourDescriptor): MarkdownFlavourDescriptor =
                object : MarkdownFlavourDescriptor by base {
                    override fun createHtmlGeneratingProviders(linkMap: LinkMap, baseURI: URI?): Map<IElementType, GeneratingProvider> {
                        val providers = base.createHtmlGeneratingProviders(linkMap, baseURI)
                        val fallback = providers.getValue(GFMElementTypes.BLOCK_MATH)
                        var previousDisplayEnd = -1
                        val display = object : GeneratingProvider {
                            override fun processNode(visitor: HtmlGenerator.HtmlGeneratingVisitor, text: String, node: ASTNode) {
                                val payload = payloads[node.startOffset]
                                if (payload == null) {
                                    fallback.processNode(visitor, text, node)
                                    return
                                }
                                // The original payload stays outside the HTML projection.
                                val key = "$prefix${node.startOffset}"
                                visitor.consumeTagOpen(node, "span", "$DISPLAY_MATH=\"$key\"")
                                visitor.consumeHtml(Entities.escape(payload))
                                visitor.consumeTagClose("span")
                                previousDisplayEnd = node.endOffset
                            }
                        }
                        val hardBreak = providers.getValue(MarkdownTokenTypes.HARD_LINE_BREAK)
                        val proseBreak = object : GeneratingProvider {
                            override fun processNode(visitor: HtmlGenerator.HtmlGeneratingVisitor, text: String, node: ASTNode) {
                                // The display block already supplies the break at either edge.
                                if (node.startOffset == previousDisplayEnd) return
                                var next = node.endOffset
                                if (next < text.length && text[next] == '\n') {
                                    next++
                                    while (next < text.length && text[next] == ' ') next++
                                    if (next in payloads) return
                                }
                                hardBreak.processNode(visitor, text, node)
                            }
                        }
                        return providers + mapOf(GFMElementTypes.BLOCK_MATH to display,
                            MarkdownTokenTypes.HARD_LINE_BREAK to proseBreak)
                    }
                }
        }

        private fun displayMathPayload(source: String, node: ASTNode): String? {
            val paragraph = node.parent ?: return null
            if (paragraph.type != MarkdownElementTypes.PARAGRAPH || paragraph.parent?.type != MarkdownElementTypes.MARKDOWN_FILE) return null
            val open = node.startOffset
            val close = node.endOffset - 2
            if (close <= open + 2 || !source.startsWith("$$", open) || !source.startsWith("$$", close)) return null
            if (!hasDisplayIndent(source, open) || displayLineEnd(source, close + 2) == null) return null
            val closeLineBreak = source.lastIndexOf('\n', close - 1)
            if (closeLineBreak < open) {
                val expression = source.substring(open + 2, close)
                return expression.takeUnless { it.isBlank() }
            }
            val openLineEnd = displayLineEnd(source, open + 2) ?: return null
            if (close <= openLineEnd || !hasDisplayIndent(source, close)) return null
            val begin = openLineEnd + 1
            return source.substring(begin, maxOf(begin, closeLineBreak))
        }

        private fun hasDisplayIndent(source: String, offset: Int): Boolean {
            var before = offset - 1
            while (before >= 0 && offset - before <= 3 && source[before] == ' ') before--
            return before < 0 || source[before] == '\n'
        }

        private fun displayLineEnd(source: String, contentEnd: Int): Int? {
            var after = contentEnd
            while (after < source.length && (source[after] == ' ' || source[after] == '\t')) after++
            return after.takeIf { it == source.length || source[it] == '\n' }
        }

        private fun safeLink(value: String): String? {
            if (value.length > 2048 || value.any { it < ' ' }) return null
            return try { value.takeIf { URI(it).scheme?.lowercase() in setOf("http", "https", "mailto") } }
            catch (_: IllegalArgumentException) { null } catch (_: java.net.URISyntaxException) { null }
        }

        private class Builder(private var tailTruncated: Boolean, val cancel: () -> Boolean, val mathFenceToken: String?,
            val displayMath: DisplayMath?) {
            val warnings = linkedSetOf<String>()
            val blocks = ArrayList<MarkdownBlock>()
            val plain = StringBuilder()
            private var omittedTableContent = false
            var spanCount = 0
            var visited = 0
            var measuredVisited = 0
            fun check(depth: Int = 0, measuring: Boolean = false) {
                DocumentReadPolicy.check(cancel)
                val count = if (measuring) ++measuredVisited else ++visited
                if (count > 200_000 || depth > 64) throw IOException("Markdown structure exceeds its reading limit.")
            }
            fun finish(): MarkdownDocument {
                val truncated = tailTruncated || omittedTableContent
                if (truncated) warnings.add("Markdown excerpt: remaining content exceeds its reading limits.")
                return MarkdownDocument(blocks.toList(), plain.toString(), truncated, warnings.toList(),
                    tableOnlyTruncation = omittedTableContent && !tailTruncated)
            }
            fun add(kind: MarkdownKind, content: MarkdownText, level: Int = 0, marker: String = "",
                rows: List<List<MarkdownText>> = emptyList(), language: String = "", markerContext: String = marker,
                horizontalGroupStart: Int? = null, tableCells: List<MarkdownTableCell> = emptyList(), mathFenceClosed: Boolean? = null) {
                if (content.text.isEmpty()) {
                    if (kind != MarkdownKind.CODE || (mathFenceClosed == null && markdownDiagramEngine(language) == null)) return
                    check()
                    val separator = if (blocks.isEmpty()) "" else "\n\n"
                    if (blocks.size >= MAX_BLOCKS || plain.length + separator.length > DocumentReadPolicy.TEXT_LIMIT) {
                        tailTruncated = true; return
                    }
                    plain.append(separator)
                    blocks += MarkdownBlock(kind, content, plain.length, level, marker, rows, language,
                        markerContext, horizontalGroupStart ?: plain.length, tableCells, mathFenceClosed)
                    return
                }
                val groupStart = horizontalGroupStart ?: (plain.length + if (blocks.isEmpty()) 0 else 2)
                var offset = 0
                while (offset < content.text.length) {
                    check()
                    if (blocks.size >= MAX_BLOCKS || plain.length >= DocumentReadPolicy.TEXT_LIMIT) { tailTruncated = true; return }
                    val separator = if (blocks.isEmpty() || offset > 0) "" else "\n\n"
                    val remaining = DocumentReadPolicy.TEXT_LIMIT - plain.length - separator.length
                    if (remaining <= 0) { tailTruncated = true; return }
                    var end = minOf(content.text.length, offset + MAX_BLOCK_TEXT, offset + remaining)
                    if (end < content.text.length && end > offset && content.text[end - 1].isHighSurrogate() && content.text[end].isLowSurrogate()) end--
                    if (end == offset) { tailTruncated = true; return }
                    if (end < content.text.length && kind != MarkdownKind.TABLE) {
                        val boundary = content.text.lastIndexOf('\n', end - 1).takeIf { it > offset + MAX_BLOCK_TEXT / 2 }
                            ?: content.text.lastIndexOf(' ', end - 1).takeIf { it > offset + MAX_BLOCK_TEXT / 2 }
                        if (boundary != null) end = boundary + 1
                    }
                    val part = content.slice(offset, end)
                    plain.append(separator)
                    blocks += MarkdownBlock(kind, part, plain.length, level,
                        if (offset == 0) marker else "", if (offset == 0) rows else emptyList(), language, markerContext, groupStart,
                        tableCells.mapNotNull { cell ->
                            val from = maxOf(offset, cell.start); val until = minOf(end, cell.end)
                            if (from < until || (cell.start == cell.end && cell.start in offset..end))
                                cell.copy(start = plain.length + from - offset, end = plain.length + until - offset)
                            else null
                        }, mathFenceClosed)
                    plain.append(part.text)
                    offset = end
                }
            }
            fun visit(element: Element, depth: Int, quote: Int, list: Int, marker: String = "", markerContext: String = marker) {
                check(depth)
                when (element.normalName()) {
                    "h1", "h2", "h3", "h4", "h5", "h6" -> add(MarkdownKind.HEADING, inline(element.childNodes()), element.normalName().last().digitToInt())
                    "hr" -> add(MarkdownKind.RULE, MarkdownText("—"))
                    "pre" -> {
                        val code = element.selectFirst("code") ?: element
                        val mathFenceClosed = mathFenceToken?.let { token -> when (code.attr(MATH_FENCE)) {
                            "$token-true" -> true
                            "$token-false" -> false
                            else -> null
                        } }
                        add(MarkdownKind.CODE, MarkdownText(element.wholeText().removeSuffix("\n")),
                            language = code.classNames().firstOrNull { it.startsWith("language-") }?.removePrefix("language-")?.takeScalarSafe(64).orEmpty(),
                            mathFenceClosed = mathFenceClosed)
                    }
                    "table" -> table(element)
                    "ul", "ol" -> {
                        val ordered = element.normalName() == "ol"
                        val reversed = ordered && element.hasAttr("reversed")
                        val items = element.children().filter { it.normalName() == "li" }
                        var number = element.attr("start").trim().toIntOrNull()?.toLong()
                            ?: if (reversed) items.size.toLong() else 1L
                        items.forEach { item ->
                            val label = if (ordered) {
                                val value = item.attr("value").trim().toIntOrNull()?.toLong() ?: number
                                number = value + if (reversed) -1L else 1L
                                "$value."
                            } else "•"
                            visit(item, depth + 1, quote, list + 1, label)
                        }
                    }
                    "blockquote" -> children(element, depth, quote + 1, list, marker, markerContext)
                    "p" -> {
                        if (depth == 1 && displayMath != null && visitDisplayMath(element, displayMath)) return
                        add(if (list > 0) MarkdownKind.LIST_ITEM else if (quote > 0) MarkdownKind.QUOTE else MarkdownKind.PARAGRAPH,
                            inline(element.childNodes()), if (list > 0) list - 1 else quote, marker, markerContext = markerContext)
                    }
                    else -> children(element, depth, quote, list, marker, markerContext)
                }
            }
            private fun visitDisplayMath(element: Element, displays: DisplayMath): Boolean {
                val children = element.childNodes()
                var proseStart = 0
                children.forEachIndexed { index, child ->
                    check()
                    val payload = (child as? Element)?.let(displays::payload)
                        ?: return@forEachIndexed
                    add(MarkdownKind.PARAGRAPH, inline(children.subList(proseStart, index)))
                    add(MarkdownKind.CODE, MarkdownText(payload), language = "math", mathFenceClosed = true)
                    proseStart = index + 1
                }
                if (proseStart == 0) return false
                add(MarkdownKind.PARAGRAPH, inline(children.subList(proseStart, children.size)))
                return true
            }

            fun children(element: Element, depth: Int, quote: Int, list: Int, marker: String, markerContext: String) {
                val buffer = ArrayList<Node>()
                var nextMarker = marker
                fun flush() {
                    if (buffer.isEmpty()) return
                    val content = inline(buffer)
                    if (content.text.isNotEmpty()) {
                        add(if (list > 0) MarkdownKind.LIST_ITEM else if (quote > 0) MarkdownKind.QUOTE else MarkdownKind.PARAGRAPH,
                            content, if (list > 0) list - 1 else quote, nextMarker, markerContext = markerContext)
                        nextMarker = ""
                    }
                    buffer.clear()
                }
                for (node in element.childNodes()) {
                    check(depth)
                    if (node is Element && node.normalName() != "br" && (node.isBlock || node.normalName() in blockTags)) {
                        flush()
                        visit(node, depth + 1, quote, list, nextMarker, markerContext)
                        if (node.normalName() !in setOf("ul", "ol")) nextMarker = ""
                    } else buffer += node
                }
                flush()
            }
            fun table(element: Element) {
                // Captions belong to this table, while nested captions stay in their owning cell.
                element.children().filter { it.normalName() == "caption" }.forEach {
                    add(MarkdownKind.PARAGRAPH, inline(it.childNodes()))
                }
                // Measure one authored table, retaining only 32 column widths and row-size totals.
                // Rendering still buffers at most 64 rows / MAX_BLOCK_TEXT characters.
                val rowsInTable = element.select("tr").filter {
                    check(measuring = true)
                    it.closest("table") === element
                }
                val widths = IntArray(32)
                val counts = IntArray(33)
                val lastTotals = LongArray(33)
                val lastMax = IntArray(33)
                for (row in rowsInTable) {
                    check(measuring = true)
                    val cells = row.children().filter { it.normalName() in setOf("th", "td") }
                        .take(32).map { inline(it.childNodes(), measuring = true).text }
                    if (cells.sumOf { it.length } + (cells.size - 1).coerceAtLeast(0) > MAX_BLOCK_TEXT) continue
                    cells.forEachIndexed { column, cell -> widths[column] = maxOf(widths[column], cell.length) }
                    counts[cells.size]++
                    val last = cells.lastOrNull()?.length ?: 0
                    lastTotals[cells.size] += last.toLong()
                    lastMax[cells.size] = maxOf(lastMax[cells.size], last)
                }
                // Use the existing tab fallback for the entire table if padding cannot fit.
                var padded = true
                var paddedTotal = 0L
                var prefixWidth = 0
                for (columns in counts.indices) {
                    if (columns > 1) prefixWidth += widths[columns - 2] + 2
                    if (counts[columns] > 0 && prefixWidth + lastMax[columns] > MAX_BLOCK_TEXT) padded = false
                    // Two separators per row conservatively cover every possible batch boundary.
                    paddedTotal += counts[columns].toLong() * (prefixWidth + 2) + lastTotals[columns]
                }
                padded = padded && paddedTotal <= DocumentReadPolicy.TEXT_LIMIT - plain.length
                var rows = ArrayList<List<MarkdownText>>()
                var size = 0
                val headers = IntArray(64)
                var rowNumber = 0
                val groupStart = plain.length + if (blocks.isEmpty()) 0 else 2
                fun flush() {
                    if (rows.isEmpty()) return
                    val text = StringBuilder(); val spans = ArrayList<MarkdownSpan>()
                    val cells = ArrayList<MarkdownTableCell>()
                    rows.forEachIndexed { r, row ->
                        if (r > 0) text.append('\n')
                        row.forEachIndexed { c, cell ->
                            val at = text.length; text.append(cell.text)
                            cells += MarkdownTableCell(rowNumber - rows.size + r, c, at, text.length, (headers[r] and (1 shl c)) != 0)
                            spans.addAll(cell.spans.map { it.copy(start = it.start + at, end = it.end + at) })
                            if (c < row.lastIndex) {
                                if (padded) repeat(widths[c] - cell.text.length + 2) { text.append(' ') }
                                else text.append('\t')
                            }
                        }
                    }
                    add(MarkdownKind.TABLE, MarkdownText(text.toString(), spans), if (headers[0] != 0) 1 else 0, rows = rows.toList(),
                        horizontalGroupStart = groupStart, tableCells = cells)
                    rows = ArrayList(); size = 0
                }
                for (row in rowsInTable) {
                    check()
                    val allCells = row.children().filter { it.normalName() in setOf("th", "td") }
                    if (allCells.size > 32) omittedTableContent = true
                    val cells = allCells.take(32).map { inline(it.childNodes()) }
                    val rowSize = cells.sumOf { it.text.length } + (cells.size - 1).coerceAtLeast(0)
                    if (rowSize > MAX_BLOCK_TEXT) { omittedTableContent = true; flush(); continue }
                    val renderedSize = if (padded) cells.mapIndexed { column, cell ->
                        if (column == cells.lastIndex) cell.text.length else widths[column] + 2
                    }.sum() else rowSize
                    if (rows.size >= 64 || size + renderedSize + (if (rows.isEmpty()) 0 else 1) > MAX_BLOCK_TEXT) flush()
                    var header = 0
                    for (column in cells.indices) if (allCells[column].normalName() == "th") header = header or (1 shl column)
                    headers[rows.size] = header
                    rows.add(cells); rowNumber++; size += renderedSize + if (rows.size == 1) 0 else 1
                }
                flush()
            }
            fun inline(nodes: List<Node>, measuring: Boolean = false,
                inherited: MarkdownSpan = MarkdownSpan(0, 0), initialDepth: Int = 0): MarkdownText {
                val text = StringBuilder(); val spans = ArrayList<MarkdownSpan>()
                var retainedStart = Int.MAX_VALUE
                var retainedEnd = 0
                var pendingBlock = false
                fun line() {
                    if (text.isNotEmpty() && text.last() != '\n') text.append('\n')
                    pendingBlock = false
                }
                fun append(value: String, style: MarkdownSpan) {
                    val normalized = if (style.code) value else whitespace.replace(value, " ")
                    if (pendingBlock) {
                        if (!style.code && normalized.all { it == ' ' }) return
                        line()
                    }
                    val tail = text.lastOrNull()
                    val valueText = if (!style.code && (tail == ' ' || tail == '\n') && normalized.startsWith(' ')) normalized.drop(1) else normalized
                    val at = text.length; text.append(valueText)
                    if (style.code && valueText.isNotEmpty()) {
                        retainedStart = minOf(retainedStart, at)
                        retainedEnd = text.length
                    }
                    if (!measuring && valueText.isNotEmpty() && (style.bold || style.italic || style.strike || style.code || style.link != null)) {
                        if (++spanCount > MAX_SPANS) throw IOException("Markdown formatting exceeds its reading limit.")
                        spans += style.copy(start = at, end = text.length)
                    }
                }
                fun walk(node: Node, style: MarkdownSpan, depth: Int) {
                    check(depth, measuring)
                    if (node is TextNode) {
                        if (node.parent()?.nodeName() in tableContainers &&
                            node.wholeText.all { it in " \t\r\n\u000c" }) return
                        append(node.wholeText, style); return
                    }
                    if (node !is Element) return
                    val tag = node.normalName()
                    when (tag) {
                        "br" -> {
                            if (pendingBlock) line()
                            val at = text.length
                            text.append('\n')
                            retainedStart = minOf(retainedStart, at); retainedEnd = text.length
                            return
                        }
                        "img" -> { warnings.add("External and embedded Markdown images are represented by their alternative text."); append(node.attr("alt").ifBlank { "[Image]" }, style); return }
                    }
                    if (tag == "td" || tag == "th") {
                        pendingBlock = false
                        if (node.previousElementSibling()?.normalName()?.let { it == "td" || it == "th" } == true) {
                            val at = text.length
                            text.append('\t')
                            retainedStart = minOf(retainedStart, at); retainedEnd = text.length
                        }
                        // Trim each nested cell's prose independently; preserve its rich/code edges.
                        val cell = inline(node.childNodes(), measuring, style, depth + 1)
                        val at = text.length
                        text.append(cell.text)
                        spans.addAll(cell.spans.map { it.copy(start = it.start + at, end = it.end + at) })
                        if (cell.text.isNotEmpty()) {
                            retainedStart = minOf(retainedStart, at); retainedEnd = text.length
                        }
                        return
                    }
                    when {
                        tag == "tr" -> line()
                        node.isBlock || tag in blockTags -> pendingBlock = true
                    }
                    val next = style.copy(bold = style.bold || tag == "strong" || tag == "b",
                        italic = style.italic || tag == "em" || tag == "i",
                        strike = style.strike || tag == "del" || tag == "s" || tag == "strike" || node.hasClass("user-del"),
                        code = style.code || tag == "code" || tag == "pre", link = if (tag == "a") safeLink(node.attr("href")) else style.link)
                    node.childNodes().forEach { walk(it, next, depth + 1) }
                    if (node.isBlock || tag == "tr" || tag in blockTags) pendingBlock = true
                }
                nodes.forEach { walk(it, inherited, initialDepth) }
                val value = text.toString()
                // Only HTML prose whitespace collapses; authored breaks and noncollapsible spacing remain.
                val start = minOf(retainedStart, value.indexOfFirst { it !in " \t\r\n\u000c" }.let { if (it < 0) value.length else it })
                val end = maxOf(retainedEnd, value.indexOfLast { it !in " \t\r\n\u000c" } + 1)
                return if (end <= start) MarkdownText("") else MarkdownText(value, spans).slice(start, end)
            }
        }
        private val tableContainers = setOf("table", "thead", "tbody", "tfoot", "tr")
        private val blockTags = setOf("p", "h1", "h2", "h3", "h4", "h5", "h6", "hr", "pre", "table", "caption", "ul", "ol", "li", "blockquote", "div", "section", "article", "summary", "legend")
    }
}

private fun MarkdownText.slice(start: Int, end: Int) = MarkdownText(text.substring(start, end), spans.mapNotNull {
    val from = maxOf(start, it.start); val to = minOf(end, it.end)
    if (from >= to) null else it.copy(start = from - start, end = to - start)
})

private fun StringBuilder.richJson(content: MarkdownText) {
    append("\"text\":"); jsonString(content.text)
    append(",\"spans\":[")
    content.spans.forEachIndexed { i, span ->
        if (i > 0) append(',')
        append("{\"start\":").append(span.start).append(",\"end\":").append(span.end)
        if (span.bold) append(",\"bold\":true")
        if (span.italic) append(",\"italic\":true")
        if (span.strike) append(",\"strike\":true")
        if (span.code) append(",\"code\":true")
        span.link?.let { append(",\"link\":"); jsonString(it) }
        append('}')
    }
    append(']')
}
