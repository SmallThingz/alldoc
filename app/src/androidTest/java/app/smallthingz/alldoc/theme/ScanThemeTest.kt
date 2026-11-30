package app.smallthingz.alldoc.theme

import android.graphics.Bitmap
import android.os.CancellationSignal
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.theme.exactbaseline.PixelTheme as BeforePixelTheme
import app.smallthingz.alldoc.theme.exactbaseline.ReadingMode as BeforeReadingMode
import app.smallthingz.alldoc.theme.exactbaseline.ThemeSettings as BeforeThemeSettings
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream

class ScanThemeTest {
    private fun tile(name: String): Bitmap {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        // Android packages the source .rgb.gz fixtures as decoded .rgb assets.
        val rgb = assets.open("theme/$name.rgb").use { decoded ->
            DataInputStream(decoded).use { input ->
                ByteArray(64 * 64 * 3).also { pixels ->
                    input.readFully(pixels)
                    assertEquals("$name must contain exactly one RGB tile", -1, input.read())
                }
            }
        }
        val pixels = IntArray(64 * 64) { index ->
            val at = index * 3
            -0x1000000 or ((rgb[at].toInt() and 255) shl 16) or
                ((rgb[at + 1].toInt() and 255) shl 8) or (rgb[at + 2].toInt() and 255)
        }
        return Bitmap.createBitmap(pixels, 64, 64, Bitmap.Config.ARGB_8888)
    }

    @Test fun realScannedAndPrintedTilesPassThroughWithoutMetadata() {
        for (name in listOf("scan-text", "scan-subtitle", "scan-photo", "layered-title-gray", "layered-title-dense")) {
            val source = tile(name)
            try {
                val original = bitmapStorage(source)
                val generation = source.generationId
                for (settings in bitmapThemeSettings()) {
                    val signal = CancellationSignal()
                    val context = BitmapTheme.prepareContext(source, settings, signal)
                    assertSame(name, source, BitmapTheme.apply(source, settings, signal))
                    assertSame(name, source, BitmapTheme.apply(source, settings, signal, context = context))
                }
                assertArrayEquals(name, original, bitmapStorage(source))
                assertEquals(generation, source.generationId)
                assertFalse(source.isRecycled)
            } finally { source.recycle() }
        }
    }

    @Test fun frozenBaselineRecordsMaskedTileClassification() {
        // A recognized neutral plate leaves a gray picture fragment beside white margin.
        // The regular sample grid overrepresents its 17px gray band; its established KEEP
        // decision must not be overturned by recounting only the unmasked remainder.
        val pixels = IntArray(64 * 64) { index ->
            val x = index % 64; val y = index / 64
            val value = if (y < 40) 16 else if (x < 17) 80 + (x * 7 + y * 11) % 100 else 255
            -0x1000000 or (value shl 16) or (value shl 8) or value
        }
        val known = LongArray(64) { row -> if (row < 40) -1L else 0L }
        val before = pixels.copyOf(); val knownBefore = known.copyOf()
        val theme = BeforePixelTheme(BeforeThemeSettings(BeforeReadingMode.ADAPTIVE))
        assertEquals(BeforePixelTheme.Tile.KEEP, theme.tile(pixels, 64, 0, 0, 64, 64, known, known))
        // The same unsegmented raster is eligible for full confirmation, exercising the guard.
        assertEquals(BeforePixelTheme.Tile.RECOLOR, theme.tile(pixels.copyOfRange(40 * 64, pixels.size), 64, 0, 0, 64, 24))
        // A flat neutral remainder must not bypass the same masked-context guard.
        // Its white margin and flat gray interior otherwise satisfy the gray-title rule.
        val flat = IntArray(64 * 64) { index ->
            val x = index % 64; val y = index / 64
            val value = if (y < 40) 16 else if (x < 24) 108 else 255
            -0x1000000 or (value shl 16) or (value shl 8) or value
        }
        val flatBefore = flat.copyOf()
        assertEquals(BeforePixelTheme.Tile.KEEP, theme.tile(flat, 64, 0, 0, 64, 64, known, known))
        assertArrayEquals(flatBefore, flat)
        assertArrayEquals(before, pixels)
        assertArrayEquals(knownBefore, known)
    }
}
