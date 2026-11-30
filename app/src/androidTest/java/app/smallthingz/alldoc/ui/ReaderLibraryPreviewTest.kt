package app.smallthingz.alldoc.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.state.LibraryDocument
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReaderLibraryPreviewTest {
    @Test fun preActivationMotionAndRetirementNeverAdmitAnObsoleteViewport() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val application = instrumentation.targetContext.applicationContext as Application
        val directory = File(application.cacheDir, "library-admission-${UUID.randomUUID()}")
        val tasks = java.util.ArrayDeque<Runnable>()
        val loaded = mutableListOf<Long>()
        val images = mutableListOf<Bitmap>()
        val cache = LibraryPreviews({ directory }, { document, signal ->
            assertFalse(signal.isCanceled)
            loaded += document.id
            LibraryPreviews.Preview(document.id.toString(16).padStart(64, '0'),
                Bitmap.createBitmap(24, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }, document.mimeType, fontDependency = PreviewFontDependency.NONE)
        }, java.util.concurrent.Executor { tasks.addLast(it) }) { _, bitmap, _ -> images += bitmap }
        fun document(id: Long) = LibraryDocument(id, null, "$id.pdf", "application/pdf", 8,
            "content://library-admission/$id", 1L, 1L)
        fun drain() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
        // Existing main-dispatcher seam keeps catalog/scan coroutines queued until close cancels them.
        val parent = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            instrumentation.runOnMainSync {
                val library = ReaderLibrary(application, parent, previewCache = cache) {}
                try {
                    library.setVisible(listOf(document(1)))
                    library.setScrolling(true) // Home publishes movement BEFORE selecting Library.
                    library.setActive(true)
                    assertTrue("Activation must remember pre-active movement; no cold task may be queued", tasks.isEmpty())
                    library.setVisible(emptyList())
                    library.setFolderVisible(listOf(document(2)))
                    assertTrue(tasks.isEmpty())
                    library.setScrolling(false)
                    assertEquals(1, tasks.size)
                    drain()
                    assertEquals("Only the latest settled pane's demand may load", listOf(2L), loaded)

                    library.setScrolling(true)
                    library.setVisible(listOf(document(3)))
                    library.setFolderVisible(listOf(document(4)))
                    library.setActive(false)
                    assertTrue("Retirement must clear demand before releasing the movement gate", tasks.isEmpty())
                    library.setActive(true)
                    assertTrue("Retained movement must also survive deselection/reselection", tasks.isEmpty())
                    library.setForeground(false)
                    library.setVisible(emptyList())
                    library.setFolderVisible(listOf(document(5)))
                    library.setForeground(true)
                    assertTrue("Foreground return must not bypass the retained movement request", tasks.isEmpty())
                    library.setScrolling(false)
                    assertEquals(1, tasks.size)
                    drain()
                    assertEquals(listOf(2L, 5L), loaded)

                    library.setVisible(listOf(document(6))) // Queue, but do not start, idle work.
                    assertEquals(1, tasks.size)
                    library.setScrolling(true)
                    library.setActive(false)
                    drain()
                    assertEquals("An already queued drain cannot load a retired window", listOf(2L, 5L), loaded)
                    library.setVisible(listOf(document(7)))
                    library.setFolderVisible(emptyList())
                    library.setScrolling(false) // An explicit idle request while inactive is retained too.
                    assertTrue(tasks.isEmpty())
                    library.setActive(true)
                    assertEquals(1, tasks.size)
                    drain()
                    assertEquals("Reactivation uses the newest window, not the retired union", listOf(2L, 5L, 7L), loaded)
                } finally {
                    library.close()
                    drain()
                }
            }
        } finally {
            parent.cancel()
            cache.close()
            drain()
            images.forEach(Bitmap::recycle)
            directory.deleteRecursively()
        }
    }

    @Test fun outgoingCoversSurviveEmptyDemandWithoutRetainingStaleThemesOrWindows() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val application = instrumentation.targetContext.applicationContext as Application
        val folder = File(application.cacheDir, "library-retention-${UUID.randomUUID()}").apply { mkdirs() }
        val source = File(folder, "cover.md").apply { writeText("# ${UUID.randomUUID()}") }
        val hash = MessageDigest.getInstance("SHA-256").digest(source.readBytes()).toHexString()
        val appearance = ThemeSettings(ReadingMode.ORIGINAL)
        val image = Bitmap.createBitmap(LibraryPreviews.WIDTH, LibraryPreviews.HEIGHT, Bitmap.Config.ARGB_8888)
            .apply { eraseColor(Color.MAGENTA) }
        val memory = PreviewMemory.forApplication(application)
        val key = PreviewMemory.Key("library:${PreviewCacheIdentity.libraryContentIdentity(hash, "text/markdown")}:${DocumentPreviews.CACHE_MEMORY_ROLES}", LibraryPreviews.WIDTH, LibraryPreviews.HEIGHT, appearance)
        memory.put(key, image, memory.generation())
        val document = LibraryDocument(91001L, hash, source.name, "text/markdown", source.length(),
            Uri.fromFile(source).toString(), 1L, 1L)
        // Queue catalog jobs until this main-thread transition finishes; no device scan is needed.
        val parent = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            instrumentation.runOnMainSync {
                val library = ReaderLibrary(application, parent) {}
                try {
                    library.setActive(true)
                    library.setVisible(listOf(document))
                    assertSame(image, library.previews[document.id]?.bitmap)

                    library.setActive(false)
                    library.setVisible(emptyList())
                    assertSame("Outgoing page must keep its pixels after currentPage changes", image, library.previews[document.id]?.bitmap)
                    assertFalse(image.isRecycled)

                    library.setActive(true)
                    library.setVisible(listOf(document))
                    assertSame("Returning to Library reuses the immutable warm cover", image, library.previews[document.id]?.bitmap)
                    library.setVisible(emptyList())
                    library.setActive(false)
                    assertSame("Callback ordering must not erase outgoing covers", image, library.previews[document.id]?.bitmap)

                    library.setActive(true)
                    library.setVisible(listOf(document))
                    val folderDocument = document.copy(id = document.id + 2)
                    library.setFolderVisible(listOf(folderDocument))
                    assertEquals(setOf(document.id), library.previews.keys)
                    assertEquals(setOf(folderDocument.id), library.folderPreviews.keys)
                    assertSame(image, library.folderPreviews[folderDocument.id]?.bitmap)
                    library.setScrolling(true)
                    library.setVisible(emptyList())
                    assertSame("A folder demand window does not erase the outgoing Library cover", image, library.previews[document.id]?.bitmap)
                    library.setVisible(listOf(document)); library.setFolderVisible(emptyList())
                    assertSame("Library demand does not erase the outgoing folder cover", image, library.folderPreviews[folderDocument.id]?.bitmap)
                    library.setScrolling(false)

                    library.setAppearance(ThemeSettings(ReadingMode.INVERT))
                    assertTrue("A retained light cover must not leak into a different appearance", library.previews.isEmpty())
                    assertTrue(library.folderPreviews.isEmpty())
                    library.setAppearance(appearance)
                    library.setVisible(listOf(document))
                    assertSame(image, library.previews[document.id]?.bitmap)

                    val replacement = document.copy(id = document.id + 1, revision = document.revision + 1)
                    library.setVisible(listOf(replacement))
                    assertEquals("Only the newest visible window is retained", setOf(replacement.id), library.previews.keys)
                    assertSame(image, library.previews[replacement.id]?.bitmap)
                    library.setVisible(listOf(replacement.copy(hash = "f".repeat(64))))
                    assertTrue("Changed content cannot retain a previous hash's pixels", library.previews.isEmpty())
                } finally {
                    library.close()
                    assertTrue(library.previews.isEmpty())
                    assertTrue(library.folderPreviews.isEmpty())
                }
            }
        } finally {
            parent.cancel()
            memory.clear("library:$hash:")
            // Published images are GC-owned: a canceled worker or Compose may still hold a reference.
            folder.deleteRecursively()
        }
    }
}
