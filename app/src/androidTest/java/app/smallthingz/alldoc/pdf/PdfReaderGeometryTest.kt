package app.smallthingz.alldoc.pdf

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.pdf.PdfDocument.PageInfo
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.engine.PageRegion
import java.io.Closeable
import java.io.File
import java.lang.reflect.InvocationTargetException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import android.graphics.pdf.PdfDocument as PdfWriter

/** Prime only the already-parsed immutable proof so the test needs no native producer. */
internal fun memoizePdfSourceColor(pdf: PdfDocument, page: Int) = synchronized(pdf) {
    val memo = PdfDocument::class.java.getDeclaredField("readerEligibility").apply { isAccessible = true }
        .get(pdf) as PdfReaderEligibility
    assertSame(NativePdfExports.ReaderPageResult.ProvenImmutableSourceReject,
        memo.read(page, CancellationSignal()) { NativePdfExports.ReaderPageResult.ProvenImmutableSourceReject })
}

class PdfReaderGeometryTest {
    @Test fun foreignPageSizeOrChangedPixelsCannotReuseAnAuthoredMarginProbe() = withFixture {
        val source = document(List(2) { AUTHORED }, snapshot = true)
        val other = document(List(2) { AUTHORED }, snapshot = true)
        val signal = CancellationSignal()
        val color = 0xff8a3311.toInt()
        for (document in listOf(source, other)) {
            for (page in 0..1) memoizePdfSourceColor(document.pdf, page)
            document.platform.onRender = { bitmap, _ -> bitmap.eraseColor(color) }
        }
        fun reject(page: Int, width: Int, owner: OpenedDocument = source, change: ((Bitmap) -> Unit)? = null) {
            val probe = requireNotNull(source.pdf.renderAuthoredMarginProbe(0, 66, signal))
            val offered = probe.bitmap
            try {
                change?.invoke(offered)
                val opens = owner.platform.openedPages.size
                val base = owner.pdf.readerBaseFromMarginProbe(page, width, 0, 0xffffff, probe, signal)
                try {
                    assertTrue(offered.isRecycled)
                    assertNotSame(offered, base.bitmap)
                    assertEquals(listOf(page), owner.platform.openedPages.drop(opens))
                    assertEquals(owner.platform.openedPages, owner.platform.closedPages)
                    assertFalse(base.source.applied)
                    assertEquals(page, base.source.page)
                    assertEquals(width, base.bitmap.width)
                    assertEquals(width * 2, base.bitmap.height)
                    assertEquals(color, base.bitmap.getPixel(1, 1))
                } finally { base.bitmap.recycle() }
            } finally { if (!offered.isRecycled) offered.recycle() }
        }
        reject(0, 67)
        reject(0, 66, owner = other)
        reject(1, 66)
        reject(0, 66) { it.reconfigure(132, 66, Bitmap.Config.ARGB_8888) }
        reject(0, 66) { it.setPixel(1, 1, 0xff112233.toInt()) }
    }

