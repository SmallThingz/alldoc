package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.os.CancellationSignal
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.core.DocumentParser
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import app.smallthingz.alldoc.ui.nativePageAllSelection
import app.smallthingz.alldoc.ui.nativePageWordSelection
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FictionBookPictureSessionTest {
    @Test fun actualPngAndJpegKeepColorAndExactCopyAcrossOriginalDarkAndDetail() {
        for ((format, mime) in listOf(Bitmap.CompressFormat.PNG to "image/png", Bitmap.CompressFormat.JPEG to "image/jpeg")) {
            val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
            val bytes = try {
                bitmap.eraseColor(Color.MAGENTA)
                // Authored white must remain white on dark paper; authored black must
                // remain black in Original. Neither may acquire semantic text paint.
                for (y in 0 until 48) for (x in 32 until 64)
                    bitmap.setPixel(x, y, if (y < 24) Color.WHITE else Color.BLACK)
                ByteArrayOutputStream().also { assertTrue(bitmap.compress(format, 100, it)) }.toByteArray()
            }
                finally { bitmap.recycle() }
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val file = File.createTempFile("fb2-picture-", ".fb2", context.cacheDir)
            try {
                file.writeText("<FictionBook xmlns:l='http://www.w3.org/1999/xlink'><body><section><title><p>Title</p></title>" +
                    "<p>Before😀<image l:href='#photo'/>After</p><image l:href='#photo'/></section></body>" +
                    "<binary id='photo' content-type='$mime'>${Base64.getEncoder().encodeToString(bytes)}</binary></FictionBook>")
                val before = file.readBytes()
                val document = DocumentParser.parse(file)
                assertEquals(2, document.reflowPictures.size)
                assertArrayEquals(bytes, document.reflowPictures[0].image.bytes)
                assertSame(document.reflowPictures[0].image, document.reflowPictures[1].image)
                val signal = CancellationSignal()
                TextSession(file.name, "application/x-fictionbook+xml", document, signal).use { reader ->
                    val text = "Title\nBefore😀After"
                    assertEquals(text, reader.text(signal)); assertEquals(text, reader.bodyText(signal))
                    assertEquals(1, reader.pageCount(signal))
                    val page = reader.pageText(0, signal)
                    assertEquals(text, requireNotNull(nativePageAllSelection(0, page)).text)
                    val box = page.boxes.single { page.text.substring(it.start, it.end) == "After" }
                    val selection = requireNotNull(nativePageWordSelection(0, page,
                        PointF((box.left + box.right) / 2, (box.top + box.bottom) / 2)))
                    assertEquals("After", selection.text)
                    assertEquals(text.indexOf("After"), selection.startOffset)
                    val original = ThemeSettings(ReadingMode.ORIGINAL)
                    val dark = ThemeSettings(ReadingMode.ADAPTIVE, paper = false, tint = false)
                    val lightImage = reader.renderPage(0, 640, original, signal)
                    try {
                        val darkImage = reader.renderPage(0, 640, dark, signal)
                        try {
                            val detail = reader.renderRegion(0, PageRegion(0f, 0f, .5f, .5f, 640, 900), dark, signal)
                            try {
                                assertNotEquals(lightImage.getPixel(0, 0), darkImage.getPixel(0, 0))
                                assertEquals("Original paper", DocumentColors.palette(original).background, lightImage.getPixel(0, 0))
                                assertEquals("Dark paper", DocumentColors.palette(dark).background, darkImage.getPixel(0, 0))
                                assertEquals("Dark detail paper", DocumentColors.palette(dark).background, detail.getPixel(0, 0))
                                // At native640px width, the existing TextSession margin is32px.
                                // Locate both image rows using their positive colored left halves,
                                // then inspect the authored white/black right-half interiors.
                                fun magenta(pixel: Int) = Color.red(pixel) > 240 && Color.blue(pixel) > 240 && Color.green(pixel) < 15
                                val runs = ArrayList<IntRange>()
                                var first = -1
                                for (y in 0..lightImage.height) {
                                    val painted = y < lightImage.height && magenta(lightImage.getPixel(48, y))
                                    if (painted && first < 0) first = y
                                    if (!painted && first >= 0) { runs += first until y; first = -1 }
                                }
                                assertEquals("Both picture placements must be independently visible", 2, runs.size)
                                for (run in runs) {
                                    assertTrue("Positive authored-height witness", run.count() >= 40)
                                    for ((offset, wanted) in listOf(12 to Color.WHITE, 36 to Color.BLACK)) {
                                        val y = run.first + offset
                                        val color = lightImage.getPixel(80, y)
                                        assertEquals(255, Color.alpha(color))
                                        for (shift in listOf(0, 8, 16))
                                            assertTrue("Authored monochrome interior differs", kotlin.math.abs(
                                                (color ushr shift and 255) - (wanted ushr shift and 255)) <= 12)
                                        assertEquals("Authored white/black must survive dark mode", color, darkImage.getPixel(80, y))
                                        val enlarged = detail.getPixel(161, y * 2 + 1)
                                        for (shift in listOf(0, 8, 16, 24))
                                            assertTrue("Authored white/black detail changed", kotlin.math.abs(
                                                (color ushr shift and 255) - (enlarged ushr shift and 255)) <= 2)
                                    }
                                }
                                var witnesses = 0
                                var detailWitnesses = 0
                                for (y in 0 until lightImage.height) for (x in 0 until lightImage.width) {
                                    val color = lightImage.getPixel(x, y)
                                    if (Color.red(color) > 240 && Color.blue(color) > 240 && Color.green(color) < 15) {
                                        witnesses++
                                        assertEquals("Picture ink must not follow semantic text recoloring", color, darkImage.getPixel(x, y))
                                        if (x in 33..318 && y in 1..448 &&
                                            lightImage.getPixel(x - 1, y) == color && lightImage.getPixel(x + 1, y) == color &&
                                            lightImage.getPixel(x, y - 1) == color && lightImage.getPixel(x, y + 1) == color) {
                                            val zoom = detail.getPixel(x * 2 + 1, y * 2 + 1)
                                            assertTrue(kotlin.math.abs(Color.red(color) - Color.red(zoom)) <= 2)
                                            assertTrue(kotlin.math.abs(Color.green(color) - Color.green(zoom)) <= 2)
                                            assertTrue(kotlin.math.abs(Color.blue(color) - Color.blue(zoom)) <= 2)
                                            detailWitnesses++
                                        }
                                    }
                                }
                                assertTrue("Both authored pictures need positive actual pixels", witnesses >= 1000)
                                assertTrue("Detail must positively sample authored image interiors", detailWitnesses > 500)
                                assertEquals(text, reader.pageText(0, signal).text)
                                assertTrue(reader.info.warnings.isEmpty())
                            } finally { detail.recycle() }
                        } finally { darkImage.recycle() }
                    } finally { lightImage.recycle() }
                }
                assertArrayEquals(before, file.readBytes())
            } finally { file.delete() }
        }
    }
}
