package app.smallthingz.alldoc.ui

import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.DisplayMetrics
import android.view.View
import android.view.ViewGroup
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.SheetCellRange
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.state.SheetPosition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class NativeWorksheetColumnHeaderCacheTest {
    @Test fun repeatedDrawsAndSlotCollisionsKeepTheCurrentColumnTextAndWidth() = fixture { sheet ->
        // Prime column 281 before visiting column 25, which shares its slot but is too narrow for JV.
        sheet.bind(281)
        val jv = sheet.draw().first()
        assertEquals("JV", jv)
        assertSame(jv, sheet.draw().first())
        assertTrue(sheet.columnWidth(25) < sheet.referencePaint(sheet.normalSize).measureText("JV") + 6f * sheet.density)

        sheet.bind(25)
        val initial = sheet.draw()
        val z = initial.single { it == "Z" }
        val aa = initial.single { it == "AA" }
        repeat(3) {
            val drawn = sheet.draw()
            assertEquals(initial, drawn)
            assertSame(z, drawn.single { it == "Z" })
            assertSame(aa, drawn.single { it == "AA" })
        }

        sheet.bind(281)
        val returned = sheet.draw().first()
        assertEquals("JV", returned)
        assertNotSame(jv, returned)

        sheet.bind(SheetCellRange.MAX_COLUMNS - 1)
        val xfd = sheet.draw().last()
        assertEquals("XFD", xfd)
        assertSame(xfd, sheet.draw().last())
    }

    @Test fun widthIsReusedOnDrawAndMeasuredAgainAfterTypographyChanges() = fixture { sheet ->
        sheet.bind(25)
        val aa = sheet.draw().single { it == "AA" }
        val paint = requireNotNull(sheet.lastPaint)
        val normalGutter = sheet.expectedRowGutter(sheet.normalSize)
        assertEquals(normalGutter, sheet.view.headerSize.x, 0.01f)
        assertTrue(sheet.expectedRowGutter(sheet.largeSize) > normalGutter)

        // Change what a fresh measureText would return without taking a view invalidation path.
        // The real draw must still use the cached width, even if it reuses the same String.
        paint.textSize = sheet.largeSize
        try {
            assertTrue(sheet.columnWidth(26) < paint.measureText("AA") + 6f * sheet.density)
            assertSame(aa, sheet.draw().single { it == "AA" })
        } finally {
            paint.textSize = sheet.normalSize
        }

        sheet.bind(25, sheet.largeSize)
        assertFalse("AA must use the newly measured wider text", "AA" in sheet.draw())
        assertEquals(sheet.expectedRowGutter(sheet.largeSize), sheet.view.headerSize.x, 0.01f)
        sheet.bind(25)
        val restored = sheet.draw().single { it == "AA" }
        assertNotSame(aa, restored)
        assertEquals(normalGutter, sheet.view.headerSize.x, 0.01f)
    }

    @Test fun changingOnlyWeightRefreshesTheDrawnPaintAndCache() = fixture { sheet ->
        sheet.bind(25)
        val normal = sheet.draw()
        val ac = normal.single { it == "AC" }
        assertSame(ac, sheet.draw().single { it == "AC" })
        assertEquals(sheet.normalWeight, requireNotNull(sheet.lastPaint).typeface.weight)

        sheet.bind(25, weight = sheet.heavyWeight)
        val heavy = sheet.draw()
        val newAc = heavy.single { it == "AC" }
        val heavyPaint = requireNotNull(sheet.lastPaint)
        assertEquals(sheet.normalSize, heavyPaint.textSize, 0f)
        assertEquals(sheet.heavyWeight, heavyPaint.typeface.weight)
        assertNotSame(ac, newAc)
        assertSame(newAc, sheet.draw().single { it == "AC" })

        // AB's band straddles the two reference widths when the device font's advances differ enough.
        val normalWidth = sheet.referencePaint(sheet.normalSize).measureText("AB")
        val heavyWidth = sheet.referencePaint(sheet.normalSize, sheet.heavyWeight).measureText("AB")
        val labelRoom = sheet.columnWidth(27) - 6f * sheet.density
        assertEquals(heavyWidth, heavyPaint.measureText("AB"), 0.01f)
        assertEquals(normalWidth <= labelRoom, "AB" in normal)
        assertEquals(heavyWidth <= labelRoom, "AB" in heavy)
    }

    @Test fun configurationDispatchRefreshesHeadersAndViewportAtFixedBounds() = fixture { sheet ->
        sheet.bind(25)
        val aa = sheet.draw().single { it == "AA" }
        val view = sheet.view
        val resources = view.resources
        val originalAa = requireNotNull(sheet.aaPosition)
        val originalWidth = view.width
        val originalHeight = view.height
        val gutter = view.headerSize.x
        val heading = view.headingHeight
        val body = view.bodySize
        val originalDemand = requireNotNull(sheet.rasterDemand)
        val requestCount = sheet.requestCount
        val density = sheet.dispatchHigherDensity()
        assertSame(resources, view.resources)
        assertEquals(2f * sheet.density, density, 0.01f)
        val expectedGutter = sheet.expectedRowGutter(sheet.normalSize, density)
        val font = sheet.referencePaint(sheet.normalSize).fontMetrics
        val expectedHeading = maxOf(28f * density, font.descent - font.ascent + 8f * density)
        assertTrue(expectedGutter > gutter)
        assertTrue(expectedHeading > heading)
        assertEquals(originalWidth, view.width)
        assertEquals(originalHeight, view.height)
        assertEquals(expectedGutter, view.headerSize.x, 0.01f)
        assertEquals(expectedHeading, view.headingHeight, 0.01f)
        assertTrue(view.bodySize.width < body.width && view.bodySize.height < body.height)
        assertEquals(view.bodySize, sheet.notifiedViewport)
        assertEquals(density, sheet.notifiedDensity, 0f)
        assertEquals(requestCount + 1, sheet.requestCount)
        val demand = requireNotNull(sheet.rasterDemand)
        assertTrue(demand.scale > originalDemand.scale)
        assertTrue(demand.width < originalDemand.width && demand.height < originalDemand.height)
        assertNotSame(aa, sheet.draw().single { it == "AA" })
        val newAa = requireNotNull(sheet.aaPosition)
        assertEquals(expectedGutter + sheet.columnWidth(25, density) + sheet.columnWidth(26, density) / 2f,
            newAa.x, 0.01f)
        assertEquals(expectedHeading / 2f - (font.ascent + font.descent) / 2f, newAa.y, 0.01f)
        assertTrue(newAa.x > originalAa.x && newAa.y > originalAa.y)
    }

    private fun fixture(block: (Fixture) -> Unit) {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val sheet = Fixture(activity)
                try { block(sheet) } finally { sheet.close() }
            }
        }
    }

    private class Fixture(private val activity: ReaderTestActivity) {
        private val configured = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
            densityDpi = maxOf(densityDpi, activity.applicationContext.resources.configuration.densityDpi) + 1
        })
        private val metrics = DisplayMetrics().apply { setTo(configured.resources.displayMetrics) }
        private val fixtureAssets = configured.assets.also {
            check(it !== activity.assets && it !== activity.applicationContext.assets)
        }
        @Suppress("DEPRECATION")
        private val fixtureResources = object : Resources(fixtureAssets, metrics, Configuration(configured.resources.configuration)) {
            override fun getDisplayMetrics(): DisplayMetrics = metrics
        }
        private val context = object : ContextWrapper(activity) {
            override fun getResources(): Resources = fixtureResources
        }
        val view = NativeWorksheetView(context)
        val density = view.resources.displayMetrics.density
        val normalSize = 12f * density
        val largeSize = 36f * density
        val normalWeight = 500
        val heavyWeight = 900
        var notifiedViewport = WorksheetSize.Zero
            private set
        var notifiedDensity = 0f
            private set
        private val style = NativeWorksheetView.Style(Color.WHITE, Color.LTGRAY, Color.BLACK, Color.GRAY,
            Color.BLUE, normalSize, normalWeight)
        var rasterDemand: SheetViewport? = null
            private set
        var requestCount = 0
            private set
        private val actions = NativeWorksheetView.Actions(
            allowed = { true }, position = {}, request = { _, visible, _, _ ->
                rasterDemand = visible
                requestCount++
                null
            },
            viewport = { size, pixels -> notifiedViewport = size; notifiedDensity = pixels },
            settled = {}, direction = {}, tap = {}, reveal = { true }, select = { _, _, _ -> }, selection = { null },
            selectionAnchor = { null }, selectionFocus = { null }, textOpen = { false }, copy = { false },
            focus = {}, layout = { _, _ -> })
        private val rowCount = SheetCellRange.MAX_ROWS
        private val columnCount = SheetCellRange.MAX_COLUMNS
        private val geometry: SheetGeometry
        private val drawn = ArrayList<String>()
        var lastPaint: Paint? = null
            private set
        var aaPosition: WorksheetPoint? = null
            private set
        private val image = Bitmap.createBitmap((480 * density).roundToInt(), (180 * density).roundToInt(),
            Bitmap.Config.ARGB_8888)
        private val canvas = object : Canvas(image) {
            override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
                if (text.firstOrNull()?.isLetter() == true) {
                    drawn.add(text)
                    lastPaint = paint
                    if (text == "AA") aaPosition = WorksheetPoint(x, y)
                }
                super.drawText(text, x, y, paint)
            }
        }

        init {
            val normal = referencePaint(normalSize)
            val large = referencePaint(largeSize)
            val heavy = referencePaint(normalSize, heavyWeight)
            val normalAb = normal.measureText("AB")
            val heavyAb = heavy.measureText("AB")
            val abBand = if (abs(normalAb - heavyAb) >= 0.25f * density)
                (normalAb + heavyAb) / (2f * density) + 6f else 80f
            val edges = DoubleArray(columnCount + 1)
            for (column in 0 until columnCount) {
                val units = when (column) {
                    25 -> (normal.measureText("Z") + normal.measureText("JV")) / (2f * density) + 6f
                    26 -> (normal.measureText("AA") + large.measureText("AA")) / (2f * density) + 6f
                    27 -> abBand
                    else -> 80f
                }
                edges[column + 1] = edges[column] + units
            }
            geometry = SheetGeometry(SheetInfo(0, "Headers", rowCount, columnCount, 1, 1,
                edges.last(), rowCount * 28.0), columnEdges = edges)
            activity.setContentView(view, ViewGroup.LayoutParams(image.width, image.height))
            view.measure(View.MeasureSpec.makeMeasureSpec(image.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(image.height, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, image.width, image.height)
        }

        fun referencePaint(size: Float, weight: Int = normalWeight) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = size
            typeface = Typeface.create(Typeface.DEFAULT, weight, false)
        }

        fun expectedRowGutter(size: Float, pixels: Float = density) = maxOf(44f * pixels,
            referencePaint(size).measureText(rowCount.toString()) + 16f * pixels)

        fun dispatchHigherDensity(): Float {
            val config = Configuration(view.resources.configuration).apply { densityDpi = metrics.densityDpi * 2 }
            // Keep the View's Resources instance stable and change only the fixture's metrics.
            metrics.setTo(activity.createConfigurationContext(config).resources.displayMetrics)
            view.dispatchConfigurationChanged(config)
            return view.resources.displayMetrics.density
        }

        fun columnWidth(column: Int, pixels: Float = density) =
            ((geometry.columnEdge(column + 1) - geometry.columnEdge(column)) * pixels).toFloat()

        fun bind(column: Int, size: Float = normalSize, weight: Int = normalWeight) {
            view.bind(1L, geometry, SheetPosition(0, geometry.columnEdge(column)), null, null, null, null,
                true, false, null, false, style.copy(labelSize = size, labelWeight = weight), actions)
        }

        fun draw(): List<String> {
            drawn.clear()
            lastPaint = null
            aaPosition = null
            view.draw(canvas)
            return drawn.toList()
        }

        fun close() {
            view.release()
            image.recycle()
        }
    }
}
