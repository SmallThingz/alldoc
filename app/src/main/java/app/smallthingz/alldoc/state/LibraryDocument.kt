package app.smallthingz.alldoc.state

import app.smallthingz.alldoc.core.DocumentFormats
import app.smallthingz.alldoc.core.DocumentProbe
import java.nio.ByteBuffer
import java.util.Locale

/** Stable codes are persisted; group order is deliberately independent of filename order. */
enum class LibraryCategory(val code: Int, val label: String) {
    DOCUMENTS(0, "Documents"), PRESENTATIONS(1, "Presentations"), SPREADSHEETS(2, "Spreadsheets"),
    BOOKS(3, "Books"), TEXT(4, "Text"), CODE(5, "Code"), IMAGES(6, "Images"), MAIL(7, "Mail"), OTHER(8, "Other");
    val key: String get() = name.lowercase(Locale.ROOT)
    companion object {
        val available: List<LibraryCategory> = listOf(DOCUMENTS, PRESENTATIONS, SPREADSHEETS, BOOKS)
        private val categories = buildMap {
            for (format in DocumentFormats.all) {
                val category = when (format.id) {
                    "presentation" -> PRESENTATIONS
                    "spreadsheet" -> SPREADSHEETS
                    "epub", "fictionbook" -> BOOKS
                    else -> DOCUMENTS
                }
                format.extensions.forEach { put(it, category) }
            }
            for ((category, extensions) in listOf(
                PRESENTATIONS to "odp otp fodp key", SPREADSHEETS to "ods ots fods numbers",
            )) extensions.split(' ').forEach { put(it, category) }
        }
        fun of(name: String, mime: String?): LibraryCategory {
            val type = mime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val routed = if (type.isEmpty() || type == "application/octet-stream") name.takeIf(DocumentFormats::supportedName) ?: return OTHER
                else DocumentProbe.documentName(name, mime, DocumentProbe.Identification(type)) ?: return OTHER
            return categories[DocumentFormats.extension(routed)] ?: OTHER
        }
        fun fromCode(code: Int): LibraryCategory = entries.firstOrNull { it.code == code } ?: OTHER
    }
}

enum class LibrarySort(val label: String) {
    TYPE("Type"), NAME_ASC("Name A–Z"), NAME_DESC("Name Z–A"), MODIFIED_DESC("Recently modified");
}

data class LibraryQuery(val text: String = "", val category: LibraryCategory? = null,
    val excluded: Set<LibraryCategory> = emptySet(), val sort: LibrarySort = LibrarySort.MODIFIED_DESC,
    val rootUri: String? = null, val folderUri: String? = null)

/** Indexed root membership, not inferred URI ancestry or proof that a grant is still available. */
data class LibraryRoot(val uri: String, val configured: Boolean, val documents: Long,
    val hierarchy: LibraryFolderSnapshot? = null)

enum class LibraryHierarchyState { CURRENT, PREVIOUS_COMPLETE }
/** Null means unavailable. A snapshot records observed parent edges; document rows join the live
 * eligible catalog, so PREVIOUS_COMPLETE is not a frozen file listing or live filesystem proof. */
data class LibraryFolderSnapshot(val rootUri: String, val generation: Long, val rootFolderUri: String,
    val rootDisplayName: String?, val state: LibraryHierarchyState)
data class LibraryFolderKey(val rootUri: String, val parentUri: String, val uri: String)
data class LibraryFolderEntry(val key: LibraryFolderKey, val displayName: String?, val snapshotGeneration: Long)
data class LibraryFolderObservation(val parentUri: String, val uri: String, val displayName: String?)
data class LibraryFolderPage(val snapshot: LibraryFolderSnapshot?, val parentKnown: Boolean,
    val rows: List<LibraryFolderEntry>, val hasMore: Boolean)
data class LibraryFolderSegment(val uri: String, val displayName: String?)
/** Actual visited edges, validated against one committed snapshot; no inferred unique parent. */
data class LibraryFolderPath(val snapshot: LibraryFolderSnapshot, val segments: List<LibraryFolderSegment>)

/** Local stat identity includes ctime; a provider's advertised date/size is never a hash cache key. */
data class LibraryStamp(val device: Long, val inode: Long, val bytes: Long,
    val modifiedSeconds: Long, val modifiedNanos: Long, val changedSeconds: Long, val changedNanos: Long) {
    internal fun encode(): ByteArray = ByteBuffer.allocate(56).apply {
        putLong(device); putLong(inode); putLong(bytes); putLong(modifiedSeconds); putLong(modifiedNanos)
        putLong(changedSeconds); putLong(changedNanos)
    }.array()
    companion object {
        internal fun decode(value: ByteArray?): LibraryStamp? = value?.takeIf { it.size == 56 }?.let {
            ByteBuffer.wrap(it).run { LibraryStamp(long, long, long, long, long, long, long) }
        }
    }
}

/** The canonical catalog label/date remain separate from the actual location that matched a search. */
data class LibraryRepresentative(val title: String, val modifiedAt: Long)

/** A missing hash denotes a candidate, not verified content. Several locations can share one hash. */
data class LibraryDocument(
    val id: Long, val hash: String?, val title: String, val mimeType: String?, val sizeBytes: Long,
    val uri: String, val modifiedAt: Long, val revision: Long,
    val category: LibraryCategory = LibraryCategory.of(title, mimeType),
    val stamp: LibraryStamp? = null,
    val representative: LibraryRepresentative? = null,
) {
    val displayTitle get() = representative?.title ?: title
    val displayModifiedAt get() = representative?.modifiedAt ?: modifiedAt
}

data class LibraryFile(val uri: String, val title: String, val mimeType: String?, val sizeBytes: Long,
    val modifiedAt: Long, val stamp: LibraryStamp? = null, val parentUri: String? = null)

/** Bounded rows from one catalog generation, including an empty page. */
data class LibraryPage(val generation: Long, val rows: List<LibraryDocument>)
