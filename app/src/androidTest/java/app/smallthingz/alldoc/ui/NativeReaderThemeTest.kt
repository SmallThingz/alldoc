package app.smallthingz.alldoc.ui

import androidx.core.graphics.ColorUtils
import androidx.core.view.WindowCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.AppAppearance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.controls.textSurfaceRange
import smallthingz.ui.reverb.ReverbDesign

@RunWith(AndroidJUnit4::class)
class NativeReaderThemeTest {
    @Test @SdkSuppress(minSdkVersion = 26)
    fun resolvedPaletteApplyKeepsIdentityAndRestoresWindowFlags() {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                for (theme in listOf(AppTheme.LIGHT, AppTheme.DARK)) {
                    val resolved = NativeReaderTheme.palette(activity, AppAppearance(theme, tint = false))
                        .copy(accent = 0xff9b2468.toInt(), surface = 0xffcee3d4.toInt())
                    // Another window owner can change flags without changing our palette.
                    repeat(2) {
                        controller.isAppearanceLightStatusBars = resolved.dark
                        controller.isAppearanceLightNavigationBars = resolved.dark
                        assertSame(resolved, NativeReaderTheme.apply(activity, resolved))
                        assertEquals(!resolved.dark, controller.isAppearanceLightStatusBars)
                        assertEquals(!resolved.dark, controller.isAppearanceLightNavigationBars)
                    }
                }
            }
        }
    }

    @Test fun readerTextRemainsLegibleOnBothChromeSurfaces() {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                for (theme in AppTheme.entries) for (paper in listOf(false, true)) for (tint in listOf(false, true)) {
                    val palette = NativeReaderTheme.apply(activity, AppAppearance(theme, paper, tint))
                    assertEquals(paper, palette.paper)
                    if (palette.dark) {
                        assertEquals(android.graphics.Color.BLACK, palette.background)
                        assertEquals(android.graphics.Color.BLACK, palette.surface)
                    }
                    assertTrue("$theme selected text must be readable", ColorUtils.calculateContrast(palette.onAccent, palette.accent) >= 4.5)
                    for (surface in listOf(palette.surface, palette.raised)) {
                        val range = AllDocAppearance.foregroundBackground(NativeControlStyle(palette).palette, surface)
                            .paintedTextSurface
                        assertNotEquals("Foreground grain must survive paper=$paper", textSurfaceRange(surface), range)
                        for (paintedSurface in listOf((range ushr 32).toInt(), range.toInt())) {
                            assertTrue("$theme primary text must be readable over grain", ColorUtils.calculateContrast(palette.content, paintedSurface) >= 4.5)
                            assertTrue("$theme secondary text must be readable over grain", ColorUtils.calculateContrast(palette.muted, paintedSurface) >= 4.5)
                            assertTrue("$theme selected icons must be visible over grain", ColorUtils.calculateContrast(palette.accent, paintedSurface) >= 3.0)
                        }
                    }
                }
            }
        }
    }

    @Test @SdkSuppress(minSdkVersion = 31)
    fun personalizedSystemPaletteUsesSharedReverbSurfaceTreatment() {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                fun color(id: Int) = activity.resources.getColor(id, activity.theme)
                for (theme in listOf(AppTheme.LIGHT, AppTheme.DARK)) {
                    val palette = NativeReaderTheme.palette(activity, AppAppearance(theme, paper = true, tint = true))
                    val shared = ReverbDesign.appearance.colorScheme.resolve(theme == AppTheme.DARK,
                        android.os.Build.VERSION.SDK_INT, ::color)
                    // Reverb deliberately changes raw Material surface fills while retaining semantic roles.
                    assertEquals(shared, palette.colorScheme)
                    assertEquals(shared.background, palette.background)
                    assertEquals(shared.surface, palette.surface)
                    assertEquals(shared.surfaceContainerHigh, palette.raised)
                    assertEquals(shared.surfaceContainerLow, palette.field)
                    assertEquals(shared.onSurface, palette.content)
                    assertEquals(shared.onSurfaceVariant, palette.muted)
                    assertEquals(shared.primary, palette.accent)
                    assertEquals(shared.onPrimary, palette.onAccent)
                    assertEquals(shared.outlineVariant, palette.outlineVariant)
                    assertEquals(shared.secondaryContainer, palette.secondaryContainer)
                    assertEquals(shared.inverseSurface, palette.inverseSurface)
                    assertEquals(shared.inverseOnSurface, palette.inverseOnSurface)
                    assertEquals(shared.inversePrimary, palette.inversePrimary)
                    assertEquals(shared.error, palette.error)
                }
            }
        }
    }

    @Test fun appPaperToggleDoesNotChangeForegroundColorsOrGrain() {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                for (theme in AppTheme.entries) for (tint in listOf(false, true)) {
                    val flatBackdrop = NativeReaderTheme.palette(activity, AppAppearance(theme, paper = false, tint = tint))
                    val paperBackdrop = NativeReaderTheme.palette(activity, AppAppearance(theme, paper = true, tint = tint))
                    assertEquals(flatBackdrop, paperBackdrop.copy(paper = false))
                    val flatRange = AllDocAppearance.foregroundBackground(NativeControlStyle(flatBackdrop).palette)
                        .paintedTextSurface
                    val paperRange = AllDocAppearance.foregroundBackground(NativeControlStyle(paperBackdrop).palette)
                        .paintedTextSurface
                    assertEquals("Only backdrop texture is configurable here", flatRange, paperRange)
                    assertNotEquals(textSurfaceRange(flatBackdrop.raised), flatRange)
                }
            }
        }
    }
}
