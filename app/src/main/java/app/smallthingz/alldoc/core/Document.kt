package app.smallthingz.alldoc.core

/** Frontend-neutral read result. Fidelity and truncation travel with every exported result. */
data class Document(
    val format: String,
    val fidelity: String = "TEXT_STRUCTURE",
    val truncated: Boolean = false,
    val warnings: List<String> = emptyList(),
    val sections: List<Section> = emptyList(),
    val markdown: MarkdownDocument? = null,
    val reflowPictures: List<ReflowPicture> = emptyList(),
) {
    fun toPlainText(): String = toPlainText(onBlock = null)

    /** Reports ranges in the returned text, excluding generated separators after each block or section. */
    internal fun toPlainText(
        includeSectionTitles: Boolean = true,
        onSection: ((Int, Int) -> Unit)? = null,
        onBlock: ((Block, Int, Int) -> Unit)?,
    ): String = markdown?.exportText() ?: buildString {
        var contentEnd = 0
        fun appendValue(value: String, block: Block? = null) {
            val start = length
            append(value)
            contentEnd = length
            if (block != null) onBlock?.invoke(block, start, length)
        }
        if (truncated) { appendValue("[Document excerpt: remaining content omitted.]"); append("\n\n") }
        sections.forEachIndexed { index, section ->
            if (index > 0) append('\n')
            val start = length
            if (includeSectionTitles && section.title.isNotBlank()) { appendValue(section.title); append('\n') }
            val sparse = section.hasSparseCells()
            var row = -1
            section.blocks.forEach { block ->
                if (block.kind == "cell" && sparse) {
                    append("R").append(block.row.toLong() + 1).append("C").append(block.column.toLong() + 1)
                        .append(": ")
                    appendValue(block.text, block); append('\n')
                } else if (block.kind == "cell") {
                    if (row == block.row) append('\t') else if (row >= 0) append('\n')
                    appendValue(block.text, block)
                    row = block.row
                } else {
                    if (row >= 0) { append('\n'); row = -1 }
                    appendValue(block.text, block); append('\n')
                }
            }
            if (row >= 0) append('\n')
            onSection?.invoke(start, maxOf(start, contentEnd))
        }
        // Remove only trailing separators we added, never whitespace from the final value.
        setLength(contentEnd)
    }

    fun toJson(): String = markdown?.toJson(format, fidelity, continuous = format == "md" || format == TexSource.FORMAT) ?: buildString {
        fun string(value: String) { jsonString(value) }
        append("{\"version\":1,\"format\":"); string(format)
        append(",\"fidelity\":"); string(fidelity)
        append(",\"truncated\":").append(truncated)
        append(",\"warnings\":[")
        warnings.forEachIndexed { i, value -> if (i > 0) append(','); string(value) }
        append("],\"sections\":[")
        sections.forEachIndexed { i, section ->
            if (i > 0) append(',')
            append("{\"title\":"); string(section.title)
            append(",\"kind\":"); string(section.kind)
            append(",\"blocks\":[")
            section.blocks.forEachIndexed { j, block ->
                if (j > 0) append(',')
                append("{\"kind\":"); string(block.kind)
                append(",\"text\":"); string(block.text)
                if (block.row >= 0) append(",\"row\":").append(block.row)
                if (block.column >= 0) append(",\"column\":").append(block.column)
                if (block.level > 0) append(",\"level\":").append(block.level)
                append('}')
            }
            append("]}")
        }
        append(']')
        append('}')
    }
}

/** Display-only original picture, anchored to unchanged semantic block text (UTF-16). */
class ReflowPicture internal constructor(val section: Int, val beforeBlock: Int, val displayWidth: Int,
    val image: ReflowEncodedImage, val offsetInBlock: Int = 0)

enum class ReflowImageKind(internal val mime: String) { PNG("image/png"), JPEG("image/jpeg") }

class ReflowEncodedImage internal constructor(val kind: ReflowImageKind, val width: Int, val height: Int, internal val bytes: ByteArray)

data class Section(val title: String, val kind: String = "document", val blocks: List<Block> = emptyList(),
    val placement: OdpSlidePlacement? = null)

/** Physical lengths in thousandths of a point. Block references are local to this slide. */
data class OdpSlidePlacement(val width: Int, val height: Int, val frames: List<OdpTextFrame>, val styles: List<OdpParagraphStyle>)
data class OdpTextFrame(val x: Int, val y: Int, val width: Int, val height: Int, val firstBlock: Int, val count: Int)
data class OdpParagraphStyle(val size: Int, val bold: Boolean, val rgb: Int)
data class InlineTextStyle(val start: Int, val end: Int, val bold: Boolean = false, val italic: Boolean = false)
enum class ParagraphDirection { DEFAULT, LTR, RTL, AUTO_PER_LINE }
enum class InlineDirection { LTR, RTL, OVERRIDE_LTR, OVERRIDE_RTL }
data class DirectionRun(val start: Int, val end: Int, val kind: InlineDirection)
data class BlockDirection(val base: ParagraphDirection, val runs: List<DirectionRun>)
data class Block(val kind: String, val text: String, val row: Int = -1, val column: Int = -1,
    val level: Int = 0, val styles: List<InlineTextStyle> = emptyList(), val direction: BlockDirection? = null,
    val breakBeforePage: Boolean = false, val textRgb: Int? = null)

internal fun StringBuilder.jsonString(value: String, escapeUnpairedSurrogates: Boolean = false) {
    append('"')
    value.forEachIndexed { index, char ->
        val unpaired = escapeUnpairedSurrogates &&
            ((char.isHighSurrogate() && (index + 1 == value.length || !value[index + 1].isLowSurrogate())) ||
                (char.isLowSurrogate() && (index == 0 || !value[index - 1].isHighSurrogate())))
        when (char) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (char < ' ' || unpaired) append("\\u").append(char.code.toString(16).padStart(4, '0')) else append(char)
        }
    }
    append('"')
}

private fun Section.hasSparseCells(): Boolean {
    var row = -1
    var column = -1
    for (block in blocks) {
        if (block.kind != "cell") continue
        if (row < 0) {
            if (block.row != 0 || block.column != 0) return true
        } else if (block.row == row) {
            if (block.column != column + 1) return true
        } else if (block.row != row + 1 || block.column != 0) return true
        row = block.row
        column = block.column
    }
    return false
}

/** Cap UTF-16 storage without splitting a supplementary Unicode scalar. */
internal fun CharSequence.scalarSafePrefixEnd(limit: Int): Int {
    require(limit >= 0)
    if (length <= limit) return length
    return if (limit > 0 && this[limit - 1].isHighSurrogate() && this[limit].isLowSurrogate()) limit - 1 else limit
}

internal fun String.takeScalarSafe(limit: Int): String = substring(0, scalarSafePrefixEnd(limit))
