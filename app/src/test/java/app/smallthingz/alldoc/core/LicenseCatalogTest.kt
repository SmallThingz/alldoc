package app.smallthingz.alldoc.core

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class LicenseCatalogTest {
    @Test fun groupsNativeDependenciesWithoutLosingTheirDifferentLicensesOrAttribution() {
        val catalog = licenseCatalog(mapOf(
            "pdf-notices.txt" to "===== adler2-2.0.1-LICENSE-MIT =====\nPermission from author.\n\n===== adler2-2.0.1-LICENSE-APACHE =====\nApache conditions.",
            "document-notices.txt" to "Unresolved engine provenance.\n\ndoc-adler2-2.0.1-LICENSE-MIT.txt\n${"=".repeat(72)}\nPermission from author.",
            "render-notices.txt" to "Office provenance.\n\nnative/render/notices/adler2-2.0.1-LICENSE-MIT\nnative/render/notices/other-1.2.3-LICENSE-MIT\n\nPermission from author."))
        val adler = catalog.single { it.name == "adler2" }
        assertEquals("2.0.1", adler.version)
        assertEquals(setOf("MIT", "Apache-2.0"), adler.notices.map { it.title }.toSet())
        assertEquals(2, adler.notices.size)
        assertEquals("Permission from author.", catalog.single { it.name == "other" }.notices.single().text)
        assertEquals("Unresolved engine provenance.", catalog.single { it.name == "Document engine" }.notices.single().text)
    }

    @Test fun indexesPrereleaseNativeAliasesWithoutMergingStableVersionsOrDroppingLegalBodies() {
        val sharedBody = "Copyright shared authors.\n\nComplete shared permission.\nComplete shared disclaimer."
        val nestedBody = "Copyright Mermaid authors.\nComplete nested third-party license."
        val layeredBody = "Copyright layered-layout authors.\nComplete EPL terms.\nComplete appendix."
        val roughBody = "Copyright roughr authors.\nComplete rough-renderer license."
        val stableBody = "Copyright stable-release authors.\nComplete stable-release permission."
        val mhchemBody = "Copyright mhchem authors.\nComplete Apache terms and attribution."
        val katexBody = "Copyright KaTeX authors.\nComplete KaTeX permission and disclaimer."
        val tomlBody = "Copyright TOML authors.\nComplete Apache terms for this build."
        val renderNotices = "Copyright render dependencies.\nComplete third-party notices and attribution."
        val xmlLicense = "Copyright XML DOM authors.\nComplete ISC permission and disclaimer."
        val asset = listOf(
            "native/render/notices/dugong-0.10.0-alpha.2-LICENSE-MIT\n" +
                "native/render/notices/manatee-0.10.0-alpha.2-LICENSE-MIT",
            sharedBody,
            "native/render/notices/merman-core-0.10.0-alpha.2-THIRD_PARTY_LICENSES_mermaid_LICENSE",
            nestedBody,
            "native/render/notices/merman-elk-layered-0.10.0-alpha.2-LICENSES_EPL-2.0.txt",
            layeredBody,
            "native/render/notices/roughr-merman-0.12.6-LICENSE",
            roughBody,
            "native/render/notices/dugong-0.10.0-LICENSE-MIT",
            stableBody,
            "native/render/notices/ratex-0.1.16-mhchem-LICENSE-APACHE",
            mhchemBody,
            "native/render/notices/ratex-0.1.16-KaTeX-LICENSE",
            katexBody,
            "native/render/notices/toml-1.2.1+spec-1.1.0-LICENSE-APACHE",
            tomlBody,
            "native/render/notices/merman-render-0.10.0-alpha.2-THIRD_PARTY_NOTICES.md",
            renderNotices,
            "native/render/notices/merman-render-0.10.0-alpha.2-src_xml_dom_LICENSE-ISC",
            xmlLicense,
        ).joinToString("\n\n")
        val expected = listOf(
            listOf("dugong", "0.10.0-alpha.2", "MIT", sharedBody),
            listOf("manatee", "0.10.0-alpha.2", "MIT", sharedBody),
            listOf("merman-core", "0.10.0-alpha.2", "License", nestedBody),
            listOf("merman-elk-layered", "0.10.0-alpha.2", "License", layeredBody),
            listOf("roughr-merman", "0.12.6", "License", roughBody),
            listOf("dugong", "0.10.0", "MIT", stableBody),
            listOf("toml", "1.2.1+spec-1.1.0", "Apache-2.0", tomlBody),
        )
        for (newline in listOf("\n", "\r\n")) {
            val catalog = licenseCatalog(mapOf("render-notices.txt" to asset.replace("\n", newline)))
            assertEquals(expected.map { "native:${it[0]}:${it[1]}" }.toSet() +
                setOf("native:ratex:0.1.16", "native:merman-render:0.10.0-alpha.2"),
                catalog.map { it.id }.toSet())
            for ((name, version, label, body) in expected) {
                val entry = catalog.single { it.id == "native:$name:$version" }
                assertEquals(name, entry.name)
                assertEquals(version, entry.version)
                assertEquals(label, entry.notices.single().title)
                assertEquals("Each logical heading retains the complete legal body", body.replace("\n", newline),
                    entry.notices.single().text)
            }
            val ratex = catalog.single { it.id == "native:ratex:0.1.16" }
            assertEquals("ratex", ratex.name)
            assertEquals("0.1.16", ratex.version)
            assertEquals(2, ratex.notices.size)
            assertEquals(mapOf("Apache-2.0" to mhchemBody.replace("\n", newline),
                "License" to katexBody.replace("\n", newline)), ratex.notices.associate { it.title to it.text })
            val render = catalog.single { it.id == "native:merman-render:0.10.0-alpha.2" }
            assertEquals("merman-render", render.name)
            assertEquals("0.10.0-alpha.2", render.version)
            assertEquals(2, render.notices.size)
            assertEquals(mapOf("Notices" to renderNotices.replace("\n", newline),
                "License" to xmlLicense.replace("\n", newline)), render.notices.associate { it.title to it.text })
        }
    }

    @Test fun indexesArtifactAndNoticeRowsWhileKeepingMetadataAndCompleteBodies() {
        val hash = "a".repeat(64)
        val unresolvedHash = "b".repeat(64)
        val unreferencedHash = "c".repeat(64)
        val separator = "=".repeat(72)
        val asset = """
            Current resolved inventory.
            org.jsoup:jsoup:1.23.2
              Declared license: The MIT License
              Notice: META-INF/LICENSE [$hash]

            g:constraint:2.0
              Declared license: Apache-2.0

            g:artifact:1.0
              Artifact: artifact.jar SHA-256 $hash

            g:unresolved:1.0
              Notice: META-INF/LICENSE [$unresolvedHash]

            g:malformed:1.0
              Notice: META-INF/LICENSE [unresolved]

            $separator
            Embedded license/notice SHA-256 $hash
            $separator
            Complete current MIT text.
            $separator
            Embedded license/notice SHA-256 $unreferencedHash
            $separator
            Unreferenced author attribution remains available.
            $separator
            Embedded license/notice SHA-256 $hash
            This mixed block is human provenance, not a standalone delimiter.
            $separator
            Embedded license/notice SHA-256 invalid
            $separator
            Historical inventory.
            org.jsoup:jsoup:1.21.2 — MIT
        """.trimIndent()
        for (newline in listOf("\n", "\r\n")) {
            val source = asset.replace("\n", newline)
            val catalog = licenseCatalog(mapOf("application-notices.txt" to source))
            assertEquals(setOf("org.jsoup:jsoup:1.23.2", "g:artifact:1.0", "g:unresolved:1.0", "g:malformed:1.0", "application"),
                catalog.map { it.id }.toSet())
            assertEquals("Complete current MIT text.", catalog.single { it.id == "org.jsoup:jsoup:1.23.2" }.notices.single().text)
            assertEquals("g:artifact:1.0\n  Artifact: artifact.jar SHA-256 $hash",
                catalog.single { it.id == "g:artifact:1.0" }.notices.single().text)
            assertEquals("g:unresolved:1.0\n  Notice: META-INF/LICENSE [$unresolvedHash]",
                catalog.single { it.id == "g:unresolved:1.0" }.notices.single().text)
            assertEquals("g:malformed:1.0\n  Notice: META-INF/LICENSE [unresolved]",
                catalog.single { it.id == "g:malformed:1.0" }.notices.single().text)
            val application = catalog.single { it.id == "application" }
            val blocks = source.split(Regex("(?m)^={72}\\r?$"))
            assertEquals("The complete inventory still attributes metadata-only coordinates", blocks.first().trim(),
                application.notices.single { it.title == "Inventory" }.text)
            assertTrue(application.notices.single { it.title == "Inventory" }.text.contains("g:constraint:2.0"))
            val expectedBodies = blocks.drop(1).map(String::trim).filter { it.isNotEmpty() }
                .filterNot { it == "Embedded license/notice SHA-256 $hash" || it == "Embedded license/notice SHA-256 $unreferencedHash" }
            assertEquals("Every complete legal/provenance body remains available, including mixed and invalid markers",
                expectedBodies, application.notices.filter { it.title == "Notices" }.map { it.text })
        }
    }

    @Test fun releaseAliasesKeepEveryLogicalIdentityAndReadEachBodyOnce() {
        val representative = "diagrams/licenses/closure-alpha-1.0.txt"
        val aliases = listOf("diagrams/licenses/closure-beta-2.0.txt", "diagrams/licenses/closure-gamma-3.0.txt")
        val body = "  Shared license\r\nCopyright © Authors\r\n  ".toByteArray(Charsets.UTF_8)
        val distinct = "Different author attribution.\n".toByteArray(Charsets.UTF_8)
        val physical = mapOf(representative to body, "other-notices.txt" to distinct)
        val original = physical.mapValues { it.value.toString(Charsets.UTF_8) }.toMutableMap()
        aliases.forEach { original[it] = body.toString(Charsets.UTF_8) }
        val index = "AllDoc notice aliases v1\n" + aliases.joinToString("\n", postfix = "\n") {
            "$it\t$representative\t26f074bc6bc4a4dec610dd3f3fac4809473592b32b5f8d1493a6e35bb454ca39\t42"
        }
        val reads = mutableMapOf<String, Int>()
        val expanded = licenseAssetTexts(physical.keys.toList(), index) { path ->
            reads[path] = (reads[path] ?: 0) + 1
            requireNotNull(physical[path]) { "An omitted alias must never be read as a file" }
        }
        assertEquals(original, expanded)
        assertEquals(licenseCatalog(original.toSortedMap()), licenseCatalog(expanded))
        assertEquals(physical.keys.associateWith { 1 }, reads)
        aliases.forEach { assertSame(expanded.getValue(representative), expanded.getValue(it)) }
        assertEquals(original, licenseAssetTexts(original.keys.toList(), null) { original.getValue(it).toByteArray(Charsets.UTF_8) })
        assertEquals(physical.mapValues { it.value.toString(Charsets.UTF_8) },
            licenseAssetTexts(physical.keys.toList(), "AllDoc notice aliases v1\n") { physical.getValue(it) })
    }

    @Test fun invalidAliasesCannotSilentlyDropOrMisattributeNotices() {
        val target = "diagrams/licenses/closure-alpha-1.0.txt"
        val alias = "diagrams/licenses/closure-beta-2.0.txt"
        val another = "diagrams/licenses/closure-gamma-3.0.txt"
        val bytes = "  Shared license\r\nCopyright © Authors\r\n  ".toByteArray(Charsets.UTF_8)
        val hash = "26f074bc6bc4a4dec610dd3f3fac4809473592b32b5f8d1493a6e35bb454ca39"
        val size = 42
        val row = "$alias\t$target\t$hash\t$size"
        val indices = listOf(
            "bad header\n$row", "AllDoc notice aliases v1\n$alias\t$target\t$hash",
            "AllDoc notice aliases v1\n../$alias\t$target\t$hash\t$size",
            "AllDoc notice aliases v1\n$alias\t$target\tinvalid\t$size",
            "AllDoc notice aliases v1\n$alias\t$target\t$hash\t-1",
            "AllDoc notice aliases v1\n$alias\t$target\t$hash\t+$size",
            "AllDoc notice aliases v1\n$alias\t$target\t$hash\t0$size",
            "AllDoc notice aliases v1\n$row\n$row",
            "AllDoc notice aliases v1\n$alias\t$alias\t$hash\t$size",
            "AllDoc notice aliases v1\n$alias\t$another\t$hash\t$size",
            "AllDoc notice aliases v1\n$another\t$alias\t$hash\t$size\n$row",
            "AllDoc notice aliases v1\n$alias\t$target\t$hash\t${size + 1}",
            "AllDoc notice aliases v1\n$alias\t$target\t${"0".repeat(64)}\t$size",
            "AllDoc notice aliases v1\n$row\n$another\t$target\t$hash\t${size + 1}")
        for (index in indices) {
            try {
                licenseAssetTexts(listOf(target), index) { bytes }
                fail("Invalid alias index must fail the complete load")
            } catch (_: IllegalArgumentException) { }
        }
        try {
            licenseAssetTexts(listOf(target, alias), "AllDoc notice aliases v1\n$row") { bytes }
            fail("An alias must not replace a separate physical notice")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun bundledCatalogKeepsEveryLegalLineAndIndexesActualDependencies() {
        val directory = listOf(File("src/main/assets"), File("app/src/main/assets")).first { it.isDirectory }
        val sourceBytes = directory.listFiles()!!.filter { it.name.endsWith("notices.txt") || it.name.endsWith("license.txt") }
            .associate { it.name to it.readBytes() }.toMutableMap()
        val diagramNotices = File(directory, "diagrams/licenses").listFiles()!!.filter { it.extension == "txt" }
        diagramNotices.forEach { sourceBytes["diagrams/licenses/${it.name}"] = it.readBytes() }
        val nativeUiNotice = listOf(File("third_party/native-ui/assets/native-ui-notices.txt"),
            File("../third_party/native-ui/assets/native-ui-notices.txt")).first { it.isFile }
        sourceBytes["native-ui-notices.txt"] = nativeUiNotice.readBytes()
        assertFalse(sourceBytes.containsKey("tesseract-license.txt"))
        assertFalse(sourceBytes.containsKey("leptonica-license.txt"))
        assertFalse(sourceBytes.containsKey("reverb-noise-license.txt"))
        assertFalse(File(directory.parentFile, "res/drawable-nodpi/reader_noise.png").exists())
        val carlitoAsset = "fonts/catalog/carlito-OFL.txt"
        val liberationAsset = "fonts/catalog/liberation-sans-OFL.txt"
        sourceBytes[liberationAsset] = File(directory, liberationAsset).readBytes()
        sourceBytes[carlitoAsset] = File(directory, carlitoAsset).readBytes()
        val excludedNotices = setOf("diagrams/licenses/closure-viz-js-3.31.0.txt",
            "diagrams/licenses/closure-Emscripten-runtime-6.0.10.txt", "diagrams/licenses/closure-Expat-2.8.5.txt") +
            File(directory.parentFile, "legacy-diagram-declaration-notices.txt").readLines()
        assertTrue("Excluded package wrappers remain present in the source tree", sourceBytes.keys.containsAll(excludedNotices))
        val assets = sourceBytes.filterKeys { it !in excludedNotices }.toSortedMap().mapValues { it.value.toString(Charsets.UTF_8) }
        val catalog = licenseCatalog(assets)
        val index = File(directory.parentFile, NOTICE_ALIASES_ASSET).readText()
        val removed = index.lineSequence().drop(1).filter { it.isNotEmpty() }.map { it.substringBefore('\t') }.toSet()
        assertEquals("The reviewed manifest contains only the 41 selected duplicate physical entries", 41, removed.size)
        val aliasPaths = index.lineSequence().drop(1).filter { it.isNotEmpty() }
            .flatMap { it.split('\t').take(2).asSequence() }.toSet()
        assertTrue("No excluded wrapper supplies or names a retained alias", excludedNotices.none { it in aliasPaths })
        val packaged = sourceBytes.filterKeys { it !in removed && it !in excludedNotices }
        val reads = mutableMapOf<String, Int>()
        val expanded = licenseAssetTexts(packaged.keys.toList(), index) { path ->
            reads[path] = (reads[path] ?: 0) + 1
            packaged.getValue(path)
        }
        assertEquals("Every retained logical asset retains its complete decoded body", assets, expanded)
        assertEquals("Every catalog ID, component name, version and notice remains exact", catalog, licenseCatalog(expanded))
        assertEquals(packaged.keys.associateWith { 1 }, reads)
        assertEquals(catalog.size, catalog.map { it.id }.distinct().size)
        for (id in listOf("documents", "office", "application", "native-ui",
            "androidsvg-notices.txt", "material-icons-license.txt", "octicons", "font-catalog:carlito"))
            assertTrue(id, catalog.any { it.id == id })
        val carlito = catalog.single { it.id == "font-catalog:carlito" }
        assertFalse(catalog.any { it.id == "tesseract" || it.id == "leptonica" })
        assertEquals("Carlito downloadable font catalog", carlito.name)
        assertEquals("1.104", carlito.version)
        assertEquals("SIL Open Font License 1.1", carlito.notices.single().title)
        assertEquals("The downloadable catalog retains the entire original OFL once",
            assets.getValue(carlitoAsset).trim(), carlito.notices.single().text)
        val liberation = catalog.single { it.id == "font-catalog:liberation-sans" }
        assertEquals("Liberation Sans, Serif and Mono downloadable font catalog", liberation.name)
        assertEquals("2.1.5", liberation.version)
        assertEquals("SIL Open Font License 1.1", liberation.notices.single().title)
        assertEquals(assets.getValue(liberationAsset).trim(), liberation.notices.single().text)
        val octicons = catalog.single { it.id == "octicons" }
        assertEquals("GitHub Octicons", octicons.name)
        assertEquals("MIT", octicons.notices.single().title)
        assertEquals(assets.getValue("octicons-license.txt").trim(), octicons.notices.single().text)
        // The PDF bundle starts directly with dependency sections, without an overview entry.
        assertTrue("PDF dependency notices", licenseCatalog(mapOf("pdf-notices.txt" to assets.getValue("pdf-notices.txt")))
            .any { it.name == "lopdf" && it.notices.isNotEmpty() })
        for (name in listOf("DeckCraft", "GridCraft", "WordCraft", "adler2", "jsoup", "activity-ktx"))
            assertTrue(name, catalog.any { it.name == name })
        assertTrue("Current Activity dependency", catalog.any { it.id.startsWith("androidx.activity:activity-ktx:") })
        val inventory = catalog.single { it.id == "application" }.notices.single { it.title == "Inventory" }.text
        val applicationBlocks = assets.getValue("application-notices.txt").split(Regex("(?m)^={72}\\r?$"))
        val embeddedMarker = Regex("^Embedded license/notice SHA-256 [a-f0-9]{64}$")
        val markerBlocks = applicationBlocks.drop(1).map(String::trim).filter(embeddedMarker::matches).toSet()
        assertEquals("The complete resolved inventory is retained verbatim", applicationBlocks.first().trim(), inventory)
        val applicationBodies = catalog.single { it.id == "application" }.notices.map { it.text }.toSet()
        for (body in applicationBlocks.drop(1).map(String::trim).filter { it.isNotEmpty() && it !in markerBlocks })
            assertTrue("Every complete application legal/provenance block remains readable", body in applicationBodies)
        assertTrue("Hash delimiters are not standalone product notices", applicationBodies.none { it in markerBlocks })
        assertTrue("Current source-built AndroidSVG module remains in the resolved inventory",
            inventory.lineSequence().any { it.trim() == "project ':androidsvg'" })
        val androidSvgNotice = catalog.single { it.id == "androidsvg-notices.txt" }.notices.single().text
        assertEquals("The source-built module retains its complete licence and source attribution",
            assets.getValue("androidsvg-notices.txt").trim(), androidSvgNotice)
        assertTrue("The replaced Maven artifact remains explicit upstream provenance",
            androidSvgNotice.contains("Original upstream artifact: com.caverock:androidsvg-aar:1.4"))
        assertFalse("The replaced upstream AAR must not be indexed as a current resolved dependency",
            catalog.any { it.id.startsWith("com.caverock:androidsvg-aar:") })
        assertFalse("Historical Compose attribution must not become a current dependency entry",
            catalog.any { it.id.count { character -> character == ':' } == 2 && it.id.contains("compose", ignoreCase = true) })
        for (prefix in listOf("closure-mermaid-", "closure-viz-js-", "closure-Graphviz-", "closure-DOMPurify-"))
            assertTrue(prefix, diagramNotices.any { it.name.startsWith(prefix) && "dependency" !in it.name })
        for (notice in diagramNotices) {
            val path = "diagrams/licenses/${notice.name}"
            assertEquals(notice.name, path !in excludedNotices, catalog.any { it.id == path })
        }
        val nativeNotices = listOf(File("../native/render/notices"), File("native/render/notices")).first { it.isDirectory }
        for ((name, file) in listOf("expat" to "expat-2.8.5-COPYING",
            "android-ndk-libunwind" to "android-ndk-libunwind-30.0.16248370-LICENSE.TXT")) {
            val body = File(nativeNotices, file).readText().trim()
            assertTrue("$name retains its logical native attribution", assets.getValue("render-notices.txt")
                .lineSequence().any { it == "native/render/notices/$file" })
            assertTrue("$name retains its complete legal body", catalog.any { entry ->
                entry.name == name && entry.notices.any { it.text == body }
            })
        }
        val retained = catalog.flatMap { it.notices }.flatMap { it.text.lineSequence().map(String::trim).toList() }.toSet()
        for ((asset, text) in assets) for (line in text.lineSequence()) {
            val legal = line.trim()
            if (asset == "application-notices.txt" && legal in markerBlocks) continue
            if (legal.length > 30 && !legal.startsWith("=====") && !legal.startsWith("native/") &&
                !legal.startsWith("doc-") && !legal.startsWith("Sources:") && !legal.startsWith("Notice SHA-256:"))
                assertTrue("$asset: $legal", legal in retained)
        }
    }
}
