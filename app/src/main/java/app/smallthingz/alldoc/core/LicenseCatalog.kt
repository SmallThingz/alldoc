package app.smallthingz.alldoc.core

internal data class LicenseNotice(val title: String, val text: String)
internal data class LicenseEntry(val id: String, val name: String, val version: String, val notices: List<LicenseNotice>) {
    val summary: String get() = (listOf(version) + notices.map { it.title }.distinct())
        .filter { it.isNotBlank() }.joinToString(" · ")

    // Only shorten this bundled declaration for rows; retain the original title for search and details.
    val displaySummary: String get() = (listOf(version) + notices.map { notice ->
        when (notice.title) {
            "The Apache Software License, Version 2.0 - http://www.apache.org/licenses/LICENSE-2.0.txt" -> "Apache License 2.0"
            else -> notice.title
        }
    }.distinct()).filter { it.isNotBlank() }.joinToString(" · ")
}

// Collector boundaries keep prerelease hyphens out of the license filename.
private val nativeLicenseFile = Regex(
    "^(.+?)-(\\d+\\.\\d+\\.\\d+[0-9A-Za-z.+-]*?)-" +
        "((?:LICENSES?|THIRD_PARTY_(?:LICENSES|NOTICES)|src_xml_dom_LICENSE|mhchem-LICENSE|KaTeX-LICENSE)(?:[-_.].*)?)$"
)
private val fallbackNativeFile = Regex("^(.+?)-(\\d+\\.\\d+[^-]*)-(.+)$")

