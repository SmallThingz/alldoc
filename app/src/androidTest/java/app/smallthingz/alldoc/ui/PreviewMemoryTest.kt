package app.smallthingz.alldoc.ui

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.graphics.Color
import android.os.CancellationSignal
import android.os.OperationCanceledException
import app.smallthingz.alldoc.state.StoredDocument
import app.smallthingz.alldoc.state.DocumentMetadata
import app.smallthingz.alldoc.state.DocumentState
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.sources.LibrarySourceMissingException
import app.smallthingz.alldoc.state.LibraryDocument
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PreviewMemoryTest {
    private class Queue : Executor {
        val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks.addLast(command) }
        fun drain() { var count = 0; while (tasks.isNotEmpty()) { check(count++ < 20); tasks.removeFirst().run() } }
    }
    private val original = ThemeSettings(ReadingMode.ORIGINAL)
    private val inverted = ThemeSettings(ReadingMode.INVERT)
    private val hash = "1".repeat(64)
    private val recentKey = DocumentPreviews.key(hash, "application/pdf")
    private fun image(color: Int = Color.WHITE) = Bitmap.createBitmap(12, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
    private fun directory() = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "preview-memory-${UUID.randomUUID()}")

    @Suppress("DEPRECATION")
    @Test fun boundedLruKeepsDisplayedImagesAliveAndSeparatesSizeAndAppearance() {
        val pictures = List(4) { image() }
        val weight = pictures.first().allocationByteCount.toLong()
        val cache = PreviewMemory(2 * weight)
        val first = PreviewMemory.Key("recent:$hash", 144, 192, original)
        val second = first.copy(appearance = inverted)
        val third = first.copy(width = 240, height = 320)
        try {
            cache.put(first, pictures[0], fontDependency = PreviewFontDependency.NONE); cache.put(second, pictures[1], fontDependency = PreviewFontDependency.NONE)
            assertSame(pictures[0], cache[first]) // The touched cover survives the next eviction.
            cache.put(third, pictures[2], fontDependency = PreviewFontDependency.NONE)
            assertNull(cache[second]); assertSame(pictures[0], cache[first]); assertSame(pictures[2], cache[third])
            assertEquals(2 * weight, cache.bytes)
            assertFalse("Eviction must not recycle a bitmap still held by Compose", pictures[1].isRecycled)
            cache.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            assertSame("Opening another screen must not flush covers", pictures[0], cache[first])
            cache.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
            assertEquals(weight, cache.bytes)
            assertSame(pictures[0], cache[first])
            cache.put(second, pictures[3], fontDependency = PreviewFontDependency.NONE); pictures[3].recycle()
            assertNull(cache[second])
            assertEquals(weight, cache.bytes)
            cache.onLowMemory()
            assertEquals(0L, cache.bytes); assertNull(cache[first])
            assertFalse(pictures[0].isRecycled)
        } finally { cache.onLowMemory(); pictures.forEach { if (!it.isRecycled) it.recycle() } }
    }

    @Test fun oversizedAndTinyCoversCannotEscapeTheMemoryAndEntryBounds() {
        val small = image(); val large = Bitmap.createBitmap(24, 32, Bitmap.Config.ARGB_8888)
        val cache = PreviewMemory(small.allocationByteCount.toLong())
        val key = PreviewMemory.Key("recent:$hash", 144, 192, original)
        val tiny = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        val many = PreviewMemory(1L shl 20)
        try {
            cache.put(key, large, fontDependency = PreviewFontDependency.NONE); assertNull(cache[key]); assertEquals(0L, cache.bytes)
            val pending = cache.generation()
            cache.clear("recent:")
            cache.put(key, small, pending, fontDependency = PreviewFontDependency.NONE)
            assertNull("An old owner cannot repopulate a cache cleared by another owner", cache[key])
            for (index in 0..512) many.put(key.copy(document = "recent:$index"), tiny, fontDependency = PreviewFontDependency.NONE)
            assertNull(many[key.copy(document = "recent:0")])
            assertSame(tiny, many[key.copy(document = "recent:512")])
            assertEquals(512L * tiny.allocationByteCount, many.bytes)
            assertFalse("A rejected bitmap remains owned by its caller", large.isRecycled)
        } finally { cache.onLowMemory(); many.onLowMemory(); small.recycle(); large.recycle(); tiny.recycle() }
    }

    @Test fun libraryReturnAndNewOwnerReuseTheSameCoverWithoutDecodeOrRendering() {
        val folder = directory(); val queue = Queue(); val memory = PreviewMemory(1L shl 20)
        val document = LibraryDocument(1, hash, "one.pdf", "application/pdf", 8, "content://preview/one", 1, 1)
        val delivered = mutableListOf<Bitmap>()
        var renders = 0; var directoryReads = 0; var validations = 0; var missing = false; var missingCalls = 0
        fun owner() = LibraryPreviews({ directoryReads++; folder }, { doc, _ ->
            renders++
            LibraryPreviews.Preview(requireNotNull(doc.hash), image(), doc.mimeType, fontDependency = PreviewFontDependency.NONE)
        }, queue, onSourceMissing = { missingCalls++ }, validate = {
            validations++; if (missing) throw LibrarySourceMissingException()
        }, memory = memory) { _, image, _ -> delivered += image }
        val first = owner(); val second = owner()
        try {
            // Both consumers queue before the first completes; the shared serial worker deduplicates the load.
            first.setVisible(listOf(document)); second.setVisible(listOf(document))
            queue.drain()
            assertEquals(1, renders); assertEquals(1, directoryReads); assertEquals(2, validations)
            assertEquals(2, delivered.size); assertSame(delivered[0], delivered[1])
            first.setVisible(emptyList(), active = false)
            assertSame(delivered[0], first.cached(document))
            first.setVisible(listOf(document)); queue.drain()
            assertEquals(1, renders); assertEquals(1, directoryReads)
            assertSame(delivered[0], delivered.last())
            first.setAppearance(inverted); queue.drain()
            val dark = delivered.last()
            assertEquals(Color.BLACK, dark.getPixel(0, 0)); assertEquals(1, renders)
            assertEquals(Color.WHITE, delivered.first().getPixel(0, 0))
            first.setAppearance(original)
            assertSame(delivered[0], first.cached(document))
            queue.drain()
            assertSame(delivered[0], delivered.last())
            val count = delivered.size
            first.setVisible(emptyList(), active = false); first.setVisible(listOf(document))
            first.setVisible(emptyList(), active = false); queue.drain()
            assertEquals("Cancelled queued work cannot publish a warm cover", count, delivered.size)
            missing = true
            first.setVisible(listOf(document)); queue.drain()
            assertEquals("A warm cache cannot skip missing-source validation", 1, missingCalls)
            assertEquals(count, delivered.size)
        } finally {
            first.close(); second.close(); queue.drain(); memory.onLowMemory()
            delivered.distinct().forEach { it.recycle() }; folder.deleteRecursively()
        }
    }

    @Test fun replacementDuringAnOldThemeLoadCannotLeaveItsOldPageCached() {
        val folder = directory(); val queue = Queue(); val memory = PreviewMemory(1L shl 20)
        val source = image(); val replacement = image(Color.BLUE); val delivered = mutableListOf<Bitmap>()
        var reads = 0
        lateinit var cache: DocumentPreviews
        cache = DocumentPreviews({
            if (++reads == 2) cache.savePage(recentKey, replacement, Color.WHITE, fontDependency = PreviewFontDependency.NONE)
            folder
        }, queue, memory) { _, bitmap, _ ->
            delivered += bitmap
            if (delivered.size == 2) cache.setAppearance(original)
        }
        try {
            cache.savePage(recentKey, source, Color.WHITE, fontDependency = PreviewFontDependency.NONE); queue.drain()
            cache.setAppearance(inverted); cache.request(recentKey); queue.drain()
            assertEquals("The newer page drains after the old read completes", Color.BLUE, delivered.last().getPixel(0, 0))
            cache.setAppearance(inverted)
            assertNull("The invalidated old in-flight theme must not survive replacement", cache.cached(recentKey))
            cache.request(recentKey); queue.drain()
            assertEquals(Color.YELLOW, delivered.last().getPixel(0, 0))
        } finally {
            cache.close(); queue.drain(); memory.onLowMemory(); source.recycle(); replacement.recycle()
            delivered.distinct().forEach { it.recycle() }; folder.deleteRecursively()
        }
    }

    @Test fun queuedOwnerCannotKeepPreviousPageWhenAnotherOwnerReplacesIt() {
        val folder = directory(); val queue = Queue(); val memory = PreviewMemory(1L shl 20)
        val source = image(); val replacement = image(Color.BLUE); val delivered = mutableListOf<Bitmap>()
        fun owner() = DocumentPreviews({ folder }, queue, memory) { _, bitmap, _ -> delivered += bitmap }
        val first = owner(); val second = owner()
        try {
            first.savePage(recentKey, source, Color.WHITE, fontDependency = PreviewFontDependency.NONE); queue.drain()
            first.setAppearance(inverted); first.request(recentKey) // Queued, but has not selected its work yet.
            second.savePage(recentKey, replacement, Color.WHITE, fontDependency = PreviewFontDependency.NONE) // Invalidates before the older load begins.
            queue.drain()
            assertEquals(Color.BLUE, delivered.last().getPixel(0, 0))
            assertNull("Save commit must invalidate old disk covers admitted after save enqueue", first.cached(recentKey))
            first.request(recentKey); queue.drain()
            assertEquals(Color.YELLOW, delivered.last().getPixel(0, 0))
        } finally {
            first.close(); second.close(); queue.drain(); memory.onLowMemory(); source.recycle(); replacement.recycle()
            delivered.distinct().forEach { it.recycle() }; folder.deleteRecursively()
        }
    }

    @Test fun recentOwnerReplacementReusesMemoryAndSavingANewPageInvalidatesOldThemes() {
        val folder = directory(); val queue = Queue(); val memory = PreviewMemory(1L shl 20)
        val delivered = mutableListOf<Bitmap>(); var directoryReads = 0
        fun owner() = DocumentPreviews({ directoryReads++; folder }, queue, memory) { _, image, _ -> delivered += image }
        val first = owner(); val second = owner()
        val source = image(); val replacement = image(Color.BLUE)
        try {
            first.savePage(recentKey, source, Color.WHITE, fontDependency = PreviewFontDependency.NONE); queue.drain()
            val initial = delivered.single()
            first.close()
            assertSame(initial, second.cached(recentKey))
            second.request(recentKey); second.request(recentKey); queue.drain()
            assertEquals(1, directoryReads)
            assertEquals(2, delivered.size); assertSame(initial, delivered.last())
            second.setAppearance(inverted); second.request(recentKey); queue.drain()
            assertEquals(Color.BLACK, delivered.last().getPixel(0, 0))
            second.setAppearance(original)
            assertSame(initial, second.cached(recentKey))
            second.savePage(recentKey, replacement, Color.WHITE, fontDependency = PreviewFontDependency.NONE)
            assertNull("A pending replacement cannot expose the previous page as warm", second.cached(recentKey))
            queue.drain()
            val changed = delivered.last()
            assertEquals(Color.BLUE, changed.getPixel(0, 0)); assertNotSame(initial, changed)
            second.setAppearance(inverted)
            assertNull("All previous themes of the old page must be invalidated", second.cached(recentKey))
            second.request(recentKey); queue.drain()
            assertEquals(Color.YELLOW, delivered.last().getPixel(0, 0))
            second.clear()
            assertNull(second.cached(recentKey)); queue.drain()
            assertFalse(File(folder, "$recentKey.png").exists())
            assertFalse("Published originals remain drawable after replacement and clear", initial.isRecycled)
        } finally {
            first.close(); second.close(); queue.drain(); memory.onLowMemory()
            source.recycle(); replacement.recycle(); delivered.distinct().forEach { it.recycle() }; folder.deleteRecursively()
        }
    }

    private fun recent(value: String, title: String = "one.pdf") = StoredDocument(value,
        DocumentMetadata(title, "application/pdf", 8, "content://preview/$value"), DocumentState(), 1)

    @Test fun retiredRecentWindowDoesNotDecodePublishOrRefillMemoryAndCanReturn() {
        val folder = directory().apply { mkdirs() }; val queue = Queue(); val memory = PreviewMemory(1L shl 20)
        val document = recent(hash); val source = image(); val delivered = mutableListOf<Bitmap>()
        val file = File(folder, "${DocumentPreviews.key(hash, document.metadata.mimeType)}.png")
        DocumentPreviews.write(folder, file, source, fontDependency = PreviewFontDependency.NONE)
        val encoded = file.readBytes(); val metadata = DocumentPreviews.regionsFile(file).readBytes()
        var directoryReads = 0
        val cache = DocumentPreviews({ directoryReads++; folder }, queue, memory) { _, value, _ -> delivered += value }
        try {
            cache.setVisible(listOf(document)); cache.setVisible(emptyList()); queue.drain()
            assertEquals("Retired queued demand must not start disk work", 0, directoryReads)
            assertTrue(delivered.isEmpty()); assertEquals(0L, memory.bytes)
            assertArrayEquals(encoded, file.readBytes())
            assertArrayEquals(metadata, DocumentPreviews.regionsFile(file).readBytes())
            cache.setVisible(listOf(document)); queue.drain()
            assertEquals(1, directoryReads); assertEquals(1, delivered.size)
            assertSame(delivered.single(), cache.cached(DocumentPreviews.key(hash, document.metadata.mimeType)))
            assertFalse(delivered.single().isRecycled)
        } finally {
            cache.close(); queue.drain(); memory.onLowMemory(); source.recycle()
            delivered.distinct().forEach { it.recycle() }; folder.deleteRecursively()
        }
    }

    @Test fun activeRecentDiskLoadRetiresOnExitOrSameKeyMetadataReplacement() {
        for (replace in listOf(false, true)) {
            val folder = directory().apply { mkdirs() }; val queue = Queue(); val memory = PreviewMemory(1L shl 20)
            val document = recent(hash); val source = image(); val delivered = mutableListOf<Bitmap>()
            val file = File(folder, "${DocumentPreviews.key(hash, document.metadata.mimeType)}.png")
            DocumentPreviews.write(folder, file, source, fontDependency = PreviewFontDependency.NONE)
            val encoded = file.readBytes(); val metadata = DocumentPreviews.regionsFile(file).readBytes()
            var directoryReads = 0
            lateinit var cache: DocumentPreviews
            cache = DocumentPreviews({
                directoryReads++
                // This callback runs after drain has selected the old work but before disk decode.
                // Reentrancy gives a deterministic retirement without sleep or Activity polling.
                if (directoryReads == 1) {
                    cache.setVisible(if (replace)
                        listOf(document.copy(metadata = document.metadata.copy(title = "new title.pdf"))) else emptyList())
                    if (!replace) cache.setAppearance(inverted) // Must not requeue the retired active key.
                }
                folder
            }, queue, memory) { _, value, _ -> delivered += value }
            try {
                cache.setVisible(listOf(document)); queue.drain()
                assertEquals(if (replace) 2 else 1, directoryReads)
                assertEquals("Only the replacement may publish", if (replace) 1 else 0, delivered.size)
                if (!replace) assertEquals(0L, memory.bytes)
                assertArrayEquals(encoded, file.readBytes())
                assertArrayEquals(metadata, DocumentPreviews.regionsFile(file).readBytes())
                if (!replace) {
                    cache.setVisible(listOf(document)); queue.drain()
                    assertEquals(1, delivered.size)
                }
                assertFalse(delivered.single().isRecycled)
            } finally {
                cache.close(); queue.drain(); memory.onLowMemory(); source.recycle()
                delivered.distinct().forEach { it.recycle() }; folder.deleteRecursively()
            }
        }
    }

    @Test fun recentDemandRetirementPreservesSavesAndExplicitCurrentCoverRequests() {
        val folder = directory().apply { mkdirs() }; val queue = Queue(); val memory = PreviewMemory(1L shl 20)
        val source = image(); val delivered = mutableListOf<Pair<String, Bitmap>>()
        val first = recent("2".repeat(64)); val second = recent("3".repeat(64))
        val currentKey = DocumentPreviews.key(hash, "application/pdf")
        fun key(document: StoredDocument) = DocumentPreviews.key(document.hash, document.metadata.mimeType)
        for (value in listOf(currentKey, key(first), key(second))) DocumentPreviews.write(folder, File(folder, "$value.png"), source, fontDependency = PreviewFontDependency.NONE)
        val cache = DocumentPreviews({ folder }, queue, memory) { value, bitmap, _ -> delivered += value to bitmap }
        try {
            cache.setVisible(listOf(first))
            cache.request(currentKey) // Current document has no StoredDocument in the recent viewport.
            cache.setVisible(listOf(second)); queue.drain()
            assertEquals(listOf(currentKey, key(second)), delivered.map { it.first })
            val savedKey = DocumentPreviews.key("4".repeat(64), "application/pdf")
            cache.savePage(savedKey, source, Color.WHITE, fontDependency = PreviewFontDependency.NONE)
            cache.setVisible(emptyList()); queue.drain()
            assertTrue("Pending persistence survives display-demand retirement", File(folder, "$savedKey.png").isFile)
            assertTrue(DocumentPreviews.regionsFile(File(folder, "$savedKey.png")).isFile)
            // An explicit request can follow an already-empty window, then be retired by another exit.
            val missingKey = DocumentPreviews.key("5".repeat(64), "application/pdf")
            DocumentPreviews.write(folder, File(folder, "$missingKey.png"), source, fontDependency = PreviewFontDependency.NONE)
            val count = delivered.size
            cache.request(missingKey); cache.setVisible(emptyList()); queue.drain()
            assertEquals(count, delivered.size)
            cache.request(missingKey); queue.drain()
            assertEquals(missingKey, delivered.last().first)
        } finally {
            cache.close(); queue.drain(); memory.onLowMemory(); source.recycle()
            delivered.map { it.second }.distinct().forEach { it.recycle() }; folder.deleteRecursively()
        }
    }

    @Test fun cancelledRecentDiskReadPreservesValidCoverAndMetadata() {
        val folder = directory().apply { mkdirs() }; val source = image()
        val file = File(folder, "$hash.png")
        DocumentPreviews.write(folder, file, source, fontDependency = PreviewFontDependency.NONE)
        val encoded = file.readBytes(); val metadata = DocumentPreviews.regionsFile(file).readBytes()
        try {
            try {
                DocumentPreviews.readCached(file, signal = CancellationSignal().apply { cancel() })
                fail("A cancelled cache read must report cancellation")
            } catch (_: OperationCanceledException) { }
            assertArrayEquals(encoded, file.readBytes())
            assertArrayEquals(metadata, DocumentPreviews.regionsFile(file).readBytes())
            val recovered = requireNotNull(DocumentPreviews.readCached(file))
            try { assertEquals(Color.WHITE, recovered.image.getPixel(0, 0)) }
            finally { recovered.recycle() }
        } finally { source.recycle(); folder.deleteRecursively() }
    }

    @Test fun selectedRecentSaveSurvivesAppearanceChangeWithoutReopeningHiddenDemand() {
        selectedRecentSaveAppearanceChange(hidden = true)
    }

    @Test fun selectedRecentSavePublishesNewAppearanceWhileStillDemanded() {
        selectedRecentSaveAppearanceChange(hidden = false)
    }

    private fun selectedRecentSaveAppearanceChange(hidden: Boolean) {
        for (textSave in listOf(false, true)) {
            val folder = directory().apply { mkdirs() }; val queue = Queue(); val memory = PreviewMemory(1L shl 20)
            val source = image(); val document = recent(hash); val key = DocumentPreviews.key(hash, document.metadata.mimeType)
            val file = File(folder, "$key.png"); val delivered = mutableListOf<Bitmap>()
            var directoryReads = 0; var recoveries = 0
            val expectedPaper = if (textSave) DocumentPreviews.PAPER else Color.WHITE
            lateinit var cache: DocumentPreviews
            cache = DocumentPreviews({
                directoryReads++
                if (directoryReads == 1) {
                    // The save has been selected and removed from pending before this callback.
                    if (hidden) cache.setVisible(emptyList())
                    cache.setAppearance(inverted)
                }
                folder
            }, queue, memory, recover = { _, _ -> recoveries++; error("A selected save must supply the cover") }) {
                _, bitmap, _ -> delivered += bitmap
            }
            try {
                cache.setVisible(listOf(document))
                if (textSave) cache.saveText(key, "Saved text", fontDependency = PreviewFontDependency.NONE) else cache.savePage(key, source, Color.WHITE, fontDependency = PreviewFontDependency.NONE)
                queue.drain()
                assertEquals("Appearance changes must not discard the selected original save", 0, recoveries)
                assertTrue(file.isFile); assertTrue(DocumentPreviews.regionsFile(file).isFile)
                val saved = requireNotNull(DocumentPreviews.readCached(file))
                try { assertEquals("Disk retains original appearance", expectedPaper, saved.image.getPixel(0, 0)) }
                finally { saved.recycle() }
                if (hidden) {
                    assertEquals("Retired save demand must not enqueue a disk reload", 1, directoryReads)
                    assertTrue(delivered.isEmpty()); assertEquals(0L, memory.bytes)
                    cache.request(key); queue.drain()
                    assertEquals("A fresh explicit request can use the persisted cover", 2, directoryReads)
                } else {
                    assertEquals("Only the still-demanded new appearance loads after persistence", 2, directoryReads)
                }
                assertEquals(1, delivered.size)
                assertEquals(expectedPaper xor 0x00ffffff, delivered.single().getPixel(0, 0))
            } finally {
                cache.close(); queue.drain(); memory.onLowMemory(); source.recycle()
                delivered.distinct().forEach { it.recycle() }; folder.deleteRecursively()
            }
        }
    }

    @Test fun savesAdmittedAfterRecentRetirementPersistWithoutRevivingDisplayWork() {
        for (textSave in listOf(false, true)) for (visibleReturn in listOf(false, true)) {
            val folder = directory().apply { mkdirs() }; val queue = Queue(); val memory = PreviewMemory(1L shl 20)
            val source = image(); val document = recent(hash); val key = DocumentPreviews.key(hash, document.metadata.mimeType)
            val file = File(folder, "$key.png"); val delivered = mutableListOf<Bitmap>()
            var directoryReads = 0; var recoveries = 0
            val expectedPaper = if (textSave) DocumentPreviews.PAPER else Color.WHITE
            val cache = DocumentPreviews({ directoryReads++; folder }, queue, memory,
                recover = { _, _ -> recoveries++; error("The saved original must supply the cover") }) {
                _, bitmap, _ -> delivered += bitmap
            }
            try {
                cache.setVisible(listOf(document))
                cache.setVisible(emptyList()) // Retirement precedes save admission, not its selection.
                if (textSave) cache.saveText(key, "Saved text", fontDependency = PreviewFontDependency.NONE) else cache.savePage(key, source, Color.WHITE, fontDependency = PreviewFontDependency.NONE)
                cache.setAppearance(inverted)
                queue.drain()
                assertEquals(1, directoryReads)
                assertEquals(0, recoveries)
                assertTrue(file.isFile); assertTrue(DocumentPreviews.regionsFile(file).isFile)
                assertTrue("A later save is persistence, not a new display request", delivered.isEmpty())
                assertEquals(0L, memory.bytes)
                val encoded = file.readBytes(); val metadata = DocumentPreviews.regionsFile(file).readBytes()
                val saved = requireNotNull(DocumentPreviews.readCached(file))
                try { assertEquals(expectedPaper, saved.image.getPixel(0, 0)) }
                finally { saved.recycle() }
                if (visibleReturn) cache.setVisible(listOf(document)) else cache.request(key)
                queue.drain()
                assertEquals(2, directoryReads); assertEquals(0, recoveries)
                assertEquals(1, delivered.size)
                assertEquals(expectedPaper xor 0x00ffffff, delivered.single().getPixel(0, 0))
                assertArrayEquals(encoded, file.readBytes())
                assertArrayEquals(metadata, DocumentPreviews.regionsFile(file).readBytes())
            } finally {
                cache.close(); queue.drain(); memory.onLowMemory(); source.recycle()
                delivered.distinct().forEach { it.recycle() }; folder.deleteRecursively()
            }
        }
    }

    @Test fun completedExplicitCurrentDemandAdmitsReplacementUntilTheNextExit() {
        val folder = directory().apply { mkdirs() }; val queue = Queue(); val memory = PreviewMemory(1L shl 20)
        val source = image(); val replacement = image(Color.BLUE)
        val document = recent(hash); val key = DocumentPreviews.key(hash, document.metadata.mimeType)
        val file = File(folder, "$key.png"); val delivered = mutableListOf<Bitmap>()
        DocumentPreviews.write(folder, file, source, fontDependency = PreviewFontDependency.NONE)
        val cache = DocumentPreviews({ folder }, queue, memory) { _, bitmap, _ -> delivered += bitmap }
        try {
            cache.setVisible(emptyList())
            cache.request(key) // A visible current-document card need not have a StoredDocument row.
            queue.drain()
            assertEquals(1, delivered.size)
            cache.setAppearance(inverted)
            cache.savePage(key, replacement, Color.WHITE, fontDependency = PreviewFontDependency.NONE)
            queue.drain()
            assertEquals("Completed explicit demand still owns a later replacement", 2, delivered.size)
            assertEquals(Color.YELLOW, delivered.last().getPixel(0, 0))
            cache.setVisible(emptyList()) // A later exit retires that explicit demand too.
            cache.savePage(key, source, Color.WHITE, fontDependency = PreviewFontDependency.NONE)
            queue.drain()
            assertEquals(2, delivered.size)
            assertEquals(0L, memory.bytes)
            val saved = requireNotNull(DocumentPreviews.readCached(file))
            try { assertEquals("The newest original survives hidden persistence", Color.WHITE, saved.image.getPixel(0, 0)) }
            finally { saved.recycle() }
            cache.setVisible(listOf(document)); queue.drain()
            assertEquals(3, delivered.size)
            assertEquals(Color.BLACK, delivered.last().getPixel(0, 0))
            assertTrue(delivered.none { it.isRecycled })
        } finally {
            cache.close(); queue.drain(); memory.onLowMemory(); source.recycle(); replacement.recycle()
            delivered.distinct().forEach { it.recycle() }; folder.deleteRecursively()
        }
    }

    @Test fun explicitRequestDuringSelectedSaveOwnsLaterReplacementWithoutDuplicateLoad() {
        val folder = directory().apply { mkdirs() }; val queue = Queue(); val memory = PreviewMemory(1L shl 20)
        val source = image(); val replacement = image(Color.BLUE)
        val key = DocumentPreviews.key(hash, "application/pdf")
        val other = recent("2".repeat(64)); val delivered = mutableListOf<Pair<String, Bitmap>>()
        var directoryReads = 0
        lateinit var cache: DocumentPreviews
        cache = DocumentPreviews({
            if (++directoryReads == 1) {
                // drain has already selected this standalone Save's DisplayLoad.
                cache.request(key)
                cache.setVisible(listOf(other)) // The current-document key has no StoredDocument row.
            }
            folder
        }, queue, memory) { value, bitmap, _ -> delivered += value to bitmap }
        try {
            cache.savePage(key, source, Color.WHITE, fontDependency = PreviewFontDependency.NONE); queue.drain()
            assertEquals("Explicit demand during an existing load must not duplicate publication", listOf(key), delivered.map { it.first })
            assertEquals("Only the selected save and other visible key need disk work", 2, directoryReads)
            cache.savePage(key, replacement, Color.WHITE, fontDependency = PreviewFontDependency.NONE); queue.drain()
            assertEquals(listOf(key, key), delivered.map { it.first })
            assertEquals(Color.BLUE, delivered.last().second.getPixel(0, 0))
            assertEquals(3, directoryReads)
            cache.setVisible(emptyList())
            cache.savePage(key, source, Color.WHITE, fontDependency = PreviewFontDependency.NONE); queue.drain()
            assertEquals("The next exit still retires selected-load explicit demand", 2, delivered.size)
            val saved = requireNotNull(DocumentPreviews.readCached(File(folder, "$key.png")))
            try { assertEquals(Color.WHITE, saved.image.getPixel(0, 0)) }
            finally { saved.recycle() }
        } finally {
            cache.close(); queue.drain(); memory.onLowMemory(); source.recycle(); replacement.recycle()
            delivered.map { it.second }.distinct().forEach { it.recycle() }; folder.deleteRecursively()
        }
    }

    @Test fun selectedRecentSaveInvalidatedBeforeWriteCannotPersist() {
        for (clear in listOf(false, true)) {
            val folder = directory().apply { mkdirs() }; val queue = Queue(); val memory = PreviewMemory(1L shl 20)
            val source = image(); val file = File(folder, "$recentKey.png"); val delivered = mutableListOf<Bitmap>()
            var directoryReads = 0
            lateinit var cache: DocumentPreviews
            cache = DocumentPreviews({
                if (++directoryReads == 1) {
                    // Invalidate before the worker checks persistence admission, not during encoding.
                    cache.setVisible(emptyList())
                    cache.setAppearance(inverted)
                    if (clear) cache.clear() else cache.close()
                }
                folder
            }, queue, memory) { _, bitmap, _ -> delivered += bitmap }
            try {
                cache.savePage(recentKey, source, Color.WHITE, fontDependency = PreviewFontDependency.NONE); queue.drain()
                assertFalse(file.exists()); assertFalse(DocumentPreviews.regionsFile(file).exists())
                assertTrue(delivered.isEmpty()); assertEquals(0L, memory.bytes)
            } finally {
                cache.close(); queue.drain(); memory.onLowMemory(); source.recycle()
                delivered.distinct().forEach { it.recycle() }; folder.deleteRecursively()
            }
        }
    }
}
