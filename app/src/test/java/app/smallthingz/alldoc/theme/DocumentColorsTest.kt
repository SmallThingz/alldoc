package app.smallthingz.alldoc.theme

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test

class DocumentColorsTest {
    @Test fun stockTreemapLeafStrokeClearsBothCompositedSidesInAdaptiveDark() {
        val stroke = 0xffffff78.toInt()
        val section = 0xffffffae.toInt()
        val leaf = 0xffffff9e.toInt()
        for (paper in listOf(false, true)) for (tint in listOf(false, true)) {
            val theme = PixelTheme(ThemeSettings(ReadingMode.ADAPTIVE, paper = paper, tint = tint))
            assertTrue(DocumentColors.contrast(theme.color(stroke), theme.color(leaf)) < 1.1)
            val corrected = requireNotNull(treemapAdaptiveStroke(theme, stroke))
            assertTrue(DocumentColors.contrast(theme.color(corrected), theme.color(leaf)) >= 3.0)
            assertTrue(DocumentColors.contrast(theme.color(corrected), theme.color(section)) >= 3.0)
        }
        val dark = PixelTheme(ThemeSettings(ReadingMode.ADAPTIVE))
        assertNull(treemapAdaptiveStroke(dark, 0xff000000.toInt()))
    }

    @Test fun independentModifiersKeepBlackDarkAndContrastAcrossSystemAndExplicitModes() {
        for (mode in listOf(ReadingMode.SYSTEM, ReadingMode.ADAPTIVE_LIGHT, ReadingMode.ADAPTIVE)) {
            for (dark in listOf(false, true)) for (paper in listOf(false, true)) for (tint in listOf(false, true)) {
                val settings = ThemeSettings(mode, paper = paper, tint = tint).resolved(dark)
                val palette = DocumentColors.palette(settings)
                if (settings.mode == ReadingMode.ADAPTIVE) {
                    if (!paper) assertEquals(0xff000000.toInt(), palette.background)
                    else assertTrue(DocumentColors.luminance(palette.background) > 0.0)
                }
                assertTrue(DocumentColors.contrast(palette.foreground, palette.background) >= 7.0)
                assertTrue(DocumentColors.contrast(palette.secondary, palette.background) >= 4.5)
                val kernel = PixelTheme(settings)
                assertEquals(palette.background, kernel.color(-1))
                assertEquals(palette.foreground, kernel.color(0xff000000.toInt()))
                val sample = ReadingModeSamples.colors(mode, dark, paper, tint)
                assertEquals(palette.background, sample.background)
                assertEquals(palette.foreground, sample.body)
                assertEquals(palette.link, sample.foreground)
                assertSame(sample, ReadingModeSamples.colors(mode, dark, paper, tint))
            }
        }
        for (mode in listOf(ReadingMode.ORIGINAL, ReadingMode.INVERT, ReadingMode.HIGH_CONTRAST)) {
            val baseline = ThemeSettings(mode)
            for (paper in listOf(false, true)) for (tint in listOf(false, true)) {
                val modified = baseline.copy(paper = paper, tint = tint)
                assertEquals(DocumentColors.palette(baseline), DocumentColors.palette(modified))
                for (color in intArrayOf(0, -1, 0xff000000.toInt(), 0xff157e9e.toInt()))
                    assertEquals(PixelTheme(baseline).color(color), PixelTheme(modified).color(color))
            }
        }
    }

