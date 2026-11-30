package app.smallthingz.alldoc.theme

import android.graphics.Bitmap
import android.os.CancellationSignal
import org.junit.Assert.*
import org.junit.Test

class BitmapBackdropThemeTest {
    @Test fun flattenedDiagramAndCapturePreserveBackdropAndInk() {
        val source = Bitmap.createBitmap(IntArray(640 * 513) { index ->
            when {
                index % 640 < 64 -> 0xff090b11.toInt()
                index % 64 < 4 -> 0xff202020.toInt()
                else -> 0xff8a90dd.toInt()
            }
        }, 640, 513, Bitmap.Config.ARGB_8888)
        try {
            val original = bitmapStorage(source)
            val generation = source.generationId
            val observer = object : BitmapTheme.RowWorkerObserver {
                override fun entered() { fail("Pass-through must not start a theme worker") }
                override fun stopped() { fail("Pass-through must not start a theme worker") }
            }
            for (settings in bitmapThemeSettings()) for (gantt in listOf(false, true)) {
                val signal = CancellationSignal()
                assertSame(source, BitmapTheme.applyDiagram(source, settings, signal, gantt))
                val (mapped, context) = BitmapTheme.applyCapturingExactVectorContext(source, settings, signal, gantt)
                assertSame(source, mapped)
                assertNull(context)
                val (compared, captured) = BitmapTheme.applyCapturingExactVectorContextForComparison(
                    source, settings, signal, parallelRows = true, observer = observer, ganttTaskInk = gantt)
                assertSame(source, compared)
                assertNull(captured)
                assertSame(source, BitmapTheme.applyForComparison(source, settings, signal, observer = observer))
            }
            assertEquals(generation, source.generationId)
            assertArrayEquals(original, bitmapStorage(source))
            assertFalse(source.isRecycled)
        } finally { source.recycle() }
    }
}
