package app.smallthingz.alldoc.render

import app.smallthingz.alldoc.engine.PageRegion
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class DocRenderCoreTest {
    private val state = DocRenderCore.ViewState(0, 1, "private-snapshot")

    private fun receipt(format: Int, width: Int = 1, data: ByteArray = byteArrayOf(), note: String = ""): ByteArray {
        val text = note.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(32 + text.size + data.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(byteArrayOf(90, 70, 82, 49))
            for (value in intArrayOf(format, width, 1, 0, 1, text.size, data.size)) putInt(value)
            put(text)
            put(data)
        }.array()
    }

    private fun textReceipt(): ByteArray {
        val text = "A😀 B".toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(32 + 48 + text.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(byteArrayOf(90, 70, 84, 49))
            for (n in intArrayOf(1, 0, 1, 1, text.size, 2, 0)) putInt(n)
            putInt(0); putInt(3)
            for (n in floatArrayOf(.1f, .2f, .3f, .4f)) putFloat(n)
            putInt(4); putInt(5)
            for (n in floatArrayOf(.4f, .2f, .5f, .4f)) putFloat(n)
            put(text)
        }.array()
    }

    @Test fun pageTextUsesUtf16BoundariesAndRejectsMalformedGeometryOrIdentity() {
        val wire = textReceipt()
        val text = DocRenderCore.decodeText(wire, 0, 1)
        assertEquals("A😀 B", text.text)
        assertEquals("A😀", text.text.substring(text.boxes[0].start, text.boxes[0].end))
        assertEquals(.4f, text.boxes[1].left)
        assertThrows(IOException::class.java) { DocRenderCore.decodeText(wire, 1, 2) }
        assertThrows(IOException::class.java) { DocRenderCore.decodeText(wire, 0, 2) }
        for ((offset, value) in listOf(36 to 2, 56 to 2, 56 to 1, 16 to 2, 24 to 4097)) {
            val malformed = wire.clone()
            ByteBuffer.wrap(malformed).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, value)
            assertThrows(IOException::class.java) { DocRenderCore.decodeText(malformed, 0, 1) }
        }
        val malformed = wire.clone()
        ByteBuffer.wrap(malformed).order(ByteOrder.LITTLE_ENDIAN).putFloat(40, Float.NaN)
        assertThrows(IOException::class.java) { DocRenderCore.decodeText(malformed, 0, 1) }
        val invalidUtf8 = wire.clone().apply { this[80] = 0xff.toByte() }
        assertThrows(IOException::class.java) { DocRenderCore.decodeText(invalidUtf8, 0, 1) }
        assertThrows(IOException::class.java) { DocRenderCore.decodeText(wire.copyOf(wire.size - 1), 0, 1) }
    }

    @Test fun directionalReceiptsRetainResolvedDirectionBoundsAndCopyRanges() {
        for ((word, rtl) in listOf("ABC" to true, "אבג" to false)) {
            val bytes = word.toByteArray(Charsets.UTF_8)
            fun wire(direction: Int) = ByteBuffer.allocate(32 + 28 + bytes.size)
                .order(ByteOrder.LITTLE_ENDIAN).apply {
                    put(byteArrayOf(90, 70, 84, 50))
                    for (n in intArrayOf(1, 1, 2, 1, bytes.size, 1, 0)) putInt(n)
                    putInt(0); putInt(word.length)
                    for (n in floatArrayOf(.2f, .1f, .8f, .2f)) putFloat(n)
                    putInt(direction); put(bytes)
                }.array()
            val receipt = wire(if (rtl) 2 else 1)
            val decoded = DocRenderCore.decodeText(receipt, 1, 2)
            assertEquals(rtl, decoded.boxes.single().resolvedRtl)
            val box = decoded.boxes.single()
            assertEquals(word, decoded.text.substring(box.start, box.end))
            assertEquals(rtl, decoded.isRtl(box))
            assertEquals(.2f, box.left, 0f)
            assertEquals(.8f, box.right, 0f)
            // Native endpoint projection is covered by NativeDecodedPageSelectionTest;
            // host Android PointF stubs cannot validate the active view geometry.
            // The same decoder is used by the bundled raster receipt and text-only query.
            val png = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN).apply {
                put(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)); putInt(16, 1); putInt(20, 1)
            }.array()
            val bundled = ByteBuffer.allocate(40 + png.size + receipt.size).order(ByteOrder.LITTLE_ENDIAN).apply {
                put(byteArrayOf(90, 70, 82, 52))
                for (n in intArrayOf(1, 1, 1, 1, 2, 0, png.size, 0, receipt.size)) putInt(n)
                put(png); put(receipt)
            }.array()
            val bundledText = requireNotNull(DocRenderCore.decode(bundled,
                DocRenderCore.ViewState(1, 1, "directional-page")).pageText)
            assertEquals(decoded, bundledText)
            assertArrayEquals(png, DocRenderCore.decode(bundled,
                DocRenderCore.ViewState(1, 1, "directional-page")).copyBytes())
            assertEquals(null, DocRenderCore.decodeText(wire(0), 1, 2).boxes.single().resolvedRtl)
            for (invalid in listOf(-1, 3, Int.MAX_VALUE)) {
                assertThrows(IOException::class.java) { DocRenderCore.decodeText(wire(invalid), 1, 2) }
            }
            assertThrows(IOException::class.java) { DocRenderCore.decodeText(receipt.copyOf(receipt.size - 1), 1, 2) }
            assertThrows(IOException::class.java) {
                DocRenderCore.decodeText(receipt.clone().apply { this[3] = 52 }, 1, 2)
            }
        }
        val legacy = DocRenderCore.decodeText(textReceipt(), 0, 1)
        assertEquals("A😀 B", legacy.text)
        assertEquals(null, legacy.boxes.first().resolvedRtl)
    }

    @Test fun fineReceiptsRetainMeasuredUtf16GeometryAndRejectSplitSurrogates() {
        val value = "Ae\u0301😀 B"
        val bytes = value.toByteArray(Charsets.UTF_8)
        val ranges = listOf(0 to 1, 1 to 2, 2 to 3, 3 to 5, 5 to 6, 6 to 7)
        val wire = ByteBuffer.allocate(36 + 28 * (2 + ranges.size) + bytes.size)
            .order(ByteOrder.LITTLE_ENDIAN).apply {
                put(byteArrayOf(90, 70, 84, 51))
                for (n in intArrayOf(1, 0, 1, 1, bytes.size, 2, ranges.size, 0)) putInt(n)
                fun box(start: Int, end: Int, left: Float, right: Float) {
                    putInt(start); putInt(end)
                    for (n in floatArrayOf(left, .1f, right, .2f)) putFloat(n)
                    putInt(1)
                }
                box(0, 5, .1f, .5f); box(6, 7, .6f, .7f)
                for ((index, range) in ranges.withIndex()) box(range.first, range.second, .1f + index * .1f, .2f + index * .1f)
                put(bytes)
            }.array()
        val source = DocRenderCore.decodeText(wire, 0, 1)
        assertEquals(value, source.text)
        assertEquals(2, source.boxes.size)
        assertEquals(ranges, source.glyphs.map { it.start to it.end })
        assertEquals(listOf("A", "e\u0301", "😀", " ", "B"),
            source.selectionBoxes.map { source.text.substring(it.start, it.end) })
        val context = requireNotNull(app.smallthingz.alldoc.engine.PageSelectionContext.fromPage(source, 1f, 1f))
        assertEquals(value, context.selection(0f, 0f, 1f, 1f)?.text)
        for ((offset, replacement) in listOf(28 to 4096, (36 + 56 + 3 * 28 + 4) to 4, (36 + 56 + 28) to 0)) {
            val malformed = wire.clone()
            ByteBuffer.wrap(malformed).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, replacement)
            assertThrows(IOException::class.java) { DocRenderCore.decodeText(malformed, 0, 1) }
        }
        assertThrows(IOException::class.java) { DocRenderCore.decodeText(wire.copyOf(wire.size - 1), 0, 1) }
    }

    @Test fun selectionWindowsBindContextRangesMasksAndVisualPageIdentity() {
        fun wire(error: String? = null): ByteArray {
            val bytes = (error ?: " ab ").toByteArray(Charsets.UTF_8)
            val count = if (error == null) 2 else 0
            val body = ByteBuffer.allocate(36 + count * 28 + bytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
                put(byteArrayOf(90, 70, 84, 51))
                for (n in intArrayOf(if (error == null) 1 else 0, 0, if (error == null) 1 else 0,
                    0, if (error == null) bytes.size else 0, 0, count, if (error == null) 0 else bytes.size)) putInt(n)
                repeat(count) { index ->
                    putInt(index + 1); putInt(index + 2)
                    for (value in floatArrayOf(.1f + index * .1f, .1f, .2f + index * .1f, .2f)) putFloat(value)
                    putInt(1)
                }
                put(bytes)
            }.array()
            return ByteBuffer.allocate(548 + body.size).order(ByteOrder.LITTLE_ENDIAN).apply {
                put(byteArrayOf(90, 70, 83, 49))
                for (n in intArrayOf(40_000, 50_000, 1, 3, 1, 3)) putInt(n)
                putFloat(100f); putFloat(200f); put(ByteArray(512)); put(body)
            }.array()
        }
        val wire = wire()
        val context = DocRenderCore.decodeSelection(wire, 0, 1)
        val selected = requireNotNull(context.selection(.101f, .15f, .199f, .15f))
        assertEquals("a", selected.text)
        assertEquals(40_001, selected.start.index)
        assertEquals(false, selected.canSelectAll)
        assertEquals(true, context.reusable(.15f, .15f, .25f, .15f))
        for ((offset, value) in listOf(4 to -1, 8 to 40_003, 12 to -1, 16 to 5, 20 to 4, 24 to -1)) {
            val invalid = wire.clone()
            ByteBuffer.wrap(invalid).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, value)
            assertThrows(IOException::class.java) { DocRenderCore.decodeSelection(invalid, 0, 1) }
        }
        val invalidWidth = wire.clone()
        ByteBuffer.wrap(invalidWidth).order(ByteOrder.LITTLE_ENDIAN).putFloat(28, Float.NaN)
        assertThrows(IOException::class.java) { DocRenderCore.decodeSelection(invalidWidth, 0, 1) }
        assertThrows(IOException::class.java) { DocRenderCore.decodeSelection(wire, 1, 2) }
        assertThrows(IOException::class.java) { DocRenderCore.decodeSelection(wire.copyOf(wire.size - 1), 0, 1) }
        assertThrows(app.smallthingz.alldoc.engine.PageSelectionLimitException::class.java) {
            DocRenderCore.decodeSelection(wire("Selection range exceeds limit"), 0, 1)
        }
        assertThrows(InterruptedIOException::class.java) { DocRenderCore.decodeSelection(wire("CANCELLED"), 0, 1) }
    }

    @Test fun bundledSelectionRetainsPngAndBindsItsPageCount() {
        val png = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN).apply {
            put(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)); putInt(16, 1); putInt(20, 1)
        }.array()
        val original = receipt(1, data = png)
        val text = textReceipt()
        val bundled = ByteBuffer.allocate(original.size + 8 + text.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(original, 0, 32); put(3, '4'.code.toByte()); putInt(0); putInt(text.size)
            put(original, 32, original.size - 32); put(text)
        }.array()
        val page = DocRenderCore.decode(bundled, state)
        assertArrayEquals(png, page.copyBytes())
        assertEquals("A😀 B", requireNotNull(page.pageText).text)
        assertEquals(emptyList<Any>(), page.rasterRegions)
        val shadow = shadowPng(1, 1)
        val withShadow = ByteBuffer.allocate(bundled.size + 4 + shadow.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(bundled, 0, 40); put(3, '5'.code.toByte()); putInt(shadow.size)
            put(bundled, 40, bundled.size - 40); put(shadow)
        }.array()
        val shadowPage = DocRenderCore.decode(withShadow, state)
        assertArrayEquals(png, shadowPage.copyBytes())
        assertArrayEquals(shadow, shadowPage.cachedShadowBytes())
        assertEquals(png.size + shadow.size, shadowPage.encodedBytes())
        assertEquals("A😀 B", requireNotNull(shadowPage.pageText).text)
        assertThrows(IOException::class.java) { DocRenderCore.decode(withShadow.copyOf(withShadow.size - 1), state) }
        assertThrows(IOException::class.java) { DocRenderCore.decode(withShadow.copyOf(DocRenderCore.OUTPUT_LIMIT + 1), state) }
        val malformedShadow = withShadow.clone()
        malformedShadow[malformedShadow.size - shadow.size + 25] = 2
        assertThrows(IOException::class.java) { DocRenderCore.decode(malformedShadow, state) }
        ByteBuffer.wrap(bundled).order(ByteOrder.LITTLE_ENDIAN).putInt(40 + png.size + 12, 2)
        assertThrows(IOException::class.java) { DocRenderCore.decode(bundled, state) }
    }

    @Test fun cancellationIsNotReportedAsCorruption() {
        assertThrows(InterruptedIOException::class.java) {
            DocRenderCore.decode(receipt(0, note = "CANCELLED"), state)
        }
    }

    @Test fun rejectsTruncatedAndOversizedReceipts() {
        val wire = receipt(0, note = "Reader rejected this document")
        assertThrows(IOException::class.java) { DocRenderCore.decode(wire.copyOf(wire.size - 1), state) }
        ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN).putInt(24, Int.MAX_VALUE)
        assertThrows(IOException::class.java) { DocRenderCore.decode(wire, state) }
    }

    @Test fun rejectsMismatchBetweenImageAndPageDimensions() {
        val png = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN).apply {
            put(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10))
            putInt(16, 2)
            putInt(20, 1)
        }.array()
        assertThrows(IOException::class.java) { DocRenderCore.decode(receipt(1, data = png), state) }
    }

    @Test fun cachedPayloadIsSharedButCallerBuffersStayIsolated() {
        val png = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN).apply {
            put(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10))
            putInt(16, 1)
            putInt(20, 1)
        }.array()
        val wire = receipt(1, data = png)
        val page = DocRenderCore.decode(wire, state)
        val cached = page.cachedBytes()
        assertSame(cached, page.cachedBytes())
        val copy = page.copyBytes()
        assertNotSame(cached, copy)
        wire.fill(0)
        copy.fill(0)
        assertArrayEquals(png, cached)
        assertArrayEquals(png, page.copyBytes())
    }

    @Test fun acceptsTheLastOf1024PagesAndRejectsOverflowOrWrongPage() {
        val png = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN).apply {
            put(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10))
            putInt(16, 1)
            putInt(20, 1)
        }.array()
        val wire = receipt(1, data = png)
        val header = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(16, 1023)
        header.putInt(20, 1024)
        val last = DocRenderCore.ViewState(1023, 1, "private-snapshot")
        val page = DocRenderCore.decode(wire, last)
        assertEquals(1023, page.page)
        assertEquals(1024, page.pageCount)
        assertThrows(IOException::class.java) { DocRenderCore.decode(wire, state) }
        for (count in listOf(0, 1023, 1025, Int.MAX_VALUE)) {
            header.putInt(20, count)
            assertThrows(IOException::class.java) { DocRenderCore.decode(wire, last) }
        }
    }

    @Test fun detailReceiptsKeepTheirSideAndPixelBounds() {
        val png = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN).apply {
            put(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10))
            putInt(16, 2800)
            putInt(20, 2800)
        }.array()
        val wire = receipt(1, width = 2800, data = png)
        ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN).putInt(12, 2800)
        val page = DocRenderCore.decode(wire, state)
        assertEquals(2800, page.width)
        assertEquals(2800, page.height)
        ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN).putInt(8, 2801)
        assertThrows(IOException::class.java) { DocRenderCore.decode(wire, state) }
    }

    private fun shadowPng(width: Int, height: Int): ByteArray = ByteBuffer.allocate(33).order(ByteOrder.BIG_ENDIAN).apply {
        put(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)); putInt(13); putInt(0x49484452)
        putInt(width); putInt(height); put(8.toByte()); put(6.toByte())
    }.array()

    private fun regionReceipt(region: PageRegion, format: Int = 1, note: String = ""): ByteArray {
        val text = note.toByteArray(Charsets.UTF_8)
        val png = if (format == 0) byteArrayOf() else ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN).apply {
            put(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10))
            putInt(16, region.width); putInt(20, region.height)
        }.array()
        return ByteBuffer.allocate(52 + text.size + png.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(byteArrayOf(90, 70, 82, 51))
            for (value in intArrayOf(format, region.width, region.height, 0, 1, text.size, png.size, 0)) putInt(value)
            for (value in floatArrayOf(region.left, region.top, region.right, region.bottom)) putFloat(value)
            put(text); put(png)
        }.array()
    }

    @Test fun regionReceiptsBindTheExactViewportAndKeepFullPageLimitsSeparate() {
        val region = PageRegion(.25f, .1f, .5f, .9f, 1600, 4096)
        val wire = regionReceipt(region)
        val page = DocRenderCore.decodeRegion(wire, state, region)
        assertEquals(1600, page.width)
        assertEquals(4096, page.height)
        assertEquals(emptyList<Any>(), page.rasterRegions)
        assertThrows(IOException::class.java) { DocRenderCore.decode(wire, state) }
        assertThrows(IOException::class.java) { DocRenderCore.decodeRegion(receipt(0, note = "legacy"), state, region) }
        assertThrows(IOException::class.java) { DocRenderCore.decodeRegion(wire, state, region.copy(left = .2f)) }
        assertThrows(IOException::class.java) { DocRenderCore.decodeRegion(wire, state, region.copy(width = 1599)) }
        val malformed = wire.clone()
        ByteBuffer.wrap(malformed).order(ByteOrder.LITTLE_ENDIAN).putInt(8, 4096)
        assertThrows(IOException::class.java) { DocRenderCore.decodeRegion(malformed, state, region) }
        ByteBuffer.wrap(malformed).order(ByteOrder.LITTLE_ENDIAN).putInt(8, 1600).putInt(12, 4097)
        assertThrows(IOException::class.java) { DocRenderCore.decodeRegion(malformed, state, region) }
        assertThrows(IOException::class.java) { DocRenderCore.decodeRegion(wire.copyOf(51), state, region) }
        val shadow = shadowPng(region.width, region.height)
        val withShadow = ByteBuffer.allocate(wire.size + 8 + shadow.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(wire, 0, 36); put(3, '6'.code.toByte()); putInt(0); putInt(shadow.size)
            put(wire, 36, wire.size - 36); put(shadow)
        }.array()
        val shadowPage = DocRenderCore.decodeRegion(withShadow, state, region)
        assertArrayEquals(shadow, shadowPage.cachedShadowBytes())
        assertEquals(null, shadowPage.pageText)
        assertThrows(IOException::class.java) { DocRenderCore.decode(withShadow, state) }
        assertThrows(IOException::class.java) { DocRenderCore.decodeRegion(withShadow, state, region.copy(left = .2f)) }
        val wrongDimensions = withShadow.clone()
        ByteBuffer.wrap(wrongDimensions).order(ByteOrder.BIG_ENDIAN).putInt(wrongDimensions.size - shadow.size + 16, region.width - 1)
        assertThrows(IOException::class.java) { DocRenderCore.decodeRegion(wrongDimensions, state, region) }
    }

    @Test fun regionCancellationRetainsItsMeaningAndCannotBecomeAnEmptyPage() {
        val region = PageRegion(0f, 0f, .25f, .25f, 800, 1000)
        assertThrows(InterruptedIOException::class.java) {
            DocRenderCore.decodeRegion(regionReceipt(region, 0, "CANCELLED"), state, region)
        }
        assertThrows(IOException::class.java) {
            DocRenderCore.decodeRegion(regionReceipt(region, 0, "Invalid visual page region"), state, region)
        }
    }

    @Test fun unknownFilenameDoesNotClaimAVisualEngine() {
        assertEquals(0, DocRenderCore.kind("document.pages"))
        assertEquals(0, DocRenderCore.kind("legacy.ppt"))
        assertEquals(0, DocRenderCore.kind("photo.unknown"))
    }
    @Test fun rasterMetadataDistinguishesUnknownEmptyAndCompleteWithoutChangingPixels() {
        val png = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN).apply {
            put(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)); putInt(16, 1); putInt(20, 1)
        }.array()
        val original = receipt(1, data = png)
        fun withRegions(values: List<FloatArray>?): ByteArray = ByteBuffer.allocate(original.size + 4 + (values?.size ?: 0) * 16)
            .order(ByteOrder.LITTLE_ENDIAN).apply {
                put(original, 0, 32); put(3, '2'.code.toByte()); putInt(values?.size ?: -1)
                values?.forEach { r -> r.forEach { putFloat(it) } }; put(original, 32, original.size - 32)
            }.array()
        assertEquals(null, DocRenderCore.decode(original, state).rasterRegions)
        assertEquals(null, DocRenderCore.decode(withRegions(null), state).rasterRegions)
        assertEquals(emptyList<Any>(), DocRenderCore.decode(withRegions(emptyList()), state).rasterRegions)
        val page = DocRenderCore.decode(withRegions(listOf(floatArrayOf(.1f, .2f, .7f, .9f))), state)
        val region = requireNotNull(page.rasterRegions).single()
        assertEquals(.1f, region.left)
        assertEquals(.9f, region.bottom)
        assertArrayEquals(png, page.copyBytes())
        for (r in listOf(floatArrayOf(Float.NaN, 0f, 1f, 1f), floatArrayOf(0f, 0f, 2f, 1f), floatArrayOf(.5f, 0f, .4f, 1f))) {
            assertEquals(null, DocRenderCore.decode(withRegions(listOf(r)), state).rasterRegions)
        }
        assertThrows(IOException::class.java) { DocRenderCore.decode(withRegions(List(65) { floatArrayOf(0f, 0f, 1f, 1f) }), state) }
    }

}
