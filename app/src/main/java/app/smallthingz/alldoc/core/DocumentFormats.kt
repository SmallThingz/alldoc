package app.smallthingz.alldoc.core

import java.util.Locale

/** Capabilities describe this build, not promises about every feature in a file format. */
object DocumentFormats {
    data class Format(val id: String, val extensions: Set<String>, val support: String)
    private fun format(id: String, extensions: String, support: String = "text_structure") =
        Format(id, extensions.split(' ').toSet(), support)
    val all: List<Format> = listOf(
        format("pdf", "pdf", "pages; text extraction"),
        format("word", "docx docm dotx dotm doc"),
        format("spreadsheet", "xlsx xlsm xltx xltm xls"),
        format("presentation", "pptx pptm ppsx ppsm potx potm ppt pps pot"),
        format("opendocument", "odt ott odm oth ods ots odp otp odg otg fodt fods fodp fodg"),
        format("rtf", "rtf"), format("epub", "epub"), format("fictionbook", "fb2"),
        format("markdown", "md markdown", "rendered_document"),
        format("tex", "tex", "source_text; display_equation_previews"),
        format("mermaid", "mmd mermaid", "diagram; source_text"),
        format("graphviz", "dot gv", "diagram; source_text"),
        format("iwork", "pages numbers key", "embedded_preview_only"),
    )
    private val byExtension = all.flatMap { f -> f.extensions.map { it to f } }.toMap()
    fun extension(name: String): String = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    fun find(name: String): Format? = byExtension[extension(name)]
    private val mimeHints = mapOf(
        "application/pdf" to "pdf",
        "text/markdown" to "md",
        TexSource.MIME to "tex",
        "text/x-tex" to "tex",
        "text/vnd.mermaid" to "mmd",
        "text/vnd.graphviz" to "gv",
        "application/msword" to "doc",
        "application/vnd.ms-excel" to "xls",
        "application/vnd.ms-powerpoint" to "ppt",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to "docx",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.template" to "dotx",
        "application/vnd.ms-word.document.macroenabled.12" to "docm",
        "application/vnd.ms-word.template.macroenabled.12" to "dotm",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to "xlsx",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.template" to "xltx",
        "application/vnd.ms-excel.sheet.macroenabled.12" to "xlsm",
        "application/vnd.ms-excel.template.macroenabled.12" to "xltm",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" to "pptx",
        "application/vnd.openxmlformats-officedocument.presentationml.slideshow" to "ppsx",
        "application/vnd.openxmlformats-officedocument.presentationml.template" to "potx",
        "application/vnd.ms-powerpoint.presentation.macroenabled.12" to "pptm",
        "application/vnd.ms-powerpoint.slideshow.macroenabled.12" to "ppsm",
        "application/vnd.ms-powerpoint.template.macroenabled.12" to "potm",
        "application/vnd.oasis.opendocument.text" to "odt",
        "application/vnd.oasis.opendocument.text-template" to "ott",
        "application/vnd.oasis.opendocument.text-master" to "odm",
        "application/vnd.oasis.opendocument.text-web" to "oth",
        "application/vnd.oasis.opendocument.spreadsheet" to "ods",
        "application/vnd.oasis.opendocument.spreadsheet-template" to "ots",
        "application/vnd.oasis.opendocument.presentation" to "odp",
        "application/vnd.oasis.opendocument.presentation-template" to "otp",
        "application/vnd.oasis.opendocument.graphics" to "odg",
        "application/vnd.oasis.opendocument.graphics-template" to "otg",
        "application/epub+zip" to "epub",
        "application/rtf" to "rtf",
        "text/rtf" to "rtf",
        "application/x-rtf" to "rtf",
        "text/x-rtf" to "rtf",
        "application/vnd.apple.pages" to "pages",
        "application/vnd.apple.numbers" to "numbers",
        "application/vnd.apple.keynote" to "key",
        "application/x-iwork-pages-sffpages" to "pages",
        "application/x-iwork-numbers-sffnumbers" to "numbers",
        "application/x-iwork-keynote-sffkey" to "key",
        "application/x-fictionbook+xml" to "fb2",
        "application/vnd.oasis.opendocument.text-flat-xml" to "fodt",
        "application/vnd.oasis.opendocument.spreadsheet-flat-xml" to "fods",
        "application/vnd.oasis.opendocument.presentation-flat-xml" to "fodp",
        "application/vnd.oasis.opendocument.graphics-flat-xml" to "fodg",
    )

