package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.util.Size
import kotlin.math.roundToInt
import android.graphics.Canvas
import android.graphics.Typeface
import android.media.ExifInterface
import android.os.CancellationSignal
import android.text.Spannable
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.CharacterStyle
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import app.smallthingz.alldoc.core.Block
import app.smallthingz.alldoc.core.Document
import app.smallthingz.alldoc.core.ReflowEncodedImage
import app.smallthingz.alldoc.core.ReflowImageKind
import app.smallthingz.alldoc.core.scalarSafePrefixEnd
import app.smallthingz.alldoc.pdf.PageSize
import app.smallthingz.alldoc.theme.PaperTexture
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.ByteBuffer

internal class TextSession(name: String, mime: String, private val document: Document, signal: CancellationSignal,
    private val decodePicture: (ReflowEncodedImage) -> Bitmap? = ::decodeReflowPicture) : DocumentSession {
    init { signal.throwIfCanceled() }
    override val supportsPageRegions = true
    override val rendersPageAppearanceDirectly = true
    private var placedSlides = OdpSlideLayouts.prepare(document, signal)
    private val pageBreakOffsets = HashSet<Int>()
    // All draws on a session are synchronized. Color spans affect drawing only.
    private var drawOriginalInk = false
    private val pictureOffsets = ArrayList<Int>(document.reflowPictures.size)
    private val headingReading = when (document.format) {
        "fb2", "ODT" -> plainTextWithHeadings(document)
        else -> null
    }
    // draw:name labels the outline. An empty named slide has no painted body text.
    private val slideTextRanges = if (document.format == "ODP" && document.sections.isNotEmpty() &&
        document.sections.all { it.kind == "slide" }) ArrayList<IntRange>(document.sections.size) else null
    private val epubDirections = ArrayList<EpubParagraphDirection>()
    private val pictureBoundary: ((Int, Int, Int) -> Unit)? = if (document.reflowPictures.isEmpty()) null
        else { section, block, offset ->
            while (pictureOffsets.size < document.reflowPictures.size) {
                val picture = document.reflowPictures[pictureOffsets.size]
                if (picture.section != section || picture.beforeBlock != block) break
                pictureOffsets += offset
            }
        }
    private val readingContent: CharSequence
    private var content: CharSequence
    init {
        val epub = document.format.equals("epub", ignoreCase = true)
        if (epub || document.format == "RTF" && (pictureBoundary != null ||
                document.sections.any { section -> section.blocks.any { it.styles.isNotEmpty() } })) {
            val styled = SpannableStringBuilder()
            val matchesExport = if (epub) {
                styled.appendStyledReadingContent(document, true, pictureBoundary) { start, end, direction ->
                    epubDirections += EpubParagraphDirection(start, end, direction)
                }
            } else styled.appendStyledReadingContent(document, true, pictureBoundary)
            readingContent = styled
            content = if (matchesExport) styled else document.toPlainText()
        } else {
            content = slideTextRanges?.let { slides ->
                document.toPlainText(includeSectionTitles = false, onSection = { start, end -> slides.add(start until end) }, onBlock = null)
            } ?: headingReading?.toString() ?: document.toPlainText()
            readingContent = headingReading ?: content
        }
    }
    private val directionalLayout = EpubDirectionLayout.build(readingContent, epubDirections, signal)
    private var pictureBitmaps: Array<Bitmap?>? = null
    private var pageProjection = directionalLayout
    private var picturesPrepared = false
    private val sheets = document.takeIf { it.format in setOf("XLS", "XLSX", "ODS") && it.sections.any { section -> section.kind == "sheet" } }
        ?.let { SemanticSpreadsheet(it, signal) }
    @Synchronized override fun workbook(signal: CancellationSignal): WorkbookInfo? { ready(signal); return sheets?.info }
    @Synchronized override fun sheetGeometry(index: Int, signal: CancellationSignal): SheetGeometry? { ready(signal); return sheets?.geometry(index) }
    @Synchronized override fun sheetText(range: SheetCellRange, signal: CancellationSignal): String? {
        ready(signal); return sheets?.sheetText(range, signal)
    }
    @Synchronized override fun renderSheet(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
        ready(signal); return requireNotNull(sheets).render(viewport, settings, signal)
    }
    @Synchronized override fun sheetRasterRegions(viewport: SheetViewport, signal: CancellationSignal): List<RasterRegion> {
        ready(signal); viewport.checked(); requireNotNull(sheets).geometry(viewport.sheet)
        return emptyList()
    }
    private class Pagination(val paint: TextPaint, val layout: StaticLayout, val pages: List<Int>, val slideFirstPage: IntArray?)
    private var pagination: Pagination? = null
    private var closed = false
    @Volatile override var info = DocumentInfo(name, mime, document.format, 0,
        content.isNotEmpty() || (slideTextRanges != null && document.sections.any { it.title.isNotBlank() }),
        if (placedSlides == null) document.fidelity else "POSITIONED_TEXT", (readingWarnings() + listOfNotNull(
            "Document excerpt: remaining content omitted.".takeIf { document.truncated },
            EpubDirectionLayout.LIMIT_WARNING.takeIf { epubDirections.isNotEmpty() && directionalLayout == null }
        )).distinct(),
        reflowable = placedSlides == null, supportsOutline = slideTextRanges != null, supportsSheets = sheets != null, supportsPageText = content.isNotEmpty())
        private set
    // Reserve the warning before optional bitmap work, so the OOM path only publishes a reference.
    private val pictureOmissionInfo = if (document.reflowPictures.isEmpty()) null else {
        val message = if (document.reflowPictures.any { it.image.kind == ReflowImageKind.JPEG })
            "Some embedded pictures could not be displayed." else "Some embedded PNG pictures could not be displayed."
        info.copy(warnings = info.warnings + message)
    }
    // Plain text/JSON carry the original semantic document, including its fidelity notice.
    override val textInfo get() = if (placedSlides == null) info else info.copy(
        fidelity = document.fidelity, warnings = document.warnings, reflowable = true)

    private fun readingWarnings() = if (placedSlides == null) document.warnings else
        document.warnings.filterNot { it == "Text and structure preview; page layout, drawings and embedded objects are omitted." } +
            "Positioned slide text. Images, drawing objects and painted master pages are unsupported."

    @Synchronized override fun pageCount(signal: CancellationSignal): Int {
        ready(signal)
        return placedSlides?.size ?: (pages(signal).pages.size - 1)
    }

    @Synchronized override fun outline(signal: CancellationSignal): List<DocumentOutlineEntry> {
        ready(signal)
        if (slideTextRanges == null) return emptyList()
        val first = if (placedSlides == null) requireNotNull(pages(signal).slideFirstPage) else null
        return document.sections.mapIndexed { i, section ->
            DocumentOutlineEntry(section.title.ifBlank { "Slide ${i + 1}" }, first?.get(i) ?: i)
        }
    }

    @Synchronized internal fun bindSlideNotes(parsed: DocumentNotes, signal: CancellationSignal): DocumentNotes? {
        if (slideTextRanges == null) return null
        if (parsed.entries.none { it.page != null }) return parsed
        val first = if (placedSlides == null) requireNotNull(pages(signal).slideFirstPage) else null
        return parsed.copy(entries = parsed.entries.map { note ->
            val slide = note.page
            val pages = when {
                slide == null -> null
                first == null && slide in document.sections.indices -> slide..slide
                first != null && slide in 0 until first.lastIndex -> first[slide] until first[slide + 1]
                else -> IntRange.EMPTY // Authored note beyond the retained slide excerpt.
            }
            note.copy(page = null, readerPages = pages)
        })
    }

    @Synchronized override fun rasterRegions(index: Int, signal: CancellationSignal): List<RasterRegion>? {
        ready(signal); require(index in 0 until pageCount(signal)) { "Invalid page" }
        // Picture enclosures are not exposed by the reflow layout.
        return if (document.reflowPictures.isEmpty()) emptyList() else null
    }
    @Synchronized override fun pageAspect(index: Int, signal: CancellationSignal): Float {
        ready(signal)
        require(index in 0 until pageCount(signal)) { "Invalid page" }
        return placedSlides?.get(index)?.let { it.height.toFloat() / it.width } ?: (PAGE_HEIGHT.toFloat() / PAGE_WIDTH)
    }

    /** Layout ownership stays with the session until its last synchronized draw. */
    private fun preparePictures(signal: CancellationSignal) {
        if (document.reflowPictures.isEmpty() || picturesPrepared) return
        check(document.reflowPictures.size == pictureOffsets.size)
        try {
            projectPictures(signal)
        } catch (_: OutOfMemoryError) {
            ready(signal)
            info = requireNotNull(pictureOmissionInfo)
        }
        picturesPrepared = true
    }

    private fun projectPictures(signal: CancellationSignal) {
        val pictures = document.reflowPictures
        val spans = ArrayList<Pair<Int, PageBitmapSpan>>(pictures.size)
        // At most eight placements. Reserve ownership slots before decoding any bitmap.
        val owned = arrayOfNulls<Bitmap>(pictures.size)
        try {
            pictures.forEachIndexed { index, picture ->
                ready(signal)
                val image = picture.image
                val first = pictures.indexOfFirst { it.image === image }
                if (index == first) owned[first] = decodePicture(image)
                val bitmap = owned[first] ?: return@forEachIndexed
                // JPEG orientation changes the dimensions of the image drawn into the span.
                val width = bitmap.width
                val height = bitmap.height
                val requested = picture.displayWidth.takeIf { it > 0 } ?: width
                val scale = minOf(requested.toFloat() / width, (PAGE_WIDTH - 2 * MARGIN).toFloat() / width,
                    (BODY_HEIGHT - 4).toFloat() / height)
                val size = Size((width * scale).roundToInt().coerceAtLeast(1),
                    (height * scale).roundToInt().coerceAtLeast(1))
                spans += pictureOffsets[index] to PageBitmapSpan(bitmap, size)
            }
            val projection = EpubDirectionLayout.withPictures(readingContent, directionalLayout, spans, signal)
            ready(signal)
            if (spans.size < pictures.size) info = requireNotNull(pictureOmissionInfo)
            pageProjection = projection
            pictureBitmaps = owned
        } finally {
            if (pictureBitmaps !== owned) for (bitmap in owned) bitmap?.recycle()
        }
    }

    // The parser bounds semantic content; one cached Unicode layout supplies the same
    // line boundaries to vertical pages, horizontal pages, printing and image export.
    private fun pages(signal: CancellationSignal): Pagination {
        ready(signal)
        pagination?.let { return it }
        val paint = TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 20f; typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        preparePictures(signal)
        val displayed = pageProjection?.text ?: readingContent
        val layout = StaticLayout.Builder.obtain(displayed, 0, displayed.length, paint, PAGE_WIDTH - 2 * MARGIN)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false).setLineSpacing(4f, 1f)
            .apply { if (directionalLayout != null) setTextDirection(EpubDirectionLayout.heuristic) }.build()
        signal.throwIfCanceled()
        val offsets = ArrayList<Int>()
        fun paginate(firstLine: Int, endLine: Int) {
            offsets.add(layout.getLineTop(firstLine))
            for (line in firstLine + 1 until endLine) {
                if (line % 128 == 0) signal.throwIfCanceled()
                if (layout.getLineBottom(line) - offsets.last() > BODY_HEIGHT ||
                    pageBreakOffsets.isNotEmpty() && layout.getLineStart(line) in pageBreakOffsets) {
                    offsets.add(layout.getLineTop(line))
                }
            }
        }
        val firstPages = slideTextRanges?.let { slides ->
            IntArray(slides.size + 1).also { first ->
                for ((index, range) in slides.withIndex()) {
                    signal.throwIfCanceled()
                    first[index] = offsets.size
                    val start = if (index == 0) 0 else range.first
                    // Trailing empty slides may all start past the last retained character.
                    // Each still gets its own page; generated separators never cause a spill page.
                    val firstLine = if (start >= displayed.length) layout.lineCount else layout.getLineForOffset(start)
                    val last = minOf(range.last, displayed.length - 1)
                    val endLine = if (last < start) firstLine else layout.getLineForOffset(last) + 1
                    paginate(firstLine, endLine)
                }
                first[slides.size] = offsets.size
            }
        }
        if (firstPages == null) paginate(0, layout.lineCount)
        offsets.add(layout.height)
        ready(signal)
        return Pagination(paint, layout, offsets, firstPages).also { pagination = it }
    }
    @Synchronized override fun pageText(index: Int, signal: CancellationSignal): PageText {
        ready(signal)
        placedSlides?.let { return it[index].pageText(signal) }
        val pagination = pages(signal)
        require(index in 0 until pagination.pages.size - 1) { "Invalid page" }
        return staticLayoutPageText(pagination.layout, PAGE_WIDTH, PAGE_HEIGHT, MARGIN,
            pagination.pages[index], pagination.pages[index + 1], signal, epubDirection = pageProjection,
            continuousSource = slideTextRanges == null)
    }
    @Synchronized override fun bodyText(signal: CancellationSignal): String { ready(signal); return readingContent.toString() }
    @Synchronized override fun bodyTextPrefix(limit: Int, signal: CancellationSignal): String {
        ready(signal)
        return TextUtils.substring(readingContent, 0, readingContent.scalarSafePrefixEnd(limit))
    }
    @Synchronized override fun text(signal: CancellationSignal): String {
        ready(signal)
        if (slideTextRanges != null) return document.toPlainText()
        return content as? String ?: content.toString().also {
            signal.throwIfCanceled()
            content = it
        }
    }
    @Synchronized override fun json(signal: CancellationSignal): String { ready(signal); return document.toJson() }
    @Synchronized override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
        ready(signal)
        require(width in 1..4096) { "Invalid preview width" }
        val slide = placedSlides?.get(index)
        val size = PageSize.fit(slide?.width ?: PAGE_WIDTH, slide?.height ?: PAGE_HEIGHT, width)
        return render(index, size.width, size.height, null, settings, signal)
    }
    @Synchronized override fun renderRegion(index: Int, region: PageRegion, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
        render(index, region.width, region.height, region, settings, signal)

    /** Redraw semantic glyphs into the adopted page; base and detail use the same native colors and paper. */
    @Synchronized override fun themePage(index: Int, bitmap: Bitmap, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
        var output: Bitmap? = null
        try {
            ready(signal)
            require(index in 0 until pageCount(signal)) { "Invalid page" }
            if (settings.mode == ReadingMode.ORIGINAL) return bitmap
            require(bitmap.config != Bitmap.Config.HARDWARE) { "Semantic theming needs a software bitmap" }
            val target = if (bitmap.isMutable && bitmap.config == Bitmap.Config.ARGB_8888) bitmap else
                requireNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, true))
            output = target
            drawInto(target, index, null, settings, signal)
            if (target !== bitmap) bitmap.recycle()
            output = null
            return target
        } catch (failure: Throwable) {
            output?.takeIf { it !== bitmap }?.recycle()
            if (!bitmap.isRecycled) bitmap.recycle()
            throw failure
        }
    }

    private fun render(index: Int, width: Int, height: Int, region: PageRegion?, settings: ThemeSettings,
        signal: CancellationSignal): Bitmap {
        ready(signal)
        require(index in 0 until pageCount(signal)) { "Invalid page" }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try { drawInto(bitmap, index, region, settings, signal) }
        catch (failure: Throwable) { bitmap.recycle(); throw failure }
        return bitmap
    }

    private fun drawInto(bitmap: Bitmap, index: Int, region: PageRegion?, settings: ThemeSettings,
        signal: CancellationSignal) {
        val slide = placedSlides?.get(index)
        val pageWidth = slide?.width ?: PAGE_WIDTH
        val pageHeight = slide?.height ?: PAGE_HEIGHT
        val width = bitmap.width
        val height = bitmap.height
        val colors = DocumentColors.palette(settings)
        bitmap.eraseColor(colors.background)
        val canvas = Canvas(bitmap)
        PaperTexture.background(canvas, width, height, settings,
            originX = (region?.left ?: 0f) * pageWidth, originY = (region?.top ?: 0f) * pageHeight,
            scaleX = (region?.widthFraction ?: 1f) * pageWidth / width,
            scaleY = (region?.heightFraction ?: 1f) * pageHeight / height)
        if (region == null) canvas.scale(width.toFloat() / pageWidth, height.toFloat() / pageHeight)
        else {
            canvas.scale(width / (pageWidth * region.widthFraction), height / (pageHeight * region.heightFraction))
            canvas.translate(-region.left * pageWidth, -region.top * pageHeight)
        }
        if (slide != null) {
            slide.draw(canvas, colors.foreground, settings.mode == ReadingMode.ORIGINAL, signal)
        } else {
            val pagination = pages(signal)
            drawOriginalInk = settings.mode == ReadingMode.ORIGINAL
            pagination.paint.color = colors.foreground
            val top = pagination.pages[index]
            val bottom = pagination.pages[index + 1]
            canvas.clipRect(MARGIN.toFloat(), MARGIN.toFloat(), (PAGE_WIDTH - MARGIN).toFloat(), (MARGIN + minOf(BODY_HEIGHT, bottom - top)).toFloat())
            canvas.translate(MARGIN.toFloat(), (MARGIN - top).toFloat())
            pagination.layout.draw(canvas)
        }
        ready(signal)
    }
    private fun plainTextWithHeadings(document: Document): CharSequence {
        val styled = ArrayList<Triple<Block, Int, Int>>()
        var hasPreviousBlock = false
        var blockIndex = 0
        val text = document.toPlainText { block, start, end ->
            if (document.format == "fb2") {
                while (pictureOffsets.size < document.reflowPictures.size) {
                    val picture = document.reflowPictures[pictureOffsets.size]
                    if (picture.section != 0 || picture.beforeBlock != blockIndex) break
                    require(picture.offsetInBlock in 0..(end - start))
                    pictureOffsets += start + picture.offsetInBlock
                }
                blockIndex++
            }
            // Keep the section label with its first authored block. A later empty
            // paragraph can also carry a break at its real offset in the shared text.
            if (hasPreviousBlock && block.breakBeforePage) pageBreakOffsets.add(start)
            hasPreviousBlock = true
            if (end > start && (block.kind == "heading" || block.textRgb != null)) {
                styled += Triple(block, start, end)
            }
        }
        if (document.format == "fb2") {
            while (pictureOffsets.size < document.reflowPictures.size) {
                val picture = document.reflowPictures[pictureOffsets.size]
                require(picture.section == 0 && picture.beforeBlock == blockIndex && picture.offsetInBlock == 0)
                pictureOffsets += text.length
            }
        }
        if (styled.isEmpty()) return text
        return SpannableString(text).apply {
            for ((block, start, end) in styled) {
                if (block.kind == "heading") styleReadingHeading(start, end, block.level)
                block.textRgb?.let { rgb ->
                    val span = object : CharacterStyle() {
                        override fun updateDrawState(paint: TextPaint) {
                            if (drawOriginalInk) paint.color = rgb or -0x1000000
                        }
                    }
                    setSpan(span, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        }
    }

    private fun ready(signal: CancellationSignal) { signal.throwIfCanceled(); check(!closed) { "Document is closed" } }
    @Synchronized override fun close() {
        closed = true
        pagination = null
        placedSlides = null
        pageProjection = null
        pictureBitmaps?.let { owned -> for (bitmap in owned) bitmap?.recycle() }
        pictureBitmaps = null
    }
    companion object { private const val PAGE_WIDTH = 640; private const val PAGE_HEIGHT = 900; private const val MARGIN = 32; private const val BODY_HEIGHT = PAGE_HEIGHT - 2 * MARGIN }
}

private fun decodeReflowPicture(image: ReflowEncodedImage): Bitmap? {
    if (image.kind == ReflowImageKind.JPEG) return decodeReflowJpeg(image)
    val bytes = image.bytes
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outMimeType != image.kind.mime || bounds.outWidth != image.width || bounds.outHeight != image.height)
        return null
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
        inScaled = false
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }) ?: return null
    if (bitmap.width == image.width && bitmap.height == image.height) return bitmap
    bitmap.recycle()
    return null
}