    @Test fun preparedCoverageKeepsExactScalarQuantizationAndRejectionBoundaries() {
        val papers = intArrayOf(-1, 0xff000000.toInt(), 0xff235d75.toInt(), 0xff18a303.toInt(),
            0xff808080.toInt(), 0xff7f8080.toInt(), 0xff807f80.toInt(), 0x4020ab50)
        val inks = intArrayOf(-1, 0xff000000.toInt(), 0xff808080.toInt(), 0xff235d75.toInt(), 0x4020ab50)
        for (paper in papers) for (ink in inks) {
            val prepared = DocumentColors.PreparedInkCoverage(paper, ink)
            for (amount in 0..255) {
                val source = DocumentColors.blend(paper, ink, amount)
                for (dr in intArrayOf(-4, -3, 0, 3, 4)) for (dg in intArrayOf(-4, -3, 0, 3, 4))
                    for (db in intArrayOf(-4, -3, 0, 3, 4)) {
                        val value = (source and -0x1000000) or
                            (((source ushr 16 and 255) + dr).coerceIn(0, 255) shl 16) or
                            (((source ushr 8 and 255) + dg).coerceIn(0, 255) shl 8) or
                            ((source and 255) + db).coerceIn(0, 255)
                        val expected = DocumentColors.inkCoverage(value, paper, ink)
                        val actual = prepared.coverage(value)
                        if (expected != actual) fail("paper=$paper ink=$ink value=$value expected=$expected actual=$actual")
                    }
            }
            for (value in intArrayOf(paper, ink, 0, -1, 0x7fffffff, 0x00ffffff, 0x01000000))
                assertEquals(DocumentColors.inkCoverage(value, paper, ink), prepared.coverage(value))
        }
    }

    @Test fun coloredInkRampCannotWeakenQuantizedEdgesEvenWhenLuminanceChangesDirection() {
        val pairs = arrayOf(
            0xff235d75.toInt() to 0xff18a303.toInt(), // Authored slideshow title.
            0xff1045d1.toInt() to 0xffd80623.toInt(), // Correction reverses luminance polarity.
            0xff00b2b9.toInt() to 0xffd4010c.toInt(), // Same polarity; sRGB interpolation still dips.
            0xff86a6bd.toInt() to 0xff777777.toInt(),
            0xff553177.toInt() to 0xff151b2f.toInt(),
        )
        for ((ink, paper) in pairs) {
            val ramp = requireNotNull(DocumentColors.inkRamp(ink, paper))
            assertEquals(paper, ramp[0])
            assertTrue(DocumentColors.contrast(ramp[255], paper) >= 4.5)
            for (amount in 0..255) {
                val source = DocumentColors.blend(paper, ink, amount)
                // Cover the classifier's quantization envelope, not only perfect synthetic AA.
                for (dr in intArrayOf(-3, 0, 3)) for (dg in intArrayOf(-3, 0, 3)) for (db in intArrayOf(-3, 0, 3)) {
                    val value = 0xff000000.toInt() or
                        (((source ushr 16 and 255) + dr).coerceIn(0, 255) shl 16) or
                        (((source ushr 8 and 255) + dg).coerceIn(0, 255) shl 8) or
                        ((source and 255) + db).coerceIn(0, 255)
                    val coverage = DocumentColors.inkCoverage(value, paper, ink)
                    if (coverage > 0) assertTrue("ink=$ink paper=$paper coverage=$coverage",
                        DocumentColors.contrast(ramp[coverage], paper) + 1e-12 >= DocumentColors.contrast(value, paper))
                }
                if (amount > 0) for (shift in 16 downTo 0 step 8) {
                    val previous = ramp[amount - 1] ushr shift and 255
                    val current = ramp[amount] ushr shift and 255
                    if ((ramp[255] ushr shift and 255) >= (paper ushr shift and 255))
                        assertTrue("Coverage cannot run backwards", current >= previous)
                    else assertTrue("Coverage cannot run backwards", current <= previous)
                }
            }
        }
        assertNull("Already readable lettering keeps its exact original raster", DocumentColors.inkRamp(-1, 0xff101820.toInt()))
    }