    @Test fun authoredMarginProbeIsConsumedOnceAndCancellationRecyclesItBeforeAnotherDraw() = withFixture {
        val source = document(listOf(AUTHORED), snapshot = true)
        val signal = CancellationSignal()
        memoizePdfSourceColor(source.pdf, 0)
        source.platform.onRender = { bitmap, _ -> bitmap.eraseColor(0xff8a3311.toInt()) }
        val cancelled = requireNotNull(source.pdf.renderAuthoredMarginProbe(0, 66, signal))
        val retired = cancelled.bitmap
        try {
            val stop = CancellationSignal().apply { cancel() }
            assertThrows(OperationCanceledException::class.java) {
                source.pdf.readerBaseFromMarginProbe(0, 66, 0, 0xffffff, cancelled, stop)
            }
            assertTrue(retired.isRecycled)
            assertEquals(listOf(0), source.platform.openedPages)
            assertEquals(source.platform.openedPages, source.platform.closedPages)
        } finally { if (!retired.isRecycled) retired.recycle() }

        val retry = requireNotNull(source.pdf.renderAuthoredMarginProbe(0, 66, signal))
        val original = retry.bitmap
        try {
            val base = source.pdf.readerBaseFromMarginProbe(0, 66, 0, 0xffffff, retry, signal)
            assertSame(original, base.bitmap)
            assertThrows(IllegalStateException::class.java) {
                source.pdf.readerBaseFromMarginProbe(0, 66, 0, 0xffffff, retry, signal)
            }
            assertFalse(base.bitmap.isRecycled)
            assertEquals(listOf(0, 0), source.platform.openedPages)
            val detail = requireNotNull(source.pdf.readerDetail(base.source, PageRegion(0f, 0f, 1f, 1f, 40, 80), signal))
            try { assertEquals(0xff8a3311.toInt(), detail.getPixel(1, 1)) } finally { detail.recycle() }
            assertEquals(listOf(0, 0, 0), source.platform.closedPages)
        } finally { if (!original.isRecycled) original.recycle() }

        val closeCancellation = CancellationSignal()
        var unpublished: Bitmap? = null
        source.platform.onRender = { bitmap, _ -> unpublished = bitmap }
        source.platform.onClose = { closeCancellation.cancel() }
        assertThrows(OperationCanceledException::class.java) {
            source.pdf.renderAuthoredMarginProbe(0, 66, closeCancellation)
        }
        try {
            assertTrue(requireNotNull(unpublished).isRecycled)
            assertEquals(listOf(0, 0, 0, 0), source.platform.openedPages)
            assertEquals(source.platform.openedPages, source.platform.closedPages)
        } finally { unpublished?.takeUnless { it.isRecycled }?.recycle() }
    }

    @Test fun admittedDerivativeStillWinsOverAnAuthoredMarginProbe() = withFixture {
        val source = document(listOf(AUTHORED), snapshot = true)
        val signal = CancellationSignal()
        val key = PdfReaderDerivativeKey(0, 0, 0xffffff)
        // Seed both cache paths deliberately so derivative precedence has a discriminating oracle.
        memoizePdfSourceColor(source.pdf, 0)
        source.platform.onRender = { bitmap, _ -> bitmap.eraseColor(0xff8a3311.toInt()) }
        val probe = requireNotNull(source.pdf.renderAuthoredMarginProbe(0, 66, signal))
        val offered = probe.bitmap
        try {
            val cache = derivativeCache(source.pdf)
            val admitted = synchronized(source.pdf) {
                requireNotNull(cache.acquire(key, signal, produce = { descriptor() }, open = { fd ->
                    val derivative = document(listOf(AUTHORED), fd = fd)
                    derivative.platform.onRender = { bitmap, _ ->
                        assertTrue("Release the old probe before the derivative draws", offered.isRecycled)
                        bitmap.eraseColor(0xff23358a.toInt())
                    }
                    prepareEntry(source.pdf, 0, derivative.pdf, signal)
                }))
            }
            val base = source.pdf.readerBaseFromMarginProbe(0, 66, key.paper, key.ink, probe, signal)
            try {
                assertSame(admitted.selection, base.source.selection)
                assertEquals(0xff23358a.toInt(), base.bitmap.getPixel(1, 1))
                assertTrue(offered.isRecycled)
                assertEquals(listOf(0), source.platform.openedPages)
            } finally { base.bitmap.recycle() }
        } finally {
            try { source.pdf.close() }
            finally { if (!offered.isRecycled) offered.recycle() }
        }
    }

    @Test fun coldAuthoredBaseDrawsWithTheAspectFromTheOnlyOpenedPage() = withFixture {
        val combined = document(listOf(AUTHORED), snapshot = true)
        val split = document(listOf(AUTHORED), snapshot = true)
        val signal = CancellationSignal()
        for (item in listOf(combined, split)) {
            item.platform.onRender = { bitmap, mode ->
                assertEquals(android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY, mode)
                bitmap.eraseColor(0xffc95731.toInt())
            }
        }
        val actual = combined.pdf.renderAuthoredPage(0, signal) { aspect ->
            assertEquals(2f, aspect, 0f)
            assertEquals(listOf(0), combined.platform.openedPages)
            assertTrue("Width must be selected before the page closes", combined.platform.closedPages.isEmpty())
            (132 / aspect).toInt()
        }
        try {
            val expected = split.pdf.renderPage(0, (132 / split.pdf.pageAspect(0, signal)).toInt(), signal)
            try {
                assertTrue("The authored pixels and bitmap dimensions must match", expected.sameAs(actual))
            } finally { expected.recycle() }
            assertEquals(listOf(0, 0), split.platform.openedPages)
            assertEquals(2f, combined.pdf.pageAspect(0, signal), 0f)
            assertEquals(listOf(0), combined.platform.openedPages)
            assertEquals(listOf(0), combined.platform.closedPages)
        } finally { actual.recycle() }
    }

