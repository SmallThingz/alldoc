package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import smallthingz.ui.controls.ControlPalette
import smallthingz.ui.reverb.ReverbDesign
import smallthingz.ui.components.NativeColorScheme
import smallthingz.ui.R as UiR

class NativeReaderAppearanceAdapterTest {
    private val readColor: (Int) -> Int = { id -> 0xff000000.toInt() or (id and 0x00ffffff) }

    private fun assertForegroundPresetRetained(scheme: NativeColorScheme) {
        val controls = scheme.pageControls
        val flat = ControlPalette(controls.surface, controls.raised, controls.content, controls.muted,
            controls.accent, controls.onAccent, controls.selection, controls.outline)
        assertNotEquals("The route retains the theme-owned foreground preset", flat, controls)
    }

    @Test fun freshChromeUsesTheReverbPlatformSchemeAndPaperBackdrop() {
        for (systemDark in listOf(false, true)) for (sdk in listOf(28, 30, 31, 34)) {
            val chrome = NativeReaderTheme.resolvePalette(AppAppearance(), systemDark, sdk, readColor)
            assertEquals(ReverbDesign.appearance.colorScheme.resolve(systemDark, sdk, readColor), chrome.colorScheme)
            assertTrue(chrome.paper)
            assertForegroundPresetRetained(chrome.colorScheme)
        }
    }

    @Test fun savedModeAndTintResolveThroughReverbForEverySupportedResourcePath() {
        for (theme in AppTheme.entries) for (systemDark in listOf(false, true)) {
            for (tint in listOf(false, true)) for (sdk in listOf(28, 30, 31, 33, 34, 37)) {
                val appearance = AppAppearance(theme, tint = tint)
                val actual = NativeReaderTheme.resolvePalette(appearance, systemDark, sdk, readColor)
                val expected = ReverbDesign.appearance.colorScheme.resolve(
                    theme.isDark(systemDark), if (tint) sdk else 30, readColor)
                assertEquals(theme.isDark(systemDark), actual.dark)
                assertEquals(expected, actual.colorScheme)
                assertEquals(expected.background, actual.background)
                assertEquals(expected.surface, actual.surface)
                assertEquals(expected.raised, actual.raised)
                assertEquals(expected.field, actual.field)
                val controlStyle = NativeControlStyle(actual)
                assertEquals(expected.settingsControls.surface, controlStyle.field)
                assertEquals(expected.pageControls.raised, controlStyle.raised)
                assertEquals(expected.onSurface, actual.content)
                assertEquals(expected.onSurfaceVariant, actual.muted)
                assertEquals(expected.primary, actual.accent)
                assertEquals(expected.onPrimary, actual.onAccent)
                assertEquals(expected.pageControls, NativeControlStyle(actual).palette)
            }
        }
    }

    @Test fun readerFormsUseSharedFieldRoleWhenLowAndHighContainersDiffer() {
        for (dark in listOf(false, true)) {
            val actual = NativeReaderTheme.resolvePalette(
                AppAppearance(if (dark) AppTheme.DARK else AppTheme.LIGHT, tint = false), dark, 30, readColor)
            val shared = actual.colorScheme
            if (dark) {
                assertNotEquals("The AMOLED low container distinguishes the field mapping",
                    shared.surfaceContainerLow, shared.field)
            } else {
                assertEquals(readColor(UiR.color.native_default_light_foreground), shared.field)
                assertEquals(shared.surfaceContainerLow, shared.field)
            }
            assertEquals(shared.settingsControls.surface, actual.field)
            assertEquals(shared.settingsControls.surface, NativeControlStyle(actual).field)
            assertEquals(shared.pageControls.raised, NativeControlStyle(actual).raised)
        }
    }

    @Test fun paperPreferenceDoesNotDisableForegroundTreatment() {
        for (theme in AppTheme.entries) for (systemDark in listOf(false, true)) {
            for (tint in listOf(false, true)) {
                val appearance = AppAppearance(theme, paper = false, tint = tint)
                val plain = NativeReaderTheme.resolvePalette(appearance, systemDark, 34, readColor)
                val paper = NativeReaderTheme.resolvePalette(appearance.copy(paper = true), systemDark, 34, readColor)
                assertEquals(plain.copy(paper = true), paper)
                assertEquals(NativeControlStyle(plain).palette, NativeControlStyle(paper).palette)
                assertForegroundPresetRetained(plain.colorScheme)
            }
        }
    }

    @Test fun explicitDocumentContrastColorsRetainTheAppsSemanticSurfaceMetadata() {
        for (theme in listOf(AppTheme.LIGHT, AppTheme.DARK)) {
            val app = NativeReaderTheme.resolvePalette(AppAppearance(theme), false, 30, readColor)
            val base = app.colorScheme.pageControls
            val custom = NativeControlStyle(
                content = 0xff112233.toInt(), muted = 0xff334455.toInt(), accent = 0xff445566.toInt(),
                surface = -1, raised = 0xffeeeeee.toInt(), onAccent = -1, basePalette = base,
            ).palette
            assertEquals(base.copy(content = 0xff112233.toInt(), muted = 0xff334455.toInt(),
                accent = 0xff445566.toInt(), surface = -1, raised = 0xffeeeeee.toInt(), onAccent = -1), custom)
            // Equality includes the library-owned preset even though the app cannot inspect it.
            val flattened = ControlPalette(custom.surface, custom.raised, custom.content, custom.muted,
                custom.accent, custom.onAccent, custom.selection, custom.outline)
            assertNotEquals(flattened, custom)
        }
    }

