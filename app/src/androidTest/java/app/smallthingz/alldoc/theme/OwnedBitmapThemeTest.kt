package app.smallthingz.alldoc.theme

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.CancellationSignal
import android.os.OperationCanceledException
import app.smallthingz.alldoc.engine.themed as legacyThemed
import org.junit.Assert.*
import org.junit.Test

/** Real Android bitmaps: the shared preview path and retained stock facade own the same input. */
class OwnedBitmapThemeTest {
    @Test fun successTransfersTheOriginalPixelsWithoutRecyclingThem() {
        for (legacy in listOf(false, true)) for (settings in bitmapThemeSettings()) {
            val source = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            try {
                source.setPixels(intArrayOf(0xfffafafa.toInt(), 0xff163970.toInt(), 0x80605030.toInt(), 0), 0, 2, 0, 0, 2, 2)
                val bytes = bitmapStorage(source)
                val generation = source.generationId
                val result = owned(legacy, source, settings, CancellationSignal())
                assertSame(source, result)
                assertFalse(result.isRecycled)
                assertEquals(generation, result.generationId)
                assertArrayEquals(bytes, bitmapStorage(result))
            } finally { source.recycle() }
        }
    }

    @Test fun cancellationConsumesOnlyTheOwnedSource() {
        for (legacy in listOf(false, true)) {
            val source = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            val shadow = Bitmap.createBitmap(2, 2, Bitmap.Config.ALPHA_8)
            try {
                val signal = CancellationSignal().apply { cancel() }
                assertThrows(OperationCanceledException::class.java) {
                    owned(legacy, source, ThemeSettings(), signal, shadow = shadow)
                }
                assertTrue(source.isRecycled)
                assertFalse(shadow.isRecycled)
            } finally { if (!source.isRecycled) source.recycle(); shadow.recycle() }
        }
    }

    @Test fun aForeignThemeContextConsumesSourceButNotBorrowedShadow() {
        for (legacy in listOf(false, true)) {
            val source = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            val shadow = Bitmap.createBitmap(2, 2, Bitmap.Config.ALPHA_8)
            try {
                val signal = CancellationSignal()
                val context = BitmapTheme.prepareContext(source, ThemeSettings(ReadingMode.ORIGINAL), signal)
                val failure = assertThrows(IllegalArgumentException::class.java) {
                    owned(legacy, source, ThemeSettings(ReadingMode.SEPIA), signal, context, shadow)
                }
                assertEquals("Theme context belongs to different settings", failure.message)
                assertTrue(source.isRecycled)
                assertFalse(shadow.isRecycled)
            } finally { if (!source.isRecycled) source.recycle(); shadow.recycle() }
        }
    }

    @Test fun invalidOrOverlappingAdmissionConsumesTheOwnedSource() {
        val cases = listOf(emptyList(), listOf(Rect(0, 0, 3, 2)), listOf(Rect(0, 0, 2, 2), Rect(0, 0, 1, 1)))
        for (legacy in listOf(false, true)) for (admitted in cases) {
            val source = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            try {
                assertThrows(IllegalArgumentException::class.java) {
                    owned(legacy, source, ThemeSettings(), CancellationSignal(), admitted = admitted)
                }
                assertTrue(source.isRecycled)
            } finally { if (!source.isRecycled) source.recycle() }
        }
    }

    @Test fun wholeParentAdmissionCannotBorrowAnUnrelatedShadow() {
        for (legacy in listOf(false, true)) {
            val source = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            val shadow = Bitmap.createBitmap(2, 2, Bitmap.Config.ALPHA_8)
            try {
                val failure = assertThrows(IllegalArgumentException::class.java) {
                    owned(legacy, source, ThemeSettings(), CancellationSignal(),
                        shadow = shadow, admitted = listOf(Rect(0, 0, 2, 2)))
                }
                assertEquals("Admitted pixels require whole-parent sheet context", failure.message)
                assertTrue(source.isRecycled)
                assertFalse(shadow.isRecycled)
            } finally { if (!source.isRecycled) source.recycle(); shadow.recycle() }
        }
    }

    private fun owned(legacy: Boolean, source: Bitmap, settings: ThemeSettings, signal: CancellationSignal,
        context: RegionThemeContext? = null, shadow: Bitmap? = null, admitted: List<Rect>? = null): Bitmap =
        if (legacy) legacyThemed(source, settings, signal, context = context, shadow = shadow, admitted = admitted)
        else themed(source, settings, signal, context = context, shadow = shadow, admitted = admitted)
}
