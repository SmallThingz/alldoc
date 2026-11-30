package app.smallthingz.alldoc.sources

import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LibraryAccessTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun platformStorageDescriptionLabelsOnlyTheExactDeclaredVolumeRoot() {
        val volume = temporary.newFolder("0")
        val download = File(volume, "Download").apply { mkdir() }
        val unrelatedZero = File(temporary.newFolder("other"), "0").apply { mkdir() }
        var lookups = 0
        fun description(): String { lookups++; return "Stockage interne partagé" }
        assertEquals("Stockage interne partagé", LibraryAccess.storageRootDisplayName(volume, volume, ::description))
        assertEquals("Stockage interne partagé", LibraryAccess.storageRootDisplayName(File(download, ".."), volume, ::description))
        assertNull(LibraryAccess.storageRootDisplayName(download, volume, ::description))
        assertNull(LibraryAccess.storageRootDisplayName(unrelatedZero, volume, ::description))
        assertNull(LibraryAccess.storageRootDisplayName(volume, null, ::description))
        assertEquals("Only the exact platform root requests its localized label", 2, lookups)
        assertEquals("Download", download.name)
        assertEquals("0", unrelatedZero.name)
        assertEquals(volume, volume.canonicalFile)
    }

    @Test fun unavailableOrInvalidStorageLabelsKeepTheObservedFolderName() {
        val root = temporary.newFolder("Custom root")
        val unavailable = object : File(temporary.root, "unavailable") {
            override fun getCanonicalFile(): File = throw IOException("Metadata unavailable")
        }
        assertNull(LibraryAccess.storageRootDisplayName(root, unavailable) { fail("Not the declared root"); null })
        assertNull(LibraryAccess.storageRootDisplayName(root, root) { throw SecurityException("No description") })
        for (label in listOf(null, "", "  ", "Invalid\u0000name")) {
            assertNull(LibraryAccess.storageRootDisplayName(root, root) { label })
        }
        assertEquals("Custom root", root.name)
        assertTrue(root.isDirectory)
    }

    @Test fun sharedRootsDeduplicateAliasesAndKeepReadableVolumesAfterAnUnavailableEntry() {
        val primary = temporary.newFolder("primary")
        val child = File(primary, "child").apply { mkdir() }
        val secondary = temporary.newFolder("secondary")
        val ordinaryFile = temporary.newFile("document.md").apply { writeText("keep") }
        val unavailable = object : File(temporary.root, "unavailable") {
            override fun getCanonicalFile(): File = throw IOException("Volume unavailable")
        }
        val roots = LibraryAccess.readableRoots(listOf(primary, File(child, ".."), ordinaryFile,
            File(temporary.root, "missing"), unavailable, secondary, File(secondary, ".")))
        assertEquals(listOf(primary.canonicalFile, secondary.canonicalFile), roots)
        assertEquals("Root discovery must not alter source files", "keep", ordinaryFile.readText())
        assertTrue(child.isDirectory)
    }
}
