package app.smallthingz.alldoc.render

import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.engine.OFFICE_BASE_SIDE
import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.TextBox
import app.smallthingz.alldoc.engine.PageSelectionContext
import app.smallthingz.alldoc.engine.PageSelectionLimitException
import app.smallthingz.alldoc.fonts.DocumentFontInspector
import app.smallthingz.alldoc.fonts.DocumentFontSnapshot
import app.smallthingz.alldoc.fonts.DocumentFontUsage
import app.smallthingz.alldoc.fonts.InspectedDocumentFont
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.charset.CodingErrorAction
import java.util.Locale

/** Worker-only visual adapter. It never edits sources or navigates the UI. */
object DocRenderCore {
    const val INPUT_LIMIT = 16 * 1024 * 1024
    const val OUTPUT_LIMIT = 16 * 1024 * 1024
    const val PAGE_LIMIT = 1024
    const val SIDE_LIMIT = 2800
    const val PIXEL_LIMIT = 8_000_000
    const val TEXT_RECEIPT_LIMIT = 128 * 1024
    internal const val WORD_ENVELOPE_BYTES = 16
    private const val WORD_BOOTSTRAP_HEADER = 32
    private const val WORD_BOOTSTRAP_NOTE_LIMIT = 8192
    internal const val WORD_BOOTSTRAP_LIMIT = WORD_BOOTSTRAP_HEADER + WORD_BOOTSTRAP_NOTE_LIMIT + TEXT_RECEIPT_LIMIT
    const val RECEIPT_OVERHEAD = 8192 + 60 + 64 * 16 + TEXT_RECEIPT_LIMIT
    fun interface Check { fun cancelled(): Boolean }
    class ViewState(
        @JvmField val page: Int, @JvmField val generation: Long,
        @JvmField val sourceKey: String, @JvmField val readOnly: Boolean = true
    ) {
        init { require(page >= 0 && sourceKey.length <= 8192) { "Invalid render state" } }
    }
    class RenderedPage internal constructor(
        @JvmField val format: Int, @JvmField val width: Int, @JvmField val height: Int,
        @JvmField val page: Int, @JvmField val pageCount: Int,
        @JvmField val note: String, private val bytes: ByteArray, @JvmField val state: ViewState,
        @JvmField val rasterRegions: List<RasterRegion>? = null,
        @JvmField val pageText: PageText? = null, private val shadowBytes: ByteArray? = null
    ) {
        internal var fontUsage: DocumentFontUsage? = null
        @JvmField val fidelity = "VISUAL_BEST_EFFORT"
        fun copyBytes(): ByteArray = bytes.clone()
        /** Internal readers share this immutable payload; public callers get an isolated copy. */
        internal fun cachedBytes(): ByteArray = bytes
        internal fun cachedShadowBytes(): ByteArray? = shadowBytes
        fun encodedBytes(): Int = bytes.size + (shadowBytes?.size ?: 0)
        companion object { const val PNG = 1; const val PDF = 2 }
    }
    /** Shared palette for the Word and PowerPoint display-only workers. */
    internal data class WordReaderPalette(val paper: Int, val body: Int) {
        init { require(paper ushr 24 == 255 && body ushr 24 == 255) { "Reader colors must be opaque" } }
    }
    internal class WordReaderContext internal constructor(
        private val owner: Any, private val sourceKey: String, private val generation: Long,
        private val page: Int, private val fontGeneration: String,
        val palette: WordReaderPalette, val semanticApplied: Boolean, val pageCount: Int,
        val format: OfficeReaderFormat = OfficeReaderFormat.WORD,
    ) {
        fun matches(state: ViewState, owner: Any, fonts: String, colors: WordReaderPalette): Boolean =
            this.owner === owner && sourceKey == state.sourceKey && generation == state.generation &&
                page == state.page && fontGeneration == fonts && palette == colors
    }
    internal data class WordReaderPage(val page: RenderedPage, val context: WordReaderContext)

