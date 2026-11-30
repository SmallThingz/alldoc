package app.smallthingz.alldoc.editing

import app.smallthingz.alldoc.ui.NativeGraphicsMemory
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import smallthingz.ui.components.NativeForeground
import smallthingz.ui.controls.textSurfaceRange
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.reverb.ReverbDesign.appearance
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnAttach
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.api.MarkdownEditAndroid
import app.smallthingz.alldoc.api.MarkdownEditWire as Wire
import app.smallthingz.alldoc.ui.NativeMarkdownEditResultHost
import app.smallthingz.alldoc.ui.NativeControlStyle
import app.smallthingz.alldoc.ui.NativeReaderPalette
import app.smallthingz.alldoc.ui.NativeReaderTheme
import app.smallthingz.alldoc.ui.bindReaderAction
import app.smallthingz.alldoc.ui.readerAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.alldoc.AllDocSelectableLabels
import smallthingz.ui.reverb.ReverbDesign
import smallthingz.ui.scroll.NativeScrollIndicatorScrollView
import smallthingz.ui.components.NativeFloatingDialog
import smallthingz.ui.components.NativeFloatingDialogContent
import app.smallthingz.alldoc.ui.ReaderProgressSlot
import app.smallthingz.alldoc.ui.readerIndeterminateProgress
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeSurface
import smallthingz.ui.components.NativeSurfaceStyle
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextStyle

