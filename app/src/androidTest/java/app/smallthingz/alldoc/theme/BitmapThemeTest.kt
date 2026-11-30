package app.smallthingz.alldoc.theme

import android.graphics.Bitmap
import android.os.CancellationSignal
import android.os.OperationCanceledException
import app.smallthingz.alldoc.engine.PageRegion
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

internal fun bitmapThemeSettings(): List<ThemeSettings> =
    ReadingMode.entries.flatMap { mode ->
        ImageTreatment.entries.map { treatment ->
            ThemeSettings(mode, treatment, paperRoughness = 83, paper = true, tint = true)
        }
    }

internal fun bitmapStorage(bitmap: Bitmap): ByteArray =
    ByteBuffer.allocate(bitmap.byteCount).also { bitmap.copyPixelsToBuffer(it) }.array()

class BitmapThemeTest {
    @Test fun baseDetailAndPreviewPreserveStraightAndPremultipliedStorage() {
        for (premultiplied in listOf(false, true)) {
            val source = Bitmap.createBitmap(131, 129, Bitmap.Config.ARGB_8888)
            try {
                source.setPremultiplied(premultiplied)
                assertEquals(premultiplied, source.isPremultiplied)
                source.setPixels(IntArray(source.width * source.height) { index ->
                    when (index % 5) {
                        0 -> 0xfffafafa.toInt()
                        1 -> 0xff12141a.toInt()
                        2 -> 0x803a6050.toInt()
                        3 -> 0x01010101
                        else -> 0x004080c0
                    }
                }, 0, source.width, 0, 0, source.width, source.height)
                assertEquals(128, source.getPixel(2, 0) ushr 24)
                assertEquals(1, source.getPixel(3, 0) ushr 24)
                assertEquals(0, source.getPixel(4, 0) ushr 24)
                // Snapshot the actual stored bytes after Android has accepted the pixels.
                val original = bitmapStorage(source)
                val generation = source.generationId
                val region = PageRegion(.125f, .25f, .75f, .875f, source.width, source.height)
                val shadow = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ALPHA_8)
                try {
                    shadow.eraseColor(0x88000000.toInt())
                    val originalShadow = bitmapStorage(shadow)
                    for (settings in bitmapThemeSettings()) {
                        val signal = CancellationSignal()
                        val context = BitmapTheme.prepareContext(source, settings, signal)
                        assertSame(source, BitmapTheme.apply(source, settings, signal))
                        assertSame(source, BitmapTheme.apply(source, settings, signal, context = context, region = region))
                        assertSame(source, BitmapTheme.apply(source, settings, signal, shadow = shadow, pdfCover = true))
                    }
                    assertArrayEquals(originalShadow, bitmapStorage(shadow))
                } finally { shadow.recycle() }
                assertFalse(source.isRecycled)
                assertEquals(premultiplied, source.isPremultiplied)
                assertEquals(generation, source.generationId)
                assertArrayEquals(original, bitmapStorage(source))
            } finally { source.recycle() }
        }
    }

    @Test fun canceledCallsPreserveInput() {
        val source = Bitmap.createBitmap(65, 67, Bitmap.Config.ARGB_8888)
        try {
            val generation = source.generationId
            val signal = CancellationSignal().apply { cancel() }
            for (settings in bitmapThemeSettings()) {
                assertThrows(OperationCanceledException::class.java) { BitmapTheme.apply(source, settings, signal) }
                assertThrows(OperationCanceledException::class.java) { BitmapTheme.prepareContext(source, settings, signal) }
                assertThrows(OperationCanceledException::class.java) {
                    BitmapTheme.applyCapturingExactVectorContext(source, settings, signal)
                }
            }
            assertFalse(source.isRecycled)
            assertEquals(generation, source.generationId)
        } finally { source.recycle() }
    }

    @Test fun passThroughPreservesContextRegionAndShadowValidation() {
        val source = Bitmap.createBitmap(65, 67, Bitmap.Config.ARGB_8888)
        val wrongSizeShadow = Bitmap.createBitmap(64, 67, Bitmap.Config.ALPHA_8)
        try {
            val settings = ThemeSettings(ReadingMode.ADAPTIVE)
            val original = ThemeSettings(ReadingMode.ORIGINAL)
            val signal = CancellationSignal()
            val context = BitmapTheme.prepareContext(source, original, signal)
            for (y in 0 until context.height) for (x in 0 until context.width) {
                assertEquals(PixelTheme.Tile.KEEP, context.treatment(x, y))
            }
            assertThrows(IllegalArgumentException::class.java) {
                BitmapTheme.apply(source, settings, signal, context = context)
            }
            assertThrows(IllegalArgumentException::class.java) {
                BitmapTheme.apply(source, settings, signal, region = PageRegion(0f, 0f, 1f, 1f, 64, 67))
            }
            assertThrows(IllegalArgumentException::class.java) {
                BitmapTheme.apply(source, settings, signal, shadow = source)
            }
            assertThrows(IllegalArgumentException::class.java) {
                BitmapTheme.apply(source, settings, signal, shadow = wrongSizeShadow)
            }
            assertSame(source, BitmapTheme.apply(source, original, signal, shadow = wrongSizeShadow))
        } finally { wrongSizeShadow.recycle(); source.recycle() }
    }

    @Test fun immutableAndHardwareSourcesPassThrough() {
        val immutable = Bitmap.createBitmap(intArrayOf(0xfff0e0d0.toInt()), 1, 1, Bitmap.Config.ARGB_8888)
        try {
            assertFalse(immutable.isMutable)
            val hardware = requireNotNull(immutable.copy(Bitmap.Config.HARDWARE, false))
            try {
                assertEquals(Bitmap.Config.HARDWARE, hardware.config)
                for (source in listOf(immutable, hardware)) {
                    val generation = source.generationId
                    for (settings in bitmapThemeSettings()) {
                        val signal = CancellationSignal()
                        val context = BitmapTheme.prepareContext(source, settings, signal)
                        assertSame(source, BitmapTheme.apply(source, settings, signal, context = context))
                    }
                    assertEquals(generation, source.generationId)
                    assertFalse(source.isRecycled)
                }
            } finally { hardware.recycle() }
        } finally { immutable.recycle() }
    }
}