/** Index the bundled notices; their complete license and attribution text stays available offline. */
internal fun licenseCatalog(assets: Map<String, String>): List<LicenseEntry> {
    val entries = linkedMapOf<String, LicenseEntry>()
    fun add(id: String, name: String, version: String, label: String, text: String) {
        if (text.isBlank()) return
        val notice = LicenseNotice(label, text.trim())
        val previous = entries[id]
        entries[id] = if (previous == null) LicenseEntry(id, name, version, listOf(notice))
            else previous.copy(notices = (previous.notices + notice).distinct())
    }
    fun native(source: String, text: String) {
        val file = source.substringAfterLast('/').removePrefix("doc-")
        val crate = nativeLicenseFile.matchEntire(file) ?: fallbackNativeFile.matchEntire(file)
        val name = crate?.groupValues?.get(1) ?: when {
            file.startsWith("storytold-deckcraft-") -> "DeckCraft"
            file.startsWith("storytold-gridcraft-") -> "GridCraft"
            file.startsWith("storytold-wordcraft-") -> "WordCraft"
            source == "native/render/office-fonts/LICENSE" -> "Office fonts adapter"
            else -> file.substringBeforeLast('.')
        }
        val version = crate?.groupValues?.get(2).orEmpty()
        val suffix = (crate?.groupValues?.get(3) ?: file).uppercase()
        val label = when {
            "ATTRIBUTION" in suffix -> "Attribution"
            "COPYRIGHT" in suffix || "NOTICE" in suffix || "DECLARATION" in suffix -> "Notices"
            "APACHE" in suffix -> "Apache-2.0"
            "0BSD" in suffix -> "0BSD"
            "BSD" in suffix -> "BSD"
            "MIT" in suffix -> "MIT"
            "UNICODE" in suffix -> "Unicode"
            "OFL" in suffix -> "OFL-1.1"
            "ZLIB" in suffix -> "Zlib"
            else -> "License"
        }
        add("native:$name:$version", name, version, label, text)
    }
    fun sections(text: String, pattern: Regex, prefix: (String) -> Unit, section: (MatchResult, String) -> Unit) {
        val matches = pattern.findAll(text).toList()
        prefix(text.substring(0, matches.firstOrNull()?.range?.first ?: text.length))
        matches.forEachIndexed { index, match ->
            section(match, text.substring(match.range.last + 1, matches.getOrNull(index + 1)?.range?.first ?: text.length))
        }
    }
    for ((asset, text) in assets) when (asset) {
        "pdf-notices.txt" -> sections(text, Regex("(?m)^===== (.+) =====\\r?$"),
            { add("pdf", "PDF engine", "", "Notices", it) }) { heading, body -> native(heading.groupValues[1], body) }
        "document-notices.txt" -> sections(text, Regex("(?m)^(doc-[^\\r\\n]+)\\r?\\n={72}\\r?$"),
            { add("documents", "Document engine", "", "Provenance", it) }) { heading, body -> native(heading.groupValues[1], body) }
        "render-notices.txt" -> sections(text, Regex("(?m)^(?:native/[^\\r\\n]+\\r?\\n)+(?=\\r?\\n)"),
            { add("office", "Office renderer", "", "Notices", it) }) { heading, body ->
            heading.value.lineSequence().filter { it.isNotBlank() }.forEach { native(it, body) }
        }
        "application-notices.txt" -> {
            val blocks = text.split(Regex("(?m)^={72}\\r?$"))
            // Current resolved inventories bind each artifact's notice hashes to embedded text.
            val embeddedHeading = Regex("^Embedded license/notice SHA-256 ([a-f0-9]{64})$")
            val embedded = blocks.zipWithNext().mapNotNull { (heading, body) ->
                embeddedHeading.matchEntire(heading.trim())?.groupValues?.get(1)?.let { it to body }
            }.toMap()
            val resolved = Regex("(?m)^([^\\s:]+:[^\\s:]+:[^\\s]+)\\r?\\n((?:  [^\\r\\n]*\\r?\\n?)+)")
            val noticeHash = Regex("(?m)^  Notice: .* \\[([a-f0-9]{64})\\]$")
            for (dependency in resolved.findAll(blocks.first())) {
                val coordinate = dependency.groupValues[1]
                val details = dependency.groupValues[2]
                // Constraints and metadata aliases remain attributable in the complete inventory.
                if (details.lineSequence().none { it.startsWith("  Artifact: ") || it.startsWith("  Notice: ") }) continue
                val parts = coordinate.split(':')
                val license = details.lineSequence().firstOrNull { it.startsWith("  Declared license: ") }
                    ?.removePrefix("  Declared license: ") ?: "Notices"
                val notices = noticeHash.findAll(details).mapNotNull { embedded[it.groupValues[1]] }.toList()
                if (notices.isEmpty()) add(coordinate, parts[1], parts[2], license, "$coordinate\n$details")
                else notices.forEach { add(coordinate, parts[1], parts[2], license, it) }
            }
            add("application", "Application dependencies", "", "Inventory", blocks.first())
            // Keep every legal/provenance body, including unreferenced or unresolved notices.
            // Embedded hash delimiters index those bodies; they are not separate legal notices.
            blocks.drop(1).filterNot { embeddedHeading.matches(it.trim()) }
                .forEach { add("application", "Application dependencies", "", "Notices", it) }

        }
        "fonts/catalog/carlito-OFL.txt" -> add("font-catalog:carlito", "Carlito downloadable font catalog",
            "1.104", "SIL Open Font License 1.1", text)
        "fonts/catalog/liberation-sans-OFL.txt" -> add("font-catalog:liberation-sans", "Liberation Sans, Serif and Mono downloadable font catalog",
            "2.1.5", "SIL Open Font License 1.1", text)
        "octicons-license.txt" -> add("octicons", "GitHub Octicons", "", "MIT", text)
        "reverb-noise-license.txt" -> add("reverb-noise", "Reverb noise texture", "", "GPL-3.0", text)
        "alldoc-notices.txt" -> add("alldoc", "AllDoc", "", "License and notices", text)
        "native-ui-notices.txt" -> add("native-ui", "Native UI",
            Regex("^smallthingz\\.ui ([^\\r\\n]+)").find(text)?.groupValues?.get(1).orEmpty(),
            "Apache-2.0", text)
        else -> add(asset, asset.substringAfterLast('/').removePrefix("closure-").removeSuffix(".txt").replace('-', ' '), "", "Notices", text)
    }
    return entries.values.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
}
