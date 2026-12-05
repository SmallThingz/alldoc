package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.Typeface
import android.net.Uri
import android.os.OperationCanceledException
import android.os.CancellationSignal
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.style.CharacterStyle
import android.text.style.ForegroundColorSpan
import android.text.style.MetricAffectingSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.core.Block
import app.smallthingz.alldoc.core.BlockDirection
import app.smallthingz.alldoc.core.DirectionRun
import app.smallthingz.alldoc.core.DocumentParser
import app.smallthingz.alldoc.core.InlineDirection
import app.smallthingz.alldoc.core.NativeDocuments
import app.smallthingz.alldoc.core.ParagraphDirection
import app.smallthingz.alldoc.core.ReflowEncodedImage
import app.smallthingz.alldoc.core.ReflowImageKind
import app.smallthingz.alldoc.core.ReflowPicture
import app.smallthingz.alldoc.core.Section
import app.smallthingz.alldoc.state.DocumentMetadata
import app.smallthingz.alldoc.state.DocumentState
import app.smallthingz.alldoc.state.DocumentViewMode
import app.smallthingz.alldoc.ui.ReaderPersistenceTest
import app.smallthingz.alldoc.ui.nativePageAllSelection
import app.smallthingz.alldoc.ui.nativePageRangeSelection
import app.smallthingz.alldoc.ui.nativePageWordSelection
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class ReflowPictureTextTest {
    @Test fun authoredPicturesKeepTheirLogicalTextAndFollowingWordBoxes() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        for (extension in listOf("epub", "rtf")) {
            val name = "office-guide.$extension"
            val original = instrumentation.targetContext.assets.open("examples/office/$name").use { it.readBytes() }
            val pictured = instrumentation.context.assets.open("reflow-picture/$name").use { it.readBytes() }
            val textOnly = NativeDocuments.preview(original, name, null)
            val reference = textOnly.toPlainText()
            // The RTF picture has its own authored paragraph terminator.
            val expected = if (extension == "rtf") reference.replace("vertically.\nPresent", "vertically.\n\nPresent") else reference
            val document = NativeDocuments.preview(pictured, name, null)
            val picture = document.reflowPictures.single()
            assertEquals("c65e0c75ffd46721395deb3fa009ed0c9dac5ae9a9a4ad9747b183c770cd6002",
                MessageDigest.getInstance("SHA-256").digest(picture.image.bytes).toHexString())
            assertEquals(96, picture.displayWidth)
            val signal = CancellationSignal()
            val mime = if (extension == "epub") "application/epub+zip" else "application/rtf"
            TextSession(name, mime, textOnly, signal).use { reader ->
                assertEquals(emptyList<Any>(), reader.rasterRegions(0, signal))
            }
            TextSession(name, mime, document, signal).use { reader ->
                assertNull(reader.rasterRegions(0, signal))
                assertEquals(expected, reader.text(signal))
                assertEquals(expected, reader.bodyText(signal))
                val section = JSONObject(reader.json(signal)).getJSONArray("sections").getJSONObject(0)
                val blocks = section.getJSONArray("blocks")
                assertEquals(expected, section.getString("title") + "\n" +
                    (0 until blocks.length()).joinToString("\n") { blocks.getJSONObject(it).getString("text") })
                assertEquals(1, reader.pageCount(signal))
                val page = reader.pageText(0, signal)
                assertEquals(expected, page.text)
                assertEquals(expected, requireNotNull(nativePageAllSelection(0, page)).text)
                val word = if (extension == "epub") "Find" else "Present"
                val box = page.boxes.single { page.text.substring(it.start, it.end) == word }
                val selection = requireNotNull(nativePageWordSelection(0, page, PointF(
                    (box.left + box.right) / 2f, (box.top + box.bottom) / 2f)))
                assertEquals(word, selection.text)
                assertEquals(expected.indexOf(word), selection.startOffset)
                assertEquals(expected.indexOf(word) + word.length, selection.endOffset)
            }
        }
    }

    @Test fun jpegResourcesKeepOriginalBytesAndAnchorsInBothFormats() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        for (ext in listOf("epub", "rtf")) {
            val name = "office-guide-jpeg.$ext"
            val document = NativeDocuments.preview(assets.open("reflow-picture/$name").use { it.readBytes() }, name, null)
            val picture = document.reflowPictures.single()
            assertEquals(ReflowImageKind.JPEG, picture.image.kind)
            assertEquals(listOf(0, 2, 96, 16, 16), listOf(picture.section, picture.beforeBlock,
                picture.displayWidth, picture.image.width, picture.image.height))
            assertEquals("44617daf70aa0754ab6e1ba65966f2526d1420bd30bd99baac1609efe4df232d",
                MessageDigest.getInstance("SHA-256").digest(picture.image.bytes).toHexString())
            val pngName = "office-guide.$ext"
            val png = NativeDocuments.preview(assets.open("reflow-picture/$pngName").use { it.readBytes() }, pngName, null)
            val signal = CancellationSignal()
            val mime = if (ext == "epub") "application/epub+zip" else "application/rtf"
            TextSession(name, mime, document, signal).use { reader ->
                assertEquals(1, reader.pageCount(signal))
                assertFalse(reader.info.warnings.contains("Some embedded pictures could not be displayed."))
                assertEquals(png.toPlainText(), reader.bodyText(signal))
                assertEquals(png.toPlainText(), requireNotNull(nativePageAllSelection(0, reader.pageText(0, signal))).text)
            }
        }
    }

    @Test fun compatibleJpegsKeepOriginalBytesOrientedLayoutAndColorsInBothFormats() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        fun read(name: String) = assets.open("reflow-picture/$name").use { it.readBytes() }
        val profiles = JSONObject(read("jpeg-compat.json").decodeToString()).getJSONArray("profiles")
        assertEquals(listOf("progressive", "grayscale", "exif", "icc"),
            (0 until profiles.length()).map { profiles.getJSONObject(it).getString("id") })
        for (i in 0 until profiles.length()) {
            val profile = profiles.getJSONObject(i)
            val id = profile.getString("id")
            val orientation = profile.getInt("orientation")
            if (id == "exif") assertTrue("EXIF fixture must rotate unequal axes", orientation == 6 || orientation == 8)
            else assertEquals(1, orientation)
            for (ext in listOf("epub", "rtf")) {
                val name = "office-guide-jpeg-$id.$ext"
                val wrapper = read(name)
                assertEquals(name, profile.getString(ext), sha256(wrapper))
                val document = NativeDocuments.preview(wrapper, name, null)
                val picture = document.reflowPictures.single()
                assertEquals(name, ReflowImageKind.JPEG, picture.image.kind)
                assertEquals(name, profile.getString("jpeg"), sha256(picture.image.bytes))
                assertEquals(name, listOf(0, 2, 96, profile.getInt("width"), profile.getInt("height")),
                    listOf(picture.section, picture.beforeBlock, picture.displayWidth, picture.image.width, picture.image.height))
                val reference = referenceJpeg(picture.image, orientation, id == "icc")
                try {
                    val signal = CancellationSignal()
                    val mime = if (ext == "epub") "application/epub+zip" else "application/rtf"
                    val pngName = "office-guide.$ext"
                    val baseline = NativeDocuments.preview(read(pngName), pngName, null).toPlainText()
                    val oriented = ReflowEncodedImage(ReflowImageKind.JPEG, reference.width, reference.height, picture.image.bytes)
                    val control = document.copy(reflowPictures = listOf(
                        ReflowPicture(picture.section, picture.beforeBlock, picture.displayWidth, oriented)))
                    TextSession(name, mime, control, signal) { reference }.use { expected ->
                        TextSession(name, mime, document, signal).use { reader ->
                            assertEquals(name, baseline, reader.bodyText(signal))
                            val page = reader.pageText(0, signal)
                            assertEquals(name, baseline, requireNotNull(nativePageAllSelection(0, page)).text)
                            assertEquals("Oriented layout geometry for $name", expected.pageText(0, signal).boxes, page.boxes)
                            assertFalse(name, reader.info.warnings.any { it.contains("could not be displayed") || it.contains("pictures were omitted") })
                            val following = page.text.indexOf(if (ext == "epub") "Find" else "Present")
                            val below = page.boxes.first { it.start == following }
                            val above = page.boxes.last { it.end <= following }
                            for (mode in listOf(ReadingMode.ORIGINAL, ReadingMode.ADAPTIVE)) {
                                val settings = ThemeSettings(mode, paper = false, tint = false)
                                val expectedPage = expected.renderPage(0, 320, settings, signal)
                                try {
                                    val actual = if (mode == ReadingMode.ORIGINAL) reader.renderPrintPage(0, 320, signal)
                                        else reader.renderPage(0, 320, settings, signal)
                                    try {
                                        assertPicturePaint(name, expectedPage, actual, above.bottom, below.top,
                                            DocumentColors.palette(settings).background)
                                    } finally { actual.recycle() }
                                } finally { expectedPage.recycle() }
                            }
                        }
                    }
                } finally { if (!reference.isRecycled) reference.recycle() }
            }
        }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

    // BitmapFactory supplies an independent raw-orientation and profile conversion reference.
    private fun referenceJpeg(image: ReflowEncodedImage, orientation: Int, requireIccWitness: Boolean): Bitmap {
        val bytes = image.bytes
        val srgb = ColorSpace.get(ColorSpace.Named.SRGB)
        fun decode(space: ColorSpace?): Bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
            BitmapFactory.Options().apply {
                inScaled = false
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inPreferredColorSpace = space
            }))
        val raw = decode(srgb)
        try {
            assertEquals(listOf(image.width, image.height), listOf(raw.width, raw.height))
            if (requireIccWitness) {
                val source = decode(null)
                try {
                    assertFalse("The fixture must have a distinguishable embedded ICC profile",
                        requireNotNull(source.colorSpace).isSrgb)
                    val x = source.width / 4
                    val y = source.height / 4
                    val pixel = source.getColor(x, y)
                    val asUntagged = Color.rgb((pixel.red() * 255).roundToInt(), (pixel.green() * 255).roundToInt(),
                        (pixel.blue() * 255).roundToInt())
                    val managed = pixel.convert(srgb).toArgb()
                    assertTrue("Ignoring the ICC profile must change the witness pixel", channelDelta(asUntagged, managed) >= 8)
                    assertTrue("Independent profile conversion must agree with the sRGB reference",
                        channelDelta(managed, raw.getPixel(x, y)) <= 4)
                } finally { source.recycle() }
            }
            if (orientation == 1) return raw
            val angle = when (orientation) {
                6 -> 90f
                8 -> 270f
                else -> error("Fixture rotation has no independent reference")
            }
            assertNotEquals("The orientation witness must swap unequal axes", raw.width, raw.height)
            val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height,
                Matrix().apply { postRotate(angle) }, false)
            raw.recycle()
            return rotated
        } catch (failure: Throwable) {
            if (!raw.isRecycled) raw.recycle()
            throw failure
        }
    }

    private fun assertPicturePaint(name: String, expected: Bitmap, actual: Bitmap, top: Float, bottom: Float, paper: Int) {
        assertEquals(name, listOf(expected.width, expected.height), listOf(actual.width, actual.height))
        var visibleSamples = 0
        var maxDelta = 0
        // At 320 px, the 32 logical px page margin is 16 px, and the 96 px authored width is 48 px.
        for (y in (top * expected.height).roundToInt() until (bottom * expected.height).roundToInt()) {
            for (x in 19 until 61 step 2) {
                val wanted = expected.getPixel(x, y)
                if (channelDelta(wanted, paper) <= 20) continue
                visibleSamples++
                maxDelta = maxOf(maxDelta, channelDelta(wanted, actual.getPixel(x, y)))
            }
        }
        assertTrue("$name needs a positive picture witness between its marked paragraphs", visibleSamples >= 100)
        assertTrue("$name rendered color differs from the reference by $maxDelta channel levels", maxDelta <= 6)
    }

    private fun channelDelta(a: Int, b: Int) = maxOf(abs(Color.red(a) - Color.red(b)),
        abs(Color.green(a) - Color.green(b)), abs(Color.blue(a) - Color.blue(b)), abs(Color.alpha(a) - Color.alpha(b)))

    @Test fun typedWireSharesResourcesAndRejectsInvalidKindsDimensionsAndReferences() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        fun source(name: String) = NativeDocuments.preview(
            assets.open("reflow-picture/$name").use { it.readBytes() }, name, null).reflowPictures.single().image.bytes
        val png = source("office-guide.rtf")
        val jpeg = source("office-guide-jpeg.rtf")
        fun wire(jpegKind: Int = 2, pngWidth: Int = 16, jpegHeight: Int = 16, second: Int = 1) =
            ByteArrayOutputStream().use { buffer ->
                DataOutputStream(buffer).use { out ->
                    fun field(bytes: ByteArray) { out.writeInt(bytes.size); out.write(bytes) }
                    out.writeBytes("ZFD7")
                    out.writeByte(1); out.writeByte(0); field("RTF".toByteArray()); out.writeBoolean(false)
                    out.writeInt(0); out.writeInt(1); field("Guide".toByteArray()); field("document".toByteArray())
                    out.writeInt(0); out.writeInt(2)
                    out.writeByte(1); out.writeInt(pngWidth); out.writeInt(16); field(png)
                    out.writeByte(jpegKind); out.writeInt(16); out.writeInt(jpegHeight); field(jpeg)
                    out.writeInt(3)
                    for (resource in listOf(0, second, second)) {
                        for (v in listOf(0, 0, 96, resource)) out.writeInt(v)
                    }
                }
                buffer.toByteArray()
            }
        val valid = wire()
        val placed = NativeDocuments.decode(valid) { false }.reflowPictures
        assertEquals(listOf(ReflowImageKind.PNG, ReflowImageKind.JPEG, ReflowImageKind.JPEG), placed.map { it.image.kind })
        assertSame(placed[1].image, placed[2].image)
        for (invalid in listOf(wire(jpegKind = 3), wire(pngWidth = 15), wire(jpegHeight = 0),
            wire(second = 2), wire(second = 0), valid.copyOf(valid.size - 1), valid + byteArrayOf(0))) {
            val failure = assertThrows(NativeDocuments.PreviewException::class.java) { NativeDocuments.decode(invalid) { false } }
            assertEquals("MALFORMED", failure.code)
        }
    }

    @Test fun optionalPictureOomReleasesDecodedBitmapAndKeepsCanonicalPage() {
        val name = "office-guide.epub"
        val bytes = InstrumentationRegistry.getInstrumentation().context.assets.open("reflow-picture/$name")
            .use { it.readBytes() }
        val book = NativeDocuments.preview(bytes, name, null)
        val first = book.reflowPictures.single()
        val pixel = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        val encoded = try {
            ByteArrayOutputStream().use { out ->
                assertTrue(pixel.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            }
        } finally { pixel.recycle() }
        val second = ReflowPicture(first.section, first.beforeBlock, 32, ReflowEncodedImage(ReflowImageKind.PNG, 1, 1, encoded))
        val pictured = book.copy(reflowPictures = listOf(first, first, second))
        val expected = TextSession(name, "application/epub+zip", book.copy(reflowPictures = emptyList()),
            CancellationSignal()).use { it.pageText(0, CancellationSignal()) }
        for (cancel in listOf(false, true)) {
            val signal = CancellationSignal()
            var calls = 0
            lateinit var acquired: Bitmap
            TextSession(name, "application/epub+zip", pictured, signal) { image ->
                calls++
                if (image === first.image) {
                    Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888).also { acquired = it }
                } else {
                    if (cancel) signal.cancel()
                    throw OutOfMemoryError("optional PNG allocation")
                }
            }.use { reader ->
                if (cancel) {
                    try {
                        reader.pageCount(signal)
                        fail("A cancelled allocation must cancel pagination")
                    } catch (_: OperationCanceledException) { }
                    assertFalse(reader.info.warnings.contains("Some embedded PNG pictures could not be displayed."))
                } else {
                    assertEquals(1, reader.pageCount(signal))
                    val page = reader.pageText(0, signal)
                    assertEquals(expected, page)
                    assertEquals(expected.text, requireNotNull(nativePageAllSelection(0, page)).text)
                    assertEquals(expected.text, reader.text(signal))
                    assertEquals(expected.text, reader.bodyText(signal))
                    assertEquals(1, reader.info.warnings.count { it == "Some embedded PNG pictures could not be displayed." })
                }
                assertTrue("Release before prose adoption or cancellation", acquired.isRecycled)
                assertEquals("Shared first bitmap decoded once", 2, calls)
            }
        }
    }

    @Test fun restoredTextModePublishesPictureDecodeWarningDuringOpen() = ReaderPersistenceTest().Fixture().use { fixture ->
        val original = InstrumentationRegistry.getInstrumentation().context.assets.open("reflow-picture/office-guide.rtf")
            .bufferedReader(Charsets.US_ASCII).use { it.readText() }
        // Keep the PNG signature, dimensions and trailer. Invalid IHDR depth fails platform decoding.
        val validHeader = "4948445200000010000000100802"
        assertEquals(original.indexOf(validHeader), original.lastIndexOf(validHeader))
        assertTrue(original.contains(validHeader))
        val damaged = original.replace(validHeader, "4948445200000010000000100002").toByteArray(Charsets.US_ASCII)
        val file = File(fixture.context.root, "picture-warning.rtf").apply { writeBytes(damaged) }
        val doc = NativeDocuments.preview(damaged, file.name, null)
        assertEquals(1, doc.reflowPictures.size)
        val warning = "Some embedded PNG pictures could not be displayed."
        assertFalse(doc.warnings.contains(warning))
        val hash = MessageDigest.getInstance("SHA-256").digest(damaged).toHexString()
        fixture.store.open(hash, DocumentMetadata(file.name, "application/rtf", file.length(), Uri.fromFile(file).toString()),
            DocumentState(mode = DocumentViewMode.TEXT))
        fixture.launch(width = 0)
        fixture.act { it.open(Uri.fromFile(file)) }
        fixture.await { it.documentHash == hash && it.text != null && !it.loading && !it.textLoading }
        fixture.act { reader ->
            assertTrue(reader.textMode)
            assertEquals(doc.toPlainText(), reader.text)
            assertNull(reader.bitmap)
            val info = requireNotNull(reader.info)
            assertTrue(info.pageCount > 0)
            assertEquals(1, info.warnings.count { it == warning })
        }
    }

    @Test fun pictureBoundariesUseTheLogicalEndWithRepeatedAndNewlineAnchors() {
        val canonical = "A🌱\nZ"
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        try {
            val pictures = listOf(0, 0, 3, canonical.length, canonical.length).map { it to PageBitmapSpan(bitmap) }
            val canceled = CancellationSignal().apply { cancel() }
            assertThrows(OperationCanceledException::class.java) {
                EpubDirectionLayout.withPictures(canonical, null, pictures, canceled)
            }

            val projection = requireNotNull(EpubDirectionLayout.withPictures(canonical, null, pictures, CancellationSignal()))
            val shown = projection.text as Spanned
            assertEquals("\ufffc\n\ufffc\nA🌱\n\ufffc\nZ\n\ufffc\n\ufffc", shown.toString())
            assertBoundaryMap(projection, 0, 0, 0, 0, 0, 1, 2, 3, 3, 3, 4, 5, 5, 5, 5, 5)
            val pictureStarts = listOf(0, 2, 8, 12, 14)
            pictures.forEachIndexed { index, (_, span) ->
                assertEquals(pictureStarts[index], shown.getSpanStart(span))
                assertEquals(pictureStarts[index] + 1, shown.getSpanEnd(span))
            }
            assertEquals(shown.length, projection.displayStart(canonical.length + 1))
            assertEquals(shown.length + 1, projection.displayEnd(canonical.length + 1))
            assertThrows(ArrayIndexOutOfBoundsException::class.java) { projection.sourceOffset(shown.length + 1) }
            assertThrows(ArrayIndexOutOfBoundsException::class.java) { projection.isSynthetic(shown.length) }
        } finally { bitmap.recycle() }
    }

    @Test fun directedPictureBoundariesKeepSyntheticControlsAndAuthoredSpanEdges() {
        val span = StyleSpan(Typeface.BOLD)
        val canonical = SpannableString("A🌱").apply { setSpan(span, 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        val direction = EpubParagraphDirection(0, canonical.length, BlockDirection(ParagraphDirection.RTL,
            listOf(DirectionRun(0, canonical.length, InlineDirection.OVERRIDE_RTL))))
        val signal = CancellationSignal()
        val directed = requireNotNull(EpubDirectionLayout.build(canonical, listOf(direction), signal))
        assertBoundaryMap(directed, 0, 0, 0, 0, 1, 2, 3, 3, 3)
        val built = directed.text as Spanned
        assertEquals(3, built.getSpanStart(span))
        assertEquals(6, built.getSpanEnd(span))

        val canceled = CancellationSignal().apply { cancel() }
        assertSame(directed, EpubDirectionLayout.withPictures(canonical, directed, emptyList(), canceled))
        assertNull(EpubDirectionLayout.withPictures(canonical, null, emptyList(), canceled))

        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        try {
            val pictures = listOf(0 to PageBitmapSpan(bitmap), canonical.length to PageBitmapSpan(bitmap))
            val projection = requireNotNull(EpubDirectionLayout.withPictures(canonical, directed, pictures, signal))
            val shown = projection.text as Spanned
            assertEquals("\ufffc\n\u2063\u2068\u202eA🌱\n\ufffc\u202c\u2069", shown.toString())
            assertBoundaryMap(projection, 0, 0, 0, 0, 0, 0, 1, 2, 3, 3, 3, 3, 3)
            assertEquals(projection.displayStart(0), shown.getSpanStart(span))
            assertEquals(projection.displayEnd(canonical.length), shown.getSpanEnd(span))
        } finally { bitmap.recycle() }
    }

    @Test fun splitHeadingStylesMeasureAndDrawOnlyTheirAuthoredSlices() {
        val canonical = SpannableString("A🌱BCD\nBody")
        val flags = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE or (2 shl Spanned.SPAN_PRIORITY_SHIFT)
        canonical.setSpan(RelativeSizeSpan(1.5f), 0, 6, flags)
        canonical.setSpan(StyleSpan(Typeface.BOLD), 0, 6, flags)
        canonical.setSpan(ForegroundColorSpan(Color.RED), 0, 5, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        canonical.setSpan(UnderlineSpan(), 3, 6, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        val outside = Any()
        canonical.setSpan(outside, 7, 11, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val signal = CancellationSignal()
        val directed = requireNotNull(EpubDirectionLayout.build(canonical, listOf(EpubParagraphDirection(0, 6,
            BlockDirection(ParagraphDirection.RTL, emptyList()))), signal))
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        try {
            val pictures = listOf(3, 3, 5).map { it to PageBitmapSpan(bitmap) }
            val projection = requireNotNull(EpubDirectionLayout.withPictures(canonical, directed, pictures, signal))
            val shown = projection.text as Spanned
            assertEquals("\u2063A🌱\n\ufffc\n\ufffc\nBC\n\ufffc\nD\nBody", shown.toString())
            assertBoundaryMap(projection, 0, 0, 1, 2, 3, 3, 3, 3, 3, 3, 4, 5, 5, 5, 5, 6, 7, 8, 9, 10, 11)
            assertEquals(16, shown.getSpanStart(outside))
            assertEquals(20, shown.getSpanEnd(outside))
            for ((index, at) in listOf(5, 7, 12).withIndex()) {
                assertEquals(at, shown.getSpanStart(pictures[index].second))
                assertEquals(at + 1, shown.getSpanEnd(pictures[index].second))
            }
            fun paint() = TextPaint().apply { textSize = 20f; typeface = Typeface.DEFAULT; color = Color.BLACK }
            for (at in shown.indices) {
                val heading = at in 1..3 || at in 9..10 || at == 14
                val red = at in 1..3 || at in 9..10
                val underline = at in 9..10 || at == 14
                val measure = paint()
                val draw = paint()
                val styles = shown.getSpans(at, at + 1, CharacterStyle::class.java).filterNot { it is PageBitmapSpan }
                val expectedStyles = (if (heading) 2 else 0) + (if (red) 1 else 0) + (if (underline) 1 else 0)
                assertEquals("styles at $at", expectedStyles, styles.size)
                for (style in styles) {
                    assertEquals(canonical.getSpanFlags(style.underlying), shown.getSpanFlags(style))
                    if (style is MetricAffectingSpan) style.updateMeasureState(measure)
                    style.updateDrawState(draw)
                }
                for (state in listOf(measure, draw)) {
                    assertEquals("size at $at", if (heading) 30f else 20f, state.textSize, 0f)
                    assertEquals("bold at $at", heading, state.typeface?.isBold == true || state.isFakeBoldText)
                }
                assertEquals("underline at $at", underline, draw.isUnderlineText)
                assertEquals("ink at $at", if (red) Color.RED else Color.BLACK, draw.color)
            }
        } finally { bitmap.recycle() }
    }

    @Test fun pictureInsideFb2HeadingKeepsSplitWordGeometryAndExactCopy() {
        val text = "Title\n🌱BeforeAfter\nBefore After"
        val pixel = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        val png = try {
            pixel.eraseColor(Color.MAGENTA)
            ByteArrayOutputStream().use { out ->
                assertTrue(pixel.compress(Bitmap.CompressFormat.PNG, 100, out))
                Base64.getEncoder().encodeToString(out.toByteArray())
            }
        } finally { pixel.recycle() }
        val picture = "<image l:href='#paint'/>"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("inline-heading", ".fb2", context.cacheDir)
        val document = try {
            file.writeText("<FictionBook xmlns:l='http://www.w3.org/1999/xlink'><body><title><p>Title</p></title>" +
                "<section><title><p>🌱Before${picture.repeat(2)}After</p></title><p>Before After</p></section></body>" +
                "<binary id='paint' content-type='image/png'>$png</binary></FictionBook>")
            DocumentParser.parse(file)
        } finally { file.delete() }
        assertEquals(listOf(1 to 8, 1 to 8), document.reflowPictures.map { it.beforeBlock to it.offsetInBlock })
        assertEquals("heading", document.sections.single().blocks[1].kind)
        val signal = CancellationSignal()
        TextSession("heading.fb2", "application/x-fictionbook+xml", document, signal).use { reader ->
            assertEquals(1, reader.pageCount(signal))
            val page = reader.pageText(0, signal)
            assertEquals(text, page.text)
            assertEquals(text, requireNotNull(nativePageAllSelection(0, page)).text)
            val before = page.boxes.single { it.start == 8 && it.end == 14 }
            val after = page.boxes.single { it.start == 14 && it.end == 19 }
            assertTrue(before.bottom < after.top)
            val plainBefore = page.boxes.single { it.start == 20 && it.end == 26 }
            val plainAfter = page.boxes.single { it.start == 27 && it.end == 32 }
            assertTrue(before.right - before.left > 1.3f * (plainBefore.right - plainBefore.left))
            assertTrue(after.right - after.left > 1.3f * (plainAfter.right - plainAfter.left))
            for ((word, box) in listOf("Before" to before, "After" to after)) {
                val selected = requireNotNull(nativePageWordSelection(0, page,
                    PointF((box.left + box.right) / 2f, (box.top + box.bottom) / 2f)))
                assertEquals(word, selected.text)
                assertEquals(box.start, selected.startOffset)
                assertEquals(box.end, selected.endOffset)
            }
            fun insideGlyph(offset: Int, fraction: Float): PointF {
                val glyph = page.glyphs.single { it.start == offset }
                return PointF(glyph.left + fraction * (glyph.right - glyph.left), (glyph.top + glyph.bottom) / 2f)
            }
            val across = requireNotNull(nativePageRangeSelection(0, page, insideGlyph(13, 0.2f), insideGlyph(14, 0.8f)))
            assertEquals("eA", across.text)
            assertEquals(13, across.startOffset)
            assertEquals(15, across.endOffset)
        }
    }

    private fun assertBoundaryMap(projection: EpubDirectionLayout, vararg offsets: Int) {
        assertEquals(offsets.lastIndex, projection.text.length)
        for (display in offsets.indices) {
            assertEquals("display $display", offsets[display], projection.sourceOffset(display))
            if (display < offsets.lastIndex) {
                assertEquals("display $display", offsets[display] == offsets[display + 1], projection.isSynthetic(display))
            }
        }
        for (source in 0..projection.canonical.length) {
            assertEquals("source $source", offsets.indexOf(source), projection.displayEnd(source))
            assertEquals("source $source", offsets.lastIndexOf(source), projection.displayStart(source))
        }
    }

    @Test fun repeatedAndTrailingPicturesKeepBidiAndUtf16OffsetsAcrossPages() {
        val bytes = InstrumentationRegistry.getInstrumentation().context.assets.open("reflow-picture/office-guide.epub")
            .use { it.readBytes() }
        val book = NativeDocuments.preview(bytes, "office-guide.epub", null)
        val picture = book.reflowPictures.single()
        val before = (1..80).joinToString("\n") { "Line $it of the chapter." }
        val after = "שלום 🌱 café"
        val blocks = listOf(Block("paragraph", before), Block("paragraph", after,
            direction = BlockDirection(ParagraphDirection.RTL, emptyList())))
        val document = book.copy(sections = listOf(Section("Chapter", blocks = blocks)),
            reflowPictures = listOf(1, 1, 2).map { ReflowPicture(0, it, 96, picture.image) })
        val expected = "Chapter\n$before\n$after"
        val signal = CancellationSignal()
        TextSession("chapter.epub", "application/epub+zip", document, signal).use { reader ->
            val pages = (0 until reader.pageCount(signal)).map { reader.pageText(it, signal) }
            assertTrue(pages.size > 1)
            assertEquals(expected, pages.joinToString("") { it.text })
            var offset = 0L
            for (page in pages) {
                assertEquals(offset, requireNotNull(page.sourceStart))
                offset += page.text.length
            }
            val (index, page) = pages.withIndex().single { it.value.text.contains(after) }
            val hebrew = page.glyphs.first { page.text.substring(it.start, it.end) == "ש" }
            assertEquals(true, hebrew.resolvedRtl)
            val plant = page.glyphs.single { page.text.substring(it.start, it.end) == "🌱" }
            assertEquals(expected.indexOf("🌱").toLong(), requireNotNull(page.sourceStart) + plant.start)
            assertEquals(2, plant.end - plant.start)
            val y = (plant.top + plant.bottom) / 2f
            val inset = (plant.right - plant.left) * 0.2f
            val selected = requireNotNull(nativePageRangeSelection(index, page,
                PointF(plant.left + inset, y), PointF(plant.right - inset, y)))
            assertEquals("🌱", selected.text)
            assertEquals(plant.start, selected.startOffset)
            assertEquals(plant.end, selected.endOffset)
            assertEquals(expected, reader.text(signal))
            assertEquals(expected, reader.bodyText(signal))
        }
    }
}