    private val mimeByExtension = buildMap {
        for ((mime, ext) in mimeHints) putIfAbsent(ext, mime)
        for ((alias, original) in listOf("dot" to "gv", "mermaid" to "mmd", "pps" to "ppt", "pot" to "ppt", "markdown" to "md"))
            put(alias, getValue(original))
    }
    internal fun mimeType(name: String): String? = mimeTypeForExtension(extension(name))
    internal fun mimeTypeForExtension(extension: String): String? = mimeByExtension[extension]
    internal fun supportedExtension(extension: String): Boolean = extension in byExtension
    fun routingName(name: String, mime: String?): String {
        val ext = extension(name)
        if (excludedName(name) || excludedMime(mime)) return ""
        if (ext != "dot" && ext in byExtension) return name
        val type = mime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        // .dot also names old Word templates; an explicit Word MIME keeps that route.
        if (ext == "dot") return if (type == "application/msword") "document.doc" else name
        return mimeHints[type]?.let { "document.$it" } ?: name
    }
    fun supportedName(name: String): Boolean = find(name) != null
    // Android intent filters use normalized lowercase MIME types. Incoming hints are normalized by routingName.
    val intentMimeTypes: List<String> = mimeHints.keys.toList()
    // Picker providers may retain the IANA spelling; preserve those queries without broadening intent filters.
    // Android also assigns .mmd to unrelated formats in its default/alternate MIME tables:
    // https://android.googlesource.com/platform/external/mime-support/+/refs/tags/android-16.0.0_r1/mime.types#604
    // https://android.googlesource.com/platform/external/mime-support/+/refs/tags/android-16.0.0_r1/mime.types-alt#650
    // These are picker carriers only; the selected name/content still determines document admission.
    val pickerMimeTypes: Array<String> get() = (intentMimeTypes +
        mimeHints.keys.filter { "macroenabled" in it }.map { it.replace("macroenabled", "macroEnabled") } +
        // SAF filters by MIME only. Some providers label Markdown, TeX and diagrams as generic text.
        listOf("text/plain", "application/xml", "text/xml", "application/octet-stream",
            "chemical/x-macromodel-input", "application/vnd.chipnuts.karaoke-mmd")).toTypedArray()
    fun isNative(name: String): Boolean = when (find(name)?.id) {
        "word", "spreadsheet", "presentation", "opendocument", "rtf", "epub" -> true
        else -> false
    }
    private val excludedExtensions = setOf("html", "htm", "xhtml", "vcf", "vcard", "ics", "ifb", "ical", "txt", "log")
    private val excludedMimeTypes = setOf("text/html", "application/xhtml+xml", "text/vcard", "text/x-vcard",
        "application/vcard", "application/x-vcard", "text/directory", "text/calendar", "text/x-vcalendar",
        "application/ics", "text/ics", "application/ical", "application/icalendar")
    internal fun excludedName(name: String): Boolean = extension(name.trimEnd()) in excludedExtensions
    internal fun excludedMime(mime: String?): Boolean =
        mime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT) in excludedMimeTypes
    /** Metadata exclusion for catalog SQL, applied before alias grouping or pagination. */
    internal fun nonExcludedLocationSql(alias: String): String {
        require(Regex("[A-Za-z_][A-Za-z_0-9]*").matches(alias))
        // Match Kotlin's whitespace trimming, including provider names with trailing Unicode spaces.
        val whitespace = "char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288)"
        val title = "lower(rtrim(coalesce($alias.title,''),$whitespace))"
        val rawMime = "coalesce($alias.mime,'')"
        val mime = "lower(trim(substr($rawMime,1,instr($rawMime||';',';')-1),$whitespace))"
        // One suffix expression per length avoids repeating normalization for every extension.
        val names = excludedExtensions.groupBy { it.length }.entries.joinToString(" AND ") { (length, values) ->
            "substr($title,-${length + 1}) NOT IN (${values.joinToString(",") { "'.$it'" }})"
        }
        val types = excludedMimeTypes.joinToString(",") { "'$it'" }
        return "($names AND $mime NOT IN ($types))"
    }
    // Kept for callers outside format admission; includes every explicitly excluded extension.
    internal fun excludedTextName(name: String): Boolean = excludedName(name)
    fun isPdf(name: String, mime: String?): Boolean = extension(name) == "pdf" || mime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT) == "application/pdf"
}
