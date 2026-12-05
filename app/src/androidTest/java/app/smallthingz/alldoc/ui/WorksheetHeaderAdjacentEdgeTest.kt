package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import android.view.ViewGroup
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.render.WorkbookWire
import app.smallthingz.alldoc.state.SheetPosition
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorksheetHeaderAdjacentEdgeTest {
    @Test fun wireEdgesKeepUpperBoundAndProgressForBothAxes() {
        val rows = doubleArrayOf(0.0, 0.0, 12.0, 12.0, 12.25, 12.5, 40.0, 40.0)
        val columns = doubleArrayOf(0.0, 80.0, 80.0, 80.0, 81.0, 145.0)
        val wire = JSONObject().put("rowEdges", JSONArray(rows.toList()))
            .put("columnEdges", JSONArray(columns.toList()))
        val info = SheetInfo(0, "Hidden bands", rows.lastIndex, columns.lastIndex, 1, 1, columns.last(), rows.last())
        val sheet = SheetGeometry(info, WorkbookWire.edges(wire, "rowEdges", info.rowCount, info.height),
            WorkbookWire.edges(wire, "columnEdges", info.columnCount, info.width))

        fun checkAxis(edges: DoubleArray, read: (Double) -> Int, hinted: (Double, Int) -> Int) {
            val count = edges.lastIndex
            fun expected(target: Double): Int = if (!target.isFinite()) 0 else
                edges.indexOfLast { it <= target }.coerceIn(0, count - 1)
            val targets = edges.flatMap { listOf(Math.nextDown(it), it, Math.nextUp(it)) } +
                listOf(-1.0, Double.MAX_VALUE, Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY)
            for (target in targets) {
                assertEquals(expected(target), read(target))
                for (hint in -1..count) assertEquals("target=$target hint=$hint", expected(target), hinted(target, hint))
            }
            for (index in 0 until count) {
                val start = edges[index]
                val end = edges[index + 1]
                val lowZoom = worksheetScale(.25f, 2.625).toFloat()
                val highZoom = worksheetScale(32f, 8.0).toFloat()
                for (minimum in doubleArrayOf(0.0, end - start, 12f * 2.625f / lowZoom.toDouble(),
                    16f * 8f / highZoom.toDouble(), Double.MAX_VALUE, Double.POSITIVE_INFINITY, Double.NaN)) {
                    val target = max(end, start + minimum)
                    val next = worksheetHeaderNext(index, start, end, minimum) { hinted(it, index + 1) }
                    assertEquals(max(index + 1, expected(target)), next)
                    assertTrue(next in index + 1..count)
                }
            }
        }
        checkAxis(rows, sheet::rowAt, sheet::rowAt)
        checkAxis(columns, sheet::columnAt, sheet::columnAt)
    }

    @Test fun uniformDivisionSurvivesRoundedEdgesAndDenseJumps() {
        val info = SheetInfo(0, "Uniform", 64, 64, 1, 1, 44.8, 44.8)
        val sheet = SheetGeometry(info, rowHeight = .7, columnWidth = .7)
        // At the third multiplied edge the historical floor(position / .7) is still 2.
        val edge = sheet.rowEdge(3)
        assertEquals(2, sheet.rowAt(edge, 3))
        assertEquals(2, sheet.columnAt(edge, 3))
        for (index in 0 until 64) {
            val boundary = sheet.columnEdge(index + 1)
            for (target in doubleArrayOf(Math.nextDown(boundary), boundary, Math.nextUp(boundary))) {
                val expected = floor(target / .7).toInt().coerceIn(0, 63)
                assertEquals(expected, sheet.rowAt(target, index + 1))
                assertEquals(expected, sheet.columnAt(target, index + 1))
            }
        }
        // 1.5 + .2 lies below the multiplied edge 17 * .1, but division rounds to cell 17.
        val tenths = SheetGeometry(info.copy(width = 6.4, height = 6.4), rowHeight = .1, columnWidth = .1)
        assertTrue(tenths.columnEdge(15) + .2 < tenths.columnEdge(17))
        assertEquals(17, worksheetHeaderNext(15, tenths.columnEdge(15), tenths.columnEdge(16), .2) { tenths.columnAt(it, 16) })
        assertEquals(17, worksheetHeaderNext(15, tenths.rowEdge(15), tenths.rowEdge(16), .2) { tenths.rowAt(it, 16) })
        for (target in doubleArrayOf(Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY)) {
            assertEquals(0, tenths.rowAt(target, 16))
            assertEquals(0, tenths.columnAt(target, 16))
        }
        val dense = SheetGeometry(info.copy(width = 16.0, height = 16.0), rowHeight = .25, columnWidth = .25)
        assertEquals(40, worksheetHeaderNext(0, 0.0, .25, 10.0) { dense.columnAt(it, 1) })
        assertEquals(40, worksheetHeaderNext(0, 0.0, .25, 10.0) { dense.rowAt(it, 1) })
        assertEquals(64, worksheetHeaderNext(63, 15.75, 16.0, 10.0) { dense.rowAt(it, 64) })
    }

    private data class Mark(val label: String?, val x: Float, val y: Float, val right: Float = x, val bottom: Float = y)

    @Test fun mountedExplicitHeadersKeepOrderedLabelsAndRulesAcrossHiddenRuns() {
        val rows = 16_384
        val columns = 512
        val info = SheetInfo(0, "Headers", rows, columns, rows, columns, columns * 80.0, rows * 28.0)
        val uniform = SheetGeometry(info, rowHeight = 28.0, columnWidth = 80.0)
        val explicit = SheetGeometry(info, DoubleArray(rows + 1) { it * 28.0 }, DoubleArray(columns + 1) { it * 80.0 })
        // Real import shape: edge 1 through edge 12,001 coincide. Hide two columns after A as well.
        val rowEdges = DoubleArray(rows + 1) { if (it == 0) 0.0 else max(1, it - 12_000) * 28.0 }
        val colEdges = DoubleArray(columns + 1) { if (it == 0) 0.0 else max(1, it - 2) * 80.0 }
        val hidden = SheetGeometry(info.copy(width = colEdges.last(), height = rowEdges.last()), rowEdges, colEdges)
        assertEquals(12_001, hidden.rowAt(28.0, 1))
        assertEquals(3, hidden.columnAt(80.0, 1))

        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val view = NativeWorksheetView(activity)
                val density = view.resources.displayMetrics.density
                val width = (480 * density).roundToInt()
                val height = (320 * density).roundToInt()
                val style = NativeWorksheetView.Style(Color.WHITE, Color.LTGRAY, Color.BLACK, Color.GRAY, Color.BLUE, 12f * density, 500)
                val actions = NativeWorksheetView.Actions(allowed = { true }, position = {}, request = { _, _, _, _ -> null },
                    viewport = { _, _ -> }, settled = {}, direction = {}, tap = {}, reveal = { true }, select = { _, _, _ -> },
                    selection = { null }, selectionAnchor = { null }, selectionFocus = { null }, textOpen = { false },
                    copy = { false }, focus = {}, layout = { _, _ -> })
                val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                try {
                    activity.setContentView(view, ViewGroup.LayoutParams(width, height))
                    view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    view.layout(0, 0, width, height)
                    val marks = mutableListOf<Mark>()
                    val canvas = object : Canvas(image) {
                        override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
                            marks.add(Mark(text, x, y))
                            super.drawText(text, x, y, paint)
                        }
                        override fun drawLine(startX: Float, startY: Float, stopX: Float, stopY: Float, paint: Paint) {
                            if (paint.color == style.outline) marks.add(Mark(null, startX, startY, stopX, stopY))
                            super.drawLine(startX, startY, stopX, stopY, paint)
                        }
                    }
                    fun draw(sheet: SheetGeometry, pose: SheetPosition): List<Mark> {
                        view.bind(1L, sheet, pose, null, null, null, null, true, false, null, false, style, actions)
                        marks.clear()
                        view.draw(canvas)
                        return marks.toList()
                    }
                    val origin = SheetPosition(0)
                    val ordinary = draw(uniform, origin)
                    assertTrue(ordinary.any { it.label == "B" } && ordinary.any { it.label == "2" })
                    assertTrue(ordinary.any { it.label == null && it.x == it.right && it.y < it.bottom })
                    assertTrue(ordinary.any { it.label == null && it.y == it.bottom && it.x < it.right })
                    assertEquals(ordinary, draw(explicit, origin))
                    val expected = ordinary.map { mark ->
                        val label = mark.label
                        when {
                            label == null || label == "A" || label == "1" -> mark
                            label.first().isDigit() -> mark.copy(label = (label.toInt() + 12_000).toString())
                            else -> mark.copy(label = worksheetColumn(label.single() - 'A' + 2))
                        }
                    }
                    assertEquals(expected, draw(hidden, origin))
                    val panned = SheetPosition(0, 163.25, 86.5, 1.375f)
                    val pannedUniform = draw(uniform, panned)
                    assertTrue(pannedUniform.isNotEmpty() && pannedUniform != ordinary)
                    assertEquals(pannedUniform, draw(explicit, panned))
                } finally {
                    view.release()
                    image.recycle()
                }
            }
        }
    }
}
