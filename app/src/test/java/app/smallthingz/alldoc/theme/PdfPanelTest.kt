package app.smallthingz.alldoc.theme

import javax.imageio.ImageIO
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class PdfPanelTest {
    private val width = 396
    private val height = 512
    private val theme = PixelTheme(ThemeSettings(ReadingMode.ADAPTIVE))

    private fun page(): IntArray {
        val chart = javaClass.getResourceAsStream("/scan-paper/word-inline-chart.png").use { ImageIO.read(it) }
        return IntArray(width * height) { i ->
            val x = i % width - 29
            val y = i / width - 71
            if (x in 0 until 210 && y in 0 until 119) chart.getRGB(x * chart.width / 210, y * chart.height / 119) else -1
        }
    }

    private fun panel(page: IntArray, onRead: () -> Unit = {}, cancel: () -> Unit = {}, cover: Boolean = false): PdfPanel? {
        val probe = PdfPanel.Probe(width, height, cover)
        val band = IntArray(width * 64)
        for (top in 0 until height step 64) {
            val rows = minOf(64, height - top)
            page.copyInto(band, 0, top * width, (top + rows) * width)
            probe.scan(band, top, rows, cancel)
        }
        return probe.finish(band, theme, cancel) { x, y, w, h, out ->
            onRead()
            for (dy in 0 until h) page.copyInto(out, dy * w, (y + dy) * width + x, (y + dy) * width + x + w)
        }
    }

    @Test fun chartAndClippedDetailUseTheSameMaskAndKeepTheExteriorSheetAdaptive() {
        val page = page()
        var reads = 0
        val panel = requireNotNull(panel(page, { reads++ }))
        assertEquals(1, reads)
        assertEquals(listOf(29, 71, 239, 190), listOf(panel.left, panel.top, panel.right, panel.bottom))
        val skipped = LongArray(width)
        val known = LongArray(width) { -1 }
        assertTrue(panel.exclude(64, 64, width, skipped, known))
        assertTrue(PixelTheme.marked(skipped, 7 * width + 29))
        assertFalse(PixelTheme.marked(known, 7 * width + 29))
        assertFalse(PixelTheme.marked(skipped, 7 * width + 28))
        assertTrue(PixelTheme.marked(known, 7 * width + 28))

        val row = page.copyOfRange(100 * width, 101 * width)
        fun marked(xs: IntArray): List<Boolean> {
            val mask = LongArray((xs.size + 63) / 64)
            panel.markRow(mask, IntArray(xs.size) { row[xs[it]] }, 0, xs, 100, panel.columns(xs))
            return xs.indices.map { PixelTheme.marked(mask, it) }
        }
        val whole = marked(IntArray(width) { it })
        assertFalse(whole[28]); assertTrue(whole[29]); assertTrue(whole[238]); assertFalse(whole[239])
        val zoom = IntArray(256) { 24 + it / 4 }
        assertEquals(zoom.map { whole[it] }, marked(zoom))
    }

    @Test fun brokenRimPartialOpacityAndOverBudgetCropKeepOrdinaryTreatment() {
        assertNull(panel(page().also { it[71 * width + 82] = 0xffab1923.toInt() }))
        assertNull(panel(page().also { it[0] = 0xfeffffff.toInt() }, { fail("translucent page read a crop") }))
        val oversized = IntArray(width * height) { i ->
            if (i % width in 30..360 && i / width in 60..260) 0xfff7f8f4.toInt() else -1
        }
        assertNull(panel(oversized, { fail("crop exceeds single-band allowance") }))
    }

    @Test fun coverAllowsSampledPaperOnlyAtCornerIntersections() {
        val source = page()
        val corners = source.clone().also { it[71 * width + 29] = -1; it[189 * width + 29] = -1 }
        assertNull(panel(corners))
        val actual = requireNotNull(panel(corners, cover = true))
        assertEquals(listOf(29, 71, 239, 190), listOf(actual.left, actual.top, actual.right, actual.bottom))
        for ((x, y) in listOf(82 to 71, 29 to 100, 30 to 71, 30 to 102)) {
            assertNull("noncorner gap at $x,$y", panel(corners.clone().also { it[y * width + x] = -1 }, cover = true))
        }
        assertNull(panel(source.also { it[71 * width + 82] = -1 }, cover = true))
    }

    @Test fun cancellationDuringRimVerificationPropagates() {
        var read = false
        assertThrows(CancellationException::class.java) {
            panel(page(), { read = true }, { if (read) throw CancellationException() })
        }
    }
}
