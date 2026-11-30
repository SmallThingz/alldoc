package app.smallthingz.alldoc.render

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.engine.DiagramFontAxis
import app.smallthingz.alldoc.engine.DiagramSystemFontCatalog
import app.smallthingz.alldoc.engine.DiagramSystemFontFace
import app.smallthingz.alldoc.engine.DiagramSystemFontSource
import app.smallthingz.alldoc.fonts.DocumentFontFormat
import app.smallthingz.alldoc.fonts.DocumentFontOriginKind
import app.smallthingz.alldoc.fonts.DocumentFontFamilyMatch
import app.smallthingz.alldoc.fonts.DocumentFontFaceMatch
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeDocumentFontsTest {
    @Test fun inspectionKeepsActualFaceAttributesAndRejectsMissingCollectionFace() {
        val face = JSONObject().put("family", "Carlito").put("subfamily", "Bold Italic")
            .put("weight", 700).put("italic", true).put("collectionIndex", 0).put("axes", JSONArray())
        val root = JSONObject().put("version", 1).put("format", "TTF").put("faces", JSONArray().put(face))
        val result = NativeDocumentFonts.inspection(root.toString().toByteArray())
        assertEquals(DocumentFontFormat.TTF, result.format)
        assertEquals("Carlito", result.faces.single().family)
        assertEquals(700, result.faces.single().weight)
        assertTrue(result.faces.single().italic)
        face.put("collectionIndex", 1)
        try { NativeDocumentFonts.inspection(root.toString().toByteArray()); fail("Missing collection face accepted") }
        catch (_: IOException) { }
    }

    @Test fun nativeFailureAndWrongGenerationCannotPublishAsEmptySuccessfulUsage() {
        try { NativeDocumentFonts.inspection("{\"version\":1,\"error\":\"Font parser rejected this file\"}".toByteArray()); fail("Native error accepted") }
        catch (failure: IOException) { assertEquals("Font parser rejected this file", failure.message) }
        val generation = "a".repeat(64)
        val root = JSONObject().put("version", 1).put("generation", generation)
            .put("scope", "CURRENT_LAYOUT_PRIMARY_FACES").put("truncated", false).put("observations", JSONArray())
        try { NativeDocumentFonts.usage(root.toString().toByteArray(), "b".repeat(64), 2); fail("Stale generation accepted") }
        catch (_: IOException) { }
        val usage = NativeDocumentFonts.usage(root.toString().toByteArray(), generation, 2)
        assertEquals(2, usage.page)
        assertEquals(generation, usage.generation)
        assertTrue(usage.observations.isEmpty())
        assertFalse(usage.truncated)
    }

    @Test fun observedFaceKeepsAuthoritativeStatusAndUnknownSynthesis() {
        val generation = "a".repeat(64)
        val identity = "c".repeat(64)
        val face = JSONObject().put("requestedFamily", "Calibri").put("requestedWeight", 400)
            .put("requestedItalic", false).put("resolvedFamily", "Carlito").put("resolvedStyle", "Regular")
            .put("resolvedWeight", 400.0).put("resolvedItalic", false).put("sha256", identity)
            .put("collectionIndex", 1).put("synthesizedBold", JSONObject.NULL).put("synthesizedItalic", false)
            .put("origin", "MANAGED").put("familyMatch", "SUBSTITUTE").put("faceMatch", "UNKNOWN")
        val root = JSONObject().put("version", 1).put("generation", generation)
            .put("scope", "CURRENT_LAYOUT_PRIMARY_FACES").put("truncated", true)
            .put("observations", JSONArray().put(face))
        val usage = NativeDocumentFonts.usage(root.toString().toByteArray(), generation, 4)
        val observed = usage.observations.single()
        assertEquals("Calibri", observed.requestedFamily)
        assertEquals("Carlito", observed.resolvedFamily)
        assertEquals(identity, observed.sha256)
        assertEquals(1, observed.collectionIndex)
        assertNull(observed.hasFvar)
        for (value in listOf(true, false)) {
            face.put("hasFvar", value)
            assertEquals(value, NativeDocumentFonts.usage(root.toString().toByteArray(), generation, 4).observations.single().hasFvar)
        }
        assertNull(observed.synthesizedBold)
        assertEquals(false, observed.synthesizedItalic)
        assertEquals(DocumentFontOriginKind.MANAGED, observed.origin)
        assertEquals(DocumentFontFamilyMatch.SUBSTITUTE, observed.familyMatch)
        assertEquals(DocumentFontFaceMatch.UNKNOWN, observed.faceMatch)
        assertTrue(usage.truncated)
        for (field in listOf("origin", "familyMatch", "faceMatch")) {
            val prior = face.getString(field)
            face.put(field, "UNRECOGNIZED")
            try { NativeDocumentFonts.usage(root.toString().toByteArray(), generation, 4); fail("Unknown $field accepted") }
            catch (_: IOException) { }
            face.put(field, prior)
        }
    }


    @Test fun legacySystemFontInventoryKeepsConfiguredInstancesAndCopiesOnlySelectedBody() {
        val root = Files.createTempDirectory(
            InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath(), "system-font-config-",
        ).toFile()
        try {
            val fonts = File(root, "fonts").also { assertTrue(it.mkdir()) }
            val bytes = ByteArray(73) { (it * 7).toByte() }
            val selected = File(fonts, "selected.ttc").also { it.writeBytes(bytes) }
            val missingUnselected = File(fonts, "unselected.ttf")
            val xml = """
                <familyset>
                  <family name="configured-serif" lang="en-Latn" variant="elegant">
                    <font index="2" weight="650" style="italic" fallbackFor="serif">
                      selected.ttc<axis tag="wght" stylevalue="625.5"/>
                    </font>
                  </family>
                  <family lang="ja" variant="compact"><font>unselected.ttf</font></family>
                  <alias name="weighted" to="configured-serif" weight="600"/>
                  <alias name="plain" to="configured-serif"/>
                </familyset>
            """.trimIndent()
            var inputClosed = false
            val input = object : ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)) {
                override fun close() { inputClosed = true; super.close() }
            }
            DiagramSystemFontCatalog.fromLegacyConfig(input, fonts) {}.use { catalog ->
                assertTrue(inputClosed)
                assertEquals(DiagramSystemFontSource.ANDROID_FONT_CONFIG, catalog.source)
                assertEquals(2, catalog.faces.size)
                val face = catalog.faces[0]
                assertEquals(selected.canonicalFile, face.file)
                assertEquals(2, face.collectionIndex)
                assertEquals(650, face.weight)
                assertTrue(face.italic)
                assertEquals(listOf(DiagramFontAxis("wght", 625.5f)), face.axes)
                assertEquals(0, face.configuredFamilyOrdinal)
                assertEquals("configured-serif", face.configuredFamilyName)
                assertEquals("en-Latn", face.language)
                assertEquals("elegant", face.variant)
                assertEquals("serif", face.fallbackFor)
                val fallback = catalog.faces[1]
                assertEquals(1, fallback.configuredFamilyOrdinal)
                assertNull(fallback.configuredFamilyName)
                assertEquals("ja", fallback.language)
                assertEquals("compact", fallback.variant)
                assertEquals(0, fallback.collectionIndex)
                assertEquals(400, fallback.weight)
                assertFalse(fallback.italic)
                assertTrue(fallback.axes.isEmpty())
                assertNull(fallback.fallbackFor)
                assertEquals(listOf("weighted", "plain"), catalog.aliases.map { it.name })
                assertEquals(listOf("configured-serif", "configured-serif"), catalog.aliases.map { it.target })
                assertEquals(listOf(600, null), catalog.aliases.map { it.weight })
                assertFalse(missingUnselected.exists())
                val destination = File(root, "selected-copy.bin")
                val copied = catalog.copySelected(face, destination) {}
                assertSame(face, copied.instance)
                assertEquals(destination, copied.file)
                assertEquals(bytes.size.toLong(), copied.bytes)
                assertArrayEquals(bytes, destination.readBytes())
                val expectedHash = MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it.toInt() and 255) }
                assertEquals(expectedHash, copied.sha256)
                val sentinelBytes = "existing destination must survive".toByteArray(Charsets.UTF_8)
                val sentinel = File(root, "keep-existing.bin").also { it.writeBytes(sentinelBytes) }
                assertTrue("The overwrite oracle must use a writable destination", sentinel.canWrite())
                try { catalog.copySelected(face, sentinel) {}; fail("Existing destination was overwritten") }
                catch (_: IOException) { }
                assertArrayEquals(sentinelBytes, sentinel.readBytes())
                assertArrayEquals(bytes, destination.readBytes())
                assertFalse(missingUnselected.exists())
                assertEquals(setOf("fonts", "selected-copy.bin", "keep-existing.bin"), root.listFiles()!!.map { it.name }.toSet())
                assertArrayEquals(bytes, selected.readBytes())
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun selectedSystemFontBodyRejectsForeignOwnershipButSurvivesAdmittedCatalogClose() {
        val root = Files.createTempDirectory(
            InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath(), "system-font-owner-",
        ).toFile()
        try {
            val bytes = "owned synthetic body".toByteArray(Charsets.UTF_8)
            File(root, "selected.ttf").writeBytes(bytes)
            val xml = "<familyset><family><font>selected.ttf</font></family></familyset>"
            DiagramSystemFontCatalog.fromLegacyConfig(xml.byteInputStream(), root) {}.use { catalog ->
                val face = catalog.faces.single()
                val foreign = DiagramSystemFontFace(face.file, face.collectionIndex, face.weight, face.italic,
                    face.axes, face.configuredFamilyOrdinal, face.configuredFamilyName,
                    face.language, face.variant, face.fallbackFor)
                val foreignDestination = File(root, "foreign.bin")
                try { catalog.copySelected(foreign, foreignDestination) {}; fail("Foreign descriptor was accepted") }
                catch (_: IllegalArgumentException) { }
                assertFalse(foreignDestination.exists())
                val destination = File(root, "admitted.bin")
                var closedAfterAdmission = false
                val copied = catalog.copySelected(face, destination) {
                    // A fresh destination only exists after ownership admission and CREATE_NEW.
                    if (!closedAfterAdmission && destination.exists()) {
                        closedAfterAdmission = true
                        catalog.close()
                    }
                }
                assertTrue(closedAfterAdmission)
                assertSame(face, copied.instance)
                assertArrayEquals(bytes, destination.readBytes())
                val closedDestination = File(root, "after-close.bin")
                try { catalog.copySelected(face, closedDestination) {}; fail("Closed inventory admitted a new copy") }
                catch (_: IllegalStateException) { }
                assertFalse(closedDestination.exists())
                assertArrayEquals(bytes, File(root, "selected.ttf").readBytes())
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun legacySystemFontConfigRejectsMalformedEscapingAndDoctypeInputAndClosesStreams() {
        val root = Files.createTempDirectory(
            InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath(), "system-font-reject-",
        ).toFile()
        try {
            val rejected = listOf(
                "<familyset><family><font>selected.ttf</font>",
                "<familyset><family><font>../escape.ttf</font></family></familyset>",
                "<!DOCTYPE familyset [<!ENTITY body 'selected.ttf'>]><familyset><family><font>&body;</font></family></familyset>",
            )
            for (xml in rejected) {
                var inputClosed = false
                val input = object : ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)) {
                    override fun close() { inputClosed = true; super.close() }
                }
                try {
                    DiagramSystemFontCatalog.fromLegacyConfig(input, root) {}.use {
                        fail("Invalid system font configuration was accepted: $xml")
                    }
                } catch (_: IOException) { }
                assertTrue(inputClosed)
                assertTrue(root.listFiles()!!.isEmpty())
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun cancelledSelectedSystemFontCopyRemovesOnlyItsPartiallyWrittenDestination() {
        val root = Files.createTempDirectory(
            InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath(), "system-font-cancel-",
        ).toFile()
        try {
            val bytes = ByteArray(32 * 1024 + 17) { (it * 31).toByte() }
            val selected = File(root, "selected.ttf").also { it.writeBytes(bytes) }
            val sibling = File(root, "keep.bin").also { it.writeText("preserved") }
            val destination = File(root, "partial.bin")
            val cancellation = CancellationException("Owned partial-copy cancellation")
            var observedPartialWrite = false
            val xml = "<familyset><family><font>selected.ttf</font></family></familyset>"
            DiagramSystemFontCatalog.fromLegacyConfig(xml.byteInputStream(), root) {}.use { catalog ->
                try {
                    catalog.copySelected(catalog.faces.single(), destination) {
                        if (destination.length() in 1L until bytes.size.toLong()) {
                            observedPartialWrite = true
                            throw cancellation
                        }
                    }
                    fail("Cancelled copy returned success")
                } catch (failure: CancellationException) { assertSame(cancellation, failure) }
                assertTrue(observedPartialWrite)
                assertFalse(destination.exists())
                assertEquals("preserved", sibling.readText())
                assertArrayEquals(bytes, selected.readBytes())
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun rejectedMainThreadSystemFontConfigStillClosesItsOwnedInput() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var inputClosed = false
        val xml = "<familyset><family><font>unused.ttf</font></family></familyset>"
        val input = object : ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)) {
            override fun close() { inputClosed = true; super.close() }
        }
        var failure: Throwable? = null
        instrumentation.runOnMainSync {
            try {
                DiagramSystemFontCatalog.fromLegacyConfig(input, instrumentation.targetContext.cacheDir) {}.use { }
            } catch (caught: Throwable) { failure = caught }
        }
        assertTrue("Main-thread discovery must be rejected", failure is IllegalStateException)
        assertTrue("Rejected discovery still owns and closes its supplied stream", inputClosed)
    }

    @Test fun configuredSystemFamilyMetadataRequiresOneExactObservedInstance() {
        val root = Files.createTempDirectory(
            InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath(), "system-font-match-",
        ).toFile()
        try {
            val axes = listOf(DiagramFontAxis("wdth", 100f), DiagramFontAxis("wght", 625.5f))
            val observed = DiagramSystemFontFace(File(root, "unused/../face.ttc"), 2, 650, true, axes,
                99, "stale-name", "stale-language", "stale-variant", "stale-fallback")
            fun configured(file: File? = File(root, "face.ttc"), index: Int = 2, weight: Int = 650,
                italic: Boolean = true, selectedAxes: List<DiagramFontAxis> = axes.reversed(),
                ordinal: Int = 7, family: String = "serif") =
                DiagramSystemFontFace(file, index, weight, italic, selectedAxes,
                    ordinal, family, "en-Latn", "elegant", null)
            fun assertObservedTuple(face: DiagramSystemFontFace) {
                assertSame(observed.file, face.file)
                assertEquals(observed.collectionIndex, face.collectionIndex)
                assertEquals(observed.weight, face.weight)
                assertEquals(observed.italic, face.italic)
                assertEquals(observed.axes, face.axes)
            }
            val binding = configured()
            val matched = DiagramSystemFontCatalog.matchConfiguredFaces(listOf(observed), listOf(binding)) {}.single()
            assertObservedTuple(matched)
            assertEquals(7, matched.configuredFamilyOrdinal)
            assertEquals("serif", matched.configuredFamilyName)
            assertEquals("en-Latn", matched.language)
            assertEquals("elegant", matched.variant)
            assertNull(matched.fallbackFor)
            val nonMatches = listOf(
                emptyList(),
                listOf(configured(file = File(root, "other.ttc"))),
                listOf(configured(index = 1)),
                listOf(configured(weight = 700)),
                listOf(configured(italic = false)),
                listOf(configured(selectedAxes = listOf(DiagramFontAxis("wdth", 100f), DiagramFontAxis("wght", 626f)))),
                listOf(configured(selectedAxes = axes.take(1))),
                listOf(binding, configured(ordinal = 8, family = "monospace")),
                listOf(binding, binding),
            )
            for (configuration in nonMatches) {
                val rejected = DiagramSystemFontCatalog.matchConfiguredFaces(listOf(observed), configuration) {}.single()
                assertObservedTuple(rejected)
                assertNull(rejected.configuredFamilyOrdinal)
                assertNull(rejected.configuredFamilyName)
                assertNull(rejected.language); assertNull(rejected.variant); assertNull(rejected.fallbackFor)
                assertTrue("Absent, mismatched or ambiguous config cannot admit a guessed family",
                    DiagramSystemFontCatalog.selectOrdinaryFaces(listOf(rejected)) {}.isEmpty())
            }
            val fileless = DiagramSystemFontFace(null, 2, 650, true, axes, 7, "serif")
            val unmatched = DiagramSystemFontCatalog.matchConfiguredFaces(listOf(fileless), listOf(binding)) {}.single()
            assertNull(unmatched.file); assertNull(unmatched.configuredFamilyName)
            assertEquals(axes, unmatched.axes)
            assertTrue("Matching metadata must not read or copy any font body", root.listFiles()!!.isEmpty())
        } finally { root.deleteRecursively() }
    }

    @Test fun ordinarySystemStylesSelectRealInstancesWithoutSynthesizingOrCopyingTheInventory() {
        val root = Files.createTempDirectory(
            InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath(), "system-font-style-",
        ).toFile()
        try {
            fun face(name: String?, ordinal: Int?, weight: Int, italic: Boolean, leaf: String,
                fallbackFor: String? = null) = DiagramSystemFontFace(File(root, leaf), 0, weight, italic,
                    emptyList(), ordinal, name, fallbackFor = fallbackFor)
            val expected = mutableListOf<DiagramSystemFontFace>()
            val inventory = mutableListOf<DiagramSystemFontFace>()
            for ((ordinal, name) in listOf("sans-serif", "serif", "monospace").withIndex()) {
                for (italic in listOf(false, true)) for (weight in listOf(400, 700)) {
                    val actual = face(name, ordinal, weight, italic, "$name-$weight-$italic.ttf")
                    expected += actual; inventory += actual
                }
                inventory += face(name, ordinal, 300, false, "$name-light.ttf")
                inventory += face(name, ordinal, 900, true, "$name-black-italic.ttf")
                inventory += face(name, ordinal, 400, false, "$name-fallback.ttf", name)
                inventory += face(name, ordinal, 0, false, "$name-invalid.ttf")
            }
            inventory += face("Custom", 10, 400, false, "sans-serif.ttf")
            inventory += face(null, 11, 400, false, "serif.ttf")
            inventory += face("sans-serif", null, 700, true, "monospace.ttf")
            val selected = DiagramSystemFontCatalog.selectOrdinaryFaces(inventory) {}
            assertEquals("At most four real style choices belong to each of three generic families", 12, selected.size)
            assertTrue(expected.all { wanted -> selected.any { it === wanted } })
            assertTrue(selected.all { actual -> expected.any { it === actual } })
            inventory.clear()
            assertEquals("Selection owns an immutable list of the observed references", 12, selected.size)
            assertThrows(UnsupportedOperationException::class.java) { (selected as MutableList<DiagramSystemFontFace>).clear() }

            val light = face("serif", 0, 300, false, "light.ttf")
            val medium = face("serif", 0, 500, false, "medium.ttf")
            val semibold = face("serif", 0, 600, false, "semibold.ttf")
            val heavy = face("serif", 0, 800, false, "heavy.ttf")
            val realFallbacks = DiagramSystemFontCatalog.selectOrdinaryFaces(listOf(light, medium, semibold, heavy)) {}
            assertEquals(2, realFallbacks.size)
            assertSame("CSS normal chooses the available medium before a lighter face", medium, realFallbacks[0])
            assertSame("CSS bold chooses the available heavier face before a lighter face", heavy, realFallbacks[1])
            assertTrue("An absent italic style must stay absent", realFallbacks.none { it.italic })
            val single = face("monospace", 4, 650, false, "single.ttf")
            assertSame("One actual reference selected for both weights is admitted once", single,
                DiagramSystemFontCatalog.selectOrdinaryFaces(listOf(single, single)) {}.single())
            val ambiguous = listOf(face("sans-serif", 5, 400, false, "first.ttf"),
                face("sans-serif", 6, 700, false, "second.ttf"))
            assertTrue("Two configured owners of one generic name are not guessed between",
                DiagramSystemFontCatalog.selectOrdinaryFaces(ambiguous) {}.isEmpty())
            assertTrue("Metadata-only style selection must not materialize all missing body paths", root.listFiles()!!.isEmpty())
        } finally { root.deleteRecursively() }
    }

    @Test fun ordinaryCatalogSelectionKeepsOwnedReferencesAndCopiesOnlyTheSelectedBody() {
        val root = Files.createTempDirectory(
            InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath(), "system-font-ordinary-copy-",
        ).toFile()
        try {
            val fonts = File(root, "fonts").also { assertTrue(it.mkdir()) }
            val bytes = "owned selected system body".toByteArray(Charsets.UTF_8)
            val source = File(fonts, "selected.ttf").apply { writeBytes(bytes) }
            val xml = """
                <familyset>
                  <family name="serif">
                    <font weight="400" style="normal">selected.ttf</font>
                    <font weight="700" fallbackFor="serif">missing-fallback.ttf</font>
                  </family>
                  <family name="Custom"><font>missing-custom.ttf</font></family>
                  <family lang="ja"><font>missing-unnamed.ttf</font></family>
                  <family name="sans-serif"><font>missing-first-owner.ttf</font></family>
                  <family name="sans-serif"><font>missing-second-owner.ttf</font></family>
                </familyset>
            """.trimIndent()
            DiagramSystemFontCatalog.fromLegacyConfig(xml.byteInputStream(), fonts) {}.use { catalog ->
                assertEquals(6, catalog.faces.size)
                val selected = catalog.ordinaryFaces {}.single()
                assertSame(catalog.faces.first(), selected)
                assertEquals("serif", selected.configuredFamilyName)
                assertEquals(400, selected.weight); assertFalse(selected.italic)
                assertEquals(setOf("fonts"), root.listFiles()!!.map { it.name }.toSet())
                assertEquals(setOf("selected.ttf"), fonts.listFiles()!!.map { it.name }.toSet())
                val destination = File(root, "selected-copy.bin")
                val copy = catalog.copySelected(selected, destination) {}
                assertSame(selected, copy.instance)
                assertArrayEquals(bytes, destination.readBytes())
                assertArrayEquals(bytes, source.readBytes())
                assertEquals(setOf("fonts", "selected-copy.bin"), root.listFiles()!!.map { it.name }.toSet())
                assertEquals(setOf("selected.ttf"), fonts.listFiles()!!.map { it.name }.toSet())
                catalog.close()
                assertThrows(IllegalStateException::class.java) { catalog.ordinaryFaces {} }
            }
        } finally { root.deleteRecursively() }
    }
}
