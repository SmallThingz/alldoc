package app.smallthingz.alldoc.core

import java.security.MessageDigest

internal const val NOTICE_ALIASES_ASSET = "notice-aliases.tsv"
private const val NOTICE_ALIASES_HEADER = "AllDoc notice aliases v1"
private data class NoticeAlias(val logical: String, val stored: String, val sha256: String, val size: Long)

/** Release packaging may share exact notice bytes while every logical component stays attributable. */
internal fun licenseAssetTexts(paths: List<String>, aliasIndex: String?, read: (String) -> ByteArray): Map<String, String> {
    val physical = paths.toSet()
    require(physical.size == paths.size) { "Duplicate physical notice path" }
    val aliases = if (aliasIndex == null) emptyList() else {
        val lines = aliasIndex.lineSequence().toList()
        require(lines.firstOrNull() == NOTICE_ALIASES_HEADER) { "Unsupported notice alias index" }
        val pathPattern = Regex("diagrams/licenses/[A-Za-z0-9_.-]+\\.txt")
        val hashPattern = Regex("[a-f0-9]{64}")
        val sizePattern = Regex("[1-9][0-9]*")
        lines.drop(1).filter { it.isNotEmpty() }.map { line ->
            val fields = line.split('\t')
            require(fields.size == 4) { "Malformed notice alias row" }
            val (logical, stored, hash, count) = fields
            val size = count.toLongOrNull()
            require(pathPattern.matches(logical) && pathPattern.matches(stored) && logical != stored &&
                hashPattern.matches(hash) && sizePattern.matches(count) && size != null && size > 0) { "Invalid notice alias identity" }
            NoticeAlias(logical, stored, hash, size)
        }
    }
    require(aliases.map { it.logical }.toSet().size == aliases.size) { "Duplicate logical notice alias" }
    val requirements = aliases.groupBy { it.stored }.mapValues { (_, group) ->
        val first = group.first()
        require(group.all { it.sha256 == first.sha256 && it.size == first.size }) { "Conflicting notice body identity" }
        first
    }
    for (alias in aliases) {
        require(alias.logical !in physical) { "Notice alias shadows a physical notice" }
        require(alias.stored in physical) { "Missing physical notice body: ${alias.stored}" }
    }
    val texts = physical.sorted().associateWith { path ->
        val bytes = read(path)
        requirements[path]?.let { expected ->
            require(bytes.size.toLong() == expected.size) { "Notice body size changed: $path" }
            val actual = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
            require(actual == expected.sha256) { "Notice body digest changed: $path" }
        }
        bytes.toString(Charsets.UTF_8)
    }.toMutableMap()
    // Each representative is decoded once; aliases retain its immutable text without changing IDs.
    for (alias in aliases) texts[alias.logical] = texts.getValue(alias.stored)
    return texts.toSortedMap()
}
