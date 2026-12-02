package app.smallthingz.alldoc.fonts

import app.smallthingz.alldoc.engine.diagramFallbackFamilies
import app.smallthingz.alldoc.engine.CopiedDiagramSystemFont
import app.smallthingz.alldoc.engine.DiagramBackendIdentity
import app.smallthingz.alldoc.engine.DiagramFontBaseline
import app.smallthingz.alldoc.engine.DiagramFontOrigin
import app.smallthingz.alldoc.engine.DiagramFontPlan
import app.smallthingz.alldoc.engine.DiagramFontPolicy
import app.smallthingz.alldoc.engine.DiagramFontAxis
import app.smallthingz.alldoc.engine.DiagramLayoutIdentity
import app.smallthingz.alldoc.engine.DiagramSelectionMode
import app.smallthingz.alldoc.engine.DiagramSvgCache
import app.smallthingz.alldoc.engine.DiagramSvgPayload
import app.smallthingz.alldoc.engine.DiagramSystemFontFace
import app.smallthingz.alldoc.engine.DiagramSystemFontInstance
import app.smallthingz.alldoc.engine.DiagramSystemFontSource
import app.smallthingz.alldoc.engine.DiagramTextDescription
import app.smallthingz.alldoc.engine.NativeDiagramFontPlan
import app.smallthingz.alldoc.engine.ReusableDiagramSvg
import app.smallthingz.alldoc.ui.PreviewFontDependency
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.security.MessageDigest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DocumentFontStoreTest {
    private val font = "owned store fixture bytes; parser is injected".toByteArray()
    private val face = FontFaceMetadata("Owned Sans", "Regular", 400, false, 0)
    private val imported = DocumentFontOrigin("import:owned", "Owned font", "", "", true)
    private val downloaded = DocumentFontOrigin("catalog:owned:1", "Owned font", "1", "Owned fixture notice", false)
    private fun inspector() = DocumentFontInspector { file, check ->
        check()
        if (!file.readBytes().contentEquals(font)) throw IOException("Not the owned font fixture")
        InspectedDocumentFont(DocumentFontFormat.TTF, listOf(face))
    }
    private fun newStore(root: File) = DocumentFontStore(root, inspector(), java.util.concurrent.Executor { it.run() })
    private inline fun inStore(block: (File) -> Unit) {
        val root = Files.createTempDirectory("document-font-store-test").toFile()
        try { block(root) } finally { root.deleteRecursively() }
    }
    private fun install(store: DocumentFontStore, origin: DocumentFontOrigin = imported) = store.install(
        font.inputStream(), origin, 1024,
        expectedSha256 = if (origin.imported) null else sha(font),
        expectedBytes = if (origin.imported) null else font.size.toLong(), check = {})
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    @Test fun diagramFallbackUsesInstalledFacesOnlyAfterExistingFamiliesInStableCollectionOrder() = inStore { root ->
        val store = newStore(root)
        val preferred = listOf("System Sans", "Bundled Sans")
        for (origin in listOf(downloaded, imported)) {
            install(store, origin)
            store.acquire {}.use { snapshot ->
                assertEquals(preferred + face.family, diagramFallbackFamilies(preferred, snapshot.faces))
            }
        }
        val file = File(root, "unused.ttc")
        fun managed(sha: Char, index: Int, family: String) = ManagedFontFace(file, sha.toString().repeat(64),
            face.copy(collectionIndex = index, family = family))
        val rows = listOf(managed('c', 1, "CJK KR"), managed('a', 0, " bundled SANS "),
            managed('c', 0, "CJK JP"), managed('b', 0, "Extra Sans"), managed('d', 0, "cjk jp"))
        val expected = preferred + listOf("Extra Sans", "CJK JP", "CJK KR")
        assertEquals(expected, diagramFallbackFamilies(preferred, rows))
        assertEquals(expected, diagramFallbackFamilies(preferred, rows.reversed()))
        assertEquals(preferred, diagramFallbackFamilies(preferred, emptyList()))
    }

    @Test fun snapshotRetainsExactBytesAfterRemovalWhileNewGenerationIsEmpty() = inStore { root ->
        val store = newStore(root)
        val empty = store.inventory()
        val installed = install(store)
        assertNotEquals(empty.generation, installed.generation)
        val snapshot = store.acquire {}
        val owned = snapshot.faces.single().file
        assertEquals(installed.generation, snapshot.generation)
        assertEquals(face, snapshot.faces.single().metadata)
        assertArrayEquals(font, owned.readBytes())
        val removed = store.remove(installed.installed.single().sha256)
        assertEquals(empty.generation, removed.generation)
        assertTrue(removed.installed.isEmpty())
        assertArrayEquals("A borrowed old render/export must retain its bytes", font, owned.readBytes())
        store.acquire {}.use { replacement ->
            assertEquals(empty.generation, replacement.generation)
            assertTrue(replacement.faces.isEmpty())
            assertArrayEquals(font, owned.readBytes())
        }
        snapshot.close()
        assertFalse(owned.exists())
        snapshot.close()
    }

    @Test fun failedCatalogIdentityAndCancelledCopyPreserveInstalledManifest() = inStore { root ->
        val store = newStore(root)
        val before = install(store)
        try {
            store.install(font.inputStream(), downloaded, 1024, "0".repeat(64), font.size.toLong()) {}
            fail("A catalog mismatch must fail before installation")
        } catch (_: IOException) { }
        try {
            store.install(font.inputStream(), imported, 1024, check = { throw InterruptedIOException("Owned cancellation") })
            fail("A canceled transfer must not become installed")
        } catch (_: InterruptedIOException) { }
        assertEquals(before, store.inventory())
        assertTrue(File(root, "staging").listFiles().orEmpty().isEmpty())
        store.acquire {}.use { assertArrayEquals(font, it.faces.single().file.readBytes()) }
    }

    @Test fun identicalImportAndDownloadShareOneBodyAndDoNotChangeLayoutGeneration() = inStore { root ->
        val store = newStore(root)
        val original = install(store)
        val again = install(store, downloaded)
        assertEquals(original.generation, again.generation)
        val entry = again.installed.single()
        assertEquals(setOf(imported.id, downloaded.id), entry.origins.map { it.id }.toSet())
        assertEquals("Owned fixture notice", entry.origins.single { !it.imported }.notice)
        assertEquals(1, File(root, "bodies").listFiles().orEmpty().size)
        assertEquals(again, newStore(root).inventory())
    }

    @Test fun parserRejectionDoesNotPublishFileOrInstalledMetadata() = inStore { root ->
        val store = newStore(root)
        val before = store.inventory()
        try {
            store.install("invalid".byteInputStream(), imported, 1024, check = {})
            fail("The native font inspector must admit bytes before publication")
        } catch (_: IOException) { }
        assertEquals(before, store.inventory())
        assertTrue(File(root, "bodies").listFiles().orEmpty().isEmpty())
        assertTrue(File(root, "staging").listFiles().orEmpty().isEmpty())
    }

    @Test fun independentStoreInstanceCannotRetireALiveSnapshotDuringCleanup() = inStore { root ->
        val first = newStore(root)
        install(first)
        first.acquire {}.use { live ->
            val second = newStore(root)
            second.acquire {}.use { other ->
                assertNotEquals(live.directory, other.directory)
                assertEquals(live.generation, other.generation)
                assertTrue(live.directory.isDirectory)
                assertArrayEquals(font, live.faces.single().file.readBytes())
            }
            assertTrue(live.directory.isDirectory)
        }
    }

    @Test fun snapshotManifestNamesOnlyBoundBytesAndNoImportedOriginalPath() = inStore { root ->
        val store = newStore(root)
        install(store)
        store.acquire {}.use { snapshot ->
            val rows = snapshot.manifest.readLines()
            assertEquals("ALLDOC-FONTS\t1", rows[0])
            assertEquals(snapshot.generation, rows[1])
            assertEquals("${sha(font)}\t${font.size}\t${sha(font)}.ttf", rows[2])
            assertEquals(3, rows.size)
            assertEquals(snapshot.directory, snapshot.faces.single().file.parentFile)
            assertFalse(snapshot.manifest.readText().contains("import:"))
        }
    }

    @Test fun delayedRasterHandleKeepsBytesAfterSessionOwnerCloses() = inStore { root ->
        val store = newStore(root)
        val installed = install(store)
        val session = store.acquire {}
        val delayedRaster = session.retain()
        val file = delayedRaster.faces.single().file
        store.remove(installed.installed.single().sha256)
        session.close()
        assertArrayEquals(font, file.readBytes())
        assertEquals(installed.generation, delayedRaster.generation)
        delayedRaster.close()
        assertFalse(file.exists())
        try { session.retain(); fail("A closed owner must not revive a snapshot") }
        catch (_: IllegalStateException) { }
    }

    @Test fun storageAdmissionFailureClosesTheOwnedImportStream() = inStore { root ->
        val occupied = File(root, "not-a-directory").apply { writeText("Owned existing file") }
        var closed = false
        val input = object : java.io.ByteArrayInputStream(font) {
            override fun close() { closed = true; super.close() }
        }
        try {
            DocumentFontStore(occupied, inspector()).install(input, imported, 1024, check = {})
            fail("An unavailable font directory must not accept an import")
        } catch (_: IOException) { }
        assertTrue("The transferred stream belongs to this operation even before its first read", closed)
        assertEquals("Owned existing file", occupied.readText())
    }

    @Test fun lastCloseQueuesFileCleanupAndKeepsItsLockUntilTheWorkerRuns() = inStore { root ->
        val cleanup = ArrayList<Runnable>()
        val store = DocumentFontStore(root, inspector(), java.util.concurrent.Executor { cleanup += it })
        install(store)
        val session = store.acquire {}
        val directory = session.directory
        session.close()
        assertEquals(1, cleanup.size)
        assertTrue("No filesystem retirement runs in the caller of close", directory.isDirectory)
        newStore(root).acquire {}.use { assertTrue("A queued lease still protects its directory", directory.isDirectory) }
        cleanup.single().run()
        assertFalse(directory.exists())
    }

    @Test fun acquisitionContinuesWhenRetiredLeaseDisappearsDuringTheSweep() = inStore { root ->
        val cleanup = ArrayList<Runnable>()
        val store = DocumentFontStore(root, inspector(), java.util.concurrent.Executor { cleanup += it })
        val installed = install(store)
        val retired = store.acquire {}
        retired.close()
        assertTrue(retired.directory.isDirectory)
        var checks = 0
        newStore(root).acquire {
            // The first check is before the sweep. The second is after it finds the retired directory.
            if (++checks == 2) cleanup.single().run()
        }.use { acquired ->
            assertFalse(retired.directory.exists())
            assertEquals(installed.generation, acquired.generation)
            assertArrayEquals(font, acquired.faces.single().file.readBytes())
        }
    }

    @Test fun acquisitionReportsMissingLeasePathWhenItsDirectoryStillExists() = inStore { root ->
        val store = newStore(root)
        install(store)
        val directory = File(root, "leases/00000000-0000-0000-0000-000000000001")
        assertTrue(directory.mkdir())
        val marker = File(directory, ".lease").toPath()
        Files.createSymbolicLink(marker, File(directory, "missing/lock").toPath())

        assertThrows(NoSuchFileException::class.java) { store.acquire {}.close() }
        assertTrue(directory.isDirectory)
        assertTrue(Files.isSymbolicLink(marker))
    }

    @Test fun refusedCleanupReleasesItsLockWithoutDeletingFilesOnTheCaller() = inStore { root ->
        val refused = java.util.concurrent.RejectedExecutionException("Owned cleanup rejection")
        val store = DocumentFontStore(root, inspector(), java.util.concurrent.Executor { throw refused })
        install(store)
        val session = store.acquire {}
        val directory = session.directory
        try { session.close(); fail("The cleanup rejection remains observable") }
        catch (failure: java.util.concurrent.RejectedExecutionException) { assertSame(refused, failure) }
        session.close()
        assertTrue("Caller cleanup only releases descriptors", directory.isDirectory)
        newStore(root).acquire {}.use {
            assertFalse("A later worker can retire the abandoned lease", directory.exists())
            assertArrayEquals(font, it.faces.single().file.readBytes())
        }
    }

    @Test fun executorThrowAfterRunningCleanupDoesNotReleaseAnUnrelatedLease() = inStore { root ->
        val refused = java.util.concurrent.RejectedExecutionException("Owned post-run rejection")
        val store = DocumentFontStore(root, inspector(), java.util.concurrent.Executor { it.run(); throw refused })
        install(store)
        val session = store.acquire {}
        newStore(root).acquire {}.use { other ->
            try { session.close(); fail("The executor failure remains observable") }
            catch (failure: java.util.concurrent.RejectedExecutionException) { assertSame(refused, failure) }
            session.close()
            assertFalse(session.directory.exists())
            assertArrayEquals(font, other.faces.single().file.readBytes())
        }
    }

    private val diagramFont = "owned diagram baseline fixture; parser is injected".toByteArray()
    private val diagramFace = FontFaceMetadata("Owned Diagram Sans", "Regular", 400, false, 0)
    private val diagramMetadata = InspectedDocumentFont(DocumentFontFormat.TTF, listOf(diagramFace))
    private fun diagramStore(root: File) = DocumentFontStore(root, DocumentFontInspector { file, check ->
        check()
        val bytes = file.readBytes()
        when {
            bytes.contentEquals(font) -> InspectedDocumentFont(DocumentFontFormat.TTF, listOf(face))
            bytes.contentEquals(diagramFont) -> diagramMetadata
            else -> throw IOException("Not an owned diagram-font fixture")
        }
    }, java.util.concurrent.Executor { it.run() })

    @Test fun diagramUnionIsIndependentOfInstalledInventoryAndBothOriginalFontOwners() = inStore { root ->
        val store = diagramStore(root)
        val installed = install(store)
        val baseline = File(root, "owned-baseline.ttf").apply { writeBytes(diagramFont) }
        val reference = diagramStore(File(root, "reference"))
        install(reference)
        val referenceUnion = reference.install(diagramFont.inputStream(), imported, 1024, check = {})
        val managed = store.acquire {}
        val managedDirectory = managed.directory
        try {
            store.acquireDiagramSnapshot(managed, baseline, sha(diagramFont), diagramMetadata) {}.use { union ->
                assertEquals("A diagram union is not an installation", installed, store.inventory())
                assertEquals("Same actual body set as normal admission", referenceUnion.generation, union.generation)
                assertNotEquals(managed.directory, union.directory)
                val faces = union.faces.associateBy { it.sha256 }
                assertEquals(setOf(sha(font), sha(diagramFont)), faces.keys)
                assertEquals(2, union.faces.size)
                assertEquals(face, faces.getValue(sha(font)).metadata)
                assertEquals(diagramFace, faces.getValue(sha(diagramFont)).metadata)
                union.faces.forEach { assertEquals(union.directory, it.file.parentFile) }
                store.remove(installed.installed.single().sha256)
                managed.close()
                assertFalse("The union does not retain the old snapshot directory", managedDirectory.exists())
                baseline.writeBytes(ByteArray(diagramFont.size) { 7 })
                assertArrayEquals("The external baseline was copied, not hardlinked", diagramFont,
                    faces.getValue(sha(diagramFont)).file.readBytes())
                assertTrue(baseline.delete())
                assertArrayEquals(font, faces.getValue(sha(font)).file.readBytes())
                assertArrayEquals(diagramFont, faces.getValue(sha(diagramFont)).file.readBytes())
                assertTrue(store.inventory().installed.isEmpty())
                assertEquals("Only the union remains live", 1, union.directory.parentFile.listFiles().orEmpty().count { it.isDirectory })
            }
            assertTrue(managedDirectory.parentFile.listFiles().orEmpty().isEmpty())
        } finally { managed.close() }
    }

    @Test fun identicalDiagramBaselineDeduplicatesItsBodyWithoutChangingGeneration() = inStore { root ->
        val store = newStore(root)
        val installed = install(store)
        val baseline = File(root, "identical-baseline.ttf").apply { writeBytes(font) }
        val metadata = InspectedDocumentFont(DocumentFontFormat.TTF, listOf(face))
        store.acquire {}.use { managed ->
            store.acquireDiagramSnapshot(managed, baseline, sha(font), metadata) {}.use { union ->
                assertEquals(managed.generation, union.generation)
                assertEquals(1, union.faces.size)
                assertEquals(sha(font), union.faces.single().sha256)
                assertEquals(face, union.faces.single().metadata)
                assertArrayEquals(font, union.faces.single().file.readBytes())
                assertEquals("The worker sees one unique body", 3, union.manifest.readLines().size)
                assertEquals(installed, store.inventory())
            }
            assertArrayEquals(font, managed.faces.single().file.readBytes())
        }
    }

    @Test fun failedOrCancelledDiagramUnionPreservesEveryExistingLease() = inStore { root ->
        val store = diagramStore(root)
        val installed = install(store)
        val baseline = File(root, "failure-baseline.ttf").apply { writeBytes(diagramFont) }
        store.acquire {}.use { managed ->
            store.acquire {}.use { unrelated ->
                val leaseRoot = managed.directory.parentFile
                fun directories() = leaseRoot.listFiles().orEmpty().filter { it.isDirectory }.map { it.name }.toSet()
                val before = directories()
                try {
                    store.acquireDiagramSnapshot(managed, baseline, "0".repeat(64), diagramMetadata) {}.close()
                    fail("A diagram baseline must match its pinned bytes")
                } catch (_: IOException) { }
                assertEquals(before, directories())
                val cancelled = InterruptedIOException("Owned diagram-union cancellation")
                var partialObserved = false
                try {
                    store.acquireDiagramSnapshot(managed, baseline, sha(diagramFont), diagramMetadata) {
                        if (directories() != before) {
                            partialObserved = true
                            throw cancelled
                        }
                    }.close()
                    fail("Cancellation must not publish a partial union")
                } catch (failure: InterruptedIOException) { assertSame(cancelled, failure) }
                assertTrue("Cancellation exercised an admitted partial directory", partialObserved)
                assertEquals(before, directories())
                assertEquals(installed, store.inventory())
                assertArrayEquals(font, managed.faces.single().file.readBytes())
                assertArrayEquals(font, unrelated.faces.single().file.readBytes())
                assertArrayEquals(diagramFont, baseline.readBytes())
                store.acquireDiagramSnapshot(managed, baseline, sha(diagramFont), diagramMetadata) {}.use { retry ->
                    assertEquals(2, retry.faces.size)
                    assertEquals(installed, store.inventory())
                }
                assertEquals(before, directories())
            }
        }
    }

    @Test fun diagramUnionRejectsConflictingMetadataAndOversizedBaselineWithoutPublication() = inStore { root ->
        val store = newStore(root)
        val installed = install(store)
        val identical = File(root, "conflicting-baseline.ttf").apply { writeBytes(font) }
        val mismatch = InspectedDocumentFont(DocumentFontFormat.TTF, listOf(face.copy(family = "Conflicting family")))
        store.acquire {}.use { managed ->
            val leaseRoot = managed.directory.parentFile
            val before = leaseRoot.listFiles().orEmpty().map { it.name }.toSet()
            try {
                store.acquireDiagramSnapshot(managed, identical, sha(font), mismatch) {}.close()
                fail("One body cannot acquire conflicting face metadata through the union")
            } catch (_: IOException) { }
            val oversized = File(root, "oversized-baseline.ttf")
            java.io.RandomAccessFile(oversized, "rw").use { it.setLength(DocumentFontLimits.FILE_BYTES + 1) }
            val digest = MessageDigest.getInstance("SHA-256")
            oversized.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            val expectedHash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            try {
                store.acquireDiagramSnapshot(managed, oversized, expectedHash,
                    InspectedDocumentFont(DocumentFontFormat.TTF, listOf(face))) {}.close()
                fail("Even correctly pinned baseline bytes must obey the font size limit")
            } catch (_: IOException) { }
            assertEquals(before, leaseRoot.listFiles().orEmpty().map { it.name }.toSet())
            assertEquals(installed, store.inventory())
            assertArrayEquals(font, managed.faces.single().file.readBytes())
            assertArrayEquals(font, identical.readBytes())
        }
    }

    @Test fun failedRetainedInputRetirementAlsoReleasesTheCompletedDiagramUnion() = inStore { root ->
        val rejected = java.util.concurrent.RejectedExecutionException("Owned diagram-union retirement rejection")
        var cleanupAttempts = 0
        val store = DocumentFontStore(root, inspector(), java.util.concurrent.Executor {
            cleanupAttempts++
            throw rejected // Reuse one exception: cleanup must not try to suppress it onto itself.
        })
        val installed = install(store)
        val managed = store.acquire {}
        val ordinary = newStore(root)
        val baseline = File(root, "retirement-baseline.ttf").apply { writeBytes(diagramFont) }
        try {
            ordinary.acquire {}.use { unrelated ->
                val leaseRoot = managed.directory.parentFile
                val before = leaseRoot.listFiles().orEmpty().map { it.name }.toSet()
                var unionDirectory: File? = null
                var originalClosedDuringCopy = false
                try {
                    store.acquireDiagramSnapshot(managed, baseline, sha(diagramFont), diagramMetadata) {
                        if (!originalClosedDuringCopy) {
                            val partial = leaseRoot.listFiles().orEmpty().firstOrNull { it.isDirectory && it.name !in before }
                            if (partial != null) {
                                unionDirectory = partial
                                managed.close()
                                originalClosedDuringCopy = true
                            }
                        }
                    }.close()
                    fail("A failed retained-input retirement must remain observable")
                } catch (failure: java.util.concurrent.RejectedExecutionException) {
                    assertSame("The original cleanup failure must not become self-suppression", rejected, failure)
                }
                assertTrue("The original closed only after the union owned a directory", originalClosedDuringCopy)
                assertEquals("Both the retained input and completed output release their handles", 2, cleanupAttempts)
                assertTrue(rejected.suppressed.isEmpty())
                val abandonedUnion = requireNotNull(unionDirectory)
                assertTrue(managed.directory.isDirectory)
                assertTrue(abandonedUnion.isDirectory)
                assertArrayEquals(font, unrelated.faces.single().file.readBytes())
                ordinary.acquire {}.use { recovery ->
                    assertFalse("The input's rejected cleanup released its lock", managed.directory.exists())
                    assertFalse("The unreturned union's handle was closed too", abandonedUnion.exists())
                    assertTrue("An unrelated live lease is still protected", unrelated.directory.isDirectory)
                    assertArrayEquals(font, unrelated.faces.single().file.readBytes())
                    assertArrayEquals(font, recovery.faces.single().file.readBytes())
                    assertEquals(installed.generation, recovery.generation)
                }
                assertEquals(installed, ordinary.inventory())
                assertArrayEquals(diagramFont, baseline.readBytes())
            }
        } finally { managed.close() }
    }

    @Test fun diagramPlanRetainsCapturedBodiesUntilItsLastOwnerCloses() = inStore { root ->
        val store = newStore(root)
        val installed = install(store)
        store.acquire {}.use { snapshot ->
            val file = snapshot.faces.single().file
            DiagramFontPlan.capture(snapshot, DiagramFontPolicy(listOf(face.family)),
                mapOf(sha(font) to setOf(DiagramFontOrigin.MANAGED))).use { plan ->
                plan.retain().use { delayed ->
                    store.remove(installed.installed.single().sha256)
                    snapshot.close()
                    plan.close()
                    assertArrayEquals(font, file.readBytes())
                    assertEquals(installed.generation, delayed.generation)
                    assertEquals(plan.fingerprint, delayed.fingerprint)
                    assertEquals(plan.faces, delayed.faces)
                    delayed.writeTo(File(root, "delayed-plan.json"))
                    try { plan.retain().use { fail("A closed plan must not revive its lease") } }
                    catch (_: IllegalStateException) { }
                    val closedOutput = File(root, "closed-plan.json")
                    try { plan.writeTo(closedOutput); fail("A closed plan cannot publish") }
                    catch (_: IllegalStateException) { }
                    assertFalse(closedOutput.exists())
                }
                assertFalse("The last plan close releases its retained snapshot", file.exists())
            }
        }
    }

    @Test fun diagramPlanFreezesAliasesAxesOriginsAndPolicyAndRefusesOverwrite() = inStore { root ->
        val file = File(root, "owned.ttf").apply { writeBytes(font) }
        val axes = arrayListOf(FontVariationAxis("wght", 100f, 550f, 900f),
            FontVariationAxis("wdth", 75f, 100f, 125f))
        val metadata = face.copy(axes = axes)
        val origins = linkedSetOf(DiagramFontOrigin.MANAGED, DiagramFontOrigin.BUNDLED)
        val originsBySha = linkedMapOf(sha(font) to origins)
        val fallbacks = arrayListOf(face.family)
        val aliasTargets = arrayListOf(face.family)
        val aliases = linkedMapOf("sans-serif" to aliasTargets)
        var released = 0
        DocumentFontSnapshot(sha(font), root, File(root, "owned.manifest"),
            listOf(ManagedFontFace(file, sha(font), metadata))) { released++ }.use { snapshot ->
            DiagramFontPlan.capture(snapshot, DiagramFontPolicy(fallbacks, aliases), originsBySha).use { plan ->
                val binding = plan.faces.single()
                val alias = binding.alias
                val fingerprint = plan.fingerprint
                val before = File(root, "before.json")
                plan.writeTo(before)
                val wire = before.readBytes()

                axes.clear()
                origins.clear()
                originsBySha.clear()
                fallbacks.clear()
                aliasTargets.clear()
                aliases.clear()

                assertEquals(alias, plan.faces.single().alias)
                assertEquals(file, binding.file)
                assertEquals(sha(font), binding.sha256)
                assertEquals(0, binding.collectionIndex)
                assertEquals(face.family, binding.family)
                assertEquals(mapOf("wght" to 550f, "wdth" to 100f),
                    binding.axes.associate { it.tag to it.value })
                assertEquals(setOf(DiagramFontOrigin.MANAGED, DiagramFontOrigin.BUNDLED), binding.origins)
                assertEquals(fingerprint, plan.fingerprint)
                val after = File(root, "after.json")
                plan.writeTo(after)
                assertArrayEquals("Captured policy and face values do not follow caller mutations", wire, after.readBytes())
                try { plan.writeTo(before); fail("An existing publication must not be overwritten") }
                catch (_: IOException) { }
                assertArrayEquals(wire, before.readBytes())
                assertEquals(0, released)
            }
            assertEquals("The plan closes only its own lease", 0, released)
        }
        assertEquals(1, released)
    }

    @Test fun diagramFontPolicyChangesLayoutAndCoverKeysWithoutChangingFaceBindings() = inStore { root ->
        val sans = ManagedFontFace(File(root, "sans.ttf"), sha(font), face.copy(family = "Source Sans 3"))
        val serif = ManagedFontFace(File(root, "serif.ttf"), sha(font + byteArrayOf(1)), face.copy(family = "Source Serif 4"))
        val origins = mapOf(sans.sha256 to setOf(DiagramFontOrigin.BUNDLED), serif.sha256 to setOf(DiagramFontOrigin.MANAGED))
        val policy = DiagramFontPolicy(listOf(serif.metadata.family, sans.metadata.family))
        val baselineFirst = policy.copy(fallbackFamilies = policy.fallbackFamilies.reversed())
        DocumentFontSnapshot(sha(font), root, File(root, "fonts.manifest"), listOf(sans, serif)) {}.use { snapshot ->
            DiagramFontPlan.capture(snapshot, baselineFirst, origins).use { prior ->
                DiagramFontPlan.capture(snapshot, baselineFirst.copy(preferBundledSans = true), origins).use { unchanged ->
                    assertEquals(prior.fingerprint, unchanged.fingerprint)
                }
            }
            val unbundled = origins + (sans.sha256 to setOf(DiagramFontOrigin.MANAGED))
            assertThrows(IllegalArgumentException::class.java) {
                DiagramFontPlan.capture(snapshot, policy.copy(preferBundledSans = true), unbundled).close()
            }
            DiagramFontPlan.capture(snapshot, policy, origins).use { old ->
                DiagramFontPlan.capture(snapshot, policy.copy(preferBundledSans = true), origins).use { updated ->
                    assertEquals(old.generation, updated.generation)
                    assertEquals(old.faces, updated.faces)
                    assertNotEquals(old.fingerprint, updated.fingerprint)
                    val cover = PreviewFontDependency(old.fingerprint)
                    assertTrue(cover.matches(old.fingerprint))
                    assertFalse(cover.matches(updated.fingerprint))
                    assertTrue(PreviewFontDependency.NONE.matches(updated.fingerprint))

                    val backend = DiagramBackendIdentity("native-mermaid", "test", 1, 1)
                    val layout = ReusableDiagramSvg(DiagramSvgPayload.fromString("<svg/>"), 10f, 10f,
                        DiagramTextDescription.Available("Participant"))
                    val cache = DiagramSvgCache<Unit>(1024)
                    for (mode in DiagramSelectionMode.entries) {
                        val previous = DiagramLayoutIdentity(backend, old.fingerprint, mode)
                        val key = DiagramSvgCache.Key("sequenceDiagram", "mermaid", Unit, previous)
                        cache.publish(cache.probe(key), layout, cancelled = false)
                        assertSame(layout, cache.lookup(cache.probe(key)))
                        val current = key.copy(renderer = previous.copy(fontFingerprint = updated.fingerprint))
                        assertNull(cache.lookup(cache.probe(current)))
                    }
                }
            }
        }
        val competing = ManagedFontFace(File(root, "other-sans.ttf"), sha(font + byteArrayOf(2)), sans.metadata)
        val competingOrigins = origins + (competing.sha256 to setOf(DiagramFontOrigin.MANAGED))
        DocumentFontSnapshot(competing.sha256, root, File(root, "competing.manifest"), listOf(sans, serif, competing)) {}.use { snapshot ->
            DiagramFontPlan.capture(snapshot, baselineFirst, competingOrigins).use { prior ->
                DiagramFontPlan.capture(snapshot, baselineFirst.copy(preferBundledSans = true), competingOrigins).use { updated ->
                    assertEquals(prior.faces, updated.faces)
                    assertEquals(prior.fingerprint, updated.fingerprint)
                }
            }
        }
    }

    @Test fun diagramPlanWireIsDeterministicAndTracksGenerationPolicyAndExactFace() = inStore { root ->
        val file = File(root, "owned.ttc").apply { writeBytes(font) }
        val bodySha = sha(font)
        val sans = ManagedFontFace(file, bodySha, face.copy(axes = listOf(
            FontVariationAxis("wght", 100f, 400f, 900f), FontVariationAxis("wdth", 75f, 100f, 125f))))
        val serif = ManagedFontFace(file, bodySha, face.copy(family = "Owned Serif", collectionIndex = 1))
        val faces = listOf(sans, serif)
        val policy = DiagramFontPolicy(listOf(face.family, "Owned Serif"), linkedMapOf(
            "sans-serif" to listOf(face.family), "serif" to listOf("Owned Serif")))
        val origins = mapOf(bodySha to linkedSetOf(DiagramFontOrigin.MANAGED, DiagramFontOrigin.BUNDLED))
        var sequence = 0
        fun captured(selected: List<ManagedFontFace> = faces, generation: String = bodySha,
            selectedPolicy: DiagramFontPolicy = policy,
            selectedOrigins: Map<String, Set<DiagramFontOrigin>> = origins): Pair<String, ByteArray> {
            return DocumentFontSnapshot(generation, root, File(root, "owned.manifest"), selected) {}.use { snapshot ->
                DiagramFontPlan.capture(snapshot, selectedPolicy, selectedOrigins).use { plan ->
                    assertEquals(selected.size, plan.faces.map { it.alias }.distinct().size)
                    val output = File(root, "plan-${sequence++}.json")
                    plan.writeTo(output)
                    plan.fingerprint to output.readBytes()
                }
            }
        }
        val baseline = captured()
        val reordered = captured(listOf(serif, sans.copy(metadata = sans.metadata.copy(axes = sans.metadata.axes.reversed()))),
            selectedPolicy = policy.copy(familyAliases = linkedMapOf(
                "serif" to listOf("Owned Serif"), "sans-serif" to listOf(face.family))),
            selectedOrigins = mapOf(bodySha to linkedSetOf(DiagramFontOrigin.BUNDLED, DiagramFontOrigin.MANAGED)))
        assertEquals(baseline.first, reordered.first)
        assertArrayEquals(baseline.second, reordered.second)

        val variants = listOf(
            captured(generation = sha("another admitted generation".toByteArray())),
            captured(selectedPolicy = policy.copy(fallbackFamilies = policy.fallbackFamilies.reversed())),
            captured(selectedPolicy = policy.copy(familyAliases = mapOf("sans-serif" to listOf("Owned Serif")))),
            captured(selected = listOf(sans.copy(metadata = sans.metadata.copy(collectionIndex = 2)), serif)),
            captured(selected = listOf(sans.copy(metadata = sans.metadata.copy(axes = listOf(
                FontVariationAxis("wght", 100f, 500f, 900f), FontVariationAxis("wdth", 75f, 100f, 125f)))), serif)),
            captured(selectedOrigins = mapOf(bodySha to setOf(DiagramFontOrigin.BUNDLED))),
        )
        for ((fingerprint, wire) in variants) {
            assertNotEquals("The identity includes the changed admitted contract", baseline.first, fingerprint)
            assertFalse(baseline.second.contentEquals(wire))
        }
        assertEquals(variants.size, variants.map { it.first }.distinct().size)
    }

    @Test fun rejectedDiagramPlanDoesNotLeakOrCloseItsCallerSnapshot() = inStore { root ->
        val file = File(root, "owned.ttf").apply { writeBytes(font) }
        val bodySha = sha(font)
        val admitted = ManagedFontFace(file, bodySha, face)
        val policy = DiagramFontPolicy(listOf(face.family))
        val origins = mapOf(bodySha to setOf(DiagramFontOrigin.MANAGED))
        fun rejected(selected: List<ManagedFontFace> = listOf(admitted),
            selectedPolicy: DiagramFontPolicy = policy,
            selectedOrigins: Map<String, Set<DiagramFontOrigin>> = origins,
            generation: String = bodySha) {
            var released = 0
            val snapshot = DocumentFontSnapshot(generation, root, File(root, "owned.manifest"), selected) { released++ }
            try {
                try {
                    DiagramFontPlan.capture(snapshot, selectedPolicy, selectedOrigins).use {
                        fail("Invalid capture must not publish a plan")
                    }
                } catch (_: IllegalArgumentException) { }
                assertEquals("Failure must not close the caller's lease", 0, released)
                snapshot.retain().use { assertEquals(snapshot.generation, it.generation) }
                assertArrayEquals(font, file.readBytes())
            } finally { snapshot.close() }
            assertEquals("Failure must release the temporary capture lease", 1, released)
        }
        rejected(selected = listOf(admitted, admitted.copy(metadata = face.copy(weight = 700))))
        rejected(selectedOrigins = emptyMap())
        rejected(selectedOrigins = mapOf(bodySha to emptySet()))
        rejected(selectedPolicy = DiagramFontPolicy(emptyList()))
        rejected(selectedPolicy = DiagramFontPolicy(listOf("Not admitted")))
        val malformedFamily = "Owned \uD800"
        rejected(selected = listOf(admitted.copy(metadata = face.copy(family = malformedFamily))),
            selectedPolicy = DiagramFontPolicy(listOf(malformedFamily)))
        rejected(selectedPolicy = policy.copy(familyAliases = mapOf("\uDC00" to listOf(face.family))))
        rejected(generation = "not-a-generation-digest")
    }

    @Test fun diagramUnionAdmitsDistinctExtraBodiesAndVerifiesDuplicateClaims() = inStore { root ->
        val systemBytes = "owned configured system fixture; parser is injected".toByteArray()
        val systemMetadata = InspectedDocumentFont(DocumentFontFormat.TTF,
            listOf(face.copy(family = "Owned System Sans")))
        val inspected = DocumentFontInspector { file, check ->
            check()
            when {
                file.readBytes().contentEquals(font) -> InspectedDocumentFont(DocumentFontFormat.TTF, listOf(face))
                file.readBytes().contentEquals(diagramFont) -> diagramMetadata
                file.readBytes().contentEquals(systemBytes) -> systemMetadata
                else -> throw IOException("Not an owned font fixture")
            }
        }
        val store = DocumentFontStore(root, inspected, java.util.concurrent.Executor { it.run() })
        val before = install(store)
        val baseline = File(root, "baseline.ttf").apply { writeBytes(diagramFont) }
        val system = File(root, "system.ttf").apply { writeBytes(systemBytes) }
        val duplicate = File(root, "same-system.ttf").apply { writeBytes(systemBytes) }
        val extras = listOf(
            DiagramFontBody(baseline, sha(diagramFont), diagramMetadata),
            DiagramFontBody(system, sha(systemBytes), systemMetadata),
            DiagramFontBody(duplicate, sha(systemBytes), systemMetadata),
        )
        val expectedGeneration = run {
            val reference = DocumentFontStore(File(root, "reference"), inspected, java.util.concurrent.Executor { it.run() })
            install(reference)
            reference.install(diagramFont.inputStream(), imported.copy(id = "import:diagram"), 1024, check = {})
            reference.install(systemBytes.inputStream(), imported.copy(id = "import:system"), 1024, check = {}).generation
        }
        store.acquire {}.use { managed ->
            store.acquireDiagramSnapshot(managed, extras, {}).use { union ->
                assertEquals(expectedGeneration, union.generation)
                assertEquals(3, union.faces.size)
                assertEquals(setOf(sha(font), sha(diagramFont), sha(systemBytes)), union.faces.map { it.sha256 }.toSet())
                assertEquals(3, union.faces.map { it.file }.distinct().size)
                assertArrayEquals(systemBytes, union.faces.single { it.sha256 == sha(systemBytes) }.file.readBytes())
                assertEquals(before, store.inventory())
            }
            val liveDirectories = File(root, "leases").listFiles()!!.map { it.name }.toSet()
            val corrupt = systemBytes.clone().also { it[0] = (it[0].toInt() xor 1).toByte() }
            duplicate.writeBytes(corrupt)
            try {
                store.acquireDiagramSnapshot(managed, extras, {}).use {
                    fail("A corrupt duplicate SHA claim must not be silently deduplicated")
                }
            } catch (_: IOException) { }
            assertEquals(liveDirectories, File(root, "leases").listFiles()!!.map { it.name }.toSet())
            assertEquals(before, store.inventory())
            assertArrayEquals(font, managed.faces.single().file.readBytes())
            managed.retain().use { assertEquals(before.generation, it.generation) }
        }
    }

    @Test fun ordinaryDiagramPlanSkipsOverflowAndRetainsMandatoryBodiesAndFittingSystemInstances() = inStore { root ->
        val store = diagramStore(root)
        val installed = install(store)
        val baseline = stagedDiagramBaseline(root)
        val fittedBytes = byteArrayOf(8, 9)
        val oversized = stagedSystemBody(root, "serif", byteArrayOf(1, 2, 3))
        val fitted = stagedSystemBody(root, "sans-serif", fittedBytes)
        val duplicate = stagedSystemBody(root, "monospace", fittedBytes, weight = 700)
        val fittedMetadata = InspectedDocumentFont(DocumentFontFormat.TTF, listOf(face.copy(family = "Fitting System")))
        val limit = font.size + baseline.bytes + fitted.bytes
        store.acquire {}.use { managed ->
            NativeDiagramFontPlan.capturePlan(store, managed, baseline, emptyMap(), DiagramSystemFontSource.ANDROID_FONT_CONFIG,
                sequenceOf(oversized, fitted, duplicate), skipOversizedSystemBodies = true, snapshotByteLimit = limit, check = {},
            ) { file, identity ->
                assertEquals(fitted.file, file)
                assertEquals(fitted.sha256, identity)
                fittedMetadata
            }.use { plan ->
                assertEquals(installed.generation, plan.managedGeneration)
                assertEquals(setOf(sha(font), baseline.sha256, fitted.sha256), plan.faces.map { it.sha256 }.toSet())
                assertArrayEquals(font, plan.faces.single { DiagramFontOrigin.MANAGED in it.origins }.file.readBytes())
                assertArrayEquals(diagramFont, plan.faces.single { DiagramFontOrigin.BUNDLED in it.origins }.file.readBytes())
                assertEquals(listOf(400, 700), plan.faces.filter { it.sha256 == fitted.sha256 }.map { it.weight })
                assertArrayEquals(fittedBytes, plan.faces.first { it.sha256 == fitted.sha256 }.file.readBytes())
                val wire = File(root, "budgeted-plan.json").also(plan::writeTo).readText()
                val payload = JSONObject(JSONObject(wire).getString("payload"))
                val aliases = payload.getJSONArray("familyAliases")
                val aliasTargets = (0 until aliases.length()).associate { index ->
                    val alias = aliases.getJSONObject(index)
                    val targets = alias.getJSONArray("targets")
                    alias.getString("name") to List(targets.length()) { targets.getString(it) }
                }
                val expectedTargets = listOf(fittedMetadata.faces.single().family)
                assertEquals(2, aliases.length())
                assertEquals(mapOf("sans-serif" to expectedTargets, "monospace" to expectedTargets), aliasTargets)
            }
            assertFalse(oversized.file.exists())
            assertFalse(duplicate.file.exists())
            assertEquals(installed, store.inventory())
            assertArrayEquals(font, managed.faces.single().file.readBytes())
        }
    }

    @Test fun diagramPlanStillRejectsExplicitAndMandatoryBodyOverflow() = inStore { root ->
        val store = diagramStore(root)
        val installed = install(store)
        val baseline = stagedDiagramBaseline(root)
        val system = stagedSystemBody(root, "sans-serif", byteArrayOf(1))
        val mandatoryBytes = font.size + baseline.bytes
        store.acquire {}.use { managed ->
            val existingLeases = managed.directory.parentFile.list().orEmpty().toSet()
            assertThrows(IOException::class.java) {
                NativeDiagramFontPlan.capturePlan(store, managed, baseline, emptyMap(), DiagramSystemFontSource.ANDROID_FONT_CONFIG,
                    sequenceOf(system), skipOversizedSystemBodies = false, snapshotByteLimit = mandatoryBytes, check = {},
                ) { _, _ -> error("Over-budget system font must not be inspected") }.close()
            }
            assertTrue(system.file.isFile)
            assertThrows(IOException::class.java) {
                NativeDiagramFontPlan.capturePlan(store, managed, baseline, emptyMap(), null, emptySequence(),
                    skipOversizedSystemBodies = true, snapshotByteLimit = mandatoryBytes - 1, check = {},
                ) { _, _ -> error("There are no system fonts to inspect") }.close()
            }
            assertEquals(existingLeases, managed.directory.parentFile.list().orEmpty().toSet())
            assertEquals(installed, store.inventory())
            assertArrayEquals(font, managed.faces.single().file.readBytes())
            assertArrayEquals(diagramFont, baseline.file.readBytes())
        }
    }

    private fun stagedDiagramBaseline(root: File): DiagramFontBaseline {
        val file = File(root, "budget-baseline.ttf").apply { writeBytes(diagramFont) }
        return DiagramFontBaseline(file, sha(diagramFont), file.length(), diagramMetadata)
    }

    private fun stagedSystemBody(root: File, alias: String, bytes: ByteArray, weight: Int = 400): CopiedDiagramSystemFont {
        val file = File(root, "budget-$alias.ttf").apply { writeBytes(bytes) }
        val instance = DiagramSystemFontFace(file, 0, weight, false, emptyList(), configuredFamilyName = alias)
        return CopiedDiagramSystemFont(file, sha(bytes), file.length(), instance)
    }

    @Test fun diagramPlanUsesConfiguredSystemStyleAxesAndProvenanceInItsWireIdentity() = inStore { root ->
        val file = File(root, "owned-system.ttf").apply { writeBytes(font) }
        val bodySha = sha(font)
        val metadata = face.copy(axes = listOf(
            FontVariationAxis("wght", 100f, 400f, 900f),
            FontVariationAxis("wdth", 75f, 100f, 125f),
            FontVariationAxis("ital", 0f, 0f, 1f),
        ))
        val selected = DiagramSystemFontInstance(bodySha, 0, 700, true,
            listOf(DiagramFontAxis("wght", 700f), DiagramFontAxis("ital", 1f)),
            DiagramSystemFontSource.ANDROID_FONT_CONFIG)
        var released = 0
        var sequence = 0
        DocumentFontSnapshot(bodySha, root, File(root, "owned.manifest"),
            listOf(ManagedFontFace(file, bodySha, metadata))) { released++ }.use { snapshot ->
            fun capture(instance: DiagramSystemFontInstance): Pair<String, ByteArray> =
                DiagramFontPlan.capture(snapshot, DiagramFontPolicy(listOf(face.family)),
                    mapOf(bodySha to setOf(DiagramFontOrigin.SYSTEM)), listOf(instance)).use { plan ->
                    val binding = plan.faces.single()
                    assertEquals("SYSTEM-only admission must not invent a file-default variant", 1, plan.faces.size)
                    assertEquals(instance.weight, binding.weight)
                    assertEquals(instance.italic, binding.italic)
                    assertEquals(setOf(DiagramFontOrigin.SYSTEM), binding.origins)
                    assertEquals(100f, binding.axes.single { it.tag == "wdth" }.value, 0f)
                    assertEquals(instance.copy(axes = binding.axes), binding.systemInstance)
                    val output = File(root, "system-plan-${sequence++}.json")
                    plan.writeTo(output)
                    plan.fingerprint to output.readBytes()
                }
            val baseline = capture(selected)
            val wire = baseline.second.toString(Charsets.UTF_8)
            val proof = """"systemInstance":{"source":"ANDROID_FONT_CONFIG","collectionIndex":0,"weight":700,"italic":true,"axes":[{"tag":"ital","value":1.0},{"tag":"wdth","value":100.0},{"tag":"wght","value":700.0}]}"""
            assertTrue("Native wire carries the configured instance and every resolved axis",
                wire.contains(proof.replace("\"", "\\\"")))
            val reordered = capture(selected.copy(axes = selected.axes.reversed()))
            assertEquals(baseline.first, reordered.first)
            assertArrayEquals(baseline.second, reordered.second)
            val changed = listOf(
                capture(selected.copy(weight = 600)),
                capture(selected.copy(italic = false)),
                capture(selected.copy(axes = listOf(DiagramFontAxis("wght", 600f), DiagramFontAxis("ital", 1f)))),
                capture(selected.copy(source = DiagramSystemFontSource.ANDROID_SYSTEM_FONTS)),
            )
            for ((fingerprint, bytes) in changed) {
                assertNotEquals(baseline.first, fingerprint)
                assertFalse(baseline.second.contentEquals(bytes))
            }
            assertEquals(changed.size, changed.map { it.first }.distinct().size)
            assertEquals(0, released)
        }
        assertEquals(1, released)
    }

    @Test fun invalidConfiguredSystemInstancesReleaseOnlyTheirCaptureLease() = inStore { root ->
        val file = File(root, "owned-system.ttf").apply { writeBytes(font) }
        val bodySha = sha(font)
        val metadata = face.copy(axes = listOf(FontVariationAxis("wght", 100f, 400f, 900f)))
        val selected = DiagramSystemFontInstance(bodySha, 0, 700, false,
            listOf(DiagramFontAxis("wght", 700f)), DiagramSystemFontSource.ANDROID_FONT_CONFIG)
        fun rejected(instances: List<DiagramSystemFontInstance>) {
            var released = 0
            val snapshot = DocumentFontSnapshot(bodySha, root, File(root, "owned.manifest"),
                listOf(ManagedFontFace(file, bodySha, metadata))) { released++ }
            try {
                try {
                    DiagramFontPlan.capture(snapshot, DiagramFontPolicy(listOf(face.family)),
                        mapOf(bodySha to setOf(DiagramFontOrigin.SYSTEM)), instances).use {
                        fail("Invalid or absent configured instances cannot admit a SYSTEM-only font")
                    }
                } catch (_: IllegalArgumentException) { }
                assertEquals(0, released)
                snapshot.retain().use { assertEquals(bodySha, it.generation) }
                assertArrayEquals(font, file.readBytes())
            } finally { snapshot.close() }
            assertEquals("Rejected capture must release its temporary retained handle", 1, released)
        }
        rejected(listOf(selected.copy(sha256 = sha("unadmitted body".toByteArray()))))
        rejected(listOf(selected.copy(collectionIndex = 1)))
        rejected(listOf(selected.copy(axes = listOf(DiagramFontAxis("wdth", 100f)))))
        rejected(listOf(selected.copy(axes = listOf(DiagramFontAxis("wght", 901f)))))
        rejected(emptyList())
    }
}
