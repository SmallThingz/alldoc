package app.smallthingz.alldoc.ui

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import androidx.core.view.WindowCompat
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.AppAppearance
import smallthingz.ui.components.NativeColorScheme
import smallthingz.ui.components.NativeUiAppearance
import smallthingz.ui.reverb.ReverbDesign
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.R as UiR

/** Colors used by native reader chrome, independent of document reading colors. */
internal data class NativeReaderPalette(
    val dark: Boolean,
    val background: Int,
    val surface: Int,
    val raised: Int,
    val content: Int,
    val muted: Int,
    val accent: Int,
    val outlineVariant: Int = if (dark) 0xff49454f.toInt() else 0xffcac4d0.toInt(),
    val secondaryContainer: Int = if (dark) 0xff4a4458.toInt() else 0xffe8def8.toInt(),
    val inverseSurface: Int = if (dark) 0xffe6e0e9.toInt() else 0xff322f35.toInt(),
    val inverseOnSurface: Int = if (dark) 0xff322f35.toInt() else 0xfff5eff7.toInt(),
    val inversePrimary: Int = if (dark) 0xff6750a4.toInt() else 0xffd0bcff.toInt(),
    val error: Int = if (dark) 0xfff2b8b5.toInt() else 0xffb3261e.toInt(),
    val field: Int = surface,
    val onAccent: Int = if (dark) 0xff381e72.toInt() else Color.WHITE,
    val paper: Boolean = false,
    val colorScheme: NativeColorScheme = readerFallbackColorScheme(dark, background, raised),
)

internal object NativeReaderTheme {
    /** App paper controls page backdrop grain. Raised chrome always uses the foreground preset. */
    fun background(@Suppress("UNUSED_PARAMETER") context: Context, palette: NativeReaderPalette,
        raised: Boolean = false, appearance: NativeUiAppearance = ReverbDesign.appearance): Drawable {
        if (raised) return AllDocAppearance.foregroundBackground(NativeControlStyle(palette).palette, palette.raised)
        if (!palette.paper) return ColorDrawable(palette.surface)
        val scheme = palette.colorScheme
        return appearance.backdrops.pageBackground(
            if (scheme.background == palette.surface) scheme else scheme.copy(background = palette.surface),
        )
    }

    fun apply(activity: Activity, theme: AppTheme): NativeReaderPalette = apply(activity, AppAppearance(theme))

    fun apply(activity: Activity, appearance: AppAppearance): NativeReaderPalette =
        apply(activity, palette(activity, appearance))

    /** Apply a palette resolved by this bind without reading its resource colors again. */
    fun apply(activity: Activity, palette: NativeReaderPalette): NativeReaderPalette {
        WindowCompat.getInsetsController(activity.window, activity.window.decorView).apply {
            isAppearanceLightStatusBars = !palette.dark
            isAppearanceLightNavigationBars = !palette.dark
        }
        return palette
    }
    fun palette(context: Context, theme: AppTheme): NativeReaderPalette = palette(context, AppAppearance(theme))

    fun palette(context: Context, appearance: AppAppearance): NativeReaderPalette {
        val systemDark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        return resolvePalette(appearance, systemDark, Build.VERSION.SDK_INT) { id ->
            context.resources.getColor(id, context.theme)
        }
    }

    /** Resolve chrome through Reverb; neither app paper nor document paper controls foreground grain. */
    internal fun resolvePalette(appearance: AppAppearance, systemDark: Boolean, sdkInt: Int,
                                readColor: (Int) -> Int): NativeReaderPalette {
        val dark = appearance.theme.isDark(systemDark)
        val resolver = ReverbDesign.appearance.colorScheme
        val colors = if (appearance.tint && sdkInt >= 31) {
            try {
                resolver.resolve(dark, sdkInt, readColor)
            } catch (_: Resources.NotFoundException) {
                // A complete fallback keeps contrasting roles paired if a platform color is missing.
                resolver.resolve(dark, STATIC_PALETTE_SDK, readColor)
            }
        } else {
            resolver.resolve(dark, STATIC_PALETTE_SDK, readColor)
        }
        return NativeReaderPalette(
            dark = dark, background = colors.background, surface = colors.surface,
            raised = colors.raised, content = colors.onSurface, muted = colors.onSurfaceVariant,
            accent = colors.primary, outlineVariant = colors.outlineVariant,
            secondaryContainer = colors.secondaryContainer, inverseSurface = colors.inverseSurface,
            inverseOnSurface = colors.inverseOnSurface, inversePrimary = colors.inversePrimary,
            error = colors.error, field = colors.field, onAccent = colors.onPrimary,
            paper = appearance.paper, colorScheme = colors,
        )
    }
}

private const val STATIC_PALETTE_SDK = 30

/** A contextless palette supplies its backdrop and raised fill. Its Light popup uses white. */
private fun readerFallbackColorScheme(dark: Boolean, background: Int, raised: Int): NativeColorScheme =
    ReverbDesign.appearance.colorScheme.resolve(dark, STATIC_PALETTE_SDK) { id ->
        when (id) {
            UiR.color.native_default_light_background -> background
            UiR.color.native_default_light_foreground -> raised
            UiR.color.native_default_light_popup -> Color.WHITE
            else -> error("Unexpected color resource in the contextless reader palette: $id")
        }
    }