    @Test fun cancellationDuringAuthoredBaseReleasesThePlatformPageAndUnpublishedPixels() = withFixture {
        val original = document(listOf(AUTHORED), snapshot = true)
        val stopped = CancellationSignal()
        var unpublished: Bitmap? = null
        original.platform.onRender = { bitmap, _ ->
            unpublished = bitmap
            stopped.cancel()
        }
        assertThrows(OperationCanceledException::class.java) {
            original.pdf.renderAuthoredPage(0, stopped) { 66 }
        }
        assertTrue(requireNotNull(unpublished).isRecycled)
        assertEquals(listOf(0), original.platform.openedPages)
        assertEquals(listOf(0), original.platform.closedPages)

        original.platform.onRender = { _, _ -> Unit }
        original.pdf.renderAuthoredPage(0, CancellationSignal()) { 66 }.recycle()
        assertEquals(listOf(0, 0), original.platform.openedPages)
        assertEquals(listOf(0, 0), original.platform.closedPages)
    }

    @Test fun validatedDerivedPageIsUsedForItsFirstDrawAndClosedBeforeWarmDraw() = withFixture {
        val original = document(listOf(AUTHORED), snapshot = true)
        val derivative = document(listOf(AUTHORED))
        val signal = CancellationSignal()
        assertEquals(2f, original.pdf.pageAspect(0, signal), 0f)
        var draws = 0
        derivative.platform.onRender = { bitmap, mode ->
            draws++
            assertEquals(draws, derivative.platform.openedPages.size)
            assertEquals(draws - 1, derivative.platform.closedPages.size)
            assertEquals(android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY, mode)
            bitmap.eraseColor(0xffc95731.toInt())
        }

        prepareEntry(original.pdf, 0, derivative.pdf, signal).use { admitted ->
            val first = admitted.renderBase(66, signal)
            try {
                assertEquals(listOf(0), derivative.platform.openedPages)
                assertEquals(listOf(0), derivative.platform.closedPages)
                assertEquals(66, first.width)
                assertEquals(132, first.height)
                assertEquals(0xffc95731.toInt(), first.getPixel(0, 0))
                val warm = admitted.renderBase(66, signal)
                try { assertTrue(first.sameAs(warm)) } finally { warm.recycle() }
            } finally { first.recycle() }
        }

        assertEquals(listOf(0, 0), derivative.platform.openedPages)
        assertEquals(listOf(0, 0), derivative.platform.closedPages)
        assertEquals(listOf(0), original.platform.openedPages)
        assertClosed(derivative)
    }

    @Test fun cancelledCacheAdmissionClosesTheValidatedPageBeforeRendererAndBacking() = withFixture {
        val original = document(listOf(AUTHORED), snapshot = true)
        val signal = CancellationSignal()
        val backing = descriptor()
        val key = PdfReaderDerivativeKey(0, 0, 0xffffff)
        lateinit var candidate: OpenedDocument
        PdfReaderDerivatives<PdfDocument.ReaderDerivative>(immutableSnapshot = true).use { cache ->
            assertThrows(OperationCanceledException::class.java) {
                cache.acquire(key, signal, produce = { backing }, open = { duplicate ->
                    candidate = document(listOf(AUTHORED), fd = duplicate)
                    prepareEntry(original.pdf, 0, candidate.pdf, signal).also { signal.cancel() }
                })
            }
            assertEquals(listOf(0), candidate.platform.openedPages)
            assertEquals(listOf(0), candidate.platform.closedPages)
            assertClosed(candidate)
            assertFalse(backing.fileDescriptor.valid())

            val retry = cache.acquire(key, CancellationSignal(), produce = { descriptor() }, open = { duplicate ->
                val fresh = document(listOf(AUTHORED), fd = duplicate)
                fresh.platform.onRender = { _, _ -> Unit }
                prepareEntry(original.pdf, 0, fresh.pdf, CancellationSignal())
            })
            requireNotNull(retry).renderer.renderBase(66, CancellationSignal()).recycle()
        }
    }

