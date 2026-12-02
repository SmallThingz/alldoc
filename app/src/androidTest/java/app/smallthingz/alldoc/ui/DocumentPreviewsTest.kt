package app.smallthingz.alldoc.ui

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.os.CancellationSignal
import android.os.OperationCanceledException
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentSession
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.theme.BitmapTheme
import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DocumentPreviewsTest {
    private data class Result(val hash: String, val image: Bitmap, val generation: Long)
    private fun hash(index: Int) = index.toString(16).padStart(64, '0')
    private fun key(index: Int) = DocumentPreviews.key(hash(index), "application/pdf")

    @Test fun preparedPageRefusalLeavesTheAcceptedPendingSaveUntouched() {
        val folder = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "preview-admission-${UUID.randomUUID()}")
        val tasks = java.util.ArrayDeque<Runnable>()
        val source = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
        val pending = DocumentPreviews::class.java.getDeclaredField("pending").apply { isAccessible = true }
        val accepted = java.util.concurrent.atomic.AtomicInteger()
        val images = mutableListOf<Bitmap>()
        DocumentPreviews({ folder }, java.util.concurrent.Executor(tasks::addLast)) { _, image, _ -> images += image }.use { cache ->
            try {
                cache.savePage(key(1), source, Color.TRANSPARENT, fontDependency = PreviewFontDependency.NONE)
                val previous = requireNotNull(pending.get(cache))
                val taskCount = tasks.size
                val refused = requireNotNull(cache.preparePage(key(2), source, Color.TRANSPARENT, fontDependency = PreviewFontDependency.NONE))
                assertSame("Preparation cannot replace pending", previous, pending.get(cache))
                assertEquals(taskCount, tasks.size)
                assertFalse(refused.admit({ false }) { accepted.incrementAndGet() })
                refused.close()
                assertFalse("Single-use refusal", refused.admit({ true }) { accepted.incrementAndGet() })
                assertSame("Owner refusal leaves another accepted save intact", previous, pending.get(cache))
                val missingFonts = requireNotNull(cache.preparePage(key(3), source, Color.TRANSPARENT))
                assertFalse(missingFonts.admit({ true }) { accepted.incrementAndGet() })
                missingFonts.close()
                assertSame(previous, pending.get(cache))
                val abandoned = requireNotNull(cache.preparePage(key(4), source, Color.TRANSPARENT, fontDependency = PreviewFontDependency.NONE))
                abandoned.close()
                assertFalse(abandoned.admit({ true }) { accepted.incrementAndGet() })
                assertEquals(0, accepted.get())
                tasks.removeFirst().run()
                assertTrue(File(folder, "${key(1)}.png").isFile)
                for (index in 2..4) assertFalse(File(folder, "${key(index)}.png").exists())
                val afterClose = requireNotNull(cache.preparePage(key(5), source, Color.TRANSPARENT, fontDependency = PreviewFontDependency.NONE))
                cache.close()
                assertFalse(afterClose.admit({ true }) { accepted.incrementAndGet() })
                afterClose.close()
                assertEquals(0, accepted.get())
                assertFalse(source.isRecycled)
            } finally { source.recycle(); images.forEach { it.recycle() }; folder.deleteRecursively() }
        }
    }

    @Test fun preparedPageRecordsAcceptedOwnershipBeforeSchedulingFailure() {
        val folder = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "preview-admission-failure-${UUID.randomUUID()}")
        val source = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val failure = java.util.concurrent.RejectedExecutionException("fixture executor")
        val accepted = java.util.concurrent.atomic.AtomicInteger()
        val pending = DocumentPreviews::class.java.getDeclaredField("pending").apply { isAccessible = true }
        val cache = DocumentPreviews({ folder }, java.util.concurrent.Executor { throw failure }) { _, image, _ -> image.recycle() }
        try {
            val prepared = requireNotNull(cache.preparePage(key(1), source, Color.TRANSPARENT, fontDependency = PreviewFontDependency.NONE))
            try {
                prepared.admit({ true }) { accepted.incrementAndGet() }
                fail("Scheduling failure must remain observable")
            } catch (actual: java.util.concurrent.RejectedExecutionException) { assertSame(failure, actual) }
            assertEquals("Queue accepted before executor failed", 1, accepted.get())
            val value = requireNotNull(pending.get(cache))
            val owned = value.javaClass.getDeclaredField("image").apply { isAccessible = true }.get(value) as Bitmap
            prepared.close()
            assertFalse("Prepared owner cannot recycle a queue-owned retry", owned.isRecycled)
            assertFalse(prepared.admit({ true }) { accepted.incrementAndGet() })
            cache.close()
            assertTrue("Cache close owns the pending cleanup", owned.isRecycled)
            assertFalse(source.isRecycled)
        } finally { cache.close(); source.recycle(); folder.deleteRecursively() }
    }

    @Test fun clearRejectsAnOlderPreparedPageWithoutDisplacingTheNewSave() {
        val folder = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "preview-clear-prepared-${UUID.randomUUID()}")
        val stale = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val fresh = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val tasks = java.util.ArrayDeque<Runnable>()
        val callbacks = AtomicInteger()
        val cache = DocumentPreviews({ folder }, java.util.concurrent.Executor(tasks::addLast)) { _, image, _ ->
            callbacks.incrementAndGet(); image.recycle()
        }
        try {
            requireNotNull(cache.preparePage(key(1), stale, Color.TRANSPARENT, fontDependency = PreviewFontDependency.NONE)).use { old ->
                cache.clear()
                cache.setVisible(emptyList())
                requireNotNull(cache.preparePage(key(1), fresh, Color.TRANSPARENT, fontDependency = PreviewFontDependency.NONE)).use { replacement ->
                    cache.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE))
                    assertTrue("An appearance change preserves originals prepared after clear", replacement.admit({ true }))
                    assertFalse("A pre-clear owner cannot displace the accepted replacement",
                        old.admit({ true }) { fail("An invalidated preparation must not record acceptance") })
                    assertFalse("The refused owner is single-use", old.admit({ true }))
                }
            }
            assertEquals(1, tasks.size)
            tasks.removeFirst().run()
            assertTrue(tasks.isEmpty())
            val disk = requireNotNull(DocumentPreviews.readCached(File(folder, "${key(1)}.png")))
            try { assertEquals(Color.BLUE, disk.image.getPixel(0, 0)) } finally { disk.recycle() }
            assertEquals(0, callbacks.get())
            assertFalse(stale.isRecycled)
            assertFalse(fresh.isRecycled)
        } finally {
            cache.close(); while (tasks.isNotEmpty()) tasks.removeFirst().run()
            stale.recycle(); fresh.recycle(); folder.deleteRecursively()
        }
    }

    @Test fun failedDiskClearBlocksValidationAndRetriesAtTheNextRequest() = runBlocking {
        val folder = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "preview-clear-io-${UUID.randomUUID()}")
            .apply { check(mkdirs()) }
        val old = File(folder, "${key(1)}.png")
        val source = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val tasks = java.util.ArrayDeque<Runnable>()
        val published = mutableListOf<String>()
        var unavailable = true
        val directoryReads = AtomicInteger()
        val cache = DocumentPreviews({
            directoryReads.incrementAndGet()
            if (unavailable) throw IOException("Temporary preview directory failure")
            folder
        }, java.util.concurrent.Executor(tasks::addLast)) { hash, image, _ -> published += hash; image.recycle() }
        try {
            DocumentPreviews.write(folder, old, source, fontDependency = PreviewFontDependency.NONE)
            cache.clear()
            tasks.removeFirst().run()
            assertEquals(1, directoryReads.get())
            assertTrue("Failure must not spin the worker", tasks.isEmpty())
            assertTrue(old.isFile)

            unavailable = false
            val probe = async(start = CoroutineStart.UNDISPATCHED) {
                cache.hasPageCover(key(1), 1, CancellationSignal(), fontDependency = PreviewFontDependency.NONE)
            }
            tasks.removeFirst().run()
            assertFalse("Unfinished clear must hide the old disk cover", probe.await())
            assertEquals(1, directoryReads.get())
            assertTrue(old.isFile)
            assertTrue(published.isEmpty())

            cache.request(key(1))
            tasks.removeFirst().run()
            assertEquals("Retry the clear before serving the load", 3, directoryReads.get())
            assertFalse(old.exists())
            assertFalse(DocumentPreviews.regionsFile(old).exists())
            assertTrue(tasks.isEmpty())
            assertTrue(published.isEmpty())

            cache.savePage(key(2), source, Color.TRANSPARENT, fontDependency = PreviewFontDependency.NONE)
            tasks.removeFirst().run()
            assertEquals(listOf(key(2)), published)
            val current = async(start = CoroutineStart.UNDISPATCHED) {
                cache.hasPageCover(key(2), 1, CancellationSignal(), fontDependency = PreviewFontDependency.NONE)
            }
            tasks.removeFirst().run()
            assertTrue("A completed retry restores normal validation", current.await())
            assertTrue(tasks.isEmpty())
            assertFalse(source.isRecycled)
        } finally {
            cache.close(); while (tasks.isNotEmpty()) tasks.removeFirst().run()
            source.recycle(); folder.deleteRecursively()
        }
    }

    @Test fun incompleteDeletionRetriesAcceptedClearOnCloseWithoutSpinning() {
        val folder = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "preview-clear-delete-${UUID.randomUUID()}")
            .apply { check(mkdirs()) }
        val blocked = File(folder, "${key(1)}.regions").apply { check(mkdirs()) }
        val child = File(blocked, "fixture-child").apply { writeText("blocks non-recursive deletion") }
        val unrelated = File(folder, "unrelated").apply { writeText("preserve") }
        val tasks = java.util.ArrayDeque<Runnable>()
        val cache = DocumentPreviews({ folder }, java.util.concurrent.Executor(tasks::addLast)) { _, image, _ -> image.recycle() }
        try {
            cache.clear()
            tasks.removeFirst().run()
            assertTrue(blocked.isDirectory)
            assertTrue(tasks.isEmpty())
            assertTrue(child.delete())

            cache.close()
            assertEquals("Close must retain the accepted clear retry", 1, tasks.size)
            tasks.removeFirst().run()
            assertFalse(blocked.exists())
            assertEquals("preserve", unrelated.readText())
            assertTrue(tasks.isEmpty())
        } finally {
            cache.close(); while (tasks.isNotEmpty()) tasks.removeFirst().run()
            folder.deleteRecursively()
        }
    }

    @Test fun pagePreviewCompositesPaperAndReopensByHashWithoutChangingSource() {
        val folder = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "preview-test-${UUID.randomUUID()}")
        val ready = LinkedBlockingQueue<Result>()
        val source = Bitmap.createBitmap(288, 384, Bitmap.Config.ARGB_8888)
        source.setPixel(144, 192, Color.WHITE)
        val paper = Color.rgb(18, 22, 28)
        val thumbnail = DocumentPreviews.page(source, paper)
        val images = mutableListOf<Bitmap>()
        var cache = DocumentPreviews({ folder }) { key, image, generation -> ready.put(Result(key, image, generation)) }
        try {
            cache.savePage(key(1), thumbnail, paper, fontDependency = PreviewFontDependency.NONE)
            val first = requireNotNull(ready.poll(5, TimeUnit.SECONDS))
            images += first.image
            assertEquals(key(1), first.hash)
            assertEquals(144, first.image.width); assertEquals(192, first.image.height)
            assertEquals(paper, first.image.getPixel(0, 0))
            assertEquals(Color.TRANSPARENT, source.getPixel(0, 0))
            assertFalse(source.isRecycled)
            cache.close()
            cache = DocumentPreviews({ folder }) { key, image, generation -> ready.put(Result(key, image, generation)) }
            cache.request(key(1))
            val reopened = requireNotNull(ready.poll(5, TimeUnit.SECONDS))
            images += reopened.image
            assertEquals(paper, reopened.image.getPixel(0, 0))
            assertTrue(cache.isCurrent(reopened.generation))
            cache.clear()
            assertFalse("Clear invalidates already delivered results", cache.isCurrent(reopened.generation))
            cache.saveText(key(2), "Different document, हिन्दी and 日本語.", fontDependency = PreviewFontDependency.NONE)
            val replacement = requireNotNull(ready.poll(5, TimeUnit.SECONDS))
            images += replacement.image
            assertEquals(key(2), replacement.hash)
            assertFalse(File(folder, "${key(1)}.png").exists())
            assertTrue(File(folder, "${key(2)}.png").isFile)
        } finally {
            cache.close()
            images.forEach { it.recycle() }
            thumbnail.recycle()
            source.recycle()
            folder.deleteRecursively()
        }
    }

    @Test fun originalSnapshotsOutliveSourceAndRecolorWithoutMutatingDisk() {
        val folder = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "preview-owned-${UUID.randomUUID()}")
        val tasks = java.util.ArrayDeque<Runnable>()
        val results = mutableListOf<Result>()
        val source = Bitmap.createBitmap(137, 191, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            for (x in 0 until width) setPixel(x, 32, Color.rgb(163, 164, 166))
            for (y in 0 until 32) for (x in 115 until width) setPixel(x, y, Color.rgb(31, 92, 199))
        }
        val originalPixels = IntArray(source.width * source.height)
        source.getPixels(originalPixels, 0, source.width, 0, 0, source.width, source.height)
        DocumentPreviews({ folder }, java.util.concurrent.Executor(tasks::addLast)) { key, image, generation ->
            results += Result(key, image, generation)
        }.use { cache ->
            try {
                cache.setAppearance(ThemeSettings(ReadingMode.INVERT))
                cache.savePage(key(1), source, Color.WHITE, fontDependency = PreviewFontDependency.NONE)
                source.eraseColor(Color.MAGENTA)
                source.recycle()
                tasks.removeFirst().run()
                assertEquals(Color.BLACK, results.single().image.getPixel(0, 0))
                val original = requireNotNull(DocumentPreviews.readCached(File(folder, "${key(1)}.png"))).image
                try {
                    assertEquals(137, original.width); assertEquals(191, original.height)
                    val pixels = IntArray(original.width * original.height)
                    original.getPixels(pixels, 0, original.width, 0, 0, original.width, original.height)
                    assertArrayEquals("The original native palette and AA survive the owned copy and PNG cache", originalPixels, pixels)
                } finally { original.recycle() }
                cache.setAppearance(ThemeSettings(ReadingMode.ORIGINAL))
                assertFalse(cache.isCurrent(results.single().generation))
                cache.request(key(1)); tasks.removeFirst().run()
                assertEquals(Color.WHITE, results.last().image.getPixel(0, 0))
                cache.setAppearance(ThemeSettings(ReadingMode.ORIGINAL))
                assertTrue(tasks.isEmpty())
                val paper = ThemeSettings(ReadingMode.SEPIA)
                cache.setAppearance(paper); cache.request(key(1)); tasks.removeFirst().run()
                val smooth = results.last()
                cache.setAppearance(paper.copy(paperRoughness = 100))
                assertFalse("Roughness alone invalidates recent previews", cache.isCurrent(smooth.generation))
                cache.request(key(1)); tasks.removeFirst().run()
                val rough = results.last().image
                assertTrue((0 until 64).any { x -> rough.getPixel(x, 0) != smooth.image.getPixel(x, 0) })
                cache.setAppearance(paper.copy(paperRoughness = 100))
                assertTrue(tasks.isEmpty())
            } finally {
                source.recycle(); results.forEach { it.image.recycle() }; folder.deleteRecursively()
            }
        }
    }

    @Test fun recentConstructorIsLazyAndPreservesLegacyCache() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(base.cacheDir, "preview-migration-${UUID.randomUUID()}").apply { mkdirs() }
        val reads = AtomicInteger()
        val context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getCacheDir(): File { reads.incrementAndGet(); return root }
        }
        val preserved = linkedMapOf<File, ByteArray>()
        var cache: DocumentPreviews? = null
        try {
            for (version in 1..10) preserved.putAll(retainedPreviewPair(File(root, "previews-v$version"), hash(1)))
            val input = File(root, "original-input.pptx").apply { writeText("Owned original input") }
            val unrelated = File(root, "unrelated-cache").apply { writeText("Other cache owner") }
            preserved[input] = input.readBytes(); preserved[unrelated] = unrelated.readBytes()
            val ready = LinkedBlockingQueue<Pair<String, Int>>()
            cache = DocumentPreviews(context) { key, image, _ ->
                try { ready.add(key to image.getPixel(0, 0)) } finally { image.recycle() }
            }
            cache.setVisible(emptyList())
            assertEquals("Constructing an offscreen owner does no directory I/O", 0, reads.get())
            assertFalse(File(root, DocumentPreviews.RECENT_CACHE_DIRECTORY).exists())
            cache.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE))
            cache.request(key(1))
            cache.saveText(key(1), "Original text snapshot", fontDependency = PreviewFontDependency.NONE)
            val result = requireNotNull(ready.poll(5, TimeUnit.SECONDS))
            assertEquals(key(1), result.first)
            val raw = requireNotNull(DocumentPreviews.readCached(File(File(root, DocumentPreviews.RECENT_CACHE_DIRECTORY), "${key(1)}.png")))
            try {
                assertEquals(DocumentPreviews.PAPER, raw.image.getPixel(0, 0))
                assertNotEquals(raw.image.getPixel(0, 0), result.second)
                assertNull("Fresh text legitimately has no shadow plane", raw.shadow)
            } finally { raw.recycle() }
            preserved.forEach { (file, bytes) -> assertArrayEquals("Preserve ${file.name}", bytes, file.readBytes()) }
            assertEquals("The current directory is resolved once", 1, reads.get())
        } finally {
            cache?.close()
            drainPreviewWorker(DocumentPreviews::class.java)
            root.deleteRecursively()
        }
    }



    @Test fun recentKeysBindNormalizedKnownInterpretationsWithoutChangingTheContentHash() {
        val original = hash(17)
        val cases = listOf(
            "text/markdown" to "md-math2-svg5", " TEXT/MARKDOWN ; charset=UTF-8 " to "md-math2-svg5",
            "application/epub+zip" to "epub",
            "application/rtf" to "rtf-emphasis1", "text/rtf" to "rtf-emphasis1",
            "text/vnd.graphviz" to "gv", "text/vnd.mermaid" to "mmd-svg5",
            "application/pdf" to "pdf"
        )
        for ((mime, suffix) in cases) {
            val cacheKey = DocumentPreviews.key(original, mime)
            assertEquals("Canonical interpretation for $mime", "$original-$suffix", cacheKey)
            assertEquals(original, DocumentPreviews.contentHash(cacheKey))
            assertTrue(DocumentPreviews.FILE_NAME.matches("$cacheKey.png"))
            assertTrue(DocumentPreviews.CACHE_FILE_NAME.matches("$cacheKey.regions"))
        }
        for (mime in listOf(null, "", "application/octet-stream", "image/png", "text/x-unknown"))
            assertEquals("Unknown interpretation must not share a cache bucket", "", DocumentPreviews.key(original, mime))
        for (mime in listOf("text/plain", " TEXT/PLAIN ; charset=utf-8 "))
            assertEquals("Plain text has no current preview interpretation", "", DocumentPreviews.key(original, mime))
        assertTrue(DocumentPreviews.FILE_NAME.matches("$original-plain.png"))
        assertTrue(DocumentPreviews.CACHE_FILE_NAME.matches("$original-plain.regions"))
        assertTrue("Library still owns bare digest filenames", DocumentPreviews.FILE_NAME.matches("$original.png"))
        assertTrue(DocumentPreviews.CACHE_FILE_NAME.matches("$original.regions"))
    }

    @Test fun recentInterpretationsStaySeparateOnDiskAndInMemoryAndRetireOnlyCurrentBarePairs() {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "preview-interpretation-${UUID.randomUUID()}").apply { mkdirs() }
        val source = File(root, "owned.md").apply { writeText("# Heading\n\n**Bold**") }
        val sourceBytes = source.readBytes()
        val sourceHash = java.security.MessageDigest.getInstance("SHA-256").digest(sourceBytes).toHexString()
        val folder = File(root, DocumentPreviews.RECENT_CACHE_DIRECTORY).apply { mkdirs() }
        val oldFolder = File(root, "previews-v10-renderer1").apply { mkdirs() }
        val md = DocumentPreviews.key(sourceHash, "text/markdown")
        val epub = DocumentPreviews.key(sourceHash, "application/epub+zip")
        val legacyPlain = "$sourceHash-plain"
        val tasks = java.util.ArrayDeque<Runnable>()
        val memory = PreviewMemory(1024L * 1024)
        val images = mutableListOf<Bitmap>()
        fun solid(color: Int) = Bitmap.createBitmap(DocumentPreviews.WIDTH, 64, Bitmap.Config.ARGB_8888)
            .apply { eraseColor(color); images.add(this) }
        val legacy = solid(Color.MAGENTA)
        val markdown = solid(Color.GREEN)
        val epubImage = solid(Color.RED)
        val plainImage = solid(Color.BLUE)
        val published = mutableListOf<Result>()
        val directoryReads = AtomicInteger()
        val recoveryCalls = AtomicInteger()
        val cache = DocumentPreviews({ directoryReads.incrementAndGet(); folder }, java.util.concurrent.Executor(tasks::addLast), memory,
            recover = { _, _ -> recoveryCalls.incrementAndGet(); null }) { key, image, generation ->
            images += image; published += Result(key, image, generation)
        }
        try {
            val legacyFile = File(folder, "$sourceHash.png")
            DocumentPreviews.write(folder, legacyFile, legacy, emptyList(), fontDependency = PreviewFontDependency.NONE)
            val oldFile = File(oldFolder, "$sourceHash.png")
            DocumentPreviews.write(oldFolder, oldFile, legacy, emptyList(), fontDependency = PreviewFontDependency.NONE)
            val plainFile = File(folder, "$legacyPlain.png")
            DocumentPreviews.write(folder, plainFile, plainImage, emptyList(), fontDependency = PreviewFontDependency.NONE)
            val unrelated = File(folder, "unrelated.txt").apply { writeText("Another cache owner") }
            val preserved = listOf(oldFile, DocumentPreviews.regionsFile(oldFile), plainFile,
                DocumentPreviews.regionsFile(plainFile), unrelated).associateWith(File::readBytes)
            memory.put(PreviewMemory.Key("recent:$sourceHash:${DocumentPreviews.CACHE_MEMORY_ROLES}",
                DocumentPreviews.WIDTH, DocumentPreviews.HEIGHT, ThemeSettings(ReadingMode.ORIGINAL)), legacy, fontDependency = PreviewFontDependency.NONE)
            val unknownRows = listOf<String?>(null, "application/octet-stream", "text/plain").map { mime ->
                app.smallthingz.alldoc.state.StoredDocument(sourceHash,
                    app.smallthingz.alldoc.state.DocumentMetadata(source.name, mime, source.length(), android.net.Uri.fromFile(source).toString()),
                    app.smallthingz.alldoc.state.DocumentState(), 0)
            }
            cache.setVisible(unknownRows)
            assertTrue("Unknown, absent and unsupported plain MIME cannot create visible Recent demand", tasks.isEmpty())
            assertEquals(0, directoryReads.get()); assertEquals(0, recoveryCalls.get()); assertTrue(published.isEmpty())
            assertEquals(listOf(null, "application/octet-stream", "text/plain"), unknownRows.map { it.metadata.mimeType })
            assertTrue(unknownRows.all { it.hash == sourceHash })
            for (invalid in listOf(sourceHash, "$sourceHash-unknown", "$sourceHash-md-extra", "")) {
                cache.request(invalid); cache.saveText(invalid, "Rejected unknown interpretation", fontDependency = PreviewFontDependency.NONE)
                cache.savePage(invalid, markdown, Color.TRANSPARENT, fontDependency = PreviewFontDependency.NONE)
                assertNull(cache.cached(invalid))
            }
            assertTrue(tasks.isEmpty()); assertEquals(0, directoryReads.get())
            assertNull("Legacy warmed pixels cannot satisfy the new Markdown identity", cache.cached(md))
            cache.request(md)
            assertTrue("Retirement waits for the existing serial worker", legacyFile.exists())
            tasks.removeFirst().run()
            assertFalse(legacyFile.exists()); assertFalse(DocumentPreviews.regionsFile(legacyFile).exists())
            assertTrue("Ambiguous legacy bytes are not published or relabelled", published.isEmpty())
            for ((key, image) in listOf(md to markdown, epub to epubImage)) {
                cache.request(key) // Explicit demand remains valid after unknown rows were excluded.
                cache.savePage(key, image, Color.TRANSPARENT, emptyList(), fontDependency = PreviewFontDependency.NONE); tasks.removeFirst().run()
                assertEquals(key, published.last().hash)
                assertEquals(image.getPixel(0, 0), published.last().image.getPixel(0, 0))
            }
            val readsBeforeWarm = directoryReads.get()
            cache.request(md); tasks.removeFirst().run()
            assertEquals(md, published.last().hash); assertEquals(Color.GREEN, published.last().image.getPixel(0, 0))
            assertEquals("Returning to Markdown uses its own warm pixels", readsBeforeWarm, directoryReads.get())
            cache.close()
            val typedFiles = listOf(md, epub).flatMap { key ->
                File(folder, "$key.png").let { listOf(it, DocumentPreviews.regionsFile(it)) }
            }.associateWith(File::readBytes)
            DocumentPreviews({ folder }, java.util.concurrent.Executor(tasks::addLast)) { key, image, generation ->
                images += image; published += Result(key, image, generation)
            }.use { cold ->
                for ((key, color) in listOf(md to Color.GREEN, epub to Color.RED)) {
                    cold.request(key); tasks.removeFirst().run()
                    assertEquals(key, published.last().hash); assertEquals(color, published.last().image.getPixel(0, 0))
                }
            }
            (preserved + typedFiles).forEach { (file, bytes) -> assertArrayEquals(file.name, bytes, file.readBytes()) }
            assertArrayEquals(sourceBytes, source.readBytes())
            assertFalse(markdown.isRecycled); assertFalse(epubImage.isRecycled); assertFalse(plainImage.isRecycled)
        } finally {
            cache.close(); while (tasks.isNotEmpty()) tasks.removeFirst().run()
            memory.clear("recent:"); images.forEach { if (!it.isRecycled) it.recycle() }; root.deleteRecursively()
        }
    }

    @Test fun pageCoverValidationUsesTheWriterQueueAndRejectsAnEarlierCacheRevision() = runBlocking {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "preview-query-order-${UUID.randomUUID()}").apply { mkdirs() }
        val tasks = java.util.ArrayDeque<Runnable>()
        val callbacks = AtomicInteger()
        val source = Bitmap.createBitmap(DocumentPreviews.WIDTH, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        val file = File(root, "${key(1)}.png")
        val cache = DocumentPreviews({ root }, java.util.concurrent.Executor(tasks::addLast)) { _, image, _ ->
            callbacks.incrementAndGet(); image.recycle()
        }
        try {
            cache.setVisible(emptyList())
            cache.savePage(key(1), source, Color.TRANSPARENT, emptyList(), fontDependency = PreviewFontDependency.NONE)
            val afterSave = async(start = CoroutineStart.UNDISPATCHED) {
                cache.hasPageCover(key(1), DocumentPreviews.WIDTH, CancellationSignal(), fontDependency = PreviewFontDependency.NONE)
            }
            assertEquals("Save and validation share the existing queue", 2, tasks.size)
            assertFalse(afterSave.isCompleted)
            assertFalse(file.exists())
            tasks.removeFirst().run()
            val original = listOf(file, DocumentPreviews.regionsFile(file)).associateWith(File::readBytes)
            tasks.removeFirst().run()
            assertTrue(afterSave.await())
            original.forEach { (path, bytes) -> assertArrayEquals(bytes, path.readBytes()) }
            assertFalse(source.isRecycled)
            assertEquals("Validation does not create Home display demand", 0, callbacks.get())

            // The existing drain is ahead of the query. Clear and replacement finish before
            // the query runs, so only its captured cache revision can reject the new valid pair.
            cache.saveText(key(2), "Earlier queued writer", fontDependency = PreviewFontDependency.NONE)
            val obsolete = async(start = CoroutineStart.UNDISPATCHED) {
                cache.hasPageCover(key(1), DocumentPreviews.WIDTH, CancellationSignal(), fontDependency = PreviewFontDependency.NONE)
            }
            cache.clear()
            cache.savePage(key(1), source, Color.TRANSPARENT, emptyList(), fontDependency = PreviewFontDependency.NONE)
            tasks.removeFirst().run()
            val replacement = requireNotNull(DocumentPreviews.readCached(file, minimumWidth = DocumentPreviews.WIDTH))
            try { assertTrue(source.sameAs(replacement.image)) } finally { replacement.recycle() }
            val replacementBytes = listOf(file, DocumentPreviews.regionsFile(file)).associateWith(File::readBytes)
            tasks.removeFirst().run()
            assertFalse("A completed clear invalidates an already queued query", obsolete.await())
            val current = async(start = CoroutineStart.UNDISPATCHED) {
                cache.hasPageCover(key(1), DocumentPreviews.WIDTH, CancellationSignal(), fontDependency = PreviewFontDependency.NONE)
            }
            cache.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE))
            tasks.removeFirst().run()
            assertTrue("Appearance alone does not invalidate the stored original", current.await())
            replacementBytes.forEach { (path, bytes) -> assertArrayEquals(bytes, path.readBytes()) }
            assertEquals(0, callbacks.get())
            assertTrue(tasks.isEmpty())
        } finally { cache.close(); while (tasks.isNotEmpty()) tasks.removeFirst().run(); source.recycle(); root.deleteRecursively() }
    }

    @Test fun pageCoverValidationHonoursCloseAndCancellationWithoutDeletingValidPairs() = runBlocking {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "preview-query-stop-${UUID.randomUUID()}").apply { mkdirs() }
        val source = Bitmap.createBitmap(DocumentPreviews.WIDTH, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
        try {
            for (reason in listOf("close", "signal", "coroutine", "read-memory", "admission-memory")) {
                val folder = File(root, reason).apply { mkdirs() }
                val file = File(folder, "${key(1)}.png")
                DocumentPreviews.write(folder, file, source, emptyList(), fontDependency = PreviewFontDependency.NONE)
                val original = listOf(file, DocumentPreviews.regionsFile(file)).associateWith(File::readBytes)
                val tasks = java.util.ArrayDeque<Runnable>()
                val reads = AtomicInteger()
                val failure = OutOfMemoryError("Owned query allocation failure")
                val cache = DocumentPreviews({
                    reads.incrementAndGet()
                    if (reason == "read-memory") throw failure
                    folder
                }, java.util.concurrent.Executor { task ->
                    if (reason == "admission-memory") throw failure
                    tasks.addLast(task)
                }) { _, image, _ -> image.recycle(); error("Validation must not publish a bitmap") }
                try {
                    val signal = CancellationSignal()
                    val query = async(start = CoroutineStart.UNDISPATCHED) {
                        runCatching { cache.hasPageCover(key(1), DocumentPreviews.WIDTH, signal, fontDependency = PreviewFontDependency.NONE) }
                    }
                    when (reason) {
                        "close" -> cache.close()
                        "signal" -> signal.cancel()
                        "coroutine" -> query.cancel()
                    }
                    while (tasks.isNotEmpty()) tasks.removeFirst().run()
                    if (reason == "coroutine") {
                        query.join(); assertTrue(query.isCancelled)
                    } else {
                        val result = query.await()
                        when (reason) {
                            "close" -> assertEquals(false, result.getOrThrow())
                            "signal" -> assertTrue(result.exceptionOrNull() is OperationCanceledException)
                            else -> assertSame("Allocation failure remains observable", failure, result.exceptionOrNull())
                        }
                    }
                    assertEquals(if (reason == "read-memory") 1 else 0, reads.get())
                    original.forEach { (path, bytes) -> assertArrayEquals("$reason preserves ${path.name}", bytes, path.readBytes()) }
                    assertFalse(source.isRecycled)
                } finally { cache.close(); while (tasks.isNotEmpty()) tasks.removeFirst().run() }
            }
        } finally { source.recycle(); root.deleteRecursively() }
    }

    @Test fun acceptedClearFinishesAfterItsOwnerCloses() {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "preview-close-${UUID.randomUUID()}").apply { mkdirs() }
        val folder = File(root, "cache").apply { mkdirs() }
        val existing = File(folder, "${key(1)}.png")
        Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).let { image ->
            try { DocumentPreviews.write(folder, existing, image, fontDependency = PreviewFontDependency.NONE) } finally { image.recycle() }
        }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val callbacks = AtomicInteger()
        val cache = DocumentPreviews({
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            folder
        }) { _, image, _ -> callbacks.incrementAndGet(); image.recycle() }
        val completed = LinkedBlockingQueue<Bitmap>()
        val next = DocumentPreviews({ File(root, "barrier") }) { _, image, _ -> completed.put(image) }
        try {
            cache.request(key(9)) // An absent key must not remove the unrelated cached file itself.
            assertTrue("Preview worker did not start", entered.await(5, TimeUnit.SECONDS))
            cache.clear()
            cache.close()
            next.saveText(key(2), "Next owner", fontDependency = PreviewFontDependency.NONE)
            release.countDown()
            requireNotNull(completed.poll(5, TimeUnit.SECONDS)).recycle()
            assertFalse("An accepted clear must survive owner teardown", existing.exists())
            assertEquals(0, callbacks.get())
        } finally {
            release.countDown()
            cache.close(); next.close()
            root.deleteRecursively()
        }
    }

    @Test fun allocationFailureDropsOnePreviewAndKeepsQueuedAndFutureWorkUsable() {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "preview-memory-${UUID.randomUUID()}")
        val folder = File(root, "cache")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val attempts = AtomicInteger()
        val ready = LinkedBlockingQueue<Result>()
        val images = mutableListOf<Bitmap>()
        val source = Bitmap.createBitmap(144, 192, Bitmap.Config.ARGB_8888)
        val cache = DocumentPreviews({
            if (attempts.getAndIncrement() == 0) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                throw OutOfMemoryError("Simulated optional preview allocation")
            }
            folder
        }) { key, image, generation -> ready.put(Result(key, image, generation)) }
        val completed = LinkedBlockingQueue<Bitmap>()
        val barrier = DocumentPreviews({ File(root, "barrier") }) { _, image, _ -> completed.put(image) }
        try {
            cache.savePage(key(1), source, Color.WHITE, fontDependency = PreviewFontDependency.NONE)
            assertTrue("Preview worker did not start", entered.await(5, TimeUnit.SECONDS))
            cache.saveText(key(2), "Recovered preview", fontDependency = PreviewFontDependency.NONE)
            release.countDown()
            val queued = requireNotNull(ready.poll(5, TimeUnit.SECONDS))
            images += queued.image
            assertEquals(key(2), queued.hash)
            assertEquals(144, queued.image.width); assertEquals(192, queued.image.height)
            assertFalse(source.isRecycled)
            assertFalse(File(folder, "${key(1)}.png").exists())
            // This separate owner runs only after the first drain has returned and reset scheduling.
            barrier.saveText(key(4), "Worker barrier", fontDependency = PreviewFontDependency.NONE)
            requireNotNull(completed.poll(5, TimeUnit.SECONDS)).recycle()
            cache.saveText(key(3), "Later preview", fontDependency = PreviewFontDependency.NONE)
            val later = requireNotNull(ready.poll(5, TimeUnit.SECONDS))
            images += later.image
            assertEquals(key(3), later.hash)
            assertTrue(cache.isCurrent(later.generation))
            assertFalse(source.isRecycled)
        } finally {
            release.countDown()
            cache.close(); barrier.close()
            images.forEach { it.recycle() }
            source.recycle()
            root.deleteRecursively()
        }
    }

    @Test fun failedWorkerAdmissionAllowsRetryAndPreservesClearOnClose() {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "preview-admission-${UUID.randomUUID()}")
        val source = Bitmap.createBitmap(24, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val images = mutableListOf<Bitmap>()
        try {
            for (operation in listOf("load", "save", "clear")) {
                val folder = File(root, operation).apply { check(mkdirs()) }
                val existing = File(folder, "${key(1)}.png")
                DocumentPreviews.write(folder, existing, source, fontDependency = PreviewFontDependency.NONE)
                val tasks = java.util.ArrayDeque<Runnable>()
                var attempts = 0
                val executor = java.util.concurrent.Executor { task ->
                    if (attempts++ == 0) throw OutOfMemoryError("Simulated preview worker admission")
                    tasks.addLast(task)
                }
                val ready = LinkedBlockingQueue<Result>()
                DocumentPreviews({ folder }, executor) { key, image, generation ->
                    images += image
                    ready.add(Result(key, image, generation))
                }.use { cache ->
                    assertThrows(OutOfMemoryError::class.java) {
                        when (operation) {
                            "load" -> cache.request(key(1))
                            "save" -> cache.savePage(key(2), source, Color.WHITE, fontDependency = PreviewFontDependency.NONE)
                            else -> cache.clear()
                        }
                    }
                    assertEquals(1, attempts)
                    assertTrue(tasks.isEmpty())
                    assertTrue(ready.isEmpty())
                    assertFalse(source.isRecycled)
                    when (operation) {
                        "load" -> { cache.request(key(1)); cache.request(key(1)) }
                        "save" -> cache.savePage(key(3), source, Color.WHITE, fontDependency = PreviewFontDependency.NONE)
                        else -> { cache.request(key(1)); cache.close() }
                    }
                    assertEquals("Retry must admit exactly one worker", 2, attempts)
                    assertEquals(1, tasks.size)
                    tasks.removeFirst().run()
                    assertTrue(tasks.isEmpty())
                    if (operation == "clear") {
                        assertFalse("An accepted clear must survive close after an earlier admission failure", existing.exists())
                        assertTrue(ready.isEmpty())
                    } else {
                        val result = requireNotNull(ready.poll())
                        assertEquals(key(if (operation == "load") 1 else 3), result.hash)
                        assertTrue(cache.isCurrent(result.generation))
                        assertTrue(ready.isEmpty())
                        assertFalse("A replaced failed save must not be retained", File(folder, "${key(2)}.png").exists())
                        cache.saveText(key(4), "Later preview", fontDependency = PreviewFontDependency.NONE)
                        assertEquals("Recovery must reset scheduling for later work", 3, attempts)
                        assertEquals(1, tasks.size)
                        tasks.removeFirst().run()
                        assertEquals(key(4), requireNotNull(ready.poll()).hash)
                        assertTrue(ready.isEmpty())
                    }
                    cache.close()
                    val settled = attempts
                    cache.request(key(5)); cache.savePage(key(6), source, Color.WHITE, fontDependency = PreviewFontDependency.NONE); cache.clear()
                    assertEquals("Closed caches must not admit another worker", settled, attempts)
                    assertTrue(tasks.isEmpty())
                    assertFalse("Borrowed source bitmaps remain owned by the reader", source.isRecycled)
                }
            }
        } finally {
            images.forEach { it.recycle() }
            source.recycle()
            root.deleteRecursively()
        }
    }

    @Test fun cacheAdmissionRejectsOversizedImagesAndPrunesOldFilesBeforeLoading() {
        val folder = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "preview-test-${UUID.randomUUID()}").apply { mkdirs() }
        val ready = LinkedBlockingQueue<Result>()
        val small = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val large = Bitmap.createBitmap(300, 300, Bitmap.Config.ARGB_8888)
        try {
            val seed = File(folder, "${key(0)}.png")
            DocumentPreviews.write(folder, seed, small, fontDependency = PreviewFontDependency.NONE)
            val encoded = seed.readBytes()
            val metadata = DocumentPreviews.regionsFile(seed).readBytes()
            seed.delete(); DocumentPreviews.regionsFile(seed).delete()
            val invalid = File(folder, "${key(71)}.png")
            DocumentPreviews.write(folder, invalid, large, fontDependency = PreviewFontDependency.NONE)
            for (index in 1..70) File(folder, "${key(index)}.png").also { file ->
                file.writeBytes(encoded)
                DocumentPreviews.regionsFile(file).writeBytes(metadata)
                assertTrue(file.setLastModified(index * 1000L))
            }
            File(folder, ".pending-interrupted.png").writeText("incomplete")
            DocumentPreviews({ folder }) { key, image, generation -> ready.put(Result(key, image, generation)) }.use { cache ->
                cache.request(key(71))
                cache.saveText(key(72), "Small preview " + "text ".repeat(1000), fontDependency = PreviewFontDependency.NONE)
                val result = requireNotNull(ready.poll(5, TimeUnit.SECONDS))
                try {
                    assertEquals(key(72), result.hash)
                    assertEquals(144, result.image.width); assertEquals(192, result.image.height)
                    val pixels = IntArray(result.image.width * result.image.height)
                    result.image.getPixels(pixels, 0, result.image.width, 0, 0, result.image.width, result.image.height)
                    assertTrue(pixels.any { it != pixels[0] })
                } finally { result.image.recycle() }
                // Queue a known cached entry after the invalid file, providing a worker barrier.
                cache.request(key(70))
                val loaded = requireNotNull(ready.poll(5, TimeUnit.SECONDS))
                loaded.image.recycle()
                assertEquals(key(70), loaded.hash)
                assertFalse(invalid.exists())
                assertFalse(File(folder, ".pending-interrupted.png").exists())
                val files = folder.listFiles().orEmpty()
                val previews = files.count { it.extension == "png" }
                assertTrue(previews <= DocumentPreviews.MAX_FILES)
                assertEquals(previews, files.count { it.extension == "regions" })
                assertTrue(files.sumOf { it.length() } <= DocumentPreviews.MAX_BYTES)
            }
        } finally { small.recycle(); large.recycle(); folder.deleteRecursively() }
    }
    @Test fun transparentInkSurvivesColdAndWarmAdaptiveCacheWithoutFlatteningOriginal() {
        val folder = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "preview-alpha-${UUID.randomUUID()}")
        val tasks = java.util.ArrayDeque<Runnable>()
        val results = mutableListOf<Result>()
        val settings = ThemeSettings(ReadingMode.ADAPTIVE)
        val source = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
            for (y in 8 until 24) for (x in 12 until 20) setPixel(x, y, Color.WHITE)
            for (y in 8 until 24) setPixel(11, y, Color.argb(128, 255, 255, 255))
        }
        fun pixels(image: Bitmap) = IntArray(image.width * image.height).also {
            image.getPixels(it, 0, image.width, 0, 0, image.width, image.height)
        }
        val original = pixels(source)
        val expectedSource = requireNotNull(source.copy(Bitmap.Config.ARGB_8888, true))
        val expected = BitmapTheme.apply(expectedSource, settings, CancellationSignal())
        if (expected !== expectedSource) expectedSource.recycle()
        val expectedPixels = pixels(expected)
        val file = File(folder, "${key(1)}.png")
        try {
            assertEquals(0, Color.alpha(expected.getPixel(0, 0)))
            val ink = expected.getPixel(15, 15)
            assertEquals(255, Color.alpha(ink))
            assertTrue("White foreground remains bright on a dark document surface",
                minOf(Color.red(ink), Color.green(ink), Color.blue(ink)) > 200)
            DocumentPreviews({ folder }, java.util.concurrent.Executor(tasks::addLast)) { key, image, generation ->
                results += Result(key, image, generation)
            }.use { cache ->
                cache.setAppearance(settings)
                cache.savePage(key(1), source, Color.TRANSPARENT, fontDependency = PreviewFontDependency.NONE)
                assertFalse(source.isRecycled)
                assertArrayEquals(original, pixels(source))
                tasks.removeFirst().run()
                assertArrayEquals("Cold preview uses the native alpha-bearing source", expectedPixels, pixels(results.single().image))
            }
            val cachedBytes = file.readBytes()
            val raw = requireNotNull(DocumentPreviews.readCached(file)).image
            try {
                assertArrayEquals("Disk retains original white ink, alpha and antialiasing", original, pixels(raw))
                assertEquals(0, Color.alpha(raw.getPixel(0, 0)))
                assertEquals(Color.WHITE, raw.getPixel(15, 15))
                assertEquals(128, Color.alpha(raw.getPixel(11, 15)))
            } finally { raw.recycle() }
            source.recycle()
            DocumentPreviews({ folder }, java.util.concurrent.Executor(tasks::addLast)) { key, image, generation ->
                results += Result(key, image, generation)
            }.use { cache ->
                cache.setAppearance(settings)
                cache.request(key(1)); tasks.removeFirst().run()
                assertEquals(2, results.size)
                assertArrayEquals("A reopened cache produces identical adaptive pixels", expectedPixels, pixels(results.last().image))
                assertArrayEquals("Themed reads never rewrite the original PNG", cachedBytes, file.readBytes())
                assertTrue(tasks.isEmpty())
            }
        } finally {
            source.recycle(); expected.recycle(); results.forEach { it.image.recycle() }; folder.deleteRecursively()
        }
    }

    @Test fun nativePreviewBoundsRetriesAndCancellationKeepOwnershipExplicit() {
        var aspect = 1.4f
        var actualAspect = 1.4f
        var alwaysOversized = false
        var cancelAt = 0
        var closes = 0
        val widths = mutableListOf<Int>()
        val images = mutableListOf<Bitmap>()
        val session = object : DocumentSession {
            override val info = DocumentInfo("Preview", "application/pdf", "pdf", 1, false, "ORIGINAL")
            override fun pageAspect(index: Int, signal: CancellationSignal) = aspect
            override fun text(signal: CancellationSignal) = ""
            override fun json(signal: CancellationSignal) = "{}"
            override fun close() { closes++ }
            override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
                assertEquals(0, index)
                assertEquals(ReadingMode.ORIGINAL, settings.mode)
                assertTrue("A retry cannot retain the earlier raster", images.all { it.isRecycled })
                widths += width
                val bitmap = Bitmap.createBitmap(width,
                    if (alwaysOversized) 193 else (width * actualAspect).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                images += bitmap
                if (widths.size == cancelAt) signal.cancel()
                return bitmap
            }
        }
        try {
            val native = DocumentPreviews.nativePage(session, 0, CancellationSignal())
            try {
                assertEquals(listOf(137), widths)
                assertEquals(137, native.width); assertEquals(191, native.height)
                assertFalse(native.isRecycled)
            } finally { native.recycle() }
            widths.clear(); actualAspect = 2f
            val corrected = DocumentPreviews.nativePage(session, 0, CancellationSignal())
            try {
                assertEquals("A placeholder aspect gets exactly one native retry", listOf(137, 96), widths)
                assertEquals(96, corrected.width); assertEquals(192, corrected.height)
            } finally { corrected.recycle() }
            widths.clear(); alwaysOversized = true
            assertThrows(IllegalStateException::class.java) { DocumentPreviews.nativePage(session, 0, CancellationSignal()) }
            assertEquals(2, widths.size)
            assertTrue(images.all { it.isRecycled })
            widths.clear(); aspect = 1000f
            assertThrows(IllegalStateException::class.java) { DocumentPreviews.nativePage(session, 0, CancellationSignal()) }
            assertEquals("An impossible one-pixel width must not retry forever", listOf(1), widths)
            assertTrue(images.all { it.isRecycled })
            aspect = 1.4f; alwaysOversized = false
            for (attempt in 1..2) {
                widths.clear(); cancelAt = attempt
                assertThrows(OperationCanceledException::class.java) {
                    DocumentPreviews.nativePage(session, 0, CancellationSignal())
                }
                assertEquals(attempt, widths.size)
                assertTrue("Cancellation recycles every unreturned native raster", images.all { it.isRecycled })
            }
            widths.clear(); cancelAt = 0
            assertThrows(OperationCanceledException::class.java) {
                DocumentPreviews.nativePage(session, 0, CancellationSignal().apply { cancel() })
            }
            assertTrue(widths.isEmpty())
            for (invalid in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) {
                aspect = invalid
                assertThrows(IllegalArgumentException::class.java) { DocumentPreviews.nativePage(session, 0, CancellationSignal()) }
            }
            assertTrue(widths.isEmpty())
            assertEquals("The caller retains its document session", 0, closes)
        } finally { images.forEach(Bitmap::recycle); session.close() }
    }

    @Test fun libraryConstructorIsLazyAndPreservesLegacyCache() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(base.cacheDir, "library-preview-migration-${UUID.randomUUID()}").apply { mkdirs() }
        val reads = AtomicInteger()
        val context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getCacheDir(): File { reads.incrementAndGet(); return root }
        }
        val document = app.smallthingz.alldoc.state.LibraryDocument(1, hash(1), "Owned.pdf", "application/pdf", 8,
            "content://preview/owned-constructor", 1, 1)
        val key = java.security.MessageDigest.getInstance("SHA-256")
            .digest("${document.hash}:${document.mimeType}".toByteArray()).toHexString()
        val preserved = linkedMapOf<File, ByteArray>()
        var cache: LibraryPreviews? = null
        try {
            for (version in 1..9) preserved.putAll(retainedPreviewPair(File(root, "library-previews-v$version"), key))
            preserved.putAll(retainedPreviewPair(File(root, "previews-v9"), hash(1)))
            val input = File(root, "original-input.pdf").apply { writeText("Owned original input") }
            preserved[input] = input.readBytes()
            val current = File(root, DocumentPreviews.LIBRARY_CACHE_DIRECTORY)
            val currentBytes = retainedPreviewPair(current, key, Color.CYAN)
            val ready = LinkedBlockingQueue<Pair<Long, Int>>()
            val sourceChanges = AtomicInteger()
            cache = LibraryPreviews(context, onSourceChanged = { sourceChanges.incrementAndGet() },
                onSourceMissing = { sourceChanges.incrementAndGet() }) { shown, image, _ ->
                try { ready.add(shown.id to image.getPixel(0, 0)) } finally { image.recycle() }
            }
            cache.setVisible(listOf(document), active = false)
            assertEquals("Constructing an offscreen library owner does no directory I/O", 0, reads.get())
            cache.setVisible(listOf(document))
            val result = requireNotNull(ready.poll(5, TimeUnit.SECONDS))
            assertEquals(document.id, result.first)
            assertEquals("The production constructor reads the current generation", Color.CYAN, result.second)
            assertEquals("A valid current cover does not open the unavailable content source", 0, sourceChanges.get())
            (preserved + currentBytes).forEach { (file, bytes) ->
                assertArrayEquals("Preserve ${file.name}", bytes, file.readBytes())
            }
            assertEquals("The current directory is resolved once", 1, reads.get())
        } finally {
            cache?.close()
            drainPreviewWorker(LibraryPreviews::class.java)
            root.deleteRecursively()
        }
    }

    private fun retainedPreviewPair(folder: File, key: String, color: Int = Color.MAGENTA): Map<File, ByteArray> {
        check(folder.isDirectory || folder.mkdirs())
        val file = File(folder, "$key.png")
        val image = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        try { DocumentPreviews.write(folder, file, image, emptyList(), fontDependency = PreviewFontDependency.NONE) } finally { image.recycle() }
        val cached = requireNotNull(DocumentPreviews.readCached(file))
        try {
            assertNull("A valid legacy or fresh no-mask pair is not corrupt", cached.shadow)
            assertEquals(color, cached.image.getPixel(0, 0))
        } finally { cached.recycle() }
        return listOf(file, DocumentPreviews.regionsFile(file)).associateWith(File::readBytes)
    }

    private fun drainPreviewWorker(type: Class<*>) {
        val complete = CountDownLatch(1)
        val worker = type.getDeclaredField("worker").apply { isAccessible = true }.get(null) as java.util.concurrent.Executor
        worker.execute { complete.countDown() }
        assertTrue("Closed preview owner finished before fixture removal", complete.await(5, TimeUnit.SECONDS))
    }

    @Test fun rasterRegionRolesSurviveColdWarmAndTextReuseWithoutBorrowingCallerLists() {
        val folder = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "preview-regions-${UUID.randomUUID()}")
        val tasks = java.util.ArrayDeque<Runnable>()
        val results = mutableListOf<Result>()
        val settings = ThemeSettings(ReadingMode.ADAPTIVE)
        val source = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            for (y in 5 until 27) for (x in 5 until 27)
                setPixel(x, y, Color.rgb((x * 7 + y * 13) and 255, (x * 11 + y * 3) and 255, (x * 5 + y * 17) and 255))
        }
        val roles = listOf(null, emptyList(), listOf(RasterRegion(.125f, .125f, .875f, .875f)))
        try {
            for ((index, role) in roles.withIndex()) {
                val expectedSource = requireNotNull(source.copy(Bitmap.Config.ARGB_8888, true))
                val expected = BitmapTheme.apply(expectedSource, settings, CancellationSignal(), role)
                if (expected !== expectedSource) expectedSource.recycle()
                try {
                    val key = key(index + 1)
                    val callerList = role?.toMutableList()
                    DocumentPreviews({ folder }, java.util.concurrent.Executor(tasks::addLast)) { hash, image, revision ->
                        results += Result(hash, image, revision)
                    }.use { cache ->
                        cache.setAppearance(settings)
                        cache.savePage(key, source, Color.TRANSPARENT, callerList, fontDependency = PreviewFontDependency.NONE)
                        callerList?.clear()
                        tasks.removeFirst().run()
                        assertTrue("Cold cache retains the accepted region snapshot", expected.sameAs(results.last().image))
                    }
                    val file = File(folder, "$key.png")
                    val original = file.readBytes()
                    val metadata = DocumentPreviews.regionsFile(file).readBytes()
                    val cached = requireNotNull(DocumentPreviews.readCached(file))
                    try { assertEquals(role, cached.regions); assertTrue(source.sameAs(cached.image)) }
                    finally { cached.image.recycle() }
                    DocumentPreviews({ folder }, java.util.concurrent.Executor(tasks::addLast)) { hash, image, revision ->
                        results += Result(hash, image, revision)
                    }.use { cache ->
                        cache.setAppearance(settings)
                        cache.request(key); tasks.removeFirst().run()
                        assertTrue("Warm cache keeps unknown/empty/image roles distinct", expected.sameAs(results.last().image))
                        cache.saveText(key, "Text view must retain the existing page preview", fontDependency = PreviewFontDependency.NONE)
                        tasks.removeFirst().run()
                        assertTrue(expected.sameAs(results.last().image))
                    }
                    assertArrayEquals(original, file.readBytes())
                    assertArrayEquals(metadata, DocumentPreviews.regionsFile(file).readBytes())
                    if (role?.isNotEmpty() == true) {
                        assertEquals("The white photo rim remains original", Color.WHITE, expected.getPixel(4, 12))
                        assertEquals(source.getPixel(16, 16), expected.getPixel(16, 16))
                        assertEquals("Flattened paper keeps its authored color", Color.WHITE, expected.getPixel(0, 0))
                    }
                    assertTrue("Coverage metadata does not change authored pixels", expected.sameAs(source))
                    assertFalse(source.isRecycled)
                    assertEquals(Color.WHITE, source.getPixel(0, 0))
                } finally { expected.recycle() }
            }
            // The premultiplied black-shadow plane is owned with the original cover, including odd-width row padding.
            val originalShadow = Bitmap.createBitmap(31, 19, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.WHITE)
                for (y in 3 until 16) for (x in 4 until 27) setPixel(x, y, Color.rgb(175, 175, 175))
            }
            val roleSource = Bitmap.createBitmap(31, 19, Bitmap.Config.ARGB_8888).apply {
                for (y in 3 until 16) for (x in 4 until 27) setPixel(x, y, Color.argb(80, 0, 0, 0))
            }
            val mask = roleSource.extractAlpha().also { roleSource.recycle() }
            val expectedRaw = requireNotNull(originalShadow.copy(Bitmap.Config.ARGB_8888, true))
            val expected = BitmapTheme.apply(expectedRaw, settings, CancellationSignal(), emptyList(), shadow = mask)
            if (expected !== expectedRaw) expectedRaw.recycle()
            val uncorrectedRaw = requireNotNull(originalShadow.copy(Bitmap.Config.ARGB_8888, true))
            val uncorrected = BitmapTheme.apply(uncorrectedRaw, settings, CancellationSignal(), emptyList())
            if (uncorrected !== uncorrectedRaw) uncorrectedRaw.recycle()
            val key = key(10); val file = File(folder, "$key.png")
            try {
                assertTrue("Legacy shadow metadata does not change authored pixels", expected.sameAs(uncorrected))
                DocumentPreviews({ folder }, java.util.concurrent.Executor(tasks::addLast)) { hash, image, revision ->
                    results += Result(hash, image, revision)
                }.use { cache ->
                    cache.setAppearance(settings)
                    cache.savePage(key, originalShadow, Color.TRANSPARENT, emptyList(), mask, fontDependency = PreviewFontDependency.NONE)
                    assertFalse("Caller still owns the plane", mask.isRecycled)
                    mask.eraseColor(Color.TRANSPARENT); mask.recycle()
                    tasks.removeFirst().run()
                    assertTrue("Queued save owns an independent exact role snapshot", expected.sameAs(results.last().image))
                }
                val png = file.readBytes(); val metadata = DocumentPreviews.regionsFile(file).readBytes()
                assertTrue(png.size + metadata.size <= 256 * 1024)
                val cached = requireNotNull(DocumentPreviews.readCached(file))
                try {
                    assertTrue(originalShadow.sameAs(cached.image))
                    val restored = requireNotNull(cached.shadow)
                    assertEquals(Bitmap.Config.ALPHA_8, restored.config)
                    assertEquals(31, restored.width); assertEquals(19, restored.height)
                    assertEquals(80, Color.alpha(restored.getPixel(12, 9)))
                    assertEquals(0, Color.alpha(restored.getPixel(0, 0)))
                } finally { cached.recycle() }
                DocumentPreviews({ folder }, java.util.concurrent.Executor(tasks::addLast)) { hash, image, revision ->
                    results += Result(hash, image, revision)
                }.use { cache ->
                    cache.setAppearance(settings); cache.request(key); tasks.removeFirst().run()
                    assertTrue("Disk reload retains dark shadow polarity", expected.sameAs(results.last().image))
                    cache.saveText(key, "Keep the existing original cover and its role", fontDependency = PreviewFontDependency.NONE)
                    tasks.removeFirst().run()
                    assertTrue("Opening text keeps the same semantic cover", expected.sameAs(results.last().image))
                    cache.setAppearance(ThemeSettings(ReadingMode.ORIGINAL)); cache.request(key); tasks.removeFirst().run()
                    assertTrue("Original mode keeps original pixels", originalShadow.sameAs(results.last().image))
                }
                assertArrayEquals(png, file.readBytes())
                assertArrayEquals(metadata, DocumentPreviews.regionsFile(file).readBytes())
            } finally { originalShadow.recycle(); mask.recycle(); expected.recycle(); uncorrected.recycle() }
        } finally { source.recycle(); results.forEach { it.image.recycle() }; folder.deleteRecursively() }
    }

    @Test fun invalidOrUnpairedRegionMetadataCannotBecomeAnImageFreeCacheHit() {
        val folder = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "preview-metadata-${UUID.randomUUID()}").apply { mkdirs() }
        val source = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val file = File(folder, "${key(1)}.png")
        val region = RasterRegion(0f, 0f, 1f, 1f)
        try {
            for (invalid in listOf(List(RasterRegion.LIMIT + 1) { region }, listOf(region.copy(left = Float.NaN)))) {
                DocumentPreviews.write(folder, file, source, invalid, fontDependency = PreviewFontDependency.NONE)
                val loaded = requireNotNull(DocumentPreviews.readCached(file))
                try { assertNull("Invalid caller hints remain unknown", loaded.regions) }
                finally { loaded.image.recycle() }
            }
            val corruptions: List<(File) -> Unit> = listOf(
                { it.delete() },
                { it.writeBytes(it.readBytes().dropLast(1).toByteArray()) },
                { val bytes = it.readBytes(); java.nio.ByteBuffer.wrap(bytes).putInt(4, RasterRegion.LIMIT + 1); it.writeBytes(bytes) },
                { val bytes = it.readBytes(); java.nio.ByteBuffer.wrap(bytes).putFloat(40, Float.NaN); it.writeBytes(bytes) },
                { val bytes = it.readBytes(); bytes[8] = (bytes[8].toInt() xor 1).toByte(); it.writeBytes(bytes) }
            )
            for (corrupt in corruptions) {
                DocumentPreviews.write(folder, file, source, listOf(region), fontDependency = PreviewFontDependency.NONE)
                corrupt(DocumentPreviews.regionsFile(file))
                assertNull(DocumentPreviews.readCached(file))
                assertFalse(file.exists()); assertFalse(DocumentPreviews.regionsFile(file).exists())
            }
            DocumentPreviews.write(folder, file, source, List(RasterRegion.LIMIT) { region }, fontDependency = PreviewFontDependency.NONE)
            assertTrue(DocumentPreviews.regionsFile(file).length() <= 1065)
            val accepted = requireNotNull(DocumentPreviews.readCached(file))
            try { assertEquals(RasterRegion.LIMIT, accepted.regions?.size) }
            finally { accepted.image.recycle() }
            val other = File(folder, "${key(2)}.png")
            source.eraseColor(Color.BLUE)
            DocumentPreviews.write(folder, other, source, emptyList(), fontDependency = PreviewFontDependency.NONE)
            file.writeBytes(other.readBytes()) // A valid PNG paired with metadata from different bytes.
            assertNull(DocumentPreviews.readCached(file))
            assertTrue(other.exists())
            val roleSource = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.argb(40, 0, 0, 0))
                setPixel(5, 12, Color.argb(173, 0, 0, 0))
            }
            val shadow = roleSource.extractAlpha().also { roleSource.recycle() }
            try {
                DocumentPreviews.write(folder, file, source, emptyList(), shadow = shadow, fontDependency = PreviewFontDependency.NONE)
                val packed = requireNotNull(DocumentPreviews.readCached(file))
                try {
                    val restored = requireNotNull(packed.shadow)
                    assertEquals(173, Color.alpha(restored.getPixel(5, 12)))
                    assertEquals(40, Color.alpha(restored.getPixel(12, 5)))
                } finally { packed.shadow?.recycle(); packed.image.recycle() }
                val roleCorruptions: List<(ByteArray) -> ByteArray> = listOf(
                    { bytes -> bytes.dropLast(1).toByteArray() },
                    { bytes -> bytes.apply { this[lastIndex] = (last().toInt() xor 1).toByte() } },
                    { bytes -> bytes.apply { java.nio.ByteBuffer.wrap(this).putInt(41, 17) } },
                    { bytes -> bytes.apply { java.nio.ByteBuffer.wrap(this).putInt(45, 321) } })
                for (corrupt in roleCorruptions) {
                    DocumentPreviews.write(folder, file, source, emptyList(), shadow = shadow, fontDependency = PreviewFontDependency.NONE)
                    val metadata = DocumentPreviews.regionsFile(file)
                    metadata.writeBytes(corrupt(metadata.readBytes()))
                    assertNull("Missing, changed or misaligned roles cannot become a role-free hit", DocumentPreviews.readCached(file))
                    assertFalse(file.exists()); assertFalse(metadata.exists())
                }
            } finally { shadow.recycle() }
        } finally { source.recycle(); folder.deleteRecursively() }
    }

}
