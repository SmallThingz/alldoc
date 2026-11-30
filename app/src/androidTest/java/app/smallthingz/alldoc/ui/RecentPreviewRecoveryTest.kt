package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.state.DocumentMetadata
import app.smallthingz.alldoc.state.DocumentState
import app.smallthingz.alldoc.state.StoredDocument
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Own worker and cache only; no Activity, provider, history, or global settings. */
@RunWith(AndroidJUnit4::class)
class RecentPreviewRecoveryTest {
    private data class Result(val hash: String, val image: Bitmap, val revision: Long)
    private fun document() = StoredDocument("1".padStart(64, '0'),
        DocumentMetadata("Saved.txt", "text/plain", 8, "content://preview/saved"), DocumentState(), 1)
    private fun key(document: StoredDocument) = DocumentPreviews.key(document.hash, document.metadata.mimeType)
    private fun folder() = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
        "recent-recovery-${UUID.randomUUID()}")
    private fun original() = Bitmap.createBitmap(12, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
    private fun drain(worker: ExecutorService) { worker.submit {}.get(5, TimeUnit.SECONDS) }
    private fun cleanup(cache: DocumentPreviews, worker: ExecutorService, images: Collection<Bitmap>, folder: File) {
        cache.close()
        worker.shutdownNow()
        try { assertTrue("Owned preview worker did not finish", worker.awaitTermination(5, TimeUnit.SECONDS)) }
        finally { images.forEach { if (!it.isRecycled) it.recycle() }; folder.deleteRecursively() }
    }

    @Test fun visibleWindowBeyondSixRecoversEveryVisibleCover() {
        val folder = folder()
        val worker = Executors.newSingleThreadExecutor()
        val images = ConcurrentLinkedQueue<Bitmap>()
        val recovered = ConcurrentLinkedQueue<String>()
        val ready = LinkedBlockingQueue<Result>()
        val documents = (1..8).map { index -> document().copy(hash = index.toString(16).padStart(64, '0')) }
        val cache = DocumentPreviews({ folder }, executor = worker, recover = { saved, signal ->
            signal.throwIfCanceled()
            recovered.add(saved.hash)
            DocumentPreviews.Companion.Cached(original(), emptyList(), fontDependency = PreviewFontDependency.NONE)
        }) { hash, image, revision -> images.add(image); ready.add(Result(hash, image, revision)) }
        try {
            cache.setVisible(documents)
            drain(worker)
            assertEquals("A larger viewport must not lose covers after the sixth row",
                documents.map { it.hash }.toSet(), recovered.toSet())
            assertEquals(documents.map(::key).toSet(), ready.map { it.hash }.toSet())
            cache.setVisible(documents.takeLast(2))
            drain(worker)
            assertEquals("Already cached visible covers must not reopen sources", 8, recovered.size)
        } finally { cleanup(cache, worker, images, folder) }
    }

    @Test fun coldRecoveryStoresOriginalAndNewOwnerUsesDiskWithoutReopening() {
        val folder = folder()
        val worker = Executors.newSingleThreadExecutor()
        val images = ConcurrentLinkedQueue<Bitmap>()
        val ready = LinkedBlockingQueue<Result>()
        val recoveries = AtomicInteger()
        val document = document()
        fun owner() = DocumentPreviews({ folder }, executor = worker, recover = { saved, signal ->
            check(Looper.myLooper() != Looper.getMainLooper())
            signal.throwIfCanceled()
            assertEquals(document, saved)
            recoveries.incrementAndGet()
            DocumentPreviews.Companion.Cached(original(), emptyList(), fontDependency = PreviewFontDependency.NONE)
        }) { hash, image, revision -> images.add(image); ready.add(Result(hash, image, revision)) }
        var cache = owner()
        try {
            cache.setAppearance(ThemeSettings(ReadingMode.INVERT))
            cache.setVisible(listOf(document))
            cache.request(key(document))
            drain(worker)
            val first = requireNotNull(ready.poll()) { "Cold visible document did not recover a cover" }
            assertEquals(key(document), first.hash)
            assertTrue(cache.isCurrent(first.revision))
            assertEquals(Color.BLACK, first.image.getPixel(0, 0))
            assertEquals(1, recoveries.get())
            val file = File(folder, "${key(document)}.png")
            val stored = requireNotNull(DocumentPreviews.readCached(file))
            try {
                assertEquals(Color.WHITE, stored.image.getPixel(0, 0))
                assertEquals(emptyList<app.smallthingz.alldoc.theme.RasterRegion>(), stored.regions)
            } finally { stored.image.recycle() }
            val encoded = file.readBytes()
            cache.close()
            ready.clear()
            cache = owner() // No shared memory cache: this owner must read the persisted original.
            cache.setVisible(listOf(document))
            cache.request(key(document))
            drain(worker)
            val reopened = requireNotNull(ready.poll()) { "New owner did not reuse the disk cover" }
            assertEquals(Color.WHITE, reopened.image.getPixel(0, 0))
            assertEquals("Warm cache must not reopen document bytes", 1, recoveries.get())
            assertArrayEquals("Themed publication must leave the original PNG unchanged", encoded, file.readBytes())
        } finally { cleanup(cache, worker, images, folder) }
    }

    @Test fun hidingRecentsCancelsRecoveryWithoutStaleOutputAndRevisitRetries() {
        val folder = folder()
        val worker = Executors.newSingleThreadExecutor()
        val images = ConcurrentLinkedQueue<Bitmap>()
        val ready = LinkedBlockingQueue<Result>()
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val cancelledImage = AtomicReference<Bitmap>()
        val cancelledShadow = AtomicReference<Bitmap>()
        val release = CountDownLatch(1)
        val recoveries = AtomicInteger()
        val document = document()
        val cache = DocumentPreviews({ folder }, executor = worker, recover = { _, signal ->
            check(Looper.myLooper() != Looper.getMainLooper())
            if (recoveries.incrementAndGet() == 1) {
                signal.setOnCancelListener { cancelled.countDown() }
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                // Simulate a provider returning after cancellation: the owner must reject its result.
            }
            val image = original()
            val rgba = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.argb(32, 0, 0, 0)) }
            val shadow = rgba.extractAlpha().also { rgba.recycle() }
            if (signal.isCanceled) { cancelledImage.set(image); cancelledShadow.set(shadow) }
            DocumentPreviews.Companion.Cached(image, emptyList(), shadow, fontDependency = PreviewFontDependency.NONE)
        }) { hash, image, revision -> images.add(image); ready.add(Result(hash, image, revision)) }
        try {
            cache.setVisible(listOf(document))
            cache.request(key(document))
            assertTrue("Visible cache miss did not start recovery", entered.await(5, TimeUnit.SECONDS))
            cache.setVisible(emptyList())
            assertTrue("Hiding Recents did not cancel its source", cancelled.await(5, TimeUnit.SECONDS))
            release.countDown()
            drain(worker)
            assertTrue("A hidden recovery published a stale cover", ready.isEmpty())
            assertTrue("Cancelled recovery leaked its unpublished bitmap", requireNotNull(cancelledImage.get()).isRecycled)
            assertTrue("Cancelled recovery leaked its unpublished role", requireNotNull(cancelledShadow.get()).isRecycled)
            val file = File(folder, "${key(document)}.png")
            assertFalse("A cancelled recovery wrote its original PNG", file.exists())
            assertFalse("A cancelled recovery wrote raster metadata", DocumentPreviews.regionsFile(file).exists())
            assertEquals(1, recoveries.get())
            cache.setVisible(listOf(document))
            cache.request(key(document))
            drain(worker)
            val retry = requireNotNull(ready.poll()) { "Returning to Recents did not retry the cancelled miss" }
            assertEquals(key(document), retry.hash)
            assertTrue(cache.isCurrent(retry.revision))
            assertEquals(2, recoveries.get())
            assertTrue(file.isFile)
        } finally {
            release.countDown()
            cleanup(cache, worker, images, folder)
        }
    }
    @Test fun sameBytesRawAndRichCoversUseSeparateDiskAndMemoryIdentities() {
        val folder = folder()
        val tasks = java.util.ArrayDeque<Runnable>()
        val images = mutableListOf<Bitmap>()
        val ready = mutableListOf<Result>()
        val raw = document()
        val rich = raw.copy(metadata = raw.metadata.copy(title = "Saved.md", mimeType = "text/markdown"))
        val source = original()
        val cache = DocumentPreviews({ folder }, executor = java.util.concurrent.Executor(tasks::addLast)) {
            key, image, revision -> images += image; ready += Result(key, image, revision)
        }
        try {
            source.eraseColor(Color.RED)
            cache.savePage(key(rich), source, Color.WHITE, fontDependency = PreviewFontDependency.NONE)
            tasks.removeFirst().run()
            source.eraseColor(Color.BLUE)
            cache.savePage(key(raw), source, Color.WHITE, fontDependency = PreviewFontDependency.NONE)
            tasks.removeFirst().run()
            assertEquals(listOf(key(rich), key(raw)), ready.map { it.hash })
            assertEquals(Color.RED, ready[0].image.getPixel(0, 0))
            assertEquals(Color.BLUE, ready[1].image.getPixel(0, 0))
            assertTrue(File(folder, "${key(rich)}.png").isFile)
            assertTrue(File(folder, "${key(raw)}.png").isFile)
            for (document in listOf(rich, raw, rich)) {
                cache.setVisible(listOf(document))
                cache.request(key(document))
                tasks.removeFirst().run()
                assertEquals(key(document), ready.last().hash)
                assertEquals(if (document === raw) Color.BLUE else Color.RED, ready.last().image.getPixel(0, 0))
            }
            cache.clear(); tasks.removeFirst().run()
            assertTrue("Clear must remove both interpretation variants", folder.listFiles().orEmpty().isEmpty())
        } finally {
            cache.close(); source.recycle(); images.forEach { it.recycle() }; folder.deleteRecursively()
        }
    }

    @Test fun scrollingDefersColdCoversButKeepsWarmCoverAndPersistsNativeSave() {
        val folder = folder()
        val tasks = java.util.ArrayDeque<Runnable>()
        val memory = PreviewMemory(1L shl 20)
        val published = mutableListOf<Result>()
        val recovered = mutableListOf<String>()
        val documents = (1..6).map { index -> document().copy(hash = index.toString().padStart(64, '0')) }
        val (warm, first, passing, settled, visibleSave) = documents
        val offscreenSave = documents.last()
        val saveImage = original()
        var diskAccesses = 0
        val cache = DocumentPreviews({ diskAccesses++; folder }, executor = java.util.concurrent.Executor(tasks::addLast),
            memory = memory, recover = { document, signal ->
                signal.throwIfCanceled()
                recovered += document.hash
                DocumentPreviews.Companion.Cached(original(), emptyList(), fontDependency = PreviewFontDependency.NONE)
            }) { key, image, revision -> published += Result(key, image, revision) }
        fun show(document: StoredDocument, companion: StoredDocument = document) {
            val viewport = listOf(warm, document, companion).distinct()
            cache.setVisible(viewport, viewport.map { it.hash }.toSet())
            cache.request(key(document)) // The Home route issues explicit requests as well as a viewport.
        }
        try {
            show(warm)
            tasks.removeFirst().run()
            val warmCover = published.single().image
            assertSame(warmCover, cache.cached(key(warm)))
            val initialDiskAccesses = diskAccesses

            // A current card can be painted before it has a stored history row.
            cache.setVisible(listOf(warm), setOf(warm.hash, first.hash))
            cache.request(key(first))
            cache.setScrolling(true)
            show(passing)
            show(settled, visibleSave)
            tasks.pollFirst()?.run()
            assertTrue("The moving window must not reschedule cold work", tasks.isEmpty())
            assertEquals(initialDiskAccesses, diskAccesses)
            assertEquals(listOf(warm.hash), recovered)
            assertEquals(listOf(key(warm)), published.map { it.hash })
            assertSame(warmCover, cache.cached(key(warm)))
            assertFalse(warmCover.isRecycled)

            for ((saved, color) in listOf(visibleSave to Color.RED, offscreenSave to Color.BLUE)) {
                saveImage.eraseColor(color)
                cache.savePage(key(saved), saveImage, Color.WHITE, fontDependency = PreviewFontDependency.NONE)
                tasks.removeFirst().run()
                val persisted = requireNotNull(DocumentPreviews.readCached(File(folder, "${key(saved)}.png")))
                try { assertEquals(color, persisted.image.getPixel(0, 0)) }
                finally { persisted.image.recycle() }
            }
            assertTrue(tasks.isEmpty())
            assertEquals(listOf(warm.hash), recovered)
            assertEquals(listOf(key(warm)), published.map { it.hash })

            val beforeIdle = diskAccesses
            cache.setScrolling(false)
            tasks.removeFirst().run()
            assertTrue(tasks.isEmpty())
            assertEquals("Idle only reads the final cold and saved visible covers", beforeIdle + 2, diskAccesses)
            assertEquals(listOf(warm.hash, settled.hash), recovered)
            val afterMotion = published.drop(1)
            assertEquals(2, afterMotion.size)
            assertEquals(setOf(key(settled), key(visibleSave)), afterMotion.map { it.hash }.toSet())
            assertEquals(Color.RED, afterMotion.single { it.hash == key(visibleSave) }.image.getPixel(0, 0))
            assertSame(warmCover, cache.cached(key(warm)))
        } finally {
            cache.close(); saveImage.recycle(); published.forEach { it.image.recycle() }; folder.deleteRecursively()
        }
    }

    @Test fun stillVisibleColdRecoveryInterruptedByScrollingRetriesAtIdle() {
        val folder = folder()
        val tasks = java.util.ArrayDeque<Runnable>()
        val document = document()
        val published = mutableListOf<Result>()
        var attempts = 0
        var cancelledImage: Bitmap? = null
        var cancelledSignal: android.os.CancellationSignal? = null
        lateinit var cache: DocumentPreviews
        cache = DocumentPreviews({ folder }, executor = java.util.concurrent.Executor(tasks::addLast), recover = { _, signal ->
            val image = original()
            if (++attempts == 1) {
                cancelledImage = image
                cancelledSignal = signal
                cache.setScrolling(true)
                // Simulate a decoder returning its bitmap despite cancellation.
            }
            DocumentPreviews.Companion.Cached(image, emptyList(), fontDependency = PreviewFontDependency.NONE)
        }) { key, image, revision -> published += Result(key, image, revision) }
        try {
            cache.setVisible(listOf(document))
            tasks.removeFirst().run()
            assertEquals(1, attempts)
            assertTrue(requireNotNull(cancelledSignal).isCanceled)
            assertTrue(requireNotNull(cancelledImage).isRecycled)
            assertTrue(published.isEmpty())
            assertFalse(File(folder, "${key(document)}.png").exists())
            assertTrue(tasks.isEmpty())

            // No second viewport or explicit request should be needed for the same visible row.
            cache.setScrolling(false)
            tasks.removeFirst().run()
            assertEquals(2, attempts)
            assertEquals(key(document), published.single().hash)
            assertTrue(File(folder, "${key(document)}.png").isFile)
            assertTrue(tasks.isEmpty())
        } finally {
            cache.close(); published.forEach { it.image.recycle() }; folder.deleteRecursively()
        }
    }

    @Test fun stillPaintedCurrentCardKeepsExplicitDiskDemandWhenHistoryRowDisappears() {
        val folder = folder().apply { mkdirs() }
        val tasks = java.util.ArrayDeque<Runnable>()
        val document = document()
        val key = key(document)
        val source = original().apply { eraseColor(Color.GREEN) }
        val published = mutableListOf<Result>()
        var recoveries = 0
        val cache = DocumentPreviews({ folder }, executor = java.util.concurrent.Executor(tasks::addLast), recover = { _, _ ->
            recoveries++
            null
        }) { hash, image, revision -> published += Result(hash, image, revision) }
        try {
            DocumentPreviews.write(folder, File(folder, "$key.png"), source, emptyList(), fontDependency = PreviewFontDependency.NONE)
            cache.setScrolling(true)
            cache.setVisible(listOf(document), setOf(document.hash))
            cache.request(key)
            cache.setVisible(emptyList(), setOf(document.hash))
            assertTrue(tasks.isEmpty())
            assertTrue(published.isEmpty())

            // Home only requests newly painted hashes, so no explicit request follows this rebind.
            cache.setScrolling(false)
            tasks.removeFirst().run()
            assertEquals(0, recoveries)
            assertEquals(key, published.single().hash)
            assertEquals(Color.GREEN, published.single().image.getPixel(0, 0))
            assertTrue(tasks.isEmpty())
        } finally {
            cache.close(); source.recycle(); published.forEach { it.image.recycle() }; folder.deleteRecursively()
        }
    }

    @Test fun changingModeCancelsOldRecoveryAndPublishesOnlyNewInterpretation() {
        val folder = folder()
        val worker = Executors.newSingleThreadExecutor()
        val images = ConcurrentLinkedQueue<Bitmap>()
        val ready = LinkedBlockingQueue<Result>()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val raw = document()
        val rich = raw.copy(metadata = raw.metadata.copy(mimeType = "text/markdown"))
        val cache = DocumentPreviews({ folder }, executor = worker, recover = { saved, _ ->
            if (saved.metadata.mimeType != "text/plain") {
                entered.countDown(); check(release.await(5, TimeUnit.SECONDS))
            }
            DocumentPreviews.Companion.Cached(original().apply {
                eraseColor(if (saved.metadata.mimeType == "text/plain") Color.BLUE else Color.RED)
            }, emptyList(), fontDependency = PreviewFontDependency.NONE)
        }) { key, image, revision -> images.add(image); ready.add(Result(key, image, revision)) }
        try {
            cache.setVisible(listOf(rich))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            cache.setVisible(listOf(raw))
            release.countDown(); drain(worker)
            assertEquals(listOf(key(raw)), ready.map { it.hash })
            assertEquals(Color.BLUE, ready.single().image.getPixel(0, 0))
            assertFalse(File(folder, "${key(rich)}.png").exists())
        } finally {
            release.countDown(); cleanup(cache, worker, images, folder)
        }
    }

    @Test fun cancelledRecoveryCommitPreservesPriorCoverAndRemovesPartialOutput() {
        val folder = folder().apply { mkdirs() }
        val image = original()
        val file = File(folder, "${document().hash}.png")
        try {
            // The guard runs after actual PNG encoding, before the owned temporary file is renamed.
            assertThrows(IllegalStateException::class.java) {
                DocumentPreviews.write(folder, file, image, emptyList(), valid = { false }, fontDependency = PreviewFontDependency.NONE)
            }
            assertTrue(folder.listFiles().orEmpty().isEmpty())
            var checks = 0
            assertThrows(IllegalStateException::class.java) {
                DocumentPreviews.write(folder, file, image, emptyList(), valid = { ++checks == 1 }, fontDependency = PreviewFontDependency.NONE)
            }
            assertEquals("Cancellation must also be checked after both renames", 2, checks)
            assertTrue("Cancelled commit left PNG, metadata or temporary files", folder.listFiles().orEmpty().isEmpty())
            DocumentPreviews.write(folder, file, image, emptyList(), fontDependency = PreviewFontDependency.NONE)
            val originalBytes = file.readBytes()
            val originalRegions = DocumentPreviews.regionsFile(file).readBytes()
            image.eraseColor(Color.RED)
            DocumentPreviews.write(folder, file, image, emptyList(), valid = { true }, fontDependency = PreviewFontDependency.NONE)
            assertThrows(IllegalStateException::class.java) {
                DocumentPreviews.write(folder, file, image, emptyList(), valid = { false }, fontDependency = PreviewFontDependency.NONE)
            }
            assertArrayEquals("Recovery must not replace or delete a previously restored cover", originalBytes, file.readBytes())
            assertArrayEquals(originalRegions, DocumentPreviews.regionsFile(file).readBytes())
            assertEquals(2, folder.listFiles().orEmpty().size)
        } finally { image.recycle(); folder.deleteRecursively() }
    }
}