    @Test fun dormantReaderBaseReusesValidationAfterAuthoredDimensionsAreEvicted() = withFixture {
        val source = document(List(65) { AUTHORED }, snapshot = true)
        val signal = CancellationSignal()
        val paper = 0
        val ink = 0xffffff
        val width = 66
        val color = 0xffc95731.toInt()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val backing = File.createTempFile("pdf-reader-dormant-", ".pdf", context.cacheDir)
        try {
            val writer = PdfWriter()
            try {
                val page = writer.startPage(PageInfo.Builder(AUTHORED.width, AUTHORED.height, 1).create())
                page.canvas.drawColor(color)
                writer.finishPage(page)
                backing.outputStream().use(writer::writeTo)
            } finally { writer.close() }
            val cache = derivativeCache(source.pdf)
            val key = PdfReaderDerivativeKey(0, paper, ink)
            val region = PageRegion(0f, 0f, .5f, .5f, 33, 66)
            // Keep the test independent of the native producer even if a cache regression drops page 0.
            memoizePdfSourceColor(source.pdf, 0)
            source.platform.onRender = { bitmap, _ -> bitmap.eraseColor(0xff193b71.toInt()) }
            val initial = (0..3).map { index ->
                val live = synchronized(source.pdf) {
                    requireNotNull(cache.acquire(PdfReaderDerivativeKey(index, paper, ink), signal,
                        produce = { ParcelFileDescriptor.open(backing, ParcelFileDescriptor.MODE_READ_ONLY) },
                        open = { fd -> prepareEntry(source.pdf, index, PdfDocument.open(fd, backing.name), signal) }))
                }
                val base = source.pdf.readerBase(index, width, paper, ink, signal)
                try {
                    assertSame(live.selection, base.source.selection)
                    assertEquals(color, base.bitmap.getPixel(10, 10))
                } finally { base.bitmap.recycle() }
                base.source
            }.first()
            assertNull(source.pdf.readerDetail(initial, region, signal))
            assertTrue(synchronized(source.pdf) { cache.hasEntry(key) })
            assertTrue(backing.delete())

            // Sixty-four distinct authored pages evict page 0's layout dimensions while its backing stays dormant.
            for (index in 1..64) assertEquals(2f, source.pdf.pageAspect(index, signal), 0f)
            val authoredOpens = source.platform.openedPages.toList()
            val revisited = source.pdf.readerBase(0, width, paper, ink, signal)
            try {
                val selection = requireNotNull(revisited.source.selection)
                assertNotSame(initial.selection, selection)
                assertNull(source.pdf.readerDetail(initial, region, signal))
                assertEquals(width, revisited.bitmap.width)
                assertEquals(132, revisited.bitmap.height)
                assertEquals(color, revisited.bitmap.getPixel(10, 10))
                assertEquals(authoredOpens, source.platform.openedPages)
                assertEquals(authoredOpens, source.platform.closedPages)
            } finally { revisited.bitmap.recycle() }
        } finally { backing.delete() }
    }