/** Standard ACTION_EDIT result activity. It never enters the reader task or a Save-copy picker. */
class MarkdownEditResultActivity : ComponentActivity() {
    private lateinit var owner: MarkdownEditResultOwner
    private lateinit var attachment: Any
    private var host: NativeMarkdownEditResultHost? = null
    private var editorState: Bundle? = null
    private var admissionFailure: Exception? = null
    private var replacementNotice: NativeFloatingDialog? = null
    private var rebindReplacementNotice: ((app.smallthingz.alldoc.ui.NativeReaderPalette) -> Unit)? = null
    private var surfaceActions = emptyList<NativeMaterialButtonView>()
    private var finishingResult = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NativeGraphicsMemory.install(application, this)
        enableEdgeToEdge()
        owner = ViewModelProvider(this)[MarkdownEditResultOwner::class.java]
        attachment = owner.attach()
        editorState = savedInstanceState?.getBundle(EDITOR_STATE)
        showSurface(getString(R.string.markdown_edit_result_opening_title), getString(R.string.markdown_edit_result_checking_request), pending = true)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (finishingResult) return
                replacementNotice?.takeIf { it.isShowing }?.let { it.dismiss(); return }
                if (admissionFailure != null) { finish(); return }
                val current = host
                if (current != null) { current.back(); return }
                if (owner.isAdmitted(attachment)) owner.cancel(attachment)
                else finish() // No valid request identity: no fabricated typed cancellation.
            }
        })
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                owner.state.collect { if (owner.isAdmitted(attachment)) render(it) }
            }
        }
        lifecycleScope.launch {
            try {
                // This short-lived job owns the Activity reference; the retained owner never does.
                val binding = withContext(Dispatchers.IO) { MarkdownEditResultEntry.capture(this@MarkdownEditResultActivity) }
                if (owner.admit(attachment, binding) && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
                    render(owner.state.value)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                admissionFailure = failure
                showFailure(getString(R.string.markdown_edit_result_open_failed_title), failure) { finish() }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Even a later externally flagged launch cannot replace the original result recipient.
        replacementNotice?.dismiss()
        val colors = NativeReaderTheme.apply(this, owner.appAppearance)
        val palette = NativeControlStyle(colors).palette
        val title = getString(R.string.markdown_edit_result_already_open_title)
        val previousFocus = currentFocus
        lateinit var dialog: NativeFloatingDialog
        dialog = NativeFloatingDialog(window.decorView, resources.displayMetrics.density, { dialog.dismiss() }) { context, _, _ ->
            val button = readerAction(context, getString(R.string.markdown_edit_result_continue_editing), palette) {
                if (replacementNotice === dialog) dialog.dismiss()
            }
            val heading = NativeText(context, palette, NativeTextStyle(20f, 28f, 600)).apply {
                text = title
                ViewCompat.setAccessibilityHeading(this, true)
            }
            val detail = NativeText(context, palette, NativeTextStyle(16f, 24f)).apply {
                text = getString(R.string.markdown_edit_result_already_open_detail)
                setPadding(0, dp(12), 0, dp(12))
            }
            val column = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(20), dp(24), dp(12))
                addView(heading)
                addView(detail)
                addView(button)
            }
            val appearance = ReverbDesign.appearance
            val scroll = NativeScrollIndicatorScrollView(context).apply { addView(column) }
            val style = NativeSurfaceStyle(palette.raised, cornerRadiusDp = 24f)
            val surface = object : NativeSurface(context, style,
                onPaintedSurfaceChanged = { scroll.bindIndicatorUnderlay((it as NativeSurface).paintedTextSurface) }) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val max = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) dp(480)
                        else minOf(dp(480), (MeasureSpec.getSize(widthMeasureSpec) - dp(32)).coerceAtLeast(0))
                    super.onMeasure(MeasureSpec.makeMeasureSpec(max, MeasureSpec.EXACTLY), heightMeasureSpec)
                }
            }.apply { addView(scroll, FrameLayout.LayoutParams(-1, -2)) }
            fun bindMaterial(current: app.smallthingz.alldoc.ui.NativeReaderPalette) {
                val controls = NativeControlStyle(current).palette
                scroll.bindIndicator(controls, appearance.scrollIndicator)
                AllDocAppearance.bindModalSurface(surface, current.colorScheme, style.copy(fillColor = controls.raised), appearance)
                scroll.bindIndicatorUnderlay(surface.paintedTextSurface)
                heading.applyPalette(controls)
                detail.applyPalette(controls)
                button.bindReaderAction(controls)
            }
            bindMaterial(colors)
            var bound = colors
            rebindReplacementNotice = { current ->
                if (replacementNotice === dialog && dialog.isShowing && bound != current) {
                    bindMaterial(current)
                    bound = current
                }
            }
            val content = FrameLayout(context).apply {
                addView(surface, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
                ViewCompat.setOnApplyWindowInsetsListener(this) { target, insets ->
                    val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                        WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
                    target.setPadding(safe.left, safe.top, safe.right, safe.bottom)
                    insets
                }
            }
            button.isFocusableInTouchMode = true
            button.doOnAttach { it.requestFocus() }
            NativeFloatingDialogContent(content, predictiveMotionTarget = surface,
                bindWindowAccessibility = { ViewCompat.setAccessibilityPaneTitle(it, title) },
                dispose = {
                    if (replacementNotice === dialog) {
                        replacementNotice = null
                        rebindReplacementNotice = null
                        if (!isFinishing && !isDestroyed && previousFocus?.isShown == true) previousFocus.requestFocus()
                    }
                    button.close()
                })
        }
        replacementNotice = dialog
        dialog.window?.let { window ->
            window.setSoftInputMode((window.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST) or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        }
        dialog.show()
    }

    private fun render(phase: MarkdownEditResultOwner.Phase) {
        if (finishingResult || admissionFailure != null || !owner.isAdmitted(attachment)) return
        val colors = NativeReaderTheme.apply(this, owner.appAppearance)
        rebindReplacementNotice?.invoke(colors)
        when (phase) {
            MarkdownEditResultOwner.Phase.Admission, MarkdownEditResultOwner.Phase.Opening ->
                showSurface(getString(R.string.markdown_edit_result_opening_title), getString(R.string.markdown_edit_result_retaining_input), pending = true)
            is MarkdownEditResultOwner.Phase.Editing -> {
                if (host != null) return
                try {
                    val next = NativeMarkdownEditResultHost(this, phase.model, phase.requestId, phase.draftId,
                        editorState, { owner.theme }, appAppearance = { owner.appAppearance },
                        onCancelledAfterCheckpoint = {
                            disposeHost()
                            owner.cancel(attachment)
                        },
                        publish = { snapshot -> owner.publish(attachment, snapshot) },
                        onPublished = { deliverPublished(reconciled = false) })
                    editorState = null
                    host = next
                    replaceSurface(next.view)
                    next.start()
                } catch (failure: Exception) {
                    disposeHost()
                    showFailure(getString(R.string.markdown_edit_result_show_failed_title), failure) { owner.cancel(attachment) }
                }
            }
            MarkdownEditResultOwner.Phase.Publishing -> {
                // Keep the original frozen route until its callback settles. A recreated view has none.
                if (host == null) showSurface(getString(R.string.markdown_edit_result_returning_title), getString(R.string.markdown_edit_result_waiting_for_result), pending = true)
            }
            is MarkdownEditResultOwner.Phase.ResultReady -> {
                // Complete the accepted action while its original live route still owns the snapshot.
                // A recreated view (or changed owner) must use the explicit reconciliation action below.
                if (host != null) {
                    deliverPublished(reconciled = false)
                    if (finishingResult) return
                }
                disposeHost()
                when (phase.result) {
                    is Wire.Edited -> showSurface(getString(R.string.markdown_edit_result_ready_title), getString(R.string.markdown_edit_result_ready_detail),
                        getString(R.string.markdown_edit_result_return_edits) to { deliverPublished(reconciled = true) },
                        getString(R.string.markdown_edit_result_close_without_returning) to { owner.cancel(attachment) })
                    is Wire.Error -> showSurface(getString(R.string.markdown_edit_result_completed_title), phase.result.message,
                        getString(R.string.markdown_edit_result_close) to { deliverPublished(reconciled = true) })
                    is Wire.Cancelled -> showSurface(getString(R.string.markdown_edit_result_cancelled_title), getString(R.string.markdown_edit_result_cancelled_detail),
                        getString(R.string.markdown_edit_result_close) to { deliverPublished(reconciled = true) })
                }
            }
            is MarkdownEditResultOwner.Phase.Failed -> {
                disposeHost()
                showFailure(getString(R.string.markdown_edit_result_complete_failed_title), phase.failure) { owner.cancel(attachment) }
            }
            MarkdownEditResultOwner.Phase.Closing -> {
                disposeHost()
                showSurface(getString(R.string.markdown_edit_result_closing_title), getString(R.string.markdown_edit_result_waiting_for_draft_work), pending = true)
            }
            is MarkdownEditResultOwner.Phase.Terminal -> {
                disposeHost()
                val result = phase.result
                if (result == null) { finishingResult = true; finish() }
                else deliver(result) { owner.takeTerminal(attachment) }
            }
        }
    }

    private fun deliverPublished(reconciled: Boolean) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) || finishingResult) return
        val ready = owner.state.value as? MarkdownEditResultOwner.Phase.ResultReady ?: return
        deliver(ready.result) {
            if (reconciled) owner.takeReconciled(attachment) else owner.takePublished(attachment)
        }
    }

    private fun deliver(result: Wire.Result, consume: () -> Wire.Result?) {
        if (!owner.isAdmitted(attachment) || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        try {
            val envelope = MarkdownEditAndroid.resultEnvelope(result)
            if (consume() !== result) return
            finishingResult = true
            setResult(envelope.resultCode, envelope.intent)
            finish()
        } catch (failure: Exception) {
            finishingResult = false
            showFailure(getString(R.string.markdown_edit_result_delivery_failed_title), failure) { finish() }
        }
    }

    private fun showFailure(title: String, failure: Exception, close: () -> Unit) {
        showSurface(title, getString(R.string.markdown_edit_result_failure_detail),
            getString(R.string.markdown_edit_result_close) to close, diagnostics = failure.stackTraceToString())
    }

    private fun showSurface(title: String, detail: String, vararg actions: Pair<String, () -> Unit>,
        diagnostics: String? = null, pending: Boolean = false) {
        val colors = NativeReaderTheme.apply(this, owner.appAppearance)
        paintStatus(colors, title, detail, actions, diagnostics, pending)
    }

    internal fun paintStatus(colors: NativeReaderPalette, title: String, detail: String,
        actions: Array<out Pair<String, () -> Unit>>, diagnostics: String?, pending: Boolean) {
        val palette = NativeControlStyle(colors).palette
        val padding = (20 * resources.displayMetrics.density).toInt()
        val buttons = ArrayList<NativeMaterialButtonView>(actions.size + 1)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }
        val heading = NativeText(this, palette, NativeTextStyle(20f, 28f, 600)).apply {
            text = title
            ViewCompat.setAccessibilityHeading(this, true)
            isFocusable = true
        }
        content.addView(heading)
        content.addView(AllDocSelectableLabels.create(this, palette, detail, NativeTextStyle(16f, 24f)).apply {
            setPadding(0, padding, 0, padding)
        })
        if (pending) {
            val progress = readerIndeterminateProgress(this, palette.accent, palette.outline, lifecycleScope).apply {
                NativeForeground.bindProgress(this, palette)
                id = View.generateViewId()
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            heading.labelFor = progress.id
            val slot = ReaderProgressSlot(FrameLayout(this))
            slot.show(progress)
            content.addView(slot.view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)))
        }
        for ((label, action) in actions) {
            val button = readerAction(this, label, palette, onClick = action)
            buttons.add(button)
            content.addView(button, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        if (diagnostics != null) {
            val diagnosticText = AllDocSelectableLabels.create(this, palette, diagnostics, NativeTextStyle(14f, 20f)).apply {
                visibility = View.GONE
                setPadding(0, padding, 0, padding)
            }
            lateinit var toggle: NativeMaterialButtonView
            toggle = readerAction(this, getString(R.string.markdown_edit_result_show_details), palette) {
                val expanded = diagnosticText.visibility != View.VISIBLE
                diagnosticText.visibility = if (expanded) View.VISIBLE else View.GONE
                toggle.bindReaderAction(palette, text = getString(if (expanded) R.string.markdown_edit_result_hide_details
                    else R.string.markdown_edit_result_show_details))
            }
            buttons.add(toggle)
            content.addView(toggle)
            content.addView(diagnosticText)
        }
        val page = NativeReaderTheme.background(this, colors)
        val scroll = smallthingz.ui.scroll.NativeScrollIndicatorScrollView(this).apply {
            isFillViewport = true
            bindIndicator(palette, appearance.scrollIndicator)
            bindIndicatorUnderlay((page as? NoiseDrawable)?.paintedTextSurface ?: textSurfaceRange(colors.surface))
            addView(content)
        }
        val surface = FrameLayout(this).apply {
            background = page
            addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        ViewCompat.setOnApplyWindowInsetsListener(surface) { target, insets ->
            val bars = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars())
            val safe = Insets.max(bars, insets.getInsets(WindowInsetsCompat.Type.displayCutout()))
            val visible = Insets.max(safe, insets.getInsets(WindowInsetsCompat.Type.ime()))
            target.setPadding(visible.left, visible.top, visible.right, visible.bottom)
            insets
        }
        replaceSurface(surface, buttons)
        ViewCompat.requestApplyInsets(surface)
        heading.requestFocus()
    }

    private fun replaceSurface(view: View, actions: List<NativeMaterialButtonView> = emptyList()) {
        surfaceActions.forEach { it.close() }
        surfaceActions = actions
        setContentView(view)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()

    private fun disposeHost() {
        val current = host ?: return
        editorState = Bundle().also(current::saveState)
        host = null
        current.dispose()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        val saved = Bundle()
        host?.saveState(saved)
        if (!saved.isEmpty) outState.putBundle(EDITOR_STATE, saved)
        else editorState?.let { outState.putBundle(EDITOR_STATE, it) }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        disposeHost()
        surfaceActions.forEach { it.close() }
        surfaceActions = emptyList()
        replacementNotice?.let { notice ->
            replacementNotice = null
            rebindReplacementNotice = null
            notice.dismiss()
        }
        owner.detach(attachment)
        super.onDestroy()
    }

    companion object { private const val EDITOR_STATE = "markdownEditResultEditor" }
}
