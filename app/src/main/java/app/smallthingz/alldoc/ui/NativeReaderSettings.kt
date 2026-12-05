package app.smallthingz.alldoc.ui

import smallthingz.ui.scroll.NativeScrollIndicatorScrollView
import smallthingz.ui.reverb.ReverbDesign

import smallthingz.ui.alldoc.AllDocAppearance

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Space
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import app.smallthingz.alldoc.BuildConfig
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.state.AppTheme
import smallthingz.ui.components.NativeCenteredTopBarLayout
import smallthingz.ui.components.NativeDeterminateLinearProgress
import smallthingz.ui.components.NativeGroupLayout
import smallthingz.ui.components.NativeSettingsRow
import smallthingz.ui.components.NativeSettingsRowStyle
import smallthingz.ui.components.NativeSlider
import smallthingz.ui.components.NativeSurface
import smallthingz.ui.components.NativeSurfaceStyle
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextRole
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.components.NativeToggleRow
import smallthingz.ui.components.NativeMaterialSwitchView
import smallthingz.ui.components.NativeMaterialButtonStyle
import smallthingz.ui.components.NativeThemeMode
import smallthingz.ui.controls.ControlPalette
import smallthingz.ui.controls.ControlStyle
import smallthingz.ui.dsl.nativeView
import smallthingz.ui.unit.Density