    @Test fun dormantDerivedPageCancellationKeepsBackingForOneLeaseRetry() = withFixture {
        val original = document(List(4) { AUTHORED }, snapshot = true)
        val signal = CancellationSignal()
        val width = 66
        val backings = mutableListOf<ParcelFileDescriptor>()
        val opened = mutableListOf<OpenedDocument>()
        val color = 0xffc95731.toInt()
        fun key(index: Int) = PdfReaderDerivativeKey(index, 0, 0xffffff)
        fun admit(index: Int, fd: ParcelFileDescriptor, check: CancellationSignal): PdfDocument.ReaderDerivative {
            val derivative = document(listOf(AUTHORED), fd = fd).also(opened::add)
            derivative.platform.onRender = { bitmap, _ -> bitmap.eraseColor(color) }
            return prepareEntry(original.pdf, index, derivative.pdf, check)
        }

        PdfReaderDerivatives<PdfDocument.ReaderDerivative>(immutableSnapshot = true).use { cache ->
            val first = (0..3).map { index ->
                requireNotNull(cache.acquire(key(index), signal,
                    produce = { descriptor().also(backings::add) },
                    open = { admit(index, it, signal) })).also { live ->
                    live.renderer.renderBase(width, signal).recycle()
                    assertEquals(listOf(0), opened.last().platform.openedPages)
                    assertEquals(listOf(0), opened.last().platform.closedPages)
                }
            }.first()
            assertClosed(opened.first())
            assertTrue(backings[0].fileDescriptor.valid())
            assertNull(cache.rendererFor(key(0), first.selection))

            val cancelled = CancellationSignal()
            assertThrows(OperationCanceledException::class.java) {
                cache.acquire(key(0), cancelled,
                    produce = { error("Dormant backing fell through to the producer") },
                    open = { admit(0, it, cancelled).also { cancelled.cancel() } })
            }
            val aborted = opened.last()
            assertEquals(listOf(0), aborted.platform.openedPages)
            assertEquals(listOf(0), aborted.platform.closedPages)
            assertClosed(aborted)
            assertTrue(backings[0].fileDescriptor.valid())
            assertNull(cache.rendererFor(key(0), first.selection))

            val reopened = requireNotNull(cache.acquire(key(0), signal,
                produce = { error("Cancelled reopen discarded its validated backing") },
                open = { admit(0, it, signal) }))
            assertNotSame(first.selection, reopened.selection)
            assertNull(cache.rendererFor(key(0), first.selection))
            assertSame(reopened.renderer, cache.rendererFor(key(0), reopened.selection))
            val pixels = reopened.renderer.renderBase(width, signal)
            try {
                assertEquals(width, pixels.width)
                assertEquals(132, pixels.height)
                assertEquals(color, pixels.getPixel(0, 0))
            } finally { pixels.recycle() }
            assertEquals(listOf(0), opened.last().platform.openedPages)
            assertEquals(listOf(0), opened.last().platform.closedPages)
        }
        assertTrue(backings.none { it.fileDescriptor.valid() })
        opened.forEach(::assertClosed)
    }

    @Test fun cancellationBeforeFirstDrawClosesAdmittedPageBeforeRenderer() = withFixture {
        val original = document(listOf(AUTHORED), snapshot = true)
        val derivative = document(listOf(AUTHORED))
        val signal = CancellationSignal()
        prepareEntry(original.pdf, 0, derivative.pdf, signal).use { admitted ->
            assertTrue(derivative.platform.closedPages.isEmpty())
            signal.cancel()
            assertThrows(OperationCanceledException::class.java) { admitted.renderBase(66, signal) }
            assertEquals(listOf(0), derivative.platform.closedPages)
            assertTrue(derivative.descriptor.fileDescriptor.valid())
        }
        assertClosed(derivative)

        val rejectedBeforeCache = document(listOf(AUTHORED))
        prepareEntry(original.pdf, 0, rejectedBeforeCache.pdf, CancellationSignal()).close()
        assertEquals(listOf(0), rejectedBeforeCache.platform.closedPages)
        assertClosed(rejectedBeforeCache)
    }

    @Test fun cancelledFirstDrawRecyclesPixelsAndCanUseTheSameRendererAgain() = withFixture {
        val original = document(listOf(AUTHORED), snapshot = true)
        val derivative = document(listOf(AUTHORED))
        val signal = CancellationSignal()
        var unpublished: Bitmap? = null
        derivative.platform.onRender = { bitmap, _ ->
            unpublished = bitmap
            signal.cancel()
        }
        prepareEntry(original.pdf, 0, derivative.pdf, signal).use { admitted ->
            assertThrows(OperationCanceledException::class.java) { admitted.renderBase(66, signal) }
            assertTrue(requireNotNull(unpublished).isRecycled)
            assertEquals(listOf(0), derivative.platform.openedPages)
            assertEquals(listOf(0), derivative.platform.closedPages)
            derivative.platform.onRender = { _, _ -> Unit }
            admitted.renderBase(66, CancellationSignal()).recycle()
            assertEquals(listOf(0, 0), derivative.platform.openedPages)
            assertEquals(listOf(0, 0), derivative.platform.closedPages)
        }
        assertClosed(derivative)
    }

