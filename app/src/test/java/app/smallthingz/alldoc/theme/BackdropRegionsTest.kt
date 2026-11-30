package app.smallthingz.alldoc.theme

import org.junit.Assert.*
import org.junit.Test

class BackdropRegionsTest {
    @Test fun projectedImageBoundsShareCropRoundingWithoutSnappingFractionalEdges() {
        fun edge(value: Float, start: Float, end: Float, size: Int, upper: Boolean) =
            projectRasterEdge(value.toDouble(), Math.ulp(value).toDouble() * .5, start, end - start, size, upper)
        assertEquals(80, edge(.5f, .3f, .8f, 200, false))
        assertEquals(180, edge(.75f, .3f, .8f, 200, true))
        assertEquals(0, edge(.5f, .65f, .95f, 120, false))
        assertEquals(40, edge(.75f, .65f, .95f, 120, true))
        assertEquals(79, edge(.5f, .301f, .801f, 200, false))
        assertEquals(80, edge(.5f, .301f, .801f, 200, true))
    }

    @Test fun projectedPlatesKeepIntegerCropEdgesWithoutSnappingRealSubpixelEdges() {
        val sourceWidth = 400
        val source = IntArray(sourceWidth * sourceWidth) { at ->
            if (at % sourceWidth in 200 until 300 && at / sourceWidth in 200 until 300) 0xff00aa00.toInt() else -1
        }
        val regions = scan(source, sourceWidth, 64)
        assertFalse(regions.isEmpty)
        data class Crop(val start: Float, val fraction: Float, val width: Int, val first: Int, val last: Int)
        for (crop in listOf(Crop(.3f, .5f, 200, 80, 180), Crop(.65f, .3f, 120, 0, 40),
            Crop(.301f, .5f, 200, 79, 180))) {
            val projected = regions.project(sourceWidth, crop.width, crop.width, crop.start, crop.start, crop.fraction, crop.fraction)
            val all = LongArray((crop.width * crop.width + 63) / 64)
            val neutral = LongArray(all.size)
            assertTrue(projected.masks(0, crop.width, all, neutral))
            for (y in 0 until crop.width) for (x in 0 until crop.width) {
                val at = y * crop.width + x
                val selected = all[at ushr 6] and (1L shl (at and 63)) != 0L
                assertEquals("Plate edge at $x,$y for $crop", x in crop.first until crop.last && y in crop.first until crop.last, selected)
            }
        }
    }

    @Test fun knownDarkPaperAdmitsOneColoredInkFamilyWithoutBroadeningUnknownImages() {
        val width = 256
        val height = 128
        val paper = 0xff000000.toInt()
        val ink = 0xff3366cc.toInt()
        val pixels = IntArray(width * height) { index ->
            val x = index % width
            val y = index / width
            when {
                y !in 32 until 72 || x !in 48 until 56 -> paper
                x == 48 -> DocumentColors.blend(paper, ink, 64)
                x == 55 -> DocumentColors.blend(paper, ink, 128)
                else -> ink
            }
        }
        for (band in intArrayOf(1, 17, 64)) {
            assertTrue("Unknown image policy stays conservative", scan(pixels, width, band).isEmpty)
            val regions = scan(pixels, width, band, allowNeutralColoredInk = true)
            assertFalse("Complete vector hints retain dark paper", regions.isEmpty)
            val all = LongArray((pixels.size + 63) / 64)
            val neutral = all.copyOf()
            assertTrue(regions.masks(0, height, all, neutral))
            assertArrayEquals("Colored lettering does not change the neutral paper role", all, neutral)
            assertTrue(all.all { it == -1L })
            regions.prepareInk()
            val output = pixels.copyOf()
            for (y in 0 until height) regions.adaptInk(output, y * width, y, null)
            assertEquals(paper, output[0])
            assertTrue(DocumentColors.contrast(output[40 * width + 50], paper) >= 4.5)
            for (index in pixels.indices) assertTrue("AA contrast at $index",
                DocumentColors.contrast(output[index], paper) + 1e-12 >= DocumentColors.contrast(pixels[index], paper))
            val protected = pixels.copyOf()
            val images = LongArray(all.size) { -1L }
            for (y in 0 until height) regions.adaptInk(protected, y * width, y, images)
            assertArrayEquals("Known images stay byte exact", pixels, protected)
        }
    }

    @Test fun knownDarkPaperKeepsMixedInkWithoutGuessingAnAntialiasFamily() {
        val width = 256
        val height = 128
        val paper = 0xff000000.toInt()
        val pixels = IntArray(width * height) { index ->
            val x = index % width
            val y = index / width
            val ink = if (x < 128) 0xff3366cc.toInt() else 0xffcc3333.toInt()
            when {
                y !in 32 until 72 || x % 128 !in 48 until 56 -> paper
                x % 128 == 48 -> DocumentColors.blend(paper, ink, 64)
                x % 128 == 55 -> DocumentColors.blend(paper, ink, 128)
                else -> ink
            }
        }
        for (band in intArrayOf(1, 17, 64)) {
            assertTrue("Unknown image admission is unchanged", scan(pixels, width, band).isEmpty)
            val regions = scan(pixels, width, band, allowNeutralColoredInk = true)
            assertFalse("Mixed vector lettering must not discard its dark paper", regions.isEmpty)
            val all = LongArray((pixels.size + 63) / 64)
            val neutral = all.copyOf()
            assertTrue(regions.masks(0, height, all, neutral))
            assertTrue(all.all { it == -1L })
            assertArrayEquals(all, neutral)
            regions.prepareInk()
            val output = pixels.copyOf()
            for (y in 0 until height) regions.adaptInk(output, y * width, y, null)
            assertArrayEquals("Unknown mixed AA families retain every original color and contrast", pixels, output)
        }
    }

    @Test fun chromaticPanelCorrectionsDoNotWeakenActualAntialiasPixels() {
        val width = 320
        val height = 160
        for ((ink, paper) in arrayOf(0xff1045d1.toInt() to 0xffd80623.toInt(),
            0xff00b2b9.toInt() to 0xffd4010c.toInt())) {
            val pixels = IntArray(width * height) { index ->
                val x = index % width; val y = index / width
                when {
                    x !in 8 until 312 || y !in 8 until 152 -> -1
                    y in 64 until 76 && x in 32 until 288 -> DocumentColors.blend(paper, ink, x - 32)
                    else -> paper
                }
            }
            for (band in intArrayOf(1, 17, 64)) {
                val regions = scan(pixels, width, band)
                assertFalse(regions.isEmpty)
                regions.prepareInk()
                val output = pixels.copyOf()
                for (y in 0 until height) regions.adaptInk(output, y * width, y, null)
                var changed = 0
                for (index in pixels.indices) {
                    if (output[index] != pixels[index]) {
                        changed++
                        assertTrue(DocumentColors.contrast(output[index], paper) + 1e-12 >=
                            DocumentColors.contrast(pixels[index], paper))
                    }
                }
                assertTrue("Identified low-contrast lettering must actually improve", changed > 100)
                assertEquals(paper, output[40 * width + 100])
                assertEquals(-1, output[0])
            }
        }
    }


    @Test fun coloredLetteringKeepsPanelAndCoverageAcrossBandsButNeverTouchesKnownImages() {
        val width = 240
        val height = 100
        val paper = 0xff18a303.toInt()
        val ink = 0xff235d75.toInt()
        val ramp = requireNotNull(DocumentColors.inkRamp(ink, paper))
        val pixels = IntArray(width * height) { index ->
            val x = index % width; val y = index / width
            when {
                x !in 16 until 224 || y !in 12 until 88 -> -1
                y in 28 until 64 && x in 60 until 68 ->
                    DocumentColors.blend(paper, ink, if (x == 60 || x == 67) 100 else 255)
                y in 28 until 64 && x in 112 until 118 -> -1
                else -> paper
            }
        }
        for (band in intArrayOf(1, 17, 64)) {
            val regions = scan(pixels, width, band)
            assertFalse(regions.isEmpty)
            regions.prepareInk()
            val output = pixels.copyOf()
            for (y in 0 until height) regions.adaptInk(output, y * width, y, null)
            for (index in output.indices) {
                val coverage = DocumentColors.inkCoverage(pixels[index], paper, ink)
                val expected = if (coverage > 0) ramp[coverage] else pixels[index]
                assertEquals("band=$band pixel=$index", expected, output[index])
            }
            assertTrue(DocumentColors.contrast(output[40 * width + 64], paper) >= 4.5)
            val protected = LongArray((pixels.size + 63) / 64) { -1L }
            val unchanged = pixels.copyOf()
            for (y in 0 until height) regions.adaptInk(unchanged, y * width, y, protected)
            assertArrayEquals(pixels, unchanged)
            val partial = pixels.copyOf()
            partial[40 * width + 64] = (partial[40 * width + 64] and 0x00ffffff) or 0xf0000000.toInt()
            val translucent = partial[40 * width + 64]
            regions.adaptInk(partial, 40 * width, 40, null)
            assertEquals("Unknown alpha compositing cannot establish opaque contrast", translucent, partial[40 * width + 64])
        }
        // A framed multicolor image is not a single colored lettering/antialias family.
        val photo = pixels.copyOf()
        for (y in 28 until 64) for (x in 60 until 68)
            photo[y * width + x] = if ((x + y) % 2 == 0) 0xff112288.toInt() else 0xffaa2211.toInt()
        assertTrue(scan(photo, width, 17).isEmpty)
    }

