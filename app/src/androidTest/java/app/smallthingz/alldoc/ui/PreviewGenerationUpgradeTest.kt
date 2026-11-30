package app.smallthingz.alldoc.ui

import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.CancellationSignal
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.sources.LibrarySourceChangedException
import app.smallthingz.alldoc.sources.LibrarySourceMissingException
import app.smallthingz.alldoc.state.DocumentMetadata
import app.smallthingz.alldoc.state.DocumentState
import app.smallthingz.alldoc.state.LibraryDocument
import app.smallthingz.alldoc.state.StoredDocument
import app.smallthingz.alldoc.theme.BitmapTheme
import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

private typealias UpgradeCover = DocumentPreviews.Companion.Cached

/** Controlled preview producers and owned cache roots; no Activity, source transport or native parser. */
@RunWith(AndroidJUnit4::class)
class PreviewGenerationUpgradeTest {
    private enum class Kind(val legacy: String, val precedingRenderer: String, val current: String, val width: Int, val height: Int) {
        RECENT("previews-v10", "previews-v10-renderer1", DocumentPreviews.RECENT_CACHE_DIRECTORY, DocumentPreviews.WIDTH, DocumentPreviews.HEIGHT),
        LIBRARY("library-previews-v9", "library-previews-v9-renderer1", DocumentPreviews.LIBRARY_CACHE_DIRECTORY, LibraryPreviews.WIDTH, LibraryPreviews.HEIGHT)
    }

