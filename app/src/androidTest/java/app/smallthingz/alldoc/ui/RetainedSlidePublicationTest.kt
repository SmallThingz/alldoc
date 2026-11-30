package app.smallthingz.alldoc.ui

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.os.CancellationSignal
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.engine.AdaptiveSlideTextRenderer
import app.smallthingz.alldoc.engine.DocumentFontPageRenderingSession
import app.smallthingz.alldoc.engine.WordDisplayRenderer
import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextSelection
import app.smallthingz.alldoc.render.RetainedSlideProcess
import app.smallthingz.alldoc.render.RenderProcess
import app.smallthingz.alldoc.render.WordReaderRetainedBase
import app.smallthingz.alldoc.sources.ExampleDocuments
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.TimeUnit
import kotlin.properties.ReadOnlyProperty
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RetainedSlidePublicationTest {
    private fun field(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun residentChild(full: RetainedSlideProcess.Full, evidence: String): Process {
        assertTrue(RenderProcess.SLOT.tryAcquire(5, TimeUnit.SECONDS))
        try {
            val worker = RetainedSlideProcess::class.java.getDeclaredField("resident")
                .apply { isAccessible = true }.get(null)
            val resident = requireNotNull(worker) { "Visible slide worker evicted: $evidence" }
            val token = (field(resident, "base") as? java.lang.ref.WeakReference<*>)?.get()
                as? RetainedSlideProcess.Full
            assertSame("Resident slide=${token?.stamp?.state?.page} full=${token?.id}; $evidence", full, token)
            return (field(resident, "child") as Process).also { assertTrue(evidence, it.isAlive) }
        } finally { RenderProcess.SLOT.release() }
    }

    @Test(timeout = 120_000)
    fun guideWidthUpgradePublishesFreshFullOnSameChildAndRejectsOldDetail() {
        val fixtureContext = InstrumentationRegistry.getInstrumentation().targetContext
        val guide = ExampleDocuments.list(fixtureContext).single { it.extension == "pptx" }
        assertEquals("8f58e1526b6ea5eca5e738dff3a6517c73c9bcd110d211a615565741b1093340", guide.sha256)
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            fixture.act { it.openExample(guide) }
            fixture.await { it.documentHash == guide.sha256 && !it.loading }
            fixture.act {
                it.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE))
                it.setRenderWidth(720)
                it.requestVisiblePages(0..0)
            }
            var evidence = ""
            fun settledImage(): ReaderPageImage {
                lateinit var image: ReaderPageImage
                fixture.await { reader ->
                    val task = requireNotNull(field(reader, "rendering"))
                    val rendering = (field(task, "job") as? Job)?.isActive == true
                    evidence = "pages=${reader.pageImages.keys} failed=${reader.failedPages} " +
                        "previewSaved=${field(reader, "previewSaved")} rendering=$rendering"
                    assertTrue(evidence, reader.failedPages.isEmpty())
                    val page = reader.pageImages[0]
                    if (page != null) image = page
                    page != null && !rendering
                }
                return image
            }

            val low = settledImage()
            val lowWidth = low.bitmap.width
            val lowHeight = low.bitmap.height
            val oldBase = requireNotNull(low.wordBase) { "Missing Adaptive base: $evidence" }
            val old = requireNotNull(oldBase.retained) { "First full used one-shot: $evidence" }
            val child = residentChild(old, "720px request: $evidence")
            fixture.act { it.setRenderWidth(1600) }
            val high = settledImage()
            val newBase = requireNotNull(high.wordBase) { "Missing upgraded Adaptive base: $evidence" }
            val fresh = requireNotNull(newBase.retained) { "Width upgrade used one-shot: $evidence" }
            assertSame("Width upgrade relaunched worker: $evidence", child, residentChild(fresh, evidence))
            assertNotSame(old, fresh)
            assertTrue("Full IDs ${old.id} -> ${fresh.id}", fresh.id > old.id)
            assertSame(old.stamp, oldBase.full.stamp)
            assertSame(fresh.stamp, newBase.full.stamp)
            assertNotSame(old.stamp, fresh.stamp)
            assertEquals(0, old.stamp.state.page)
            assertEquals(old.stamp.state.page, fresh.stamp.state.page)
            assertEquals(old.stamp.palette, fresh.stamp.palette)
            assertSame(old.stamp.owner, fresh.stamp.owner)
            assertEquals(old.stamp.state.sourceKey, fresh.stamp.state.sourceKey)
            assertEquals(old.stamp.fontGeneration, fresh.stamp.fontGeneration)
            assertTrue(fresh.stamp.state.generation > old.stamp.state.generation)
            assertTrue(newBase.full.side > oldBase.full.side)
            assertTrue("Published bitmap ${lowWidth}x${lowHeight} -> " +
                "${high.bitmap.width}x${high.bitmap.height}", high.bitmap.width > lowWidth &&
                high.bitmap.height > lowHeight)

            val region = PageRegion(0f, 0f, .5f, .5f, 640, 360)
            lateinit var display: WordDisplayRenderer
            fixture.act {
                val lease = requireNotNull(field(it, "current"))
                val session = field(lease, "session") as DocumentFontPageRenderingSession
                display = requireNotNull(session.officeDisplayRenderer)
            }
            assertThrows(RetainedSlideProcess.BaseUnavailable::class.java) {
                display.readerDetail(oldBase, region, CancellationSignal()).recycle()
            }
            fixture.act { it.requestVisibleRegions(mapOf(0 to region)) }
            fixture.await { it.pageDetails[0]?.region == pageDetailHalo(region, 1) }
            fixture.act { assertSame(newBase, it.pageImages[0]?.wordBase) }
            assertSame(child, residentChild(fresh, "after upgraded detail: $evidence"))
        }
    }

    @Test(timeout = 120_000)
    fun guideStableZoomPublishesMissingRetainedBaseWithBoundTextBeforeSettlement() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val guide = ExampleDocuments.list(context).single { it.extension == "pptx" }
        assertEquals("8f58e1526b6ea5eca5e738dff3a6517c73c9bcd110d211a615565741b1093340", guide.sha256)
        val detailCalls = AtomicInteger()
        val detailBase = AtomicReference<WordReaderRetainedBase>()
        val textBase = AtomicReference<WordReaderRetainedBase>()
        val selectionBase = AtomicReference<WordReaderRetainedBase>()
        val returnedText = AtomicReference<PageText>()
        val returnedSelection = AtomicReference<PageTextSelection>()
        val wanted = PageRegion(.2f, .2f, .6f, .6f, 640, 360)
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            fixture.act { it.openExample(guide) }
            fixture.await { it.documentHash == guide.sha256 && !it.loading }
            fixture.act { reader ->
                // Reuse the real guide/session; record only the bases passed to its existing APIs.
                val session = requireNotNull(field(requireNotNull(field(reader, "current")), "session"))
                val binding = session.javaClass.getDeclaredField("renderer").apply { isAccessible = true }
                val pages = binding.get(session) as DocumentFontPageRenderingSession
                val real = requireNotNull(pages.officeDisplayRenderer)
                val realText = real as AdaptiveSlideTextRenderer
                val observed = object : WordDisplayRenderer by real, AdaptiveSlideTextRenderer by realText {
                    override fun readerDetail(base: WordReaderRetainedBase, region: PageRegion,
                        signal: CancellationSignal): Bitmap {
                        detailCalls.incrementAndGet()
                        detailBase.set(base)
                        return real.readerDetail(base, region, signal)
                    }
                    override fun pageText(base: WordReaderRetainedBase, signal: CancellationSignal): PageText? =
                        realText.pageText(base, signal).also {
                            if (base.full.stamp.state.page == 1) { textBase.set(base); returnedText.set(it) }
                        }
                    override fun selectPageText(base: WordReaderRetainedBase, startX: Float, startY: Float,
                        endX: Float, endY: Float, signal: CancellationSignal): PageTextSelection? =
                        realText.selectPageText(base, startX, startY, endX, endY, signal).also {
                            selectionBase.set(base); returnedSelection.set(it)
                        }
                }
                binding.set(session, object : DocumentFontPageRenderingSession by pages {
                    override val officeDisplayRenderer = observed
                })
                ReaderModel::class.java.getDeclaredField("previewSaved").apply {
                    isAccessible = true; setBoolean(reader, true)
                }
                reader.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE))
                reader.updateViewport(reader.viewport.copy(zoom = 2f))
                reader.setRenderWidth(720)
                reader.requestVisiblePages(0..0)
            }
            fun workerRunning(reader: ReaderModel) =
                (field(requireNotNull(field(reader, "rendering")), "job") as? Job)?.isActive == true
            fixture.await { it.pageImages[0]?.wordBase?.retained != null && !workerRunning(it) }
            lateinit var first: ReaderPageImage
            var firstRevision = 0L
            var missingRevision = 0L
            fixture.act { reader ->
                first = requireNotNull(reader.pageImages[0])
                firstRevision = reader.slideGeometryRevision(0)
                missingRevision = reader.slideGeometryRevision(1)
                assertNull("Page 1 must genuinely be missing before motion", reader.pageImages[1])
                reader.setZoomAnimation(true)
                reader.requestVisiblePages(1..1)
            }
            // Do not end motion to rescue admission. This must traverse the real PPTX readerBase path.
            fixture.await { it.pageImages[1]?.wordBase?.retained != null && !workerRunning(it) }
            lateinit var base: WordReaderRetainedBase
            var publishedRevision = 0L
            fixture.act { reader ->
                val image = requireNotNull(reader.pageImages[1])
                base = requireNotNull(image.wordBase)
                val token = requireNotNull(base.retained)
                val prior = requireNotNull(first.wordBase)
                assertSame(token.stamp, base.full.stamp)
                assertSame(token.context, base.context)
                assertTrue(base.context.semanticApplied)
                assertEquals(1, base.full.stamp.state.page)
                assertSame(prior.full.stamp.owner, base.full.stamp.owner)
                assertEquals(prior.full.stamp.state.sourceKey, base.full.stamp.state.sourceKey)
                assertEquals(prior.full.stamp.fontGeneration, base.full.stamp.fontGeneration)
                assertEquals(prior.full.stamp.palette, base.full.stamp.palette)
                assertSame(first, reader.pageImages[0])
                assertFalse(first.bitmap.isRecycled)
                assertFalse(image.bitmap.isRecycled)
                assertEquals(firstRevision, reader.slideGeometryRevision(0))
                publishedRevision = reader.slideGeometryRevision(1)
                assertTrue(publishedRevision > missingRevision)
                assertNotNull(field(reader, "zoomAnimationStart"))
                assertEquals(2f, reader.viewport.zoom, 0f)
                reader.requestVisibleRegions(mapOf(1 to wanted))
                assertNull(reader.pageDetails[1])
                assertEquals(0, detailCalls.get())
            }
            val selected = runBlocking {
                withTimeout(15_000) { withContext(Dispatchers.Main) {
                    val text = requireNotNull(fixture.reader.readPageSearchText(1))
                    assertTrue(text.text.isNotBlank() && text.boxes.isNotEmpty())
                    assertSame(base, textBase.get())
                    assertSame(returnedText.get(), text)
                    requireNotNull(fixture.reader.selectPageText(1, 0f, 0f, 1f, 1f))
                } }
            }
            assertTrue(selected.text.isNotBlank() && selected.boxes.isNotEmpty())
            assertSame(base, selectionBase.get())
            assertSame(returnedSelection.get(), selected)
            fixture.act { reader ->
                assertSame(base, reader.pageImages[1]?.wordBase)
                assertEquals(publishedRevision, reader.slideGeometryRevision(1))
                assertEquals(guide.sha256, reader.documentHash)
                assertNotNull(field(reader, "zoomAnimationStart"))
                assertNull(reader.pageDetails[1])
                assertEquals("Selection must not release the motion detail gate", 0, detailCalls.get())
                assertTrue(reader.failedPages.isEmpty())
                reader.setZoomAnimation(false)
            }
            fixture.await { it.pageDetails[1]?.region == pageDetailHalo(wanted, 1) }
            fixture.act { reader ->
                // Text work may retire the visual child; normal bounded recovery may replace the base.
                assertTrue(detailCalls.get() > 0)
                assertSame(reader.pageImages[1]?.wordBase, detailBase.get())
                assertFalse(requireNotNull(reader.pageImages[1]).bitmap.isRecycled)
                assertTrue(reader.failedPages.isEmpty())
            }
        }
    }

    @Test(timeout = 120_000)
    fun switchingToOriginalDiscardsQueuedAdaptiveDetailAndServesNewDemand() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val example = ExampleDocuments.list(context).single { it.extension == "pptx" }
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            fixture.act { it.openExample(example) }
            fixture.await { it.documentHash == example.sha256 && !it.loading }
            fixture.act {
                it.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE))
                it.setRenderWidth(720)
                it.requestVisiblePages(0..0)
            }
            fixture.await { it.pageImages[0]?.wordBase?.context?.semanticApplied == true }

            lateinit var pending: Job
            val first = PageRegion(0f, 0f, .4f, .4f, 640, 360)
            assertTrue(RenderProcess.SLOT.tryAcquire(10, TimeUnit.SECONDS))
            try {
                // Inspect under the same permit that guards replacement. This catches a silent
                // one-shot pass without adding counters to the production render route.
                val worker = requireNotNull(RetainedSlideProcess::class.java.getDeclaredField("resident")
                    .apply { isAccessible = true }.get(null))
                val token = worker.javaClass.getDeclaredField("base").apply { isAccessible = true }.get(worker)
                    as java.lang.ref.WeakReference<*>
                val full = token.get() as RetainedSlideProcess.Full
                fixture.act { reader ->
                    assertEquals(full.context, requireNotNull(reader.pageImages[0]?.wordBase).context)
                    reader.requestVisibleRegions(mapOf(0 to first))
                }
                fixture.await { reader ->
                    val task = ReaderModel::class.java.getDeclaredField("detailing")
                        .apply { isAccessible = true }.get(reader)
                    val job = task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as Job?
                    if (job?.isActive == true) pending = job
                    job?.isActive == true && RenderProcess.SLOT.hasQueuedThreads()
                }
                fixture.act {
                    it.requestVisibleRegions(emptyMap())
                    it.setAppearance(ThemeSettings(ReadingMode.ORIGINAL))
                }
            } finally {
                RenderProcess.SLOT.release()
            }
            fixture.await { pending.isCompleted && it.pageImages[0]?.let { base -> base.wordBase == null } == true }
            fixture.act { assertNull(it.pageDetails[0]) }
            val next = PageRegion(.6f, .6f, 1f, 1f, 640, 360)
            fixture.act { it.requestVisibleRegions(mapOf(0 to next)) }
            fixture.await { it.pageDetails[0]?.region == pageDetailHalo(next, 1) }
            fixture.act { assertTrue(it.failedPages.isEmpty()) }
        }
    }

    @Test(timeout = 120_000)
    fun foregroundTrimAfterSpentRecoveryResumesStationaryGuideDetail() {
        exerciseSpentRecovery(foregroundTrim = true)
    }

    @Test(timeout = 120_000)
    fun secondSpontaneousExpiryLeavesStationaryGuideDetailAtRetry() {
        exerciseSpentRecovery(foregroundTrim = false)
    }

    @Suppress("DEPRECATION")
    private fun exerciseSpentRecovery(foregroundTrim: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val guide = ExampleDocuments.list(context).single { it.extension == "pptx" }
        assertEquals("8f58e1526b6ea5eca5e738dff3a6517c73c9bcd110d211a615565741b1093340", guide.sha256)
        val wanted = PageRegion(.2f, .2f, .6f, .6f, 640, 360)
        val halo = pageDetailHalo(wanted, 1)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val unavailable = AtomicInteger()
        val replacement = AtomicReference<WordReaderRetainedBase>()
        val staleTile = AtomicReference<Bitmap>()
        val finalTile = AtomicReference<Pair<WordReaderRetainedBase, Bitmap>>()

        fun expire(child: Process) {
            child.destroyForcibly()
            assertTrue("Exact guide child did not exit", child.waitFor(5, TimeUnit.SECONDS))
        }

        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            fixture.act { it.openExample(guide) }
            fixture.await { it.documentHash == guide.sha256 && !it.loading }
            fixture.act { reader ->
                // Decorate only the owned session's renderer, before the model records
                // its demand owner. Forward base, retirement and text to the real guide.
                val session = requireNotNull(field(requireNotNull(field(reader, "current")), "session"))
                val binding = session.javaClass.getDeclaredField("renderer").apply { isAccessible = true }
                val pages = binding.get(session) as DocumentFontPageRenderingSession
                val real = requireNotNull(pages.officeDisplayRenderer)
                val gated = object : WordDisplayRenderer by real,
                    AdaptiveSlideTextRenderer by (real as AdaptiveSlideTextRenderer) {
                    override fun readerDetail(base: WordReaderRetainedBase, region: PageRegion,
                        signal: CancellationSignal): Bitmap {
                        check(region == halo)
                        val call = calls.incrementAndGet()
                        fun hold() {
                            replacement.set(base)
                            entered.countDown()
                            // Only the driver releases this gate, including on assertion failure.
                            release.await()
                        }
                        try {
                            if (call == 2 && !foregroundTrim) hold()
                            val tile = real.readerDetail(base, region, signal)
                            if (call == 2 && foregroundTrim) {
                                staleTile.set(tile)
                                try { hold() } catch (failure: Throwable) { tile.recycle(); throw failure }
                            }
                            if (call == 3) finalTile.set(base to tile)
                            return tile
                        } catch (expired: RetainedSlideProcess.BaseUnavailable) {
                            unavailable.incrementAndGet()
                            throw expired
                        }
                    }
                }
                binding.set(session, object : DocumentFontPageRenderingSession by pages {
                    override val officeDisplayRenderer = gated
                })
                // Isolate the deliberate retirements from the independent idle-cover timer.
                ReaderModel::class.java.getDeclaredField("previewSaved").apply {
                    isAccessible = true
                    setBoolean(reader, true)
                }
                reader.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE))
                reader.setRenderWidth(720)
                reader.requestVisiblePages(0..0)
            }
            fixture.await { it.pageImages[0]?.wordBase?.retained != null }
            val first = requireNotNull(fixture.reader.pageImages[0]?.wordBase?.retained)
            val pose = fixture.reader.viewport
            val firstChild = residentChild(first, "before stationary request")
            expire(firstChild)
            try {
                fixture.act { it.requestVisibleRegions(mapOf(0 to wanted)) }
                // Recovery full and decoded detail each have a 15-second transport budget.
                assertTrue("Recovery full/detail did not reach the replacement gate in 40s",
                    entered.await(40, TimeUnit.SECONDS))
                val base = requireNotNull(replacement.get())
                val token = requireNotNull(base.retained)
                assertNotSame(first, token)
                val child = residentChild(token, "replacement detail gate")
                assertNotSame(firstChild, child)
                val pixels = requireNotNull(fixture.reader.pageImages[0]).bitmap
                fun assertStationary(reader: ReaderModel) {
                    assertEquals(pose, reader.viewport)
                    assertEquals(0, reader.page)
                    assertEquals(mapOf(0 to wanted), field(reader, "detailRequests"))
                }
                fixture.act { reader ->
                    assertStationary(reader)
                    assertSame(base, reader.pageImages[0]?.wordBase)
                    assertEquals(wanted, (field(reader, "slideRecovery") as Map<*, *>)[0])
                    assertEquals(1, unavailable.get())
                    assertNull(reader.pageDetails[0])
                    if (foregroundTrim) {
                        (field(reader, "slideMemory") as ComponentCallbacks2)
                            .onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
                        assertStationary(reader)
                        assertSame(pixels, reader.pageImages[0]?.bitmap)
                        assertSame(base, reader.pageImages[0]?.wordBase)
                        assertFalse(pixels.isRecycled)
                        assertNull(reader.pageDetails[0])
                    }
                }
                if (!foregroundTrim) expire(child)
                release.countDown()
                if (foregroundTrim) {
                    // Give the new full and the following detail separate fixture deadlines.
                    fixture.await { reader ->
                        assertStationary(reader)
                        assertTrue("Retry while waiting for the post-trim full", reader.failedPages.isEmpty())
                        val current = reader.pageImages[0]?.wordBase?.retained
                        current != null && current !== token
                    }
                    fixture.await { reader ->
                        assertStationary(reader)
                        assertTrue("Unexpected Retry", reader.failedPages.isEmpty())
                        reader.pageDetails[0]?.region == halo
                    }
                    val (publishedBase, tile) = requireNotNull(finalTile.get())
                    val fresh = requireNotNull(publishedBase.retained)
                    assertNotSame(token, fresh)
                    val freshChild = residentChild(fresh, "stationary detail published")
                    assertNotSame(child, freshChild)
                    assertFalse(child.isAlive)
                    fixture.act {
                        assertSame(publishedBase, it.pageImages[0]?.wordBase)
                        assertSame(tile, it.pageDetails[0]?.bitmap)
                        assertNotSame(requireNotNull(staleTile.get()), tile)
                        assertTrue(staleTile.get().isRecycled)
                    }
                    assertEquals(3, calls.get())
                } else {
                    fixture.await { 0 in it.failedPages }
                    fixture.act {
                        assertStationary(it)
                        @Suppress("UNCHECKED_CAST")
                        fun state(name: String) =
                            (field(it, name + "\$delegate") as ReadOnlyProperty<ReaderModel, *>)
                                .getValue(it, ReaderModel::failedPages)
                        assertEquals(mapOf(0 to wanted), state("failedDetails"))
                        assertEquals(emptySet<Int>(), state("failedBasePages"))
                        assertSame(base, it.pageImages[0]?.wordBase)
                        assertSame(pixels, it.pageImages[0]?.bitmap)
                        assertFalse(pixels.isRecycled)
                        assertNull(it.pageDetails[0])
                    }
                    assertEquals(2, unavailable.get())
                    assertEquals(2, calls.get())
                }
            } finally { release.countDown() }
        }
    }
}