    @Test fun mappedEnclosedInkKeepsTheDocumentFillAndOnlyPromisesAttainableContrast() {
        val settings = ThemeSettings(ReadingMode.ADAPTIVE, paper = false, tint = false)
        val theme = PixelTheme(settings)
        val titleInk = 0xff235d75.toInt()
        val titlePaper = 0xff18a303.toInt()
        val titleRamp = requireNotNull(DocumentColors.mappedInkRamp(titleInk, titlePaper, theme)) {
            "The observed slideshow title must have a usable mapped ramp"
        }
        val pairs = arrayOf(
            titleInk to titlePaper,
            0xff1045d1.toInt() to 0xffd80623.toInt(),
            0xff00b2b9.toInt() to 0xffd4010c.toInt(),
            0xff86a6bd.toInt() to 0xff777777.toInt(),
            0xff553177.toInt() to 0xff151b2f.toInt(),
        )
        for ((index, pair) in pairs.withIndex()) {
            val (ink, paper) = pair
            // Other pairs may be already readable or impossible under the fixed mapped paper.
            val ramp = (if (index == 0) titleRamp else DocumentColors.mappedInkRamp(ink, paper, theme)) ?: continue
            val mappedPaper = theme.color(paper)
            assertEquals(256, ramp.size)
            assertEquals("The ramp never restores the authored paper", mappedPaper, ramp[0])
            assertTrue("Corrected core is readable against mapped paper", DocumentColors.contrast(ramp[255], mappedPaper) >= 4.5)
            var accepted = 0
            for (amount in 0..255) {
                assertEquals("Mapped ramp stays opaque", 255, ramp[amount] ushr 24)
                val source = DocumentColors.blend(paper, ink, amount)
                // Enumerate the complete +/-3 source-channel envelope, then use recovered coverage.
                for (dr in -3..3) for (dg in -3..3) for (db in -3..3) {
                    val value = 0xff000000.toInt() or
                        (((source ushr 16 and 255) + dr).coerceIn(0, 255) shl 16) or
                        (((source ushr 8 and 255) + dg).coerceIn(0, 255) shl 8) or
                        ((source and 255) + db).coerceIn(0, 255)
                    val coverage = DocumentColors.inkCoverage(value, paper, ink)
                    // Fill and rejected colors keep ordinary mapping rather than consuming a ramp entry.
                    if (coverage <= 0) continue
                    accepted++
                    val contrast = DocumentColors.contrast(ramp[coverage], mappedPaper)
                    assertTrue("Accepted AA retains source contrast",
                        contrast + 1e-12 >= DocumentColors.contrast(value, paper))
                    assertTrue("Accepted AA retains actual ordinary-mapped contrast",
                        contrast + 1e-12 >= DocumentColors.contrast(theme.color(value), mappedPaper))
                }
                if (amount > 0) for (shift in 16 downTo 0 step 8) {
                    val previous = ramp[amount - 1] ushr shift and 255
                    val current = ramp[amount] ushr shift and 255
                    if ((ramp[255] ushr shift and 255) >= (mappedPaper ushr shift and 255))
                        assertTrue("Mapped coverage cannot run backwards", current >= previous)
                    else assertTrue("Mapped coverage cannot run backwards", current <= previous)
                }
            }
            assertTrue("The quantized envelope contains actual positive ink coverage", accepted > 0)
        }
        // This witness reaches correction under the neutral, black Paper-off palette.
        val impossibleInk = 0xff500000.toInt()
        val impossiblePaper = 0xff20d020.toInt()
        val mappedInk = theme.color(impossibleInk)
        val mappedPaper = theme.color(impossiblePaper)
        assertEquals(0xffffd7d7.toInt(), mappedInk)
        assertEquals(0xff1d741d.toInt(), mappedPaper)
        assertTrue("This witness reaches the correction path", DocumentColors.contrast(mappedInk, mappedPaper) < 4.5)
        val attainable = max(DocumentColors.contrast(0xff000000.toInt(), mappedPaper), DocumentColors.contrast(-1, mappedPaper))
        assertTrue("Source contrast is impossible on this fixed mapped paper",
            DocumentColors.contrast(impossibleInk, impossiblePaper) > attainable)
        assertNull("Impossible correction retains ordinary mapping", DocumentColors.mappedInkRamp(impossibleInk, impossiblePaper, theme))
        val black = 0xff000000.toInt()
        assertTrue("Readable witness is readable after mapping", DocumentColors.contrast(theme.color(-1), theme.color(black)) >= 4.5)
        assertNull("Already-readable mapped lettering needs no ramp", DocumentColors.mappedInkRamp(-1, black, theme))
        for (mode in ReadingMode.entries) if (mode != ReadingMode.ADAPTIVE)
            assertNull("Unsupported mode $mode keeps ordinary mapping",
                DocumentColors.mappedInkRamp(titleInk, titlePaper, PixelTheme(ThemeSettings(mode))))
        assertNull("Transparent canvas keeps its existing mapping",
            DocumentColors.mappedInkRamp(titleInk, titlePaper, PixelTheme(settings, transparentCanvas = true)))
        assertNull("Nonopaque ink is not admitted",
            DocumentColors.mappedInkRamp((titleInk and 0x00ffffff) or 0xfe000000.toInt(), titlePaper, theme))
        assertNull("Nonopaque paper is not admitted",
            DocumentColors.mappedInkRamp(titleInk, (titlePaper and 0x00ffffff) or 0xfe000000.toInt(), theme))
    }