    @Test fun resampledOfficeTitleAdmitsItsInkWithoutAdmittingTheBody() {
        val width = 512
        val height = 288
        // Retained owned slide 5: host native 2800 -> filtered 1600x900 -> 512x288.
        // This exact host raster is not a claim of Android resampling/font pixel parity.
        val raw = requireNotNull(javaClass.getResourceAsStream("/theme/pptx-slide5-two-step.rgba.zlib")).use { input ->
            java.util.zip.InflaterInputStream(input).use { it.readNBytes(width * height * 4 + 1) }
        }
        assertEquals(width * height * 4, raw.size)
        assertEquals("51f9be438aade2313b18433bcea0f02808e662ac90419fc936eaef4e8407d59e",
            java.security.MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") {
                (it.toInt() and 255).toString(16).padStart(2, '0')
            })
        val pixels = IntArray(width * height) { index ->
            val at = index * 4
            ((raw[at + 3].toInt() and 255) shl 24) or ((raw[at].toInt() and 255) shl 16) or
                ((raw[at + 1].toInt() and 255) shl 8) or (raw[at + 2].toInt() and 255)
        }
        val paper = 0xff18a303.toInt()
        val ink = 0xff235d75.toInt()
        // Outward-rounded title bounds from the owned PPTX XML; body starts below this box.
        val left = (540000L * width / 10080625).toInt()
        val right = ((9180000L * width + 10080625 - 1) / 10080625).toInt()
        val top = (720000L * height / 5670550).toInt()
        val bottom = ((1800000L * height + 5670550 - 1) / 5670550).toInt()
        var previousOutput: IntArray? = null
        var previousMask: LongArray? = null
        for (band in intArrayOf(1, 17, 64)) {
            val regions = scan(pixels, width, band, allowNeutralColoredInk = true)
            assertFalse(regions.transparent)
            val mask = LongArray((pixels.size + 63) / 64)
            regions.masks(0, height, mask, LongArray(mask.size))
            regions.prepareInk()
            val output = pixels.copyOf()
            for (y in 0 until height) regions.adaptInk(output, y * width, y, null)
            var cores = 0
            var fills = 0
            for (index in pixels.indices) {
                val x = index % width
                val y = index / width
                val title = x in left until right && y in top until bottom
                val marked = mask[index ushr 6] and (1L shl (index and 63)) != 0L
                if (!title) {
                    assertFalse("No new body/outside admission, band=$band pixel=$index", marked)
                    assertEquals("Outside-title ink is unchanged, band=$band pixel=$index", pixels[index], output[index])
                }
                if (pixels[index] == paper) {
                    fills++
                    assertEquals("Exact fill stays unchanged, band=$band pixel=$index", paper, output[index])
                }
                if (title && pixels[index] == ink) {
                    cores++
                    assertTrue("Actual title core must be covered, band=$band pixel=$index", marked)
                    assertTrue("Actual title contrast, band=$band pixel=$index", DocumentColors.contrast(output[index], paper) >= 4.5)
                }
            }
            assertTrue("The raster must include actual title cores", cores > 0)
            assertTrue("The raster must include actual flat fill", fills > 0)
            previousOutput?.let { assertArrayEquals("Output is independent of scan bands", it, output) }
            previousMask?.let { assertArrayEquals("Coverage is independent of scan bands", it, mask) }
            previousOutput = output
            previousMask = mask
            val protected = LongArray(mask.size) { -1L }
            val untouched = pixels.copyOf()
            for (y in 0 until height) regions.adaptInk(untouched, y * width, y, protected)
            assertArrayEquals("Known image pixels remain byte exact", pixels, untouched)
        }
        // These assertions cover BackdropRegions, not full BitmapTheme output or body-theme parity.
    }

    @Test fun oneQuantizedFirstRowCornerCanSettleOnEitherSide() {
        val width = 128
        val height = 80
        val paper = 0xff18a303.toInt()
        val ink = 0xff235d75.toInt()
        for ((growLeft, growRight) in listOf(true to false, false to true, true to true)) {
            val left = if (growLeft) 23 else 24
            val right = if (growRight) 105 else 104
            val pixels = IntArray(width * height) { index ->
                val x = index % width
                val y = index / width
                when {
                    y !in 16 until 64 || x !in left until right -> -1
                    y == 16 && x == 23 -> 0xff18a203.toInt()
                    y == 16 && x == 104 -> 0xff17a303.toInt()
                    y in 32 until 48 && x in 40 until 44 -> ink
                    else -> paper
                }
            }
            for (band in intArrayOf(1, 17, 64)) {
                val regions = scan(pixels, width, band, allowNeutralColoredInk = true)
                val mask = LongArray((pixels.size + 63) / 64)
                val neutral = LongArray(mask.size)
                regions.masks(0, height, mask, neutral)
                regions.prepareInk()
                val output = pixels.copyOf()
                for (y in 0 until height) regions.adaptInk(output, y * width, y, null)
                for (index in pixels.indices) {
                    val expected = index % width in left until right && index / width in 16 until 64
                    val marked = mask[index ushr 6] and (1L shl (index and 63)) != 0L
                    assertEquals("Coverage left=$growLeft right=$growRight band=$band pixel=$index", expected, marked)
                    if (pixels[index] == ink) assertTrue(DocumentColors.contrast(output[index], paper) >= 4.5)
                    else assertEquals("Corner/fill/non-ink colors stay exact", pixels[index], output[index])
                }
                assertTrue("A chromatic panel stays chromatic", neutral.all { it == 0L })
            }
        }
    }

    @Test fun firstRowCornerToleranceDoesNotAdmitGrowingOrConflictingShapes() {
        val width = 128
        val height = 80
        val paper = 0xff18a303.toInt()
        val fringe = 0xff18a203.toInt()
        val ink = 0xff235d75.toInt()
        val cases = listOf("two-pixel growth", "later growth", "repeated growth", "nonflat new row", "split first row",
            "two-unit corner", "translucent corner", "translucent fill", "active overlap", "completed overlap", "multicolor interior")
        for (kind in cases) {
            val growRight = kind == "active overlap"
            val pixels = IntArray(width * height) { index ->
                val x = index % width
                val y = index / width
                val left = if (!growRight && y > 16) 23 else 24
                val right = if (growRight && y > 16) 105 else 104
                when {
                    y == 16 && x == (if (growRight) 104 else 23) -> fringe
                    y !in 16 until 64 || x !in left until right -> -1
                    y in 32 until 48 && x in 40 until 44 -> ink
                    else -> paper
                }
            }
            fun pixel(x: Int, y: Int, color: Int) { pixels[y * width + x] = color }
            when (kind) {
                "two-pixel growth" -> {
                    pixel(22, 16, fringe)
                    for (y in 17 until 64) pixel(22, y, paper)
                }
                "later growth" -> pixel(23, 17, fringe)
                "repeated growth" -> {
                    pixel(22, 17, fringe)
                    for (y in 18 until 64) pixel(22, y, paper)
                }
                "nonflat new row" -> pixel(60, 17, ink)
                "split first row" -> for (x in 60 until 64) pixel(x, 16, ink)
                "two-unit corner" -> pixel(23, 16, 0xff18a103.toInt())
                "translucent corner" -> pixel(23, 16, 0xfe18a203.toInt())
                "translucent fill" -> for (y in 16 until 64) for (x in 23 until 104)
                    pixel(x, y, if (y == 16 && x == 23) 0xff18a203.toInt() else 0xfe18a303.toInt())
                "active overlap" -> for (y in 16 until 64) for (x in (if (y == 16) 104 else 105) until 126)
                    pixel(x, y, fringe)
                "completed overlap" -> for (y in 8 until 17) for (x in 2 until 24) pixel(x, y, fringe)
                "multicolor interior" -> for (y in 24 until 52) for (x in 32 until 92)
                    pixel(x, y, if ((x + y) % 2 == 0) 0xff112288.toInt() else 0xffaa2211.toInt())
            }
            for (band in intArrayOf(1, 17, 64)) {
                val regions = scan(pixels, width, band, allowNeutralColoredInk = true)
                val mask = LongArray((pixels.size + 63) / 64)
                regions.masks(0, height, mask, LongArray(mask.size))
                regions.prepareInk()
                val output = pixels.copyOf()
                for (y in 0 until height) regions.adaptInk(output, y * width, y, null)
                for (y in 16 until 64) for (x in 24 until 104) {
                    val index = y * width + x
                    assertFalse("$kind must not admit the main panel, band=$band at$x,$y",
                        mask[index ushr 6] and (1L shl (index and 63)) != 0L)
                }
                assertArrayEquals("$kind must not recolor unknown content, band=$band", pixels, output)
                val neighborIndex = 12 * width + 12
                if (kind == "completed overlap") assertTrue("The completed neighbor remains admitted",
                    mask[neighborIndex ushr 6] and (1L shl (neighborIndex and 63)) != 0L)
            }
        }
    }

    @Test fun closedPanelsKeepTheirEdgesAndLetteringAcrossStreamingBands() {
        val width = 257
        val height = 193
        val paper = 0xff101010.toInt()
        for (top in intArrayOf(0, 1, 31, 63, 121)) {
            val pixels = IntArray(width * height) { index ->
                val x = index % width; val y = index / width - top
                when {
                    x >= 192 || y !in 0 until 72 -> -1
                    y in 12 until 60 && (x in 40 until 46 || x in 80 until 86) ||
                        y in 34 until 40 && x in 40 until 86 -> -1
                    y in 12 until 60 && (x == 39 || x == 86) -> 0xff9a9a9a.toInt()
                    else -> paper
                }
            }
            for (band in intArrayOf(1, 17, 64)) {
                val regions = scan(pixels, width, band)
                assertFalse("top=$top band=$band", regions.isEmpty)
                assertFalse(regions.transparent)
                for (first in 0 until height step 64) {
                    val rows = minOf(64, height - first)
                    val all = LongArray((width * rows + 63) / 64 + 1) { -1L }
                    val neutral = all.copyOf()
                    regions.masks(first, rows, all, neutral)
                    assertArrayEquals("A neutral panel has both roles", all, neutral)
                    for (index in 0 until all.size * 64) {
                        val expected = index < width * rows && index % width < 192 &&
                            first + index / width in top until top + 72
                        val actual = all[index ushr 6] and (1L shl (index and 63)) != 0L
                        if (expected != actual) fail("top=$top band=$band first=$first pixel=$index")
                    }
                }
            }
        }
    }

    @Test fun foregroundStrokesAndGrayscaleDetailAreNotBackgroundPlates() {
        val dark = 0xff101010.toInt()
        for (kind in listOf("HE", "I", "underline", "framed image", "dark framed image", "row gradient", "column gradient")) {
            val width = if (kind == "HE") 720 else 320
            val height = if (kind == "HE") 160 else 120
            val pixels = IntArray(width * height) { -1 }
            fun fill(left: Int, right: Int, top: Int, bottom: Int, color: Int = dark) {
                for (y in top until bottom) pixels.fill(color, y * width + left, y * width + right)
            }
            when (kind) {
                "HE" -> {
                    fill(32, 58, 16, 144); fill(138, 164, 16, 144); fill(32, 164, 67, 93)
                    fill(204, 230, 16, 144)
                    for (top in intArrayOf(16, 67, 118)) fill(204, 336, top, top + 26)
                }
                "I" -> fill(142, 166, 28, 88)
                "underline" -> fill(70, 230, 72, 84)
                "framed image", "dark framed image" -> {
                    fill(40, 280, 20, 100)
                    for (y in 37 until 83) for (x in 80 until 240) {
                        val gray = if (kind == "dark framed image") 20 + (x * 11 + y * 7) % 25
                            else 45 + (x * 11 + y * 7) % 166
                        pixels[y * width + x] = 0xff000000.toInt() or (gray * 0x010101)
                    }
                }
                else -> for (index in pixels.indices) {
                    val position = if (kind == "row gradient") index / width else index % width
                    val gray = 45 + position % 166
                    pixels[index] = 0xff000000.toInt() or (gray * 0x010101)
                }
            }
            for (band in intArrayOf(17, 64)) {
                val regions = scan(pixels, width, band)
                assertTrue("$kind band=$band must retain its foreground/image role", regions.isEmpty)
                val all = LongArray((pixels.size + 63) / 64) { -1L }
                val neutral = all.copyOf()
                regions.masks(0, height, all, neutral)
                assertTrue("$kind must clear reused masks", all.all { it == 0L } && neutral.all { it == 0L })
            }
        }
    }

    @Test fun coloredPlateAdmissionUsesPageScaleInsteadOfDetailPixelCount() {
        for (scale in 1..3) {
            val width = 720 * scale
            val height = 192 * scale
            val pixels = IntArray(width * height) { index ->
                val x = index % width / scale
                val y = index / width / scale
                when {
                    // Too narrow or too short to be a plate at every detail tier.
                    x in 32 until 68 && y in 16 until 80 -> 0xff18a303.toInt()
                    x in 128 until 288 && y in 32 until 50 -> 0xff712580.toInt()
                    x in 320 until 680 && y in 16 until 176 ->
                        if (x in 400 until 408 && y in 48 until 128) -1 else 0xff18a303.toInt()
                    else -> -1
                }
            }
            for (band in intArrayOf(17, 64)) {
                val regions = scan(pixels, width, band)
                assertFalse("The large plate remains recognized at scale=$scale band=$band", regions.isEmpty)
                assertFalse(regions.transparent)
                for (top in 0 until height step 64) {
                    val rows = minOf(64, height - top)
                    val all = LongArray((width * rows + 63) / 64 + 1) { -1L }
                    val neutral = all.copyOf()
                    val muted = all.copyOf()
                    regions.masks(top, rows, all, neutral, muted)
                    for (index in 0 until all.size * 64) {
                        val x = index % width / scale
                        val y = (top + index / width) / scale
                        val expected = index < width * rows && x in 320 until 680 && y in 16 until 176
                        val actual = all[index ushr 6] and (1L shl (index and 63)) != 0L
                        if (expected != actual) fail("Scaled preservation mask: scale=$scale band=$band top=$top pixel=$index")
                    }
                    assertTrue("The colored plate is not neutral or muted",
                        neutral.all { it == 0L } && muted.all { it == 0L })
                }
            }
        }
    }

    @Test fun transparencyDiscardsEarlierCandidatesAndCancellationStopsScanning() {
        val width = 128
        val pixels = IntArray(width * 65) { if (it / width < 32) 0xff101010.toInt() else -1 }
        pixels[width * 64 + width - 1] = 0x70101010
        val regions = scan(pixels, width, 64)
        assertTrue(regions.transparent)
        assertTrue(regions.isEmpty)
        val cancelled = IllegalStateException("cancelled")
        var rows = 0
        try {
            BackdropRegions(width).scan(pixels, 65) { if (++rows == 3) throw cancelled }
            fail("Scan must honor cancellation between rows")
        } catch (error: IllegalStateException) {
            assertSame(cancelled, error)
            assertEquals(3, rows)
        }
    }

    @Test fun optionalTracePreservesMasksInkSourceAndBandIndependence() {
        val width = 128
        val height = 80
        val pixels = IntArray(width * height) { index ->
            val x = index % width; val y = index / width
            when {
                x in 8 until 56 && y in 8 until 40 ->
                    if (x in 16 until 24 && y in 16 until 28) 0xff235d75.toInt() else 0xff18a303.toInt()
                x in 72 until 120 && y in 8 until 64 ->
                    if (x in 80 until 84 && y in 16 until 28) -1 else 0xff101010.toInt()
                x in (if (y >= 58) 7 else 8) until 56 && y in 56 until 64 -> 0xff712580.toInt()
                else -> -1
            }
        }
        var expectedEvents: List<BackdropRegions.Trace.Event>? = null
        for (band in intArrayOf(1, 17, 64)) {
            val trace = BackdropRegions.Trace(73L)
            val ordinary = scan(pixels, width, band)
            val observed = scan(pixels, width, band, trace = trace)
            assertFalse(ordinary.isEmpty)
            assertEquals(ordinary.transparent, observed.transparent)
            val all = LongArray((pixels.size + 63) / 64)
            val neutral = LongArray(all.size)
            val muted = LongArray(all.size)
            val tracedAll = LongArray(all.size)
            val tracedNeutral = LongArray(all.size)
            val tracedMuted = LongArray(all.size)
            assertEquals(ordinary.masks(0, height, all, neutral, muted),
                observed.masks(0, height, tracedAll, tracedNeutral, tracedMuted))
            assertArrayEquals(all, tracedAll)
            assertArrayEquals(neutral, tracedNeutral)
            assertArrayEquals(muted, tracedMuted)
            ordinary.prepareInk(); observed.prepareInk()
            val expected = pixels.copyOf(); val actual = pixels.copyOf()
            for (y in 0 until height) {
                ordinary.adaptInk(expected, y * width, y, null)
                observed.adaptInk(actual, y * width, y, null)
            }
            assertArrayEquals(expected, actual)
            assertTrue("The fixture exercises actual contrast correction", expected[20 * width + 17] != pixels[20 * width + 17])
            val events = (0 until trace.eventCount).map(trace::event)
            assertTrue(events.filter { it.trigger != BackdropRegions.Trace.Trigger.INTERIOR }.all {
                it.coloredInkReject == BackdropRegions.Trace.ColoredInkReject.NOT_APPLICABLE &&
                    it.inkFamilyState == BackdropRegions.Trace.InkFamilyState.NOT_APPLICABLE
            })
            if (expectedEvents == null) expectedEvents = events else assertEquals(expectedEvents, events)
            assertEquals(73L, trace.operationId)
            assertEquals(3, trace.births)
            assertEquals(trace.qualifiedSeeds, trace.births + trace.previousRowBlockedSeeds + trace.activeOverlapBlockedSeeds)
            assertTrue(trace.previousRowBlockedSeeds > 0 && trace.activeOverlapBlockedSeeds > 0)
            assertEquals(2, trace.admissions)
            assertEquals(1, trace.drops)
            assertEquals(2, trace.finalRegions)
            assertTrue(trace.completed)
            assertEquals(0, trace.omittedEvents)
            observed.finish()
            observed.project(height, width, height, 0f, 0f, 1f, 1f).finish()
            assertEquals("Retained or projected regions do not append diagnostics", events, (0 until trace.eventCount).map(trace::event))
        }
    }

    @Test fun traceIdsSurvivePendingSlotReplacementAndDistinguishNormalClosureFromEof() {
        val width = 128
        val height = 40
        val pixels = IntArray(width * height) { index ->
            val x = index % width; val y = index / width
            when {
                x in 8 until 40 && y in 8 until 16 -> 0xff18a303.toInt()
                x in 64 until 104 && y in 8 until 32 -> 0xff712580.toInt()
                x in 8 until 40 && y >= 24 -> 0xff18a303.toInt()
                else -> -1
            }
        }
        val trace = BackdropRegions.Trace()
        scan(pixels, width, 17, trace = trace)
        val events = (0 until trace.eventCount).map(trace::event)
        assertEquals(listOf(1, 2, 3), events.filter { it.kind == BackdropRegions.Trace.Kind.BIRTH }.map { it.id })
        val admitted = events.filter { it.kind == BackdropRegions.Trace.Kind.ADMIT }
        assertEquals(listOf(1, 2, 3), admitted.map { it.id })
        assertEquals(listOf(8, 64, 8), admitted.map { it.left })
        assertEquals(listOf(40, 104, 40), admitted.map { it.right })
        assertEquals(listOf(8, 8, 24), admitted.map { it.top })
        assertEquals(listOf(16, 32, 40), admitted.map { it.bottom })
        assertEquals(listOf(BackdropRegions.Trace.Trigger.ENDPOINT, BackdropRegions.Trace.Trigger.ENDPOINT,
            BackdropRegions.Trace.Trigger.EOF), admitted.map { it.trigger })
        assertTrue(admitted.all { it.finishGuard == BackdropRegions.Trace.FinishGuard.ACCEPTED })
        assertEquals(BackdropRegions.Trace.GrowthGuard.NOT_ATTEMPTED, admitted.last().growthGuard)
        assertEquals(2, trace.peakPending)
        assertEquals(0, trace.drops)
    }

    @Test fun traceReportsOnlyTakenGrowthInteriorAndClosureGuards() {
        val width = 128
        val paper = 0xff18a303.toInt()
        val growing = IntArray(width * 32) { index ->
            val x = index % width; val y = index / width
            when {
                x == 16 && y == 8 -> 0xff18a203.toInt()
                x in 16 until 64 && y in 8 until 24 -> paper
                else -> -1
            }
        }
        val growth = BackdropRegions.Trace()
        scan(growing, width, 17, trace = growth)
        val grown = (0 until growth.eventCount).map(growth::event).single { it.kind == BackdropRegions.Trace.Kind.GROW }
        assertEquals(1, grown.id)
        assertEquals(16, grown.left); assertEquals(64, grown.right)
        assertEquals(8, grown.top); assertEquals(10, grown.bottom); assertEquals(9, grown.row)
        assertEquals(BackdropRegions.Trace.GrowthGuard.ACCEPTED, grown.growthGuard)
        assertEquals(1, growth.admissions)

        fun rejected(pixels: IntArray): BackdropRegions.Trace.Event {
            val trace = BackdropRegions.Trace()
            scan(pixels, width, 17, trace = trace)
            return (0 until trace.eventCount).map(trace::event).single { it.kind == BackdropRegions.Trace.Kind.DROP }
        }
        val later = IntArray(width * 32) { index ->
            val x = index % width; val y = index / width
            if (x in (if (y >= 12) 7 else 8) until 40 && y in 8 until 24) paper else -1
        }
        val endpoint = rejected(later)
        assertEquals(BackdropRegions.Trace.Trigger.ENDPOINT, endpoint.trigger)
        assertEquals(BackdropRegions.Trace.GrowthGuard.SEED_STATE, endpoint.growthGuard)
        assertEquals(BackdropRegions.Trace.FinishGuard.NOT_ATTEMPTED, endpoint.finishGuard)
        assertEquals(12, endpoint.row)

        val mixed = IntArray(width * 32) { index ->
            if (index % width in 8 until 40 && index / width in 8 until 24) paper else -1
        }
        mixed[12 * width + 16] = 0xff0000ff.toInt()
        mixed[12 * width + 17] = 0xffff0000.toInt()
        val interior = rejected(mixed)
        assertEquals(BackdropRegions.Trace.Trigger.INTERIOR, interior.trigger)
        assertEquals(BackdropRegions.Trace.GrowthGuard.NOT_ATTEMPTED, interior.growthGuard)
        assertEquals(BackdropRegions.Trace.FinishGuard.NOT_ATTEMPTED, interior.finishGuard)
        assertEquals(BackdropRegions.Trace.ColoredInkReject.INCOMPATIBLE_FAMILY, interior.coloredInkReject)
        assertEquals(BackdropRegions.Trace.InkFamilyState.SEEDED, interior.inkFamilyState)
        assertEquals(12, interior.row)

        val short = IntArray(width * 16) { index ->
            if (index % width in 8 until 40 && index / width in 8 until 10) paper else -1
        }
        val closure = rejected(short)
        assertEquals(BackdropRegions.Trace.Trigger.ENDPOINT, closure.trigger)
        assertEquals(BackdropRegions.Trace.FinishGuard.HEIGHT, closure.finishGuard)
        assertEquals(10, closure.row)
    }

    @Test fun traceEventOverflowRetainsExactSummaryAndRenderedMasks() {
        val width = 128
        val height = 64
        val pixels = IntArray(width * height) { index ->
            val x = index % width; val y = index / width
            if (x in 8 until 100 && y >= 2 && (y - 2) / 6 < 10 && (y - 2) % 6 < 4) 0xff18a303.toInt() else -1
        }
        val trace = BackdropRegions.Trace()
        val traced = scan(pixels, width, 17, trace = trace)
        val ordinary = scan(pixels, width, 17)
        val expected = LongArray((pixels.size + 63) / 64)
        val actual = LongArray(expected.size)
        ordinary.masks(0, height, expected, LongArray(expected.size))
        traced.masks(0, height, actual, LongArray(actual.size))
        assertArrayEquals(expected, actual)
        assertEquals(16, trace.eventCount)
        assertEquals(4, trace.omittedEvents)
        assertEquals(10, trace.births)
        assertEquals(10, trace.admissions)
        assertEquals(0, trace.drops)
        assertEquals(10, trace.finalRegions)
        assertTrue(trace.completed)
        assertEquals(8, trace.event(15).id)
        assertEquals(BackdropRegions.Trace.Kind.ADMIT, trace.event(15).kind)
    }

    @Test fun traceKeepsTransparencyAndCancellationOutcomesHonest() {
        val width = 128
        val pixels = IntArray(width * 24) { index ->
            if (index % width in 8 until 40 && index / width in 8 until 20) 0xff18a303.toInt() else -1
        }
        pixels[12 * width + 127] = 0x70ffffff
        val trace = BackdropRegions.Trace()
        val regions = scan(pixels, width, 17, trace = trace)
        assertTrue(regions.transparent)
        assertTrue(regions.isEmpty)
        assertEquals(1, trace.births)
        assertEquals(1, trace.transparencyClearedCandidates)
        assertEquals(0, trace.capacityClearedCandidates)
        assertEquals(0, trace.finalRegions)
        assertTrue(trace.completed)

        val cancelled = IllegalStateException("cancelled")
        for (observed in listOf(false, true)) {
            val partial = BackdropRegions.Trace()
            val detector = if (observed) BackdropRegions(width, false, partial) else BackdropRegions(width)
            var checked = 0
            try {
                detector.scan(pixels, 24) { if (++checked == 10) throw cancelled }
                fail("Cancellation must retain the original failure")
            } catch (error: IllegalStateException) {
                assertSame(cancelled, error)
                assertEquals(10, checked)
            }
            assertFalse("A cancelled scan is not a complete context", partial.completed)
        }
    }

    @Test fun interiorRejectionMetadataDistinguishesTakenAlphaPolicyAndFamilyBranches() {
        val width = 128
        val height = 32
        data class Case(val name: String, val paper: Int, val inks: IntArray, val allowNeutral: Boolean,
            val reject: BackdropRegions.Trace.ColoredInkReject, val family: BackdropRegions.Trace.InkFamilyState)
        val cases = listOf(
            Case("value alpha", 0xff18a303.toInt(), intArrayOf(0xfe0000ff.toInt()), false,
                BackdropRegions.Trace.ColoredInkReject.VALUE_ALPHA, BackdropRegions.Trace.InkFamilyState.EMPTY),
            Case("value alpha precedes background alpha", 0xfe18a303.toInt(), intArrayOf(0xfe0000ff.toInt()), false,
                BackdropRegions.Trace.ColoredInkReject.VALUE_ALPHA, BackdropRegions.Trace.InkFamilyState.EMPTY),
            Case("background alpha", 0xfe18a303.toInt(), intArrayOf(0xff0000ff.toInt()), false,
                BackdropRegions.Trace.ColoredInkReject.BACKGROUND_ALPHA, BackdropRegions.Trace.InkFamilyState.EMPTY),
            Case("neutral policy", 0xff101010.toInt(), intArrayOf(0xff0000ff.toInt()), false,
                BackdropRegions.Trace.ColoredInkReject.NEUTRAL_POLICY, BackdropRegions.Trace.InkFamilyState.EMPTY),
            Case("incompatible family", 0xff18a303.toInt(), intArrayOf(0xff0000ff.toInt(), 0xffff0000.toInt()), false,
                BackdropRegions.Trace.ColoredInkReject.INCOMPATIBLE_FAMILY, BackdropRegions.Trace.InkFamilyState.SEEDED),
            Case("seeded then value alpha", 0xff18a303.toInt(), intArrayOf(0xff0000ff.toInt(), 0xfeff0000.toInt()), false,
                BackdropRegions.Trace.ColoredInkReject.VALUE_ALPHA, BackdropRegions.Trace.InkFamilyState.SEEDED),
            Case("mixed neutral then value alpha", 0xff101010.toInt(),
                intArrayOf(0xff0000ff.toInt(), 0xffff0000.toInt(), 0xfe0000ff.toInt()), true,
                BackdropRegions.Trace.ColoredInkReject.VALUE_ALPHA, BackdropRegions.Trace.InkFamilyState.MIXED_NEUTRAL),
        )
        for (case in cases) for (band in intArrayOf(1, 17, 64)) {
            val pixels = IntArray(width * height) { index ->
                if (index % width in 8 until 40 && index / width in 8 until 24) case.paper else -1
            }
            case.inks.copyInto(pixels, 12 * width + 16)
            val trace = BackdropRegions.Trace()
            val traced = scan(pixels, width, band, case.allowNeutral, trace)
            val ordinary = scan(pixels, width, band, case.allowNeutral)
            assertEquals(case.name, ordinary.isEmpty, traced.isEmpty)
            assertEquals(case.name, ordinary.transparent, traced.transparent)
            val expected = LongArray((pixels.size + 63) / 64)
            val actual = LongArray(expected.size)
            ordinary.masks(0, height, expected, LongArray(expected.size))
            traced.masks(0, height, actual, LongArray(actual.size))
            assertArrayEquals(case.name, expected, actual)
            val event = (0 until trace.eventCount).map(trace::event).single { it.kind == BackdropRegions.Trace.Kind.DROP }
            assertEquals(case.name, 1, event.id)
            assertEquals(case.name, 12, event.row)
            assertEquals(case.name, BackdropRegions.Trace.Trigger.INTERIOR, event.trigger)
            assertEquals(case.name, BackdropRegions.Trace.GrowthGuard.NOT_ATTEMPTED, event.growthGuard)
            assertEquals(case.name, BackdropRegions.Trace.FinishGuard.NOT_ATTEMPTED, event.finishGuard)
            assertEquals(case.name, case.reject, event.coloredInkReject)
            assertEquals(case.name, case.family, event.inkFamilyState)
            assertEquals(case.name, case.paper, event.backgroundArgb)
            assertEquals(case.name, case.inks.last(), event.rejectedArgb)
            assertEquals(case.name, 16 + case.inks.lastIndex, event.rejectedColumn)
            val seeded = case.family == BackdropRegions.Trace.InkFamilyState.SEEDED
            assertEquals(case.name, if (seeded) case.inks.first() else 0, event.representativeArgb)
            assertEquals(case.name, if (seeded) 12 else -1, event.representativeRow)
            assertEquals(case.name, if (seeded) 16 else -1, event.representativeColumn)
            assertEquals(case.name, 1, trace.births)
            assertEquals(case.name, 1, trace.drops)
            assertEquals(case.name, 0, trace.admissions)
            assertEquals(case.name, 2, trace.eventCount)
            assertEquals(case.name, 0, trace.omittedEvents)
            assertTrue(case.name, trace.completed)
        }
    }

    @Test fun rejectedFamilyValuesRetainLastPromotionAcrossCandidateCompaction() {
        val width = 128
        val height = 32
        val paper = 0xff18a303.toInt()
        val ink = 0xff0000ff.toInt()
        val rejected = 0xffff0000.toInt()
        val pixels = IntArray(width * height) { index ->
            if (index / width in 8 until 24 && (index % width in 8 until 40 || index % width in 60 until 92))
                paper else -1
        }
        pixels[10 * width + 70] = DocumentColors.blend(paper, ink, 64)
        pixels[11 * width + 72] = ink
        pixels[12 * width + 74] = DocumentColors.blend(paper, ink, 64)
        // Retiring the earlier candidate moves the live right-hand candidate to its slot.
        pixels[12 * width + 16] = 0xfe0000ff.toInt()
        pixels[14 * width + 75] = rejected
        for (band in intArrayOf(1, 17, 64)) {
            val trace = BackdropRegions.Trace()
            val traced = scan(pixels, width, band, true, trace)
            val ordinary = scan(pixels, width, band, true)
            assertEquals(ordinary.isEmpty, traced.isEmpty)
            assertEquals(ordinary.transparent, traced.transparent)
            val expected = LongArray((pixels.size + 63) / 64)
            val actual = LongArray(expected.size)
            ordinary.masks(0, height, expected, LongArray(expected.size))
            traced.masks(0, height, actual, LongArray(actual.size))
            assertArrayEquals(expected, actual)
            val events = (0 until trace.eventCount).map(trace::event)
            val dropped = events.filter { it.kind == BackdropRegions.Trace.Kind.DROP }
            assertEquals(listOf(1, 2), dropped.map { it.id })
            val event = dropped.last()
            assertEquals(BackdropRegions.Trace.ColoredInkReject.INCOMPATIBLE_FAMILY, event.coloredInkReject)
            assertEquals(BackdropRegions.Trace.InkFamilyState.SEEDED, event.inkFamilyState)
            assertEquals(14, event.row)
            assertEquals(75, event.rejectedColumn)
            assertEquals(paper, event.backgroundArgb)
            assertEquals(ink, event.representativeArgb)
            assertEquals(rejected, event.rejectedArgb)
            assertEquals(11, event.representativeRow)
            assertEquals(72, event.representativeColumn)
            assertTrue(events.filter { it.kind == BackdropRegions.Trace.Kind.BIRTH }.all {
                it.rejectedColumn == -1 && it.backgroundArgb == 0 && it.representativeArgb == 0 &&
                    it.rejectedArgb == 0 && it.representativeRow == -1 && it.representativeColumn == -1
            })
            assertEquals(0, trace.omittedEvents)
            assertTrue(trace.completed)
        }
    }

    @Test fun enclosedOfficeFillUsesObservedTitleEdgesWithoutAdmittingWhiteBody() {
        val width = 512
        val height = 288
        val pixels = outlinedOfficePanels()
        val paper = 0xff18a303.toInt()
        val ink = 0xff235d75.toInt()
        assertEquals(11, DocumentColors.inkCoverage(0xff189f08.toInt(), paper, ink))
        assertEquals(11, DocumentColors.inkCoverage(0xff22a70e.toInt(), paper, -1))
        for (band in intArrayOf(1, 17, 64)) for (enabled in listOf(false, true)) {
            val regions = scan(pixels, width, band, allowNeutralColoredInk = true, allowEnclosedFill = enabled)
            assertFalse(regions.transparent)
            val all = LongArray((pixels.size + 63) / 64)
            val neutral = LongArray(all.size)
            val muted = LongArray(all.size)
            regions.masks(0, height, all, neutral, muted)
            regions.prepareInk()
            val output = pixels.copyOf()
            for (y in 0 until height) regions.adaptInk(output, y * width, y, null)
            for (index in pixels.indices) {
                val x = index % width; val y = index / width
                val title = x in 29 until 465 && y in 38 until 90
                val marked = all[index ushr 6] and (1L shl (index and 63)) != 0L
                assertEquals("Exact inner title only: enabled=$enabled band=$band at$x,$y", enabled && title, marked)
                if (enabled && title && pixels[index] == ink) {
                    assertTrue("Title core improves", output[index] != ink)
                    assertTrue("Title core contrast", DocumentColors.contrast(output[index], paper) >= 4.5)
                } else if (enabled && title && pixels[index] == 0xff189f08.toInt()) {
                    assertTrue("Observed weak edge retains contrast", DocumentColors.contrast(output[index], paper) + 1e-12 >=
                        DocumentColors.contrast(pixels[index], paper))
                } else {
                    assertEquals("Border, fill, body and outside stay exact: enabled=$enabled band=$band at$x,$y",
                        pixels[index], output[index])
                }
            }
            assertTrue("The inner title remains chromatic", neutral.all { it == 0L } && muted.all { it == 0L })
            val protected = pixels.copyOf()
            val images = LongArray(all.size) { -1L }
            for (y in 0 until height) regions.adaptInk(protected, y * width, y, images)
            assertArrayEquals("A known image cannot become corrected title ink", pixels, protected)
        }
    }

    @Test fun enclosedDiscoveryDoesNotStealValidOuterPaperOrPromoteFailedContent() {
        val width = 256
        val height = 160
        val paper = 0xff127a02.toInt()
        val ink = 0xff18a303.toInt()
        for (kind in listOf("solid rectangle", "wide H", "wide E", "both fail")) {
            val pixels = IntArray(width * height) { index ->
                if (index % width in 16 until 240 && index / width in 8 until 152) paper else -1
            }
            for (y in 40 until 80) for (x in 64 until 192) {
                val filled = when (kind) {
                    "solid rectangle" -> true
                    "wide E" -> x < 72 || y in 40 until 46 || y in 57 until 63 || y in 74 until 80
                    else -> x < 72 || x >= 184 || y in 40 until 46 || y in 57 until 63
                }
                if (filled) pixels[y * width + x] = ink
            }
            if (kind == "both fail") {
                pixels[52 * width + 80] = 0xff0000ff.toInt()
                pixels[52 * width + 81] = 0xffff0000.toInt()
            }
            for (band in intArrayOf(1, 17, 64)) {
                var ordinaryMask: LongArray? = null
                var ordinaryOutput: IntArray? = null
                for (enabled in listOf(false, true)) {
                    val regions = scan(pixels, width, band, allowNeutralColoredInk = true, allowEnclosedFill = enabled)
                    val all = LongArray((pixels.size + 63) / 64)
                    val neutral = LongArray(all.size)
                    val muted = LongArray(all.size)
                    regions.masks(0, height, all, neutral, muted)
                    for (index in pixels.indices) {
                        val expected = kind != "both fail" && index % width in 16 until 240 && index / width in 8 until 152
                        assertEquals("$kind retains complete outer ownership: enabled=$enabled band=$band pixel=$index",
                            expected, all[index ushr 6] and (1L shl (index and 63)) != 0L)
                    }
                    assertTrue(neutral.all { it == 0L } && muted.all { it == 0L })
                    regions.prepareInk()
                    val output = pixels.copyOf()
                    for (y in 0 until height) regions.adaptInk(output, y * width, y, null)
                    if (!enabled) { ordinaryMask = all; ordinaryOutput = output }
                    else {
                        assertArrayEquals("$kind masks match the existing path", ordinaryMask, all)
                        assertArrayEquals("$kind outer ink and every other pixel match the existing path", ordinaryOutput, output)
                    }
                    if (kind == "both fail") assertArrayEquals("Failed content remains untouched", pixels, output)
                }
            }
        }
    }

    @Test fun enclosedFillKeepsClosureAndTransparencyRulesAcrossBands() {
        val width = 512
        for (kind in listOf("flat EOF", "nonflat EOF", "later transparency")) {
            val height = when (kind) { "flat EOF" -> 80; "nonflat EOF" -> 60; else -> 288 }
            val pixels = outlinedOfficePanels().copyOf(width * height)
            if (kind == "later transparency") pixels[96 * width + width - 1] = 0x70ffffff
            for (band in intArrayOf(1, 17, 64)) {
                val regions = scan(pixels, width, band, allowNeutralColoredInk = true, allowEnclosedFill = true)
                assertEquals(kind == "later transparency", regions.transparent)
                val all = LongArray((pixels.size + 63) / 64)
                val neutral = LongArray(all.size)
                regions.masks(0, height, all, neutral)
                for (index in pixels.indices) {
                    val expected = kind == "flat EOF" && index % width in 29 until 465 && index / width in 38 until height
                    assertEquals("$kind band=$band pixel=$index", expected,
                        all[index ushr 6] and (1L shl (index and 63)) != 0L)
                }
                assertTrue(neutral.all { it == 0L })
                regions.prepareInk()
                val output = pixels.copyOf()
                for (y in 0 until height) regions.adaptInk(output, y * width, y, null)
                if (kind == "flat EOF") assertTrue("A complete flat last row retains valid title ink",
                    DocumentColors.contrast(output[50 * width + 60], 0xff18a303.toInt()) >= 4.5)
                else assertArrayEquals("An unclosed or transparent candidate cannot recolor content", pixels, output)
            }
        }
    }

    @Test fun promotedInteriorsYieldToOrdinaryBirthAndFirstRowCornerGrowth() {
        val width = 256
        val height = 96
        val outline = 0xff127a02.toInt()
        val fill = 0xff18a303.toInt()
        for (growth in listOf(false, true)) {
            val pixels = IntArray(width * height) { -1 }
            for (y in 8 until 88) for (x in 63 until 193)
                pixels[y * width + x] = if (x == 63 || x == 192 || y == 8 || y == 87) outline else fill
            for (y in 42 until 46) for (x in 100 until 104) pixels[y * width + x] = 0xff235d75.toInt()
            if (growth) {
                // Its retirement compacts the new left candidate ahead of the promoted interior.
                for (y in 0 until 43) for (x in 224 until 256) pixels[y * width + x] = 0xff712580.toInt()
                for (y in 42 until 80) for (x in 8 until if (y == 42) 64 else 65)
                    pixels[y * width + x] = 0xff18a304.toInt()
                // At42/64 the interior's fill is exactly the allowed one-channel corner fringe.
                for (y in 50 until 54) for (x in 20 until 24) pixels[y * width + x] = 0xff235d75.toInt()
            } else {
                // This ordinary plate starts after the enclosing border failed, inside optional work.
                for (y in 50 until 82) for (x in 80 until 176) pixels[y * width + x] = outline
            }
            for (band in intArrayOf(1, 17, 64)) {
                var baselineMask: LongArray? = null
                var baselineOutput: IntArray? = null
                for (enabled in listOf(false, true)) {
                    val trace = BackdropRegions.Trace()
                    val regions = scan(pixels, width, band, true, trace, enabled)
                    val mask = LongArray((pixels.size + 63) / 64)
                    regions.masks(0, height, mask, LongArray(mask.size))
                    for (index in pixels.indices) {
                        val x = index % width; val y = index / width
                        val expected = if (growth) x in 224 until 256 && y < 43 || x in 8 until 65 && y in 42 until 80
                            else x in 80 until 176 && y in 50 until 82
                        assertEquals("Ordinary ownership growth=$growth enabled=$enabled band=$band at$x,$y", expected,
                            mask[index ushr 6] and (1L shl (index and 63)) != 0L)
                    }
                    regions.prepareInk()
                    val output = pixels.copyOf()
                    for (y in 0 until height) regions.adaptInk(output, y * width, y, null)
                    if (!enabled) { baselineMask = mask; baselineOutput = output }
                    else {
                        assertArrayEquals("Optional work cannot suppress any ordinary mask", baselineMask, mask)
                        assertArrayEquals("Optional work cannot change ordinary correction", baselineOutput, output)
                    }
                    if (growth) assertTrue("The real one-channel corner actually grows", (0 until trace.eventCount)
                        .map(trace::event).any { it.kind == BackdropRegions.Trace.Kind.GROW && it.left == 8 && it.right == 65 })
                }
            }
        }
    }

    @Test fun highestReachablePendingOccupancyRetainsTheOrdinaryNeighbor() {
        // radius4, fifteen10px parent domains with8px interiors, plus one9px ordinary domain.
        // This reaches31 live slots; it does not claim execution of the defensive32-slot limit.
        val width = 159
        val height = 24
        val pixels = IntArray(width * height) { -1 }
        for (panel in 0 until 15) {
            val left = panel * 10
            val outline = if (panel % 2 == 0) 0xff127a02.toInt() else DocumentColors.blend(0xff000000.toInt(), 0xff712580.toInt(), 192)
            val fill = if (panel % 2 == 0) 0xff18a303.toInt() else 0xff712580.toInt()
            for (y in 1 until 12) for (x in left until left + 10)
                pixels[y * width + x] = if (y == 1 || y == 11 || x == left || x == left + 9) outline else fill
            pixels[4 * width + left + 3] = 0xff235d75.toInt()
        }
        for (y in 1 until 12) for (x in 150 until 159) pixels[y * width + x] = 0xff4050b0.toInt()
        for (band in intArrayOf(1, 17, 64)) {
            var baselineMask: LongArray? = null
            var baselineOutput: IntArray? = null
            for (enabled in listOf(false, true)) {
                val trace = BackdropRegions.Trace()
                val regions = scan(pixels, width, band, true, trace, enabled)
                assertEquals("Actual pending occupancy enabled=$enabled band=$band", if (enabled) 31 else 16, trace.peakPending)
                val mask = LongArray((pixels.size + 63) / 64)
                regions.masks(0, height, mask, LongArray(mask.size))
                regions.prepareInk()
                val output = pixels.copyOf()
                for (y in 0 until height) regions.adaptInk(output, y * width, y, null)
                if (!enabled) { baselineMask = mask; baselineOutput = output }
                for (y in 0 until height) for (x in 150 until 159) {
                    val index = y * width + x
                    val marked = mask[index ushr 6] and (1L shl (index and 63)) != 0L
                    assertEquals("Complete ordinary neighbor mask at$x,$y", y in 1 until 12, marked)
                    assertEquals("The ordinary neighbor keeps every output pixel", baselineOutput!![index], output[index])
                }
                if (enabled) for (index in pixels.indices) if (baselineMask!![index ushr 6] and (1L shl (index and 63)) != 0L)
                    assertTrue("No previously recognized ordinary pixel is lost", mask[index ushr 6] and (1L shl (index and 63)) != 0L)
            }
        }
    }

    @Test fun optionalCompletedRegionsCannotConsumeTheOrdinaryRegionBudget() {
        val width = 128
        val height = 65 * 20 + 4
        val pixels = IntArray(width * height) { -1 }
        for (panel in 0 until 65) {
            val top = panel * 20 + 1
            val normal = panel == 0 || panel == 64
            for (y in top until top + 16) for (x in 8 until 120)
                pixels[y * width + x] = if (!normal && (x == 8 || x == 119 || y == top || y == top + 15))
                    0xff127a02.toInt() else 0xff18a303.toInt()
            for (y in top + 3 until top + 7) for (x in 24 until 28)
                pixels[y * width + x] = if (x == 24) 0xff189f08.toInt() else 0xff235d75.toInt()
        }
        for (band in intArrayOf(1, 17, 64)) {
            var baselineMask: LongArray? = null
            var baselineOutput: IntArray? = null
            for (enabled in listOf(false, true)) {
                val trace = BackdropRegions.Trace()
                val regions = scan(pixels, width, band, true, trace, enabled)
                assertEquals("All admissions are accounted for", if (enabled) 65 else 2, trace.admissions)
                assertEquals("The existing finished-region bound remains64", if (enabled) 64 else 2, trace.finalRegions)
                assertEquals("Only optional history yields to the last ordinary panel", if (enabled) 1 else 0, trace.optionalRegionEvictions)
                val mask = LongArray((pixels.size + 63) / 64)
                regions.masks(0, height, mask, LongArray(mask.size))
                regions.prepareInk()
                val output = pixels.copyOf()
                for (y in 0 until height) regions.adaptInk(output, y * width, y, null)
                if (!enabled) { baselineMask = mask; baselineOutput = output }
                for (panel in intArrayOf(0, 64)) for (y in panel * 20 until panel * 20 + 20) for (x in 0 until width) {
                    val index = y * width + x
                    val expected = x in 8 until 120 && y in panel * 20 + 1 until panel * 20 + 17
                    assertEquals("Full ordinary frame retained after optional saturation: panel=$panel enabled=$enabled at$x,$y",
                        expected, mask[index ushr 6] and (1L shl (index and 63)) != 0L)
                    assertEquals("Ordinary frame output is byte exact to the existing path", baselineOutput!![index], output[index])
                }
                if (enabled) for (index in pixels.indices) if (baselineMask!![index ushr 6] and (1L shl (index and 63)) != 0L)
                    assertTrue("No original ordinary mask is lost at the64-region cap", mask[index ushr 6] and (1L shl (index and 63)) != 0L)
            }
        }
    }

    @Test fun disjointFlatSeedCannotReplaceTheExistingInteriorCandidate() {
        val width = 256
        val height = 112
        val outline = 0xff127a02.toInt()
        val fill = 0xff18a303.toInt()
        val ink = 0xff235d75.toInt()
        val pixels = IntArray(width * height) { index ->
            if (index % width in 16 until 240 && index / width in 8 until 96) outline else -1
        }
        for (y in 16 until 80) for (x in 32 until 112) pixels[y * width + x] = fill
        for (y in 24 until 80) for (x in 144 until 224) pixels[y * width + x] = fill
        // The later right-hand seed is disjoint, so it cannot refine the earlier left-hand fill.
        // At40 the left lettering rejects the enclosing border while its own fill remains valid.
        for (y in 40 until 44) for (x in 50 until 54) pixels[y * width + x] = ink
        for (band in intArrayOf(1, 17, 64)) for (enabled in listOf(false, true)) {
            val regions = scan(pixels, width, band, allowNeutralColoredInk = true, allowEnclosedFill = enabled)
            val mask = LongArray((pixels.size + 63) / 64)
            regions.masks(0, height, mask, LongArray(mask.size))
            regions.prepareInk()
            val output = pixels.copyOf()
            for (y in 0 until height) regions.adaptInk(output, y * width, y, null)
            for (index in pixels.indices) {
                val x = index % width; val y = index / width
                val expected = enabled && x in 32 until 112 && y in 16 until 80
                assertEquals("Only the earlier enclosed fill survives: enabled=$enabled band=$band at$x,$y", expected,
                    mask[index ushr 6] and (1L shl (index and 63)) != 0L)
                if (enabled && pixels[index] == ink)
                    assertTrue("The retained left title is corrected", DocumentColors.contrast(output[index], fill) >= 4.5)
                else assertEquals("Disjoint fill and all non-ink pixels stay exact", pixels[index], output[index])
            }
        }
    }

    @Test fun mappedEnclosedInkKeepsOrdinaryFillThroughRowsProjectionAndSkipGuards() {
        val width = 512
        val height = 288
        val pixels = outlinedOfficePanels()
        val source = pixels.copyOf()
        val theme = PixelTheme(ThemeSettings(ReadingMode.ADAPTIVE))
        val paper = 0xff18a303.toInt()
        val ink = 0xff235d75.toInt()
        val mappedPaper = theme.color(paper)
        val baseline = IntArray(pixels.size) { theme.color(pixels[it]) }
        for (band in intArrayOf(1, 17, 64)) {
            val regions = scan(pixels, width, band, allowNeutralColoredInk = true, allowEnclosedFill = true)
            val all = LongArray((pixels.size + 63) / 64) { -1L }
            val neutral = all.copyOf()
            val muted = all.copyOf()
            assertFalse("Optional ink cannot preserve authored fill", regions.masks(0, height, all, neutral, muted, preserveOnly = true))
            assertTrue(all.all { it == 0L } && neutral.all { it == 0L } && muted.all { it == 0L })
            assertTrue("Recognition remains available independently", regions.masks(0, height, all, neutral, muted))
            assertTrue(all[(50 * width + 60) ushr 6] and (1L shl ((50 * width + 60) and 63)) != 0L)
            regions.prepareInk(theme)
            val beforeMapping = pixels.copyOf()
            for (y in 0 until height) regions.adaptInk(beforeMapping, y * width, y, null)
            assertArrayEquals("Mapped optional ink never mutates the pre-map row", pixels, beforeMapping)
            val output = baseline.copyOf()
            for (y in 0 until height) {
                val offset = y * width
                val colors = baseline.copyOfRange(offset, offset + width)
                regions.writeMappedInk(pixels, offset, y, null, colors)
                colors.copyInto(output, offset)
            }
            for (index in pixels.indices) {
                val x = index % width; val y = index / width
                if (y in 42 until 74 && x in 58 until 63) {
                    val actual = DocumentColors.contrast(output[index], mappedPaper)
                    assertTrue("Mapped title AA retains original contrast", actual + 1e-12 >= DocumentColors.contrast(pixels[index], paper))
                    assertTrue("Mapped title AA retains ordinary mapped contrast", actual + 1e-12 >= DocumentColors.contrast(baseline[index], mappedPaper))
                    if (pixels[index] == ink) {
                        assertTrue(actual >= 4.5)
                        assertNotEquals("The title core is actually corrected", baseline[index], output[index])
                    }
                } else assertEquals("Every non-title-ink pixel keeps ordinary mapping", baseline[index], output[index])
            }
            assertEquals(mappedPaper, output[50 * width + 100])
            assertEquals(mappedPaper, output[150 * width + 100])

            val left = 24; val top = 32; val cropWidth = 448; val cropHeight = 176
            val projected = regions.project(height, cropWidth, cropHeight, left.toFloat() / width,
                top.toFloat() / height, cropWidth.toFloat() / width, cropHeight.toFloat() / height)
            val crop = IntArray(cropWidth * cropHeight) { index -> pixels[(top + index / cropWidth) * width + left + index % cropWidth] }
            val cropBefore = crop.copyOf()
            val cropMask = LongArray((crop.size + 63) / 64) { -1L }
            val cropNeutral = cropMask.copyOf()
            assertFalse("Projection retains the ink-only role", projected.masks(0, cropHeight, cropMask, cropNeutral, preserveOnly = true))
            assertTrue(cropMask.all { it == 0L } && cropNeutral.all { it == 0L })
            // No second preparation: projection must retain the original output-space choice and ramp.
            for (y in 0 until cropHeight) {
                val colors = IntArray(cropWidth) { x -> theme.color(crop[y * cropWidth + x]) }
                projected.writeMappedInk(crop, y * cropWidth, y, null, colors)
                for (x in 0 until cropWidth) assertEquals("Projected output at$x,$y",
                    output[(top + y) * width + left + x], colors[x])
            }
            assertArrayEquals(cropBefore, crop)

            for (kind in listOf("known image", "shadow", "alpha 229", "alpha 230", "alpha 254", "unmatched")) {
                val rowBand = pixels.copyOfRange(49 * width, 51 * width)
                val offset = width
                val guarded = offset + 60
                val images = if (kind == "known image") LongArray((rowBand.size + 63) / 64).also {
                    it[guarded ushr 6] = 1L shl (guarded and 63)
                } else null
                val shadow = if (kind == "shadow") IntArray(rowBand.size).also { it[guarded] = 0x01000000 } else null
                if (kind.startsWith("alpha ")) rowBand[guarded] = (kind.substringAfter("alpha ").toInt() shl 24) or 0x00235d75
                if (kind == "unmatched") rowBand[guarded] = 0xffff0000.toInt()
                val originalBand = rowBand.copyOf()
                val colors = IntArray(width) { x -> theme.color(rowBand[offset + x], shadow = shadow?.get(offset + x)?.ushr(24) ?: 0) }
                val expected = colors[60]
                colors[10] = 0xff556677.toInt()
                regions.writeMappedInk(rowBand, offset, 50, images, colors, shadow)
                assertEquals("$kind keeps the ordinary mapped pixel", expected, colors[60])
                assertTrue("$kind guard is local; its opaque neighbor is still corrected", DocumentColors.contrast(colors[61], mappedPaper) >= 4.5)
                assertEquals("Unmatched caller-owned overrides are not cleared", 0xff556677.toInt(), colors[10])
                assertArrayEquals("$kind leaves original band pixels intact", originalBand, rowBand)
            }
            assertArrayEquals(source, pixels)
        }
        // An explicit unsupported/transparent mapper requests final output, never legacy source correction.
        for (unsupported in listOf(PixelTheme(ThemeSettings(ReadingMode.ADAPTIVE_LIGHT)),
            PixelTheme(ThemeSettings(ReadingMode.ADAPTIVE), transparentCanvas = true))) {
            val regions = scan(pixels, width, 17, allowNeutralColoredInk = true, allowEnclosedFill = true)
            assertFalse(regions.isEmpty)
            regions.prepareInk(unsupported)
            val mask = LongArray((pixels.size + 63) / 64)
            assertFalse(regions.masks(0, height, mask, LongArray(mask.size), preserveOnly = true))
            assertTrue(mask.all { it == 0L })
            val unchanged = pixels.copyOf()
            for (y in 0 until height) regions.adaptInk(unchanged, y * width, y, null)
            assertArrayEquals("Explicit fallback cannot invoke a source-space optional ramp", pixels, unchanged)
            val colors = IntArray(width) { x -> unsupported.color(pixels[50 * width + x]) }
            val expected = colors.copyOf()
            regions.writeMappedInk(pixels, 50 * width, 50, null, colors)
            assertArrayEquals("Unsupported final output retains ordinary mapping", expected, colors)
        }
        // Global scan transparency and individual override opacity are separate existing contracts.
        for (alpha in intArrayOf(229, 230, 254)) {
            val boundary = pixels.copyOf()
            boundary[100 * width] = (alpha shl 24) or 0x00ffffff
            val regions = scan(boundary, width, 17, allowNeutralColoredInk = true, allowEnclosedFill = true)
            assertEquals("Global threshold at alpha=$alpha", alpha < 230, regions.transparent)
            assertEquals("Only sub230 alpha clears the already recognized title", alpha < 230, regions.isEmpty)
            val mask = LongArray((boundary.size + 63) / 64)
            assertEquals(alpha >= 230, regions.masks(0, height, mask, LongArray(mask.size)))
        }
        assertArrayEquals(source, pixels)
    }

    @Test fun impossibleMappedInkFloorFallsBackWithoutRestoringAuthoredFill() {
        val width = 128
        val height = 64
        val paper = 0xff20d020.toInt()
        val ink = 0xff600000.toInt()
        val outline = DocumentColors.blend(0xff000000.toInt(), paper, 192)
        val pixels = IntArray(width * height) { index ->
            val x = index % width; val y = index / width
            when {
                x !in 8 until 120 || y !in 8 until 56 -> -1
                x == 8 || x == 119 || y == 8 || y == 55 -> outline
                y in 20 until 30 && x in 32 until 36 -> ink
                else -> paper
            }
        }
        val theme = PixelTheme(ThemeSettings(ReadingMode.ADAPTIVE))
        val mappedPaper = theme.color(paper)
        assertTrue("This exercises impossible contrast, not already-readable fallback",
            DocumentColors.contrast(theme.color(ink), mappedPaper) < 4.5)
        val attainable = maxOf(DocumentColors.contrast(0xff000000.toInt(), mappedPaper), DocumentColors.contrast(-1, mappedPaper))
        assertTrue(DocumentColors.contrast(ink, paper) > attainable)
        assertNull(DocumentColors.mappedInkRamp(ink, paper, theme))
        val regions = scan(pixels, width, 17, allowNeutralColoredInk = true, allowEnclosedFill = true)
        assertFalse("The recognized optional role must actually reach the null-ramp path", regions.isEmpty)
        val mask = LongArray((pixels.size + 63) / 64)
        assertTrue(regions.masks(0, height, mask, LongArray(mask.size)))
        assertTrue(mask[(24 * width + 33) ushr 6] and (1L shl ((24 * width + 33) and 63)) != 0L)
        assertFalse(regions.masks(0, height, mask, LongArray(mask.size), preserveOnly = true))
        assertTrue(mask.all { it == 0L })
        regions.prepareInk(theme)
        val before = pixels.copyOf()
        for (y in 0 until height) {
            regions.adaptInk(pixels, y * width, y, null)
            val colors = IntArray(width) { x -> theme.color(pixels[y * width + x]) }
            val expected = colors.copyOf()
            regions.writeMappedInk(pixels, y * width, y, null, colors)
            assertArrayEquals("A null ramp keeps every ordinary output pixel", expected, colors)
        }
        assertArrayEquals(before, pixels)
    }

    private fun outlinedOfficePanels(): IntArray {
        // Geometric control using observed phone colors, not a copy of the Android raster.
        val width = 512
        val pixels = IntArray(width * 288) { -1 }
        val outline = 0xff127a02.toInt()
        val fill = 0xff18a303.toInt()
        val fringe = DocumentColors.blend(outline, fill, 128)
        for ((top, bottom) in listOf(36 to 92, 109 to 202)) {
            for (y in top until bottom) for (x in 27 until 467) {
                pixels[y * width + x] = when {
                    x == 27 || x == 466 || y == top || y == bottom - 1 -> outline
                    x == 28 || x == 465 || y == top + 1 || y == bottom - 2 -> fringe
                    else -> fill
                }
            }
        }
        for (y in 42 until 74) for (x in 58 until 63)
            pixels[y * width + x] = if (x == 58) 0xff189f08.toInt() else 0xff235d75.toInt()
        for (y in 114 until 154) for (x in 151 until 156)
            pixels[y * width + x] = if (x == 151) 0xff22a70e.toInt() else -1
        return pixels
    }

    private fun scan(pixels: IntArray, width: Int, band: Int, allowNeutralColoredInk: Boolean = false,
        trace: BackdropRegions.Trace? = null, allowEnclosedFill: Boolean = false): BackdropRegions {
        val original = pixels.copyOf()
        val regions = if (allowEnclosedFill) BackdropRegions(width, allowNeutralColoredInk, true, trace)
            else if (trace == null) BackdropRegions(width, allowNeutralColoredInk)
            else BackdropRegions(width, allowNeutralColoredInk, trace)
        val buffer = IntArray(width * band) { 0x01020304 }
        val height = pixels.size / width
        for (top in 0 until height step band) {
            val rows = minOf(band, height - top)
            pixels.copyInto(buffer, 0, top * width, (top + rows) * width)
            val unchanged = buffer.copyOf()
            regions.scan(buffer, rows) {}
            assertArrayEquals("Streaming recognition must not mutate source rows", unchanged, buffer)
            if (regions.transparent) break
        }
        regions.finish()
        assertArrayEquals(original, pixels)
        return regions
    }
}
