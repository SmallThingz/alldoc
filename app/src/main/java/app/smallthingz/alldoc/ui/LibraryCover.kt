package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import app.smallthingz.alldoc.state.LibraryDocument

internal data class LibraryCover(val revision: Long, val sourceHash: String?, val mimeType: String?, val bitmap: Bitmap) {
    fun matches(document: LibraryDocument): Boolean =
        revision == document.revision && mimeType == document.mimeType && (document.hash == null || sourceHash == document.hash)
}

// A holder can still represent the preceding paging window while a structural diff runs.
internal fun libraryCover(item: NativeHomeItem, entries: List<LibraryEntry?>, previews: Map<Long, LibraryCover>): Bitmap? {
    if (item.folder || item.pagingIndex < 0 || previews.isEmpty()) return null
    if (item.kind != NativeHomeKind.COVER && item.kind != NativeHomeKind.RECENT) return null
    val indexed = entries.getOrNull(item.pagingIndex)
    // Paging can drop a leading page before RecyclerView receives the new relative indices.
    val current = if (indexed?.key == item.key) indexed else entries.firstOrNull { it?.key == item.key }
    val entry = current as? LibraryEntry.Document ?: return null
    val document = entry.value
    if (item.revision != document.revision || item.sourceHash != document.hash ||
        item.mimeType != document.mimeType) return null
    return previews[document.id]?.takeIf { it.matches(document) }?.bitmap
}
