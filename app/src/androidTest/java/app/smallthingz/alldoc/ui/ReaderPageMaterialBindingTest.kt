package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ReadingModeSamples
import app.smallthingz.alldoc.theme.ThemeSettings
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.components.NativeGrainPreset
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeSurface
import smallthingz.ui.components.NativeSwatchChoice
import smallthingz.ui.components.NativeSwatchGrid
import smallthingz.ui.components.NativeUiAppearance
import smallthingz.ui.controls.textSurfaceForeground
import smallthingz.ui.controls.textSurfaceRange
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.graphics.NoiseTexture
import smallthingz.ui.reverb.ReverbDesign
import smallthingz.ui.scroll.NativeScrollIndicatorScrollView
import smallthingz.ui.scroll.NativeScrollIndicatorStyle

/** Actual route hosts compared with the configured public material, not an unconfigured View. */
@RunWith(AndroidJUnit4::class)
class ReaderPageMaterialBindingTest {
    @Test fun homePageUsesConfiguredMaterialAcrossPresetSeedAndPaperRebinds() {
        awaitTexture()
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            launchReaderTestActivity().use { scenario ->
                scenario.onActivity { activity ->
                    val route = NativeReaderHomeRoute(activity, activity, fixture.reader, null,
                        onOpen = {}, onInternalOpen = {}, onSettings = {}, onAbout = {}, onAccess = {})
                    try {
                        route.bind(false)
                        exercise(route.view, route::applyPagePalette)
                    } finally { route.dispose() }
                }
            }
        }
    }

    @Test fun bothCatalogPagesUseConfiguredMaterialAcrossPresetSeedAndPaperRebinds() {
        awaitTexture()
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val examples = NativeExamplesRoute(activity, activity, {}, {})
                try { exercise(examples.view, examples::applyPalette) }
                finally { examples.dispose() }
                val licenses = NativeLicensesRoute(activity, activity, {})
                try { exercise(licenses.view, licenses::applyPalette) }
                finally { licenses.dispose() }
            }
        }
    }

    @Test fun accessPageBindsBackgroundPaperAndScrollUnderlayAcrossRebinds() {
        awaitTexture()
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val factory = viewModelFactory {
                    initializer { ReaderAccessModel(activity.application, { false }, "reader-page-material-test") }
                }
                val access = ViewModelProvider(activity, factory)[ReaderAccessModel::class.java]
                var appAppearance = AppAppearance(AppTheme.LIGHT, paper = false, tint = false)
                val route = NativeReaderAccessRoute(activity, access,
                    onRequest = { error("Unexpected access request") }, onSkip = { error("Unexpected skip") },
                    appAppearance = { appAppearance })
                try {
                    activity.setContentView(route.view)
                    val palette = NativeReaderTheme.palette(activity, appAppearance)
                    val flat = ColorDrawable(palette.background)
                    val paper = ReverbDesign.appearance.backdrops.pageBackground(
                        palette.colorScheme.copy(background = palette.background))
                    val flatRange = textSurfaceRange(palette.background)
                    // Probe the scrollbar with an ink whose contrast decision changes with the underlay alone.
                    val muted = (0..255).map { Color.rgb(it, it, it) }.firstOrNull {
                        textSurfaceForeground(flatRange, it) != textSurfaceForeground(paper.paintedTextSurface, it)
                    } ?: throw AssertionError("The thumb probe needs distinct flat and textured ink")
                    for (enabled in listOf(false, true, false)) {
                        appAppearance = appAppearance.copy(paper = enabled)
                        route.bind(true)
                        assertArrayEquals("Access bind(true), paper=$enabled", paint(if (enabled) paper else flat),
                            paint(requireNotNull(route.view.background)))
                        val range = if (enabled) paper.paintedTextSurface else flatRange
                        assertEquals("Access scrollbar ink, paper=$enabled", textSurfaceForeground(range, muted),
                            thumbPixel(route.view, palette, muted))
                    }
                    // Start with paper off. Take focus once on the mounted route, after the thumb probe's layout.
                    val skip = descendants(route.view).filterIsInstance<NativeMaterialButtonView>()
                        .single { it.label.getText() == "Not now" }
                    assertTrue(skip.isEnabled)
                    assertTrue("Not now accepts input focus", skip.requestFocusFromTouch())
                    assertSame(skip, activity.currentFocus)
                    for (enabled in listOf(true, false)) {
                        appAppearance = appAppearance.copy(paper = enabled)
                        route.bind(true)
                        assertTrue("Not now remains enabled, paper=$enabled", skip.isEnabled)
                        assertSame("Not now retains input focus, paper=$enabled", skip, activity.currentFocus)
                    }
                    val icon = descendants(route.view).filterIsInstance<ImageView>().single()
                    val retained = requireNotNull(icon.drawable)
                    appAppearance = AppAppearance(AppTheme.DARK, paper = false, tint = false)
                    val dark = NativeReaderTheme.palette(activity, appAppearance)
                    val flatIcon = requireNotNull(activity.getDrawable(R.drawable.ic_reader_storage)).mutate().apply {
                        setTint(dark.accent)
                    }
                    val plain = paint(flatIcon)
                    val interior = plain.indices.filter { plain[it] == dark.accent }
                    assertTrue("Storage illustration has a solid Material ink interior", interior.size >= 12)
                    assertTrue("Storage illustration has exposed transparent pixels", plain.any { it == Color.TRANSPARENT })
                    var grained: IntArray? = null
                    for (enabled in listOf(false, true, false)) {
                        appAppearance = appAppearance.copy(paper = enabled)
                        route.bind(true)
                        assertSame(retained, icon.drawable)
                        val pixels = paint(retained)
                        val first = grained
                        if (first == null) grained = pixels else assertArrayEquals("Illustration ignores app Paper", first, pixels)
                        assertTrue("Same-ink illustration has spatial grain", interior.map { pixels[it] }.toSet().size > 1)
                        for (index in plain.indices) assertEquals(Color.alpha(plain[index]), Color.alpha(pixels[index]))
                        for (index in interior) {
                            assertNearInk(dark.accent, pixels[index])
                            assertTrue("Illustration remains readable against the app page color",
                                ColorUtils.calculateContrast(pixels[index], dark.background) >= 3.0)
                        }
                    }
                    exercise(route.view, route::applyPagePalette, NativeReaderPalette::background)
                } finally { route.dispose() }
            }
        }
    }

    @Test fun swatchCheckGrainsIndependentlyOfTheDocumentSample() {
        awaitTexture()
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val dark = NativeReaderTheme.palette(activity, AppAppearance(AppTheme.DARK, paper = false, tint = false))
                val palette = NativeControlStyle(dark).palette
                val mode = ReadingMode.ADAPTIVE
                var appearance = ThemeSettings(mode = mode, paper = false)
                val controls = NativeDocumentAppearanceControls(activity, dark, { appearance }, { false }) {
                    error("Paint comparison must not change the appearance")
                }
                val baseline = NativeSwatchGrid(activity, palette)
                // With the already-grained badge unchanged, zero check ink isolates its actual coverage.
                val withoutCheck = NativeSwatchGrid(activity, palette.copy(onAccent = Color.TRANSPARENT))
                try {
                    val layout = descendants(controls.view).filterIsInstance<NativeSwatchGrid>().single()
                    fun selectedIcon(grid: NativeSwatchGrid): Drawable {
                        val choice = requireNotNull(grid.choiceView(mode.name))
                        assertTrue(choice.isEnabled && choice.isChecked)
                        return requireNotNull(choice.compoundDrawablesRelative[1])
                    }
                    // Rasterize the real retained chip. The independent coverage reference is
                    // Android's native text Layout, not a second invocation of the grain painter.
                    fun labelRasters(choice: android.widget.TextView): Pair<IntArray, IntArray> {
                        choice.measure(View.MeasureSpec.makeMeasureSpec(activity.readerDp(160), View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                        choice.layout(0, 0, choice.measuredWidth, choice.measuredHeight)
                        val paragraph = requireNotNull(choice.layout)
                        assertEquals("Dark", paragraph.text.toString())
                        assertFalse(paragraph.text is android.text.Spanned)
                        assertEquals(1, paragraph.lineCount)
                        assertEquals(0, paragraph.getEllipsisCount(0))
                        assertEquals(0, choice.scrollX); assertEquals(0, choice.scrollY)
                        val labelTop = choice.compoundPaddingTop
                        val textTop = choice.baseline - paragraph.getLineBaseline(0)
                        assertTrue("Native label lies wholly below the swatch artwork",
                            textTop >= labelTop && textTop + paragraph.height <= choice.height - choice.compoundPaddingBottom)
                        val rendered = Bitmap.createBitmap(choice.width, choice.height, Bitmap.Config.ARGB_8888)
                        try {
                            val coverage = Bitmap.createBitmap(choice.width, choice.height, Bitmap.Config.ARGB_8888)
                            try {
                                choice.draw(Canvas(rendered))
                                assertEquals(choice.currentTextColor, paragraph.paint.color)
                                assertNull(paragraph.paint.shader)
                                val canvas = Canvas(coverage)
                                canvas.translate(choice.compoundPaddingLeft.toFloat(), textTop.toFloat())
                                paragraph.draw(canvas)
                                val pixels = IntArray(choice.width * (choice.height - labelTop))
                                val mask = IntArray(pixels.size)
                                rendered.getPixels(pixels, 0, choice.width, 0, labelTop, choice.width, choice.height - labelTop)
                                coverage.getPixels(mask, 0, choice.width, 0, labelTop, choice.width, choice.height - labelTop)
                                return pixels to mask
                            } finally { coverage.recycle() }
                        } finally { rendered.recycle() }
                    }
                    var retainedChoice: View? = null
                    var retainedLabel: CharSequence? = null
                    var labelPixels: IntArray? = null
                    var labelCoverage: IntArray? = null
                    var retained: Drawable? = null
                    var texturedCheck: Map<Int, Int>? = null
                    var sampleOff: Int? = null
                    for (paper in listOf(false, true, false)) {
                        appearance = appearance.copy(paper = paper)
                        controls.bind(appearance, dark, enabled = true)
                        val choice = requireNotNull(layout.choiceView(mode.name))
                        val priorChoice = retainedChoice
                        if (priorChoice == null) {
                            retainedChoice = choice
                            retainedLabel = choice.text
                        } else {
                            assertSame("Paper rebind retains the selected control", priorChoice, choice)
                            assertSame("Paper rebind retains the native label", retainedLabel, choice.text)
                        }
                        val (paintedLabel, nativeCoverage) = labelRasters(choice)
                        val labelInk = choice.currentTextColor
                        assertEquals(255, Color.alpha(labelInk))
                        val opaqueLabel = nativeCoverage.indices.filter { nativeCoverage[it] == labelInk }
                        assertTrue("Native label has an opaque glyph interior", opaqueLabel.size >= 8)
                        assertTrue("Label foreground grain is present with either document Paper value",
                            opaqueLabel.count { paintedLabel[it] != labelInk } >= 6 &&
                                opaqueLabel.map { paintedLabel[it] }.toSet().size > 1)
                        for (index in opaqueLabel) assertNearInk(labelInk, paintedLabel[index])
                        val previousLabel = labelPixels
                        if (previousLabel == null) {
                            labelPixels = paintedLabel
                            labelCoverage = nativeCoverage
                        } else {
                            assertArrayEquals("Paper leaves native label coverage unchanged", labelCoverage, nativeCoverage)
                            assertArrayEquals("Paper leaves the entire label foreground band unchanged", previousLabel, paintedLabel)
                        }
                        val original = selectedIcon(layout)
                        val first = retained
                        if (first == null) retained = original else assertSame(first, original)
                        val darkConfiguration = activity.resources.configuration.uiMode and
                            android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES
                        val sample = ReadingModeSamples.colors(mode, darkConfiguration, appearance.paper, appearance.tint)
                        val option = NativeSwatchChoice(mode.name, "Dark", sample.background, sample.body)
                        baseline.bindSwatches(listOf(option), mode.name)
                        withoutCheck.bindSwatches(listOf(option), mode.name)
                        val plain = paint(selectedIcon(baseline))
                        val underlay = paint(selectedIcon(withoutCheck))
                        val observed = paint(original)
                        val interior = plain.indices.filter { plain[it] == palette.onAccent && underlay[it] != plain[it] }
                        assertTrue("The check path has a true opaque ink interior", interior.size >= 6)
                        assertTrue("Check stroke has same-ink spatial grain",
                            interior.map { observed[it] }.toSet().size > 1)
                        for (index in plain.indices) {
                            if (plain[index] == underlay[index])
                                assertEquals("Document sample and grained badge outside the check", plain[index], observed[index])
                        }
                        for (index in interior) {
                            assertNearInk(palette.onAccent, observed[index])
                            assertTrue("Check remains readable against the existing badge",
                                ColorUtils.calculateContrast(observed[index], underlay[index]) >= 3.0)
                        }
                        val check = interior.associateWith { observed[it] }
                        val prior = texturedCheck
                        if (prior == null) texturedCheck = check else assertEquals("Check is independent of document Paper", prior, check)
                        // Upper sample interior away from the preview lines, outline and selected badge.
                        val samplePixel = observed[12 * 64 + 30]
                        assertEquals("Authored role sample fill survives this control opt-in", sample.background, samplePixel)
                        if (sampleOff == null) sampleOff = samplePixel
                        else if (paper) assertNotEquals("The Paper control changes the sample", sampleOff, samplePixel)
                        else assertEquals(sampleOff, samplePixel)
                    }
                } finally {
                    withoutCheck.close()
                    baseline.close()
                    controls.close()
                }
            }
        }
    }

    private fun assertNearInk(ink: Int, actual: Int) {
        assertEquals(Color.alpha(ink), Color.alpha(actual))
        assertTrue("Grain retains the role tint within the common intensity envelope",
            kotlin.math.abs(Color.red(ink) - Color.red(actual)) <= 12 &&
                kotlin.math.abs(Color.green(ink) - Color.green(actual)) <= 12 &&
                kotlin.math.abs(Color.blue(ink) - Color.blue(actual)) <= 12)
    }

    private fun thumbPixel(scroll: NativeScrollIndicatorScrollView, palette: NativeReaderPalette, muted: Int): Int {
        // Bind only the foreground. The actual Access route owns the currently bound underlay.
        val density = scroll.resources.displayMetrics.density
        scroll.bindIndicator(NativeControlStyle(palette).palette.copy(muted = muted, surfacePreset = null),
            NativeScrollIndicatorStyle(widthDp = 8f / density, rightInsetDp = 2f / density, minThumbHeightDp = 24f / density))
        val width = (280 * density).toInt()
        scroll.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(64, View.MeasureSpec.EXACTLY))
        scroll.layout(0, 0, width, 64)
        scroll.scrollTo(0, 0)
        assertTrue("Access content must overflow the sample viewport", scroll.canScrollVertically(1))
        val bitmap = Bitmap.createBitmap(width, 64, Bitmap.Config.ARGB_8888)
        return try {
            scroll.draw(Canvas(bitmap))
            bitmap.getPixel(width - 6, 12) // Center of the opaque thumb interior at zero scroll.
        } finally { bitmap.recycle() }
    }

    private fun exercise(host: View, bind: (NativeReaderPalette, NativeUiAppearance) -> Unit,
        pageFill: (NativeReaderPalette) -> Int = NativeReaderPalette::surface) {
        for (theme in listOf(AppTheme.LIGHT, AppTheme.DARK)) {
            val resolved = NativeReaderTheme.resolvePalette(AppAppearance(theme, tint = false), false, 30) {
                0xffeeeeee.toInt()
            }
            val original = resolved.copy(background = 0xff795647.toInt(), surface = 0xff467384.toInt(), paper = true,
                colorScheme = resolved.colorScheme.copy(background = 0xff123456.toInt(),
                    surfacePreset = NativeGrainPreset(backgroundGrain = 1f, foregroundGrain = .25f)))
            val fill = pageFill(original)
            val appearance = ReverbDesign.appearance
            bind(original, appearance)
            val retainedChildren = descendants(host)
            val controls = NativeControlStyle(original).palette
            val foregroundPixels = paint(AllDocAppearance.foregroundBackground(controls, original.raised))
            val surfaces = retainedChildren.filterIsInstance<NativeSurface>()
            val surfacePaint = surfaces.map { paint(it.background) }
            val legacy = paint(NoiseDrawable(fill, NoiseDrawable.SEED_BACKGROUND))
            var rejectsLegacy = 0
            // Same fill and paper flag: the previous Home guard missed intensity-only changes.
            // Same entire palette: the previous Catalog guard missed seed-only changes.
            for (intensity in listOf(1f, .25f, 0f, 1f)) {
                val palette = original.copy(colorScheme = original.colorScheme.copy(
                    surfacePreset = NativeGrainPreset(intensity, .25f)))
                for (seed in listOf<Int?>(NoiseDrawable.SEED_BACKGROUND, 17, null, NoiseDrawable.SEED_BACKGROUND)) {
                    val configured = appearance.copy(backdrops = appearance.backdrops.copy(pageGrainSeed = seed))
                    bind(palette, configured)
                    val expected = configured.backdrops.pageBackground(palette.colorScheme.copy(background = fill))
                    val actual = requireNotNull(host.background)
                    assertArrayEquals("Configured route page", paint(expected), paint(actual))
                    if (!legacy.contentEquals(paint(expected))) rejectsLegacy++
                    bind(palette, configured)
                    assertSame("Equal binds retain the background", actual, host.background)

                    bind(palette.copy(paper = false), configured)
                    assertTrue(host.background is ColorDrawable)
                    assertTrue(paint(host.background).all { it == fill })
                    bind(palette, configured)
                    assertArrayEquals("Paper round trip", paint(expected), paint(host.background))
                    assertEquals(NativeControlStyle(palette).palette,
                        NativeControlStyle(palette.copy(paper = false)).palette)
                    assertArrayEquals("Foreground material is independent", foregroundPixels,
                        paint(AllDocAppearance.foregroundBackground(NativeControlStyle(palette).palette, palette.raised)))
                    val current = descendants(host)
                    assertEquals(retainedChildren.size, current.size)
                    retainedChildren.indices.forEach { assertSame(retainedChildren[it], current[it]) }
                    surfaces.indices.forEach { assertArrayEquals("Retained foreground surface", surfacePaint[it],
                        paint(surfaces[it].background)) }
                }
            }
            assertTrue("Regression must reject the old full-intensity fixed-seed construction", rejectsLegacy > 0)
            assertEquals(0xff123456.toInt(), original.colorScheme.background)
        }
    }

    private fun descendants(view: View): List<View> = buildList {
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            val child = view.getChildAt(index)
            add(child); addAll(descendants(child))
        }
    }

    private fun paint(drawable: Drawable): IntArray = paintReaderArtwork(drawable)
    private fun awaitTexture() = awaitReaderArtworkTexture()
}

