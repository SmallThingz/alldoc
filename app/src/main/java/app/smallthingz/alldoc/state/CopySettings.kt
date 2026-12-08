package app.smallthingz.alldoc.state

/** Enabled means retaining otherwise unrecoverable inputs, not copying every opened file. */
data class CopySettings(val enabled: Boolean = true, val maxBytes: Long = 256L * 1024 * 1024,
    val maxCount: Int = 1_000_000, val treeUri: String? = null) {
    fun validate() {
        require((maxBytes in 1..DocumentStore.MAX_COPY_BYTES || maxBytes == Long.MAX_VALUE ||
            maxBytes == 0L && !enabled) && maxCount in 1..DocumentStore.MAX_COPIES)
        require(treeUri == null || treeUri.length in 1..4096 && '\u0000' !in treeUri) { "Document reference exceeds its metadata limit" }
    }
}
