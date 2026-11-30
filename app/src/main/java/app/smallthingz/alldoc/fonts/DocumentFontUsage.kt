package app.smallthingz.alldoc.fonts

/** An actual primary-face resolution observed during layout, not a glyph fallback inventory. */
internal data class DocumentFontObservation(
    val requestedFamily: String,
    val requestedWeight: Int,
    val requestedItalic: Boolean,
    val resolvedFamily: String,
    val resolvedStyle: String,
    val resolvedWeight: Int,
    val resolvedItalic: Boolean,
    val sha256: String,
    val collectionIndex: Int,
    val synthesizedBold: Boolean?,
    val synthesizedItalic: Boolean?,
    val origin: DocumentFontOriginKind = DocumentFontOriginKind.UNKNOWN,
    val familyMatch: DocumentFontFamilyMatch = DocumentFontFamilyMatch.UNKNOWN,
    val faceMatch: DocumentFontFaceMatch = DocumentFontFaceMatch.UNKNOWN,
    val hasFvar: Boolean? = null,
)

internal enum class DocumentFontOriginKind { EMBEDDED, MANAGED, BUNDLED, UNKNOWN }
internal enum class DocumentFontFamilyMatch { EXACT_NAME, ALIAS, SUBSTITUTE, UNKNOWN }
internal enum class DocumentFontFaceMatch { EXACT_ATTRIBUTES, SYNTHESIZED_OR_DIFFERENT, UNKNOWN }
internal enum class DocumentFontUsageScope { CURRENT_LAYOUT_PRIMARY_FACES }

/** Null at the session boundary means unavailable, never "no missing fonts".
 * A successful page layout can observe other pages while paginating. Even an empty,
 * non-truncated report is not proof that all document fonts have been inspected. */
internal data class DocumentFontUsage(
    val generation: String,
    val page: Int,
    val scope: DocumentFontUsageScope,
    val observations: List<DocumentFontObservation>,
    val truncated: Boolean,
)
