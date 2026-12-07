package app.smallthingz.alldoc.ui

import android.content.Context
import android.graphics.Color
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.os.Bundle
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import app.smallthingz.alldoc.R
import smallthingz.ui.components.NativeActionSheetStyle
import smallthingz.ui.components.NativeActionSheetIcon
import smallthingz.ui.text.view.NativeActionDescriptionView
import android.widget.Button
import android.widget.EditText
import androidx.core.graphics.ColorUtils
import app.smallthingz.alldoc.state.AppTheme
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeMaterialButtonStyle
import smallthingz.ui.components.NativeSliderColors
import smallthingz.ui.components.NativeSliderStyle
import smallthingz.ui.components.NativeTextField
import smallthingz.ui.text.TextStyle
import smallthingz.ui.text.font.FontFamily
import smallthingz.ui.text.font.createFontFamilyResolver
import smallthingz.ui.unit.Density
import smallthingz.ui.controls.ControlPalette
import smallthingz.ui.controls.ControlStyle
import smallthingz.ui.interaction.view.isNativeClickActivationKey
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.reverb.ReverbDesign

/** Shared semantic inputs; keeping them here does not require the Home collection widget. */
internal data class NativeHomeColors(val text: Int, val secondary: Int, val accent: Int,
    val surface: Int, val placeholder: Int, val outline: Int, val paper: Int,
    val field: Int = placeholder, val onAccent: Int? = null, val paperTexture: Boolean = false,
    val basePalette: ControlPalette? = null, val colorScheme: smallthingz.ui.components.NativeColorScheme? = null)

/** Native controls share semantic colors without depending on the Activity's framework theme. */
internal data class NativeControlStyle(
    val content: Int, val muted: Int, val accent: Int, val surface: Int, val raised: Int,
    val onAccent: Int? = null, val field: Int = raised,
    val basePalette: ControlPalette? = null,
) {
    constructor(colors: NativeHomeColors, basePalette: ControlPalette? = colors.basePalette) : this(colors.text, colors.secondary, colors.accent, colors.surface, colors.placeholder, colors.onAccent, colors.field, basePalette)
    constructor(colors: NativeReaderPalette) : this(colors.content, colors.muted, colors.accent, colors.surface, colors.raised, colors.onAccent, colors.field, colors.colorScheme.pageControls)

    private val resolvedOnAccent = onAccent ?: if (ColorUtils.calculateContrast(Color.BLACK, accent) > ColorUtils.calculateContrast(Color.WHITE, accent)) Color.BLACK else Color.WHITE
    // Copy semantic metadata with the colors: rebuilding a ControlPalette drops foreground grain.
    val palette = basePalette?.copy(surface = surface, raised = raised, content = content, muted = muted,
        accent = accent, onAccent = resolvedOnAccent) ?: ControlPalette(surface, raised, content, muted,
        accent, resolvedOnAccent, ColorUtils.blendARGB(surface, accent, .14f), ColorUtils.setAlphaComponent(content, 36))

    fun shape(context: Context, color: Int, radius: Int = 12, stroke: Int? = null) =
        ControlStyle(context, palette).shape(color, radius, stroke)

    fun apply(button: Button, primary: Boolean = false, outlined: Boolean = false) {
        ControlStyle(button.context, palette).applyButton(button, filled = primary, outlined = outlined)
        button.elevation = if (primary) button.context.readerDp(2).toFloat() else 0f
        button.stateListAnimator = null
    }

    fun apply(button: NativeMaterialButtonView, primary: Boolean = false, outlined: Boolean = false) {
        button.bindReaderAction(palette, primary = primary)
        button.foreground = if (outlined) shape(button.context, Color.TRANSPARENT, stroke = palette.outline) else null
    }

    fun apply(input: EditText) {
        if (input is NativeTextField) input.applyPalette(palette)
        else ControlStyle(input.context, palette).applyInput(input)
    }
}

/** Initial construction colors; the retained app state supplies subsequent palette bindings. */
internal fun nativeSystemControlPalette(context: Context): ControlPalette =
    NativeControlStyle(NativeReaderTheme.palette(context, AppTheme.SYSTEM)).palette

/** The slider uses a distinct Material role that the general control palette does not expose. */
internal fun nativeReaderSliderStyle(palette: NativeReaderPalette, steps: Int = 0) = NativeSliderStyle(
    steps = steps,
    colors = NativeSliderColors(
        inactiveTrackColor = palette.secondaryContainer,
        activeTickColor = palette.secondaryContainer,
    ),
)