/** Persistent settings controls; bind updates state without replacing focused views. */
internal class NativeReaderSettings(
    private val context: Context,
    private val model: ReaderModel,
    private val access: ReaderAccessModel?,
    private val onBack: () -> Unit,
    private val onRequestAccess: () -> Unit,
    private val onChooseStorage: () -> Unit,
    private val onClear: () -> Unit,
    private val onExamples: () -> Unit,
    private val onFonts: (() -> Unit)? = null,
) : NativeReaderRoute {
    private var active = false
    private var disposed = false
    private var syncing = false
    private var editingLimit = false
    private var boundAppearanceTarget = appearanceTarget()
    private val density = context.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density + .5f).toInt()
    private val initialReaderPalette: NativeReaderPalette = NativeReaderTheme.palette(context, model.appAppearance)
    private var palette: ControlPalette = NativeControlStyle(initialReaderPalette).palette
    private val scroll = nativeView(context, ::NativeScrollIndicatorScrollView) { isFillViewport = true }
    private val root = NativeSurface(context, NativeSurfaceStyle(palette.surface, cornerRadiusDp = 0f, noise = initialReaderPalette.paper),
        onPaintedSurfaceChanged = { scroll.bindIndicatorUnderlay((it as NativeSurface).paintedTextSurface) })
    override val view: View get() = root
    private val column = column()
    private val content = column(16).apply { setPadding(dp(16), dp(12), dp(16), dp(12)) }
    private val back = readerAction(context, "", palette, primary = true, style = NativeMaterialButtonStyle(0,
        minimumWidthDp = 48, minimumHeightDp = 48, iconSizeDp = 23, radiusDp = 15f, showLabel = false),
        onClick = { if (allowed()) onBack() }).apply {
        setLeadingIcon(icon(R.drawable.ic_reader_back))
        foreground = AllDocAppearance.foregroundIcon(this,
            ControlStyle(context, palette).shape(Color.TRANSPARENT, 15, palette.outline), palette)
        contentDescription = "Back"
        tooltipText = "Back"
    }
    private val title = text("Settings", NativeTextStyle(22f, 28f, 700)).apply {
        AllDocAppearance.enableSingleLineDisplayLabelGrain(this)
        gravity = Gravity.CENTER
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        isAccessibilityHeading = true
    }
    private val header = NativeCenteredTopBarLayout(
        context, density, back, title,
        Space(context).apply {
            minimumWidth = dp(48)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        },
        ReverbDesign.appearance.toolbars,
    )
    private val rowStyle = NativeSettingsRowStyle(horizontalPaddingDp = 14f, iconSizeDp = 22f,
        detailSizeSp = 12f, cornerRadiusDp = 16)
    private val accessRow = NativeSettingsRow(context, palette, rowStyle).apply { AllDocAppearance.enableIconGrain(this) }
    private val accessIcon = icon(R.drawable.ic_reader_storage)
    private var accessDetail: String? = null
    private val accessSurface = settingsGroup()
    private val appTheme = AllDocAppearance.createThemeSelector(
        context, themeChoicePalette(initialReaderPalette), themeMode(model.appTheme), Density(context), readerFontResolver(context),
        inputAllowed = { allowed() && !syncing }, onSelectionRequest = { selected ->
            if (!allowed() || syncing) false else {
                model.updateAppTheme(when (selected) {
                    NativeThemeMode.SYSTEM -> AppTheme.SYSTEM
                    NativeThemeMode.LIGHT -> AppTheme.LIGHT
                    NativeThemeMode.DARK -> AppTheme.DARK
                })
                true
            }
        })
    private val appModifiers = settingsGroup()
    private val modifierTexts = ArrayList<NativeText>(4)
    private val appPaperRow = toggleRow("Paper", "Texture the app background", "App paper") { checked ->
        if (!syncing && allowed()) model.updateAppAppearance(model.appAppearance.copy(paper = checked))
    }
    private val appTintRow = toggleRow("Tint", "Colour the interface", "App tint") { checked ->
        if (!syncing && allowed()) model.updateAppAppearance(model.appAppearance.copy(tint = checked))
    }
    private val appearanceHeading = section("Document defaults")
    private val documentAppearance = NativeDocumentAppearanceControls(context, initialReaderPalette,
        currentAppearance = { model.appearanceForControls },
        inputAllowed = { !syncing && appearanceInputAllowed() },
        paperAvailability = { model.documentPaperAvailability },
        onAppearanceChanged = { model.setAppearance(it) })
    private val storageHeading = section("Storage")
    private val storageSurface = settingsGroup()
    private val locationContent = column()
    private val limitContent = column().apply { setPadding(dp(14), dp(10), dp(14), dp(10)) }
    private val limitLabel = text("Storage limit", NativeTextStyle(16f, 24f))
    private val limitValue = text("", NativeTextStyle(14f, 20f, 600), NativeTextRole.ACCENT)
    private val limit = NativeSlider(context, palette, nativeReaderSliderStyle(initialReaderPalette, steps = 20)).apply {
        max = copyLimitOptions.lastIndex
        minimumHeight = dp(48)
        contentDescription = "Storage limit"
    }
    private val limitOff = text("Off", NativeTextStyle(11f, 16f, 500), NativeTextRole.MUTED)
    private val limitUnlimited = text("Unlimited", NativeTextStyle(11f, 16f, 500), NativeTextRole.MUTED)
    private val location = NativeSettingsRow(context, palette, rowStyle).apply {
        AllDocAppearance.enableIconGrain(this)
        detailView.maxLines = 2
        detailView.ellipsize = TextUtils.TruncateAt.END
    }
    private val locationIcon = icon(R.drawable.ic_reader_folder_open)
    private var locationDetail: String? = null
    private val locationArrow = nativeView(context, ::ImageView) {
        setImageDrawable(AllDocAppearance.foregroundIcon(this, icon(R.drawable.ic_reader_chevron_right), palette))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val defaultLocation = button("Use default") {
        if (storageAllowed()) model.updateCopySettings(model.copySettings.copy(treeUri = null))
    }.apply { contentDescription = "Use default location" }
    private val usageContent = column(8).apply { setPadding(dp(14), dp(10), dp(14), dp(10)) }
    private val usage = text("", NativeTextStyle(12f, 17f), NativeTextRole.MUTED)
    private val usageProgress = NativeDeterminateLinearProgress(context, palette.accent,
        initialReaderPalette.secondaryContainer, density).apply {
            id = View.generateViewId()
            AllDocAppearance.bindProgress(this, palette)
        }
    private val busy = readerCircularProgress(context, palette.accent, readerProgressScope(root)).apply {
        AllDocAppearance.bindProgress(this, palette)
        contentDescription = "Updating storage"
        setPresentationActive(false)
    }
    private val clear = button("Clear") { if (storageAllowed() && model.copyUsageCount > 0) onClear() }
        .apply { contentDescription = "Clear copies" }
    private val explanation = text("", NativeTextStyle(12f, 17f), NativeTextRole.MUTED)
    private val warning = text("", NativeTextStyle(12f, 17f))
    private val examples = if (BuildConfig.DEBUG) NativeSettingsRow(context, palette, rowStyle) else null
    private val examplesSurface = examples?.let { settingsGroup() }
    private val fontsRow = onFonts?.let {
        NativeSettingsRow(context, palette, rowStyle).apply { AllDocAppearance.enableIconGrain(this) }
    }
    private val fontsSurface = fontsRow?.let { settingsGroup() }
    private val fontsArrow = fontsRow?.let { ImageView(context).apply {
        setImageDrawable(AllDocAppearance.foregroundIcon(this, icon(R.drawable.ic_reader_chevron_right), palette))
        imageTintList = ColorStateList.valueOf(palette.muted)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    } }
    init {
        column.addView(header, matchWidth())
        scroll.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        column.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        accessSurface.addRow(accessRow, groupRow())
        content.addView(accessSurface, matchWidth())
        content.addView(appTheme, matchWidth())
        appModifiers.addRow(appPaperRow, groupRow())
        appModifiers.addRow(appTintRow, groupRow(divider = true))
        content.addView(appModifiers, matchWidth())
        content.addView(appearanceHeading, matchWidth())
        content.addView(documentAppearance.view, matchWidth())
        fontsRow?.let { row ->
            row.bind(context.getString(R.string.document_fonts), "Manage imported and downloaded fonts", icon = icon(R.drawable.ic_reader_text_fields),
                onClick = { if (allowed()) onFonts?.invoke() })
            row.setAccessory(fontsArrow, FrameLayout.LayoutParams(dp(20), dp(20)))
            val group = requireNotNull(fontsSurface)
            group.addRow(row, groupRow())
            content.addView(group, matchWidth())
        }
        content.addView(storageHeading, matchWidth())
        content.addView(storageSurface, matchWidth())
        val limitHeader = nativeView(context, ::LinearLayout) { gravity = Gravity.CENTER_VERTICAL }
        limitHeader.addView(limitLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        limitHeader.addView(limitValue)
        limitContent.addView(limitHeader, matchWidth())
        limitContent.addView(limit, matchWidth())
        val limits = nativeView(context, ::LinearLayout) { gravity = Gravity.CENTER_VERTICAL }
        limits.addView(limitOff, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        limits.addView(limitUnlimited)
        limitContent.addView(limits, matchWidth())
        storageSurface.addRow(limitContent, groupRow())
        location.setAccessory(locationArrow, FrameLayout.LayoutParams(dp(20), dp(20)))
        locationContent.addView(location, matchWidth())
        locationContent.addView(defaultLocation, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(44)
        })
        storageSurface.addRow(locationContent, groupRow(divider = true))
        storageSurface.addRow(usageContent, groupRow(divider = true))
        val usageRow = nativeView(context, ::LinearLayout) { gravity = Gravity.CENTER_VERTICAL }
        usageRow.addView(busy, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(8) })
        usageRow.addView(usage, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        usageRow.addView(clear)
        usageContent.addView(usageRow, matchWidth())
        usageContent.addView(usageProgress, matchWidth(dp(3)))
        usageContent.addView(explanation, matchWidth())
        usageContent.addView(warning, matchWidth())
        examples?.let { row ->
            row.bind("Examples", "Explore supported document formats", onClick = { if (allowed()) onExamples() })
            val group = requireNotNull(examplesSurface)
            group.addRow(row, groupRow())
            content.addView(group, matchWidth())
        }
        limit.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(seekBar: SeekBar) { editingLimit = true }
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    limitValue.text = copyLimitLabel(copyLimitOptions[progress])
                    ViewCompat.setStateDescription(seekBar, copyLimitLabel(copyLimitOptions[progress]))
                }
            }
            override fun onStopTrackingTouch(seekBar: SeekBar) {
                editingLimit = false
            }
        })
        limit.onInteractionFinished = { _, cancelled ->
            editingLimit = false
            if (cancelled) {
                limit.progress = copyLimitIndex(model.copySettings)
                bindLimitValue()
            }
        }
        limit.onValueCommitted = { value ->
            if (storageAllowed()) model.updateCopySettings(copyLimitSelection(model.copySettings, value))
        }
    }

    private fun allowed() = active && !disposed
    private fun storageAllowed() = allowed() && model.compoundSettingsReady && !model.storageBusy
    private fun appearanceAllowed() = allowed() && !model.loading &&
        (model.compoundSettingsReady || model.readerVisible && model.documentHash != null)
    private fun appearanceTarget(): Long? = if (model.readerVisible && model.documentHash != null) model.documentId else null
    private fun appearanceInputAllowed() = appearanceAllowed() && boundAppearanceTarget == appearanceTarget()
    private fun bindLimitValue() {
        val draft = editingLimit || limit.isUserInteractionActive
        val bytes = if (draft) copyLimitOptions[limit.progress] else if (model.copySettings.enabled) model.copySettings.maxBytes else 0L
        val text = copyLimitLabel(bytes)
        limitValue.text = text
        ViewCompat.setStateDescription(limit, text)
    }
    fun bindVisibility(visible: Boolean, active: Boolean) {
        if (!visible) {
            root.visibility = View.GONE
            if (this.active) bind(false)
            return
        }
        // Shared controls settle their current colors while hidden on reentry.
        bind(active)
        root.visibility = View.VISIBLE
    }

    override fun bind(active: Boolean) {
        this.active = active && !disposed
        if (!this.active) {
            limit.cancelUserInteraction()
            documentAppearance.cancelInput()
            scroll.fling(0)
            editingLimit = false
        }
        val appearance = model.appearanceForControls
        val appearanceTarget = appearanceTarget()
        if (boundAppearanceTarget != appearanceTarget) {
            documentAppearance.cancelInput()
            boundAppearanceTarget = appearanceTarget
        }
        syncing = true
        val readerPalette = NativeReaderTheme.palette(context, model.appAppearance)
        applyPalette(NativeControlStyle(readerPalette).palette, readerPalette.field, readerPalette.paper)
        limit.applyStyle(nativeReaderSliderStyle(readerPalette, steps = 20))
        scroll.isEnabled = allowed()
        back.bindReaderAction(palette, enabled = allowed(), primary = true, container = palette.selection,
            ink = if (allowed()) palette.accent else palette.muted)
        AllDocAppearance.bindThemeSelectorEnabled(appTheme, allowed())
        appTheme.descendantFocusability = if (allowed()) ViewGroup.FOCUS_BEFORE_DESCENDANTS else ViewGroup.FOCUS_BLOCK_DESCENDANTS
        appTheme.bind(themeMode(model.appTheme), themeChoicePalette(readerPalette), Density(context), readerFontResolver(context))
        val switchColors = readerSwitchPalette(palette)
        val modifierEnabled = allowed()
        fun bindAppModifier(row: NativeToggleRow, checked: Boolean) {
            // These OFF tracks share their group's fill, so their enabled boundary uses the switch palette.
            if (modifierEnabled) row.bindSurfacePresetWithPaletteOutline(palette)
            else AllDocAppearance.bindToggleRow(row, palette)
            row.bindToggle(checked, modifierEnabled, density, palette.content, switchColors)
        }
        bindAppModifier(appPaperRow, model.appAppearance.paper)
        bindAppModifier(appTintRow, model.appAppearance.tint)
        documentAppearance.bind(appearance, readerPalette, appearanceAllowed())
        appearanceHeading.text = if (model.readerVisible && model.documentHash != null) "This document" else "Document defaults"
        accessSurface.visibility = if (access != null && !access.granted) View.VISIBLE else View.GONE
        accessRow.isEnabled = allowed() && access?.ready == true && !access.requesting
        val accessMessage = access?.message ?: if (access?.requesting == true) "Opening settings…"
            else if (access?.ready != true) "Checking access…" else "Find documents across this device"
        if (accessDetail != accessMessage) {
            accessDetail = accessMessage
            accessRow.bind("Device access", accessMessage, icon = accessIcon, onClick = {
                if (allowed() && access?.ready == true && !access.requesting && !access.granted) onRequestAccess()
            })
        }
        if (!storageAllowed()) limit.cancelUserInteraction()
        limit.isEnabled = storageAllowed()
        if (!editingLimit && !limit.isUserInteractionActive) limit.progress = copyLimitIndex(model.copySettings)
        bindLimitValue()
        if (locationDetail != model.storageLabel) {
            locationDetail = model.storageLabel
            location.bind("Location", model.storageLabel, icon = locationIcon,
                onClick = { if (storageAllowed()) onChooseStorage() })
        }
        location.isEnabled = storageAllowed()
        defaultLocation.visibility = if (model.copySettings.treeUri != null) View.VISIBLE else View.GONE
        defaultLocation.bindReaderAction(palette, enabled = storageAllowed())
        val usageCurrent = model.copyUsageState == ReaderModel.CopyUsageState.CURRENT && !model.storageBusy
        usage.text = if (model.copyUsageState == ReaderModel.CopyUsageState.UNKNOWN) {
            if (model.storageBusy) "Checking storage…" else "Storage usage unavailable"
        } else {
            val measured = "${readerBytes(model.copyUsageBytes)} · ${model.copyUsageCount} ${if (model.copyUsageCount == 1) "copy" else "copies"}"
            if (usageCurrent) measured else "Last checked: $measured"
        }
        busy.visibility = if (model.storageBusy) View.VISIBLE else View.GONE
        busy.setPresentationActive(this.active && model.storageBusy)
        val limited = usageCurrent && model.copySettings.enabled && model.copySettings.maxBytes in 1 until Long.MAX_VALUE
        usageProgress.visibility = if (limited) View.VISIBLE else View.GONE
        usage.labelFor = if (limited) usageProgress.id else View.NO_ID
        usage.contentDescription = if (limited) "Copy storage used, ${usage.text}" else null
        if (limited) {
            val fraction = (model.copyUsageBytes.toDouble() / model.copySettings.maxBytes * 1000).toInt().coerceIn(0, 1000) / 1000f
            // A storage reading is an authoritative snapshot, not an ongoing operation.
            usageProgress.bind(fraction, palette.accent, readerPalette.secondaryContainer, density, operationId = 0L, terminal = true)
        }
        clear.bindReaderAction(palette, enabled = storageAllowed() && model.copyUsageCount > 0)
        explanation.text = when {
            !model.copySettings.enabled || model.copySettings.maxBytes == 0L -> "New temporary files aren't kept. Existing copies stay until cleared."
            model.copySettings.maxBytes == Long.MAX_VALUE -> "No storage limit. Clear copies to free space."
            else -> "Older copies are removed at the limit."
        }
        warning.accessibilityLiveRegion = if (this.active) View.ACCESSIBILITY_LIVE_REGION_POLITE
            else View.ACCESSIBILITY_LIVE_REGION_NONE
        val storageWarning = model.storageWarning.orEmpty()
        if (warning.text.toString() != storageWarning) warning.text = storageWarning
        warning.visibility = if (model.storageWarning == null) View.GONE else View.VISIBLE
        examples?.isEnabled = allowed()
        fontsRow?.isEnabled = allowed()
        syncing = false
    }
    internal fun captureFontsFocusReturn(): (() -> Unit)? {
        val row = fontsRow ?: return null
        if (disposed || !root.isAttachedToWindow || !row.isAttachedToWindow) return null
        val token = row.windowToken ?: return null
        val windowRoot = root.rootView
        return {
            if (allowed() && root.isAttachedToWindow && row.isAttachedToWindow &&
                root.rootView === windowRoot && row.windowToken == token && root.hasWindowFocus() &&
                !root.isInTouchMode && row.isShown && row.isEnabled && row.isFocusable) {
                row.requestFocus()
            }
        }
    }
    override fun saveState(out: Bundle) { out.putInt("settingsScroll", scroll.scrollY) }
    override fun restoreState(saved: Bundle) { scroll.post { if (!disposed) scroll.scrollTo(0, saved.getInt("settingsScroll")) } }
    override fun canPredictBack() = true
    override fun dispose() {
        disposed = true
        active = false
        warning.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
        busy.setPresentationActive(false)
        appTheme.close()
        documentAppearance.close()
        back.close(); defaultLocation.close(); clear.close()
        appPaperRow.close(); appTintRow.close()
        limit.cancelUserInteraction()
        editingLimit = false
    }

    private fun applyPalette(value: ControlPalette, field: Int, paper: Boolean) {
        if (palette.outline != value.outline)
            back.foreground = AllDocAppearance.foregroundIcon(back,
                ControlStyle(context, value).shape(Color.TRANSPARENT, 15, value.outline), value)
        AllDocAppearance.bindForegroundIcon(back.foreground, value)
        palette = value
        scroll.bindIndicator(value, ReverbDesign.appearance.scrollIndicator)
        root.applyStyle(NativeSurfaceStyle(value.surface, cornerRadiusDp = 0f, noise = paper))
        scroll.bindIndicatorUnderlay(root.paintedTextSurface)
        listOf(accessSurface, appModifiers, storageSurface).forEach { AllDocAppearance.bindGroup(it, field, value.outline, value) }
        examplesSurface?.let { AllDocAppearance.bindGroup(it, field, value.outline, value) }
        fontsSurface?.let { AllDocAppearance.bindGroup(it, field, value.outline, value) }
        accessRow.applyPalette(value)
        examples?.applyPalette(value)
        fontsRow?.applyPalette(value)
        fontsArrow?.let {
            AllDocAppearance.bindForegroundIcon(it.drawable, value)
            it.imageTintList = ColorStateList.valueOf(value.muted)
        }
        location.applyPalette(value)
        modifierTexts.forEach { it.applyPalette(value) }
        listOf(title, appearanceHeading, storageHeading, limitLabel,
            limitValue, limitOff, limitUnlimited, usage, explanation, warning).forEach { it.applyPalette(value) }
        AllDocAppearance.bindForegroundIcon(locationArrow.drawable, value)
        locationArrow.imageTintList = ColorStateList.valueOf(value.muted)
        limit.applyPalette(value)
        AllDocAppearance.bindProgress(usageProgress, value)
        AllDocAppearance.bindProgress(busy, value)
        busy.setColor(value.accent)
    }

    private fun toggleRow(label: String, detail: String, scopedLabel: String, onChanged: (Boolean) -> Unit): NativeToggleRow {
        val title = text(label, NativeTextStyle(16f, weight = 500)).apply { contentDescription = scopedLabel }
        val description = text(detail, NativeTextStyle(12f), NativeTextRole.MUTED)
        modifierTexts += title
        modifierTexts += description
        return NativeToggleRow(context, title, description, NativeMaterialSwitchView(context, readerSwitchPalette(palette)),
            onChanged = onChanged).apply { AllDocAppearance.bindToggleRow(this, palette) }
    }
    private fun settingsGroup() = NativeGroupLayout(context, cornerRadiusDp = 20f).apply {
        AllDocAppearance.bindGroup(this, initialReaderPalette.field, palette.outline, palette)
    }
    private fun groupRow(divider: Boolean = false) = NativeGroupLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { dividerTop = divider }
    private fun themeChoicePalette(readerPalette: NativeReaderPalette): ControlPalette {
        val choices = choicePalette()
        // The shared capsule draws focus with accent independently of the selected fill.
        val focus = if (readerPalette.dark) ColorUtils.blendARGB(readerPalette.inversePrimary, choices.selection, .1f)
            else Color.BLACK
        return choices.copy(accent = focus)
    }
    private fun choicePalette() = palette.copy(selection = palette.accent)
    private fun icon(resource: Int) = requireNotNull(context.getDrawable(resource)).mutate()
    private fun text(value: String, style: NativeTextStyle, role: NativeTextRole = NativeTextRole.CONTENT) =
        NativeText(context, palette, style, role).apply { text = value }
    private fun section(value: String) = text(value, NativeTextStyle(19f, 26f, 500)).apply { isAccessibilityHeading = true }
    private fun button(value: String, action: () -> Unit) =
        readerAction(context, value, palette) { if (allowed()) action() }
    private fun themeMode(theme: AppTheme) = when (theme) {
        AppTheme.SYSTEM -> NativeThemeMode.SYSTEM
        AppTheme.LIGHT -> NativeThemeMode.LIGHT
        AppTheme.DARK -> NativeThemeMode.DARK
    }
    private fun column(gap: Int = 0, create: (Context) -> LinearLayout = ::LinearLayout) = nativeView(context, create) {
        orientation = LinearLayout.VERTICAL
        if (gap > 0) {
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
            dividerDrawable = GradientDrawable().apply { setColor(Color.TRANSPARENT); setSize(0, dp(gap)) }
        }
    }
    private fun matchWidth(height: Int = ViewGroup.LayoutParams.WRAP_CONTENT) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height)
}
