package app.smallthingz.alldoc.fonts

/** UI snapshots contain parsed metadata and truthful renderer/catalog reports, never inferred matches. */
internal enum class DocumentFontMatch { EXACT, SUBSTITUTE, UNKNOWN }
internal enum class DocumentFontReportStatus { AVAILABLE, PENDING, UNSUPPORTED, UNAVAILABLE }

internal data class DocumentFontResolution(val match: DocumentFontMatch, val family: String?, val style: String?) {
    fun description(): String {
        val resolved = listOfNotNull(family, style).joinToString(" · ")
        return when (match) {
            DocumentFontMatch.EXACT -> if (resolved.isNotEmpty()) "Exact match: $resolved" else "Exact match reported; resolved family unavailable"
            DocumentFontMatch.SUBSTITUTE -> if (resolved.isNotEmpty()) "Substitute: $resolved" else "Substitute reported; resolved family unavailable"
            DocumentFontMatch.UNKNOWN -> if (resolved.isNotEmpty()) "Unknown match: $resolved" else "Current font match is unknown"
        }
    }
}

internal data class DocumentFontMissingFace(
    val id: String,
    val requestedFamily: String,
    val requestedStyle: String,
    val resolvedFamily: String? = null,
    val resolvedStyle: String? = null,
    val match: DocumentFontMatch = DocumentFontMatch.UNKNOWN,
    val downloadMatch: DocumentFontMatch? = null,
    val downloadFamily: String? = null,
    val downloadStyle: String? = null,
    val mixedResolutions: List<DocumentFontResolution> = emptyList(),
) {
    fun currentMatchSummary(): String {
        if (mixedResolutions.isEmpty() && match == DocumentFontMatch.UNKNOWN) return "Current font match is unknown"
        if (mixedResolutions.isEmpty()) return DocumentFontResolution(match, resolvedFamily, resolvedStyle).description()
        val counts = mixedResolutions.groupingBy { it.match }.eachCount()
        return listOfNotNull(counts[DocumentFontMatch.EXACT]?.let { "$it exact" },
            counts[DocumentFontMatch.SUBSTITUTE]?.let { "$it substitute" },
            counts[DocumentFontMatch.UNKNOWN]?.let { "$it unknown" }).joinToString(" · ", prefix = "Reported matches: ")
    }

    init { require(downloadMatch != DocumentFontMatch.UNKNOWN) }
}

internal data class DocumentFontDocumentState(
    val snapshotId: String,
    val title: String,
    val status: DocumentFontReportStatus,
    val missingFaces: List<DocumentFontMissingFace> = emptyList(),
    val detail: String? = null,
    val compactDetail: String? = null,
    val reportSummary: String? = null,
    /** The retained Retry downloads exactly these still-available catalog assets. */
    val retryDownloadOperationId: String? = null,
    val layoutMatchDetails: List<String> = emptyList(),
)

internal data class DocumentFontOperationState(
    val id: String,
    val label: String,
    val running: Boolean,
    val receivedBytes: Long = 0L,
    val totalBytes: Long? = null,
    val canCancel: Boolean = false,
    val canRetry: Boolean = false,
    val error: String? = null,
    val diagnostic: String? = null,
) {
    init { require(receivedBytes >= 0L && (totalBytes == null || totalBytes > 0L)) }
}

internal data class DocumentFontSettingsState(
    val ready: Boolean = false,
    val error: String? = null,
    val inventory: DocumentFontInventory? = null,
    val operation: DocumentFontOperationState? = null,
    val currentDocument: DocumentFontDocumentState? = null,
    val documentUpdate: String? = null,
)

/** Commands are revalidated by the model; IDs refer to this snapshot, never a URL or family guess. */
internal class DocumentFontSettingsActions(
    val importFonts: () -> Unit,
    val refresh: () -> Unit,
    val downloadAvailable: (snapshotId: String) -> Unit,
    val cancel: (operationId: String) -> Unit,
    val retry: (operationId: String) -> Unit,
    val remove: (sha256: String) -> Unit,
)

/** ReaderModel revision publication drives the host's normal retained-route binding. */
internal class DocumentFontSettingsAdapter(
    val state: () -> DocumentFontSettingsState,
    val actions: DocumentFontSettingsActions,
)