private val actionTypography = ReverbDesign.appearance.buttons.text.labelStyle
private var resolverAdjustment = 0
private var actionResolver: FontFamily.Resolver? = null

internal fun readerFontResolver(context: Context): FontFamily.Resolver {
    val adjustment = if (android.os.Build.VERSION.SDK_INT >= 31) context.resources.configuration.fontWeightAdjustment else 0
    return actionResolver?.takeIf { resolverAdjustment == adjustment } ?: createFontFamilyResolver(context).also {
        resolverAdjustment = adjustment
        actionResolver = it
    }
}

internal fun readerAction(context: Context, label: String, palette: ControlPalette,
    primary: Boolean = false, style: NativeMaterialButtonStyle = NativeMaterialButtonStyle(12, minimumHeightDp = 48),
    typography: TextStyle = actionTypography, onClick: () -> Unit): NativeMaterialButtonView =
    NativeMaterialButtonView(context, primary, typography, Density(context), readerFontResolver(context), style,
        onClick = onClick).apply {
        AllDocAppearance.bindButtonIconGrain(this, palette)
        bindReaderAction(palette, text = label, primary = primary)
        setOnKeyListener { _, key, event ->
            if (!isNativeClickActivationKey(key)) return@setOnKeyListener false
            when {
                event.action == KeyEvent.ACTION_UP && event.isCanceled -> { cancelInput(); true }
                // A repeat of a retired press must not arm the newly bound command.
                event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0 -> true
                else -> false
            }
        }
    }

internal fun NativeMaterialButtonView.bindReaderAction(palette: ControlPalette,
    text: String = label.getText(), enabled: Boolean = isEnabled, primary: Boolean = false,
    container: Int = if (!primary) Color.TRANSPARENT else if (enabled) palette.accent else palette.selection,
    ink: Int = if (!enabled) palette.muted else if (primary) palette.onAccent else palette.content) {
    AllDocAppearance.bindButton(this, palette, text, enabled, container, ink)
}

/** Opt-in for the document dock's four neutral commands; raw/custom action roles stay separate. */
internal fun NativeMaterialButtonView.bindNeutralReaderAction(palette: ControlPalette,
    text: String = label.getText(), enabled: Boolean = isEnabled, enabledInk: Int = palette.content) {
    AllDocAppearance.bindNeutralReaderButton(this, palette, text, enabled, Color.TRANSPARENT, enabledInk)
}

/** Keep the reader's current mode or filter state on the official merged button node. */
internal fun NativeMaterialButtonView.exposeReaderActionState() {
    accessibilityDelegate = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
            mergedRowAccessibility.onInitializeAccessibilityNodeInfo(host, info)
            AccessibilityNodeInfoCompat.wrap(info).stateDescription = ViewCompat.getStateDescription(host)
            info.isSelected = host.isSelected
        }
        override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean =
            mergedRowAccessibility.performAccessibilityAction(host, action, args)
    }
}

internal fun nativeControlButton(context: Context, label: String, icon: Int? = null,
    iconOnly: Boolean = false, action: () -> Unit): NativeMaterialButtonView = readerAction(context,
    if (iconOnly) "" else label, nativeSystemControlPalette(context),
    style = NativeMaterialButtonStyle(if (iconOnly) 0 else 12, minimumWidthDp = 48, minimumHeightDp = 48,
        iconSizeDp = 24, showLabel = !iconOnly), onClick = action).apply {
    icon?.let { setLeadingIcon(context.getDrawable(it)?.mutate()) }
    if (iconOnly) {
        contentDescription = label
        tooltipText = label
    }
}

internal fun readerSheetStyle(context: Context, palette: NativeReaderPalette): NativeActionSheetStyle {
    val shared = ReverbDesign.appearance.modals.actionSheetStyle(
        Density(context), readerFontResolver(context), palette.colorScheme)
    return shared.copy(recipe = shared.recipe.copy(actionsGapDp = 0f))
}

internal fun readerSheetClose(context: Context, palette: ControlPalette): NativeActionSheetIcon {
    val close = NativeActionDescriptionView(context, "Close").apply {
        background = AllDocAppearance.foregroundIcon(this, context.getDrawable(R.drawable.ic_reader_close)?.mutate(), palette)
    }
    return NativeActionSheetIcon(close, { cursor, node -> close.bindAccessibility(cursor) { node(close) } },
        { ink -> close.background?.setTint(ink) })
}