private fun paintReaderArtwork(drawable: Drawable): IntArray {
    val previous = Rect(drawable.bounds)
    val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
    try {
        drawable.setBounds(0, 0, 64, 64)
        drawable.draw(Canvas(bitmap))
        return IntArray(64 * 64).also { bitmap.getPixels(it, 0, 64, 0, 0, 64, 64) }
    } finally { drawable.bounds = previous; bitmap.recycle() }
}

internal fun awaitReaderArtworkTexture() {
    NoiseTexture.prepare()
    val deadline = SystemClock.uptimeMillis() + 5_000
    while (NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND) == null &&
        SystemClock.uptimeMillis() < deadline) SystemClock.sleep(10)
    assertNotNull("Shared texture must be ready", NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND))
}

/** Compare a retained route glyph with its independent flat resource and the expected semantic ink. */
internal fun assertReaderArtworkGrained(view: ImageView, resource: Int, ink: Int, label: String,
    useColorFilter: Boolean = false) {
    assertEquals(255, Color.alpha(ink))
    val flat = requireNotNull(view.context.getDrawable(resource)).mutate().apply {
        if (useColorFilter) setColorFilter(ink, PorterDuff.Mode.SRC_ATOP) else setTint(ink)
    }
    val actual = requireNotNull(view.drawable)
    val bounds = Rect(actual.bounds)
    val plain = paintReaderArtwork(flat)
    val grained = paintReaderArtwork(actual)
    assertEquals("$label bounds are restored", bounds, actual.bounds)
    assertSame("$label retains its artwork", actual, view.drawable)
    assertTrue("$label has transparent pixels", plain.any { it == Color.TRANSPARENT })
    for (i in plain.indices) assertEquals("$label alpha at $i", Color.alpha(plain[i]), Color.alpha(grained[i]))
    val interior = plain.indices.filter { plain[it] == ink }
    assertTrue("$label has a fully opaque single-ink interior", interior.size >= 12)
    assertTrue("$label has spatial grain in that interior", interior.map { grained[it] }.toSet().size > 1)
    for (i in interior) assertTrue("$label retains its Material tint",
        kotlin.math.abs(Color.red(ink) - Color.red(grained[i])) <= 12 &&
            kotlin.math.abs(Color.green(ink) - Color.green(grained[i])) <= 12 &&
            kotlin.math.abs(Color.blue(ink) - Color.blue(grained[i])) <= 12)
}
