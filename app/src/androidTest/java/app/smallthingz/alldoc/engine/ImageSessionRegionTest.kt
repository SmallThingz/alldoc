package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Paint
import android.media.ExifInterface
import android.os.CancellationSignal
import android.os.OperationCanceledException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ImageSessionRegionTest {
    @Test fun aWhitePhotoCornerKeepsTheCompletePreviewThemeAtDeepZoom() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val source = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(source)
        val paint = Paint()
        for (y in 0 until 128 step 8) for (x in 0 until 128 step 8) {
            paint.color = Color.rgb((x * 5 + y * 3) % 256, (x * 11 + 60) % 256, (y * 7 + 100) % 256)
            canvas.drawRect(x.toFloat(), y.toFloat(), x + 8f, y + 8f, paint)
        }
        paint.color = Color.WHITE; canvas.drawRect(0f, 0f, 40f, 40f, paint)
        paint.color = Color.BLACK; canvas.drawRect(10f, 10f, 13f, 30f, paint)
        val file = File(context.cacheDir, "photo-context-${UUID.randomUUID()}.jpg")
        try {
            file.outputStream().use { assertTrue(source.compress(Bitmap.CompressFormat.JPEG, 100, it)) }
            for (regionFirst in listOf(false, true)) {
                val signal = CancellationSignal()
                val settings = ThemeSettings(ReadingMode.ADAPTIVE)
                ImageSession(file, "Saved.pages", "image/jpeg", signal).use { session ->
                    val region = PageRegion(0f, 0f, .25f, .25f, 256, 256)
                    var full: Bitmap? = if (regionFirst) null else session.renderPage(0, 128, settings, signal)
                    val detail = requireNotNull(session.renderRegion(0, region, settings, signal))
                    try {
                        if (full == null) full = session.renderPage(0, 128, settings, signal)
                        val paper = requireNotNull(full).getPixel(24, 8)
                        val zoomed = detail.getPixel(192, 64)
                        assertTrue("The white corner belongs to a photograph, not a newly inferred scanned page", Color.red(paper) > 220)
                        assertTrue("Full-page and region-first paths must agree on that image's treatment",
                            kotlin.math.abs(Color.red(paper) - Color.red(zoomed)) <= 8 &&
                            kotlin.math.abs(Color.green(paper) - Color.green(zoomed)) <= 8 &&
                            kotlin.math.abs(Color.blue(paper) - Color.blue(zoomed)) <= 8)
                    } finally { detail.recycle(); full?.recycle() }
                }
            }
        } finally { source.recycle(); file.delete() }
    }

    @Test fun wideGamutJpegKeepsOutOfSrgbGreenInFullAndDetailInEitherOrder() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val file = File.createTempFile("tagged-preview-", ".jpg", instrumentation.targetContext.cacheDir)
        try {
            writeLinearP3Jpeg(file)
            val comparisonSpace = ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB)
            val region = PageRegion(.25f, .25f, .75f, .75f, 24, 24)
            val settings = ThemeSettings(ReadingMode.ADAPTIVE)
            for (detailFirst in listOf(false, true)) {
                val signal = CancellationSignal()
                ImageSession(file, "Saved.pages", "image/jpeg", signal).use { session ->
                    var full: Bitmap? = null
                    var detail: Bitmap? = null
                    try {
                        if (!detailFirst) full = session.renderPage(0, 16, settings, signal)
                        val zoom = requireNotNull(session.renderRegion(0, region, settings, signal)).also { detail = it }
                        val page = full ?: session.renderPage(0, 16, settings, signal).also { full = it }
                        assertTrue(page.colorSpace?.isWideGamut == true)
                        assertTrue(zoom.colorSpace?.isWideGamut == true)
                        assertEquals(Bitmap.Config.ARGB_8888, zoom.config)
                        val expected = page.getColor(8, 8).convert(comparisonSpace)
                        val actual = zoom.getColor(13, 13).convert(comparisonSpace)
                        assertTrue("The fixture must decode to green outside sRGB",
                            expected.red() < -.1f && expected.green() > 1.01f)
                        assertTrue("The detail must retain green outside sRGB",
                            actual.red() < -.1f && actual.green() > 1.01f)
                        assertEquals(expected.red(), actual.red(), .02f)
                        assertEquals(expected.green(), actual.green(), .02f)
                        assertEquals(expected.blue(), actual.blue(), .02f)
                    } finally { detail?.recycle(); full?.recycle() }
                }
            }
        } finally { file.delete() }
    }

    private fun writeLinearP3Jpeg(file: File) {
        val profile = linearP3Profile()
        val segment = ByteBuffer.allocate(18 + profile.size)
        segment.putShort(0xffe2.toShort())
        segment.putShort((segment.capacity() - 2).toShort())
        segment.put("ICC_PROFILE\u0000".toByteArray(Charsets.US_ASCII))
        segment.put(1.toByte()).put(1.toByte()) // Chunk one of one.
        segment.put(profile)

        // Encode plain green samples, then tag them as linear P3 without an RGB conversion.
        val source = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val jpeg = try {
            source.eraseColor(Color.GREEN)
            val stream = ByteArrayOutputStream()
            check(source.compress(Bitmap.CompressFormat.JPEG, 100, stream))
            stream.toByteArray()
        } finally { source.recycle() }
        val encoded = ByteBuffer.wrap(jpeg)
        check(encoded.unsignedShortAt(0) == 0xffd8)
        file.outputStream().use { output ->
            output.write(jpeg, 0, 2)
            var offset = 2
            while (encoded.unsignedShortAt(offset) in 0xffe0..0xffef) {
                val size = 2 + encoded.unsignedShortAt(offset + 2)
                if (encoded.unsignedShortAt(offset) != 0xffe2) output.write(jpeg, offset, size)
                offset += size
            }
            output.write(segment.array())
            output.write(jpeg, offset, jpeg.size - offset)
        }
    }

    private fun ByteBuffer.unsignedShortAt(offset: Int): Int = getShort(offset).toInt() and 0xffff

    private fun linearP3Profile(): ByteArray {
        fun numbers(type: String, vararg values: Double): ByteArray {
            val data = ByteBuffer.allocate(8 + 4 * values.size)
            data.put(type.toByteArray(Charsets.US_ASCII)).putInt(0)
            values.forEach { data.putInt((it * 65536).roundToInt()) }
            return data.array()
        }
        fun localizedText(text: String): ByteArray {
            val utf16 = text.toByteArray(Charsets.UTF_16BE)
            val data = ByteBuffer.allocate(28 + utf16.size)
            data.put("mluc".toByteArray(Charsets.US_ASCII)).putInt(0)
            data.putInt(1).putInt(12) // One 12-byte locale record.
            data.put("enUS".toByteArray(Charsets.US_ASCII)).putInt(utf16.size).putInt(28)
            return data.put(utf16).array()
        }
        fun aligned(size: Int) = (size + 3) and -4

        val linear = numbers("para", 0.0, 1.0) // Parametric type 0 with gamma 1.
        val tags = linkedMapOf(
            "desc" to localizedText("Linear Display P3"),
            "cprt" to localizedText("AllDoc test fixture"),
            "wtpt" to numbers("XYZ ", .9642, 1.0, .8249),
            // The Bradford adaptation maps the Display P3 D65 white to the ICC D50 white.
            "chad" to numbers("sf32", 1.04788600, .02291877, -.05021610,
                .02958178, .99048352, -.01707871, -.00925188, .01507261, .75167813),
            "rXYZ" to numbers("XYZ ", .51511870, .24118917, -.00105045),
            "gXYZ" to numbers("XYZ ", .29197783, .69224405, .04187912),
            "bXYZ" to numbers("XYZ ", .15710347, .06656678, .78407133),
            "rTRC" to linear,
            "gTRC" to linear,
            "bTRC" to linear,
        )
        var offset = 132 + 12 * tags.size
        val profile = ByteBuffer.allocate(offset + tags.values.sumOf { aligned(it.size) })
        profile.putInt(0, profile.capacity())
        profile.putInt(8, 0x04300000)
        profile.position(12)
        profile.put("mntrRGB XYZ ".toByteArray(Charsets.US_ASCII))
        for (field in intArrayOf(2026, 1, 1, 0, 0, 0)) profile.putShort(field.toShort())
        profile.put("acsp".toByteArray(Charsets.US_ASCII))
        profile.position(64)
        profile.putInt(1) // Relative colorimetric rendering intent.
        profile.putInt(0x0000f6d6).putInt(0x00010000).putInt(0x0000d32d) // D50 PCS illuminant.
        profile.position(128)
        profile.putInt(tags.size)
        for ((signature, data) in tags) {
            profile.put(signature.toByteArray(Charsets.US_ASCII)).putInt(offset).putInt(data.size)
            data.copyInto(profile.array(), offset)
            offset += aligned(data.size)
        }
        return profile.array()
    }

    @Suppress("DEPRECATION")
    @Test fun savedPreviewRegionsPreserveAllExifOrientationsAndNativePixels() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bitmap = Bitmap.createBitmap(320, 192, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint()
        for ((index, color) in listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW).withIndex()) {
            paint.color = color
            val x = (index % 2) * 160f; val y = (index / 2) * 96f
            canvas.drawRect(x, y, x + 160, y + 96, paint)
        }
        // Neutral luma detail avoids JPEG chroma subsampling masquerading as lost pixels.
        paint.color = Color.WHITE; canvas.drawRect(96f, 40f, 224f, 152f, paint)
        paint.color = Color.BLACK
        for (x in 96 until 224 step 4) canvas.drawRect(x.toFloat(), 40f, x + 1f, 152f, paint)
        try {
            for (orientation in 1..8) {
                val file = File(context.cacheDir, "region-${UUID.randomUUID()}.jpg")
                try {
                    file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 100, it)) }
                    ExifInterface(file.path).apply { setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString()); saveAttributes() }
                    val signal = CancellationSignal()
                    val settings = ThemeSettings(ReadingMode.ORIGINAL)
                    ImageSession(file, "Saved.pages", "image/jpeg", signal).use { session ->
                        val width = if (orientation >= 5) 192 else 320
                        val height = if (orientation >= 5) 320 else 192
                        assertEquals(height.toFloat() / width, session.pageAspect(0, signal), .001f)
                        val full = session.renderPage(0, width, settings, signal)
                        val region = PageRegion(.25f, .25f, .75f, .75f, width / 2, height / 2)
                        val detail = requireNotNull(session.renderRegion(0, region, settings, signal))
                        try {
                            assertEquals(region.width, detail.width); assertEquals(region.height, detail.height)
                            if (orientation == 1) {
                                assertTrue("Encoded fixture must retain native one-pixel contrast",
                                    Color.red(full.getPixel(114, 68)) - Color.red(full.getPixel(112, 68)) > 150)
                                assertTrue("Native one-pixel lines must survive viewport decoding",
                                    Color.red(detail.getPixel(34, 20)) - Color.red(detail.getPixel(32, 20)) > 150)
                            }
                            // Sample the colored corners, outside the central sharpness pattern.
                            for ((u, v) in listOf(.05f to .05f, .95f to .05f, .05f to .95f, .95f to .95f)) {
                                val x = (detail.width * u).toInt(); val y = (detail.height * v).toInt()
                                val expected = full.getPixel(width / 4 + x, height / 4 + y)
                                val actual = detail.getPixel(x, y)
                                assertTrue("EXIF $orientation region must match the original-layout preview",
                                    kotlin.math.abs(Color.red(expected) - Color.red(actual)) <= 12 &&
                                    kotlin.math.abs(Color.green(expected) - Color.green(actual)) <= 12 &&
                                    kotlin.math.abs(Color.blue(expected) - Color.blue(actual)) <= 12)
                            }
                        } finally { detail.recycle(); full.recycle() }
                        val deep = requireNotNull(session.renderRegion(0, region.copy(width = width * 2, height = height * 2), settings, signal))
                        try {
                            assertEquals(width * 2, deep.width); assertEquals(height * 2, deep.height)
                            assertTrue(deep.allocationByteCount <= PageRegion.MAX_PIXELS * 4)
                        } finally { deep.recycle() }
                        assertThrows(OperationCanceledException::class.java) {
                            session.renderRegion(0, region, settings, CancellationSignal().apply { cancel() })
                        }
                    }
                } finally { file.delete() }
            }
        } finally { bitmap.recycle() }
    }
}
