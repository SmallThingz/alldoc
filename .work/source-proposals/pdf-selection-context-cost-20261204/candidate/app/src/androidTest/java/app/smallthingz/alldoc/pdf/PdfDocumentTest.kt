package app.smallthingz.alldoc.pdf

import android.graphics.pdf.PdfRenderer
import android.graphics.pdf.PdfRendererPreV
import android.graphics.pdf.content.PdfPageTextContent
import android.graphics.pdf.models.PageMatchBounds
import android.graphics.pdf.models.selection.PageSelection
import android.graphics.pdf.models.selection.SelectionBoundary
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.math.roundToInt
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PdfDocumentTest {
    @Test fun normalizedSelectionPointsRetainEveryIntegerPlatformEndpoint() {
        for ((width, height) in listOf(612 to 792, 595 to 842, 1000 to 1000)) {
            // Include float round trips such as 413/612*612 == 412.99997 and 7/792*792 < 7.
            for (x in 0 until width) {
                assertEquals(x, pdfSelectionPoint(x.toFloat() / width, 0f, width, height).x)
            }
            for (y in 0 until height) {
                assertEquals(y, pdfSelectionPoint(0f, y.toFloat() / height, width, height).y)
            }
            assertEquals(android.graphics.Point(width - 1, height - 1), pdfSelectionPoint(1f, 1f, width, height))
        }
    }

    private val hasPlatformText get() = Build.VERSION.SDK_INT >= 35 ||
        Build.VERSION.SDK_INT >= 31 && android.os.ext.SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 13

    private class OraclePage(val width: Int, val height: Int, val textContents: List<PdfPageTextContent>,
        val searchText: (String) -> List<PageMatchBounds>,
        val selectContent: (SelectionBoundary, SelectionBoundary) -> PageSelection?)

    private fun <T> withOraclePage(file: File, index: Int, read: (OraclePage) -> T): T {
        val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        return if (Build.VERSION.SDK_INT >= 35) PdfRenderer(fd).use { renderer ->
            renderer.openPage(index).use { p -> read(OraclePage(p.width, p.height, p.textContents, p::searchText, p::selectContent)) }
        } else PdfRendererPreV(fd).use { renderer ->
            renderer.openPage(index).use { p -> read(OraclePage(p.width, p.height, p.textContents, p::searchText, p::selectContent)) }
        }
    }

    @Test fun pageSearchPreservesNativeIdentityBoundsAndMatchingSemantics() {
        org.junit.Assume.assumeTrue(hasPlatformText)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PdfDocument.configure(context)
        val file = File.createTempFile("pdf-search-", ".pdf", context.cacheDir)
        try {
            val writer = android.graphics.pdf.PdfDocument()
            try {
                val page = writer.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(600, 840, 1).create())
                page.canvas.drawColor(Color.WHITE)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 30f }
                listOf("Café CAFE café Café", "space   separated", "multi", "line", "lead 𝐀 UTF16Target tail").forEachIndexed { i, text ->
                    page.canvas.drawText(text, 40f, 100f + i * 50f, paint)
                }
                writer.finishPage(page)
                file.outputStream().use(writer::writeTo)
            } finally { writer.close() }
            val original = file.readBytes()
            PdfDocument.open(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), file.name).use { pdf ->
                assertTrue(pdf.supportsPageSearch)
                withOraclePage(file, 0) { platform ->
                    assertTrue(platform.textContents.any { "𝐀" in it.text })
                    for (query in listOf("Café", "cafe", "CAFE", "space separated", "multi line", "𝐀", "not-present-needle")) {
                        val expected = platform.searchText(query)
                        val found = requireNotNull(pdf.searchPage(0, query, 10000, null, CancellationSignal()))
                        assertFalse(found.truncated)
                        assertTrue("Scan must retain IDs only", found.selectedBounds.isEmpty())
                        assertEquals(expected.mapIndexed { ordinal, hit ->
                            app.smallthingz.alldoc.engine.NativePageMatchId(ordinal, hit.textStartIndex)
                        }, found.matches)
                        // Characterization, not invented cross-engine Unicode/case counts. The
                        // actual Android result is recorded even when the astral query is empty.
                        InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                            putString("stream", "[pdf-find-characterization] " + JSONObject()
                                .put("query", query).put("nativeMatches", expected.size).toString() + "\n")
                        })
                        if (query == "Café") assertTrue("Fixture must exercise repeated native matches", expected.size >= 2)
                        if (query == "multi line") assertTrue("Fixture must exercise multiline geometry", expected.any { it.bounds.size >= 2 })
                        for (id in found.matches) {
                            val selected = requireNotNull(pdf.searchPage(0, query, 10000, id, CancellationSignal()))
                            val boxes = expected[id.ordinal].bounds
                            assertEquals(boxes.size, selected.selectedBounds.size)
                            boxes.zip(selected.selectedBounds).forEach { (raw, normalized) ->
                                assertEquals(raw.left / platform.width, normalized.left, 0f)
                                assertEquals(raw.top / platform.height, normalized.top, 0f)
                                assertEquals(raw.right / platform.width, normalized.right, 0f)
                                assertEquals(raw.bottom / platform.height, normalized.bottom, 0f)
                            }
                        }
                    }
                }
                assertThrows(OperationCanceledException::class.java) {
                    pdf.searchPage(0, "Café", 10000, null, CancellationSignal().apply { cancel() })
                }
                assertTrue(pdf.searchPage(0, "Café", 1, null, CancellationSignal())!!.truncated)
                assertArrayEquals(original, file.readBytes())
            }
            // Existing rotated-text fixture uses a native page-space transform. Keep those exact
            // rectangles, rather than applying another rotation or inventing UTF-16 range ends.
            val rotated = selectionFixture()
            try {
                PdfDocument.open(ParcelFileDescriptor.open(rotated.file, ParcelFileDescriptor.MODE_READ_ONLY), rotated.file.name).use { pdf ->
                    val hit = requireNotNull(pdf.searchPage(1, "RotatedTarget", 10000, null, CancellationSignal())).matches.single()
                    val bounds = requireNotNull(pdf.searchPage(1, "RotatedTarget", 10000, hit, CancellationSignal())).selectedBounds
                    assertTrue(bounds.any { rotated.rotatedX in it.left..it.right && rotated.rotatedY in it.top..it.bottom })
                    assertEquals(rotated.target, pdf.selectPageText(0, rotated.targetX, rotated.targetY,
                        rotated.targetX, rotated.targetY, CancellationSignal())?.text)
                }
            } finally { rotated.file.delete() }
        } finally { file.delete() }
    }

    @Test fun pageSearchRejectsIncompleteGeometryAndStaleIdsWithoutFalseEmptyResults() {
        org.junit.Assume.assumeTrue(hasPlatformText)
        fun match(index: Int, bounds: List<android.graphics.RectF> = listOf(android.graphics.RectF(10f, 20f, 30f, 40f))) =
            android.graphics.pdf.models.PageMatchBounds(bounds, index)
        fun convert(matches: List<android.graphics.pdf.models.PageMatchBounds>, remaining: Int = 10000,
            selected: app.smallthingz.alldoc.engine.NativePageMatchId? = null) =
            pdfPageSearch(matches, 100, 200, remaining, selected, CancellationSignal())
        val ids = List(10001) { match(it * 3) }
        val limited = convert(ids)
        assertEquals(10000, limited.matches.size)
        assertTrue(limited.truncated)
        assertTrue(convert(ids, 1).truncated)
        val empty = convert(emptyList())
        assertTrue(empty.matches.isEmpty())
        assertFalse(empty.truncated)
        // A valid hit retained by a nearly-full document scan must remain usable even if
        // unrelated later hits would fail conversion or exceed the geometry budget.
        val first = app.smallthingz.alldoc.engine.NativePageMatchId(0, 7)
        for (later in listOf(match(9, listOf(android.graphics.RectF(-1f, 0f, 30f, 40f))),
            match(9, List(app.smallthingz.alldoc.engine.PageText.MAX_BOXES + 1) { android.graphics.RectF(10f, 20f, 30f, 40f) }))) {
            val source = listOf(match(7), later)
            assertEquals(listOf(first), convert(source, remaining = 1).matches)
            val selected = convert(source, selected = first)
            assertTrue(selected.matches.isEmpty())
            assertEquals(listOf(app.smallthingz.alldoc.engine.PageSearchBounds(.1f, .1f, .3f, .2f)), selected.selectedBounds)
            assertThrows(java.io.IOException::class.java) { convert(source) }
        }
        val stale = app.smallthingz.alldoc.engine.NativePageMatchId(0, 123)
        assertThrows(java.io.IOException::class.java) { convert(listOf(match(7)), selected = stale) }
        assertThrows(java.io.IOException::class.java) { convert(emptyList(), selected = stale) }
        for (bounds in listOf(android.graphics.RectF(Float.NaN, 0f, 30f, 40f),
            android.graphics.RectF(-1f, 0f, 30f, 40f), android.graphics.RectF(0f, 0f, 101f, 40f),
            android.graphics.RectF(30f, 0f, 10f, 40f), android.graphics.RectF(0f, 0f, 30f, 0f))) {
            assertThrows(java.io.IOException::class.java) { convert(listOf(match(7, listOf(bounds)))) }
        }
        assertThrows(java.io.IOException::class.java) {
            convert(listOf(match(7, List(app.smallthingz.alldoc.engine.PageText.MAX_BOXES + 1) {
                android.graphics.RectF(10f, 20f, 30f, 40f)
            })))
        }
        assertThrows(OperationCanceledException::class.java) {
            pdfPageSearch(ids, 100, 200, 10000, null, CancellationSignal().apply { cancel() })
        }
    }

    @Test fun pageTextPreservesPlatformStreamForUnicodeAndRotatedPagesWithoutInventingBounds() {
        val fixture = selectionFixture()
        val original = fixture.file.readBytes()
        try {
            PdfDocument.open(ParcelFileDescriptor.open(fixture.file, ParcelFileDescriptor.MODE_READ_ONLY), fixture.file.name).use { pdf ->
                if (!hasPlatformText) {
                    assertFalse(pdf.supportsPageText)
                    assertFalse(pdf.supportsPageSearch)
                    assertNull(pdf.searchPage(0, "word", 10000, null, CancellationSignal()))
                    assertNull(pdf.pageText(0, CancellationSignal()))
                    return@use
                }
                assertTrue(pdf.supportsPageText)
                for (index in 0..1) {
                    val expected = withOraclePage(fixture.file, index) { page ->
                        page.textContents.map { it.text }.filter { it.isNotEmpty() }.joinToString("\n")
                    }
                    val metadata = requireNotNull(pdf.pageText(index, CancellationSignal()))
                    assertEquals(expected, metadata.text)
                    assertTrue(metadata.complete)
                    assertEquals(app.smallthingz.alldoc.engine.PageTextScope.WHOLE_PAGE, metadata.scope)
                    assertTrue(metadata.boxes.isEmpty() && metadata.glyphs.isEmpty())
                    assertTrue(metadata.text.contains(if (index == 0) fixture.symbol else "RotatedTarget"))
                }
                // Empty metadata geometry must not replace the authoritative native selection.
                assertEquals(fixture.target, pdf.selectPageText(0, fixture.targetX, fixture.targetY,
                    fixture.targetX, fixture.targetY, CancellationSignal())?.text)
                val rotated = requireNotNull(pdf.selectPageText(1, fixture.rotatedX, fixture.rotatedY,
                    fixture.rotatedX, fixture.rotatedY, CancellationSignal()))
                assertEquals("RotatedTarget", rotated.text)
                assertTrue(rotated.boxes.any { fixture.rotatedX in it.left..it.right && fixture.rotatedY in it.top..it.bottom })
                assertArrayEquals(original, fixture.file.readBytes())
            }
        } finally { fixture.file.delete() }
    }

    @Test fun rasterPrintedPageHasNoSelectableText() {
        org.junit.Assume.assumeTrue(hasPlatformText)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val file = File.createTempFile("pdf-raster-", ".pdf", instrumentation.targetContext.cacheDir)
        try {
            instrumentation.context.assets.open("theme/office-normal-print.pdf").use { source ->
                file.outputStream().use { source.copyTo(it) }
            }
            PdfDocument.open(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), file.name).use { pdf ->
                val signal = CancellationSignal()
                val page = requireNotNull(pdf.pageText(1, signal))
                assertTrue(page.complete && page.text.isEmpty())
                assertNull(pdf.selectPageText(1, 0f, 0f, 1f, 1f, signal))
            }
        } finally { file.delete() }
    }

    @android.annotation.TargetApi(35)
    @Test fun pageTextBudgetsAndCancellationNeverPublishACompletePrefix() {
        org.junit.Assume.assumeTrue(hasPlatformText)
        fun content(text: String) = android.graphics.pdf.content.PdfPageTextContent(text)
        val limit = app.smallthingz.alldoc.engine.PageText.MAX_CHARACTERS
        val complete = pdfPageText(listOf(content("A\uD835\uDC00"), content("Second block")), CancellationSignal())
        assertEquals("A\uD835\uDC00\nSecond block", complete.text)
        assertTrue(complete.complete && complete.boxes.isEmpty())
        assertTrue(pdfPageText(listOf(content("x".repeat(limit))), CancellationSignal()).complete)
        for (parts in listOf(listOf(content("x".repeat(limit + 1))),
            listOf(content("x".repeat(limit - 1)), content("y")),
            List(app.smallthingz.alldoc.engine.PageText.MAX_BOXES + 1) { content("") })) {
            val omitted = pdfPageText(parts, CancellationSignal())
            assertFalse(omitted.complete)
            assertEquals("", omitted.text)
            assertEquals(app.smallthingz.alldoc.engine.PageTextScope.WHOLE_PAGE, omitted.scope)
        }
        val empty = pdfPageText(emptyList(), CancellationSignal())
        assertTrue(empty.complete && empty.text.isEmpty() && empty.boxes.isEmpty())
        assertThrows(OperationCanceledException::class.java) {
            pdfPageText(listOf(content("Cancelled")), CancellationSignal().apply { cancel() })
        }
    }

    @android.annotation.TargetApi(35)
    @Test fun selectionContextKeepsWholePageBudgetsAndCancellationWithoutSelectionGeometry() {
        org.junit.Assume.assumeTrue(hasPlatformText)
        fun content(text: String) = PdfPageTextContent(text)
        val limit = app.smallthingz.alldoc.engine.PageText.MAX_CHARACTERS
        for (parts in listOf(emptyList(), listOf(content("")), listOf(content("אב"), content("Second block")),
            listOf(content(""), content("אב"), content(""), content("Second block"), content("")),
            listOf(content("\u202d"), content("אב\u202c")),
            listOf(content("א".repeat(limit))), listOf(content("x".repeat(limit + 1))),
            listOf(content("x".repeat(limit - 1)), content("y")),
            List(app.smallthingz.alldoc.engine.PageText.MAX_BOXES + 1) { content("") })) {
            val context = pdfSelectionTextContext(parts, CancellationSignal())
            // Existing public page metadata retains its original full PageText semantics.
            val page = pdfPageText(parts, CancellationSignal())
            assertEquals(page.text, context.text)
            assertEquals(page.complete, context.complete)
            assertEquals(page.scope, context.scope)
        }
        val context = pdfSelectionTextContext(listOf(content("אב"), content("Second block")), CancellationSignal())
        assertEquals("אב\nSecond block", context.text)
        assertTrue(context.complete)
        assertEquals(app.smallthingz.alldoc.engine.PageTextScope.WHOLE_PAGE, context.scope)
        assertThrows(OperationCanceledException::class.java) {
            pdfSelectionTextContext(listOf(content("Cancelled")), CancellationSignal().apply { cancel() })
        }
    }

    private fun fixture(): File {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PdfDocument.configure(context)
        return File.createTempFile("pdf-fixture-", ".pdf", context.cacheDir).also { file ->
            val pdf = android.graphics.pdf.PdfDocument()
            try {
                repeat(2) { index ->
                    val page = pdf.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(300, 400, index + 1).create())
                    page.canvas.drawColor(Color.WHITE)
                    page.canvas.drawText("Hello page ${index + 1}", 20f, 60f, Paint().apply {
                        color = Color.BLACK
                        textSize = 24f
                    })
                    pdf.finishPage(page)
                }
                file.outputStream().use(pdf::writeTo)
            } finally { pdf.close() }
        }
    }

    private data class SelectionFixture(
        val file: File,
        val phrase: String,
        val target: String,
        val symbol: String,
        val targetX: Float,
        val targetY: Float,
        val symbolX: Float,
        val symbolY: Float,
        val rotatedX: Float,
        val rotatedY: Float,
    )

    private fun selectionFixture(): SelectionFixture {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PdfDocument.configure(context)
        val width = 600
        val height = 840
        val phrase = "lead 𝐀 UTF16Target tail"
        val target = "UTF16Target"
        val symbol = "𝐀"
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 32f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        val metrics = paint.fontMetrics
        val baseline = 120f
        val left = 40f
        val centerY = baseline + (metrics.ascent + metrics.descent) / 2f
        fun centerOf(value: String): Float {
            val at = phrase.indexOf(value)
            check(at >= 0)
            return left + paint.measureText(phrase, 0, at) + paint.measureText(value) / 2f
        }
        val rotated = "RotatedTarget"
        val originX = 500f
        val originY = 180f
        val rotatedLocalX = paint.measureText(rotated) / 2f
        val rotatedLocalY = (metrics.ascent + metrics.descent) / 2f
        val file = File.createTempFile("pdf-selection-", ".pdf", context.cacheDir)
        val pdf = android.graphics.pdf.PdfDocument()
        try {
            val horizontal = pdf.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(width, height, 1).create())
            horizontal.canvas.drawColor(Color.WHITE)
            horizontal.canvas.drawText(phrase, left, baseline, paint)
            pdf.finishPage(horizontal)

            val vertical = pdf.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(width, height, 2).create())
            vertical.canvas.drawColor(Color.WHITE)
            val saved = vertical.canvas.save()
            try {
                vertical.canvas.translate(originX, originY)
                vertical.canvas.rotate(90f)
                vertical.canvas.drawText(rotated, 0f, 0f, paint)
            } finally {
                vertical.canvas.restoreToCount(saved)
            }
            pdf.finishPage(vertical)
            file.outputStream().use(pdf::writeTo)
        } finally {
            pdf.close()
        }
        return SelectionFixture(
            file, phrase, target, symbol,
            centerOf(target) / width, centerY / height,
            centerOf(symbol) / width, centerY / height,
            (originX - rotatedLocalY) / width, (originY + rotatedLocalX) / height,
        )
    }

    @Test fun pointSelectionPreservesNativeSelectionAndRotatedBounds() {
        val fixture = selectionFixture()
        try {
            PdfDocument.open(ParcelFileDescriptor.open(
                fixture.file, ParcelFileDescriptor.MODE_READ_ONLY), fixture.file.name).use { pdf ->
                val signal = CancellationSignal()
                if (!hasPlatformText) {
                    assertFalse(pdf.supportsPointSelection)
                    assertNull(pdf.selectPageText(0, fixture.targetX, fixture.targetY,
                        fixture.targetX, fixture.targetY, signal))
                    return@use
                }
                assertTrue(pdf.supportsPointSelection)
                assertEquals(fixture.phrase, requireNotNull(pdf.selectPageText(0, 0f, 0f,
                    1f, 1f, signal)).text.trimEnd())
                val prefix = requireNotNull(pdf.selectPageText(0, 0f, 0f,
                    fixture.targetX, fixture.targetY, signal)).text
                val suffix = requireNotNull(pdf.selectPageText(0, fixture.targetX, fixture.targetY,
                    1f, 1f, signal)).text
                assertTrue(prefix.startsWith("lead") && !prefix.contains("tail"))
                assertTrue(suffix.trimEnd().endsWith("tail") && !suffix.contains("lead"))
                fun platformSelection(pageIndex: Int, x: Float, y: Float):
                    android.graphics.pdf.models.selection.PageSelection? =
                    withOraclePage(fixture.file, pageIndex) { page ->
                        val point = android.graphics.Point(
                            (x * page.width).roundToInt().coerceIn(0, page.width - 1),
                            (y * page.height).roundToInt().coerceIn(0, page.height - 1),
                        )
                        page.selectContent(
                            android.graphics.pdf.models.selection.SelectionBoundary(point),
                            android.graphics.pdf.models.selection.SelectionBoundary(point),
                        )
                    }

                val symbol = requireNotNull(pdf.selectPageText(0, fixture.symbolX, fixture.symbolY,
                    fixture.symbolX, fixture.symbolY, signal))
                assertEquals(fixture.symbol, symbol.text)
                assertEquals(2, symbol.text.length)
                assertTrue(symbol.boxes.isNotEmpty())
                assertTrue(symbol.boxes.all { it.start == 0 && it.end == symbol.text.length })

                val selected = requireNotNull(pdf.selectPageText(0, fixture.targetX, fixture.targetY,
                    fixture.targetX, fixture.targetY, signal))
                assertEquals(fixture.target, selected.text)
                val platform = requireNotNull(platformSelection(0, fixture.targetX, fixture.targetY))
                assertEquals(platform.selectedTextContents.joinToString("") { it.text }, selected.text)
                assertEquals(platform.start.index, selected.start.index)
                assertEquals(platform.stop.index, selected.end.index)
                platform.start.point?.let {
                    assertEquals(it.x.toFloat() / 600f, selected.start.x, 0.0001f)
                    assertEquals(it.y.toFloat() / 840f, selected.start.y, 0.0001f)
                }
                platform.stop.point?.let {
                    assertEquals(it.x.toFloat() / 600f, selected.end.x, 0.0001f)
                    assertEquals(it.y.toFloat() / 840f, selected.end.y, 0.0001f)
                }
                assertTrue(selected.boxes.any {
                    fixture.targetX in it.left..it.right && fixture.targetY in it.top..it.bottom
                })
                assertTrue(selected.boxes.all {
                    it.start in 0 until it.end && it.end <= selected.text.length &&
                        it.left in 0f..1f && it.top in 0f..1f &&
                        it.right in 0f..1f && it.bottom in 0f..1f
                })

                val rotated = requireNotNull(pdf.selectPageText(1, fixture.rotatedX, fixture.rotatedY,
                    fixture.rotatedX, fixture.rotatedY, signal))
                assertEquals("RotatedTarget", rotated.text)
                assertTrue(rotated.boxes.any {
                    fixture.rotatedX in it.left..it.right && fixture.rotatedY in it.top..it.bottom
                })
                assertTrue("A 90-degree text run must return a tall page-space enclosure",
                    rotated.boxes.any {
                        (it.bottom - it.top) * 840f > (it.right - it.left) * 600f
                    })
                assertTrue(listOf(rotated.start, rotated.end).all {
                    it.index >= -1 && it.x in 0f..1f && it.y in 0f..1f
                })
            }
        } finally {
            fixture.file.delete()
        }
    }

    @Test fun hebrewStopKeepsNativePayloadAndRecordsRawDirection() {
        org.junit.Assume.assumeTrue(hasPlatformText)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PdfDocument.configure(context)
        val file = File.createTempFile("pdf-hebrew-stop-", ".pdf", context.cacheDir)
        try {
            app.smallthingz.alldoc.ui.CrossPageScanPdfFixture.write(file)
            val authored = file.readBytes()
            withOraclePage(file, 2) { page ->
                val fixture = app.smallthingz.alldoc.ui.CrossPageScanPdfFixture
                val stop = pdfSelectionPoint(fixture.STOP_X / 600f,
                    fixture.STOP_Y / fixture.LAST_HEIGHT, page.width, page.height)
                val native = requireNotNull(page.selectContent(SelectionBoundary(0), SelectionBoundary(stop)))
                PdfDocument.open(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), file.name).use { pdf ->
                    val selected = requireNotNull(pdf.selectPageText(2, 0f, 0f, fixture.STOP_X / 600f,
                        fixture.STOP_Y / fixture.LAST_HEIGHT, CancellationSignal()))
                    assertEquals("אב", native.selectedTextContents.joinToString("") { it.text })
                    assertEquals("אב", selected.text)
                    assertEquals(native.start.index, selected.start.index)
                    assertEquals(native.stop.index, selected.end.index)
                    assertEquals(native.start.isRtl, selected.start.platformIsRtl)
                    assertEquals(native.stop.isRtl, selected.end.platformIsRtl)
                    for ((raw, actual) in listOf(native.start to selected.start, native.stop to selected.end)) {
                        raw.point?.let { point ->
                            assertEquals(point.x.toFloat() / page.width, actual.x, 0f)
                            assertEquals(point.y.toFloat() / page.height, actual.y, 0f)
                        }
                    }
                    var offset = 0
                    val expected = native.selectedTextContents.flatMap { content ->
                        val start = offset
                        offset += content.text.length
                        content.bounds.map { bounds -> app.smallthingz.alldoc.engine.TextBox(start, offset,
                            bounds.left / page.width, bounds.top / page.height,
                            bounds.right / page.width, bounds.bottom / page.height) }
                    }
                    assertEquals(expected, selected.boxes)
                    InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                        putString("stream", "[pdf-hebrew-stop] rawStart=${native.start.isRtl}/${native.start.index}/${native.start.point} " +
                            "rawStop=${native.stop.isRtl}/${native.stop.index}/${native.stop.point} " +
                            "semanticStart=${selected.start.isRtl} semanticStop=${selected.end.isRtl}\n")
                    })
                    assertTrue("Logical Hebrew stop must be RTL", selected.end.isRtl)
                    assertTrue("Logical Hebrew start must be RTL", selected.start.isRtl)
                }
            }
            assertArrayEquals(authored, file.readBytes())
        } finally { file.delete() }
    }

    @Test fun rendersPagesAndExportsAvailableText() {
        val file = fixture()
        try {
            PdfDocument.open(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), file.name).use { pdf ->
                assertEquals(2, pdf.pageCount)
                assertEquals(4f / 3f, pdf.pageAspect(0, CancellationSignal()), .0001f)
                assertEquals(4f / 3f, pdf.pageAspect(1, CancellationSignal()), .0001f)
                val bitmap = pdf.renderPage(1, 600, CancellationSignal())
                try {
                    assertEquals(600, bitmap.width)
                    assertEquals(800, bitmap.height)
                    assertEquals(Color.WHITE, bitmap.getPixel(0, 0))
                    val pixels = IntArray(bitmap.width * bitmap.height)
                    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                    assertTrue(pixels.any { Color.red(it) < 100 })
                } finally { bitmap.recycle() }
                if (pdf.textAvailable) {
                    assertTrue(pdf.text(CancellationSignal()).contains("Hello page 2"))
                    val json = JSONObject(pdf.json(CancellationSignal()))
                    assertEquals(2, json.getJSONArray("sections").length())
                    assertFalse(json.getBoolean("truncated"))
                    assertEquals(1, json.getJSONArray("sections").getJSONObject(1).getInt("index"))
                } else {
                    assertFalse(pdf.textAvailable)
                    try { pdf.text(CancellationSignal()); fail("Text API must be explicit on older Android") }
                    catch (_: PdfTextUnavailableException) { }
                }
                try { pdf.renderPage(2, 600, CancellationSignal()); fail("Out-of-range page accepted") }
                catch (_: IllegalArgumentException) { }
                assertThrows(IllegalArgumentException::class.java) { pdf.pageAspect(2, CancellationSignal()) }
            }
        } finally { file.delete() }
    }

    @Test fun cancellationAndOpenFailuresReleaseDescriptors() {
        val file = fixture()
        try {
            val cancelled = CancellationSignal().apply { cancel() }
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            try { PdfDocument.open(fd, file.name, signal = cancelled); fail("Cancelled open succeeded") }
            catch (_: OperationCanceledException) { }
            assertFalse(fd.fileDescriptor.valid())
            PdfDocument.open(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), file.name).use { pdf ->
                try { pdf.renderPage(0, 600, cancelled); fail("Cancelled render succeeded") }
                catch (_: OperationCanceledException) { }
                assertThrows(OperationCanceledException::class.java) { pdf.pageAspect(0, cancelled) }
                assertThrows(OperationCanceledException::class.java) { pdf.pageText(0, cancelled) }
                pdf.renderPage(0, 300, CancellationSignal()).recycle()
                pdf.close()
                try { pdf.renderPage(0, 300, CancellationSignal()); fail("Closed PDF rendered") }
                catch (_: IllegalStateException) { }
                assertThrows(IllegalStateException::class.java) { pdf.pageAspect(0, CancellationSignal()) }
                assertThrows(IllegalStateException::class.java) { pdf.pageText(0, CancellationSignal()) }
            }
            file.writeText("not a pdf")
            val invalidFd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            try { PdfDocument.open(invalidFd, file.name); fail("Invalid PDF opened") }
            catch (_: java.io.IOException) { }
            assertFalse(invalidFd.fileDescriptor.valid())
        } finally { file.delete() }
    }
    @Test fun encryptedPdfRequiresCorrectPassword() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        PdfDocument.configure(instrumentation.targetContext)
        val file = File.createTempFile("encrypted-", ".pdf", instrumentation.targetContext.cacheDir)
        instrumentation.context.assets.open("encrypted.pdf").use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        }
        fun descriptor() = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        try {
            if (Build.VERSION.SDK_INT >= 35) {
                try { PdfDocument.open(descriptor(), "locked.pdf"); fail("Encrypted PDF opened without password") }
                catch (_: PdfPasswordException) { }
                try { PdfDocument.open(descriptor(), "locked.pdf", "incorrect"); fail("Wrong password accepted") }
                catch (_: PdfPasswordException) { }
                PdfDocument.open(descriptor(), "locked.pdf", "alldoc-test").use { pdf ->
                    assertEquals(1, pdf.pageCount)
                    assertTrue(pdf.outline(CancellationSignal()).isEmpty())
                    assertTrue(pdf.notes(CancellationSignal()).entries.isEmpty())
                    pdf.renderPage(0, 300, CancellationSignal()).recycle()
                }
            } else {
                try { PdfDocument.open(descriptor(), "locked.pdf", "alldoc-test"); fail("Unsupported password accepted") }
                catch (_: PdfPasswordUnsupportedException) { }
            }
        } finally { file.delete() }
    }

    @Test fun nativeWorkerRunsOnDeviceAndHonoursCancellation() {
        val file = fixture()
        try {
            assertTrue("PDF extraction executable must be packaged", NativePdfExports.available())
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                val document = JSONObject(NativePdfExports.json(fd, CancellationSignal()))
                assertEquals(2, document.getInt("pageCount"))
                assertTrue(document.getJSONArray("sections").getJSONObject(1).getJSONArray("blocks")
                    .getJSONObject(0).getString("text").contains("Hello page 2"))
                try { NativePdfExports.json(fd, CancellationSignal().apply { cancel() }); fail("Cancelled native export succeeded") }
                catch (_: OperationCanceledException) { }
            }
        } finally { file.delete() }
    }

    @Test fun nativeExportRecreatesRemovedCacheParent() {
        val file = fixture()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.cacheDir, "pdf-exports-${android.os.Process.myPid()}")
        try {
            // Delete only an empty parent; never remove another export's files.
            assertTrue("Expected an empty PDF export directory", directory.delete())
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                val document = JSONObject(NativePdfExports.json(fd, CancellationSignal()))
                assertEquals(2, document.getInt("pageCount"))
                assertTrue(directory.isDirectory)
            }
        } finally { file.delete() }
    }

}