    @Test fun failedFirstPageCloseRecyclesUnpublishedPixels() = withFixture {
        val original = document(listOf(AUTHORED), snapshot = true)
        val derivative = document(listOf(AUTHORED))
        val signal = CancellationSignal()
        var unpublished: Bitmap? = null
        derivative.platform.onRender = { bitmap, _ -> unpublished = bitmap }
        derivative.platform.onClose = { error("Derived page close failed") }
        prepareEntry(original.pdf, 0, derivative.pdf, signal).use { admitted ->
            val failure = assertThrows(IllegalStateException::class.java) { admitted.renderBase(66, signal) }
            assertEquals("Derived page close failed", failure.message)
            assertTrue(requireNotNull(unpublished).isRecycled)
            assertEquals(listOf(0), derivative.platform.openedPages)
            assertEquals(listOf(0), derivative.platform.closedPages)
        }
        assertClosed(derivative)
    }

    @Test fun rejectsSameAspectAndSingleDimensionMismatches() = withFixture {
        val original = document(listOf(AUTHORED), snapshot = true)
        val signal = CancellationSignal()
        assertEquals(2f, original.pdf.pageAspect(0, signal), 0f)

        for (dimensions in listOf(Dimensions(200, 400), Dimensions(100, 400), Dimensions(200, 200))) {
            val derivative = document(listOf(dimensions))
            assertThrows(IllegalArgumentException::class.java) {
                prepareEntry(original.pdf, 0, derivative.pdf, signal)
            }
            assertEquals(listOf(0), derivative.platform.openedPages)
            assertEquals(listOf(0), derivative.platform.closedPages)
            assertClosed(derivative)
        }

        val matching = document(listOf(AUTHORED))
        prepareEntry(original.pdf, 0, matching.pdf, signal).use {
            assertTrue(matching.descriptor.fileDescriptor.valid())
            assertTrue(original.descriptor.fileDescriptor.valid())
        }
        assertClosed(matching)
    }

    @Test fun immutableSnapshotReusesTheRequestedPagesGeometryAcrossDerivatives() = withFixture {
        val original = document(listOf(Dimensions(160, 160), AUTHORED), snapshot = true)
        val signal = CancellationSignal()
        assertEquals(1f, original.pdf.pageAspect(0, signal), 0f)
        assertEquals(2f, original.pdf.pageAspect(1, signal), 0f)

        repeat(2) {
            val derivative = document(listOf(AUTHORED))
            prepareEntry(original.pdf, 1, derivative.pdf, signal).close()
            assertEquals(listOf(0), derivative.platform.openedPages)
            assertEquals(listOf(0), derivative.platform.closedPages)
        }

        assertEquals("Validation must not reopen the authored page", listOf(0, 1), original.platform.openedPages)
        assertEquals(listOf(0, 1), original.platform.closedPages)
    }

    @Test fun immutableSnapshotReadsGeometryAgainAfterEviction() = withFixture {
        val original = document(List(65) { AUTHORED }, snapshot = true)
        val signal = CancellationSignal()
        for (index in 0..64) original.pdf.pageAspect(index, signal)

        val firstDerivative = document(listOf(AUTHORED))
        prepareEntry(original.pdf, 0, firstDerivative.pdf, signal).close()
        val secondDerivative = document(listOf(AUTHORED))
        prepareEntry(original.pdf, 0, secondDerivative.pdf, signal).close()

        val expected = (0..64).toList() + 0
        assertEquals(expected, original.platform.openedPages)
        assertEquals(expected, original.platform.closedPages)
    }

