package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.state.StoredDocument

/** Reuse only an unchanged ordered demand whose preview requests are already installed. */
internal fun nativeRecentViewportMatches(
    layout: NativeRecentLayoutInfo,
    displayed: List<NativeHomeItem>,
    recent: List<StoredDocument>,
    currentHash: String?,
    previous: Pair<List<StoredDocument>, List<String>>?,
    requested: Set<String>,
): Boolean {
    if (previous == null || requested.size != previous.second.size) return false
    val documents = previous.first
    val hashes = previous.second
    var hashIndex = 0
    var documentIndex = 0
    // Indexed loops avoid allocating iterators or viewport collections on each scroll callback.
    for (index in layout.visibleItemsInfo.indices) {
        val row = layout.visibleItemsInfo[index]
        if (row.offset + row.size <= layout.viewportStartOffset || row.offset >= layout.viewportEndOffset) continue
        val hash = row.key as? String ?: continue
        var document: StoredDocument? = null
        for (candidate in recent.indices) {
            if (recent[candidate].hash == hash) { document = recent[candidate]; break }
        }
        if (document == null && hash != currentHash) continue
        val item = displayed.getOrNull(row.index)
        if (item?.kind != NativeHomeKind.RECENT || item.key != hash) {
            var present = false
            for (candidate in displayed.indices) {
                val other = displayed[candidate]
                if (other.kind == NativeHomeKind.RECENT && other.key == hash) { present = true; break }
            }
            if (!present) continue
        }
        // Previous hashes are distinct. A duplicate geometry row falls back to the existing
        // deduplicating projection instead of introducing another set or a second dedup policy.
        if (hashIndex >= hashes.size || hashes[hashIndex] != hash || hash !in requested) return false
        hashIndex++
        if (document != null) {
            if (documentIndex >= documents.size || documents[documentIndex] != document) return false
            documentIndex++
        }
    }
    return hashIndex == hashes.size && documentIndex == documents.size
}
