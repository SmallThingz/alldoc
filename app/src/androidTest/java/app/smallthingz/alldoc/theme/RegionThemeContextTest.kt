package app.smallthingz.alldoc.theme

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.CancellationSignal
import android.os.OperationCanceledException
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.engine.PageRegion
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RegionThemeContextTest {
    @Test fun diagramAndComparisonEntryPointsPreserveTimelinePixelsWithoutCaptureOrWorkers() {
        val width = 192
        val height = 128
        val taskFill = Color.rgb(134, 134, 255)
        fun pixels(segmented: Boolean, blockedEdges: Boolean) = IntArray(width * height) { index ->
            val x = index % width
            val y = index / width
            when {
                blockedEdges && (y == 15 || y == 112) -> taskFill
                segmented && x == 93 && y in 40 until 96 -> Color.rgb(194, 194, 255)
                y in 32 until 96 && x in 24 until 90 && !(x in 55 until 61 && y in 52 until 75) -> taskFill
                y in 40 until 104 && x in 96 until 168 -> taskFill
                else -> Color.WHITE
            }
        }
        val observer = object : BitmapTheme.RowWorkerObserver {
            override fun entered() = error("Passthrough must not enter a row worker")
            override fun stopped() = error("Passthrough must not stop a row worker")
        }
        val signal = CancellationSignal()
        for (blockedEdges in listOf(false, true)) for (segmented in listOf(false, true)) {
            val expected = pixels(segmented, blockedEdges)
            val source = Bitmap.createBitmap(expected, width, height, Bitmap.Config.ARGB_8888)
            try {
                val generation = source.generationId
                for (mode in ReadingMode.entries) {
                    val settings = ThemeSettings(mode)
                    for (ganttTaskInk in listOf(false, true)) {
                        assertSame(source, BitmapTheme.applyDiagram(source, settings, signal, ganttTaskInk))
                        val (mapped, context) = BitmapTheme.applyCapturingExactVectorContext(
                            source, settings, signal, ganttTaskInk)
                        assertSame(source, mapped)
                        assertNull(context)
                    }
                    for (parallel in listOf(false, true)) {
                        val (mapped, context) = BitmapTheme.applyCapturingExactVectorContextForComparison(
                            source, settings, signal, parallelRows = parallel, observer = observer)
                        assertSame(source, mapped)
                        assertNull(context)
                    }
                    assertSame(source, BitmapTheme.applyForComparison(source, settings, signal, observer = observer))
                    assertSame(source, BitmapTheme.applySerial(source, settings, signal, emptyList()))
                    assertSame(source, BitmapTheme.applyAdmitted(source, settings, signal, emptyList(),
                        listOf(Rect(8, 8, 32, 32))))
                }
                assertEquals(generation, source.generationId)
                assertArrayEquals(expected, readPixels(source))
            } finally { source.recycle() }
        }
    }

    @Test fun everyBitmapEntryPointChecksCancellationWithoutTakingOwnership() {
        val source = Bitmap.createBitmap(768, 576, Bitmap.Config.ARGB_8888)
        try {
            source.eraseColor(0xff86d07d.toInt())
            source.setPixel(0, 0, 0)
            val generation = source.generationId
            val settings = ThemeSettings(ReadingMode.ADAPTIVE)
            val signal = CancellationSignal().apply { cancel() }
            val observer = object : BitmapTheme.RowWorkerObserver {
                override fun entered() = error("Passthrough must not enter a row worker")
                override fun stopped() = error("Passthrough must not stop a row worker")
            }
            val calls: List<() -> Unit> = listOf(
                { BitmapTheme.prepareContext(source, settings, signal) },
                { BitmapTheme.apply(source, settings, signal) },
                { BitmapTheme.applyDiagram(source, settings, signal, ganttTaskInk = true) },
                { BitmapTheme.applySerial(source, settings, signal) },
                { BitmapTheme.applyAdmitted(source, settings, signal, null, listOf(Rect(0, 0, 32, 32))) },
                { BitmapTheme.applyCapturingExactVectorContext(source, settings, signal) },
                { BitmapTheme.applyCapturingExactVectorContextForComparison(source, settings, signal, true, observer) },
                { BitmapTheme.applyForComparison(source, settings, signal, observer = observer) },
            )
            for (call in calls) assertThrows(OperationCanceledException::class.java) { call() }
            assertFalse(source.isRecycled)
            assertEquals(generation, source.generationId)
            val liveSignal = CancellationSignal()
            assertSame(source, BitmapTheme.applyForComparison(source, settings, liveSignal, observer = observer))
            val (mapped, context) = BitmapTheme.applyCapturingExactVectorContextForComparison(
                source, settings, liveSignal, parallelRows = true, observer = observer)
            assertSame(source, mapped)
            assertNull(context)
        } finally { source.recycle() }
    }

    @Test fun retainedContextContainsOnlyBoundedKeepDecisions() {
        val source = Bitmap.createBitmap(768, 576, Bitmap.Config.ARGB_8888)
        try {
            val signal = CancellationSignal()
            val generation = source.generationId
            val fullImage = RasterRegion(0f, 0f, 1f, 1f)
            val hints = listOf(null, emptyList(), listOf(fullImage), List(RasterRegion.LIMIT) { fullImage })
            for (mode in ReadingMode.entries) for (policy in ImageTreatment.entries) {
                val settings = ThemeSettings(mode, policy, paperRoughness = 100, paper = true, tint = true)
                for (regions in hints) {
                    val context = BitmapTheme.prepareContext(source, settings, signal, regions)
                    assertEquals(settings, context.settings)
                    assertEquals(512, context.width)
                    assertEquals(384, context.height)
                    assertEquals(48, context.treatments.size)
                    assertTrue(context.treatments.all { it == PixelTheme.Tile.KEEP })
                    assertTrue(context.byteCount < 4096)
                    assertNull(context.sourceRegions)
                    assertNull(context.sourceBounds)
                    assertNull(context.backdrops)
                    assertNull(context.scans)
                    assertNull(context.ink)
                    assertNull(context.pdfPanel)
                    assertFalse(context.authoritativeVectorInk)
                    assertSame(source, BitmapTheme.apply(source, settings, signal, context = context))
                }
            }
            assertEquals(generation, source.generationId)
        } finally { source.recycle() }
    }

    @Test fun mixedPageAndCropsPreservePhotoRimScanInkPlateAndExteriorPaper() {
        val source = Bitmap.createBitmap(384, 256, Bitmap.Config.ARGB_8888)
        val signal = CancellationSignal()
        try {
            source.eraseColor(Color.WHITE)
            // The photo has an authored white rim and the scan has an enclosed black stroke.
            for (y in 32 until 224) for (x in 64 until 160)
                source.setPixel(x, y, Color.rgb(40 + x % 100, 60 + y % 120, 180))
            for (y in 96 until 100) for (x in 244 until 256) source.setPixel(x, y, Color.BLACK)
            for (y in 16 until 24) for (x in 180 until 200) source.setPixel(x, y, 0xff00aa00.toInt())
            val hints = listOf(RasterRegion(32f / 384, .125f, 160f / 384, .875f),
                RasterRegion(224f / 384, .125f, 352f / 384, .875f))
            val baseline = readPixels(source)
            val generation = source.generationId
            for (mode in ReadingMode.entries) for (policy in ImageTreatment.entries) {
                val settings = ThemeSettings(mode, policy, paperRoughness = 100, paper = true, tint = true)
                val context = BitmapTheme.prepareContext(source, settings, signal, hints)
                assertSame(source, BitmapTheme.apply(source, settings, signal, rasterRegions = hints))
                assertSame(source, BitmapTheme.apply(source, settings, signal, context = context, pdfCover = true))
                for (box in listOf(intArrayOf(40, 96, 16, 64), intArrayOf(240, 80, 64, 80), intArrayOf(16, 16, 192, 192))) {
                    val (left, top, width, height) = box
                    val region = PageRegion(left / 384f, top / 256f, (left + width) / 384f,
                        (top + height) / 256f, width, height)
                    val crop = Bitmap.createBitmap(source, left, top, width, height)
                    try {
                        val expected = IntArray(width * height) { baseline[(top + it / width) * 384 + left + it % width] }
                        assertSame(crop, BitmapTheme.apply(crop, settings, signal, rasterRegions = hints, region = region))
                        assertSame(crop, BitmapTheme.apply(crop, settings, signal, context = context, region = region))
                        assertArrayEquals(expected, readPixels(crop))
                    } finally { crop.recycle() }
                }
            }
            assertEquals(generation, source.generationId)
            assertArrayEquals(baseline, readPixels(source))
        } finally { source.recycle() }
    }

    @Test fun exactInkRowsAndOrderedMergeRejectOverflowWithoutPublishingPartialDecisions() {
        val firstPaper = 0xff86d07d.toInt()
        val secondPaper = 0xff3366cc.toInt()
        fun spans(paper: Int, firstY: Int, count: Int): RegionInkContext {
            val ink = RegionInkContext()
            var remaining = count
            var y = firstY
            while (remaining > 0) {
                val rowSpans = minOf(800, remaining)
                assertTrue(ink.appendExact(y++, IntArray(rowSpans * 2) { if (it % 2 == 0) paper else 0 }))
                remaining -= rowSpans
            }
            return ink
        }
        val almostFull = spans(firstPaper, 0, 8191)
        assertFalse(almostFull.appendExact(11, intArrayOf(firstPaper, 0, firstPaper, 0)))
        val colors = IntArray(4)
        val firstRamp = IntArray(256) { 0xff123456.toInt() }
        almostFull.row(IntArray(4) { it }, 11, IntArray(4) { Color.WHITE }, 0, null, null, colors) { firstRamp }
        assertArrayEquals("A rejected row must contribute no partial span", IntArray(4), colors)
        assertTrue("The rejected two-span row must leave capacity for one span", almostFull.appendExact(11, intArrayOf(firstPaper)))
        almostFull.row(IntArray(4) { it }, 11, IntArray(4) { Color.WHITE }, 0, null, null, colors) { firstRamp }
        assertArrayEquals(intArrayOf(firstRamp[255], 0, 0, 0), colors)
        assertFalse(almostFull.appendExact(12, intArrayOf(firstPaper)))

        val first = spans(firstPaper, 0, 4096)
        val second = spans(secondPaper, 6, 4096)
        val merged = requireNotNull(RegionInkContext.mergeExact(first, second))
        val secondRamp = IntArray(256) { 0xffabcdef.toInt() }
        for (y in 0 until 12) {
            val width = if (y == 5 || y == 11) 192 else 1600
            val actual = IntArray(width)
            merged.row(IntArray(width) { it }, y, IntArray(width) { Color.WHITE }, 0, null, null, actual) {
                if (it == firstPaper) firstRamp else secondRamp
            }
            val expectedColor = if (y < 6) firstRamp[255] else secondRamp[255]
            assertArrayEquals("Merged row $y must retain its original ordered decisions",
                IntArray(width) { if (it % 2 == 0) expectedColor else 0 }, actual)
        }
        assertTrue("An over-budget merge must return no context", RegionInkContext.mergeExact(first, spans(secondPaper, 6, 4097)) == null)
    }

    @Test fun semanticPaperGrainUsesTheSamePageOriginAfterCroppingAndZooming() {
        val full = Bitmap.createBitmap(256, 128, Bitmap.Config.ARGB_8888)
        val crop = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
        try {
            val settings = ThemeSettings(ReadingMode.SEPIA, paperRoughness = 100)
            PaperTexture.background(Canvas(full), full.width, full.height, settings)
            PaperTexture.background(Canvas(crop), crop.width, crop.height, settings,
                originX = 32f, originY = 16f, scaleX = .5f, scaleY = .5f)
            for (y in 0 until crop.height) for (x in 0 until crop.width)
                assertEquals(full.getPixel(32 + x / 2, 16 + y / 2), crop.getPixel(x, y))
        } finally { full.recycle(); crop.recycle() }
    }

    @Test fun independentlyRasterizedEdgesBorrowOnlyCompatibleInkSupport() {
        independentlyRasterizedGlyphUsesCompatibleNeighborFill()
        neutralPanelBesideGlyphDoesNotBorrowFill(Color.WHITE)
        neutralPanelBesideGlyphDoesNotBorrowFill(0xfffcfcfc.toInt())
        rejectedTintedPanelBesideGlyphKeepsItsSourcePolicy(30)
        rejectedTintedPanelBesideGlyphKeepsItsSourcePolicy(31)
    }

    // Reduced policy fixture: known opaque glyph cores are proven seeds. Probe AA cells
    // intentionally remain unseeded, as can happen at an independently rasterized edge.
    // This does not claim the complete detector reproduces a particular native fixture.
    private fun independentlyRasterizedGlyphUsesCompatibleNeighborFill() {
        val paper = 0xff86d07d.toInt()
        val settings = ThemeSettings(ReadingMode.ADAPTIVE)
        val path = Path().apply {
            addRect(RectF(10.6f, 4f, 12.4f, 20f), Path.Direction.CW)
            addRect(RectF(10.6f, 18f, 18.4f, 20f), Path.Direction.CW)
        }
        val probe = renderGlyph(path, paper, 24, 24, 0f, 0f, 24f, 24f)
        val detail = renderGlyph(path, paper, 256, 256, 10f, 8f, 1f, 4f)
        try {
            val exact = coreSeeds(probe, paper)
            val supported = exact.withFillSupport(24, 24) { y, row -> probe.getPixels(row, 0, 24, 0, y, 24, 1) }
            assertEquals(Color.WHITE, probe.getPixel(11, 9))
            assertTrue(DocumentColors.inkCoverage(probe.getPixel(10, 9), paper, Color.WHITE) in 1..254)
            val theme = PixelTheme(settings)
            val ramp = requireNotNull(DocumentColors.inkRamp(theme.color(Color.WHITE), theme.color(paper)))
            var newlyRenderedInk = 0
            var antialiasedInk = 0
            val columns = IntArray(detail.width) { 10 }
            val pixels = readPixels(detail)
            for (y in 0 until detail.height) {
                val sourceY = 8 + y / 64
                val offset = y * detail.width
                val before = IntArray(detail.width)
                val after = IntArray(detail.width)
                exact.row(columns, sourceY, pixels, offset, null, null, before) { ramp }
                supported.row(columns, sourceY, pixels, offset, null, null, after) { ramp }
                for (x in columns.indices) {
                    assertEquals(0, before[x])
                    val coverage = DocumentColors.inkCoverage(pixels[offset + x], paper, Color.WHITE)
                    when (coverage) {
                        0 -> assertEquals(0, after[x])
                        255 -> {
                            assertEquals(ramp[255], after[x])
                            newlyRenderedInk++
                        }
                        else -> {
                            assertTrue(coverage in 1..254)
                            assertEquals(ramp[coverage], after[x])
                            antialiasedInk++
                        }
                    }
                }
            }
            assertTrue("The independently drawn edge must exercise missing coarse membership", newlyRenderedInk > 10_000)
            assertTrue("Subpixel edge coverage must remain independently rasterized", antialiasedInk > 0)
            // Borrowed support may fill missing ink, but must not replace a valid local decision.
            val colors = intArrayOf(0xff123456.toInt())
            supported.row(intArrayOf(10), 9, intArrayOf(Color.WHITE), 0, null, null, colors) { ramp }
            assertEquals(0xff123456.toInt(), colors[0])
            assertTrue(supported.byteCount <= RegionThemeContext.MAX_BYTE_COUNT)
        } finally { probe.recycle(); detail.recycle() }
    }

    private fun neutralPanelBesideGlyphDoesNotBorrowFill(panel: Int) {
        val paper = 0xff86d07d.toInt()
        val inkRamp = IntArray(256) { it }
        val path = Path().apply { addRect(RectF(10f, 4f, 12f, 20f), Path.Direction.CW) }
        fun render(width: Int, height: Int, left: Float, top: Float, spanX: Float, spanY: Float): Bitmap {
            val bitmap = renderGlyph(path, paper, width, height, left, top, spanX, spanY)
            Canvas(bitmap).apply {
                scale(width / spanX, height / spanY); translate(-left, -top)
                drawRect(12.4f, 0f, 24f, 24f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = panel })
            }
            return bitmap
        }
        val probe = render(24, 24, 0f, 0f, 24f, 24f)
        val detail = render(256, 256, 12f, 8f, 1f, 4f)
        try {
            // Only the authored glyph is evidence: the visually similar panel is not an ink seed.
            val exact = RegionInkContext().apply {
                for (y in 4 until 20) append(y, IntArray(24).apply { this[10] = paper; this[11] = paper })
            }
            assertTrue(DocumentColors.inkCoverage(probe.getPixel(12, 9), paper, Color.WHITE) in 1..254)
            val supported = exact.withFillSupport(24, 24) { y, row -> probe.getPixels(row, 0, 24, 0, y, 24, 1) }
            val columns = IntArray(detail.width) { 12 }
            val pixels = readPixels(detail)
            var panelPixels = 0
            for (y in 0 until detail.height) {
                val offset = y * detail.width
                val colors = IntArray(detail.width)
                supported.row(columns, 8 + y / 64, pixels, offset, null, null, colors) { inkRamp }
                for (x in columns.indices) if (pixels[offset + x] == panel) {
                    assertEquals("Neutral panel must not borrow ink", 0, colors[x])
                    panelPixels++
                }
            }
            assertTrue(panelPixels > 10_000)
        } finally { probe.recycle(); detail.recycle() }
    }

    private fun rejectedTintedPanelBesideGlyphKeepsItsSourcePolicy(glyphLeft: Int) {
        val paper = 0xff86d07d.toInt()
        val panel = DocumentColors.blend(paper, Color.WHITE, 167)
        val width = 128
        val height = 96
        val pixels = Array(height) { y -> IntArray(width) { x ->
            when {
                x == 71 -> Color.BLACK
                y in 2 until 10 && x in glyphLeft until glyphLeft + 3 -> Color.WHITE
                y in 10 until 82 && x in 33 until 71 -> panel
                else -> paper
            }
        } }
        val exact = RegionInkContext().apply {
            for (y in 2 until 10) append(y, IntArray(width) { x ->
                if (x in glyphLeft until glyphLeft + 3) paper else 0
            })
        }
        val rejected = RegionInkContext().apply {
            for (y in 10 until 82) append(y, IntArray(width) { x ->
                if (x in 33 until 71) RegionInkContext.REJECTED else 0
            }, rejections = true)
        }
        val ramp = IntArray(256) { it }
        val unguarded = exact.withFillSupport(width, height) { y, row -> pixels[y].copyInto(row) }
        val guarded = exact.withFillSupport(width, height, rejected) { y, row -> pixels[y].copyInto(row) }
        val color = IntArray(1)
        unguarded.row(intArrayOf(33), 10, intArrayOf(panel), 0, null, null, color) { ramp }
        assertEquals(167, color[0])
        color.fill(0)
        guarded.row(intArrayOf(33), 10, intArrayOf(panel), 0, null, null, color) { ramp }
        assertEquals(0, color[0])
        guarded.row(intArrayOf(glyphLeft + 2), 9, intArrayOf(Color.WHITE), 0, null, null, color) { ramp }
        assertEquals(255, color[0])
    }

    private fun coreSeeds(probe: Bitmap, paper: Int) = RegionInkContext().apply {
        for (y in 0 until probe.height) append(y, IntArray(probe.width) { x -> if (probe.getPixel(x, y) == Color.WHITE) paper else 0 })
    }

    private fun renderGlyph(path: Path, paper: Int, width: Int, height: Int,
        left: Float, top: Float, spanX: Float, spanY: Float): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmap ->
            bitmap.eraseColor(paper)
            Canvas(bitmap).apply {
                scale(width / spanX, height / spanY); translate(-left, -top)
                drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
            }
        }

    private fun readPixels(bitmap: Bitmap): IntArray =
        IntArray(bitmap.width * bitmap.height).also {
            bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        }
}