    @Test fun externalDescriptorUsesFreshDimensionsEvenAfterLayout() = withFixture {
        val original = document(listOf(AUTHORED))
        val signal = CancellationSignal()
        assertEquals(2f, original.pdf.pageAspect(0, signal), 0f)

        val changed = Dimensions(150, 300)
        original.platform.dimensions[0] = changed
        val staleDerivative = document(listOf(AUTHORED))
        assertThrows(IllegalArgumentException::class.java) {
            prepareEntry(original.pdf, 0, staleDerivative.pdf, signal)
        }
        assertClosed(staleDerivative)

        val freshDerivative = document(listOf(changed))
        prepareEntry(original.pdf, 0, freshDerivative.pdf, signal).use {
            assertEquals(listOf(0, 0, 0), original.platform.openedPages)
            assertEquals(listOf(0, 0, 0), original.platform.closedPages)
            assertTrue(freshDerivative.descriptor.fileDescriptor.valid())
        }
        assertClosed(freshDerivative)
    }

    @Test fun cancellationDuringColdGeometryReadClosesPagesAndAllowsRetry() = withFixture {
        val original = document(listOf(AUTHORED), snapshot = true)
        val derivative = document(listOf(AUTHORED))
        val cancelled = CancellationSignal()
        original.platform.onOpen = { cancelled.cancel() }

        assertThrows(OperationCanceledException::class.java) {
            prepareEntry(original.pdf, 0, derivative.pdf, cancelled)
        }
        assertEquals(listOf(0), original.platform.openedPages)
        assertEquals(listOf(0), original.platform.closedPages)
        assertTrue(derivative.platform.openedPages.isEmpty())
        assertClosed(derivative)

        original.platform.onOpen = null
        val retry = document(listOf(AUTHORED))
        prepareEntry(original.pdf, 0, retry.pdf, CancellationSignal()).close()
        assertEquals(listOf(0, 0), original.platform.openedPages)
        assertEquals(listOf(0, 0), original.platform.closedPages)
    }

    @Test fun cancellationDuringDerivativeValidationClosesCandidateAndAllowsRetry() = withFixture {
        val original = document(listOf(AUTHORED), snapshot = true)
        original.pdf.pageAspect(0, CancellationSignal())
        val cancelled = CancellationSignal()
        val derivative = document(listOf(AUTHORED))
        derivative.platform.onOpen = { cancelled.cancel() }

        assertThrows(OperationCanceledException::class.java) {
            prepareEntry(original.pdf, 0, derivative.pdf, cancelled)
        }
        assertEquals(listOf(0), derivative.platform.openedPages)
        assertEquals(listOf(0), derivative.platform.closedPages)
        assertClosed(derivative)
        assertTrue(original.descriptor.fileDescriptor.valid())

        val retry = document(listOf(AUTHORED))
        prepareEntry(original.pdf, 0, retry.pdf, CancellationSignal()).close()
        assertEquals(listOf(0), original.platform.openedPages)
    }

    @Test fun cancelledOrClosedSessionCannotUseWarmGeometry() = withFixture {
        val original = document(listOf(AUTHORED), snapshot = true)
        original.pdf.pageAspect(0, CancellationSignal())
        val cancelled = CancellationSignal().apply { cancel() }
        assertThrows(OperationCanceledException::class.java) { original.pdf.pageAspect(0, cancelled) }
        assertThrows(OperationCanceledException::class.java) {
            original.pdf.readerBase(0, 128, 0xffffff, 0, cancelled)
        }

        original.pdf.close()
        original.pdf.close()
        assertClosed(original)
        val layoutFailure = assertThrows(IllegalStateException::class.java) {
            original.pdf.pageAspect(0, CancellationSignal())
        }
        val baseFailure = assertThrows(IllegalStateException::class.java) {
            original.pdf.readerBase(0, 128, 0xffffff, 0, CancellationSignal())
        }
        assertEquals("PDF is closed", layoutFailure.message)
        assertEquals("PDF is closed", baseFailure.message)
        assertEquals(listOf(0), original.platform.openedPages)
        assertEquals(listOf(0), original.platform.closedPages)

        val reopened = document(listOf(AUTHORED), snapshot = true)
        val derivative = document(listOf(AUTHORED))
        prepareEntry(reopened.pdf, 0, derivative.pdf, CancellationSignal()).close()
        assertEquals(listOf(0), reopened.platform.openedPages)
        assertEquals(listOf(0), reopened.platform.closedPages)
    }

