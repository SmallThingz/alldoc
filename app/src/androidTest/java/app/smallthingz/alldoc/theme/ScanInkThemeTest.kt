package app.smallthingz.alldoc.theme

import android.graphics.Bitmap
import android.graphics.Color
import android.os.CancellationSignal
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class ScanInkThemeTest {
    @Test fun flattenedBlueInkAndPhotoKeepEveryStoredPixel() {
        val source = Bitmap.createBitmap(512, 256, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.WHITE)
        val blue = 0xff235d75.toInt()
        for (y in 61 until 77) for (x in 27 until 41)
            source.setPixel(x, y, DocumentColors.blend(-1, blue,
                if (y in 62 until 76 && x in 28 until 40) 255 else 128))
        val bytes = InstrumentationRegistry.getInstrumentation().context.assets.open("theme/office-photo.rgb").use { it.readBytes() }
        assertEquals(64 * 64 * 3, bytes.size)
        val photo = IntArray(64 * 64) { at -> Color.rgb(bytes[at * 3].toInt() and 255,
            bytes[at * 3 + 1].toInt() and 255, bytes[at * 3 + 2].toInt() and 255) }
        source.setPixels(photo, 0, 64, 320, 96, 64, 64)
        val original = requireNotNull(source.copy(Bitmap.Config.ARGB_8888, false))
        try {
            val storage = bitmapStorage(source)
            val generation = source.generationId
            val coverage = listOf(RasterRegion(0f, 0f, 1f, 1f))
            for (settings in bitmapThemeSettings()) {
                val signal = CancellationSignal()
                val context = BitmapTheme.prepareContext(source, settings, signal, coverage)
                assertSame(source, BitmapTheme.apply(source, settings, signal, coverage))
                assertSame(source, BitmapTheme.applySerial(source, settings, signal, context = context))
            }
            assertEquals(generation, source.generationId)
            assertArrayEquals(storage, bitmapStorage(source))
            assertTrue(source.sameAs(original)); assertFalse(source.isRecycled)
        } finally { original.recycle(); source.recycle() }
    }
}