    @Test fun identifiedColoredInkUsesLinearSrgbContrastAndRetainsAntialiasing() {
        assertEquals(21.0, DocumentColors.contrast(-1, 0xff000000.toInt()), 0.000001)
        assertEquals(0.2126, DocumentColors.luminance(0xffff0000.toInt()), 0.000001)
        assertEquals(0.7152, DocumentColors.luminance(0xff00ff00.toInt()), 0.000001)
        assertEquals(0.0722, DocumentColors.luminance(0xff0000ff.toInt()), 0.000001)
        // Actual office-guide.ppsx title ink and accent1 fill; do not invert both independently.
        val ink = 0xff235d75.toInt()
        val paper = 0xff18a303.toInt()
        assertEquals(2.169614657, DocumentColors.contrast(ink, paper), 0.000001)
        val adjusted = DocumentColors.contrastingInk(ink, paper)
        assertTrue(DocumentColors.contrast(adjusted, paper) >= 4.5)
        assertTrue((adjusted and 255) > (adjusted ushr 16 and 255))
        for (coverage in 0..255) {
            val source = DocumentColors.blend(paper, ink, coverage)
            val recovered = DocumentColors.inkCoverage(source, paper, ink)
            assertTrue(recovered in 0..255)
            assertTrue(kotlin.math.abs(recovered - coverage) <= 2)
            val pixel = DocumentColors.blend(paper, adjusted, recovered)
            if (coverage == 0) assertEquals(paper, pixel)
            if (coverage == 255) assertEquals(adjusted, pixel)
        }
        assertEquals(-1, DocumentColors.inkCoverage(0xffff0000.toInt(), paper, ink))
        for (background in intArrayOf(-1, 0xff101820.toInt(), paper, 0xff777777.toInt())) {
            for (foreground in intArrayOf(ink, 0xff86a6bd.toInt(), 0xffcf4a35.toInt(), -1, 0xff000000.toInt())) {
                val corrected = DocumentColors.contrastingInk(foreground, background)
                assertTrue(DocumentColors.contrast(corrected, background) >= 4.5)
                if (DocumentColors.contrast(foreground, background) >= 4.5)
                    assertEquals(foreground, corrected)
            }
        }
    }


    @Test fun backdropInkMaskClearsReusedStorageWithoutGuessingInkBetweenMatchingColors() {
        val blue = 0xff157e9e.toInt()
        val row = IntArray(145) { blue }
        for (x in 62..68) row[x] = if (x == 62 || x == 68) 0xffe7f3f6.toInt() else -1
        val original = row.copyOf()
        for (policy in ImageTreatment.entries) for (transparent in listOf(false, true)) {
            val theme = PixelTheme(ThemeSettings(ReadingMode.ADAPTIVE, policy), transparentCanvas = transparent)
            val mask = LongArray(3) { -1L }
            theme.backdropInkMask(row, 0, row.size, mask, scanLeft = 60, scanRight = 72)
            assertArrayEquals("$policy transparent=$transparent", LongArray(3), mask)
            assertArrayEquals(original, row)
        }
    }

    @Test fun everyNeutralLevelMatchesPaletteInterpolation() {
        for (mode in ReadingMode.entries) {
            val settings = ThemeSettings(mode)
            val palette = DocumentColors.palette(settings)
            val theme = PixelTheme(settings)
            for (level in 0..255) for (darkPaper in listOf(false, true)) {
                val input = 0x70000000 or (level shl 16) or (level shl 8) or level
                val expected = when (mode) {
                    ReadingMode.ORIGINAL -> input
                    ReadingMode.INVERT -> input xor 0x00ffffff
                    else -> {
                        val amount = (if (darkPaper) 255 - level else level) / 255.0
                        var color = input and -0x1000000
                        for (shift in intArrayOf(16, 8, 0)) {
                            val ink = palette.foreground ushr shift and 255
                            val paper = palette.background ushr shift and 255
                            color = color or ((ink + (paper - ink) * amount).roundToInt() shl shift)
                        }
                        color
                    }
                }
                assertEquals("$mode level=$level darkPaper=$darkPaper", expected, theme.color(input, darkPaper))
            }
        }
    }

