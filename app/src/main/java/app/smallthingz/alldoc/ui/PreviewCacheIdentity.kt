package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.core.DocumentFormats
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.engine.nativeDiagramSession
import java.io.File

/** Cover identity and file policy; the preview owner serializes all directory work. */
internal object PreviewCacheIdentity {
    private fun interpretation(mime: String?): String? {
        val name = DocumentFormats.routingName("", mime)
        if (name.isEmpty()) return null
        return DocumentFormats.extension(name)
    }
    private val WORKBOOK_FORMATS = listOf("xlsx", "xlsm", "xltx", "xltm")
    private val COVER_INTERPRETATIONS = mapOf("md" to "md-math2-svg5", "mmd" to "mmd-svg5",
        "rtf" to "rtf-emphasis1", "tex" to "tex-article1") + listOf(
        "docx", "docm", "dotx", "dotm",
        "pptx", "pptm", "ppsx", "ppsm", "potx", "potm",
    ).associateWith { "$it-vello4" } + WORKBOOK_FORMATS.associateWith { "$it-vello5" } +
        listOf("odp", "otp", "fodp").associateWith { "$it-slide-frames1" }
    private val INTERPRETATIONS = DocumentFormats.intentMimeTypes.mapNotNull(::interpretation).toSet()
    private val OLD_COVER_INTERPRETATIONS = setOf("plain", "md-math1", "md-math1-shadow1", "mmd-shadow1",
        "md-math1-svg2", "mmd-svg2", "md-math1-svg3", "md-math2-svg3", "mmd-svg3",
        "md-math2-svg4", "mmd-svg4", "odp-slide-text1", "otp-slide-text1", "fodp-slide-text1") +
        WORKBOOK_FORMATS.map { "$it-vello4" }
    private val INTERPRETATION_PATTERN = (INTERPRETATIONS + OLD_COVER_INTERPRETATIONS + COVER_INTERPRETATIONS.values).joinToString("|")
    private const val DIGEST_PATTERN = "[a-f0-9]{64}"
    private val DIGEST = Regex(DIGEST_PATTERN)
    private val BASE_KEY_PATTERN = "$DIGEST_PATTERN(?:-(?:$INTERPRETATION_PATTERN))?"
    private val BASE_KEY = Regex(BASE_KEY_PATTERN)
    private const val FONT_SUFFIX_PATTERN = "(?:-fonts-$DIGEST_PATTERN)?"
    private val RECENT_KEY = Regex("$DIGEST_PATTERN-(?:$INTERPRETATION_PATTERN)$FONT_SUFFIX_PATTERN")
    private val FONT_KEY = Regex("$BASE_KEY_PATTERN-fonts-($DIGEST_PATTERN)")
    // Null-generation covers retain their existing namespace; font-aware work never relabels them.
    val FILE_NAME = Regex("$BASE_KEY_PATTERN$FONT_SUFFIX_PATTERN\\.png")
    val CACHE_FILE_NAME = Regex("$BASE_KEY_PATTERN$FONT_SUFFIX_PATTERN\\.(png|regions)")
    private val LEGACY_RECENT_FILE_NAME = Regex("$DIGEST_PATTERN\\.(png|regions)")
    /** Unknown MIME has no reusable interpretation; admitted sessions supply their parsed type. */
    fun key(hash: String, mime: String?, fontGeneration: String? = null): String {
        requireFontGeneration(fontGeneration)
        return interpretation(mime)?.let {
            val base = "$hash-${COVER_INTERPRETATIONS[it] ?: it}"
            if (fontGeneration == null) base else withFontGeneration(base, fontGeneration)
        }.orEmpty()
    }
    // Only revisions that change a format's rendered cover affect its content identity.
    fun libraryContentIdentity(hash: String, mime: String?): String {
        val source = "$hash:${mime.orEmpty()}"
        val coverInterpretation = interpretation(mime)?.let(COVER_INTERPRETATIONS::get)
        return if (coverInterpretation == null) source else "$source:$coverInterpretation"
    }
    fun withFontGeneration(key: String, fontGeneration: String?): String {
        require(BASE_KEY.matches(key)) { "Expected an unversioned preview key" }
        requireFontGeneration(fontGeneration)
        return if (fontGeneration == null) key else "$key-fonts-$fontGeneration"
    }
    fun requireFontGeneration(value: String?) {
        require(value == null || DIGEST.matches(value)) { "Invalid font generation" }
    }
    fun fontGeneration(key: String): String? = FONT_KEY.matchEntire(key)?.groupValues?.get(1)
    fun contentHash(key: String) = key.substringBefore('-')
    fun validKey(value: String) = RECENT_KEY.matches(value)

    fun cleanupRecent(folder: File, clear: Boolean) {
        folder.listFiles()?.forEach { file ->
            // Old rich covers have no interpretation provenance. Never relabel them.
            if (file.name.startsWith(".pending-") || file.name.matches(LEGACY_RECENT_FILE_NAME) ||
                clear && file.name.matches(CACHE_FILE_NAME)) file.delete()
        }
    }
}

/** Null outside this value means unverified; a null fingerprint inside it is a parsed non-diagram. */
internal data class PreviewFontDependency(val diagramFingerprint: String?) {
    init { PreviewCacheIdentity.requireFontGeneration(diagramFingerprint) }
    fun matches(fingerprint: String?): Boolean = diagramFingerprint == null || diagramFingerprint == fingerprint

    companion object {
        val NONE = PreviewFontDependency(null)
        fun from(session: DocumentSession): PreviewFontDependency? {
            val renderer = session.nativeDiagramSession ?: return NONE
            if (!renderer.requiresFontPlan) return NONE
            return renderer.preparedPlanFingerprint?.let(::PreviewFontDependency)
        }
    }
}
