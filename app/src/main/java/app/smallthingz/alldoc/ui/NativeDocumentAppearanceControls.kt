package app.smallthingz.alldoc.ui

import android.content.Context
import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ReadingModeSamples
import app.smallthingz.alldoc.theme.ThemeSettings
import java.text.NumberFormat
import java.util.Locale
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.components.NativeColorScheme
import smallthingz.ui.components.NativeGroupLayout
import smallthingz.ui.components.NativeMaterialSwitchPalette
import smallthingz.ui.components.NativeMaterialSwitchView
import smallthingz.ui.components.NativeSlider
import smallthingz.ui.components.NativeSliderValueMode
import smallthingz.ui.components.NativeSwatchChoice
import smallthingz.ui.components.NativeSwatchGrid
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextRole
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.components.NativeToggleRow
import smallthingz.ui.controls.ControlPalette

internal enum class DocumentPaperAvailability(val description: String, val canSetPaper: Boolean, val hasRoughness: Boolean) {
    TEXTURED("Texture and softer page background", canSetPaper = true, hasRoughness = true),
    SOLID("Softer page background", canSetPaper = true, hasRoughness = false),
    PDF_PENDING("Available on supported PDF pages", canSetPaper = false, hasRoughness = false),
    PDF_AUTHORED("This PDF page keeps its original appearance", canSetPaper = false, hasRoughness = false),
}