    @Test fun semanticTextHasReadableContrast() {
        for (mode in ReadingMode.entries) {
            val palette = DocumentColors.palette(ThemeSettings(mode))
            for (text in intArrayOf(palette.foreground, palette.secondary, palette.link)) {
                assertTrue("$mode contrast", contrast(text, palette.background) >= 4.5)
            }
        }
    }

    @Test fun inversionIsExplicitAndReversibleIncludingAlpha() {
        val values = intArrayOf(0, 0x7f012345, 0xffFFFFFF.toInt(), 0xff102030.toInt())
        val original = PixelTheme(ThemeSettings(ReadingMode.ORIGINAL))
        val invert = PixelTheme(ThemeSettings(ReadingMode.INVERT))
        values.forEach {
            assertEquals(it, original.color(it))
            assertEquals(it, invert.color(invert.color(it)))
            assertEquals(it ushr 24, invert.color(it) ushr 24)
        }
    }

    @Test fun paperAndInkMapToPaletteWithoutLosingAlpha() {
        for (mode in listOf(ReadingMode.ADAPTIVE, ReadingMode.ADAPTIVE_LIGHT, ReadingMode.SEPIA, ReadingMode.HIGH_CONTRAST)) {
            val settings = ThemeSettings(mode)
            val theme = PixelTheme(settings)
            val palette = DocumentColors.palette(settings)
            assertEquals(palette.background, theme.color(-1))
            assertEquals(palette.foreground, theme.color(0xff000000.toInt()))
            assertEquals(0x70, theme.color(0x70FFFFFF) ushr 24)
            assertEquals(0x00abcdef, theme.color(0x00abcdef))
            // The role plane stores premultiplied W. Quantization is assessed after
            // recompositing alpha, including low-alpha and saturated-color cases.
            for (opacity in listOf(1, 2, 7, 31, 128, 255)) for (weight in listOf(0, opacity / 3, opacity)) {
                for (rgb in listOf(0x000000, 0x7f7f7f, 0xf7f8f4, 0xffffff, 0xff0020, 0x0030ff)) {
                    var composite = opacity shl 24
                    for (shift in listOf(16, 8, 0)) {
                        val premultiplied = ((rgb ushr shift and 255) * (opacity - weight) + 127) / 255
                        composite = composite or ((premultiplied * 255 + opacity / 2) / opacity).coerceAtMost(255).shl(shift)
                    }
                    val corrected = theme.color(composite, shadow = weight)
                    val unshadowed = theme.color(0xff000000.toInt() or rgb)
                    assertEquals(opacity, corrected ushr 24)
                    for (shift in listOf(16, 8, 0)) {
                        val actual = ((corrected ushr shift and 255) * opacity + 127) / 255
                        val expected = ((unshadowed ushr shift and 255) * (opacity - weight) + 127) / 255
                        assertTrue("$mode alpha=$opacity weight=$weight rgb=$rgb shift=$shift residual=${kotlin.math.abs(actual - expected)}",
                            kotlin.math.abs(actual - expected) <= 3)
                    }
                    if (weight == 0) assertEquals(theme.color(composite), corrected)
                }
            }
        }
    }


