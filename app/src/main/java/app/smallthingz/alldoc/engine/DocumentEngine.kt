package app.smallthingz.alldoc.engine

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import app.smallthingz.alldoc.core.DescriptorFlags
import app.smallthingz.alldoc.fonts.DocumentFontSnapshot
import app.smallthingz.alldoc.fonts.DocumentFontUsage
import android.system.OsConstants
import android.system.StructPollfd
import app.smallthingz.alldoc.core.DocumentFormats
import app.smallthingz.alldoc.core.DocumentParser
import app.smallthingz.alldoc.core.DocumentProbe
import app.smallthingz.alldoc.core.TexSource
import app.smallthingz.alldoc.core.takeScalarSafe
import app.smallthingz.alldoc.pdf.PdfDocument
import app.smallthingz.alldoc.render.DocRenderCore
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.BitmapTheme
import app.smallthingz.alldoc.theme.RegionThemeContext
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.security.MessageDigest

/** Local, worker-only document admission. Every descriptor and snapshot has one owner. */
object DocumentEngine {
    internal const val PDF_INPUT_LIMIT = 128L * 1024 * 1024
    private val PDF_HEADER = "%PDF-".toByteArray(Charsets.US_ASCII)
    fun open(context: Context, uri: Uri, signal: CancellationSignal, password: String? = null): DocumentSession {
        require(uri.scheme == "content") { "Open this document through Android's file picker or a content provider." }
        signal.throwIfCanceled()
        val resolver = context.contentResolver
        var name = uri.lastPathSegment?.substringAfterLast('/')?.takeScalarSafe(256) ?: "Document"
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null, signal)?.use {
            if (it.moveToFirst() && !it.isNull(0)) name = it.getString(0).takeScalarSafe(256)
        }
        val mime = resolver.getType(uri)
        val fd = resolver.openFileDescriptor(uri, "r", signal) ?: throw IOException("The provider did not return a document.")
        return open(context, fd, name, mime, signal, password)
    }

    /** Adopts fd immediately, including cancellation and failed opens. */
    fun open(context: Context, fd: ParcelFileDescriptor, displayName: String, mimeType: String?, signal: CancellationSignal,
        password: String? = null, rawText: Boolean = false): DocumentSession {
        fd.use {
            signal.throwIfCanceled()
            PdfDocument.configure(context)
            val name = displayName.takeScalarSafe(256).ifBlank { "Document" }
            if (rawText || DocumentFormats.excludedTextName(name)) throw IOException("This file type is not supported.")
            val mime = mimeType?.substringBefore(';')?.take(128) ?: "application/octet-stream"
            val prefix = ByteArray(8)
            val seekable = try { Os.pread(fd.fileDescriptor, prefix, 0, prefix.size, 0); true } catch (_: android.system.ErrnoException) { false }
            val isPdf = prefix.copyOf(5).contentEquals(PDF_HEADER)
            if (isPdf && seekable) {
                // PdfRenderer seeks during construction; dup would move the caller's shared offset.
                val independent = try {
                    ParcelFileDescriptor.open(File("/proc/self/fd/${fd.fd}"), ParcelFileDescriptor.MODE_READ_ONLY)
                } catch (_: java.io.FileNotFoundException) { null } catch (_: SecurityException) { null }
                if (independent != null) return openPdf(independent, name, password, signal, emptyList())
                // A granted descriptor may be readable even when reopening its inode is denied.
            }
            val directory = storage(context)
            val snapshot = File.createTempFile("document-", ".bin", directory)
            try { copyInput(fd, snapshot, if (isPdf) PDF_INPUT_LIMIT else DocumentParser.INPUT_LIMIT.toLong(), seekable, signal,
                pdfHeaderLimit = PDF_INPUT_LIMIT,
                richInputName = name, richInputMimeType = mime) }
            catch (failure: Throwable) { snapshot.delete(); throw failure }
            return openSnapshot(context, snapshot, name, mime, signal, password, rawText)
        }
    }

    /** Adopts an exclusively owned temporary file, including failed/cancelled opens. */
    internal fun openSnapshot(context: Context, snapshot: File, displayName: String, mimeType: String?,
        signal: CancellationSignal, password: String? = null, rawText: Boolean = false,
        timing: ReaderTiming? = null, fonts: DocumentFontSnapshot? = null,
        preparedDiagramFonts: DiagramFontPlan? = null,
        acquireDiagramFonts: ((DocumentFontSnapshot, CancellationSignal) -> DiagramFontPlan)? = null,
        wordLayoutOnly: Boolean = false,
        admitFontsAfterRouting: ((platformPdf: Boolean) -> DocumentFontSnapshot?)? = null): DocumentSession {
        // Both input owners transfer at invocation, including cancellation before parsing.
        var pendingFonts = fonts
        var acquiredDiagramFonts: DiagramFontPlan? = null
        fun releaseUnusedFonts() {
            val unused = pendingFonts
            pendingFonts = null
            val unusedDiagram = acquiredDiagramFonts
            acquiredDiagramFonts = null
            var fontFailure: Throwable? = null
            var diagramFailure: Throwable? = null
            try { unused?.close() } catch (failure: Throwable) { fontFailure = failure }
            try { unusedDiagram?.close() } catch (failure: Throwable) { diagramFailure = failure }
            val failure = fontFailure ?: diagramFailure
            if (failure != null) {
                if (diagramFailure != null && diagramFailure !== failure) failure.addSuppressed(diagramFailure)
                throw failure
            }
        }
        fun diagramFonts(): DiagramFontPlan? {
            preparedDiagramFonts?.let { return it }
            val managed = pendingFonts ?: return null
            val acquire = acquireDiagramFonts ?: return null
            return acquire(managed, signal).also {
                acquiredDiagramFonts = it
                require(it.managedGeneration == managed.generation) {
                    "Prepared diagram fonts do not match the admitted managed inventory"
                }
                signal.throwIfCanceled()
            }
        }
        var result: DocumentSession? = null
        try {
            require(admitFontsAfterRouting == null || fonts == null && preparedDiagramFonts == null)
            require(preparedDiagramFonts == null || fonts?.generation == preparedDiagramFonts.managedGeneration) {
                "Prepared diagram fonts do not match the admitted managed inventory"
            }
            val name = displayName.takeScalarSafe(256).ifBlank { "Document" }
            if (rawText || DocumentFormats.excludedTextName(name)) throw IOException("This file type is not supported.")
            val pdfTiming = if (admitFontsAfterRouting != null) timing else null
            val identification = pdfTiming.measurePdfEnginePhase(ReaderTiming.Open.PdfEnginePhase.DOCUMENT_PROBE, signal) {
                DocumentProbe.file(snapshot) { signal.isCanceled }
            }
            val detected = identification.mime
            val suppliedMime = mimeType?.substringBefore(';')?.take(128)
            var renderName = DocumentProbe.openingName(name, suppliedMime, identification)
                ?: throw IOException("This file type is not supported.")
            var mime = DocumentFormats.mimeType(renderName) ?: detected ?: suppliedMime ?: "application/octet-stream"
            val inputLimit = if (detected == "application/pdf") PDF_INPUT_LIMIT else DocumentParser.INPUT_LIMIT.toLong()
            if (snapshot.length() > inputLimit)
                throw IOException("This document exceeds the ${inputLimit / (1024 * 1024)} MiB input limit.")
            signal.throwIfCanceled()
            val texSource = DocumentFormats.find(renderName)?.id == TexSource.FORMAT
            val platformPdf = !texSource && detected == "application/pdf"
            if (admitFontsAfterRouting != null) {
                if (platformPdf) {
                    pdfTiming?.confirmPdfEngineRoute()
                    pdfTiming.measurePdfEnginePhase(ReaderTiming.Open.PdfEnginePhase.FONT_ADMISSION, signal) {
                        pendingFonts = admitFontsAfterRouting(true)
                    }
                } else pendingFonts = admitFontsAfterRouting(false)
                signal.throwIfCanceled()
            }
            PdfDocument.configure(context)
            if (texSource) {
                val preview = DocumentParser.texPreview(snapshot) { signal.isCanceled }
                result = if (preview == null) PlainTextSession.open(snapshot, name, signal, timing, texSource = true)
                    else MarkdownSession(name, mime, preview, signal, context)
            } else if (platformPdf) {
                result = openPdf(ParcelFileDescriptor.open(snapshot, ParcelFileDescriptor.MODE_READ_ONLY),
                    name, password, signal, emptyList(), snapshot, pdfTiming)
            } else if (DocumentFormats.find(renderName)?.id == "iwork") {
                result = openIwork(context, snapshot, name, DocumentFormats.extension(renderName), mime, signal)
            } else {
                val document = DocumentParser.parseDocument(snapshot, renderName, displayName = name) { signal.isCanceled }
                if (identification.inconclusive && (renderName == "document.zip" || DocumentFormats.isNative(renderName))) {
                    renderName = when (document.format) {
                        "DOCX", "XLSX", "PPTX", "ODT", "ODS", "ODP", "ODG", "EPUB" -> "document.${document.format.lowercase()}"
                        else -> throw IOException("This archive document type is not supported.")
                    }
                    mime = requireNotNull(DocumentFormats.mimeType(renderName))
                }
                if (detected == "application/x-ole-storage") mime = when (document.format) {
                    "DOC" -> "application/msword"
                    "XLS" -> "application/vnd.ms-excel"
                    "PPT" -> "application/vnd.ms-powerpoint"
                    else -> throw IOException("This compound document type is not supported.")
                }
                if (document.format == "mermaid" || document.format == "graphviz") {
                    result = DiagramSession(context, name, mime, document, signal, fonts = pendingFonts,
                        preparedDiagramFonts = diagramFonts())
                } else if (document.markdown != null) {
                    result = MarkdownSession(name, mime, document, signal, context, fonts = pendingFonts,
                        preparedDiagramFonts = if (document.markdown.usesDiagramFonts) diagramFonts() else null)
                } else if (DocRenderCore.supportsName(renderName)) {
                    DocRenderCore.configure(context)
                    // OfficeSession consumes the font lease even if construction fails.
                    val officeFonts = pendingFonts
                    pendingFonts = null
                    result = try {
                        OfficeSession.open(snapshot, name, mime, document, signal, renderName,
                            fonts = officeFonts, wordLayoutOnly = wordLayoutOnly)
                    }
                    catch (error: IOException) {
                        signal.throwIfCanceled()
                        if (error is InterruptedIOException && Thread.currentThread().isInterrupted) throw error
                        if (document.sections.isEmpty()) throw error
                        TextSession(name, mime, document.copy(warnings = document.warnings +
                            "Original-layout view unavailable: ${error.message.orEmpty().takeScalarSafe(180)}"), signal)
                    }
                } else result = TextSession(name, mime, document, signal)
            }
            signal.throwIfCanceled()
            releaseUnusedFonts() // Diagram owners retain their own snapshot; other engines keep existing typography.
            return ownedDocumentSession(requireNotNull(result), OwnedDocumentInput(snapshot))
        } catch (failure: Throwable) {
            var sessionFailure: Throwable? = null
            var fontsFailure: Throwable? = null
            var inputFailure: Throwable? = null
            try { result?.close() } catch (closing: Throwable) { sessionFailure = closing }
            try { releaseUnusedFonts() } catch (closing: Throwable) { fontsFailure = closing }
            try {
                if (!snapshot.delete() && snapshot.exists()) throw IOException("Could not release document input")
            } catch (closing: Throwable) { inputFailure = closing }
            try {
                for (closing in arrayOf(sessionFailure, fontsFailure, inputFailure))
                    if (closing != null && closing !== failure) failure.addSuppressed(closing)
            } catch (_: Throwable) { throw failure }
            throw failure
        }
    }

    private fun openIwork(context: Context, snapshot: File, name: String, format: String, mime: String,
        signal: CancellationSignal): DocumentSession {
        var pending: File? = null
        var member: String? = null
        var child: DocumentSession? = null
        try {
            val document = DocumentParser.iwork(snapshot, { signal.isCanceled }) { part ->
                member = part
                File.createTempFile("preview-", ".bin", storage(context)).also { pending = it }.outputStream()
            }
            signal.throwIfCanceled()
            val file = pending ?: return TextSession(name, mime, document, signal)
            val part = requireNotNull(member)
            child = if (part.endsWith(".pdf"))
                openPdf(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), name, null, signal, document.warnings, file)
            else ImageSession(file, name, "image/jpeg", signal, document.warnings)
            return OwnedSession(PreviewSession(child, format, mime, part, document.warnings), file)
        } catch (failure: Throwable) {
            try { child?.close() } catch (closing: Throwable) { if (closing !== failure) failure.addSuppressed(closing) }
            try {
                pending?.let { if (!it.delete() && it.exists()) throw IOException("Could not release embedded preview") }
            } catch (closing: Throwable) { if (closing !== failure) failure.addSuppressed(closing) }
            throw failure
        }
    }

    private fun openPdf(fd: ParcelFileDescriptor, name: String, password: String?, signal: CancellationSignal,
        warnings: List<String>, snapshot: File? = null, timing: ReaderTiming? = null): DocumentSession {
        val pdf = if (snapshot == null) PdfDocument.open(fd, name, password, signal)
            else PdfDocument.openSnapshot(fd, name, password, signal, snapshot, timing)
        try { return PdfSession(pdf, name, warnings) }
        catch (failure: Throwable) {
            try { pdf.close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
            throw failure
        }
    }

    internal fun newSnapshot(context: Context): File = File.createTempFile("document-", ".bin", storage(context))

    private var storage: File? = null
    @Synchronized private fun storage(context: Context): File {
        storage?.let {
            check(it.isDirectory || it.mkdirs()) { "Cannot prepare private document storage" }
            return it
        }
        val directory = File(context.cacheDir, "documents-${android.os.Process.myPid()}")
        context.cacheDir.listFiles()?.filter { it.name.matches(Regex("documents-[0-9]+")) }?.forEach {
            if (it == directory || !File("/proc/${it.name.substringAfter('-')}").exists()) it.deleteRecursively()
        }
        check(directory.isDirectory || directory.mkdirs()) { "Cannot prepare private document storage" }
        storage = directory
        return directory
    }

    /** Rich opens identify their bounded prefix within this single copy. Null metadata retains the
     * caller's explicit/provisional raw-text or fingerprint-only budget without selecting a decoder. */
    internal fun copyInput(fd: ParcelFileDescriptor, file: File?, limit: Long, seekable: Boolean, signal: CancellationSignal,
        digest: MessageDigest? = null, pdfHeaderLimit: Long = limit, prefix: ByteArray? = null, idleTimeout: Boolean = false,
        richInputName: String? = null, richInputMimeType: String? = null,
        checkCurrent: () -> Unit = {}): Long {
        checkCurrent()
        var inputLimit = limit
        val header = if (pdfHeaderLimit > limit) ByteArray(5) else null
        var headerSize = 0
        val richPrefix = richInputName?.let { ByteArray(DocumentProbe.PREFIX_BYTES) }
        var richPrefixSize = 0
        var richPrefixResolved = richPrefix == null
        val size = fd.statSize
        val ceiling = maxOf(limit, pdfHeaderLimit)
        if (size > ceiling) throw IOException("This document exceeds the ${ceiling / (1024 * 1024)} MiB input limit.")
        var deadline = SystemClock.elapsedRealtime() + 30_000
        val poll = arrayOf(StructPollfd().apply { this.fd = fd.fileDescriptor; events = OsConstants.POLLIN.toShort() })
        val flags = if (seekable) null else DescriptorFlags.fcntl(fd, OsConstants.F_GETFL, 0)
        if (flags != null) DescriptorFlags.fcntl(fd, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
        var total = 0L
        fun resolveRichPrefix(truncated: Boolean) {
            if (richPrefixResolved) return
            richPrefixResolved = true
            if (DocumentFormats.excludedName(requireNotNull(richInputName)) ||
                DocumentProbe.excludedContent(requireNotNull(richPrefix).copyOf(richPrefixSize), truncated))
                throw IOException("This file type is not supported.")
            if (size > inputLimit) throw IOException("This document exceeds the ${inputLimit / (1024 * 1024)} MiB input limit.")
        }
        try { file?.let(::FileOutputStream).use { output ->
            val bytes = ByteArray(32 * 1024)
            while (true) {
                checkCurrent()
                signal.throwIfCanceled()
                if (SystemClock.elapsedRealtime() > deadline) throw IOException("The document provider took too long to read.")
                val requested = when {
                    !richPrefixResolved -> minOf(bytes.size, requireNotNull(richPrefix).size - richPrefixSize)
                    else -> bytes.size
                }
                val count = try {
                    if (seekable) Os.pread(fd.fileDescriptor, bytes, 0, requested, total)
                    else Os.read(fd.fileDescriptor, bytes, 0, requested)
                } catch (error: ErrnoException) {
                    if (error.errno == OsConstants.EINTR) continue
                    if (seekable || error.errno != OsConstants.EAGAIN) throw IOException("The document descriptor is not readable.", error)
                    try {
                        Os.poll(poll, 100)
                        if (poll[0].revents.toInt() and (OsConstants.POLLERR or OsConstants.POLLNVAL) != 0)
                            throw IOException("The document descriptor is not readable.")
                    } catch (interrupted: ErrnoException) {
                        if (interrupted.errno != OsConstants.EINTR) throw IOException("Could not wait for the document provider.", interrupted)
                    }
                    continue
                }
                if (count == 0) {
                    fd.checkError()
                    resolveRichPrefix(false)
                    break
                }
                if (header != null && headerSize < header.size) {
                    val copied = minOf(count, header.size - headerSize)
                    bytes.copyInto(header, headerSize, 0, copied)
                    headerSize += copied
                    if (headerSize == header.size && header.contentEquals(PDF_HEADER)) inputLimit = pdfHeaderLimit
                }
                if (!richPrefixResolved) {
                    bytes.copyInto(requireNotNull(richPrefix), richPrefixSize, 0, count)
                    richPrefixSize += count
                    if (richPrefixSize == DocumentProbe.PREFIX_BYTES) resolveRichPrefix(true)
                }
                if (prefix != null && total < prefix.size) {
                    val offset = total.toInt()
                    bytes.copyInto(prefix, offset, 0, minOf(count, prefix.size - offset))
                }
                if (count.toLong() > inputLimit - total || (header == null || headerSize == header.size) && size > inputLimit)
                    throw IOException("This document exceeds the ${inputLimit / (1024 * 1024)} MiB input limit.")
                total += count
                digest?.update(bytes, 0, count)
                output?.write(bytes, 0, count)
                if (idleTimeout) deadline = SystemClock.elapsedRealtime() + 30_000
            }
        } } finally {
            if (flags != null) {
                val current = DescriptorFlags.fcntl(fd, OsConstants.F_GETFL, 0)
                DescriptorFlags.fcntl(fd, OsConstants.F_SETFL,
                    (current and OsConstants.O_NONBLOCK.inv()) or (flags and OsConstants.O_NONBLOCK))
            }
        }
        checkCurrent()
        signal.throwIfCanceled()
        return total
    }
}

/** Source lifetime is independent of a backend; refreshing never retains a chain of
 * old renderers or gives two deleting owners the same input pathname. */
internal class OwnedDocumentInput(val file: File) {
    private var references = 1
    @Synchronized fun retain(): OwnedDocumentInput {
        check(references > 0) { "Document input already released" }
        references++
        return this
    }
    fun release() {
        val delete = synchronized(this) {
            check(references > 0) { "Document input already released" }
            --references == 0
        }
        if (delete) retryDelete()
    }
    /** A failed final unlink does not restore a reference; never decrement twice. */
    @Synchronized fun retryDelete() {
        check(references == 0) { "Document input is still retained" }
        if (!file.delete() && file.exists()) throw IOException("Could not release document input")
    }
}

internal open class OwnedSession internal constructor(
    private val delegate: DocumentSession,
    private val input: OwnedDocumentInput,
    override val nativeDiagramSession: NativeDiagramRenderSession? = delegate.nativeDiagramSession,
) : DocumentSession by delegate, OfficeRasterDiagnostics, NativeSheetRasterSource, NativeDiagramSessionOwner, PdfReaderDisplayOwner {
    override val pdfReaderDisplay get() = delegate.pdfReaderDisplay
    internal val originalPdfRenderDelegate get() = if (javaClass == OwnedSession::class.java) delegate.originalPdfRasterOwner else null
    constructor(delegate: DocumentSession, snapshot: File) : this(delegate, OwnedDocumentInput(snapshot))
    private var closed = false
    @Synchronized protected fun retainInput(): OwnedDocumentInput {
        check(!closed) { "Document is closed" }
        return input.retain()
    }
    override val nativeSheetRaster get() = delegate.nativeSheetRaster
    override fun pageShadow(index: Int, bitmap: Bitmap, signal: CancellationSignal): Bitmap? {
        signal.throwIfCanceled()
        return (delegate as? OfficeRasterDiagnostics)?.pageShadow(index, bitmap, signal)
    }
    override fun renderRegionRaster(index: Int, region: PageRegion, signal: CancellationSignal,
        withShadow: Boolean): OfficeSession.RegionRaster? {
        signal.throwIfCanceled()
        return (delegate as? OfficeRasterDiagnostics)?.renderRegionRaster(index, region, signal, withShadow)
    }
    override fun close() {
        synchronized(this) { if (closed) return; closed = true }
        try { delegate.close() }
        catch (failure: Throwable) {
            try { input.release() } catch (closing: Throwable) { failure.addSuppressed(closing) }
            throw failure
        }
        input.release()
    }
}

/** Capture the raw capability before notes decoration, which intentionally delegates
 * only ordinary DocumentSession operations. */
private fun ownedDocumentSession(raw: DocumentSession, input: OwnedDocumentInput): DocumentSession {
    (raw as? OfficeSession)?.bindReaderInput(input)
    val noted = withDocumentNotes(raw, input.file)
    return when {
        raw is DocumentFontRefreshableSession && raw is DocumentFontReportingSession && raw is DocumentFontPageRenderingSession ->
            FontPageReportingOwnedSession(noted, input, raw, raw, raw)
        raw is DocumentFontRefreshableSession && raw is DocumentFontReportingSession ->
            ReportingFontOwnedSession(noted, input, raw, raw)
        raw is DocumentFontRefreshableSession -> FontOwnedSession(noted, input, raw)
        else -> OwnedSession(noted, input, raw.nativeDiagramSession)
    }
}

private open class ReportingFontOwnedSession(delegate: DocumentSession, input: OwnedDocumentInput,
    refreshable: DocumentFontRefreshableSession, private val reporter: DocumentFontReportingSession) :
    FontOwnedSession(delegate, input, refreshable), DocumentFontReportingSession {
    override fun documentFontUsage(signal: CancellationSignal): DocumentFontUsage? {
        signal.throwIfCanceled()
        return reporter.documentFontUsage(signal)
    }
    override fun documentFontUsage(preferredPage: Int, signal: CancellationSignal): DocumentFontUsage? {
        signal.throwIfCanceled()
        return reporter.documentFontUsage(preferredPage, signal)
    }
}

private class FontPageReportingOwnedSession(delegate: DocumentSession, input: OwnedDocumentInput,
    refreshable: DocumentFontRefreshableSession, reporter: DocumentFontReportingSession,
    private val renderer: DocumentFontPageRenderingSession) :
    ReportingFontOwnedSession(delegate, input, refreshable, reporter), DocumentFontPageRenderingSession {
    override val officeDisplayRenderer get() = renderer.officeDisplayRenderer
    override val wordFitRenderer get() = renderer.wordFitRenderer
    override fun renderPageWithFontUsage(index: Int, width: Int, settings: ThemeSettings,
        signal: CancellationSignal): RenderedFontPage {
        signal.throwIfCanceled()
        return renderer.renderPageWithFontUsage(index, width, settings, signal)
    }
}

private open class FontOwnedSession(
    delegate: DocumentSession,
    input: OwnedDocumentInput,
    private val refreshable: DocumentFontRefreshableSession,
) : OwnedSession(delegate, input), DocumentFontRefreshableSession {
    override val documentFontGeneration = refreshable.documentFontGeneration
    override fun prepareFontRefresh(fonts: DocumentFontSnapshot, signal: CancellationSignal): PreparedFontSession {
        var input: OwnedDocumentInput? = null
        var prepared: PreparedFontSession? = null
        var consumedFonts = false
        try {
            input = retainInput()
            signal.throwIfCanceled()
            consumedFonts = true
            val candidate = refreshable.prepareFontRefresh(fonts, signal).also { prepared = it }
            signal.throwIfCanceled()
            check(candidate.fontGeneration == fonts.generation) { "Document font generation changed" }
            check((candidate.session as? DocumentFontRefreshableSession)?.documentFontGeneration == candidate.fontGeneration) {
                "Replacement session does not retain its document font generation"
            }
            val wrapped = ownedDocumentSession(candidate.session, requireNotNull(input))
            val result = PreparedFontSession(wrapped,
                candidate.info.copy(supportsNotes = candidate.info.supportsNotes || wrapped.info.supportsNotes), candidate.fontGeneration)
            candidate.takeSession()
            input = null // The replacement wrapper now owns this source reference.
            return result
        } catch (failure: Throwable) {
            try { prepared?.close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
            try { input?.release() } catch (closing: Throwable) { failure.addSuppressed(closing) }
            if (!consumedFonts) try { fonts.close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
            throw failure
        }
    }
}

internal class PreviewSession(private val delegate: DocumentSession, format: String, mime: String, private val part: String, warnings: List<String>) : DocumentSession by delegate, PdfReaderDisplayOwner {
    override val pdfReaderDisplay get() = delegate.pdfReaderDisplay
    internal val originalPdfRenderDelegate get() = delegate.originalPdfRasterOwner
    override val info = delegate.info.copy(format = format, mimeType = mime, fidelity = "EMBEDDED_PREVIEW_ONLY", warnings = (delegate.info.warnings + warnings + "Saved embedded preview; it may be stale or incomplete.").distinct())
    override val textInfo get() = info.copy(warnings = (delegate.textInfo.warnings + info.warnings).distinct())
    override fun printInfo(signal: CancellationSignal): DocumentInfo {
        val resolved = delegate.printInfo(signal)
        return info.copy(pageCount = resolved.pageCount, warnings = (resolved.warnings + info.warnings).distinct())
    }
    override fun renderPrintPageWithText(index: Int, width: Int, monochrome: Boolean, signal: CancellationSignal): PrintPage =
        PrintPage(renderPrintPage(index, width, signal), null)
    override fun writeText(writer: java.io.Writer, signal: CancellationSignal) {
        signal.throwIfCanceled(); writer.write(text(signal)); signal.throwIfCanceled()
    }
    override fun writeJson(writer: java.io.Writer, signal: CancellationSignal) {
        signal.throwIfCanceled(); writer.write(json(signal)); signal.throwIfCanceled()
    }
    override fun text(signal: CancellationSignal): String = "[Saved embedded preview; it may be stale or incomplete.]\n\n" + delegate.text(signal)
    override fun json(signal: CancellationSignal): String = org.json.JSONObject(delegate.json(signal)).apply {
        put("contentSource", "embedded-preview")
        put("previewPart", part)
        put("previewFormat", optString("format"))
        put("format", info.format)
        put("fidelity", info.fidelity)
        val existing = optJSONArray("warnings")
        val messages = buildList {
            if (existing != null) for (i in 0 until existing.length()) add(existing.getString(i))
            addAll(info.warnings)
        }.distinct()
        put("warnings", org.json.JSONArray(messages))
    }.toString()
}

/** The actual Original raster and theme route, through audited transparent wrappers only. */
internal val DocumentSession.originalPdfRasterOwner: PdfSession?
    get() = when (this) {
        is PdfSession -> this
        is OwnedSession -> originalPdfRenderDelegate
        is PreviewSession -> originalPdfRenderDelegate
        else -> null
    }

internal class PdfSession(private val pdf: PdfDocument, name: String, warnings: List<String>) : DocumentSession, PdfReaderDisplayOwner, PdfReaderDisplay {
    override val pdfReaderDisplay get() = this
    override fun renderAuthoredPage(index: Int, signal: CancellationSignal, widthForAspect: (Float) -> Int): Bitmap =
        themePage(index, pdf.renderAuthoredPage(index, signal, widthForAspect), ThemeSettings(ReadingMode.ORIGINAL), signal)
    override fun matchesCachedAuthoredRaster(index: Int, bitmap: Bitmap, widthForAspect: (Float) -> Int) =
        pdf.matchesCachedAuthoredRaster(index, bitmap, widthForAspect)
    override fun renderAuthoredMarginProbe(index: Int, width: Int, signal: CancellationSignal) =
        pdf.renderAuthoredMarginProbe(index, width, signal)
    override fun readerBase(index: Int, width: Int, paper: Int, ink: Int, signal: CancellationSignal, roughness: Int) =
        pdf.readerBase(index, width, paper, ink, signal, roughness)
    override fun readerBaseFromMarginProbe(index: Int, width: Int, paper: Int, ink: Int,
        probe: PdfMarginProbe, signal: CancellationSignal, roughness: Int) =
        pdf.readerBaseFromMarginProbe(index, width, paper, ink, probe, signal, roughness)
    override fun readerDetail(source: PdfReaderSource, region: PageRegion, signal: CancellationSignal) =
        pdf.readerDetail(source, region, signal)
    override val supportsPageRegions = true
    private var closed = false
    override val info = DocumentInfo(name, "application/pdf", "pdf", pdf.pageCount, pdf.textAvailable, "ORIGINAL_LAYOUT", warnings,
        supportsMargins = true, supportsOutline = true, supportsNotes = true,
        supportsPointSelection = pdf.supportsPointSelection, supportsPageText = pdf.supportsPageText,
        supportsPageSearch = pdf.supportsPageSearch, nativePageSearch = pdf.supportsPageSearch)
    override val textInfo get() = info.copy(fidelity = if (pdf.textAvailable) "extracted-text" else "metadata",
        warnings = info.warnings + "Text reading order may differ from page layout.")
    override fun rasterRegions(index: Int, signal: CancellationSignal): List<app.smallthingz.alldoc.theme.RasterRegion>? =
        pdf.rasterRegions(index, signal)
    override fun outline(signal: CancellationSignal) = pdf.outline(signal)
    override fun notes(signal: CancellationSignal) = pdf.notes(signal)
    override fun bodyText(signal: CancellationSignal) = pdf.text(signal)
    override fun pageAspect(index: Int, signal: CancellationSignal) = pdf.pageAspect(index, signal)
    override fun pageText(index: Int, signal: CancellationSignal) = pdf.pageText(index, signal)
    override fun searchPage(index: Int, query: String, remaining: Int, selected: NativePageMatchId?,
        signal: CancellationSignal) = pdf.searchPage(index, query, remaining, selected, signal)
    override fun selectPageText(index: Int, startX: Float, startY: Float, endX: Float, endY: Float,
        signal: CancellationSignal) = pdf.selectPageText(index, startX, startY, endX, endY, signal)
    override fun renderPrintPage(index: Int, width: Int, signal: CancellationSignal) = pdf.renderPrintPage(index, width, signal)
    override fun text(signal: CancellationSignal): String {
        val text = pdf.text(signal)
        return notesForExport(signal).appendToText(text)
    }
    override fun json(signal: CancellationSignal): String {
        val json = pdf.json(signal)
        return notesForExport(signal).appendTo(json)
    }
    override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
        return themePage(index, pdf.renderPage(index, width, signal), settings, signal)
    }
    override fun themePage(index: Int, bitmap: Bitmap, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
        try {
            validatePage(index, signal)
            // PDF pixels are already composited. Preserve them until the renderer can
            // recolor semantic paint operations without changing embedded images.
            return bitmap
        }
        catch (failure: Throwable) { if (!bitmap.isRecycled) bitmap.recycle(); throw failure }
    }
    @Synchronized override fun pageThemeContext(index: Int, settings: ThemeSettings, signal: CancellationSignal): RegionThemeContext? {
        validatePage(index, signal)
        return null
    }
    override fun renderRegion(index: Int, region: PageRegion, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
        renderRegionWithContext(index, region, settings, signal, null)
    override fun renderRegionWithContext(index: Int, region: PageRegion, settings: ThemeSettings, signal: CancellationSignal,
        context: RegionThemeContext?): Bitmap {
        validatePage(index, signal)
        require(context == null || context.settings == settings) { "Theme context belongs to different settings" }
        return pdf.renderRegion(index, region, signal)
    }
    @Synchronized private fun validatePage(index: Int, signal: CancellationSignal) {
        signal.throwIfCanceled()
        check(!closed) { "Document is closed" }
        require(index in 0 until info.pageCount) { "Invalid page" }
    }
    @Synchronized override fun close() {
        closed = true
        pdf.close()
    }
}

internal fun DocumentSession.rasterRegionsFor(index: Int, settings: ThemeSettings, signal: CancellationSignal): List<RasterRegion>? =
    if (settings.imageTreatment != ImageTreatment.RECOLOR && settings.mode != ReadingMode.ORIGINAL && settings.mode != ReadingMode.INVERT)
        rasterRegions(index, signal) else null

internal fun themed(source: Bitmap, settings: ThemeSettings, signal: CancellationSignal, rasterRegions: List<RasterRegion>? = null,
    context: RegionThemeContext? = null, region: PageRegion? = null, shadow: Bitmap? = null,
    admitted: List<android.graphics.Rect>? = null): Bitmap {
    try {
        val result = if (admitted == null) BitmapTheme.apply(source, settings, signal, rasterRegions, context, region, shadow)
            else {
                require(context == null && region == null && shadow == null) { "Admitted pixels require whole-parent sheet context" }
                BitmapTheme.applyAdmitted(source, settings, signal, rasterRegions, admitted)
            }
        if (result !== source) source.recycle()
        return result
    } catch (failure: Throwable) { source.recycle(); throw failure }
}