/** The document theme, paper and tint controls shared by Settings and the reader. */
internal class NativeDocumentAppearanceControls(
    context: Context,
    initialPalette: NativeReaderPalette,
    private val currentAppearance: () -> ThemeSettings,
    private val inputAllowed: () -> Boolean,
    private val paperAvailability: () -> DocumentPaperAvailability = { DocumentPaperAvailability.TEXTURED },
    private val onAppearanceChanged: (ThemeSettings) -> Unit,
) : AutoCloseable {
    val view = NativeGroupLayout(context, cornerRadiusDp = 20f)
    private val density get() = view.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density + .5f).toInt()
    private val palette = NativeControlStyle(initialPalette).palette
    private val modes = listOf(ReadingMode.SYSTEM to "System", ReadingMode.ADAPTIVE_LIGHT to "Light",
        ReadingMode.ADAPTIVE to "Dark", ReadingMode.ORIGINAL to "Original",
        ReadingMode.HIGH_CONTRAST to "Contrast", ReadingMode.INVERT to "Invert")
    private var enabled = false
    private var closed = false
    private val choices = NativeSwatchGrid(context, palette, swatchSizeDp = 48f, gapDp = 8f,
        maxColumns = 6, fillEqualCells = true).apply {
        activateOnFocusNavigation = false
        AllDocAppearance.enableSwatchCheckGrain(this)
    }
    private val swatches = object : LinearLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            choices.balanceRowsWithin((MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight)
                .takeIf { MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED })
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        addView(choices, MATCH_PARENT, WRAP_CONTENT)
    }
    private val modifierTexts = ArrayList<NativeText>(4)
    private val paperDescription = modifierDescription("Texture and softer page background")
    private val paperRow = modifierRow("Paper", paperDescription, "Document paper",
        initialPalette.colorScheme) { checked ->
        if (paperAvailability().canSetPaper) changeModifier { it.copy(paper = checked) }
    }
    private val tintRow = modifierRow("Tint", modifierDescription("Colour the reading surface"), "Document tint",
        initialPalette.colorScheme) { checked ->
        changeModifier { it.copy(tint = checked) }
    }
    private val roughnessLabel = NativeText(context, palette, NativeTextStyle(14f, 20f, 600))
    private val roughness = NativeSlider(context, palette, nativeReaderSliderStyle(initialPalette),
        NativeSliderValueMode.CONTINUOUS).apply {
        max = 100
        minimumHeight = dp(48)
        contentDescription = context.getString(R.string.paper_roughness_title)
    }
    private val paperContent = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), 0, dp(14), dp(12))
        addView(roughnessLabel, MATCH_PARENT, WRAP_CONTENT)
        addView(roughness, MATCH_PARENT, WRAP_CONTENT)
    }

    init {
        AllDocAppearance.bindGroup(view, initialPalette.field, palette.outline, palette)
        view.addRow(swatches, rowLayout())
        view.addRow(paperRow, rowLayout(divided = true))
        view.addRow(paperContent, rowLayout())
        view.addRow(tintRow, rowLayout(divided = true))
        // The bound model snapshot owns the checked state across route changes.
        choices.onSelectionRequest = selection@{ id ->
            if (!canChange()) return@selection false
            val mode = modes.firstOrNull { it.first.name == id }?.first ?: return@selection false
            val appearance = currentAppearance()
            if (mode != appearance.mode) onAppearanceChanged(appearance.copy(mode = mode))
            true
        }
        roughness.onContinuousValueRequest = { canChangePaperRoughness() }
        roughness.onContinuousValueChanged = ::describeRoughness
        roughness.onContinuousInteractionFinished = { _, cancelled -> if (cancelled) bindRoughness(currentAppearance()) }
        roughness.onContinuousValueCommitted = { value ->
            val appearance = currentAppearance()
            val committed = value.toInt()
            if (canChangePaperRoughness() && committed != appearance.paperRoughness) {
                onAppearanceChanged(appearance.copy(paperRoughness = committed))
            }
        }
    }

    fun bind(appearance: ThemeSettings, readerPalette: NativeReaderPalette, enabled: Boolean) {
        if (closed) return
        this.enabled = enabled
        val colors = NativeControlStyle(readerPalette).palette
        AllDocAppearance.bindGroup(view, readerPalette.field, colors.outline, colors)
        choices.applyPalette(colors)
        choices.isEnabled = enabled
        val dark = view.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        choices.bindSwatches(modes.map { (mode, label) ->
            val sample = ReadingModeSamples.colors(mode, dark, appearance.paper, appearance.tint)
            NativeSwatchChoice(mode.name, label, sample.background, sample.body, enabled)
        }, appearance.mode.name)

        val modifierEnabled = enabled && appearance.allowsModifiers
        val modifierVisibility = if (appearance.allowsModifiers) View.VISIBLE else View.GONE
        val paper = paperAvailability()
        paperRow.bindToggle(appearance.paper, modifierEnabled && paper.canSetPaper, readerPalette.colorScheme)
        tintRow.bindToggle(appearance.tint, modifierEnabled, readerPalette.colorScheme)
        paperRow.visibility = modifierVisibility
        tintRow.visibility = modifierVisibility
        modifierTexts.forEach { it.applyPalette(colors) }

        val description = paper.description
        if (paperDescription.text.toString() != description) {
            paperDescription.text = description
            paperRow.contentDescription = "Document paper\n$description"
        }
        val showRoughness = paper.hasRoughness && appearance.paper && appearance.allowsModifiers
        if (!showRoughness && roughness.isUserInteractionActive) roughness.cancelUserInteraction()
        roughness.isEnabled = showRoughness && enabled
        paperContent.visibility = if (showRoughness) View.VISIBLE else View.GONE
        roughness.applyStyle(nativeReaderSliderStyle(readerPalette))
        roughness.applyPalette(colors)
        roughnessLabel.applyPalette(colors)
        if (!roughness.isUserInteractionActive) bindRoughness(appearance)
    }

    fun cancelInput() {
        roughness.cancelUserInteraction()
        paperRow.cancelPendingInputEvents()
        tintRow.cancelPendingInputEvents()
        choices.cancelPendingInputEvents()
        for (index in 0 until choices.childCount) choices.getChildAt(index).isPressed = false
    }

    override fun close() {
        if (closed) return
        closed = true
        cancelInput()
        choices.close()
        paperRow.close()
        tintRow.close()
    }

    private fun canChange() = !closed && enabled && inputAllowed()
    private fun canChangePaperRoughness() =
        canChange() && paperAvailability().hasRoughness && currentAppearance().let { it.paper && it.allowsModifiers }

    private fun changeModifier(change: (ThemeSettings) -> ThemeSettings) {
        if (!canChange()) return
        val appearance = currentAppearance()
        if (appearance.allowsModifiers) onAppearanceChanged(change(appearance))
    }

    private fun bindRoughness(appearance: ThemeSettings) {
        val value = appearance.paperRoughness.coerceIn(0, 100).toFloat()
        if (roughness.continuousValue != value) roughness.bindContinuousValue(value)
        describeRoughness(roughness.continuousValue)
    }

    private var roughnessFormat: Pair<Locale, NumberFormat>? = null

    private fun describeRoughness(value: Float) {
        val locale = view.resources.configuration.locales[0]
        val cached = roughnessFormat
        val percent = if (cached != null && cached.first == locale) cached.second
            else NumberFormat.getPercentInstance(locale).apply { maximumFractionDigits = 0 }
                .also { roughnessFormat = locale to it }
        val amount = percent.format(value.toInt() / 100.0)
        roughnessLabel.text = view.context.getString(R.string.paper_roughness_value, amount)
        ViewCompat.setStateDescription(roughness, amount)
    }

    private fun modifierDescription(detail: String) =
        NativeText(view.context, palette, NativeTextStyle(12f), NativeTextRole.MUTED).apply { text = detail }

    private fun modifierRow(label: String, description: NativeText, scopedLabel: String, scheme: NativeColorScheme,
        onChanged: (Boolean) -> Unit): NativeToggleRow {
        val context = view.context
        val title = NativeText(context, palette, NativeTextStyle(16f, weight = 500)).apply {
            text = label
            contentDescription = scopedLabel
        }
        modifierTexts += title
        modifierTexts += description
        return NativeToggleRow(context, title, description, NativeMaterialSwitchView(context, scheme.switchPalette),
            onChanged = onChanged).apply {
            AllDocAppearance.bindToggleRow(this, palette)
            contentDescription = "$scopedLabel\n${description.text}"
        }
    }

    private fun rowLayout(divided: Boolean = false) = NativeGroupLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        dividerTop = divided
    }
}

internal fun readerSwitchPalette(palette: ControlPalette) = NativeMaterialSwitchPalette(
    surface = palette.surface, onSurface = palette.content, primary = palette.accent,
    onPrimary = palette.onAccent, outline = palette.muted, surfaceContainerHighest = palette.raised,
)
