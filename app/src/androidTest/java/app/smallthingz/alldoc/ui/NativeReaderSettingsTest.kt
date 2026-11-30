package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.SeekBar
import androidx.core.graphics.ColorUtils
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.components.NativeDarkSurfacePreset
import smallthingz.ui.components.NativeGroupLayout
import smallthingz.ui.components.NativeSegmentedChoice
import smallthingz.ui.components.NativeSettingsRow
import smallthingz.ui.components.NativeChip
import smallthingz.ui.components.NativeSwatchGrid
import smallthingz.ui.components.NativeToggleRow
import smallthingz.ui.components.NativeMaterialSwitchView
import smallthingz.ui.components.NativeThemeMode
import smallthingz.ui.components.NativeThemeSelector
import smallthingz.ui.components.NativeUiAppearance
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.graphics.NoiseTexture
import smallthingz.ui.text.font.createFontFamilyResolver
import smallthingz.ui.unit.Density

@RunWith(AndroidJUnit4::class)
class NativeReaderSettingsTest {
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }

    private fun themeChoices(selector: NativeThemeSelector): NativeSegmentedChoice =
        descendants(selector).filterIsInstance<NativeSegmentedChoice>().single()

    @Test fun documentSwatchesBalanceAtMeasuredWidthsWithoutReplacingFocusedChoices() = ReaderPersistenceTest().Fixture().use { fixture ->
        fixture.launch(width = 0)
        fixture.await { it.compoundSettingsReady && !it.loading }
        launchReaderTestActivity().use { scenario ->
            for (scale in listOf(1f, 2f)) scenario.onActivity { activity ->
                val configuration = android.content.res.Configuration(activity.resources.configuration).apply { fontScale = scale }
                val context = activity.createConfigurationContext(configuration)
                val route = NativeReaderSettings(context, fixture.reader, null, {}, {}, {}, {}, {})
                try {
                    activity.setContentView(FrameLayout(activity).apply {
                        addView(route.view, FrameLayout.LayoutParams(-1, -1))
                    })
                    route.bind(true)
                    val grid = descendants(route.view).filterIsInstance<NativeSwatchGrid>().single()
                    val ids = listOf(ReadingMode.SYSTEM, ReadingMode.ADAPTIVE_LIGHT, ReadingMode.ADAPTIVE,
                        ReadingMode.ORIGINAL, ReadingMode.HIGH_CONTRAST, ReadingMode.INVERT).map { it.name }
                    val choices = ids.map { requireNotNull(grid.choiceView(it)) }
                    val focused = choices[1]
                    val selected = grid.selectedId
                    val density = context.resources.displayMetrics.density
                    fun dp(value: Int) = (value * density).roundToInt()
                    fun layout(width: Int) {
                        route.view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(dp(680), View.MeasureSpec.EXACTLY))
                        route.view.layout(0, 0, width, dp(680))
                    }
                    assertEquals(scale, grid.resources.configuration.fontScale, 0f)
                    for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                        route.view.layoutDirection = direction
                        layout(dp(760))
                        assertTrue(focused.requestFocusFromTouch())
                        val horizontalInsets = route.view.width - grid.width + grid.paddingLeft + grid.paddingRight
                        val gap = (grid.gapDp * density).roundToInt()
                        val icon = (grid.swatchSizeDp * density).roundToInt()
                        val cell = maxOf(dp(48), choices.maxOf {
                            maxOf(icon, ceil(it.paint.measureText(it.text.toString())).toInt()) +
                                it.compoundPaddingLeft + it.compoundPaddingRight
                        })
                        fun widthFor(columns: Int) = horizontalInsets + columns * cell + (columns - 1) * gap
                        for ((width, expected) in listOf(
                            widthFor(6) to listOf(6), widthFor(6) - 1 to listOf(3, 3),
                            widthFor(3) to listOf(3, 3), widthFor(3) - 1 to listOf(2, 2, 2),
                            widthFor(2) - 1 to List(6) { 1 }, widthFor(6) to listOf(6),
                        )) {
                            layout(width)
                            val rows = choices.groupBy { it.top + it.height / 2 }.values.toList()
                            assertEquals("${scale}× font and $width px Settings width", expected, rows.map { it.size })
                            assertEquals(direction, grid.layoutDirection)
                            assertEquals(selected, grid.selectedId)
                            assertSame(focused, grid.findFocus())
                            for ((id, choice) in ids.zip(choices)) {
                                assertSame(choice, grid.choiceView(id))
                                assertEquals(id == selected, choice.isChecked)
                                assertTrue(choice.left >= grid.paddingLeft && choice.right <= grid.width - grid.paddingRight)
                                val text = requireNotNull(choice.layout)
                                assertEquals(choice.text.length, text.getLineEnd(text.lineCount - 1))
                                assertTrue((0 until text.lineCount).all { text.getEllipsisCount(it) == 0 })
                            }
                            for (row in rows) for ((first, second) in row.zipWithNext()) {
                                assertEquals(gap, if (direction == View.LAYOUT_DIRECTION_RTL) first.left - second.right
                                    else second.left - first.right)
                            }
                        }
                        assertTrue("A wide remeasure releases the temporary cell minimum", choices.all { it.minWidth == dp(48) })
                    }
                } finally { route.dispose() }
            }
        }
    }

    @Test fun uncheckedModifierThumbAndBorderContrastWithTheirSurfaces(): Unit = ReaderPersistenceTest().Fixture().use { fixture ->
        fixture.launch(width = 0)
        fixture.await { it.compoundSettingsReady }
        val contrasts = mutableMapOf<String, Double>()
        launchReaderTestActivity().use { scenario -> scenario.onActivity { activity ->
            for (theme in listOf(AppTheme.DARK, AppTheme.LIGHT)) {
                val appearance = AppAppearance(theme, paper = false, tint = false)
                fixture.reader.updateAppAppearance(appearance)
                val settings = NativeReaderSettings(activity, fixture.reader, null, {}, {}, {}, {}, {})
                try {
                    activity.setContentView(settings.view)
                    settings.bind(true)
                    val density = settings.view.resources.displayMetrics.density
                    val width = (360 * density).roundToInt()
                    val height = (640 * density).roundToInt()
                    settings.view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    settings.view.layout(0, 0, width, height)

                    val rows = descendants(settings.view).filterIsInstance<NativeToggleRow>()
                    val field = NativeReaderTheme.palette(activity, appearance).field
                    for (label in listOf("App paper", "App tint")) {
                        val row = rows.single { candidate ->
                            descendants(candidate).filterIsInstance<android.widget.TextView>()
                                .any { it.contentDescription?.toString() == label }
                        }
                        assertTrue("$theme $label", row.isShown && row.isEnabled)
                        for ((probe, ratio) in uncheckedSwitchContrasts(row, field)) {
                            contrasts["$theme $label $probe"] = ratio
                        }
                    }
                } finally { settings.dispose() }
            }
        } }
        assertEquals("Two themes × two app controls × three contrast pairs", 12, contrasts.size)
        assertTrue("Expected every OFF switch contrast to reach 3:1, measured $contrasts",
            contrasts.values.all { it >= 3.0 })
        Unit
    }

    @Test fun sheetCloseAndSettingsGlyphsPreserveAlphaAndIgnoreDocumentPaper(): Unit =
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            fixture.await { it.compoundSettingsReady && !it.loading && !it.storageBusy }
            launchReaderTestActivity().use { scenario ->
                NoiseTexture.prepare()
                val limit = SystemClock.uptimeMillis() + 5_000
                while (NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND) == null &&
                    SystemClock.uptimeMillis() < limit) SystemClock.sleep(16)
                assertNotNull("Shared foreground shader is ready", NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND))
                scenario.onActivity { activity ->
                    val reader = fixture.reader
                    val app = AppAppearance(AppTheme.DARK, paper = false, tint = false)
                    val document = ThemeSettings(ReadingMode.SYSTEM, ImageTreatment.AUTO, paper = false)
                    reader.updateAppAppearance(app)
                    reader.setAppearance(document)
                    val dark = NativeReaderTheme.palette(activity, app)
                    val foregroundIntensity = NativeDarkSurfacePreset.Amoled.foregroundGrain
                    fun controls(grain: Float) = NativeControlStyle(dark.copy(colorScheme = dark.colorScheme.copy(
                        surfacePreset = NativeDarkSurfacePreset.Amoled.copy(foregroundGrain = grain)))).palette
                    val settings = NativeReaderSettings(activity, reader, null, {}, {}, {}, {}, {})
                    try {
                        activity.setContentView(settings.view)
                        settings.bind(true)
                        val density = activity.resources.displayMetrics.density
                        val width = minOf(activity.resources.displayMetrics.widthPixels, (480 * density).roundToInt())
                        val height = (720 * density).roundToInt()
                        settings.view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                        settings.view.layout(0, 0, width, height)
                        val location = descendants(settings.view).filterIsInstance<NativeSettingsRow>().single {
                            it.contentDescription?.toString()?.startsWith("Location, ") == true
                        }
                        val rowIcon = (0 until location.childCount).map(location::getChildAt).filterIsInstance<ImageView>().single()
                        // Removed Images chips have no paint contract. Real Theme glyphs retain
                        // their dedicated resolved-track/pill, tint and grain witness below.
                        val close = readerSheetClose(activity, controls(foregroundIntensity))
                        close.setColor(dark.colorScheme.onSurfaceVariant)
                        val closeDrawable = requireNotNull(close.view.background)
                        val closeSize = (24 * density).roundToInt()
                        closeDrawable.setBounds(0, 0, closeSize, closeSize)
                        val back = descendants(settings.view).single { it.contentDescription == "Back" }
                        assertTrue("Back touch width remains at least48dp", back.width + .5f >= 48f * density)
                        assertTrue("Back touch height remains at least48dp", back.height + .5f >= 48f * density)
                        val backOutline = requireNotNull(back.foreground)
                        // Match View's foreground bounds; inspect the actual installed stroke
                        // separately so container/icon texture cannot satisfy its grain oracle.
                        backOutline.setBounds(0, 0, back.width, back.height)
                        fun glyphs() = listOf(closeDrawable, requireNotNull(rowIcon.drawable), requireNotNull(back.foreground))
                        val retained = glyphs()
                        val geometry = retained.map { Rect(it.bounds) }
                        assertTrue(geometry.all { !it.isEmpty })
                        fun capture(): List<IntArray> = glyphs().mapIndexed { index, drawable ->
                            assertSame(retained[index], drawable)
                            assertEquals(geometry[index], drawable.bounds)
                            val pixels = Bitmap.createBitmap(drawable.bounds.width(), drawable.bounds.height(), Bitmap.Config.ARGB_8888)
                            try {
                                val canvas = Canvas(pixels)
                                canvas.translate(-drawable.bounds.left.toFloat(), -drawable.bounds.top.toFloat())
                                drawable.draw(canvas)
                                IntArray(pixels.width * pixels.height).also {
                                    pixels.getPixels(it, 0, pixels.width, 0, 0, pixels.width, pixels.height)
                                }
                            } finally { pixels.recycle() }
                        }

                        // Capture the production Settings palette before overriding it for the reference.
                        assertFalse(reader.appearanceForControls.paper)
                        val paperOff = capture()
                        reader.setAppearance(document.copy(paper = true))
                        settings.bind(true)
                        assertTrue(reader.appearanceForControls.paper)
                        val paperOn = capture()
                        reader.setAppearance(document)
                        settings.bind(true)
                        assertFalse(reader.appearanceForControls.paper)
                        val paperOffAgain = capture()

                        // Vary only foreground intensity on the same glyphs to qualify the reference.
                        fun withIntensity(grain: Float): List<IntArray> {
                            val palette = controls(grain)
                            AllDocAppearance.bindForegroundIcon(close.view.background, palette)
                            location.applyPalette(palette)
                            AllDocAppearance.bindForegroundIcon(back.foreground, palette)
                            return capture()
                        }
                        val plain = withIntensity(0f)
                        val textured = withIntensity(foregroundIntensity)
                        val restored = withIntensity(0f)
                        val names = listOf("sheet close", "settings row", "settings Back outline")
                        val referenceFills = listOf(
                            readerSheetStyle(activity, dark).palette.surfaceContainerLow, dark.field,
                        )
                        for (index in names.indices) {
                            val name = names[index]
                            val before = plain[index]
                            val after = textured[index]
                            assertArrayEquals(name, before, restored[index])
                            assertTrue("$name has an exposed transparent corner", before.any { it == Color.TRANSPARENT })
                            for (pixel in before.indices) {
                                assertEquals("$name alpha at $pixel", Color.alpha(before[pixel]), Color.alpha(after[pixel]))
                                if (before[pixel] == Color.TRANSPARENT) assertEquals(Color.TRANSPARENT, after[pixel])
                            }
                            val sameInk = before.indices.filter { Color.alpha(before[it]) == 255 }.groupBy { before[it] }
                                .values.maxByOrNull { it.size }.orEmpty()
                            assertTrue("$name has enough fully opaque pixels of one role tint", sameInk.size >= 12)
                            assertTrue("$name has spatial grain within that same ink", sameInk.map { after[it] }.toSet().size > 1)
                            for (pixel in sameInk) {
                                val original = before[pixel]
                                val grained = after[pixel]
                                // Preserve both existing glyph contrast assertions; the new
                                // decorative border uses outline, not an actionable glyph role.
                                if (index < referenceFills.size)
                                    assertTrue("$name retains 3:1 contrast against its Dark backing",
                                        ColorUtils.calculateContrast(grained, referenceFills[index]) >= 3.0)
                                assertTrue("$name grain stays inside the shared intensity envelope", listOf(
                                    Color.red(original) - Color.red(grained),
                                    Color.green(original) - Color.green(grained),
                                    Color.blue(original) - Color.blue(grained),
                                ).all { kotlin.math.abs(it) <= 12 })
                            }
                        }
                        val borderCenter = (back.height / 2) * back.width + back.width / 2
                        assertEquals("Outline cannot grain or fill its transparent center", Color.TRANSPARENT, textured[2][borderCenter])
                        // withIntensity(0) left this retained border flat. A real Settings bind
                        // must restore its preset even when its outline color does not change.
                        settings.bind(true)
                        assertSame("Unchanged outline retains its drawable", backOutline, back.foreground)
                        assertArrayEquals("Production rebind restores Back outline grain", textured[2], capture()[2])
                        for (index in 1 until retained.size) {
                            val name = names[index]
                            assertArrayEquals("$name at Paper off must be grained", textured[index], paperOff[index])
                            assertArrayEquals("$name at Paper on must match the grained reference", textured[index], paperOn[index])
                            assertArrayEquals("$name at Paper off again must match the grained reference", textured[index], paperOffAgain[index])
                        }
                    } finally {
                        settings.dispose()
                    }
                }
            }
            Unit
        }

    @Test fun themeSelectorGrainsOnlyIconsWithResolvedTrackAndPillInk() {
        NoiseTexture.prepare()
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND) == null &&
            SystemClock.uptimeMillis() < deadline) SystemClock.sleep(16)
        assertNotNull("Shared foreground shader is ready", NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val context = instrumentation.targetContext
            val density = Density(context)
            val fontResolver = createFontFamilyResolver(context)
            val scheme = NativeReaderTheme.palette(context, AppAppearance(AppTheme.DARK, paper = false, tint = false))
            // Deliberately give the raw icon and label the same color as their own surface.
            // The retained contrast painter must resolve white on the track and black on the pill.
            val palette = NativeControlStyle(scheme).palette.copy(
                surface = Color.BLACK, raised = Color.BLACK, content = Color.BLACK,
                selection = Color.WHITE, onAccent = Color.WHITE,
            )
            val baseline = NativeUiAppearance.Default.settingsSelectors.createThemeSelector(
                context, palette, NativeThemeMode.SYSTEM, density, fontResolver, inputAllowed = { false },
            ) { error("The paint fixture must not activate a choice") }
            val grained = AllDocAppearance.createThemeSelector(
                context, palette, NativeThemeMode.SYSTEM, density, fontResolver, inputAllowed = { false },
            ) { error("The paint fixture must not activate a choice") }
            try {
                fun pixels(view: View): IntArray {
                    val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                    try {
                        view.draw(Canvas(bitmap))
                        return IntArray(bitmap.width * bitmap.height).also {
                            bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                        }
                    } finally { bitmap.recycle() }
                }
                for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                    val width = (430f * density.density).roundToInt()
                    for (selector in listOf(baseline, grained)) {
                        selector.layoutDirection = direction
                        selector.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                        selector.layout(0, 0, selector.measuredWidth, selector.measuredHeight)
                    }
                    assertEquals(baseline.height, grained.height)
                    val originalChoices = themeChoices(baseline)
                    val texturedChoices = themeChoices(grained)
                    assertEquals(NativeThemeMode.SYSTEM.name, texturedChoices.selectedId)
                    val originals = NativeThemeMode.entries.map { requireNotNull(originalChoices.choiceView(it.name)) }
                    val variants = NativeThemeMode.entries.map { requireNotNull(texturedChoices.choiceView(it.name)) }
                    val drawables = originals.map { requireNotNull(it.compoundDrawablesRelative[0]) }
                    val flat = pixels(baseline)
                    // Locate glyph coverage using the platform's actual compound drawable paint.
                    // No expected icon position is computed from the production offset formula.
                    val alphas = drawables.map { it.alpha }
                    val withoutIcons = try {
                        drawables.forEach { it.alpha = 0 }
                        pixels(baseline)
                    } finally {
                        drawables.forEachIndexed { index, drawable -> drawable.alpha = alphas[index] }
                    }
                    val textured = pixels(grained)
                    for (index in flat.indices) {
                        if (flat[index] == withoutIcons[index]) {
                            assertEquals("Only actual icon pixels may change ($direction, $index)", flat[index], textured[index])
                        }
                    }
                    for (i in originals.indices) {
                        val original = originals[i]
                        val variant = variants[i]
                        assertEquals(original.text.toString(), variant.text.toString())
                        assertEquals(original.isChecked, variant.isChecked)
                        assertEquals(original.minimumHeight, variant.minimumHeight)
                        fun bounds(owner: ViewGroup, chip: View) = Rect(0, 0, chip.width, chip.height).also {
                            owner.offsetDescendantRectToMyCoords(chip, it)
                        }
                        val cell = bounds(baseline, original)
                        assertEquals(cell, bounds(grained, variant))
                        val resolvedInk = if (original.isChecked) Color.BLACK else Color.WHITE
                        assertNotEquals("Exercise the resolved-ink branch", resolvedInk, original.currentTextColor)
                        val sameInk = mutableListOf<Int>()
                        for (y in cell.top until cell.bottom) for (x in cell.left until cell.right) {
                            val offset = y * width + x
                            if (flat[offset] == resolvedInk && withoutIcons[offset] != resolvedInk) sameInk.add(offset)
                        }
                        assertTrue("Opaque native glyph coverage for ${original.text}", sameInk.size >= 8)
                        assertTrue("Spatial grain for ${original.text} ($direction)",
                            sameInk.map { textured[it] }.toSet().size > 1)
                        for (offset in sameInk) {
                            val color = textured[offset]
                            assertTrue("Glyph retains contrast against its measured underlay",
                                ColorUtils.calculateContrast(color, withoutIcons[offset]) >= 4.5)
                            assertTrue("Glyph stays within the common grain envelope",
                                kotlin.math.abs(Color.red(color) - Color.red(resolvedInk)) <= 12 &&
                                    kotlin.math.abs(Color.green(color) - Color.green(resolvedInk)) <= 12 &&
                                    kotlin.math.abs(Color.blue(color) - Color.blue(resolvedInk)) <= 12)
                        }
                    }
                }
            } finally {
                grained.close()
                baseline.close()
            }
        }
    }

    private fun uncheckedSwitchContrasts(row: NativeToggleRow, field: Int): Map<String, Double> {
        val group = generateSequence(row.parent) { it.parent }.filterIsInstance<NativeGroupLayout>().first()
        val toggle = descendants(row).filterIsInstance<NativeMaterialSwitchView>().single()
        val density = toggle.resources.displayMetrics.density
        assertEquals((52 * density).roundToInt(), toggle.width)
        assertEquals((32 * density).roundToInt(), toggle.height)
        assertTrue("The switch must be enabled", toggle.isEnabled)
        assertTrue("The group probe must lie inside the same row", toggle.top > 1)
        val bounds = Rect(0, 0, toggle.width, toggle.height)
        group.offsetDescendantRectToMyCoords(toggle, bounds)

        // Keep native pixels at mdpi and above. Below mdpi, enlarge the canvas so a 1dp
        // stroke contains a whole output pixel without changing the switch's measured geometry.
        val scale = ceil(1f / density).toInt()
        val width = toggle.width * scale
        val top = scale // Include one source pixel of the group above the switch.
        val pixels = Bitmap.createBitmap(width, top + toggle.height * scale, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(pixels)
            canvas.scale(scale.toFloat(), scale.toFloat())
            canvas.translate(-bounds.left.toFloat(), 1f - bounds.top)
            group.draw(canvas)

            fun sampleMidline(dp: Int): Int {
                val x = dp * width / 52
                val physicalX = if (toggle.layoutDirection == View.LAYOUT_DIRECTION_RTL) width - 1 - x else x
                return pixels.getPixel(physicalX, top + toggle.height * scale / 2)
            }
            // Top center is on the straight part of the capsule in either layout direction.
            val strokePx = density * scale
            val border = pixels.getPixel(width / 2, top + (strokePx / 2).toInt())
            val adjacentGroup = pixels.getPixel(width / 2, top - 1)
            val thumb = sampleMidline(16)
            val track = sampleMidline(36)
            assertTrue("Expected opaque switch, group and field samples",
                listOf(thumb, track, border, adjacentGroup, field).all { Color.alpha(it) == 255 })
            return mapOf(
                "thumb / track" to ColorUtils.calculateContrast(thumb, track),
                "border / field" to ColorUtils.calculateContrast(border, field),
                "border / painted group" to ColorUtils.calculateContrast(border, adjacentGroup),
            )
        } finally { pixels.recycle() }
    }

    @Test fun themeAndStorageActionsFollowActiveRouteState() = ReaderPersistenceTest().Fixture().use { fixture ->
        fixture.launch(width = 0)
        fixture.await { it.compoundSettingsReady && !it.loading && !it.storageBusy }
        launchReaderTestActivity().use { scenario ->
            var locations = 0
            lateinit var route: NativeReaderSettings
            scenario.onActivity { activity ->
                val reader = fixture.reader
                reader.updateAppTheme(AppTheme.LIGHT)
                reader.setAppearance(reader.appearanceForControls.copy(mode = ReadingMode.ADAPTIVE_LIGHT,
                    imageTreatment = ImageTreatment.DIM, paper = false))
                route = NativeReaderSettings(activity, reader, null, {}, {}, { locations++ }, {}, {})
                activity.setContentView(route.view)
                route.bind(true)
                val themes = descendants(route.view).filterIsInstance<NativeThemeSelector>().single()
                val themeOptions = themeChoices(themes)
                val light = requireNotNull(themeOptions.choiceView(NativeThemeMode.LIGHT.name))
                val dark = requireNotNull(themeOptions.choiceView(NativeThemeMode.DARK.name))
                fun paperRow() = descendants(route.view).filterIsInstance<NativeToggleRow>().single { row ->
                    descendants(row).any { it.contentDescription == "Document paper" }
                }
                val paper = paperRow()
                fun assertPaper(expected: Boolean) {
                    assertSame("Rebinding retains the supported Paper input owner", paper, paperRow())
                    assertEquals(expected, reader.appearanceForControls.paper)
                    assertEquals("Theme/Paper actions do not rewrite the passive legacy value",
                        ImageTreatment.DIM, reader.appearanceForControls.imageTreatment)
                }
                val location = descendants(route.view).filterIsInstance<NativeSettingsRow>()
                    .first { it.contentDescription?.toString()?.startsWith("Location, ") == true }
                assertEquals(NativeThemeMode.LIGHT.name, themeOptions.selectedId)
                assertTrue(light.isChecked)
                assertPaper(false)
                assertTrue(dark.performClick())
                assertEquals(AppTheme.DARK, reader.appTheme)
                route.bind(true)
                assertEquals(NativeThemeMode.DARK.name, themeOptions.selectedId)
                assertTrue(dark.isChecked)
                assertFalse(light.isChecked)
                assertPaper(false)
                assertTrue(paper.isEnabled)
                assertTrue(paper.performClick())
                assertPaper(true)
                route.bind(true)
                route.bind(true)
                assertPaper(true)
                assertTrue(location.performClick())
                assertEquals(1, locations)

                route.bind(false)
                assertFalse(themes.isEnabled)
                assertFalse(themes.acceptsNativeInput)
                assertEquals(ViewGroup.FOCUS_BLOCK_DESCENDANTS, themes.descendantFocusability)
                assertFalse(paper.isEnabled)
                light.performClick()
                paper.performClick()
                location.performClick()
                assertEquals("Inactive settings cannot change the theme", AppTheme.DARK, reader.appTheme)
                assertPaper(true)
                assertEquals("Inactive settings cannot open storage", 1, locations)

                route.bind(true)
                assertTrue(themes.isEnabled && light.isEnabled && paper.isEnabled)
                assertTrue(dark.isChecked)
                assertTrue(light.performClick())
                assertEquals(AppTheme.LIGHT, reader.appTheme)
                route.bind(true)
                assertEquals(NativeThemeMode.LIGHT.name, themeOptions.selectedId)
                assertTrue(light.isChecked)
                assertPaper(true)
                assertTrue(paper.performClick())
                assertPaper(false)
                route.bind(true)
                assertPaper(false)
                assertTrue(location.performClick())
                assertEquals(2, locations)

                route.dispose()
                dark.performClick()
                paper.performClick()
                location.performClick()
                assertEquals("Disposed settings cannot change the theme", AppTheme.LIGHT, reader.appTheme)
                assertPaper(false)
                assertEquals("Disposed settings cannot open storage", 2, locations)
            }
            fixture.await { it.appTheme == AppTheme.LIGHT && !it.appearanceForControls.paper &&
                it.appearanceForControls.imageTreatment == ImageTreatment.DIM }
        }
    }

    @Test fun enlargedThemeChoicesKeepLabelsSelectionAndFocusWhenWidthChanges(): Unit = ReaderPersistenceTest().Fixture().use { fixture ->
        fixture.launch(width = 0)
        fixture.await { it.compoundSettingsReady && !it.loading }
        launchReaderTestActivity().use { scenario ->
            lateinit var route: NativeReaderSettings
            lateinit var themes: NativeSegmentedChoice
            lateinit var choices: Map<NativeThemeMode, NativeChip>
            lateinit var focused: NativeChip
            lateinit var labels: Map<NativeThemeMode, String>
            var expectedWidth = 0
            scenario.onActivity { activity ->
                val configuration = android.content.res.Configuration(activity.resources.configuration).apply { fontScale = 2f }
                val context = activity.createConfigurationContext(configuration)
                fixture.reader.updateAppTheme(AppTheme.LIGHT)
                fixture.reader.setAppearance(ThemeSettings(ReadingMode.SYSTEM, ImageTreatment.RECOLOR))
                route = NativeReaderSettings(context, fixture.reader, null, {}, {}, {}, {}, {})
                activity.setContentView(FrameLayout(activity).apply {
                    addView(route.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                })
                route.bind(true)
                themes = themeChoices(descendants(route.view).filterIsInstance<NativeThemeSelector>().single())
                labels = NativeThemeMode.entries.associateWith { context.getString(it.labelRes) }
                choices = labels.keys.associateWith { requireNotNull(themes.choiceView(it.name)) }
                focused = requireNotNull(choices[NativeThemeMode.DARK])
                assertEquals(2f, themes.resources.configuration.fontScale, 0f)
            }
            fun awaitLayout() {
                val deadline = SystemClock.uptimeMillis() + 10_000
                var ready = false
                while (!ready && SystemClock.uptimeMillis() < deadline) {
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    scenario.onActivity { ready = route.view.width == expectedWidth && !route.view.isLayoutRequested &&
                        themes.width > 0 && !themes.isLayoutRequested && choices.values.all { it.width > 0 && !it.isLayoutRequested } }
                    if (!ready) SystemClock.sleep(16)
                }
                assertTrue("Enlarged theme choices did not finish layout", ready)
            }
            fun assertLabels() {
                assertEquals(NativeThemeMode.LIGHT.name, themes.selectedId)
                for ((treatment, label) in labels) {
                    val choice = requireNotNull(themes.choiceView(treatment.name))
                    assertSame("Reflow must retain $label's input owner", choices[treatment], choice)
                    assertEquals("Theme labels must remain visible", label, choice.text.toString())
                    val node = requireNotNull(choice.createAccessibilityNodeInfo())
                    try { assertEquals(label, (node.contentDescription ?: node.text)?.toString()) }
                    finally { node.recycle() }
                    assertEquals(treatment == NativeThemeMode.LIGHT, choice.isChecked)
                    assertTrue(choice.isEnabled)
                    assertTrue("$label must stay inside the choice group", choice.left >= themes.paddingLeft &&
                        choice.right <= themes.width - themes.paddingRight && choice.top >= themes.paddingTop &&
                        choice.bottom <= themes.height - themes.paddingBottom)
                    val textLayout = requireNotNull(choice.layout)
                    assertTrue("$label needs rendered text", textLayout.lineCount > 0)
                    for (line in 0 until textLayout.lineCount) {
                        assertEquals("$label must not be ellipsized", 0, textLayout.getEllipsisCount(line))
                        assertTrue("$label must fit its text area", textLayout.getLineMax(line) <= textLayout.width + 1f)
                    }
                    assertTrue("$label's text must fit vertically", choice.height >=
                        textLayout.height + choice.compoundPaddingTop + choice.compoundPaddingBottom)
                }
                val bounds = choices.values.map { android.graphics.Rect(it.left, it.top, it.right, it.bottom) }
                bounds.forEachIndexed { index, first ->
                    for (other in index + 1 until bounds.size) {
                        assertFalse("Theme choices must not overlap", android.graphics.Rect.intersects(first, bounds[other]))
                    }
                }
            }
            // Optional retained pixels for the existing endpoint oracles; no extra test/window.
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val evidenceNonce = InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce")
            var evidenceDirectory: java.io.File? = null
            data class SettingsFrame(val window: Rect, val selected: String?, val focus: View?,
                val app: AppAppearance, val document: ThemeSettings, val direction: Int,
                val choices: List<List<Any>>)
            fun retainEndpoint(name: String, expectedTheme: AppTheme) {
                val directory = evidenceDirectory ?: return
                val deadline = SystemClock.uptimeMillis() + 5_000
                lateinit var observed: SettingsFrame
                var endpointFocus: View? = null
                scenario.onActivity { endpointFocus = route.view.findFocus() }
                fun rect(view: View): Rect {
                    val xy = IntArray(2).also(view::getLocationInWindow)
                    return Rect(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height)
                }
                fun capture(): Bitmap = copyOwnedCommittedReaderWindow(scenario, route.view, name,
                    bounds = { it.window }, deadline = deadline) { activity ->
                    assertSame(activity.window.decorView, route.view.rootView)
                    assertEquals(expectedTheme, fixture.reader.appTheme)
                    assertSame("Capture must retain the endpoint's focus owner", endpointFocus, route.view.findFocus())
                    assertEquals(2f, route.view.resources.configuration.fontScale, 0f)
                    val local = Rect()
                    if (!route.view.isShown || !route.view.hasWindowFocus() || !route.view.isHardwareAccelerated ||
                        route.view.width != expectedWidth || route.view.isLayoutRequested || themes.isLayoutRequested ||
                        choices.values.any { it.isLayoutRequested } || !route.view.getLocalVisibleRect(local) ||
                        !local.contains(0, 0, route.view.width, route.view.height)) null
                    else SettingsFrame(rect(route.view), themes.selectedId, route.view.findFocus(),
                        fixture.reader.appAppearance, fixture.reader.appearanceForControls, route.view.layoutDirection,
                        choices.values.map { listOf(it, rect(it), it.text.toString(), it.isChecked, it.isEnabled,
                            it.isFocused, it.isPressed, it.visibility, it.alpha) }).also { observed = it }
                }
                var retained: Bitmap? = null
                try {
                    retained = capture()
                    // Reuse the dock's bounded consecutive-committed-frame settlement convention.
                    // Geometry/owner mismatches remain terminal inside the strict capture helper.
                    while (true) {
                        val next = capture()
                        val same = next.sameAs(checkNotNull(retained))
                        retained?.recycle()
                        retained = next
                        if (same) break
                        check(SystemClock.uptimeMillis() < deadline) { "Settings endpoint pixels did not settle: $name" }
                    }
                    val file = java.io.File(directory, "$name.png")
                    check(file.createNewFile())
                    file.outputStream().use { check(checkNotNull(retained).compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    val bytesHash = java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                        .joinToString("") { "%02x".format(it) }
                    java.io.File(directory, "$name.json").writeText(org.json.JSONObject()
                        .put("selector", "NativeReaderSettingsTest#enlargedThemeChoicesKeepLabelsSelectionAndFocusWhenWidthChanges")
                        .put("phase", name).put("nonce", evidenceNonce).put("sdk", android.os.Build.VERSION.SDK_INT)
                        .put("pngSha256", bytesHash).put("window", observed.window.flattenToString())
                        .put("fontScale", 2).put("layoutDirection", observed.direction).put("selected", observed.selected)
                        .put("focusedChoice", choices.entries.firstOrNull { it.value === observed.focus }?.key?.name ?: "none")
                        .put("appAppearance", observed.app.toString())
                        .put("documentAppearance", observed.document.toString())
                        .put("scope", "Owned Settings viewport at an existing asserted endpoint; visual review pending")
                        .toString(2))
                } finally { retained?.recycle() }
            }
            try {
                evidenceDirectory = evidenceNonce?.let { nonce ->
                    require(nonce.matches(Regex("[0-9a-f]{32}")))
                    check(android.os.Build.VERSION.SDK_INT >= 29) { "Settings evidence requires frame commit on API 29+" }
                    java.io.File(instrumentation.targetContext.cacheDir, "settings-large-$nonce").apply {
                        check(mkdir()) { "Settings evidence directory already exists or cannot be created" }
                        instrumentation.sendStatus(0, Bundle().apply { putString("settingsLargeEvidence", absolutePath) })
                    }
                }
                for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                    scenario.onActivity { route.view.layoutDirection = direction }
                    for ((index, widthDp) in listOf(360, 260, 360).withIndex()) {
                        scenario.onActivity { activity ->
                            val ownerWidth = (route.view.parent as View).width.takeIf { it > 0 }
                                ?: activity.resources.displayMetrics.widthPixels
                            expectedWidth = minOf(ownerWidth, (widthDp * route.view.resources.displayMetrics.density + .5f).toInt())
                            route.view.layoutParams = route.view.layoutParams.apply { width = expectedWidth }
                            route.bind(true)
                            route.bind(true)
                        }
                        awaitLayout()
                        scenario.onActivity {
                            assertEquals(direction, themes.layoutDirection)
                            assertLabels()
                            if (index == 0) assertTrue("A theme choice must accept input focus", focused.requestFocusFromTouch())
                            else assertTrue("Width changes and rebinds must retain the focused choice", focused.isFocused)
                        }
                        if (direction == View.LAYOUT_DIRECTION_LTR && index > 0)
                            retainEndpoint(if (index == 1) "light-narrow-2x-ltr" else "light-wide-2x-ltr", AppTheme.LIGHT)
                    }
                }
                scenario.onActivity {
                    route.bind(false)
                    assertTrue(choices.values.none { it.isEnabled })
                    requireNotNull(choices[NativeThemeMode.SYSTEM]).performClick()
                    assertEquals("Inactive settings cannot change the theme", AppTheme.LIGHT, fixture.reader.appTheme)
                    assertEquals(ImageTreatment.RECOLOR, fixture.reader.appearanceForControls.imageTreatment)
                    route.bind(true)
                    assertEquals(NativeThemeMode.LIGHT.name, themes.selectedId)
                    val dark = requireNotNull(choices[NativeThemeMode.DARK])
                    val light = requireNotNull(choices[NativeThemeMode.LIGHT])
                    assertSame(dark, themes.choiceView(NativeThemeMode.DARK.name))
                    assertTrue("The retained Dark chip must be attached", dark.isAttachedToWindow)
                    assertTrue("Reactivation must enable Dark", themes.isEnabled && dark.isEnabled)
                    val hadClickListener = dark.hasOnClickListeners()
                    val clickResult = dark.performClick()
                    val observation = "Dark click returned $clickResult, hadClickListener=$hadClickListener, checked=${dark.isChecked}, " +
                        "selected=${themes.selectedId}, model=${fixture.reader.appTheme}"
                    assertEquals(observation, AppTheme.DARK, fixture.reader.appTheme)
                    route.bind(true)
                    assertEquals(observation, NativeThemeMode.DARK.name, themes.selectedId)
                    assertTrue(observation, dark.isChecked && !light.isChecked)
                    route.bind(true)
                    assertSame(dark, themes.choiceView(NativeThemeMode.DARK.name))
                    assertTrue(dark.isChecked && !light.isChecked)
                    assertEquals(NativeThemeMode.DARK.name, themes.selectedId)
                    assertEquals(AppTheme.DARK, fixture.reader.appTheme)
                    assertEquals("Theme actions leave the passive legacy image value unchanged",
                        ImageTreatment.RECOLOR, fixture.reader.appearanceForControls.imageTreatment)
                }
                if (evidenceDirectory != null) {
                    awaitLayout()
                    retainEndpoint("dark-wide-2x-rtl", AppTheme.DARK)
                }
            } finally { scenario.onActivity { route.dispose() } }
        }
        Unit
    }

    @Test fun paperAndTintRemainIndependentAcrossRebindAndModelRecreation() {
        for (legacy in listOf(ImageTreatment.DIM, ImageTreatment.RECOLOR)) paperAndTintPreserveLegacy(legacy)
    }

    private fun paperAndTintPreserveLegacy(legacy: ImageTreatment) = ReaderPersistenceTest().Fixture().use { fixture ->
        fixture.launch(width = 0)
        fixture.await { it.compoundSettingsReady && !it.loading && !it.storageBusy }
        val initialApp = AppAppearance(AppTheme.LIGHT, paper = false, tint = false)
        val initialDocument = ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, legacy, 67,
            paper = false, tint = false)
        val savedApp = initialApp.copy(tint = true)
        val savedDocument = initialDocument.copy(paper = true)
        launchReaderTestActivity().use { scenario ->
            var route: NativeReaderSettings? = null
            var expectedApp = initialApp
            var expectedDocument = initialDocument
            lateinit var verifyBound: () -> Unit
            lateinit var tapModifier: (String, Boolean) -> Unit
            lateinit var verifyRefusals: () -> Unit
            try {
                scenario.onActivity { activity ->
                    val reader = fixture.reader
                    reader.updateAppAppearance(initialApp)
                    reader.setAppearance(initialDocument)
                    val settings = NativeReaderSettings(activity, reader, null, {}, {}, {}, {}, {})
                    route = settings
                    activity.setContentView(settings.view)
                    settings.bind(true)
                    assertTrue("Legacy image values have no presented setting choices",
                        descendants(settings.view).filterIsInstance<NativeSegmentedChoice>().none { group ->
                            ImageTreatment.entries.any { group.choiceView(it.name) != null }
                        })
                    val labels = setOf("App paper", "App tint", "Document paper", "Document tint")
                    fun controls(): Map<String, NativeToggleRow> {
                        val found = descendants(settings.view).filterIsInstance<NativeToggleRow>().mapNotNull { control ->
                            val label = descendants(control).filterIsInstance<android.widget.TextView>()
                                .mapNotNull { it.contentDescription?.toString() }
                                .singleOrNull { it in labels }
                            label?.let { it to control }
                        }.toList()
                        assertEquals("Each modifier must have exactly one presented input owner", 4, found.size)
                        return found.toMap()
                    }
                    fun layoutAndReveal(target: View) {
                        val decor = activity.window.decorView
                        val width = decor.width.takeIf { it > 0 } ?: activity.resources.displayMetrics.widthPixels
                        val height = decor.height.takeIf { it > 0 } ?: activity.resources.displayMetrics.heightPixels
                        settings.view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                        settings.view.layout(0, 0, width, height)
                        assertTrue(target.isAttachedToWindow && target.isShown)
                        target.requestRectangleOnScreen(android.graphics.Rect(0, 0, target.width, target.height), true)
                    }
                    fun checked(control: NativeToggleRow): Boolean? {
                        if (control.visibility == View.GONE) {
                            assertNull("Original's GONE row has no exposed semantic geometry", control.createAccessibilityNodeInfo())
                            return null
                        }
                        layoutAndReveal(control)
                        val title = descendants(control).filterIsInstance<android.widget.TextView>()
                            .single { it.contentDescription?.toString() in labels }
                        val description = descendants(control).filterIsInstance<android.widget.TextView>()
                            .single { it.contentDescription.isNullOrEmpty() && it.text.isNotEmpty() }
                        val scopedName = title.contentDescription.toString()
                        val exposed = ArrayList<View>()
                        control.addChildrenForAccessibility(exposed)
                        assertTrue("The native switch merges the title and description into one node", exposed.isEmpty())
                        val node = requireNotNull(control.createAccessibilityNodeInfo())
                        try {
                            assertNull(node.text)
                            assertEquals("$scopedName\n${description.text}", node.contentDescription?.toString())
                            assertEquals(activity.getString(smallthingz.ui.R.string.switch_role),
                                androidx.core.view.accessibility.AccessibilityNodeInfoCompat.wrap(node).roleDescription?.toString())
                            assertTrue(node.isVisibleToUser)
                            assertTrue(node.isScreenReaderFocusable)
                            assertTrue("The whole row is the checked accessibility owner", node.isCheckable)
                            assertEquals(control.isEnabled, node.isEnabled)
                            assertEquals(0, node.childCount)
                            assertEquals(control.isEnabled,
                                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                            if (control.isEnabled) assertTrue(node.isClickable)
                            val accessory = descendants(control).filterIsInstance<NativeMaterialSwitchView>().single()
                            assertFalse(accessory.isClickable)
                            accessory.createAccessibilityNodeInfo()?.let { passive ->
                                try {
                                    assertFalse(passive.isCheckable)
                                    assertFalse(passive.isClickable)
                                    assertFalse(passive.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                                } finally { passive.recycle() }
                            }
                            return node.isChecked
                        } finally { node.recycle() }
                    }
                    fun assertRejected(control: NativeToggleRow, attempt: () -> Unit) {
                        val beforeApp = reader.appAppearance
                        val beforeDocument = reader.appearanceForControls
                        val beforeChecked = checked(control)
                        attempt()
                        assertEquals("A rejected attempt must leave app appearance unchanged", beforeApp, reader.appAppearance)
                        assertEquals("A rejected attempt must leave document appearance unchanged", beforeDocument, reader.appearanceForControls)
                        assertEquals("A rejected attempt must not flip the row's checked state", beforeChecked, checked(control))
                    }
                    fun tap(label: String, description: Boolean) {
                        val control = controls().getValue(label)
                        val target = descendants(control).filterIsInstance<android.widget.TextView>().single {
                            if (description) it.contentDescription.isNullOrEmpty() && it.text.isNotEmpty()
                            else it.contentDescription?.toString() == label
                        }
                        layoutAndReveal(target)
                        val visible = android.graphics.Rect()
                        assertTrue("The actual label or description must be visible before its tap", target.getLocalVisibleRect(visible))
                        assertFalse(visible.isEmpty)
                        val targetOrigin = IntArray(2)
                        val origin = IntArray(2)
                        target.getLocationInWindow(targetOrigin)
                        control.getLocationInWindow(origin)
                        val x = visible.exactCenterX() + targetOrigin[0] - origin[0]
                        val y = visible.exactCenterY() + targetOrigin[1] - origin[1]
                        assertTrue(x >= 0 && x < control.width && y >= 0 && y < control.height)
                        val downTime = SystemClock.uptimeMillis()
                        for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                            val event = android.view.MotionEvent.obtain(downTime, downTime + if (action == android.view.MotionEvent.ACTION_UP) 1 else 0,
                                action, x, y, 0).apply { source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
                            try { control.dispatchTouchEvent(event) } finally { event.recycle() }
                        }
                    }
                    val switches = controls()
                    assertEquals(labels, switches.keys)
                    val modes = descendants(settings.view).filterIsInstance<NativeSwatchGrid>().single()
                    val expectedModes = listOf(ReadingMode.SYSTEM, ReadingMode.ADAPTIVE_LIGHT, ReadingMode.ADAPTIVE,
                        ReadingMode.ORIGINAL, ReadingMode.HIGH_CONTRAST, ReadingMode.INVERT)
                    assertEquals(6, descendants(modes).filterIsInstance<NativeChip>().count())
                    assertTrue("Main Settings fills each swatch cell", modes.fillEqualCells)
                    assertEquals("Main Settings permits all six columns when space allows", 6, modes.maxColumns)
                    expectedModes.forEach { assertNotNull(modes.choiceView(it.name)) }
                    assertNull("Paper is an independent modifier, not a colour-mode radio", modes.choiceView(ReadingMode.SEPIA.name))
                    fun assertBound() {
                        settings.bind(true)
                        val current = controls()
                        assertEquals(expectedApp, reader.appAppearance)
                        assertEquals(expectedDocument, reader.appearanceForControls)
                        val expectedChecked = mapOf("App paper" to expectedApp.paper, "App tint" to expectedApp.tint,
                            "Document paper" to expectedDocument.paper, "Document tint" to expectedDocument.tint)
                        for ((label, control) in switches) {
                            assertSame("Rebinding must retain $label's input owner", control, current[label])
                            assertEquals(label, expectedChecked.getValue(label), checked(control))
                            assertTrue("$label must remain available in an adaptive mode", control.isEnabled)
                        }
                        assertEquals(expectedDocument.mode.name, modes.selectedId)
                        assertTrue("Retained Settings binding keeps equal-width swatches", modes.fillEqualCells)
                    }
                    verifyBound = ::assertBound
                    tapModifier = ::tap
                    verifyRefusals = {
                        assertTrue(requireNotNull(modes.choiceView(ReadingMode.ORIGINAL.name)).performClick())
                        settings.bind(true)
                        assertEquals(savedDocument.copy(mode = ReadingMode.ORIGINAL), reader.appearanceForControls)
                        for (label in listOf("Document paper", "Document tint")) {
                            val control = requireNotNull(switches[label])
                            assertEquals("Original removes the inapplicable row from layout and semantics", View.GONE, control.visibility)
                            assertFalse("Original preserves modifiers without offering an inapplicable control", control.isShown)
                            assertFalse(control.isEnabled)
                            assertRejected(control) { control.performClick() }
                            assertRejected(control) { control.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null) }
                            assertRejected(control) {
                                descendants(control).filterIsInstance<NativeMaterialSwitchView>().single().performClick()
                            }
                        }
                        assertEquals(savedApp, reader.appAppearance)
                        assertEquals(savedDocument.copy(mode = ReadingMode.ORIGINAL), reader.appearanceForControls)
                        assertTrue(requireNotNull(modes.choiceView(ReadingMode.ADAPTIVE_LIGHT.name)).performClick())
                        assertBound()
                        assertTrue(requireNotNull(switches["Document paper"]).isShown)
                        assertTrue(requireNotNull(switches["Document tint"]).isShown)
                        settings.bind(false)
                        switches.values.forEach { control ->
                            assertFalse(control.isEnabled)
                            assertRejected(control) { control.performClick() }
                            assertRejected(control) { control.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null) }
                            assertRejected(control) {
                                descendants(control).filterIsInstance<NativeMaterialSwitchView>().single().performClick()
                            }
                        }
                        assertEquals(savedApp, reader.appAppearance)
                        assertEquals(savedDocument, reader.appearanceForControls)
                        assertBound()
                    }
                    assertBound()
                    assertBound() // Repeating an unchanged bind must not manufacture a user transition.
                }
                val steps: List<Triple<String, Boolean, () -> Unit>> = listOf(
                    Triple("App paper", false) { expectedApp = expectedApp.copy(paper = true) },
                    Triple("Document tint", true) { expectedDocument = expectedDocument.copy(tint = true) },
                    Triple("App tint", false) { expectedApp = expectedApp.copy(tint = true) },
                    Triple("Document paper", true) { expectedDocument = expectedDocument.copy(paper = true) },
                    Triple("App paper", true) { expectedApp = savedApp },
                    Triple("Document tint", false) { expectedDocument = savedDocument },
                )
                for ((label, description, expectChange) in steps) {
                    scenario.onActivity { tapModifier(label, description) }
                    // Framework ACTION_UP may post PerformClick; observe it off Main before asserting.
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    scenario.onActivity { expectChange(); verifyBound() }
                }
                scenario.onActivity { verifyRefusals() }
            } finally {
                scenario.onActivity { activity ->
                    route?.dispose()
                    activity.setContentView(FrameLayout(activity))
                }
            }
        }
        fixture.stateBarrier()
        assertEquals("Supported modifiers preserve the stored legacy value", legacy.name,
            fixture.context.getSharedPreferences("reader", 0).getString("imageTreatment", null))
        // A new ReaderModel with the same scoped store tests hydration, not process death.
        fixture.launch(width = 0)
        fixture.await { it.compoundSettingsReady && it.appAppearance == savedApp && it.appearanceForControls == savedDocument }
    }

    @Test fun pendingCompoundSettingsRejectChangesUntilSavedValuesAreLoaded(): Unit = ReaderPersistenceTest().Fixture().use { fixture ->
        val appearance = ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, ImageTreatment.KEEP, 67, paper = true, tint = true)
        val copies = CopySettings(false, 768L * 1024 * 1024, 37, "content://storage/tree/docs")
        val preferences = fixture.context.getSharedPreferences("reader", 0)
        assertTrue(preferences.edit().putString("mode", "SEPIA")
            .putString("imageTreatment", appearance.imageTreatment.name).putInt("paperRoughness", 67).commit())
        val appPreferences = fixture.context.getSharedPreferences("app-appearance", 0)
        assertTrue(appPreferences.edit().putString("theme", "DARK").putBoolean("paper", false)
            .putBoolean("tint", true).commit())
        val appAppearance = AppAppearance(AppTheme.DARK, paper = true, tint = true)
        fixture.store.saveCopySettings(copies)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var blocker: Future<*>? = null
        val worker = ReaderModel::class.java.getDeclaredField("StateWorker").let {
            it.isAccessible = true; it.get(null) as ExecutorService
        }
        try {
            fixture.launch(width = 0, beforeCreate = {
                blocker = worker.submit { entered.countDown(); check(release.await(15, TimeUnit.SECONDS)) }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
            })
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderSettings
                lateinit var slider: SeekBar
                lateinit var documentDark: NativeChip
                lateinit var documentModifiers: List<NativeToggleRow>
                lateinit var revealModifier: (NativeToggleRow) -> Unit
                scenario.onActivity { activity ->
                    route = NativeReaderSettings(activity, fixture.reader, null, {}, {}, {}, {}, {})
                    activity.setContentView(route.view)
                    route.bind(true)
                    revealModifier = { control ->
                        val decor = activity.window.decorView
                        val width = decor.width.takeIf { it > 0 } ?: activity.resources.displayMetrics.widthPixels
                        val height = decor.height.takeIf { it > 0 } ?: activity.resources.displayMetrics.heightPixels
                        route.view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                        route.view.layout(0, 0, width, height)
                        control.requestRectangleOnScreen(android.graphics.Rect(0, 0, control.width, control.height), true)
                    }
                    val theme = descendants(route.view).filterIsInstance<NativeThemeSelector>().single()
                    assertTrue("App theme remains available", requireNotNull(themeChoices(theme).choiceView(NativeThemeMode.DARK.name)).isEnabled)
                    val labels = setOf("App paper", "App tint", "Document paper", "Document tint")
                    val modifiers = descendants(route.view).filterIsInstance<NativeToggleRow>().associateBy { control ->
                        descendants(control).filterIsInstance<android.widget.TextView>()
                            .mapNotNull { it.contentDescription?.toString() }.single { it in labels }
                    }
                    assertEquals(labels, modifiers.keys)
                    val appPaper = requireNotNull(modifiers["App paper"])
                    assertTrue("App Paper remains available while saved settings load", appPaper.isEnabled)
                    assertTrue(requireNotNull(modifiers["App tint"]).isEnabled)
                    appPaper.performClick()
                    assertTrue(fixture.reader.appAppearance.paper)
                    documentModifiers = listOf(requireNotNull(modifiers["Document paper"]),
                        requireNotNull(modifiers["Document tint"]))
                    documentModifiers.forEach { control ->
                        assertFalse(control.isEnabled)
                        revealModifier(control)
                        val node = requireNotNull(control.createAccessibilityNodeInfo())
                        val beforeChecked = node.isChecked
                        try { assertTrue(node.isCheckable); assertFalse(node.isEnabled) } finally { node.recycle() }
                        val beforeDocument = fixture.reader.appearanceForControls
                        val beforeApp = fixture.reader.appAppearance
                        val accessory = descendants(control).filterIsInstance<NativeMaterialSwitchView>().single()
                        assertFalse(accessory.isClickable)
                        for (attempt in listOf<() -> Unit>({ control.performClick() },
                            { control.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null) },
                            { accessory.performClick() })) {
                            attempt()
                            assertEquals(beforeDocument, fixture.reader.appearanceForControls)
                            assertEquals(beforeApp, fixture.reader.appAppearance)
                            val after = requireNotNull(control.createAccessibilityNodeInfo())
                            try { assertEquals(beforeChecked, after.isChecked) } finally { after.recycle() }
                        }
                    }
                    val appearanceChoices = descendants(route.view).filterIsInstance<NativeSwatchGrid>().single()
                    documentDark = requireNotNull(appearanceChoices.choiceView(ReadingMode.ADAPTIVE.name))
                    slider = descendants(route.view).filterIsInstance<SeekBar>().first { it.contentDescription == "Storage limit" }
                    assertFalse(documentDark.isEnabled)
                    assertFalse(slider.isEnabled)
                    documentDark.performClick()
                    assertEquals(ThemeSettings(), fixture.reader.appearanceForControls)
                }
                release.countDown()
                blocker!!.get(5, TimeUnit.SECONDS)
                fixture.await { it.compoundSettingsReady && !it.storageBusy && it.copySettings == copies &&
                    it.appearanceForControls == appearance && it.appAppearance == appAppearance }
                scenario.onActivity {
                    route.bind(true)
                    assertTrue(slider.isEnabled)
                    documentModifiers.forEach { control ->
                        assertTrue(control.isEnabled)
                        revealModifier(control)
                        val node = requireNotNull(control.createAccessibilityNodeInfo())
                        try { assertTrue(node.isCheckable); assertTrue(node.isChecked); assertTrue(node.isEnabled) }
                        finally { node.recycle() }
                    }
                    val args = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 10f) }
                    assertTrue(slider.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, args))
                }
                val expected = copies.copy(enabled = true, maxBytes = 512L * 1024 * 1024, maxCount = 1_000_000)
                fixture.await { it.copySettings == expected }
                fixture.stateBarrier()
                assertEquals(expected, fixture.store.copySettings())
                scenario.onActivity { route.bind(true); assertTrue(documentDark.performClick()) }
                fixture.await { it.appearanceForControls == appearance.copy(mode = ReadingMode.ADAPTIVE) }
                fixture.stateBarrier()
                assertEquals("ADAPTIVE", preferences.getString("mode", null))
                assertEquals("KEEP", preferences.getString("imageTreatment", null))
                assertEquals(67, preferences.getInt("paperRoughness", -1))
                assertTrue(preferences.getBoolean("paper", false))
                assertTrue(preferences.getBoolean("tint", false))
                assertEquals("DARK", appPreferences.getString("theme", null))
                assertTrue(appPreferences.getBoolean("paper", false))
                assertTrue("A pre-hydration Paper click must preserve the saved Tint", appPreferences.getBoolean("tint", false))
                scenario.onActivity { route.dispose() }
            }
        } finally {
            release.countDown()
            blocker?.get(15, TimeUnit.SECONDS)
        }
        Unit
    }
}
