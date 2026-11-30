package app.smallthingz.alldoc.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import app.smallthingz.alldoc.R
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.dsl.child
import smallthingz.ui.dsl.nativeView

internal fun Context.readerDp(value: Int): Int = (resources.displayMetrics.density * value + .5f).toInt()

/** Shared 48 dp action, with a label for accessibility and pointer tooltips. */
internal fun nativeReaderAction(context: Context, icon: Int, label: String, action: () -> Unit): ImageButton =
    nativeView(context, ::ImageButton) {
        setImageResource(icon)
        contentDescription = label
        tooltipText = label
        minimumWidth = context.readerDp(48)
        minimumHeight = context.readerDp(48)
        setBackgroundResource(android.R.drawable.list_selector_background)
        setOnClickListener { action() }
    }

internal fun nativeReaderHeader(context: Context, title: String, palette: NativeReaderPalette,
    onBack: (() -> Unit)? = null, onInfo: (() -> Unit)? = null): LinearLayout =
    nativeView(context, ::LinearLayout) {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.readerDp(56)
        background = AllDocAppearance.foregroundBackground(NativeControlStyle(palette).palette, palette.surface)
        onBack?.let { callback ->
            child(nativeReaderAction(context, R.drawable.ic_reader_back, "Back", callback),
                LinearLayout.LayoutParams(context.readerDp(48), context.readerDp(48))) {
                imageTintList = ColorStateList.valueOf(palette.content)
            }
        }
        child(nativeView(context, ::TextView) {
            text = title
            textSize = 16f
            setTextColor(palette.content)
            setSingleLine()
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(context.readerDp(8), 0, context.readerDp(8), 0)
            gravity = Gravity.CENTER_VERTICAL
            if (onInfo != null) {
                contentDescription = "File info"
                setOnClickListener { onInfo() }
            }
        }, LinearLayout.LayoutParams(0, context.readerDp(56), 1f))
    }

internal fun nativeReaderOverlayBackground(color: Int, radius: Float): GradientDrawable = GradientDrawable().apply {
    setColor(color)
    cornerRadius = radius
}