    private fun assertClosed(document: OpenedDocument) {
        assertEquals(1, document.platform.closeCalls)
        assertFalse(document.descriptor.fileDescriptor.valid())
    }

    private class Fixture(private val file: File) : Closeable {
        private val opened = mutableListOf<OpenedDocument>()

        fun descriptor(): ParcelFileDescriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)

        fun document(dimensions: List<Dimensions>, snapshot: Boolean = false,
            fd: ParcelFileDescriptor = descriptor()): OpenedDocument {
            val platform = CountingPlatform(dimensions)
            val pdf = try {
                documentConstructor.newInstance(platform, file.name, fd, null, file.takeIf { snapshot })
            } catch (failure: Throwable) {
                fd.close()
                throw failure
            }
            return OpenedDocument(pdf, platform, fd).also { opened.add(it) }
        }

        override fun close() = opened.asReversed().forEach { it.pdf.close() }
    }

    private fun withFixture(test: Fixture.() -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("pdf-reader-geometry-", ".pdf", context.cacheDir)
        try {
            // Only a real, nonempty descriptor is needed for the production size and close checks.
            file.writeText("%PDF-fixture")
            Fixture(file).use(test)
        } finally {
            file.delete()
        }
    }

    private data class Dimensions(val width: Int, val height: Int)

    private class OpenedDocument(
        val pdf: PdfDocument,
        val platform: CountingPlatform,
        val descriptor: ParcelFileDescriptor,
    )

    private class CountingPlatform(pages: List<Dimensions>) : PdfPlatform {
        val dimensions = pages.toMutableList()
        override val pageCount = pages.size
        val openedPages = mutableListOf<Int>()
        val closedPages = mutableListOf<Int>()
        var closeCalls = 0
            private set
        var onOpen: (() -> Unit)? = null
        var onRender: ((Bitmap, Int) -> Unit)? = null
        var onClose: (() -> Unit)? = null
        private var activePage: Int? = null

        override fun openPage(index: Int): RasterPage {
            check(closeCalls == 0 && activePage == null)
            val geometry = dimensions[index]
            activePage = index
            openedPages.add(index)
            onOpen?.invoke()
            return object : RasterPage {
                override val width = geometry.width
                override val height = geometry.height

                override fun render(bitmap: Bitmap, matrix: Matrix, mode: Int) {
                    val draw = checkNotNull(onRender) { "Geometry validation must not rasterize" }
                    draw(bitmap, mode)
                }

                override fun close() {
                    check(activePage == index)
                    activePage = null
                    closedPages.add(index)
                    onClose?.invoke()
                }
            }
        }

        override fun close() {
            check(activePage == null && closeCalls == 0)
            closeCalls++
        }
    }

    private companion object {
        val AUTHORED = Dimensions(100, 200)

        // Use the existing platform interface and the real admission path without a production test hook.
        val documentConstructor = PdfDocument::class.java.getDeclaredConstructor(
            PdfPlatform::class.java, String::class.java, ParcelFileDescriptor::class.java,
            String::class.java, File::class.java,
        ).apply { isAccessible = true }

        val prepareReaderEntry = PdfDocument::class.java.getDeclaredMethod(
            "prepareReaderEntry", Int::class.javaPrimitiveType, PdfDocument::class.java, CancellationSignal::class.java,
        ).apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        fun derivativeCache(source: PdfDocument): PdfReaderDerivatives<PdfDocument.ReaderDerivative> =
            PdfDocument::class.java.getDeclaredField("readerDerivatives").apply { isAccessible = true }
                .get(source) as PdfReaderDerivatives<PdfDocument.ReaderDerivative>

        fun prepareEntry(source: PdfDocument, index: Int, candidate: PdfDocument,
            signal: CancellationSignal): PdfDocument.ReaderDerivative {
            // The production caller holds the original document monitor.
            return synchronized(source) {
                try {
                    prepareReaderEntry.invoke(source, index, candidate, signal) as PdfDocument.ReaderDerivative
                } catch (failure: InvocationTargetException) {
                    throw failure.targetException
                }
            }
        }
    }
}