private fun decodeReflowJpeg(image: ReflowEncodedImage): Bitmap? {
    val orientation = try {
        ExifInterface(ByteArrayInputStream(image.bytes))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (_: IOException) { ExifInterface.ORIENTATION_NORMAL }
    val swapAxes = orientation in ExifInterface.ORIENTATION_TRANSPOSE..ExifInterface.ORIENTATION_ROTATE_270
    val width = if (swapAxes) image.height else image.width
    val height = if (swapAxes) image.width else image.height
    val bitmap = try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(image.bytes))) { decoder, info, _ ->
            if (info.mimeType != image.kind.mime || info.size.width != width || info.size.height != height)
                throw IOException("Reflow JPEG display dimensions differ")
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            // The page canvas is sRGB. Apply the JPEG profile before drawing or printing.
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        }
    } catch (_: IOException) { return null }
    catch (_: IllegalArgumentException) { return null }
    if (bitmap.width == width && bitmap.height == height && bitmap.colorSpace?.isSrgb == true) return bitmap
    bitmap.recycle()
    return null
}

/** EPUB keeps the parser's chapter labels and exact prose separators; only heading spans change. */
internal fun epubReadingContent(document: Document): CharSequence = SpannableStringBuilder().apply {
    appendStyledReadingContent(document, preserveChapterLabels = true)
}

