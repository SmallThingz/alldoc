package app.smallthingz.alldoc.ui

import android.graphics.Color
import app.smallthingz.alldoc.core.DocumentFormats

internal enum class NativeHomeFormat(val glyph: String, val spoken: String, val lightTint: Int, val darkTint: Int) {
    PDF("PDF", "PDF document", 0xff9d514d.toInt(), 0xffe3a09a.toInt()),
    WORD("DOC", "Word processing document", 0xff376d99.toInt(), 0xff91b8da.toInt()),
    SHEET("XLS", "Spreadsheet", 0xff34765b.toInt(), 0xff94c9a9.toInt()),
    SLIDE("PPT", "Presentation", 0xff99663d.toInt(), 0xffdfb489.toInt()),
    TEXT("TXT", "Plain text document", 0xff625f91.toInt(), 0xffb8b0dc.toInt()),
    MARKDOWN("MD", "Markdown document", 0xff5b7488.toInt(), 0xffa8c1d2.toInt()),
    TEX("TEX", "TeX source", 0xff5b7488.toInt(), 0xffa8c1d2.toInt()),
    GRAPHVIZ("DOT", "Graphviz diagram", 0xff356a70.toInt(), 0xff9acbd0.toInt()),
    MERMAID("MMD", "Mermaid diagram", 0xff75517c.toInt(), 0xffd3afd9.toInt()),
    BOOK("BOOK", "Ebook", 0xff8d6845.toInt(), 0xffd4b48c.toInt()),
    DRAWING("ODG", "OpenDocument drawing", 0xff5b7488.toInt(), 0xffa8c1d2.toInt()),
    OTHER("FILE", "Document", 0xff626e76.toInt(), 0xffaeb9bd.toInt());

    fun tint(surface: Int): Int = if (Color.luminance(surface) < .45f) darkTint else lightTint
}

/** The compact Library and Recent rows expose a detected format visually only if the filename does not. */
internal fun NativeHomeFormat.compactSubtitle(title: String, subtitle: String): String =
    if (this == NativeHomeFormat.OTHER ||
        (DocumentFormats.extension(title).isNotEmpty() && resolveHomeDocumentFormat(title, null, null) == this)) subtitle
    else if (subtitle.isEmpty()) glyph else "$subtitle · $glyph"

/** Cheap metadata-only fallback; a verified explicit raw view is a text document. */
internal fun resolveHomeDocumentFormat(title: String, mimeType: String?, sourceHash: String?): NativeHomeFormat {
    if (DocumentFormats.excludedName(title) || DocumentFormats.excludedMime(mimeType)) return NativeHomeFormat.OTHER
    if (sourceHash != null && mimeType?.substringBefore(';')?.trim()?.equals("text/plain", ignoreCase = true) == true)
        return NativeHomeFormat.TEXT
    val routed = DocumentFormats.routingName(title, mimeType)
    return when (DocumentFormats.find(routed)?.id) {
        "pdf" -> NativeHomeFormat.PDF
        "word", "rtf" -> NativeHomeFormat.WORD
        "spreadsheet" -> NativeHomeFormat.SHEET
        "presentation" -> NativeHomeFormat.SLIDE
        "plain_text" -> NativeHomeFormat.TEXT
        "markdown" -> NativeHomeFormat.MARKDOWN
        "tex" -> NativeHomeFormat.TEX
        "graphviz" -> NativeHomeFormat.GRAPHVIZ
        "mermaid" -> NativeHomeFormat.MERMAID
        "epub", "fictionbook" -> NativeHomeFormat.BOOK
        "opendocument" -> when (DocumentFormats.extension(routed)) {
            "ods", "ots", "fods" -> NativeHomeFormat.SHEET
            "odp", "otp", "fodp" -> NativeHomeFormat.SLIDE
            "odt", "ott", "odm", "oth", "fodt" -> NativeHomeFormat.WORD
            "odg", "otg", "fodg" -> NativeHomeFormat.DRAWING
            else -> NativeHomeFormat.OTHER
        }
        "iwork" -> when (DocumentFormats.extension(routed)) {
            "numbers" -> NativeHomeFormat.SHEET
            "key" -> NativeHomeFormat.SLIDE
            else -> NativeHomeFormat.WORD
        }
        else -> NativeHomeFormat.OTHER
    }
}
