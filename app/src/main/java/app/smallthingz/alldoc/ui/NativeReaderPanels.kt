package app.smallthingz.alldoc.ui

import smallthingz.ui.scroll.NativeScrollIndicatorScrollView
import android.widget.ScrollView

import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.alldoc.AllDocSelectableLabels
import smallthingz.ui.reverb.ReverbDesign
import smallthingz.ui.reverb.ReverbApplicationWidgets
import smallthingz.ui.unit.Density

import android.app.Activity
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityEvent
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import app.smallthingz.alldoc.BuildConfig
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.state.TextPosition
import app.smallthingz.alldoc.state.ViewportState
import smallthingz.ui.components.*
import smallthingz.ui.controls.ControlPalette
import smallthingz.ui.dsl.nativeView
import smallthingz.ui.text.TextStyle
import smallthingz.ui.text.font.FontWeight
import smallthingz.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt

/** Document actions presented in a retained, model-bound dialog. */
internal class NativeReaderPanels(
    private val context: Context,
    private val model: ReaderModel,
    private val identity: Long,
    private val onDismiss: (String) -> Unit,
    private val onCloseSearch: () -> Unit,
    private val onExport: (ReaderModel.ExportKind) -> Unit,
    private val onPrint: () -> Unit,
) {
    private val modals = ReverbDesign.appearance.modals
    private var dialog: ReaderPanelDialog? = null
    private var dialogMotion: NativeReaderMotion? = null
    private var dialogEntry: DialogRevealEntry? = null
    private var panel: String? = null
    private var active = true
    private var signature: Any? = null
    private var scrollView: ScrollView? = null
    private var generation = 0L
    private var immersive = false
    private var opener: View? = null
    private var repositoryError: String? = null
    private val paletteBindings = mutableListOf<(ControlPalette) -> Unit>()
    internal val currentDialog: ReaderPanelDialog? get() = dialog

    private fun owns(token: Long) = token == generation && active && panel != null && model.documentId == identity

    fun show(name: String) {
        dispose()
        opener = activity()?.currentFocus
        panel = name
        bind(true)
    }

    fun bind(active: Boolean) {
        this.active = active
        val name = panel ?: return
        val documentAppearance = model.readerVisible && model.documentHash != null
        val nextSignature = when (name) {
            "contents" -> listOf(model.contentsLoading, model.contentsError, model.outline, active)
            "export" -> listOf(model.info?.textAvailable, model.canExport, model.sheetMode, active)
            "details" -> listOf(model.info, model.sizeBytes, model.source, active)
            // The retained appearance controls read current settings in bindPalette.
            "appearance" -> listOf(model.loading, model.info, model.readerVisible, documentAppearance,
                model.textMode, model.sheetMode, model.canHideMargins, model.hideMargins, model.textPosition.zoom, active)
            "about" -> listOf(name, active)
            else -> return
        }
        if (dialog != null && signature == nextSignature) {
            applyPalette()
            return
        }
        signature = nextSignature
        val token = ++generation
        val previous = dialog
        val previousScroll = scrollView?.scrollY ?: 0
        val previousFocusedView = previous?.window?.decorView?.findFocus()
        val previousFocus = previousFocusedView?.let { it.contentDescription ?: (it as? TextView)?.text }?.toString()
        paletteBindings.clear()
        val initialPalette = readerPalette()
        val widgets = ReverbApplicationWidgets(context, ReverbDesign.windowTheme(
            Density(context), readerFontResolver(context), initialPalette.colorScheme))
        val body = nativeView(context, ::LinearLayout) {
            orientation = LinearLayout.VERTICAL
        }
        var appearanceControls: NativeDocumentAppearanceControls? = null
        val title = when (name) {
            "contents" -> "Contents"
            "export" -> "Export"
            "details" -> "File info"
            "appearance" -> context.getString(if (documentAppearance) R.string.appearance_document else R.string.appearance_defaults)
            else -> "AllDoc"
        }
        when (name) {
            "appearance" -> {
                val settings = model.appearanceForControls
                val enabled = active && !model.loading
                val readerPalette = NativeReaderTheme.palette(context, model.appAppearance)
                appearanceControls = NativeDocumentAppearanceControls(context, readerPalette,
                    currentAppearance = { model.appearanceForControls },
                    inputAllowed = { owns(token) && !model.loading },
                    paperAvailability = { model.documentPaperAvailability },
                    onAppearanceChanged = { model.setAppearance(it, identity) }).also { controls ->
                        controls.bind(settings, readerPalette, enabled)
                        body.addSpaced(controls.view)
                    }
                if (model.readerVisible && model.info != null && (model.textMode || model.info?.continuous == true)) {
                    val zoom = model.textPosition.zoom
                    body.addSpaced(text("Text size ${(zoom * 100).roundToInt()}%", NativeTextStyle(14f, 20f, weight = 600))
                        .apply { isAccessibilityHeading = true })
                    fun changeTextSize(change: (Float) -> Float) {
                        if (!owns(token) || model.loading || !model.readerVisible || model.info == null ||
                            !(model.textMode || model.info?.continuous == true)) return
                        val current = model.textPosition
                        val next = change(current.zoom).coerceIn(TextPosition.MIN_ZOOM, TextPosition.MAX_ZOOM)
                        if (next == current.zoom) return
                        model.updateTextPosition(current.copy(zoom = next), identity)
                        model.flushDocumentState()
                    }
                    val textSizeActions = NativeChoiceFlow(context).apply {
                        addView(action("Smaller", enabled && zoom > TextPosition.MIN_ZOOM, tonal = false) {
                            changeTextSize { it / 1.25f }
                        }.apply { contentDescription = "Smaller text" })
                        addView(action("Reset", enabled && zoom != 1f, tonal = false) {
                            changeTextSize { 1f }
                        }.apply { contentDescription = "Reset text size" })
                        addView(action("Larger", enabled && zoom < TextPosition.MAX_ZOOM, tonal = false) {
                            changeTextSize { it * 1.25f }
                        }.apply { contentDescription = "Larger text" })
                    }
                    body.addSpaced(textSizeActions, gap = 0)
                }
                if (model.readerVisible && model.info != null && !model.textMode && model.info?.continuous != true) {
                    body.addSpaced(divider(), height = dp(1), gap = 12)
                    val tools = NativeChoiceFlow(context)
                    if (!model.sheetMode) tools.addView(action("Rotate", enabled, R.drawable.ic_reader_rotate_right, tonal = false) {
                        model.updateViewport(model.viewport.copy(rotation = (model.viewport.rotation + 1) % 4), identity)
                        model.flushDocumentState()
                    }.apply { contentDescription = "Rotate page"; tooltipText = contentDescription })
                    tools.addView(action("Reset view", enabled, R.drawable.ic_reader_fit_screen, tonal = false) {
                        if (model.sheetMode) model.updateSheetPosition(model.sheetPosition.copy(x = 0.0, y = 0.0, zoom = 1f), identity)
                        else model.updateViewport(ViewportState(), identity)
                        model.flushDocumentState()
                    }.apply {
                        contentDescription = if (model.sheetMode) "Reset view, sheet position and zoom" else "Reset view, zoom and rotation"
                        tooltipText = if (model.sheetMode) "Reset sheet view" else "Reset zoom and rotation"
                    })
                    if (model.canHideMargins && !model.sheetMode) tools.addView(NativeChip(context, colors(),
                        NativeChoiceStyle(radiusDp = 8f, textSizeSp = 14f, iconSizeDp = 18f)).apply {
                        bind("Trim margins", model.hideMargins, enabled)
                        contentDescription = if (model.hideMargins) "Show margins" else "Hide margins"
                        AllDocAppearance.enableIconGrain(this)
                        setIcons(context.getDrawable(R.drawable.ic_reader_crop)?.mutate())
                        onCheckedChange = { checked -> if (owns(token) && !model.loading) model.setHideMargins(checked, identity) }
                        paletteBindings.add(::applyPalette)
                    })
                    body.addSpaced(tools, gap = 4)
                }
            }
            "contents" -> when {
                model.contentsLoading -> body.addSpaced(readerCircularProgress(context, colors().accent,
                    requireNotNull(activity() as? LifecycleOwner).lifecycleScope).apply {
                    AllDocAppearance.bindProgress(this, colors())
                    contentDescription = "Loading contents"
                    setPresentationActive(active)
                    paletteBindings.add { AllDocAppearance.bindProgress(this, it); setColor(it.accent) }
                }, width = dp(24), height = dp(24))
                model.contentsError != null -> {
                    body.message(model.contentsError.orEmpty())
                    body.action("Retry", active) { model.loadContents(identity) }
                }
                model.outline.isEmpty() -> body.message("No contents")
                else -> model.outline.forEach { entry ->
                    body.contentsRow(entry.title, entry.page + 1, entry.level.coerceIn(0, 4) * 12, active) {
                        model.goToPage(entry.page, identity)
                        model.choosePageView(model.horizontalPages, identity)
                        onCloseSearch()
                        close()
                    }
                }
            }
            "export" -> model.info?.let { info ->
                fun groupStyle(palette: ControlPalette) = NativeSurfaceStyle(palette.surface,
                    cornerRadiusDp = 20f, outlineColor = palette.outline, outlineWidthDp = 1f)
                val exportRows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                val actions = NativeSurface(context, groupStyle(colors())).apply {
                    AllDocAppearance.bindSurface(this, colors(), groupStyle(colors()))
                    addView(exportRows)
                }
                val enabled = active && model.canExport
                fun addExport(label: String, icon: Int, run: () -> Unit) {
                    if (exportRows.childCount > 0) exportRows.addView(divider(), LinearLayout.LayoutParams(-1, dp(1)))
                    exportRows.addView(NativeSettingsRow(context, colors(), NativeSettingsRowStyle(
                        titleTextStyle = NativeTextStyle(16f, 24f, weight = 500), iconRole = NativeTextRole.CONTENT)).apply {
                        bind(label, icon = requireNotNull(context.getDrawable(icon)).mutate(), onClick = {
                            if (enabled && owns(token)) run()
                        })
                        isEnabled = enabled
                        paletteBindings.add(::applyPalette)
                    }, LinearLayout.LayoutParams(-1, -2))
                }
                addExport("Print to PDF", R.drawable.ic_reader_print) { close(onPrint) }
                ReaderModel.ExportKind.entries.forEach { kind ->
                    if (kind != ReaderModel.ExportKind.TEXT || info.textAvailable) {
                        val label = when (kind) {
                            ReaderModel.ExportKind.TEXT -> "Text"
                            ReaderModel.ExportKind.JSON -> "JSON"
                            ReaderModel.ExportKind.IMAGE -> if (model.sheetMode) "Visible sheet" else "Page image"
                        }
                        val icon = when (kind) {
                            ReaderModel.ExportKind.TEXT -> R.drawable.ic_reader_text_fields
                            ReaderModel.ExportKind.JSON -> R.drawable.ic_reader_data_object
                            ReaderModel.ExportKind.IMAGE -> R.drawable.ic_reader_image
                        }
                        addExport(label, icon) { close { onExport(kind) } }
                    }
                }
                paletteBindings.add { AllDocAppearance.bindSurface(actions, it, groupStyle(it)) }
                body.addSpaced(actions)
            }
            "details" -> model.info?.let { info ->
                body.message(info.title, NativeTextStyle(16f, 24f, weight = 500))
                body.detailRow("Type", info.format.uppercase())
                body.detailRow("Size", readerBytes(model.sizeBytes))
                if (!info.reflowable && info.pageCount > 0) body.detailRow("Pages", info.pageCount.toString())
                model.source?.let { uri ->
                    body.detailRow(if (uri.scheme == "file") "Location" else "Source",
                        if (uri.scheme == "file") uri.path.orEmpty() else uri.authority.orEmpty())
                }
                if (info.fidelity in setOf("PREVIEW", "EMBEDDED_PREVIEW_ONLY")) body.message("Embedded preview")
                info.warnings.forEach { body.message(it, NativeTextStyle(12f, 17f)) }
            }
            "about" -> {
                body.addSpaced(ImageView(context).apply {
                    setImageResource(R.mipmap.ic_launcher)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, height = dp(modals.floating.brandSizeDp))
                body.addSpaced(text("AllDoc", widgets.nativeTextStyle(modals.floating.headlineRole)).apply {
                    isAccessibilityHeading = true; gravity = Gravity.CENTER_HORIZONTAL
                }, gap = modals.floating.headingGapDp.roundToInt())
                body.addSpaced(text("Version ${BuildConfig.VERSION_NAME}", widgets.nativeTextStyle(modals.floating.summaryRole), NativeTextRole.MUTED).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                }, gap = modals.floating.summaryGapDp.roundToInt())
                val repositoryStatus = text(repositoryError.orEmpty(), NativeTextStyle(14f, 20f)).apply {
                    visibility = if (repositoryError == null) View.GONE else View.VISIBLE
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                }
                val repositoryPalette = colors()
                val repository = NativeSettingsRow(context, repositoryPalette, NativeSettingsRowStyle(
                    horizontalPaddingDp = 18f, verticalPaddingDp = 15f, iconSizeDp = 24f, gapDp = 14f,
                    titleSizeSp = 14f, detailSizeSp = 12f, cornerRadiusDp = 20, titleWeight = 500,
                    titleTextStyle = NativeTextStyle(14f, 20f, weight = 500),
                    detailTextStyle = NativeTextStyle(12f, 16f), iconRole = NativeTextRole.CONTENT)).apply {
                    AllDocAppearance.enableIconGrain(this)
                    bind("GitHub", "SmallThingz/alldoc", context.getDrawable(R.drawable.ic_reader_github)?.mutate(), onClick = {
                        if (owns(token)) {
                            val error = try {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/SmallThingz/alldoc")))
                                null
                            } catch (_: ActivityNotFoundException) {
                                context.getString(R.string.about_repository_no_browser)
                            } catch (_: SecurityException) {
                                context.getString(R.string.about_repository_open_failed)
                            }
                            if (owns(token)) {
                                repositoryError = error
                                repositoryStatus.visibility = if (error == null) View.GONE else View.VISIBLE
                                repositoryStatus.text = error.orEmpty()
                            }
                        }
                    })
                    contentDescription = "GitHub repository"
                    isEnabled = active
                    paletteBindings.add(::applyPalette)
                    setAccessory(ImageView(context).apply {
                        setImageDrawable(AllDocAppearance.foregroundIcon(this,
                            context.getDrawable(R.drawable.ic_reader_open_in_new)?.mutate(), repositoryPalette))
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        paletteBindings.add {
                            AllDocAppearance.bindForegroundIcon(drawable, it)
                            imageTintList = ColorStateList.valueOf(it.content)
                        }
                    }, FrameLayout.LayoutParams(dp(20), dp(20)))
                }
                fun repositoryStyle(theme: NativeReaderPalette, controls: ControlPalette) =
                    NativeSurfaceStyle(modals.floating.link.fill(theme.colorScheme),
                        cornerRadiusDp = 20f, outlineColor = controls.outline, outlineWidthDp = 1f)
                val controls = NativeControlStyle(initialPalette).palette
                val linkStyle = repositoryStyle(initialPalette, controls)
                body.addSpaced(NativeSurface(context, linkStyle).apply {
                    AllDocAppearance.bindSurface(this, controls, linkStyle)
                    addView(repository, FrameLayout.LayoutParams(-1, -2))
                    paletteBindings.add { AllDocAppearance.bindSurface(this, it, repositoryStyle(readerPalette(), it)) }
                }, gap = 18)
                body.addSpaced(repositoryStatus, gap = 12)
            }
        }
        val sheet = name == "appearance" || name == "contents" || name == "export"
        val about = name == "about"
        val horizontalPadding = if (sheet) modals.sheet.horizontalPaddingDp else modals.floating.horizontalPaddingDp
        val bottomPadding = if (sheet) modals.sheet.bottomPaddingDp else modals.floating.bottomPaddingDp
        body.setPadding(dp(horizontalPadding), 0, dp(horizontalPadding), dp(bottomPadding))
        val header = if (about) FrameLayout(context).apply {
            setPadding(dp(modals.floating.horizontalPaddingDp), dp(modals.floating.topPaddingDp),
                dp(modals.floating.horizontalPaddingDp), 0)
            addView(readerAction(context, "Close About", colors(), style = NativeMaterialButtonStyle(
                horizontalPaddingDp = 4, minimumWidthDp = 48, minimumHeightDp = 48, iconSizeDp = 23,
                iconGapDp = 0, radiusDp = 20f, showLabel = false)) { if (owns(token)) close() }.apply {
                setLeadingIcon(requireNotNull(context.getDrawable(R.drawable.ic_reader_close)).mutate())
                contentDescription = "Close About"
                tooltipText = "Close About"
                fun bind(palette: ControlPalette) { bindReaderAction(palette, enabled = active, container = palette.selection) }
                bind(colors())
                paletteBindings.add(::bind)
            }, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END))
        } else text(title, widgets.nativeTextStyle(if (sheet) modals.sheet.titleRole else modals.floating.headlineRole)).apply {
            isAccessibilityHeading = true
            setPadding(dp(horizontalPadding), dp(if (sheet) modals.sheet.topPaddingDp else modals.floating.topPaddingDp),
                dp(horizontalPadding), dp(if (sheet) modals.sheet.bodyGapDp else modals.floating.headingGapDp))
        }
        val next = ReaderPanelDialog(token, title, header, body, sheet, about,
            if (name == "contents" && model.outline.isNotEmpty()) dp(400) else null, appearanceControls, initialPalette)
        val scroll = next.bodyScrollView
        scrollView = scroll
        next.contentRoot.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                if (owns(token)) info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_DISMISS)
            }
            override fun performAccessibilityAction(host: View, action: Int, args: android.os.Bundle?): Boolean {
                if (action == android.view.accessibility.AccessibilityNodeInfo.ACTION_DISMISS) {
                    if (!owns(token)) return false
                    close()
                    return true
                }
                return super.performAccessibilityAction(host, action, args)
            }
        }
        dialogEntry?.close()
        dialogEntry = null
        dialogMotion?.dispose()
        dialogMotion = null
        dialog = next
        previous?.setOnCancelListener(null)
        previous?.dismiss()
        val restoredFocus = previousFocus?.let { label -> findFocusTarget(next.contentRoot, label) }
        // Reveal the compact panel's actual bounds; the modal keeps layout and focus ownership.
        val opening = NativeReaderMotion(next.contentRoot, fromTop = about) {}
        dialogMotion = opening
        val entry = if (previous == null) {
            opening.follow(1f)
            DialogRevealEntry(next.contentRoot, opening) {
                owns(token) && dialog === next && dialogMotion === opening
            }.also { dialogEntry = it }
        } else null
        try {
            next.show()
            if (restoredFocus != null && !restoredFocus.requestFocus()) restoredFocus.post {
                if (owns(token) && dialog === next && !next.contentRoot.hasFocus()) restoredFocus.requestFocus()
            }
        } catch (failure: RuntimeException) {
            entry?.close()
            if (dialogEntry === entry) dialogEntry = null
            opening.dispose()
            if (dialogMotion === opening) dialogMotion = null
            if (dialog === next) {
                dialog = null
                scrollView = null
                signature = null
            }
            next.dismiss()
            throw failure
        }
        if (entry != null) entry.start() else opening.reveal()
        applyPalette()
        syncWindow(immersive)
        next.window?.let { window ->
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            window.addFlags(WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH)
        }
        scroll.post { if (generation == token && dialog === next && panel == name && model.documentId == identity)
            scroll.scrollTo(0, previousScroll) }
    }

    fun requestDismiss(): Boolean {
        if (panel == null) return dialog != null
        close()
        return true
    }
    private fun close(after: () -> Unit = {}) {
        val old = panel ?: return
        generation++
        dialogEntry?.close()
        dialogEntry = null
        val token = generation
        panel = null
        repositoryError = null
        signature = null
        val closing = dialog
        if (closing == null) { paletteBindings.clear(); opener = null; onDismiss(old); after(); return }
        val returnFocus = opener
        closing.retireInput()
        closing.window?.setFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        val decor = closing.window?.decorView
        if (decor == null) {
            dialogMotion?.dispose()
            dialogMotion = null
            closing.dismiss()
            dialog = null
            scrollView = null
            paletteBindings.clear()
            opener = null
            onDismiss(old)
            restoreOpener(returnFocus, token)
            after()
            return
        }
        val finish = {
            if (generation == token && dialog === closing) {
                dialogMotion?.dispose()
                dialogMotion = null
                closing.dismiss()
                dialog = null
                scrollView = null
                paletteBindings.clear()
                opener = null
                onDismiss(old)
                restoreOpener(returnFocus, token)
                after()
            }
        }
        if (closing.sheet && android.animation.ValueAnimator.areAnimatorsEnabled()) {
            dialogMotion?.follow(0f)
            decor.animate().alpha(0f).translationY(dp(24).toFloat())
                .setDuration(180).withEndAction(finish).start()
        } else if (closing.sheet) finish()
        else {
            val motion = dialogMotion ?: NativeReaderMotion(closing.contentRoot, fromTop = old == "about") {}.also {
                dialogMotion = it
            }
            motion.dismiss(finish)
        }
    }
    fun syncWindow(immersive: Boolean) {
        this.immersive = immersive
        val window = dialog?.window ?: return
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = when {
                !immersive -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                Build.VERSION.SDK_INT >= 30 -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                else -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (immersive) hide(WindowInsetsCompat.Type.systemBars()) else show(WindowInsetsCompat.Type.systemBars())
        }
    }
    fun dispose() {
        generation++
        active = false
        panel = null
        repositoryError = null
        dialogEntry?.close()
        dialogEntry = null
        dialogMotion?.dispose()
        dialogMotion = null
        dialog?.window?.decorView?.animate()?.cancel()
        dialog?.setOnCancelListener(null)
        dialog?.dismiss()
        dialog = null
        scrollView = null
        signature = null
        opener = null
        paletteBindings.clear()
    }
    private fun restoreOpener(view: View?, token: Long) {
        if (view == null) return
        val root = view.rootView
        val windowToken = view.windowToken ?: return
        view.post {
            if (generation == token && dialog == null && view.isAttachedToWindow && view.isShown && view.isEnabled &&
                view.windowToken == windowToken && view.rootView === root && (root.findFocus()?.let { it === view } != false)) {
                view.requestFocus()
            }
        }
    }

    /** The platform ScrollView preserves native scrolling and SeekBar gesture arbitration. */
    internal inner class ReaderPanelDialog(
        private val token: Long,
        title: String,
        val header: View,
        body: LinearLayout,
        val sheet: Boolean,
        private val about: Boolean,
        private val maximumBodyHeight: Int?,
        private val appearanceControls: NativeDocumentAppearanceControls?,
        initialPalette: NativeReaderPalette,
    ) : Dialog(this@NativeReaderPanels.context, android.R.style.Theme_DeviceDefault_Dialog_NoActionBar) {
        val bodyScrollView = object : NativeScrollIndicatorScrollView(this@NativeReaderPanels.context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cap = maximumBodyHeight
                val available = MeasureSpec.getSize(heightMeasureSpec)
                val heightSpec = if (cap != null && (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED || available > cap))
                    MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST) else heightMeasureSpec
                super.onMeasure(widthMeasureSpec, heightSpec)
            }
        }.apply { isFillViewport = false; isNestedScrollingEnabled = true }
        val contentRoot = NativeSurface(this@NativeReaderPanels.context, surfaceStyle(initialPalette),
            onPaintedSurfaceChanged = { bodyScrollView.bindIndicatorUnderlay((it as NativeSurface).paintedTextSurface) }).apply {
            bodyScrollView.bindIndicator(colors(), ReverbDesign.appearance.scrollIndicator)
            bindWindowMaterial(this, initialPalette)
            bodyScrollView.bindIndicatorUnderlay(paintedTextSurface)
            accessibilityPaneTitle = title
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        private val handle = if (sheet) View(this@NativeReaderPanels.context).apply {
            contentDescription = "Sheet controls"
            isFocusable = true
            isEnabled = owns(token)
            setOnClickListener { cancel() }
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, node: android.view.accessibility.AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, node)
                    if (owns(token)) node.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_DISMISS)
                }
                override fun performAccessibilityAction(host: View, action: Int, arguments: android.os.Bundle?): Boolean {
                    if (action != android.view.accessibility.AccessibilityNodeInfo.ACTION_DISMISS)
                        return super.performAccessibilityAction(host, action, arguments)
                    if (!owns(token)) return false
                    cancel()
                    return true
                }
            }
        } else null
        private val handleMark = if (sheet) NativeSurface(this@NativeReaderPanels.context,
            NativeSurfaceStyle(colors().muted, cornerRadiusDp = modals.sheet.handleHeightDp / 2f)).apply {
                AllDocAppearance.bindSurface(this, colors(), NativeSurfaceStyle(colors().muted, cornerRadiusDp = modals.sheet.handleHeightDp / 2f))
            } else null
        private var dismissKey: KeyEvent? = null
        private val touchSlop = ViewConfiguration.get(this@NativeReaderPanels.context).scaledTouchSlop
        private val panelWindow = object : FrameLayout(this@NativeReaderPanels.context) {
            private var downX = 0f
            private var downY = 0f
            private var outside = false
            private var canDrag = false
            private var dragging = false

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val w = MeasureSpec.getSize(widthMeasureSpec)
                val h = MeasureSpec.getSize(heightMeasureSpec)
                val panelWidth = minOf((w - if (about) dp(32) else 0).coerceAtLeast(0), if (sheet) dp(modals.sheet.maxWidthDp) else dp(if (about) 480 else 560))
                val panelHeight = (h * (if (about) .85f else .88f)).roundToInt()
                contentRoot.measure(MeasureSpec.makeMeasureSpec(panelWidth, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(panelHeight, MeasureSpec.AT_MOST))
                setMeasuredDimension(w, h)
            }

            override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
                if (!owns(token)) return true
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.x
                        downY = event.y
                        outside = event.x < contentRoot.x || event.x >= contentRoot.x + contentRoot.width ||
                            event.y < contentRoot.y || event.y >= contentRoot.y + contentRoot.height
                        canDrag = sheet && !outside && bodyScrollView.scrollY == 0
                        dragging = false
                    }
                    MotionEvent.ACTION_MOVE -> if (canDrag && event.pointerCount == 1 &&
                        event.y - downY > touchSlop && event.y - downY > abs(event.x - downX)) {
                        dragging = true
                        contentRoot.animate().cancel()
                    }
                    MotionEvent.ACTION_POINTER_DOWN -> { canDrag = false; outside = false }
                }
                return outside || dragging
            }

            @android.annotation.SuppressLint("ClickableViewAccessibility") // The sheet handle and panel expose dismiss directly.
            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (!owns(token)) return true
                if (dragging) {
                    val displacement = (event.y - downY).coerceAtLeast(0f)
                    when (event.actionMasked) {
                        MotionEvent.ACTION_MOVE -> contentRoot.translationY = displacement
                        MotionEvent.ACTION_UP -> if (displacement >= minOf(dp(80), contentRoot.height / 3)) cancel() else endDrag()
                        MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> endDrag()
                    }
                    return true
                }
                if (outside) {
                    if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN || event.actionMasked == MotionEvent.ACTION_CANCEL ||
                        event.actionMasked == MotionEvent.ACTION_MOVE &&
                        (abs(event.x - downX) > touchSlop || abs(event.y - downY) > touchSlop)) outside = false
                    if (event.actionMasked == MotionEvent.ACTION_UP) { outside = false; cancel() }
                    return true
                }
                return false
            }

            private fun endDrag() {
                dragging = false
                canDrag = false
                if (android.animation.ValueAnimator.areAnimatorsEnabled()) contentRoot.animate().translationY(0f).setDuration(140).start()
                else contentRoot.translationY = 0f
            }
        }
        init {
            val column = LinearLayout(this@NativeReaderPanels.context).apply { orientation = LinearLayout.VERTICAL }
            if (sheet && handle != null && handleMark != null) column.addView(FrameLayout(this@NativeReaderPanels.context).apply {
                addView(handleMark, FrameLayout.LayoutParams(dp(32), dp(modals.sheet.handleHeightDp), Gravity.CENTER))
                addView(handle, FrameLayout.LayoutParams(-1, -1))
            }, LinearLayout.LayoutParams(-1, dp(modals.sheet.handleHeightDp + 2f * modals.sheet.handleVerticalPaddingDp).coerceAtLeast(dp(48))))
            if (about) bodyScrollView.addView(LinearLayout(this@NativeReaderPanels.context).apply {
                orientation = LinearLayout.VERTICAL
                addView(header, LinearLayout.LayoutParams(-1, -2))
                addView(body, LinearLayout.LayoutParams(-1, -2))
            }) else {
                column.addView(header, LinearLayout.LayoutParams(-1, -2))
                bodyScrollView.addView(body)
            }
            column.addView(bodyScrollView, LinearLayout.LayoutParams(-1, -2))
            contentRoot.addView(column, FrameLayout.LayoutParams(-1, -2))
            panelWindow.addView(contentRoot, FrameLayout.LayoutParams(-2, -2,
                Gravity.CENTER_HORIZONTAL or (if (sheet) Gravity.BOTTOM else Gravity.TOP)))
            setTitle(title)
            setContentView(panelWindow)
            window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                setDimAmount(modals.sheet.scrimAlpha)
                addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                val secure = WindowManager.LayoutParams.FLAG_SECURE
                setFlags((activity()?.window?.attributes?.flags ?: 0) and secure, secure)
                setWindowAnimations(0)
                setLayout(-1, -1)
            }
        }

        fun bindPalette(palette: ControlPalette, readerPalette: NativeReaderPalette) {
            bodyScrollView.bindIndicator(palette, ReverbDesign.appearance.scrollIndicator)
            bindWindowMaterial(contentRoot, readerPalette)
            bodyScrollView.bindIndicatorUnderlay(contentRoot.paintedTextSurface)
            handleMark?.let { AllDocAppearance.bindSurface(it, palette, NativeSurfaceStyle(palette.muted, cornerRadiusDp = modals.sheet.handleHeightDp / 2f)) }
            appearanceControls?.bind(model.appearanceForControls, readerPalette, owns(token) && !model.loading)
        }

        fun retireInput() {
            dismissKey = null
            contentRoot.animate().cancel()
            contentRoot.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            appearanceControls?.close()
        }

        private fun bindWindowMaterial(surface: NativeSurface, theme: NativeReaderPalette) =
            AllDocAppearance.bindModalSurface(surface, theme.colorScheme, surfaceStyle(theme), ReverbDesign.appearance)

        private fun surfaceStyle(palette: NativeReaderPalette): NativeSurfaceStyle {
            if (sheet) {
                val recipe = modals.sheet
                return NativeSurfaceStyle(recipe.surfaceColor(palette.colorScheme), cornerRadiusDp = recipe.radiusDp,
                    elevationDp = recipe.shadowDp,
                    cornerRadii = NativeCornerRadii(recipe.radiusDp, recipe.radiusDp, 0f, 0f))
            }
            val floating = AllDocAppearance.floatingSurfaceStyle(palette.colorScheme)
            return if (about) floating else floating.copy(cornerRadii = NativeCornerRadii(
                0f, 0f, floating.cornerRadiusDp, floating.cornerRadiusDp))
        }

        override fun cancel() { if (owns(token)) close() }
        override fun dismiss() {
            dismissKey = null
            appearanceControls?.close()
            super.dismiss()
        }
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked != MotionEvent.ACTION_OUTSIDE) return super.onTouchEvent(event)
            cancel()
            return true
        }
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (dialog === this) dialogEntry?.finish()
            return super.dispatchTouchEvent(event)
        }
        override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
            if (dialog === this) dialogEntry?.finish()
            return super.dispatchGenericMotionEvent(event)
        }
        override fun onWindowFocusChanged(hasFocus: Boolean) {
            super.onWindowFocusChanged(hasFocus)
            if (!hasFocus) dismissKey = null
        }
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
                if (!owns(token) || dialog !== this || !isShowing) {
                    dismissKey = null
                    return true
                }
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                        dismissKey = if (event.isCanceled) null else KeyEvent(event)
                    }
                    KeyEvent.ACTION_UP -> {
                        val held = dismissKey
                        dismissKey = null
                        if (!event.isCanceled && held != null && held.keyCode == event.keyCode &&
                            held.deviceId == event.deviceId && held.downTime == event.downTime) close()
                    }
                    else -> dismissKey = null
                }
                // A release not owned by this dialog must not reach Dialog's default Back handler.
                return true
            }
            if (dialog === this) dialogEntry?.finish()
            return super.dispatchKeyEvent(event)
        }
    }

    /** A fresh modal reveals paint without exposing concealed actions to accessibility. */
    private class DialogRevealEntry(
        private val content: ViewGroup,
        private val motion: NativeReaderMotion,
        private val isCurrent: () -> Boolean,
    ) : AutoCloseable {
        private val previousAccessibility = content.importantForAccessibility
        private var closed = false
        private var observer: ViewTreeObserver? = null
        private val focusListener = ViewTreeObserver.OnGlobalFocusChangeListener { _, focused ->
            var target = focused
            while (target != null && target !== content) target = target.parent as? View
            if (target === content) finish()
        }
        private val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) { close() }
        }
        init {
            content.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            content.addOnAttachStateChangeListener(attachListener)
        }
        fun start() {
            if (closed || !isCurrent()) { close(); return }
            if (content.hasFocus()) { finish(); return }
            observer = content.viewTreeObserver.also { it.addOnGlobalFocusChangeListener(focusListener) }
            motion.reveal(::finish)
        }
        /** Input forwards unchanged after the target is fully painted, never after a timed wait. */
        fun finish() {
            if (closed || !isCurrent()) return
            motion.follow(0f)
            close()
            if (isCurrent() && content.isShown &&
                content.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS)
                content.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        }
        override fun close() {
            if (closed) return
            closed = true
            observer?.let {
                if (it.isAlive) it.removeOnGlobalFocusChangeListener(focusListener)
                else content.viewTreeObserver.takeIf { current -> current.isAlive }
                    ?.removeOnGlobalFocusChangeListener(focusListener)
            }
            observer = null
            content.removeOnAttachStateChangeListener(attachListener)
            if (content.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS)
                content.importantForAccessibility = previousAccessibility
        }
    }

    private fun readerPalette() = NativeReaderTheme.palette(context, model.appAppearance)
    private fun colors() = NativeControlStyle(readerPalette()).palette

    private fun applyPalette() {
        val palette = NativeReaderTheme.palette(context, model.appAppearance)
        val controls = NativeControlStyle(palette).palette
        dialog?.bindPalette(controls, palette)
        paletteBindings.forEach { it(controls) }
        dialog?.window?.let { window ->
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = !palette.dark
                isAppearanceLightNavigationBars = !palette.dark
            }
        }
    }

    private fun text(value: String, style: NativeTextStyle = NativeTextStyle(16f, 24f),
        role: NativeTextRole = NativeTextRole.CONTENT) = NativeText(context, colors(), style, role).apply {
        text = value
        paletteBindings.add(::applyPalette)
    }

    private fun LinearLayout.addSpaced(view: View, width: Int = ViewGroup.LayoutParams.MATCH_PARENT,
        height: Int = ViewGroup.LayoutParams.WRAP_CONTENT, gap: Int = 10) {
        addView(view, LinearLayout.LayoutParams(width, height).apply { if (childCount > 0) topMargin = dp(gap) })
    }

    private fun LinearLayout.message(value: String, style: NativeTextStyle = NativeTextStyle(16f, 24f)) {
        addSpaced(selectableText(value, style = style))
    }

    private fun action(label: String, enabled: Boolean, icon: Int? = null, tonal: Boolean = true,
        run: () -> Unit): NativeMaterialButtonView {
        val token = generation
        return readerAction(context, label, colors(), style = NativeMaterialButtonStyle(
            horizontalPaddingDp = if (icon == null) 24 else 12,
            minimumHeightDp = 48, iconSizeDp = 20, iconGapDp = 8, radiusDp = 1000f),
            typography = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold)) {
            if (enabled && owns(token)) run()
        }.apply {
            contentDescription = label
            icon?.let { setLeadingIcon(requireNotNull(context.getDrawable(it)).mutate()) }
            fun bind(palette: ControlPalette) {
                bindReaderAction(palette, enabled = enabled,
                    container = if (tonal) palette.selection else Color.TRANSPARENT)
            }
            bind(colors())
            paletteBindings.add(::bind)
        }
    }

    private fun divider() = View(context).apply {
        val palette = colors()
        val stroke = AllDocAppearance.foregroundBackground(palette, palette.outline)
        background = stroke
        paletteBindings.add { AllDocAppearance.bindForegroundBackground(stroke, it, it.outline) }
    }

    private fun LinearLayout.action(label: String, enabled: Boolean, run: () -> Unit) {
        addSpaced(action(label, enabled, tonal = false, run = run), width = ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun LinearLayout.contentsRow(title: String, page: Int, indent: Int, enabled: Boolean, run: () -> Unit) {
        val token = generation
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            addView(text(title, NativeTextStyle(14f, 20f, weight = 600), NativeTextRole.ACCENT).apply {
                maxLines = 2
                isEnabled = enabled
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(text(page.toString(), NativeTextStyle(14f, 20f, weight = 600), NativeTextRole.ACCENT).apply {
                setPaddingRelative(dp(12), 0, 0, 0)
                isEnabled = enabled
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
        }
        val surface = NativeSurface(context, NativeSurfaceStyle(android.graphics.Color.TRANSPARENT, cornerRadiusDp = 24f,
            rippleColor = (colors().accent and 0x00ffffff) or 0x28000000)).apply {
            addView(row)
            contentDescription = "$title    $page"
            isEnabled = enabled
            isFocusable = enabled
            setOnClickListener { if (owns(token) && enabled) run() }
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = "android.widget.Button"
                }
            }
        }
        paletteBindings.add { surface.applyStyle(NativeSurfaceStyle(android.graphics.Color.TRANSPARENT, cornerRadiusDp = 24f,
            rippleColor = (it.accent and 0x00ffffff) or 0x28000000)) }
        addView(surface, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(indent)
        })
    }

    private fun selectableText(value: String, role: NativeTextRole = NativeTextRole.CONTENT,
        style: NativeTextStyle = NativeTextStyle(16f, 24f)) =
        AllDocSelectableLabels.create(context, colors(), value, style, role).apply {
            paletteBindings.add(::applyPalette)
        }

    private fun LinearLayout.detailRow(label: String, value: String) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(selectableText(label, NativeTextRole.MUTED),
                LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(selectableText(value),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
        }
        addSpaced(row)
    }

    private fun activity(): Activity? {
        var current = context
        while (current is ContextWrapper) {
            if (current is Activity) return current
            val base = current.baseContext
            if (base === current) return null
            current = base
        }
        return current as? Activity
    }

    private fun findFocusTarget(view: View, label: String): View? {
        val text = view.contentDescription ?: (view as? TextView)?.text
        if (view.isEnabled && view.isFocusable && text?.toString() == label) return view
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            findFocusTarget(view.getChildAt(index), label)?.let { return it }
        }
        return null
    }
    private fun dp(value: Int) = dp(value.toFloat())
    private fun dp(value: Float) = (value * context.resources.displayMetrics.density + .5f).toInt()
}
