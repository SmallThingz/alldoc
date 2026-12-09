package app.smallthingz.alldoc.ui

import android.content.Context
import android.content.res.Configuration
import android.view.View
import app.smallthingz.alldoc.R
import smallthingz.ui.alldoc.AllDocHomeNavigation
import smallthingz.ui.components.NativeChoice

internal fun homeTabChoices(context: Context) = listOf(
    NativeChoice("recents", "Recents", context.getDrawable(R.drawable.ic_reader_history)?.mutate(), contentDescription = "Recents"),
    NativeChoice("library", "Library", context.getDrawable(R.drawable.ic_reader_description)?.mutate(), contentDescription = "Library"),
    NativeChoice("folders", "Folders", context.getDrawable(R.drawable.ic_reader_folder_open)?.mutate(), contentDescription = "Folders"),
)

/** UI-local intrinsic measurement only. No mounted view, focus target or action callback. */
internal class HomeTabMeasure {
    private var configuration: Configuration? = null
    private var width = 0
    private var selected = -1
    private var direction = -1
    private var height = 0

    fun height(context: Context, width: Int, selected: Int, rtl: Boolean): Int {
        if (width !in 1..View.MEASURED_SIZE_MASK || selected !in 0..2) return 0
        val direction = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        val config = context.resources.configuration
        if (height > 0 && this.width == width && this.selected == selected &&
            this.direction == direction && configuration == config) return height
        val choices = homeTabChoices(context)
        val measured = AllDocHomeNavigation.create(context, nativeSystemControlPalette(context)).use { tabs ->
            tabs.bind(choices, choices[selected].id)
            val viewport = AllDocHomeNavigation.scrollHost(context, tabs)
            viewport.layoutDirection = direction
            viewport.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            viewport.measuredHeight
        }
        configuration = Configuration(config)
        this.width = width
        this.selected = selected
        this.direction = direction
        height = measured
        return height
    }
}