private fun Spannable.styleReadingHeading(start: Int, end: Int, level: Int) {
    val scale = when (level) { 1 -> 1.8f; 2 -> 1.5f; 3 -> 1.3f; 4 -> 1.15f; else -> 1f }
    setSpan(RelativeSizeSpan(scale), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
}

private fun SpannableStringBuilder.appendStyledReadingContent(document: Document, preserveChapterLabels: Boolean,
    onBoundary: ((Int, Int, Int) -> Unit)? = null,
    onDirection: (Int, Int, app.smallthingz.alldoc.core.BlockDirection) -> Unit = { _, _, _ -> },
): Boolean {
    // Plain export can use the owned reading snapshot unless Markdown or cell formatting supplies different text.
    var matchesExport = preserveChapterLabels && document.markdown == null
    var contentEnd = 0
    if (document.truncated) {
        append("[Document excerpt: remaining content omitted.]")
        contentEnd = length
        append("\n\n")
    }
    document.sections.forEachIndexed { index, section ->
        if (preserveChapterLabels) {
            if (index > 0) append('\n')
            if (section.title.isNotBlank()) {
                append(section.title)
                contentEnd = length
                append('\n')
            }
        }
        section.blocks.forEachIndexed { blockIndex, block ->
            if (!preserveChapterLabels && isNotEmpty() && last() != '\n') append('\n')
            val start = length
            onBoundary?.invoke(index, blockIndex, start)
            append(block.text)
            val end = length
            block.direction?.takeIf { end > start }?.let { onDirection(start, end, it) }
            contentEnd = end
            if (block.kind == "cell") matchesExport = false
            if (block.kind == "heading" && end > start) styleReadingHeading(start, end, block.level)
            block.styles.forEach { style ->
                val left = style.start.coerceIn(0, block.text.length)
                val right = style.end.coerceIn(left, block.text.length)
                val face = (if (style.bold) Typeface.BOLD else 0) or (if (style.italic) Typeface.ITALIC else 0)
                if (left < right && face != 0) setSpan(StyleSpan(face), start + left, start + right,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (preserveChapterLabels) append('\n')
        }
        onBoundary?.invoke(index, section.blocks.size, contentEnd)
    }
    // Match the native EPUB projection: trim generated suffixes, never authored whitespace.
    if (preserveChapterLabels) delete(contentEnd, length)
    return matchesExport
}