    /** Decode a separately admitted reader operation, never an ordinary render/export receipt.
     * exitCode must be the actual completion status of the same owned worker request.
     * The captured owner/state/font lease must belong to this request. A detail must retain
     * its base's whole-page decision; disagreement rejects the detail and retains the base.
     * The caller selects the format from its admitted session before reading the receipt. */
    internal fun decodeWordDisplay(wire: ByteArray?, state: ViewState, palette: WordReaderPalette,
        owner: Any, fontGeneration: String, region: PageRegion? = null,
        base: WordReaderContext? = null, exitCode: Int, format: OfficeReaderFormat = OfficeReaderFormat.WORD): WordReaderPage {
        // Required transport evidence: an error exit can never publish an otherwise valid page.
        if (exitCode == 125) throw IOException("Native process memory limit unavailable")
        if (exitCode !in 0..1) throw IOException("Visual renderer failed safely (exit $exitCode)")
        val result = decodeReaderPayload(wire, state, palette, owner, fontGeneration, region, base, format)
        if (exitCode != 0) throw IOException("Reader returned a page after a failed process")
        return result
    }

    internal fun decodeReaderPayload(wire: ByteArray?, state: ViewState, palette: WordReaderPalette,
        owner: Any, fontGeneration: String, region: PageRegion?, base: WordReaderContext?,
        format: OfficeReaderFormat): WordReaderPage {
        if (fontGeneration.isBlank() || state.sourceKey.isBlank()) throw IOException("Missing reader identity")
        if (region != null && (base == null || base.format != format || !base.matches(state, owner, fontGeneration, palette)))
            throw IOException("Reader detail does not match its retained base")
        if (region == null && base != null) throw IOException("Base receipt cannot use a detail context")
        if (wire == null || wire.size < 48 || wire.size > OUTPUT_LIMIT + RECEIPT_OVERHEAD + WORD_ENVELOPE_BYTES ||
            format.magic.indices.any { wire[it] != format.magic[it].code.toByte() })
            throw IOException("Unsupported reader paint receipt")
        val header = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN)
        val decision = header.getInt(4)
        if (decision !in 0..1 || header.getInt(8) != palette.paper || header.getInt(12) != palette.body)
            throw IOException("Reader paint receipt differs from the request")
        // Offset parsing avoids a second full receipt copy. Ordinary decode still requires ZFRn.
        // Decode native errors first so cancellation remains InterruptedIOException.
        if (format == OfficeReaderFormat.PPTX && wire[19] == '1'.code.toByte())
            throw IOException("PPTX reader receipt requires slide geometry metadata")
        val page = decode(wire, state, region, 16)
        if (page.format != RenderedPage.PNG || page.cachedShadowBytes() != null)
            throw IOException("Unsupported reader paint payload")
        val applied = decision == 1
        if (base != null && applied != base.semanticApplied)
            throw IOException("Reader detail changed the whole-page paint policy")
        // A crop of the same retained source/font layout cannot change pagination.
        // Native errors were decoded above; they intentionally carry zero page fields.
        if (base != null && page.pageCount != base.pageCount)
            throw IOException("Reader detail changed the retained page count")
        return WordReaderPage(page, WordReaderContext(owner, state.sourceKey, state.generation,
            state.page, fontGeneration, palette, applied, page.pageCount, format))
    }

    @Volatile private var module: RenderProcess.Module? = null
    internal val retainedSlideModule get() = module?.takeIf { it.packaged }
    private val cache = RenderCache()
    private val systemDiagramFontInspections = SystemDiagramFontInspections()
    @JvmStatic fun configure(executable: File, launcher: File, privateCache: File) {
        module = RenderProcess.Module(executable, launcher, privateCache)
    }
    @JvmStatic fun configure(context: android.content.Context) {
        module = moduleFor(context)
    }
    internal fun moduleFor(context: android.content.Context): RenderProcess.Module {
        val native = File(context.applicationInfo.nativeLibraryDir)
        val directory = cache.prepare(context.cacheDir, android.os.Process.myPid()) { File("/proc/$it").exists() }
        return RenderProcess.Module(File(native, "liballrender.so"), File(native, "liballrun.so"), directory,
            packaged = true)
    }
    internal fun documentFontInspector(context: android.content.Context): DocumentFontInspector {
        val application = context.applicationContext
        return DocumentFontInspector { file, check ->
            check()
            if (module == null) synchronized(this) { if (module == null) configure(application) }
            validateInspectionFile(file)
            val wire = inspectFont(module, file, check)
            check()
            NativeDocumentFonts.inspection(wire)
        }
    }

    internal fun diagramSystemFontInspector(context: android.content.Context):
        (File, String, () -> Unit) -> InspectedDocumentFont {
        if (module == null) synchronized(this) { if (module == null) configure(context.applicationContext) }
        val installed = requireNotNull(module)
        return { file, sha256, check ->
            check()
            validateInspectionFile(file)
            systemDiagramFontInspections.inspect(installed, sha256, check) { inspectFont(installed, file, check) }
        }
    }

    private fun validateInspectionFile(file: File) {
        if (!file.isFile || file.length() !in 1..NativeDocumentFonts.MAX_FONT_BYTES.toLong())
            throw IOException("Font supports 1 byte through 32 MiB")
    }

    private fun inspectFont(installed: RenderProcess.Module?, file: File, check: () -> Unit): ByteArray =
        RenderProcess.run(installed, null, file, 0, 0, 0, Check { check(); false }, inspectFont = true)

    internal fun workbook(snapshot: File, fonts: DocumentFontSnapshot?): WorkbookProcess =
        WorkbookProcess(module ?: throw IOException("Worksheet renderer unavailable"), snapshot, fonts)
    @JvmStatic fun isAvailable(): Boolean = module?.available() == true
    private fun extension(name: String?): String {
        if (name == null) return ""
        val at = name.lastIndexOf('.')
        return if (at < 0) "" else name.substring(at + 1).lowercase(Locale.ROOT)
    }
    @JvmStatic fun kind(name: String?): Int = when (extension(name)) {
        "docx", "docm", "dotx", "dotm" -> 1
        "pptx", "pptm", "ppsx", "ppsm", "potx", "potm" -> 2
        "xlsx", "xlsm", "xltx", "xltm" -> 3
        else -> 0
    }
    @JvmStatic fun supportsName(name: String?): Boolean = kind(name) != 0

    @JvmStatic @Throws(IOException::class)
    fun render(ownedSnapshot: ByteArray?, name: String?, state: ViewState?, maxSide: Int, check: Check?): RenderedPage {
        if (ownedSnapshot == null || ownedSnapshot.isEmpty() || ownedSnapshot.size > INPUT_LIMIT)
            throw IOException("Visual input supports 1 byte through 16 MiB")
        requireNotNull(state) { "state" }
        if (maxSide < 128 || maxSide > SIDE_LIMIT) throw IOException("Visual output side supports 128 through 2800")
        val kind = kind(name)
        if (kind == 0) throw IOException("No visual renderer for this format")
        val poll = Check { Thread.currentThread().isInterrupted || check?.cancelled() == true }
        if (poll.cancelled()) throw InterruptedIOException("Visual preview cancelled")
        val installed = module
        if (installed == null || !installed.available()) throw IOException("Visual renderer module is unavailable")
        val immutable = ownedSnapshot.clone()
        val wire = RenderProcess.run(installed, immutable, null, kind, state.page, maxSide, poll)
        if (poll.cancelled()) throw InterruptedIOException("Visual preview cancelled")
        return decode(wire, state)
    }

    /** The caller owns this immutable private snapshot until rendering completes. */
    @JvmStatic @Throws(IOException::class)
    fun renderFile(snapshot: File, name: String, state: ViewState, maxSide: Int, check: Check?): RenderedPage =
        renderFileWithFonts(snapshot, name, state, maxSide, check, null)

    internal fun renderFileWithFonts(snapshot: File, name: String, state: ViewState, maxSide: Int,
        check: Check?, fonts: DocumentFontSnapshot?, printWidth: Int = 0, onPrintText: ((ByteArray) -> Unit)? = null): RenderedPage {
        if (!snapshot.isFile || snapshot.length() !in 1..INPUT_LIMIT.toLong())
            throw IOException("Visual input supports 1 byte through 16 MiB")
        if (maxSide !in 128..SIDE_LIMIT) throw IOException("Visual output side supports 128 through 2800")
        val kind = kind(name)
        if (kind == 0) throw IOException("No visual renderer for this format")
        val poll = Check { Thread.currentThread().isInterrupted || check?.cancelled() == true }
        if (poll.cancelled()) throw InterruptedIOException("Visual preview cancelled")
        val installed = module
        if (installed == null || !installed.available()) throw IOException("Visual renderer module is unavailable")
        var usage: DocumentFontUsage? = null
        val wire = RenderProcess.run(installed, null, snapshot, kind, state.page, maxSide, poll, fonts = fonts,
            printWidth = printWidth, onPrintText = onPrintText,
            onFontReport = fonts?.takeIf { kind in 1..2 }?.let { lease ->
                { report -> usage = NativeDocumentFonts.usage(report, lease.generation, state.page) }
            })
        if (poll.cancelled()) throw InterruptedIOException("Visual preview cancelled")
        return decode(wire, state).also { it.fontUsage = usage }
    }

    internal val packagedOfficeReaderAvailable get() = module?.packaged == true

    internal data class WordBootstrap(
        val width: Int, val height: Int, val pageCount: Int, val note: String, val text: PageText,
    )

    internal fun wordBootstrap(snapshot: File, fonts: DocumentFontSnapshot?, check: Check,
        onFontUsage: (DocumentFontUsage) -> Unit): WordBootstrap {
        if (!snapshot.isFile || snapshot.length() !in 1..INPUT_LIMIT.toLong())
            throw IOException("Visual input supports 1 byte through 16 MiB")
        val poll = Check { Thread.currentThread().isInterrupted || check.cancelled() }
        if (poll.cancelled()) throw InterruptedIOException("Visual preview cancelled")
        val packaged = module?.takeIf { it.packaged } ?: throw IOException("Packaged Office reader unavailable")
        var usage: DocumentFontUsage? = null
        val completion = RenderProcess.runCompleted(packaged, null, snapshot, 1, 0, 0, poll,
            fonts = fonts, onFontReport = fonts?.let { lease ->
                { report -> usage = NativeDocumentFonts.usage(report, lease.generation, 0) }
            }, wordBootstrap = true)
        if (poll.cancelled()) throw InterruptedIOException("Visual preview cancelled")
        val layout = decodeWordBootstrap(completion.wire, completion.exitCode)
        if (poll.cancelled()) throw InterruptedIOException("Visual preview cancelled")
        usage?.let(onFontUsage)
        return layout
    }

    internal fun decodeWordBootstrap(wire: ByteArray, exitCode: Int): WordBootstrap {
        if (wire.size !in WORD_BOOTSTRAP_HEADER..WORD_BOOTSTRAP_LIMIT ||
            wire[0] != 'W'.code.toByte() || wire[1] != 'M'.code.toByte() ||
            wire[2] != 'B'.code.toByte() || wire[3] != '1'.code.toByte())
            throw IOException("Unsupported Word bootstrap receipt")
        val b = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN).apply { position(4) }
        val status = b.int
        val width = b.int
        val height = b.int
        val pages = b.int
        val noteSize = b.int
        val textSize = b.int
        val reserved = b.int
        if (reserved != 0 || noteSize !in 0..WORD_BOOTSTRAP_NOTE_LIMIT || textSize !in 0..TEXT_RECEIPT_LIMIT ||
            noteSize + textSize != b.remaining())
            throw IOException("Invalid Word bootstrap receipt lengths")
        val note = try {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(wire, b.position(), noteSize)).toString()
        } catch (failure: java.nio.charset.CharacterCodingException) {
            throw IOException("Invalid Word bootstrap note encoding", failure)
        }
        if (status == 0 && exitCode == 1 && width == 0 && height == 0 && pages == 0 && textSize == 0) {
            if (note == "CANCELLED") throw InterruptedIOException("Visual preview cancelled")
            throw IOException(note.ifEmpty { "Word layout unavailable" })
        }
        if (status != 1 || exitCode != 0 || width !in 1..OFFICE_BASE_SIDE ||
            height !in 1..OFFICE_BASE_SIDE || pages !in 1..PAGE_LIMIT || textSize < 32)
            throw IOException("Invalid Word bootstrap receipt")
        return WordBootstrap(width, height, pages, note,
            decodeText(wire.copyOfRange(b.position() + noteSize, wire.size), 0, pages))
    }

    internal fun renderWordReader(stamp: WordReaderStamp, side: Int, region: PageRegion?,
        base: WordReaderRetainedBase?, fonts: DocumentFontSnapshot?, poll: Check, deadlineNanos: Long? = null):
        Pair<RenderedPage, WordReaderRetainedBase> {
        val file = File(stamp.inputPath)
        if (!file.isFile || file.length() !in 1..INPUT_LIMIT.toLong())
            throw IOException("Visual input supports 1 byte through 16 MiB")
        require((region == null) == (base == null))
        require(base == null || base.full.stamp === stamp)
        var full: WordReaderCommand.Full? = null
        var usage: DocumentFontUsage? = null
        val packaged = module?.takeIf { it.packaged } ?: throw IOException("Packaged Office reader unavailable")
        val completion = RenderProcess.runCompleted(packaged, null, file, stamp.format.kind, stamp.state.page, side, poll,
            region = region, deadlineNanos = deadlineNanos, fonts = fonts, onFontReport = fonts?.let { lease ->
                { report -> usage = NativeDocumentFonts.usage(report, lease.generation, stamp.state.page) }
            }, readerCommand = { output ->
                if (region == null) WordReaderCommand.Full(stamp, output.absolutePath, side).also { full = it }
                else WordReaderCommand.Detail(requireNotNull(base), output.absolutePath, region)
            })
        if (poll.cancelled()) throw InterruptedIOException("Visual preview cancelled")
        if (base != null && base.usesAuthoredRegion) {
            val page = decodeAuthoredSlideDetail(completion.wire, base, requireNotNull(region), completion.exitCode)
            page.fontUsage = usage
            return page to base
        }
        val decoded = decodeWordDisplay(completion.wire, stamp.state, stamp.palette, stamp.owner,
            stamp.fontGeneration, region, base?.context, completion.exitCode, stamp.format)
        if (stamp.format == OfficeReaderFormat.PPTX && region == null &&
            maxOf(decoded.page.width, decoded.page.height) > side)
            throw IOException("Reader slide exceeds requested raster size")
        decoded.page.fontUsage = usage
        return decoded.page to (base ?: WordReaderRetainedBase.bind(requireNotNull(full), decoded.context))
    }

    internal fun decodeAuthoredSlideDetail(wire: ByteArray?, base: WordReaderRetainedBase,
        region: PageRegion, exitCode: Int): RenderedPage {
        require(base.usesAuthoredRegion)
        // Decode cancellation and worker error receipts before accepting a successful page.
        val page = decodeRegion(wire, base.full.stamp.state, region)
        if (exitCode != 0 || page.pageCount != base.context.pageCount)
            throw IOException("Authored slide detail differs from the retained base or worker failed")
        return page
    }

    /** Render original document geometry directly into a bounded source-region raster. */
    @JvmStatic @Throws(IOException::class)
    fun renderRegionFile(snapshot: File, name: String, state: ViewState, region: PageRegion, check: Check?): RenderedPage =
        renderRegionFileWithFonts(snapshot, name, state, region, check, null)

    internal fun renderRegionFileWithFonts(snapshot: File, name: String, state: ViewState, region: PageRegion,
        check: Check?, fonts: DocumentFontSnapshot?): RenderedPage {
        if (!snapshot.isFile || snapshot.length() !in 1..INPUT_LIMIT.toLong())
            throw IOException("Visual input supports 1 byte through 16 MiB")
        val kind = kind(name)
        if (kind == 0) throw IOException("No visual renderer for this format")
        val poll = Check { Thread.currentThread().isInterrupted || check?.cancelled() == true }
        if (poll.cancelled()) throw InterruptedIOException("Visual preview cancelled")
        val installed = module
        if (installed == null || !installed.available()) throw IOException("Visual renderer module is unavailable")
        var usage: DocumentFontUsage? = null
        val wire = RenderProcess.run(installed, null, snapshot, kind, state.page, 0, poll, region, fonts = fonts,
            onFontReport = fonts?.takeIf { kind in 1..2 }?.let { lease ->
                { report -> usage = NativeDocumentFonts.usage(report, lease.generation, state.page) }
            })
        if (poll.cancelled()) throw InterruptedIOException("Visual preview cancelled")
        return decodeRegion(wire, state, region).also { it.fontUsage = usage }
    }

    @JvmStatic @Throws(IOException::class)
    fun decode(wire: ByteArray?, state: ViewState): RenderedPage = decode(wire, state, null)

    @JvmStatic @Throws(IOException::class)
    fun decodeRegion(wire: ByteArray?, state: ViewState, region: PageRegion): RenderedPage = decode(wire, state, region)

    /** Fallback only: normal base receipts already contain the same page's selection layout. */
    internal fun textFile(snapshot: File, name: String, state: ViewState, pageCount: Int, check: Check?,
        fonts: DocumentFontSnapshot? = null, adaptiveBase: WordReaderRetainedBase? = null): PageText? {
        val kind = kind(name)
        if (kind !in 1..2) return null
        if (!snapshot.isFile || snapshot.length() !in 1..INPUT_LIMIT.toLong())
            throw IOException("Visual input supports 1 byte through 16 MiB")
        val poll = Check { Thread.currentThread().isInterrupted || check?.cancelled() == true }
        require(adaptiveBase == null || adaptiveBase.full.stamp.state === state &&
            adaptiveBase.context.pageCount == pageCount)
        val result = RenderProcess.runCompleted(module, null, snapshot, kind, state.page, 0, poll,
            textOnly = true, fonts = fonts, adaptiveText = adaptiveBase)
        val text = decodeText(result.wire, state.page, pageCount)
        if (adaptiveBase != null && result.exitCode != 0) throw IOException("Adaptive slide text worker failed")
        return text
    }

    internal fun selectionFile(snapshot: File, name: String, state: ViewState, pageCount: Int,
        startX: Float, startY: Float, endX: Float, endY: Float, check: Check?, fonts: DocumentFontSnapshot? = null,
        adaptiveBase: WordReaderRetainedBase? = null,
    ): PageSelectionContext {
        val kind = kind(name)
        require(kind in 1..2) { "No measured selection renderer for this format" }
        require(listOf(startX, startY, endX, endY).all { it.isFinite() && it in 0f..1f })
        if (!snapshot.isFile || snapshot.length() !in 1..INPUT_LIMIT.toLong())
            throw IOException("Visual input supports 1 byte through 16 MiB")
        val poll = Check { Thread.currentThread().isInterrupted || check?.cancelled() == true }
        require(adaptiveBase == null || adaptiveBase.full.stamp.state === state &&
            adaptiveBase.context.pageCount == pageCount)
        val result = RenderProcess.runCompleted(module, null, snapshot, kind, state.page, 0, poll,
            selection = floatArrayOf(startX, startY, endX, endY), fonts = fonts, adaptiveText = adaptiveBase)
        val context = decodeSelection(result.wire, state.page, pageCount)
        if (adaptiveBase != null && result.exitCode != 0) throw IOException("Adaptive slide selection worker failed")
        return context
    }

    internal fun decodeSelection(wire: ByteArray, page: Int, pageCount: Int): PageSelectionContext {
        if (wire.size !in (548 + 36)..TEXT_RECEIPT_LIMIT || wire[0] != 90.toByte() || wire[1] != 70.toByte() ||
            wire[2] != 83.toByte() || wire[3] != 49.toByte()) throw IOException("Invalid text selection receipt")
        val b = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN).apply { position(4) }
        val origin = b.int; val total = b.int
        val startFrom = b.int; val startUntil = b.int; val endFrom = b.int; val endUntil = b.int
        val width = b.float; val height = b.float
        val outside = ByteArray(512); b.get(outside)
        val source = try { decodeText(wire.copyOfRange(b.position(), wire.size), page, pageCount) }
            catch (failure: IOException) {
                if (failure.message == "Selection range exceeds limit") throw PageSelectionLimitException()
                throw failure
            }
        return try { PageSelectionContext(source, origin, total, startFrom, startUntil, endFrom, endUntil,
            width, height, outside) }
        catch (failure: IllegalArgumentException) { throw IOException("Invalid text selection context", failure) }
    }

    internal fun decodeText(wire: ByteArray, page: Int, pageCount: Int): PageText {
        if (wire.size !in 32..TEXT_RECEIPT_LIMIT || wire[0] != 90.toByte() || wire[1] != 70.toByte() ||
            wire[2] != 84.toByte() || wire[3] !in byteArrayOf(49, 50, 51))
            throw IOException("Invalid page text receipt")
        val fine = wire[3] == 51.toByte()
        if (fine && wire.size < 36) throw IOException("Invalid page text header")
        val directional = wire[3] >= 50.toByte()
        val boxBytes = if (directional) 28L else 24L
        val b = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN).apply { position(4) }
        val status = b.int; val actualPage = b.int; val actualCount = b.int; val complete = b.int
        val textBytes = b.int; val count = b.int; val glyphCount = if (fine) b.int else 0; val noteBytes = b.int
        if (status !in 0..1 || complete !in 0..1 || textBytes !in 0..32768 || count !in 0..4096 || glyphCount !in 0..(4096 - count) || noteBytes !in 0..8192 ||
            boxBytes * (count + glyphCount) + textBytes + noteBytes != b.remaining().toLong()) throw IOException("Invalid page text lengths")
        fun readBoxes(size: Int): List<TextBox> = ArrayList<TextBox>(size).apply { repeat(size) {
            val start = b.int; val end = b.int
            val left = b.float; val top = b.float; val right = b.float; val bottom = b.float
            val rtl = if (!directional) null else when (b.int) {
                0 -> null
                1 -> false
                2 -> true
                else -> throw IOException("Invalid page text direction")
            }
            add(TextBox(start, end, left, top, right, bottom, resolvedRtl = rtl))
        } }
        val boxes = readBoxes(count)
        val glyphs = readBoxes(glyphCount)
        fun utf8(size: Int): String {
            val bytes = ByteArray(size); b.get(bytes)
            return try { StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString() }
            catch (error: java.nio.charset.CharacterCodingException) { throw IOException("Invalid page text encoding", error) }
        }
        val text = utf8(textBytes); val note = utf8(noteBytes)
        if (status == 0) {
            if (note == "CANCELLED") throw InterruptedIOException("Visual preview cancelled")
            throw IOException(note.ifEmpty { "Page text unavailable" })
        }
        if (actualPage != page || actualCount != pageCount || actualCount !in 1..PAGE_LIMIT || page !in 0 until actualCount || noteBytes != 0)
            throw IOException("Page text does not match the visual page")
        for (index in 1 until boxes.size)
            if (boxes[index - 1].end > boxes[index].start) throw IOException("Page text ranges are not ordered")
        for (index in 1 until glyphs.size)
            if (glyphs[index - 1].end > glyphs[index].start) throw IOException("Page glyph ranges are not ordered")
        return try { PageText(text, java.util.Collections.unmodifiableList(boxes), complete == 1,
            java.util.Collections.unmodifiableList(glyphs)) }
        catch (error: IllegalArgumentException) { throw IOException("Invalid page text geometry", error) }
    }

    private fun decode(wire: ByteArray?, state: ViewState, region: PageRegion?, offset: Int = 0): RenderedPage {
        val size = (wire?.size ?: 0) - offset
        if (wire == null || size < 32 || size > OUTPUT_LIMIT + RECEIPT_OVERHEAD)
            throw IOException("Invalid visual renderer receipt")
        if (wire[offset] != 'Z'.code.toByte() || wire[offset + 1] != 'F'.code.toByte() ||
            wire[offset + 2] != 'R'.code.toByte() || wire[offset + 3] !in byteArrayOf('1'.code.toByte(), '2'.code.toByte(), '3'.code.toByte(), '4'.code.toByte(), '5'.code.toByte(), '6'.code.toByte()))
            throw IOException("Unsupported visual receipt version")
        val hasShadows = wire[offset + 3] == '5'.code.toByte() || wire[offset + 3] == '6'.code.toByte()
        if (hasShadows && size > OUTPUT_LIMIT) throw IOException("Shadow receipt exceeds the visual output limit")
        val regionReceipt = wire[offset + 3] == '3'.code.toByte() || wire[offset + 3] == '6'.code.toByte()
        if (regionReceipt != (region != null)) throw IOException("Visual receipt does not match the requested region")
        val hasRegions = wire[offset + 3] != '1'.code.toByte()
        val hasText = wire[offset + 3] == '4'.code.toByte() || hasShadows
        if ((hasRegions && size < 36) || (regionReceipt && size < 52) || (hasText && size < 40) || (hasShadows && size < (if (regionReceipt) 60 else 44)))
            throw IOException("Invalid visual renderer receipt")
        val b = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN)
        b.position(offset + 4)
        val format = b.int
        val w = b.int
        val h = b.int
        val page = b.int
        val pages = b.int
        val noteLen = b.int
        val dataLen = b.int
        val count = if (hasRegions) b.int else -1
        val textLen = if (hasText) b.int else 0
        if (hasText && textLen !in 32..TEXT_RECEIPT_LIMIT && !(hasShadows && textLen == 0))
            throw IOException("Invalid bundled page text size")
        val shadowLen = if (hasShadows) b.int else 0
        if (hasShadows && shadowLen !in 33..OUTPUT_LIMIT) throw IOException("Invalid bundled shadow coverage size")
        if (regionReceipt) {
            val requested = requireNotNull(region)
            if (b.float != requested.left || b.float != requested.top || b.float != requested.right || b.float != requested.bottom)
                throw IOException("Visual receipt region changed")
        }
        if (count !in -1..64) throw IOException("Invalid visual raster-region count")
        val regionBytes = count.coerceAtLeast(0) * 16
        if (noteLen < 0 || noteLen > 8192 || dataLen < 0 || dataLen > OUTPUT_LIMIT ||
            dataLen.toLong() + shadowLen > OUTPUT_LIMIT ||
            noteLen.toLong() + dataLen + regionBytes + textLen + shadowLen != b.remaining().toLong())
            throw IOException("Invalid visual receipt lengths")
        var validRegions = count >= 0
        val regions = ArrayList<RasterRegion>(count.coerceAtLeast(0))
        repeat(count.coerceAtLeast(0)) {
            val l = b.float; val t = b.float; val r = b.float; val bottom = b.float
            if (!l.isFinite() || !t.isFinite() || !r.isFinite() || !bottom.isFinite() ||
                l < 0f || t < 0f || r > 1f || bottom > 1f || r <= l || bottom <= t) validRegions = false
            else regions.add(RasterRegion(l, t, r, bottom))
        }
        val rasterRegions = if (validRegions) java.util.Collections.unmodifiableList(regions) else null
        val note = ByteArray(noteLen)
        b.get(note)
        val message = String(note, StandardCharsets.UTF_8)
        if (format == 0) {
            if (message == "CANCELLED") throw InterruptedIOException("Visual preview cancelled")
            throw IOException(message)
        }
        val sideLimit = if (regionReceipt) PageRegion.MAX_EDGE else SIDE_LIMIT
        if ((format != 1 && format != 2) || w < 1 || h < 1 || w > sideLimit || h > sideLimit ||
            w.toLong() * h > PIXEL_LIMIT || pages < 1 || pages > PAGE_LIMIT || page < 0 ||
            page >= pages || page != state.page || dataLen < 8) throw IOException("Invalid visual page metadata")
        if (region != null && (format != RenderedPage.PNG || w != region.width || h != region.height))
            throw IOException("Visual receipt dimensions differ from the requested region")
        val data = ByteArray(dataLen)
        b.get(data)
        if (format == 1) {
            if (dataLen < 24 || data[0] != 137.toByte() || data[1] != 'P'.code.toByte() ||
                data[2] != 'N'.code.toByte() || data[3] != 'G'.code.toByte())
                throw IOException("Visual PNG data is invalid")
            val png = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
            if (png.getInt(16) != w || png.getInt(20) != h)
                throw IOException("Visual PNG dimensions differ from receipt")
        } else if (data[0] != '%'.code.toByte() || data[1] != 'P'.code.toByte() ||
            data[2] != 'D'.code.toByte() || data[3] != 'F'.code.toByte() || data[4] != '-'.code.toByte())
            throw IOException("Visual PDF data is invalid")
        val pageText = if (textLen != 0) {
            val text = ByteArray(textLen); b.get(text); decodeText(text, page, pages)
        } else null
        val shadow = if (hasShadows) ByteArray(shadowLen).also { bytes ->
            if (format != RenderedPage.PNG) throw IOException("Shadow coverage requires a raster page")
            b.get(bytes)
            val png = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            if (png.getLong(0) != 0x89504e470d0a1a0aUL.toLong() || png.getInt(8) != 13 ||
                png.getInt(12) != 0x49484452 || png.getInt(16) != w || png.getInt(20) != h ||
                bytes[24] != 8.toByte() || bytes[25] != 6.toByte())
                throw IOException("Invalid shadow coverage PNG")
        } else null
        return RenderedPage(format, w, h, page, pages, message, data, state, rasterRegions, pageText, shadow)
    }
}
