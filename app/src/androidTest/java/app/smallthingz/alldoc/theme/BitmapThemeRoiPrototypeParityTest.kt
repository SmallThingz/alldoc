package app.smallthingz.alldoc.theme

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.CancellationSignal
import android.os.OperationCanceledException
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BitmapThemeRoiPrototypeParityTest {
    @Test fun admittedAndWholePathsReturnTheOriginalParent() {
        val source = Bitmap.createBitmap(768, 769, Bitmap.Config.ARGB_8888)
        try {
            source.eraseColor(0xffe7ddce.toInt())
            source.setPixel(650, 100, 0x8040627e.toInt())
            val admitted = listOf(Rect(0, 0, 512, 512), Rect(512, 512, source.width, source.height))
            val regions = listOf(RasterRegion(.5f, .5f, 1f, 1f))
            val storage = bitmapStorage(source)
            val generation = source.generationId
            for (settings in bitmapThemeSettings()) {
                val signal = CancellationSignal()
                assertSame(source, BitmapTheme.apply(source, settings, signal, regions))
                assertSame(source, BitmapTheme.applyAdmitted(source, settings, signal, regions, admitted))
                signal.cancel()
                assertThrows(OperationCanceledException::class.java) {
                    BitmapTheme.applyAdmitted(source, settings, signal, regions, admitted)
                }
            }
            assertEquals(generation, source.generationId)
            assertArrayEquals(storage, bitmapStorage(source))
            assertFalse(source.isRecycled)
        } finally { source.recycle() }
    }

    @Test fun admittedRectanglesRequireNonemptyInBoundsDisjointGeometry() {
        val source = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
        try {
            val settings = ThemeSettings(ReadingMode.INVERT)
            val signal = CancellationSignal()
            val generation = source.generationId
            val invalid = listOf(
                emptyList(),
                listOf(Rect(-1, 0, 32, 32)),
                listOf(Rect(0, -1, 32, 32)),
                listOf(Rect(0, 0, 129, 32)),
                listOf(Rect(0, 0, 32, Int.MAX_VALUE)),
                listOf(Rect(64, 0, 64, 32)),
                listOf(Rect(0, 64, 32, 32)),
                listOf(Rect(0, 0, 64, 64), Rect(63, 63, 128, 128)),
            )
            for (rectangles in invalid) {
                assertThrows(IllegalArgumentException::class.java) {
                    BitmapTheme.applyAdmitted(source, settings, signal, null, rectangles)
                }
            }
            val touching = listOf(Rect(0, 0, 64, 128), Rect(64, 0, 128, 128))
            assertSame(source, BitmapTheme.applyAdmitted(source, settings, signal, null, touching))
            assertEquals(generation, source.generationId)
            assertFalse(source.isRecycled)
        } finally { source.recycle() }
    }
}