    @Test fun unclassifiedRasterKeepsAuthoredPixelsAcrossModesAndImagePolicies() {
        val black = 0xff000000.toInt()
        val blue = 0xff285ca0.toInt()
        val width = 64
        val fixtures = listOf(
            IntArray(width * width) { -1 },
            IntArray(width * width) { black },
            IntArray(width * width) { if (it % 17 == 0) black else -1 },
            IntArray(width * width) { if (it % 17 == 0) -1 else blue },
            IntArray(width * width) { black or ((55 + it % 130) * 0x010101) },
            IntArray(width * width) { if (it % width < 8) 0x80ffffff.toInt() else 0x00123456 },
            // Bright image detail sits between grid samples among white pixels.
            IntArray(width * width) { if (it % width % 4 == 1 && it / width % 4 == 1) blue else -1 },
        )
        for (mode in ReadingMode.entries) for (policy in ImageTreatment.entries) {
            val settings = ThemeSettings(mode, policy)
            for (transparent in listOf(false, true)) {
                val theme = PixelTheme(settings, transparentCanvas = transparent)
                for (pixels in fixtures) {
                    val original = pixels.copyOf()
                    val context = "$mode $policy transparent=$transparent"
                    assertEquals(context, PixelTheme.Tile.KEEP, theme.tile(pixels, width, 0, 0, width, width))
                    assertEquals(context, PixelTheme.Tile.KEEP, theme.tile(pixels, width, 1, 1, 13, 31))
                    assertArrayEquals(context, original, pixels)
                }
            }
        }
    }

    @Test fun backdropMetadataDoesNotAuthorizeRecoloringUnclassifiedNeighbors() {
        val theme = PixelTheme(ThemeSettings(ReadingMode.ADAPTIVE))
        val pixels = intArrayOf(-1, 0xff285ca0.toInt(), 0xff202020.toInt(), -1)
        val original = pixels.copyOf()
        val backdrop = longArrayOf(0b0010L)
        val known = longArrayOf(0b0110L)
        assertEquals(PixelTheme.Tile.KEEP, theme.tile(pixels, 4, 0, 0, 4, 1, backdrop, known))
        assertEquals(PixelTheme.Tile.KEEP, theme.tile(pixels, 4, 1, 0, 2, 1, backdrop, known))
        assertArrayEquals(original, pixels)
        assertArrayEquals(longArrayOf(0b0010L), backdrop)
        assertArrayEquals(longArrayOf(0b0110L), known)
    }

