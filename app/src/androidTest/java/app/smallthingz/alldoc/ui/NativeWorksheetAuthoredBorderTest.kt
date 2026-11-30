package app.smallthingz.alldoc.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.util.DisplayMetrics
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import androidx.core.graphics.ColorUtils
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.engine.DocumentEngine
import app.smallthingz.alldoc.engine.SheetCellRange
import app.smallthingz.alldoc.engine.SheetFrame
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.engine.nativeSheetRaster
import app.smallthingz.alldoc.render.DocRenderCore
import app.smallthingz.alldoc.state.SheetPosition
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.security.MessageDigest
import kotlin.math.ceil
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeWorksheetAuthoredBorderTest {
    private val original = ThemeSettings(ReadingMode.ORIGINAL)
    private val blue = Color.rgb(0, 90, 193)

    @Test fun selectedBorderStaysVisibleAcrossMatchingBlueAndPaperCells() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "selection-border-controls.xlsx"
        val bytes = instrumentation.context.assets.open("office/$name").use { it.readBytes() }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals("cc8f39019739d966806bab4c0f45ae3bc8162b34e4c7f197a1bbb1625cb362cb", hash)
        DocRenderCore.configure(context)
        val file = File.createTempFile("selection-border-", ".xlsx", context.cacheDir)
        try {
            file.writeBytes(bytes)
            val signal = CancellationSignal()
            DocumentEngine.open(context, ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY),
                name, "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", signal).use { session ->
                val sheet = requireNotNull(session.workbook(signal)).sheets.single()
                assertEquals("Border controls", sheet.name)
                assertFalse(sheet.showGridlines)
                assertFalse(sheet.showHeadings)
                val geometry = requireNotNull(session.sheetGeometry(sheet.index, signal))
                // Leave room for the selection gutter beyond C2 and its adjacent underlay.
                val viewport = SheetViewport(sheet.index, 0.0, 0.0, 2.0,
                    ceil(2 * geometry.columnEdge(3) + 40).toInt(), ceil(2 * geometry.rowEdge(3) + 40).toInt()).checked()
                val raster = requireNotNull(session.nativeSheetRaster).renderSheetWithOriginal(
                    viewport, original, signal, admitted = null, onOriginal = null)
                try {
                    assertEquals(viewport.width, raster.width)
                    assertEquals(viewport.height, raster.height)
                    checkSelection(geometry, SheetFrame(raster, viewport))
                } finally { raster.recycle() }
            }
        } finally { file.delete() }
    }

    private fun checkSelection(geometry: SheetGeometry, frame: SheetFrame) {
        val viewport = frame.viewport
        val pose = SheetPosition(viewport.sheet)
        val edge = geometry.rowEdge(2) * viewport.scale
        val middle = edge.roundToInt()
        assertEquals("B2/B3 and C2/C3 must meet on an integral raster edge", middle.toDouble(), edge, .0001)
        // Each strip spans +/-6 dp about the bottom of row 2. Its x interval excludes
        // both grips, cell corners and the vertical seam between the two fill colors.
        fun strip(column: Int): Rect {
            val left = geometry.columnEdge(column) * viewport.scale
            val width = geometry.columnEdge(column + 1) * viewport.scale - left
            return Rect(ceil(left + width * .25).toInt(), middle - 12,
                (left + width * .75).toInt(), middle + 13).also {
                assertTrue("A substantial straight segment is required", it.width() >= 32)
                assertTrue(Rect(0, 0, viewport.width, viewport.height).contains(it))
            }
        }
        val strips = listOf(strip(2) to Color.WHITE, strip(1) to blue)
        fun samples(bitmap: Bitmap, box: Rect) = IntArray(box.width() * box.height()).also {
            bitmap.getPixels(it, 0, box.width(), box.left, box.top, box.width(), box.height())
        }
        val nativeBands = strips.map { (box, _) -> samples(frame.bitmap, box) }
        for ((index, probe) in strips.withIndex()) {
            val (box, fill) = probe
            assertTrue("Native Original raster must be uniformly authored at $box",
                nativeBands[index].all { it == fill })
        }

        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val context = ContextThemeWrapper(activity, 0).apply {
                    applyOverrideConfiguration(Configuration().apply { densityDpi = DisplayMetrics.DENSITY_XHIGH })
                }
                val view = NativeWorksheetView(context)
                val density = view.resources.displayMetrics.density
                assertEquals(viewport.scale, worksheetScale(pose.zoom, density.toDouble()), 0.0)
                val colors = DocumentColors.palette(original)
                assertEquals("The blue fixture matches the Original selection ink", blue, colors.link)
                assertEquals("Original document paper is opaque white", Color.WHITE, colors.background)
                val style = NativeWorksheetView.Style(colors.background,
                    ColorUtils.blendARGB(colors.background, colors.foreground, .08f), colors.foreground,
                    ColorUtils.blendARGB(colors.background, colors.foreground, .3f), colors.link,
                    12f * view.resources.displayMetrics.scaledDensity, 500)
                var selected: SheetCellRange? = null
                var anchor: SheetCellRange? = null
                var focus: SheetCellRange? = null
                val actions = NativeWorksheetView.Actions(allowed = { true }, position = { assertEquals(pose, it) },
                    request = { _, _, _, _ -> frame }, viewport = { _, _ -> }, settled = {}, direction = {},
                    tap = {}, reveal = { true }, select = { range, first, last ->
                        selected = range
                        anchor = first
                        focus = last
                    }, selection = { selected }, selectionAnchor = { anchor }, selectionFocus = { focus },
                    textOpen = { false }, copy = { false }, focus = {}, layout = { _, _ -> })
                fun layoutView() {
                    view.measure(View.MeasureSpec.makeMeasureSpec(viewport.width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(viewport.height, View.MeasureSpec.EXACTLY))
                    view.layout(0, 0, viewport.width, viewport.height)
                    assertEquals(pose, view.currentPosition)
                    assertEquals(WorksheetPoint(0f, 0f), view.headerSize)
                }
                val image = Bitmap.createBitmap(viewport.width, viewport.height, Bitmap.Config.ARGB_8888)
                try {
                    activity.setContentView(view, ViewGroup.LayoutParams(viewport.width, viewport.height))
                    view.bind(1L, geometry, pose, frame, null, null, null, true, false, null, false, style, actions)
                    fun capture(): List<IntArray> {
                        layoutView()
                        image.eraseColor(Color.TRANSPARENT)
                        view.draw(Canvas(image))
                        return strips.map { (box, _) -> samples(image, box) }
                    }
                    val before = capture()
                    for ((index, probe) in strips.withIndex()) {
                        assertTrue("Unselected view underlay at ${probe.first}", before[index].all { it == probe.second })
                    }
                    fun perform(label: String) {
                        val node = requireNotNull(view.createAccessibilityNodeInfo()) {
                            "Mounted worksheet must expose accessibility actions for $label"
                        }
                        try {
                            val action = node.actionList.single { it.label == label }
                            assertTrue(label, view.performAccessibilityAction(action.id, null))
                        } finally { node.recycle() }
                        layoutView()
                    }
                    perform("Select first visible cell")
                    perform("Move selected cell right")
                    perform("Move selected cell down")
                    perform("Extend selection right")
                    assertEquals(SheetCellRange(pose.sheet, 1, 1, 1, 2), selected)
                    val marked = capture()
                    perform("Clear cell selection")
                    assertNull(selected)
                    val cleared = capture()
                    for ((index, probe) in strips.withIndex()) {
                        val box = probe.first
                        assertArrayEquals("Clear must restore the exact baseline at $box", before[index], cleared[index])
                        for (y in middle + 2 until box.bottom) for (x in box.left until box.right) {
                            val i = (y - box.top) * box.width() + x - box.left
                            assertEquals("Selected exterior at ($x,$y)", before[index][i], marked[index][i])
                        }
                    }
                    // Qualify the ordinary link stripe before testing the inward stripe over matching blue.
                    for ((index, probe) in strips.withIndex()) {
                        val (box, fill) = probe
                        val onPaper = fill == Color.WHITE
                        if (!onPaper) {
                            assertBlueBandVisibility(box, middle, nativeBands[index], marked[index])
                        }
                        val offsets = if (onPaper) -2..1 else -4..-3
                        val ink = if (onPaper) colors.link else colors.background
                        val stripe = if (onPaper) "Original link on paper" else "Inward paper on blue"
                        for (dy in offsets) for (x in box.left until box.right) {
                            val column = x - box.left
                            val i = (middle + dy - box.top) * box.width() + column
                            assertEquals("$stripe at ($x,${middle + dy})", ink, marked[index][i])
                            if (!onPaper) {
                                assertTrue("Inward stripe must contrast with selected interior at x=$x",
                                    ColorUtils.calculateContrast(ink, marked[index][column]) >= 3.0)
                            }
                        }
                    }
                } finally { view.release(); image.recycle() }
            }
        }
    }

    private fun assertBlueBandVisibility(box: Rect, edge: Int, native: IntArray, selected: IntArray) {
        val width = box.width()
        var maxContrast = 0.0
        var peak = 0
        for (i in selected.indices) {
            val contrast = ColorUtils.calculateContrast(selected[i], native[i])
            if (contrast > maxContrast) {
                maxContrast = contrast
                peak = i
            }
        }
        fun rgb(color: Int) = "#%06X".format(color and 0xffffff)
        val centerColumn = width / 2
        val profile = (box.top until box.bottom).joinToString { y ->
            val i = (y - box.top) * width + centerColumn
            "${y - edge}=${rgb(selected[i])}"
        }
        val diagnostic = "Blue band $box maxContrast=$maxContrast at (${box.left + peak % width},${box.top + peak / width}) " +
            "native=${rgb(native[peak])} selected=${rgb(selected[peak])}; " +
            "selected RGB by edge offset at x=${box.left + centerColumn}: $profile"
        Log.i("WorksheetBorderTest", diagnostic)
        assertTrue("Expected at least 3:1 contrast somewhere in the blue band. $diagnostic", maxContrast >= 3.0)
    }
}
