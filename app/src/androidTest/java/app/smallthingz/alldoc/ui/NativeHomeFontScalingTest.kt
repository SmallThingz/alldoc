package app.smallthingz.alldoc.ui

import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextStyle
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class NativeHomeFontScalingTest {
    @SdkSuppress(minSdkVersion = 34)
    @Test fun defaultCoverCaptionsAndColumnsFollowSharedNonlinearTypography() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val base = instrumentation.targetContext
            val originalFontScale = base.resources.configuration.fontScale
            for (fontScale in listOf(1f, 2f)) {
                val context = base.createConfigurationContext(Configuration(base.resources.configuration).apply {
                    this.fontScale = fontScale
                })
                assertEquals("The local context must honor the requested font scale",
                    fontScale, context.resources.configuration.fontScale, 0f)
                val reference = NativeText(context, nativeSystemControlPalette(context),
                    NativeTextStyle(14f, lineHeightSp = 20f))
                if (fontScale == 2f) {
                    assertTrue("The independent shared text reference must exercise nonlinear scaling",
                        reference.textSize < 14f * context.resources.displayMetrics.density * fontScale)
                }
                val items = List(6) { index ->
                    NativeHomeItem("scaled-cover-$index", "Annual review notes.md", NativeHomeKind.COVER)
                }
                for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                    val collection = NativeHomeCollectionView(context, true)
                    try {
                        collection.layoutDirection = direction
                        // Exercise production defaults; do not inject computed pixel metrics.
                        collection.bind(items, true, { true }, NativeHomeColors(Color.BLACK, Color.DKGRAY,
                            Color.BLUE, Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE),
                            0, { _, _ -> true }, {}, { false })
                        val width = (408 * context.resources.displayMetrics.density).roundToInt()
                        val height = (700 * context.resources.displayMetrics.density).roundToInt()
                        repeat(2) {
                            collection.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                            collection.layout(0, 0, width, height)
                        }
                        val manager = collection.layoutManager as StaggeredGridLayoutManager
                        assertEquals("408dp should retain two usable columns at 200%, rather than the linear-scaling single column",
                            if (fontScale == 1f) 3 else 2, manager.spanCount)
                        val row = requireNotNull(collection.findViewHolderForAdapterPosition(0)).itemView
                        val title = requireNotNull(row.findViewWithTag<TextView>("document-title"))
                        assertEquals("Default captions must match the existing shared text control",
                            reference.textSize, title.textSize, 0.001f)
                        // Home retains its existing roundToInt pixel contract; NativeText uses ceil.
                        assertEquals("Proportional leading may differ only by the established rounding rule",
                            reference.lineHeight.toFloat(), title.lineHeight.toFloat(), 1f)
                        assertEquals("Annual review notes", title.text.toString())
                        assertEquals("Annual review notes.md, Markdown document", row.contentDescription.toString())
                        assertEquals("Annual review notes.md", row.tooltipText.toString())
                        val layout = requireNotNull(title.layout)
                        assertTrue(layout.lineCount in 1..2)
                        assertEquals("The complete synthetic caption remains readable", 0,
                            layout.getEllipsisCount(layout.lineCount - 1))
                        assertEquals(title.text.length, layout.getLineVisibleEnd(layout.lineCount - 1))
                        val bounds = Rect(0, 0, title.width, title.height)
                        (row as ViewGroup).offsetDescendantRectToMyCoords(title, bounds)
                        assertTrue(bounds.left >= 0 && bounds.right <= row.width)
                        assertTrue(bounds.top >= 0 && bounds.bottom <= row.height)
                    } finally {
                        collection.release()
                    }
                }
            }
            assertEquals("The fixture must not alter the application's font configuration",
                originalFontScale, base.resources.configuration.fontScale, 0f)
        }
    }
}