    private class Queue : Executor {
        private val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks.addLast(command) }
        fun drain() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
    }

    private val original = ThemeSettings(ReadingMode.ORIGINAL)
    private val adaptive = ThemeSettings(ReadingMode.ADAPTIVE)
    private val mime = "application/vnd.openxmlformats-officedocument.presentationml.presentation"

    private fun solid(color: Int): Bitmap {
        val image = Bitmap.createBitmap(31, 19, Bitmap.Config.ARGB_8888)
        return try { image.eraseColor(color); image }
        catch (failure: Throwable) { image.recycle(); throw failure }
    }
    private fun shadowPixels(): Bitmap {
        val image = solid(Color.WHITE)
        return try {
            for (y in 3 until 16) for (x in 4 until 27) image.setPixel(x, y, Color.rgb(175, 175, 175))
            image
        } catch (failure: Throwable) { image.recycle(); throw failure }
    }
    private fun shadowMask(): Bitmap {
        val rgba = solid(Color.TRANSPARENT)
        return try {
            for (y in 3 until 16) for (x in 4 until 27) rgba.setPixel(x, y, Color.argb(80, 0, 0, 0))
            rgba.extractAlpha()
        } finally { rgba.recycle() }
    }
    private fun magic(file: File) = DataInputStream(ByteArrayInputStream(file.readBytes())).use { it.readInt() }

    private inner class Fixture(val kind: Kind, legacyHasShadow: Boolean = false, precedingRenderer: Boolean = false) : Closeable {
        private val base = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(base.cacheDir, "preview-generation-${UUID.randomUUID()}")
        private var ownsRoot = false
        val context = object : ContextWrapper(base) {
            override fun getApplicationContext() = this
            override fun getCacheDir() = root
        }
        private val sourceBytes = "Owned controlled preview source ${UUID.randomUUID()}".toByteArray()
        val source = File(root, "source.pptx")
        val hash = MessageDigest.getInstance("SHA-256").digest(sourceBytes).toHexString()
        val recentKey = DocumentPreviews.key(hash, mime)
        val stored = StoredDocument(hash, DocumentMetadata("source.pptx", mime, sourceBytes.size.toLong(), Uri.fromFile(source).toString()), DocumentState(), 1)
        val indexed = LibraryDocument(1, hash, "source.pptx", mime, sourceBytes.size.toLong(), Uri.fromFile(source).toString(), 1, 1)
        private val fileKey = if (kind == Kind.RECENT) recentKey else
            MessageDigest.getInstance("SHA-256").digest("$hash:$mime".toByteArray()).toHexString()
        private val oldFolder = File(root, if (precedingRenderer) kind.precedingRenderer else kind.legacy)
        private val legacyFileKey = if (kind == Kind.RECENT) hash else fileKey
        val legacyFile = File(oldFolder, "$legacyFileKey.png")
        val legacyMetadata = DocumentPreviews.regionsFile(legacyFile)
        val currentFolder = File(root, kind.current)
        val currentFile = File(currentFolder, "$fileKey.png")
        val currentMetadata = DocumentPreviews.regionsFile(currentFile)
        val queue = Queue()
        val memory = PreviewMemory(8L * 1024 * 1024)
        private val images = Collections.newSetFromMap(IdentityHashMap<Bitmap, Boolean>())
        private val owners = mutableListOf<Owner>()
        val legacyImage: Bitmap
        val legacyWarm: Bitmap
        private val oldPng: ByteArray
        private val oldMetadata: ByteArray
        private val unrelated = File(root, "unrelated-cache.txt")

        init {
            try {
                check(root.mkdir())
                ownsRoot = true
                source.writeBytes(sourceBytes)
                check(oldFolder.mkdir())
                unrelated.writeText("Other cache owner")
                legacyImage = own(shadowPixels())
                legacyWarm = own(solid(Color.MAGENTA))
                DocumentPreviews.write(oldFolder, legacyFile, legacyImage, emptyList(),
                    shadow = if (legacyHasShadow) own(shadowMask()) else null, fontDependency = PreviewFontDependency.NONE)
                oldPng = legacyFile.readBytes()
                oldMetadata = legacyMetadata.readBytes()
                assertEquals("The legacy fixture retains valid metadata",
                    if (legacyHasShadow) 0x41525032 else 0x41525031, magic(legacyMetadata))
                val cached = requireNotNull(DocumentPreviews.readCached(legacyFile, kind.width, kind.height))
                try {
                    assertTrue(legacyImage.sameAs(cached.image))
                    if (legacyHasShadow) assertEquals(80, Color.alpha(requireNotNull(cached.shadow).getPixel(12, 9)))
                    else assertNull(cached.shadow)
                    assertEquals(emptyList<RasterRegion>(), cached.regions)
                } finally { cached.recycle() }
            } catch (failure: Throwable) {
                try { close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }

        fun own(image: Bitmap): Bitmap = image.also { images.add(it) }
        fun masked() = UpgradeCover(own(shadowPixels()), emptyList(), own(shadowMask()), fontDependency = PreviewFontDependency.NONE)
        fun maskless(color: Int, regions: List<RasterRegion>? = emptyList()) = UpgradeCover(own(solid(color)), regions, fontDependency = PreviewFontDependency.NONE)
        fun themed(cover: UpgradeCover, settings: ThemeSettings, includeShadow: Boolean = true): Bitmap {
            val copy = own(requireNotNull(cover.image.copy(Bitmap.Config.ARGB_8888, true)))
            return own(BitmapTheme.apply(copy, settings, CancellationSignal(), cover.regions,
                shadow = if (includeShadow) cover.shadow else null)).also { if (it !== copy) copy.recycle() }
        }
        fun memoryKey(roles: String, settings: ThemeSettings): PreviewMemory.Key {
            val currentOrLegacyKey = if (roles == DocumentPreviews.CACHE_MEMORY_ROLES) recentKey else hash
            val key = if (kind == Kind.RECENT) "recent:$currentOrLegacyKey:$roles" else "library:$hash:$mime:$roles"
            return PreviewMemory.Key(key, kind.width, kind.height, settings)
        }
        fun seedOldMemory(settings: ThemeSettings, roles: String = "roles2") { memory.put(memoryKey(roles, settings), legacyWarm) }
        fun preserved() {
            assertArrayEquals("Legacy original PNG must survive", oldPng, legacyFile.readBytes())
            assertArrayEquals("Legacy metadata must survive", oldMetadata, legacyMetadata.readBytes())
            assertArrayEquals("The document source is never modified", sourceBytes, source.readBytes())
            assertEquals("Other cache owner", unrelated.readText())
        }
        fun open(settings: ThemeSettings = adaptive, sharedMemory: PreviewMemory? = memory,
            produce: (CancellationSignal) -> UpgradeCover): Owner = Owner(this, settings, sharedMemory, produce).also(owners::add)

        override fun close() {
            var failure: Throwable? = null
            fun release(action: () -> Unit) {
                try { action() } catch (next: Throwable) {
                    val prior = failure
                    if (prior == null) failure = next else prior.addSuppressed(next)
                }
            }
            owners.asReversed().forEach { release(it::close) }
            release(queue::drain)
            release { memory.onLowMemory() }
            images.forEach { image -> release { if (!image.isRecycled) image.recycle() } }
            release { if (ownsRoot) { check(root.deleteRecursively()); ownsRoot = false } }
            failure?.let { throw it }
        }
    }

    private inner class Owner(private val fixture: Fixture, settings: ThemeSettings, memory: PreviewMemory?,
        produce: (CancellationSignal) -> UpgradeCover) : Closeable {
        val published = mutableListOf<Bitmap>()
        var loads = 0
            private set
        var directoryReads = 0
            private set
        var changed = 0
            private set
        var missing = 0
            private set
        private val recent: DocumentPreviews?
        private val library: LibraryPreviews?

        init {
            val resolve = DocumentPreviews.cacheDirectory(fixture.context, fixture.kind.current)
            val directory = { directoryReads++; resolve() }
            when (fixture.kind) {
                Kind.RECENT -> {
                    library = null
                    recent = DocumentPreviews(directory, executor = fixture.queue, memory = memory, recover = { document, signal ->
                        assertEquals(fixture.stored, document)
                        loads++
                        produce(signal)
                    }) { key, image, _ ->
                        assertEquals(fixture.recentKey, key)
                        published += fixture.own(image)
                    }.also { it.setAppearance(settings) }
                }
                Kind.LIBRARY -> {
                    recent = null
                    library = LibraryPreviews(directory, { document, signal ->
                        assertEquals(fixture.indexed, document)
                        loads++
                        val cover = produce(signal)
                        LibraryPreviews.Preview(fixture.hash, cover.image, mime, cover.regions, cover.shadow, fontDependency = PreviewFontDependency.NONE)
                    }, fixture.queue, onSourceChanged = { assertEquals(fixture.indexed, it); changed++ },
                        onSourceMissing = { assertEquals(fixture.indexed, it); missing++ }, memory = memory) { document, image, _ ->
                        assertEquals(fixture.hash, document.hash)
                        assertEquals(mime, document.mimeType)
                        published += fixture.own(image)
                    }.also { it.setAppearance(settings) }
                }
            }
        }

        fun show() {
            recent?.setVisible(listOf(fixture.stored))
            library?.setVisible(listOf(fixture.indexed))
        }
        fun hide() {
            recent?.setVisible(emptyList())
            library?.setVisible(emptyList(), active = false)
        }
        fun cached(): Bitmap? = if (recent != null) recent.cached(fixture.recentKey) else requireNotNull(library).cached(fixture.indexed)
        fun saveText(value: String) = requireNotNull(recent).saveText(fixture.recentKey, value, fontDependency = PreviewFontDependency.NONE)
        fun savePage(cover: UpgradeCover) = requireNotNull(recent).savePage(fixture.recentKey, cover.image, Color.TRANSPARENT, cover.regions, cover.shadow, fontDependency = PreviewFontDependency.NONE)
        fun clear() { recent?.clear(); library?.clear() }
        override fun close() { recent?.close(); library?.close() }
    }

    private fun currentReuse(fixture: Fixture, settings: ThemeSettings, expected: Bitmap, first: Bitmap) {
        val png = fixture.currentFile.readBytes()
        val metadata = fixture.currentMetadata.readBytes()
        assertSame(first, fixture.memory[fixture.memoryKey(DocumentPreviews.CACHE_MEMORY_ROLES, settings)])
        val warm = fixture.open(settings) { throw AssertionError("Current memory must not reopen the source") }
        assertSame(first, warm.cached())
        warm.show(); fixture.queue.drain()
        assertEquals(0, warm.loads)
        assertEquals("Memory hits do not need the disk directory", 0, warm.directoryReads)
        assertSame(first, warm.published.single())
        warm.close()
        val disk = fixture.open(settings, sharedMemory = null) { throw AssertionError("Current disk must not reopen the source") }
        disk.show(); fixture.queue.drain()
        assertEquals(0, disk.loads)
        assertTrue(disk.directoryReads > 0)
        assertTrue(expected.sameAs(disk.published.single()))
        assertArrayEquals(png, fixture.currentFile.readBytes())
        assertArrayEquals(metadata, fixture.currentMetadata.readBytes())
        fixture.preserved()
    }

    private fun maskedUpgrade(kind: Kind) = Fixture(kind).use { fixture ->
        fixture.seedOldMemory(adaptive)
        val reference = fixture.masked()
        val expected = fixture.themed(reference, adaptive)
        val unmasked = fixture.themed(reference, adaptive, includeShadow = false)
        assertTrue("The fixture exposes the missing shadow role", Color.red(expected.getPixel(12, 9)) < Color.red(unmasked.getPixel(12, 9)))
        var produced: UpgradeCover? = null
        val cache = fixture.open { signal ->
            signal.throwIfCanceled()
            fixture.masked().also { produced = it }
        }
        assertSame(fixture.legacyWarm, fixture.memory[fixture.memoryKey("roles2", adaptive)])
        assertNull("Old warmed pixels cannot satisfy current admission", cache.cached())
        cache.show(); fixture.queue.drain()
        assertEquals(1, cache.loads)
        val displayed = cache.published.single()
        assertTrue(expected.sameAs(displayed))
        assertNotSame(fixture.legacyWarm, displayed)
        assertTrue(requireNotNull(produced).image.isRecycled)
        assertTrue(requireNotNull(requireNotNull(produced).shadow).isRecycled)
        assertEquals(0x41525032, magic(fixture.currentMetadata))
        val raw = requireNotNull(DocumentPreviews.readCached(fixture.currentFile, kind.width, kind.height))
        try {
            assertTrue("The persisted cover remains original", reference.image.sameAs(raw.image))
            assertEquals(emptyList<RasterRegion>(), raw.regions)
            assertEquals(80, Color.alpha(requireNotNull(raw.shadow).getPixel(12, 9)))
            assertEquals(0, Color.alpha(requireNotNull(raw.shadow).getPixel(0, 0)))
        } finally { raw.recycle() }
        fixture.preserved()
        cache.close()
        currentReuse(fixture, adaptive, expected, displayed)
    }

    @Test fun recentLegacyDiskAndMemoryCannotSatisfyCurrentRecovery() = maskedUpgrade(Kind.RECENT)

    @Test fun libraryLegacyDiskAndMemoryCannotSatisfyCurrentLoad() = maskedUpgrade(Kind.LIBRARY)

    @Test fun rendererRevisionRejectsValidPriorPixelsAndMemory() {
        for (kind in Kind.entries) Fixture(kind, legacyHasShadow = true, precedingRenderer = true).use { fixture ->
            // Valid previous-renderer bytes retain their historical filename and memory identity.
            fixture.seedOldMemory(original, roles = "roles3-renderer1")
            val expected = fixture.own(solid(Color.GREEN))
            val cache = fixture.open(original) { signal -> signal.throwIfCanceled(); fixture.maskless(Color.GREEN) }
            assertNull("Prior renderer memory cannot satisfy current admission", cache.cached())
            cache.show(); fixture.queue.drain()
            assertEquals("A valid old PNG must still be regenerated", 1, cache.loads)
            val displayed = cache.published.single()
            assertTrue(expected.sameAs(displayed))
            assertNotSame(fixture.legacyWarm, displayed)
            fixture.preserved()
            cache.close()
            currentReuse(fixture, original, expected, displayed)
        }
    }

    @Test fun freshMasklessResultsRemainCurrentGenerationHits() {
        for (kind in Kind.entries) Fixture(kind).use { fixture ->
            fixture.seedOldMemory(original)
            val regions = listOf(RasterRegion(.1f, .2f, .8f, .9f))
            val expected = fixture.own(solid(Color.GREEN))
            // A fresh producer can have no authored shadows or no shadow capability at all.
            val cache = fixture.open(original) { signal -> signal.throwIfCanceled(); fixture.maskless(Color.GREEN, regions) }
            assertNull(cache.cached())
            cache.show(); fixture.queue.drain()
            assertEquals(1, cache.loads)
            val displayed = cache.published.single()
            assertTrue(expected.sameAs(displayed))
            assertEquals(0x41525031, magic(fixture.currentMetadata))
            val raw = requireNotNull(DocumentPreviews.readCached(fixture.currentFile, kind.width, kind.height))
            try {
                assertNull(raw.shadow)
                assertEquals(regions, raw.regions)
                assertTrue(expected.sameAs(raw.image))
            } finally { raw.recycle() }
            cache.close()
            currentReuse(fixture, original, expected, displayed)
        }
    }

    @Test fun failedOrCancelledRecoveryPreservesLegacyPairs() {
        for (kind in Kind.entries) Fixture(kind, legacyHasShadow = true, precedingRenderer = true).use { fixture ->
            fixture.seedOldMemory(adaptive, roles = "roles3-renderer1")
            var attempt = 0
            var cancelledCover: UpgradeCover? = null
            lateinit var cache: Owner
            cache = fixture.open { signal ->
                attempt++
                when {
                    attempt == 1 -> throw IOException("Owned fixture temporary load failure")
                    attempt == 2 -> fixture.masked().also { cover ->
                        cancelledCover = cover
                        cache.hide()
                        assertTrue("The actual in-flight signal is cancelled", signal.isCanceled)
                    }
                    kind == Kind.LIBRARY && attempt == 3 -> throw LibrarySourceChangedException()
                    kind == Kind.LIBRARY && attempt == 4 -> throw LibrarySourceMissingException()
                    else -> { signal.throwIfCanceled(); fixture.masked() }
                }
            }
            val finalAttempt = if (kind == Kind.LIBRARY) 5 else 3
            for (expectedAttempt in 1..finalAttempt) {
                cache.hide(); cache.show(); fixture.queue.drain()
                assertEquals(expectedAttempt, attempt)
                assertEquals(expectedAttempt, cache.loads)
                fixture.preserved()
                if (expectedAttempt < finalAttempt) {
                    assertTrue("Failed or cancelled work cannot publish legacy or stale output", cache.published.isEmpty())
                    assertFalse(fixture.currentFile.exists())
                    assertFalse(fixture.currentMetadata.exists())
                    assertNull(fixture.memory[fixture.memoryKey(DocumentPreviews.CACHE_MEMORY_ROLES, adaptive)])
                }
                if (expectedAttempt == 2) {
                    assertTrue("Cancelled unpublished pixels are released", requireNotNull(cancelledCover).image.isRecycled)
                    assertTrue("Cancelled unpublished mask is released", requireNotNull(requireNotNull(cancelledCover).shadow).isRecycled)
                }
            }
            assertEquals(if (kind == Kind.LIBRARY) 1 else 0, cache.changed)
            assertEquals(if (kind == Kind.LIBRARY) 1 else 0, cache.missing)
            assertEquals(1, cache.published.size)
            assertTrue(fixture.currentFile.isFile)
            assertEquals(0x41525032, magic(fixture.currentMetadata))
        }
    }

    @Test fun failedCurrentCommitPreservesLegacyPairs() {
        for (kind in Kind.entries) Fixture(kind).use { fixture ->
            check(fixture.currentFolder.mkdirs())
            val cover = fixture.masked()
            var checks = 0
            assertThrows(IllegalStateException::class.java) {
                DocumentPreviews.write(fixture.currentFolder, fixture.currentFile, cover.image, cover.regions, valid = {
                    checks++
                    if (checks == 2) {
                        assertTrue("The failure follows the new PNG rename", fixture.currentFile.isFile)
                        assertTrue("The failure follows the new metadata rename", fixture.currentMetadata.isFile)
                        fixture.preserved()
                    }
                    checks == 1
                }, shadow = cover.shadow, fontDependency = PreviewFontDependency.NONE)
            }
            assertEquals(2, checks)
            assertFalse(fixture.currentFile.exists())
            assertFalse(fixture.currentMetadata.exists())
            assertTrue("Owned temporary pair is cleaned", fixture.currentFolder.listFiles().orEmpty().isEmpty())
            assertFalse("Writing borrows the source pixels", cover.image.isRecycled)
            assertFalse(requireNotNull(cover.shadow).isRecycled)
            fixture.preserved()
            DocumentPreviews.write(fixture.currentFolder, fixture.currentFile, cover.image, cover.regions,
                valid = { fixture.preserved(); true }, shadow = cover.shadow, fontDependency = PreviewFontDependency.NONE)
            val saved = requireNotNull(DocumentPreviews.readCached(fixture.currentFile, kind.width, kind.height))
            try {
                assertTrue(cover.image.sameAs(saved.image))
                assertEquals(80, Color.alpha(requireNotNull(saved.shadow).getPixel(12, 9)))
            } finally { saved.recycle() }
            fixture.preserved()
        }
    }

    @Test fun textSaveAndClearCannotPromoteOrResurrectLegacyPixels() {
        for (kind in Kind.entries) Fixture(kind).use { fixture ->
            fixture.seedOldMemory(original)
            val cache = fixture.open(original) { signal -> signal.throwIfCanceled(); fixture.maskless(Color.GREEN) }
            if (kind == Kind.RECENT) {
                val text = "Fresh current-generation text"
                val expectedText = fixture.own(DocumentPreviews.text(text))
                cache.saveText(text); fixture.queue.drain()
                assertEquals(0, cache.loads)
                assertTrue(expectedText.sameAs(cache.published.single()))
                assertFalse(fixture.legacyImage.sameAs(cache.published.single()))
                assertEquals(0x41525031, magic(fixture.currentMetadata))
                fixture.preserved()
                val freshPage = fixture.masked()
                cache.savePage(freshPage); fixture.queue.drain()
                val pageBytes = fixture.currentFile.readBytes()
                val pageMetadata = fixture.currentMetadata.readBytes()
                cache.saveText("Keep the current page cover"); fixture.queue.drain()
                assertEquals(0, cache.loads)
                assertTrue(freshPage.image.sameAs(cache.published.last()))
                assertArrayEquals(pageBytes, fixture.currentFile.readBytes())
                assertArrayEquals(pageMetadata, fixture.currentMetadata.readBytes())
                assertEquals(0x41525032, magic(fixture.currentMetadata))
            } else {
                cache.show(); fixture.queue.drain()
                assertEquals(1, cache.loads)
            }
            val before = cache.loads
            cache.hide(); cache.clear(); fixture.queue.drain()
            assertFalse(fixture.currentFile.exists())
            assertFalse(fixture.currentMetadata.exists())
            fixture.preserved()
            fixture.seedOldMemory(original)
            assertNull(cache.cached())
            cache.show(); fixture.queue.drain()
            assertEquals("Cleared current cache must recover fresh pixels", before + 1, cache.loads)
            assertEquals(Color.GREEN, cache.published.last().getPixel(12, 9))
            assertNotSame(fixture.legacyWarm, cache.published.last())
            assertSame(cache.published.last(), fixture.memory[fixture.memoryKey(DocumentPreviews.CACHE_MEMORY_ROLES, original)])
            fixture.preserved()
        }
    }
}
