package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.os.CancellationSignal
import android.os.OperationCanceledException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.sources.LibrarySourceChangedException
import app.smallthingz.alldoc.sources.LibrarySourceMissingException
import app.smallthingz.alldoc.state.LibraryDocument
import app.smallthingz.alldoc.theme.BitmapTheme
import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ThemeSettings
import app.smallthingz.alldoc.engine.DiagramFontPlan
import app.smallthingz.alldoc.engine.DiagramFontPolicy
import app.smallthingz.alldoc.engine.DiagramFontOrigin
import app.smallthingz.alldoc.fonts.DocumentFontStore
import app.smallthingz.alldoc.fonts.DocumentFontInspector
import app.smallthingz.alldoc.fonts.DocumentFontFormat
import app.smallthingz.alldoc.fonts.FontFaceMetadata
import app.smallthingz.alldoc.fonts.InspectedDocumentFont
import java.io.File
import java.io.IOException
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LibraryPreviewsTest {
    private class Queue : Executor {
        val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks.addLast(command) }
        fun drain() { var count = 0; while (tasks.isNotEmpty()) { check(count++ < 20); tasks.removeFirst().run() } }
    }
    private fun hash(id: Long) = id.toString(16).padStart(64, '0')
    private fun document(id: Long, revision: Long = 1) = LibraryDocument(id, null, "$id.pdf", "application/pdf", 8, "content://preview/$id", 1, revision)
    private fun image() = Bitmap.createBitmap(24, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
    private fun directory() = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "library-preview-${UUID.randomUUID()}")

    @Test fun cachedFontProvenanceIsRequiredBeforeImageReuseAndBoundToItsPixels() {
        val folder = directory().apply { mkdirs() }
        val file = File(folder, "${hash(1)}.png")
        val source = image()
        val first = PreviewFontDependency(hash(11)); val second = PreviewFontDependency(hash(12))
        try {
            DocumentPreviews.write(folder, file, source) // Deliberately unresolved, not verified NONE.
            assertNull(DocumentPreviews.readCached(file, acceptsFonts = { it != null }))
            assertTrue(file.isFile)
            DocumentPreviews.write(folder, file, source, fontDependency = PreviewFontDependency.NONE)
            requireNotNull(DocumentPreviews.readCached(file, acceptsFonts = { it?.matches(null) == true })).useCover {
                assertEquals(PreviewFontDependency.NONE, it.fontDependency)
                assertEquals(Color.MAGENTA, it.image.getPixel(0, 0))
            }
            DocumentPreviews.write(folder, file, source, fontDependency = first)
            assertNull(DocumentPreviews.readCached(file, acceptsFonts = { it?.matches(second.diagramFingerprint) == true }))
            assertTrue("A different environment is a miss, not corrupt data", file.isFile)
            requireNotNull(DocumentPreviews.readCached(file, acceptsFonts = { it == first })).useCover {
                assertEquals(first, it.fontDependency)
            }
            val metadata = DocumentPreviews.regionsFile(file)
            val bytes = metadata.readBytes()
            second.diagramFingerprint!!.hexToByteArray().copyInto(bytes, 41)
            metadata.writeBytes(bytes)
            var admissions = 0
            assertNull("Changing only the fingerprint cannot relabel existing pixels",
                DocumentPreviews.readCached(file, acceptsFonts = { admissions++; it == second }))
            assertEquals("Unverified metadata must not request an environment", 0, admissions)
            assertFalse(file.exists())
        } finally { source.recycle(); folder.deleteRecursively() }
    }

    private inline fun DocumentPreviews.Companion.Cached.useCover(action: (DocumentPreviews.Companion.Cached) -> Unit) {
        try { action(this) } finally { recycle() }
    }

    private fun environmentPlans(root: File, cleanup: Executor = Executor { it.run() }): Pair<DiagramFontPlan, DiagramFontPlan> {
        val bytes = "owned preview font body".toByteArray()
        val store = DocumentFontStore(File(root, "fonts"), DocumentFontInspector { file, check ->
            check(); require(file.readBytes().contentEquals(bytes))
            InspectedDocumentFont(DocumentFontFormat.TTF, listOf(FontFaceMetadata("Preview Sans", "Regular", 400, false, 0)))
        }, cleanup)
        store.install(bytes.inputStream(), app.smallthingz.alldoc.fonts.DocumentFontOrigin(
            "import:preview-environment", "Preview environment", "", "", true), 1024, check = {})
        return store.acquire {}.use { snapshot ->
            val origins = snapshot.faces.associate { it.sha256 to setOf(DiagramFontOrigin.MANAGED) }
            val first = DiagramFontPlan.capture(snapshot, DiagramFontPolicy(listOf("Preview Sans")), origins)
            try {
                first to DiagramFontPlan.capture(snapshot,
                    DiagramFontPolicy(listOf("Preview Sans"), mapOf("Requested Family" to listOf("Preview Sans"))), origins)
            } catch (failure: Throwable) { first.close(); throw failure }
        }
    }

    @Test fun diagramDiskAndWarmHitsWaitForTheExactPlanWhileVerifiedPdfNeedsNone() {
        val root = directory().apply { mkdirs() }; val folder = File(root, "covers")
        val queue = Queue(); val memory = PreviewMemory(1L shl 20)
        val (first, second) = environmentPlans(root)
        val dependent = document(1).copy(hash = hash(1)); val independent = document(2).copy(hash = hash(2))
        val published = mutableListOf<Bitmap>(); var loads = 0; var needed = 0
        fun controller(): LibraryPreviews = LibraryPreviews({ folder }, { _, _, _ -> error("Environment loader expected") },
            queue, memory = memory,
            loadWithEnvironment = { doc, signal, fonts, plan ->
                signal.throwIfCanceled(); loads++
                assertEquals(first.managedGeneration, fonts)
                val dependency = if (doc.id == 1L) PreviewFontDependency(requireNotNull(plan).fingerprint) else PreviewFontDependency.NONE
                val bitmap = image().apply { if (dependency.diagramFingerprint == second.fingerprint) eraseColor(Color.BLUE) }
                LibraryPreviews.Preview(requireNotNull(doc.hash), bitmap, doc.mimeType,
                    fontGeneration = fonts, fontDependency = dependency)
            }, onDiagramEnvironmentNeeded = { needed++ }) { _, bitmap, _ -> published += bitmap }
        val writer = controller()
        var reader: LibraryPreviews? = null
        try {
            assertEquals(first.managedGeneration, second.managedGeneration)
            assertNotEquals(first.fingerprint, second.fingerprint)
            for (wrongGeneration in listOf(null, hash(999))) {
                val rejected = runCatching { LibraryPreviews.render(
                    InstrumentationRegistry.getInstrumentation().targetContext, dependent, CancellationSignal(),
                    fontGeneration = wrongGeneration, preparedDiagramFonts = first,
                    acquireFonts = { error("A mismatched plan must reject before source/font admission") }) }
                assertTrue(rejected.exceptionOrNull() is IllegalArgumentException)
            }
            writer.setFontEnvironment(first.managedGeneration, first)
            writer.setVisible(listOf(dependent, independent)); queue.drain()
            assertEquals(2, loads); writer.close(); queue.drain()
            reader = controller()
            reader.setFontGeneration(first.managedGeneration)
            assertNull(reader.cached(dependent))
            assertNotNull("Verified non-diagram warm pixels need no system plan", reader.cached(independent))
            reader.setVisible(listOf(dependent, independent)); queue.drain()
            assertEquals(1, needed); assertEquals(2, loads)
            assertNull(reader.cached(dependent))
            reader.setFontEnvironment(first.managedGeneration, first); queue.drain()
            assertEquals("Same plan reuses its cover without reopening", 2, loads)
            assertEquals(Color.MAGENTA, requireNotNull(reader.cached(dependent)).getPixel(0, 0))
            reader.setFontEnvironment(second.managedGeneration, second); queue.drain()
            assertEquals("Only the dependent cover is rerendered", 3, loads)
            assertEquals(Color.BLUE, requireNotNull(reader.cached(dependent)).getPixel(0, 0))
            assertEquals(1, needed)
        } finally {
            writer.close(); reader?.close(); queue.drain()
            first.close(); second.close(); published.distinct().forEach(Bitmap::recycle); root.deleteRecursively()
        }
    }

    @Test fun failedEnvironmentWaitsForANewAdmissionInsteadOfReplayingTheSameVisibleWindow() {
        val root = directory().apply { mkdirs() }; val folder = File(root, "covers")
        val queue = Queue(); val memory = PreviewMemory(1L shl 20); val (first, second) = environmentPlans(root)
        val dependent = document(1).copy(hash = hash(1)); val independent = document(2).copy(hash = hash(2))
        val otherDependent = document(3).copy(hash = hash(3))
        val published = mutableListOf<Bitmap>(); var needs = 0
        val seed = LibraryPreviews({ folder }, { input, _, fonts ->
            LibraryPreviews.Preview(requireNotNull(input.hash), image(), input.mimeType, fontGeneration = fonts,
                fontDependency = if (input.id != 2L) PreviewFontDependency(first.fingerprint) else PreviewFontDependency.NONE)
        }, queue) { _, bitmap, _ -> published += bitmap }
        lateinit var cache: LibraryPreviews
        cache = LibraryPreviews({ folder }, { _, _, _ -> error("Verified disk covers should not reopen") }, queue, memory = memory,
            onDiagramEnvironmentNeeded = {
                needs++
                if (needs == 1) throw IllegalStateException("Owned callback failed before accepting preparation")
                // Later attempts complete failure before the requesting drain has returned.
                cache.fontEnvironmentPreparationFailed(first.managedGeneration)
            }) { _, bitmap, _ -> published += bitmap }
        try {
            seed.setFontEnvironment(first.managedGeneration, first)
            seed.setVisible(listOf(dependent, otherDependent, independent)); queue.drain(); seed.close(); queue.drain()
            cache.setFontGeneration(first.managedGeneration)
            cache.setVisible(listOf(dependent, otherDependent)); queue.drain()
            assertEquals(1, needs); assertTrue(queue.tasks.isEmpty())
            repeat(3) { cache.setVisible(listOf(dependent, otherDependent)); cache.setScrolling(false) }
            assertTrue("Unchanged binds and an already-idle callback cannot loop", queue.tasks.isEmpty())
            assertEquals(1, needs)
            cache.setScrolling(true); cache.setScrolling(false); queue.drain()
            assertEquals("One new idle admission retries once", 2, needs)
            assertTrue(queue.tasks.isEmpty())
            cache.setVisible(listOf(dependent, otherDependent, independent)); queue.drain()
            assertEquals("A genuinely changed viewport may retry once", 3, needs)
            assertTrue(queue.tasks.isEmpty())
            cache.setFontEnvironment(first.managedGeneration, first); queue.drain()
            assertEquals(3, needs)
            assertEquals(Color.MAGENTA, requireNotNull(cache.cached(dependent)).getPixel(0, 0))
            assertNotNull(cache.cached(otherDependent))
            cache.fontEnvironmentPreparationFailed(first.managedGeneration)
            cache.fontEnvironmentPreparationFailed(hash(999))
            cache.setScrolling(true); cache.setScrolling(false); queue.drain()
            assertEquals("Late failures cannot invalidate an admitted environment", 3, needs)
            assertEquals(Color.MAGENTA, requireNotNull(cache.cached(dependent)).getPixel(0, 0))
            assertNotNull(cache.cached(otherDependent))
        } finally {
            seed.close(); cache.close(); queue.drain(); first.close(); second.close()
            published.distinct().forEach(Bitmap::recycle); root.deleteRecursively()
        }
    }

    @Test fun rejectedQueueAndThrowingPlanRetirementDoNotLoseOwnershipOrStrandLaterCovers() {
        val root = directory().apply { mkdirs() }; val queue = Queue()
        var rejectCleanup = false; var cleanupFailures = 0
        val (first, second) = environmentPlans(root, Executor { command ->
            if (rejectCleanup) { cleanupFailures++; throw java.util.concurrent.RejectedExecutionException("Owned cleanup rejection") }
            command.run()
        })
        val generation = first.managedGeneration
        var rejectQueue = false; var loads = 0; val published = mutableListOf<Bitmap>()
        val executor = Executor { command ->
            if (rejectQueue) { rejectQueue = false; throw java.util.concurrent.RejectedExecutionException("Owned queue rejection") }
            queue.execute(command)
        }
        val cache = LibraryPreviews({ File(root, "covers") }, { input, _, fonts ->
            loads++
            LibraryPreviews.Preview(hash(input.id), image(), input.mimeType,
                fontGeneration = fonts, fontDependency = PreviewFontDependency.NONE)
        }, executor) { _, bitmap, _ -> published += bitmap }
        try {
            cache.setFontEnvironment(generation, first)
            first.close(); second.close() // The queued controller retirement is now the only loan.
            rejectCleanup = true; rejectQueue = true
            assertTrue(runCatching { cache.setFontEnvironment(generation, null) }.exceptionOrNull() is
                java.util.concurrent.RejectedExecutionException)
            assertEquals(0, cleanupFailures)
            cache.setVisible(listOf(document(1))); queue.drain()
            assertEquals("Rejected scheduling retained the plan for worker retirement", 1, cleanupFailures)
            assertEquals(1, loads); assertEquals(1, published.size); assertTrue(queue.tasks.isEmpty())
            cache.setVisible(listOf(document(2))); queue.drain()
            assertEquals("A close failure cannot strand the existing serial worker", 2, loads)
        } finally {
            cache.close(); queue.drain(); first.close(); second.close()
            published.forEach(Bitmap::recycle); root.deleteRecursively()
        }
    }

    @Test fun recentSavesRequireActualProvenanceAndOldSessionPixelsCannotPublishAsLatest() {
        val root = directory().apply { mkdirs() }; val folder = File(root, "recent")
        val queue = Queue(); val memory = PreviewMemory(1L shl 20)
        val (first, second) = environmentPlans(root); val source = image()
        val published = mutableListOf<Bitmap>()
        val cache = DocumentPreviews({ folder }, queue, memory = memory) { _, bitmap, _ -> published += bitmap }
        val key = DocumentPreviews.key(hash(1), "application/pdf", first.managedGeneration)
        try {
            cache.setFontEnvironment(first.managedGeneration, first)
            cache.savePage(key, source, Color.TRANSPARENT) // Explicitly unresolved.
            queue.drain(); assertTrue(published.isEmpty()); assertFalse(File(folder, "$key.png").exists())
            cache.savePage(key, source, Color.TRANSPARENT, fontDependency = PreviewFontDependency(first.fingerprint))
            queue.drain(); assertEquals(1, published.size)
            cache.setFontEnvironment(second.managedGeneration, second); cache.request(key); queue.drain()
            assertEquals("The old disk/warm entry cannot answer the new environment", 1, published.size)
            assertNull(cache.cached(key))
            cache.savePage(key, source, Color.TRANSPARENT, fontDependency = PreviewFontDependency(first.fingerprint))
            queue.drain(); assertEquals("An accepted old reader may save, but cannot relabel publication", 1, published.size)
            source.eraseColor(Color.BLUE)
            cache.savePage(key, source, Color.TRANSPARENT, fontDependency = PreviewFontDependency(second.fingerprint))
            queue.drain(); assertEquals(2, published.size)
            assertEquals(Color.BLUE, requireNotNull(cache.cached(key)).getPixel(0, 0))
            requireNotNull(DocumentPreviews.readCached(File(folder, "$key.png"))).useCover {
                assertEquals(second.fingerprint, it.fontDependency?.diagramFingerprint)
            }
        } finally {
            cache.close(); queue.drain(); first.close(); second.close(); source.recycle()
            published.distinct().forEach(Bitmap::recycle); root.deleteRecursively()
        }
    }

    @Test fun retiredEnvironmentCannotPublishOrPersistAnOldPlanResult() {
        val root = directory().apply { mkdirs() }; val folder = File(root, "covers")
        val queue = Queue(); val memory = PreviewMemory(1L shl 20)
        val (first, second) = environmentPlans(root)
        val doc = document(1).copy(hash = hash(1)); val published = mutableListOf<Bitmap>()
        val sources = mutableListOf<Bitmap>(); var loads = 0
        lateinit var cache: LibraryPreviews
        cache = LibraryPreviews({ folder }, { _, _, _ -> error("Environment loader expected") }, queue, memory = memory,
            loadWithEnvironment = { input, signal, fonts, plan ->
                val fingerprint = requireNotNull(plan).fingerprint
                val bitmap = image().also(sources::add)
                if (++loads == 1) {
                    assertEquals(first.fingerprint, fingerprint)
                    cache.setFontEnvironment(second.managedGeneration, second)
                    assertTrue(signal.isCanceled)
                    assertTrue("The worker still owns its old captured loan", plan.faces.single().file.isFile)
                } else bitmap.eraseColor(Color.BLUE)
                LibraryPreviews.Preview(requireNotNull(input.hash), bitmap, input.mimeType,
                    fontGeneration = fonts, fontDependency = PreviewFontDependency(fingerprint))
            }) { _, bitmap, _ -> published += bitmap }
        try {
            cache.setFontEnvironment(first.managedGeneration, first)
            cache.setVisible(listOf(doc)); queue.drain()
            assertEquals(2, loads); assertEquals(1, published.size)
            assertEquals(Color.BLUE, published.single().getPixel(0, 0)); assertTrue(sources.all { it.isRecycled })
            val file = folder.listFiles()!!.single { it.extension == "png" }
            requireNotNull(DocumentPreviews.readCached(file)).useCover {
                assertEquals(second.fingerprint, it.fontDependency?.diagramFingerprint)
                assertEquals(Color.BLUE, it.image.getPixel(0, 0))
            }
        } finally {
            cache.close(); queue.drain(); first.close(); second.close()
            published.forEach(Bitmap::recycle); root.deleteRecursively()
        }
    }

    @Test fun allFortyVisibleCoversLoadSeriallyAndAnUnchangedWindowDoesNotReload() {
        val folder = directory(); val queue = Queue()
        val loaded = mutableListOf<Long>(); val sources = mutableListOf<Bitmap>(); val published = linkedMapOf<Long, Bitmap>()
        val cache = LibraryPreviews({ folder }, { document, signal ->
            assertFalse(signal.isCanceled); loaded += document.id
            LibraryPreviews.Preview(hash(document.id), image().also(sources::add), document.mimeType, fontDependency = PreviewFontDependency.NONE)
        }, queue) { document, bitmap, _ ->
            assertEquals(hash(document.id), document.hash); published[document.id] = bitmap
        }
        try {
            val documents = (1L..40L).map(::document)
            cache.setVisible(documents)
            assertEquals("One serial drain, not one executor task per cover", 1, queue.tasks.size)
            queue.drain()
            assertEquals(documents.map { it.id }, loaded); assertEquals(40, published.size)
            assertTrue(sources.all { it.isRecycled })
            published.values.forEach { bitmap ->
                assertFalse(bitmap.isRecycled); assertTrue(bitmap.width <= 240 && bitmap.height <= 320)
                assertEquals(Color.MAGENTA, bitmap.getPixel(bitmap.width / 2, bitmap.height / 2))
            }
            cache.setVisible(documents); assertTrue(queue.tasks.isEmpty()); assertEquals(40, loaded.size)
            assertTrue(folder.listFiles().orEmpty().count { it.extension == "png" } <= 64)
        } finally { cache.close(); queue.drain(); published.values.forEach(Bitmap::recycle); folder.deleteRecursively() }
    }

    @Test fun movingViewportsDoNotAdmitColdWorkAndIdleUsesOnlyTheLatestWindow() {
        val folder = directory(); val queue = Queue(); val loaded = mutableListOf<Long>()
        val published = mutableListOf<Bitmap>()
        val cache = LibraryPreviews({ folder }, { doc, _ ->
            loaded += doc.id
            LibraryPreviews.Preview(hash(doc.id), image(), doc.mimeType, fontDependency = PreviewFontDependency.NONE)
        }, queue) { _, bitmap, _ -> published += bitmap }
        try {
            cache.setScrolling(true)
            cache.setVisible(listOf(document(1), document(2)))
            cache.setVisible(listOf(document(3), document(4)))
            assertTrue(queue.tasks.isEmpty()); assertTrue(loaded.isEmpty())
            cache.setScrolling(false)
            assertEquals(1, queue.tasks.size)
            queue.drain()
            assertEquals(listOf(3L, 4L), loaded)
            cache.setScrolling(true); cache.setVisible(listOf(document(5)))
            cache.close(); cache.setScrolling(false); queue.drain()
            assertEquals(listOf(3L, 4L), loaded)
        } finally { cache.close(); queue.drain(); published.forEach(Bitmap::recycle); folder.deleteRecursively() }
    }

    @Test fun equalViewportRetriesSchedulingAndUsesNewestDocumentOrder() {
        val folder = directory()
        val queue = Queue()
        var rejectNextTask = true
        val executor = Executor { command ->
            if (rejectNextTask) {
                rejectNextTask = false
                throw OutOfMemoryError("Owned cover scheduling refusal")
            }
            queue.execute(command)
        }
        val published = mutableListOf<Bitmap>()
        val loaded = mutableListOf<Long>()
        val first = document(1)
        val second = document(2)
        val window = linkedMapOf(first.id to first, second.id to second)
        val cache = LibraryPreviews({ folder }, { doc, _ ->
            loaded += doc.id
            LibraryPreviews.Preview(hash(doc.id), image(), doc.mimeType, fontDependency = PreviewFontDependency.NONE)
        }, executor) { _, bitmap, _ -> published += bitmap }
        try {
            cache.setVisible(window.values)
            assertTrue(queue.tasks.isEmpty())
            cache.setVisible(window.values)
            assertEquals("An unchanged request retries a refused admission", 1, queue.tasks.size)
            window.remove(first.id)
            window[first.id] = first
            cache.setVisible(window.values)
            window.clear()
            queue.drain()
            assertEquals(listOf(second.id, first.id), loaded)
            assertEquals(2, published.size)

            cache.setScrolling(true)
            rejectNextTask = true
            cache.clear()
            assertTrue(queue.tasks.isEmpty())
            cache.setScrolling(true)
            assertEquals("Motion-only updates retry a refused clear", 1, queue.tasks.size)
            queue.drain()
            assertEquals("Retrying the clear must not admit cold work", listOf(second.id, first.id), loaded)
        } finally { cache.close(); queue.drain(); published.forEach(Bitmap::recycle); folder.deleteRecursively() }
    }

    @Test fun queuedWorkWaitsForIdleAndScrollingCancelsInFlightWorkWithoutStrandingItsRetry() {
        val folder = directory(); val queue = Queue(); val sources = mutableListOf<Bitmap>()
        val published = mutableListOf<Bitmap>(); var loads = 0
        lateinit var cache: LibraryPreviews
        cache = LibraryPreviews({ folder }, { doc, signal ->
            loads++
            if (loads == 1) {
                cache.setScrolling(true)
                assertTrue(signal.isCanceled)
            }
            LibraryPreviews.Preview(hash(doc.id), image().also(sources::add), doc.mimeType, fontDependency = PreviewFontDependency.NONE)
        }, queue) { _, bitmap, _ -> published += bitmap }
        try {
            cache.setVisible(listOf(document(1)))
            cache.setScrolling(true); queue.drain()
            assertEquals(0, loads)
            cache.setScrolling(false); queue.drain()
            assertEquals(1, loads); assertTrue(published.isEmpty()); assertTrue(sources.single().isRecycled)
            cache.setScrolling(false); queue.drain()
            assertEquals(2, loads); assertEquals(1, published.size)
            assertTrue(sources.all { it.isRecycled })
        } finally { cache.close(); queue.drain(); published.forEach(Bitmap::recycle); folder.deleteRecursively() }
    }

    @Test fun completedDelayedPublicationRemainsUsableDuringScrollingButMovedAwayResultsAreRejected() {
        val folder = directory(); val queue = Queue()
        val pendingUi = mutableListOf<() -> Unit>(); val accepted = mutableListOf<Long>()
        val delivered = mutableListOf<Bitmap>(); val loaded = mutableListOf<Long>()
        lateinit var cache: LibraryPreviews
        cache = LibraryPreviews({ folder }, { doc, _ ->
            loaded += doc.id
            LibraryPreviews.Preview(hash(doc.id), image(), doc.mimeType, fontDependency = PreviewFontDependency.NONE)
        }, queue) { doc, bitmap, generation ->
            delivered += bitmap
            pendingUi += { if (cache.isCurrent(doc.id, doc.revision, generation)) accepted += doc.id }
        }
        try {
            cache.setVisible(listOf(document(1))); queue.drain()
            assertEquals(1, pendingUi.size); assertTrue(accepted.isEmpty())
            cache.setScrolling(true) // Worker has finished; the original viewport item still has no hash.
            pendingUi.removeAt(0).invoke()
            assertEquals(listOf(1L), accepted)
            cache.setScrolling(false); queue.drain(); assertEquals(listOf(1L), loaded)
            cache.setVisible(listOf(document(2))); queue.drain()
            cache.setScrolling(true); cache.setVisible(listOf(document(3)))
            pendingUi.removeAt(0).invoke()
            assertEquals("A result for an outgoing viewport must not return", listOf(1L), accepted)
            assertTrue(queue.tasks.isEmpty())
            cache.setScrolling(false); queue.drain(); pendingUi.removeAt(0).invoke()
            assertEquals(listOf(1L, 3L), accepted); assertEquals(listOf(1L, 2L, 3L), loaded)
        } finally { cache.close(); queue.drain(); delivered.forEach(Bitmap::recycle); folder.deleteRecursively() }
    }

    @Test fun movingKeepsWarmPublishedCoversAvailableWithoutAnotherTask() {
        val folder = directory(); val queue = Queue(); val memory = PreviewMemory(1024 * 1024)
        var published: Bitmap? = null
        val doc = document(1).copy(hash = hash(1))
        val cache = LibraryPreviews({ folder }, { item, _ ->
            LibraryPreviews.Preview(requireNotNull(item.hash), image(), item.mimeType, fontDependency = PreviewFontDependency.NONE)
        }, queue, memory = memory) { _, bitmap, _ -> published = bitmap }
        try {
            cache.setVisible(listOf(doc)); queue.drain()
            val cover = requireNotNull(published)
            cache.setScrolling(true); cache.setVisible(listOf(doc, document(2)))
            assertSame(cover, cache.cached(doc)); assertFalse(cover.isRecycled)
            assertTrue(queue.tasks.isEmpty())
        } finally { cache.close(); queue.drain(); published?.recycle(); folder.deleteRecursively() }
    }

    @Test fun changedViewportAndRevisionCancelInFlightImagesBeforePublication() {
        val folder = directory(); val queue = Queue(); val sources = mutableListOf<Bitmap>()
        val published = mutableListOf<Pair<LibraryDocument, Bitmap>>()
        val loaded = mutableListOf<Pair<Long, Long>>()
        lateinit var cache: LibraryPreviews
        cache = LibraryPreviews({ folder }, { doc, signal ->
            loaded += doc.id to doc.revision
            val bitmap = image().also(sources::add)
            if (doc.id == 1L && doc.revision == 1L) {
                cache.setVisible(listOf(document(1, 2), document(3)))
                assertTrue("Replacing a revision cancels its actual in-flight signal", signal.isCanceled)
            }
            LibraryPreviews.Preview(hash(doc.id * 10 + doc.revision), bitmap, doc.mimeType, fontDependency = PreviewFontDependency.NONE)
        }, queue) { document, bitmap, _ -> published += document to bitmap }
        try {
            cache.setVisible(listOf(document(9)))
            cache.setVisible(listOf(document(1), document(2)))
            assertEquals(1, queue.tasks.size); queue.drain()
            assertEquals(listOf(1L to 1L, 1L to 2L, 3L to 1L), loaded)
            assertEquals(listOf(1L to 2L, 3L to 1L), published.map { it.first.id to it.first.revision })
            assertTrue(sources.all { it.isRecycled })
            cache.setVisible(listOf(document(4)))
            cache.setVisible(emptyList(), active = false); queue.drain()
            assertEquals(3, loaded.size)
            cache.setVisible(listOf(document(5))); cache.close(); queue.drain()
            assertEquals(3, loaded.size)
            assertTrue(published.all { !it.second.isRecycled })

            val warmDocument = published.first().first
            val publishedBeforeRead = published.size
            val cachedFiles = requireNotNull(folder.listFiles()).associate { it.name to it.readBytes() }
            assertEquals("Both accepted covers have complete PNG/metadata pairs", 4, cachedFiles.size)
            fun assertCachePreserved() {
                assertEquals(cachedFiles.keys, requireNotNull(folder.listFiles()).map { it.name }.toSet())
                cachedFiles.forEach { (name, bytes) -> assertArrayEquals(name, bytes, File(folder, name).readBytes()) }
            }
            var retireAtRead = true
            var cacheReads = 0
            var cancelledReads = 0
            var fallbackRenders = 0
            cache = LibraryPreviews({ folder }, { _, _ ->
                fallbackRenders++
                throw AssertionError("A complete cached cover must not reopen its source")
            }, queue, cachedReader = { file, width, height, minimumWidth, signal, acceptsFonts ->
                cacheReads++
                if (retireAtRead) {
                    retireAtRead = false
                    assertFalse(signal.isCanceled)
                    cache.setVisible(emptyList(), active = false)
                    assertTrue("Retiring the viewport cancels this cache read's actual owner", signal.isCanceled)
                    try {
                        DocumentPreviews.readCached(file, width, height, minimumWidth, signal, acceptsFonts)?.recycle()
                        throw AssertionError("A retired cache read must stop before producing a decoded cover")
                    } catch (cancelled: OperationCanceledException) {
                        cancelledReads++
                        throw cancelled
                    }
                } else DocumentPreviews.readCached(file, width, height, minimumWidth, signal, acceptsFonts)
            }) { document, bitmap, _ -> published += document to bitmap }
            cache.setVisible(listOf(warmDocument)); queue.drain()
            assertEquals(1, cacheReads); assertEquals(1, cancelledReads)
            assertEquals(0, fallbackRenders); assertEquals(publishedBeforeRead, published.size)
            assertCachePreserved()
            // The synchronous drain has completed cancellation cleanup before this fresh request.
            cache.setVisible(listOf(warmDocument)); queue.drain()
            assertEquals(2, cacheReads); assertEquals(1, cancelledReads); assertEquals(0, fallbackRenders)
            assertEquals(publishedBeforeRead + 1, published.size)
            assertEquals(warmDocument, published.last().first)
            assertTrue("The preserved cache still supplies the same cover", published.first().second.sameAs(published.last().second))
            assertCachePreserved()
        } finally { cache.close(); queue.drain(); published.forEach { it.second.recycle() }; folder.deleteRecursively() }
    }

    @Test fun appearanceChangesCancelOldWorkAndReuseImmutableOriginalCovers() {
        val folder = directory(); val queue = Queue()
        val published = mutableListOf<Pair<Bitmap, Long>>()
        val sources = mutableListOf<Bitmap>()
        var loads = 0
        lateinit var cache: LibraryPreviews
        cache = LibraryPreviews({ folder }, { doc, signal ->
            loads++
            val source = image().apply { eraseColor(Color.WHITE) }.also(sources::add)
            if (loads == 1) {
                cache.setAppearance(ThemeSettings(ReadingMode.INVERT))
                assertTrue("Theme changes cancel the actual in-flight render", signal.isCanceled)
            }
            LibraryPreviews.Preview(hash(doc.id), source, doc.mimeType, fontDependency = PreviewFontDependency.NONE)
        }, queue) { _, bitmap, generation -> published += bitmap to generation }
        try {
            cache.setVisible(listOf(document(1)))
            queue.drain()
            assertEquals("The stale original must never be published", 1, published.size)
            assertEquals(Color.BLACK, published.single().first.getPixel(0, 0))
            assertTrue(sources.all { it.isRecycled })
            assertEquals(2, loads)
            val disk = requireNotNull(DocumentPreviews.readCached(folder.listFiles()!!.single { it.extension == "png" }, 240, 320)).image
            try { assertEquals("Appearance never mutates the original disk thumbnail", Color.WHITE, disk.getPixel(0, 0)) }
            finally { disk.recycle() }
            cache.setVisible(listOf(document(1).copy(hash = hash(1))))
            cache.setAppearance(ThemeSettings(ReadingMode.ORIGINAL))
            assertFalse(cache.isCurrent(1, 1, published.single().second))
            queue.drain()
            assertEquals(2, loads)
            assertEquals(Color.WHITE, published.last().first.getPixel(0, 0))
            cache.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE, ImageTreatment.KEEP)); queue.drain()
            val previous = published.last().second
            cache.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE, ImageTreatment.RECOLOR))
            assertFalse("Image treatment participates in preview identity", cache.isCurrent(1, 1, previous))
            queue.drain()
            assertEquals("Color changes must not reopen the document", 2, loads)
            assertEquals(4, published.size)
            cache.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE, ImageTreatment.RECOLOR))
            assertTrue("An unchanged appearance does no work", queue.tasks.isEmpty())
            val paper = ThemeSettings(ReadingMode.SEPIA)
            cache.setAppearance(paper); queue.drain()
            val smooth = published.last()
            cache.setAppearance(paper.copy(paperRoughness = 100))
            assertFalse("Roughness alone invalidates the previous cover", cache.isCurrent(1, 1, smooth.second))
            queue.drain()
            val rough = published.last().first
            assertTrue((0 until 64).any { x -> rough.getPixel(x, 0) != smooth.first.getPixel(x, 0) })
            assertEquals("Roughness reuses the original disk cover", 2, loads)
            cache.setAppearance(paper.copy(paperRoughness = 100))
            assertTrue("An unchanged roughness does no work", queue.tasks.isEmpty())
        } finally { cache.close(); queue.drain(); published.forEach { it.first.recycle() }; folder.deleteRecursively() }
    }

    @Test fun adaptivePdfCoverKeepsTheWholePanelOnColdAndWarmReads() {
        val folder = directory(); val queue = Queue()
        val document = document(1).copy(hash = hash(1))
        val settings = ThemeSettings(ReadingMode.ADAPTIVE)
        val ground = Color.rgb(246, 247, 243)
        val colors = IntArray(240 * 310) { i ->
            val x = i % 240; val y = i / 240
            when {
                x !in 17..145 || y !in 43..114 || x == 17 && (y == 43 || y == 114) -> Color.WHITE
                x in 66..140 && y in 47..110 -> Color.rgb(x * 19 and 255, y * 17 and 255, (x + y) * 23 and 255)
                else -> ground
            }
        }
        val outputs = mutableListOf<Bitmap>()
        var loads = 0
        try {
            repeat(2) {
                LibraryPreviews({ folder }, { doc, _ ->
                    check(loads++ == 0) { "Warm cover unexpectedly reopened the source" }
                    val source = Bitmap.createBitmap(colors, 240, 310, Bitmap.Config.ARGB_8888)
                    LibraryPreviews.Preview(requireNotNull(doc.hash), source, doc.mimeType, fontDependency = PreviewFontDependency.NONE)
                }, queue) { _, bitmap, _ -> outputs += bitmap }.use { cache ->
                    cache.setAppearance(settings); cache.setVisible(listOf(document)); queue.drain()
                }
            }
            assertEquals(2, outputs.size); assertEquals(1, loads)
            assertEquals(ground, outputs.first().getPixel(25, 98))
            assertEquals(Color.BLACK, outputs.first().getPixel(100, 119))
            assertTrue(outputs.first().sameAs(outputs.last()))
            val png = folder.listFiles().orEmpty().single { it.extension == "png" }
            val original = requireNotNull(DocumentPreviews.readCached(png, 240, 320)).image
            try { assertEquals(Color.WHITE, original.getPixel(100, 119)) } finally { original.recycle() }
        } finally { outputs.forEach(Bitmap::recycle); folder.deleteRecursively() }
    }

    @Test fun transparentInkSurvivesColdAndWarmAdaptiveLibraryCovers() {
        val folder = directory(); val queue = Queue()
        val published = mutableListOf<Bitmap>()
        val settings = ThemeSettings(ReadingMode.ADAPTIVE)
        val document = document(1).copy(hash = hash(1), title = "White ink.pptx", mimeType = "application/vnd.openxmlformats-officedocument.presentationml.presentation")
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
        var loads = 0
        try {
            assertEquals(0, Color.alpha(expected.getPixel(0, 0)))
            val ink = expected.getPixel(15, 15)
            assertEquals(255, Color.alpha(ink))
            assertTrue(minOf(Color.red(ink), Color.green(ink), Color.blue(ink)) > 200)
            LibraryPreviews({ folder }, { doc, _ ->
                loads++
                assertArrayEquals("The loader supplies original alpha-bearing pixels", original, pixels(source))
                LibraryPreviews.Preview(requireNotNull(doc.hash), source, doc.mimeType, fontDependency = PreviewFontDependency.NONE)
            }, queue) { _, bitmap, _ -> published += bitmap }.use { cache ->
                cache.setAppearance(settings); cache.setVisible(listOf(document)); queue.drain()
                assertEquals(1, loads)
                assertTrue("Library owns and releases the loaded native raster", source.isRecycled)
                assertArrayEquals("Cold Library copy must not flatten transparent ink", expectedPixels, pixels(published.single()))
            }
            val file = folder.listFiles().orEmpty().single { it.extension == "png" }
            val cachedBytes = file.readBytes()
            val raw = requireNotNull(DocumentPreviews.readCached(file, 240, 320)).image
            try {
                assertArrayEquals("Disk retains the complete original alpha and AA", original, pixels(raw))
                assertEquals(0, Color.alpha(raw.getPixel(0, 0)))
                assertEquals(Color.WHITE, raw.getPixel(15, 15))
                assertEquals(128, Color.alpha(raw.getPixel(11, 15)))
            } finally { raw.recycle() }
            LibraryPreviews({ folder }, { _, _ ->
                loads++; error("A warm cover must not reopen the source")
            }, queue) { _, bitmap, _ -> published += bitmap }.use { cache ->
                cache.setAppearance(settings); cache.setVisible(listOf(document)); queue.drain()
                assertEquals(1, loads)
                assertEquals(2, published.size)
                assertArrayEquals("Reopened Library cache preserves adaptive pixels", expectedPixels, pixels(published.last()))
                assertArrayEquals("Adaptive reads cannot replace the original PNG", cachedBytes, file.readBytes())
                cache.setVisible(listOf(document)); assertTrue(queue.tasks.isEmpty())
            }
        } finally { source.recycle(); expected.recycle(); published.forEach(Bitmap::recycle); folder.deleteRecursively() }
    }

    @Test fun optionalFailureAndConfirmedStaleSourceDoNotBlockLaterCoversOrFutureRequests() {
        val folder = directory(); val queue = Queue(); val stale = mutableListOf<Long>(); val missing = mutableListOf<Long>()
        var failAdmission = true
        var missingSource = false
        val executor = Executor { task ->
            if (failAdmission) { failAdmission = false; throw OutOfMemoryError("Synthetic worker admission failure") }
            queue.execute(task)
        }
        val published = mutableListOf<Pair<Long, Bitmap>>()
        val sources = mutableListOf<Bitmap>(); var attempts = 0
        val cache = LibraryPreviews({ folder }, { doc, _ ->
            attempts++
            when (doc.id) {
                1L -> throw OutOfMemoryError("Synthetic optional cover failure")
                2L -> throw LibrarySourceChangedException()
                3L -> throw IOException("Temporary access failure")
                else -> LibraryPreviews.Preview(hash(doc.id), image().also(sources::add), doc.mimeType, fontDependency = PreviewFontDependency.NONE)
            }
        }, executor, onSourceChanged = { stale += it.id }, onSourceMissing = { missing += it.id },
            validate = { if (missingSource && it.id == 4L) throw LibrarySourceMissingException() }) {
                doc, bitmap, _ -> published += doc.id to bitmap
        }
        try {
            val documents = (1L..4L).map(::document)
            cache.setVisible(documents)
            assertTrue(queue.tasks.isEmpty()); assertEquals(0, attempts); assertTrue(published.isEmpty())
            cache.setVisible(documents); assertEquals(1, queue.tasks.size); queue.drain()
            assertEquals(listOf(2L), stale); assertEquals(listOf(4L), published.map { it.first }); assertEquals(4, attempts)
            val cachedFourth = folder.listFiles().orEmpty().single { it.extension == "png" }
            cache.setVisible(listOf(document(5))); queue.drain()
            assertEquals(listOf(4L, 5L), published.map { it.first }); assertEquals(5, attempts)
            assertTrue(missing.isEmpty())
            assertTrue("The missing-source check must also run before a real cached PNG hit", cachedFourth.isFile)
            missingSource = true
            cache.setVisible(listOf(document(4).copy(hash = hash(4)))); queue.drain()
            assertEquals(listOf(4L), missing); assertEquals(listOf(2L), stale)
            assertEquals(listOf(4L, 5L), published.map { it.first }); assertEquals(5, attempts)
            cache.setVisible(listOf(document(6))); queue.drain()
            assertEquals(listOf(4L, 5L, 6L), published.map { it.first }); assertEquals(6, attempts)
            assertTrue(sources.all { it.isRecycled }); assertTrue(published.all { !it.second.isRecycled })
        } finally { cache.close(); queue.drain(); published.forEach { it.second.recycle() }; folder.deleteRecursively() }
    }
    @Test fun rasterRegionRolesSurviveWarmLibraryHitsAndMissingMetadataReopensOnlyItsSource() {
        val folder = directory(); val queue = Queue()
        val settings = ThemeSettings(ReadingMode.ADAPTIVE)
        val roles = listOf(null, emptyList(), listOf(RasterRegion(.125f, .125f, .875f, .875f)))
        val documents = roles.indices.map { document(it + 1L).copy(hash = hash(it + 1L)) }
        fun original() = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            for (y in 5 until 27) for (x in 5 until 27)
                setPixel(x, y, Color.rgb((x * 7 + y * 13) and 255, (x * 11 + y * 3) and 255, (x * 5 + y * 17) and 255))
        }
        val expected = roles.map { role ->
            val source = original()
            BitmapTheme.apply(source, settings, CancellationSignal(), role).also { if (it !== source) source.recycle() }
        }
        val delivered = mutableListOf<Bitmap>()
        val sources = mutableListOf<Bitmap>()
        var loads = 0
        val loader: (LibraryDocument, CancellationSignal) -> LibraryPreviews.Preview = { doc, _ ->
            loads++
            val source = original().also(sources::add)
            LibraryPreviews.Preview(requireNotNull(doc.hash), source, doc.mimeType, roles[doc.id.toInt() - 1], fontDependency = PreviewFontDependency.NONE)
        }
        fun open(load: (LibraryDocument, CancellationSignal) -> LibraryPreviews.Preview) {
            LibraryPreviews({ folder }, load, queue) { doc, bitmap, _ ->
                delivered += bitmap
                assertTrue("Cold/warm Library pixels use the complete image-role metadata", expected[doc.id.toInt() - 1].sameAs(bitmap))
            }.use { cache -> cache.setAppearance(settings); cache.setVisible(documents); queue.drain() }
        }
        try {
            assertFalse("Known no-image metadata must not retain photographic colors", expected[1].sameAs(expected[2]))
            original().let { original ->
                try {
                    assertEquals("Known photo edges remain original", Color.WHITE, expected[2].getPixel(4, 12))
                    assertEquals(original.getPixel(16, 16), expected[2].getPixel(16, 16))
                    assertNotEquals(Color.WHITE, expected[2].getPixel(0, 0))
                }
                finally { original.recycle() }
            }
            open(loader)
            assertEquals(3, loads); assertTrue(sources.all { it.isRecycled })
            val originals = folder.listFiles().orEmpty().associate { it.name to it.readBytes() }
            open { _, _ -> error("A metadata-complete warm cache must not reopen a document") }
            assertEquals(6, delivered.size); assertEquals(3, loads)
            originals.forEach { (name, bytes) -> assertArrayEquals(bytes, File(folder, name).readBytes()) }
            val photo = folder.listFiles().orEmpty().filter { it.extension == "png" }.single { file ->
                val cached = requireNotNull(DocumentPreviews.readCached(file, 240, 320))
                try { cached.regions?.isNotEmpty() == true } finally { cached.image.recycle() }
            }
            assertTrue(DocumentPreviews.regionsFile(photo).delete())
            open(loader)
            assertEquals("Only the incomplete cache pair needs a new source render", 4, loads)
            assertEquals(9, delivered.size); assertTrue(sources.all { it.isRecycled })
            assertTrue(DocumentPreviews.regionsFile(photo).isFile)
            val shadowDocument = document(4).copy(hash = hash(4))
            val shadowInputs = mutableListOf<Bitmap>()
            var shadowLoads = 0
            fun shadowOriginal() = Bitmap.createBitmap(31, 19, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.WHITE)
                for (y in 3 until 16) for (x in 4 until 27) setPixel(x, y, Color.rgb(175, 175, 175))
            }
            fun shadowMask(): Bitmap {
                val rgba = Bitmap.createBitmap(31, 19, Bitmap.Config.ARGB_8888).apply {
                    for (y in 3 until 16) for (x in 4 until 27) setPixel(x, y, Color.argb(80, 0, 0, 0))
                }
                return rgba.extractAlpha().also { rgba.recycle() }
            }
            val expectedSource = shadowOriginal()
            val expectedMask = shadowMask()
            val shadowExpected = BitmapTheme.apply(expectedSource, settings, CancellationSignal(), emptyList(), shadow = expectedMask)
            if (shadowExpected !== expectedSource) expectedSource.recycle()
            expectedMask.recycle()
            try {
                repeat(2) { pass ->
                    LibraryPreviews({ folder }, { doc, _ ->
                        check(pass == 0) { "A complete role cache must not reopen its source" }
                        shadowLoads++
                        LibraryPreviews.Preview(requireNotNull(doc.hash), shadowOriginal().also(shadowInputs::add),
                            doc.mimeType, emptyList(), shadowMask().also(shadowInputs::add), fontDependency = PreviewFontDependency.NONE)
                    }, queue) { _, bitmap, _ ->
                        delivered += bitmap
                        assertTrue("Cold and warm Library covers retain the black-shadow role", shadowExpected.sameAs(bitmap))
                    }.use { cache -> cache.setAppearance(settings); cache.setVisible(listOf(shadowDocument)); queue.drain() }
                }
                assertEquals(1, shadowLoads)
                assertTrue("Producer image and role are both released after the owned snapshot", shadowInputs.all { it.isRecycled })
            } finally { shadowExpected.recycle(); shadowInputs.forEach { if (!it.isRecycled) it.recycle() } }
        } finally { expected.forEach(Bitmap::recycle); delivered.forEach(Bitmap::recycle); folder.deleteRecursively() }
    }

}
