package app.smallthingz.alldoc.ui

import smallthingz.ui.scroll.NativeScrollIndicatorScrollView
import smallthingz.ui.reverb.ReverbDesign

import android.content.Context
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.AppAppearance
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.components.NativeBackdropStyle
import smallthingz.ui.components.NativeUiAppearance
import smallthingz.ui.controls.textSurfaceRange
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.components.NativeMaterialButtonStyle
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextRole
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.dsl.nativeView

/** Optional access remains dismissible while permission settings are open or unavailable. */
internal class NativeReaderAccessRoute(
    private val context: Context,
    private val access: ReaderAccessModel,
    private val onRequest: () -> Unit,
    private val onSkip: () -> Unit,
    private val appTheme: () -> AppTheme = { AppTheme.SYSTEM },
    private val appAppearance: () -> AppAppearance = { AppAppearance(appTheme()) },
) : NativeReaderRoute {
    private var active = false
    private var disposed = false
    private var pagePalette: NativeReaderPalette? = null
    private var pageBackdrops: NativeBackdropStyle? = null
    private val density = context.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density + .5f).toInt()
    private val initialPalette = nativeSystemControlPalette(context)
    private val icon = nativeView(context, ::ImageView) {
        setImageDrawable(AllDocAppearance.foregroundIcon(this,
            context.getDrawable(R.drawable.ic_reader_storage)?.mutate(), initialPalette))
        scaleType = ImageView.ScaleType.FIT_CENTER
        imageTintList = ColorStateList.valueOf(initialPalette.accent)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val title = NativeText(context, initialPalette,
        NativeTextStyle(sizeSp = 28f, lineHeightSp = 36f)).apply {
        text = context.getString(R.string.library_access_title)
        gravity = Gravity.CENTER
        ViewCompat.setAccessibilityHeading(this, true)
    }
    private val description = NativeText(context, initialPalette,
        NativeTextStyle(sizeSp = 16f, lineHeightSp = 24f, letterSpacingSp = .5f), NativeTextRole.MUTED).apply {
        gravity = Gravity.CENTER
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val allow = readerAction(context, "Allow device access", initialPalette, primary = true,
        style = NativeMaterialButtonStyle(24, minimumHeightDp = 48)) {
        val state = access.state.value
        if (active && !disposed && state.ready && !state.requesting && !state.granted) onRequest()
    }
    private val skip = readerAction(context, "Not now", initialPalette.copy(content = initialPalette.accent)) {
        if (active && !disposed) onSkip()
    }
    private val content = nativeView(context, ::LinearLayout) {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(28), dp(28), dp(28), dp(28))
        addView(icon, LinearLayout.LayoutParams(dp(56), dp(56)))
        addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(20) })
        addView(description, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        addView(allow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(24) })
        addView(skip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    override val view: NativeScrollIndicatorScrollView = nativeView(context, ::NativeScrollIndicatorScrollView) {
        isFillViewport = true
        addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    internal fun applyPagePalette(palette: NativeReaderPalette,
        appearance: NativeUiAppearance = ReverbDesign.appearance) {
        if (pagePalette == palette && pageBackdrops == appearance.backdrops) return
        // Access uses the app background role. Keep that fill in both paper states.
        val background = NativeReaderTheme.background(context, palette.copy(surface = palette.background),
            appearance = appearance)
        view.background = background
        val painted = (background as? NoiseDrawable)?.paintedTextSurface ?: textSurfaceRange(palette.background)
        view.bindIndicatorUnderlay(painted)
        pagePalette = palette
        pageBackdrops = appearance.backdrops
    }

    override fun bind(active: Boolean) {
        if (disposed) return
        this.active = active
        val palette = NativeReaderTheme.palette(context, appAppearance())
        val controls = NativeControlStyle(palette).palette
        applyPagePalette(palette)
        view.bindIndicator(controls, ReverbDesign.appearance.scrollIndicator)
        AllDocAppearance.bindForegroundIcon(icon.drawable, controls)
        icon.imageTintList = ColorStateList.valueOf(palette.accent)
        title.applyPalette(controls)
        description.applyPalette(controls)
        val state = access.state.value
        description.text = state.message ?: "Find documents across this device."
        allow.bindReaderAction(controls, if (state.requesting) "Opening settings…" else "Allow device access",
            active && state.ready && !state.requesting && !state.granted, primary = true)
        skip.bindReaderAction(controls, enabled = active, ink = if (active) controls.accent else controls.muted)
    }

    override fun canPredictBack(): Boolean = true

    override fun dispose() {
        if (disposed) return
        disposed = true
        active = false
        allow.close()
        skip.close()
    }
}