    @Test fun systemModeFollowsConfigurationWithoutChangingExplicitAppearance() {
        val automatic = ThemeSettings(ReadingMode.SYSTEM, imageTreatment = ImageTreatment.RECOLOR)
        assertEquals(ThemeSettings(ReadingMode.ADAPTIVE, ImageTreatment.RECOLOR), automatic.resolved(true))
        assertEquals(ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, ImageTreatment.RECOLOR), automatic.resolved(false))
        for (mode in ReadingMode.entries.filter { it != ReadingMode.SYSTEM }) {
            val explicit = ThemeSettings(mode).normalized()
            assertSame(explicit, explicit.resolved(true))
            assertSame(explicit, explicit.resolved(false))
        }
        assertEquals(ReadingMode.SYSTEM, automatic.mode)
        assertEquals(ReadingMode.SYSTEM, ThemeSettings().mode)
        assertEquals(ImageTreatment.AUTO, ThemeSettings().imageTreatment)
    }


    @Test fun knownDarkPaperAndInkStillMapToSemanticRoles() {
        val settings = ThemeSettings(ReadingMode.ADAPTIVE_LIGHT)
        val theme = PixelTheme(settings)
        val palette = DocumentColors.palette(settings)
        assertEquals(palette.background, theme.color(0xff000000.toInt(), darkPaper = true))
        assertEquals(palette.foreground, theme.color(-1, darkPaper = true))
        assertEquals(0x00123456, theme.color(0x00123456, darkPaper = true))
        assertEquals(0x70, theme.color(0x70ffffff, darkPaper = true) ushr 24)
    }

    @Test fun imagePoliciesKeepStableCodesAndDimmingRetainsHueAndAlpha() {
        assertTrue(ThemeSettings(imageTreatment = ImageTreatment.KEEP).preserveImages)
        assertFalse(ThemeSettings(imageTreatment = ImageTreatment.RECOLOR).preserveImages)
        assertEquals(ImageTreatment.KEEP, ImageTreatment.fromCode(1))
        assertEquals(ImageTreatment.RECOLOR, ImageTreatment.fromCode(0))
        assertEquals(ImageTreatment.AUTO, ImageTreatment.fromCode(-1))
        for (policy in ImageTreatment.entries) assertEquals(policy, ImageTreatment.fromCode(policy.code))
        val theme = PixelTheme(ThemeSettings(ReadingMode.ADAPTIVE, ImageTreatment.DIM))
        assertEquals(0x0099aabb, theme.dim(0x0099aabb))
        val source = 0x804080c0.toInt()
        val dimmed = theme.dim(source)
        assertEquals(source ushr 24, dimmed ushr 24)
        assertEquals(0x80306090.toInt(), dimmed)
    }

    @Test fun semanticInvertPaletteComplementsEveryOriginalRole() {
        val original = DocumentColors.palette(ThemeSettings(ReadingMode.ORIGINAL))
        val inverted = DocumentColors.palette(ThemeSettings(ReadingMode.INVERT))
        val highContrast = DocumentColors.palette(ThemeSettings(ReadingMode.HIGH_CONTRAST))
        assertEquals(-1, original.background)
        assertEquals(0xff202124.toInt(), original.foreground)
        assertEquals(0xff005ac1.toInt(), original.link)
        assertEquals(original.background xor 0x00ffffff, inverted.background)
        assertEquals(original.foreground xor 0x00ffffff, inverted.foreground)
        assertEquals(original.secondary xor 0x00ffffff, inverted.secondary)
        assertEquals(original.link xor 0x00ffffff, inverted.link)
        assertNotEquals(highContrast.foreground, inverted.foreground)
        assertNotEquals(highContrast.link, inverted.link)
    }

    @Test fun readingModeSamplesUseResolvedPaletteRoles() {
        for (mode in ReadingMode.entries) for (dark in listOf(false, true)) {
            for (paper in listOf(false, true)) for (tint in listOf(false, true)) {
                val palette = DocumentColors.palette(ThemeSettings(mode, paper = paper, tint = tint).resolved(dark))
                val sample = ReadingModeSamples.colors(mode, dark, paper, tint)
                val context = "$mode dark=$dark paper=$paper tint=$tint"
                assertEquals("$context paper", palette.background, sample.background)
                assertEquals("$context link", palette.link, sample.foreground)
                assertEquals("$context body", palette.foreground, sample.body)
            }
        }
    }

    @Test fun systemReadingModeSamplesAliasResolvedColorsAndReuseImmutableResults() {
        for (dark in listOf(false, true)) {
            val expectedMode = ThemeSettings(ReadingMode.SYSTEM).resolved(dark).mode
            assertSame(ReadingModeSamples.colors(expectedMode, dark),
                ReadingModeSamples.colors(ReadingMode.SYSTEM, dark))
            for (mode in ReadingMode.entries) assertSame(ReadingModeSamples.colors(mode, dark),
                ReadingModeSamples.colors(mode, dark))
        }
        for (dark in listOf(false, true)) for (paper in listOf(false, true)) for (tint in listOf(false, true)) {
            val expectedMode = ThemeSettings(ReadingMode.SYSTEM, paper = paper, tint = tint).resolved(dark).mode
            assertSame(ReadingModeSamples.colors(expectedMode, dark, paper, tint),
                ReadingModeSamples.colors(ReadingMode.SYSTEM, dark, paper, tint))
            val bodies = ReadingModeSamples.bodyInkById(dark, paper, tint)
            assertSame(bodies, ReadingModeSamples.bodyInkById(dark, paper, tint))
            for (mode in ReadingMode.entries) {
                val sample = ReadingModeSamples.colors(mode, dark, paper, tint)
                assertSame(sample, ReadingModeSamples.colors(mode, dark, paper, tint))
                assertEquals("$mode body map dark=$dark paper=$paper tint=$tint", sample.body,
                    requireNotNull(bodies[mode.name]))
            }
            assertEquals(requireNotNull(bodies[expectedMode.name]), requireNotNull(bodies[ReadingMode.SYSTEM.name]))
        }
    }

    private fun contrast(a: Int, b: Int): Double {
        fun luminance(color: Int): Double {
            fun channel(shift: Int): Double {
                val c = (color ushr shift and 255) / 255.0
                return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
            }
            return channel(16) * 0.2126 + channel(8) * 0.7152 + channel(0) * 0.0722
        }
        val x = luminance(a)
        val y = luminance(b)
        return (max(x, y) + 0.05) / (min(x, y) + 0.05)
    }
}