    @Test fun tintOffNeverReadsDynamicResources() {
        for (theme in AppTheme.entries) for (systemDark in listOf(false, true)) {
            val reads = mutableListOf<Int>()
            val backdrop = UiR.color.native_default_light_background
            val foreground = UiR.color.native_default_light_foreground
            val popup = UiR.color.native_default_light_popup
            val lightRoles = setOf(backdrop, foreground, popup)
            val actual = NativeReaderTheme.resolvePalette(AppAppearance(theme, tint = false), systemDark, 37) { id ->
                assertTrue("Tint off only admits the shared Light resources", id in lightRoles)
                reads += id
                readColor(id)
            }
            val dark = theme.isDark(systemDark)
            assertEquals(if (dark) emptySet<Int>() else lightRoles, reads.toSet())
            assertEquals(if (dark) 0 else lightRoles.size, reads.size)
            assertEquals(NativeColorScheme.fallback(dark).primary, actual.accent)
            if (!dark) {
                assertEquals(readColor(backdrop), actual.background)
                assertEquals(readColor(foreground), actual.field)
                assertEquals(readColor(foreground), actual.raised)
                assertEquals(readColor(popup), actual.colorScheme.surfaceBright)
            }
        }
    }

    @Test fun anchoredLightPopupUsesItsOwnResourceAcrossForegroundAndPaperChanges() {
        val recipe = ReverbDesign.appearance.modals.anchoredPanel
        // Deliberately include a non-white popup token: a hardcoded white "fix" must fail.
        for (popup in listOf(0xffffffff.toInt(), 0xffd7e8f9.toInt())) {
            for (foreground in listOf(0xfffcfcfc.toInt(), 0xffc8c8c8.toInt())) {
                for (paper in listOf(false, true)) {
                    val reads = mutableListOf<Int>()
                    val palette = NativeReaderTheme.resolvePalette(
                        AppAppearance(AppTheme.LIGHT, paper = paper, tint = false), true, 37,
                    ) { id ->
                        reads += id
                        when (id) {
                            UiR.color.native_default_light_background -> 0xfff6f6f6.toInt()
                            UiR.color.native_default_light_foreground -> foreground
                            UiR.color.native_default_light_popup -> popup
                            else -> error("Static Light must read only its three shared surface resources: $id")
                        }
                    }
                    assertEquals(1, reads.count { it == UiR.color.native_default_light_popup })
                    assertEquals(foreground, palette.colorScheme.surfaceContainerHigh)
                    assertEquals("Anchored fill follows the popup token, independently of foreground and app paper",
                        popup, recipe.surfaceColor(palette.colorScheme))
                    assertNotEquals(foreground, recipe.surfaceColor(palette.colorScheme))
                    assertForegroundPresetRetained(palette.colorScheme)
                }
            }
        }
        // Raw Material has no resolved popup override and still uses the generic lift.
        val raw = NativeColorScheme.fallback(false).copy(surfaceContainerHigh = 0xfffcfcfc.toInt())
        assertEquals(0xfff2f2f2.toInt(), recipe.surfaceColor(raw))
    }

    @Test fun explicitPaletteDefaultsRetainSharedFallbackRolesAndGrainWithoutContext() {
        for (dark in listOf(false, true)) {
            val material = NativeColorScheme.fallback(dark)
            val backdrop = readColor(UiR.color.native_default_light_background)
            val raised = 0xffd1e2f3.toInt()
            val actual = NativeReaderPalette(dark, backdrop, material.surface, raised,
                material.onSurface, material.onSurfaceVariant, material.primary)
            val expected = ReverbDesign.appearance.colorScheme.resolve(dark, 30) { id ->
                when (id) {
                    UiR.color.native_default_light_background -> backdrop
                    UiR.color.native_default_light_foreground -> raised
                    UiR.color.native_default_light_popup -> android.graphics.Color.WHITE
                    else -> error("Unexpected static color resource: $id")
                }
            }
            assertEquals(expected, actual.colorScheme)
            assertEquals(backdrop, actual.background)
            assertEquals(material.primary, actual.colorScheme.primary)
            if (!dark) {
                assertEquals(backdrop, actual.colorScheme.background)
                assertEquals(raised, actual.colorScheme.raised)
                assertEquals(android.graphics.Color.WHITE, actual.colorScheme.surfaceBright)
            }
            assertForegroundPresetRetained(actual.colorScheme)
        }
    }

    @Test fun homeAdapterRetainsTheRoutesPaletteWithoutAnExplicitSecondArgument() {
        val app = NativeReaderTheme.resolvePalette(AppAppearance(AppTheme.DARK), false, 30, readColor)
        val home = NativeHomeColors(app.content, app.muted, app.accent, app.surface, app.raised,
            app.outlineVariant, app.surface, field = app.field, onAccent = app.onAccent,
            basePalette = app.colorScheme.pageControls)
        assertEquals(NativeControlStyle(app).palette, NativeControlStyle(home).palette)
    }
}
