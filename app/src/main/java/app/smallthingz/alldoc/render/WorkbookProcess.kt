package app.smallthingz.alldoc.render

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.Rect
import android.os.Build
import android.os.CancellationSignal
import android.os.Trace
import app.smallthingz.alldoc.engine.WorksheetRequestTiming
import app.smallthingz.alldoc.engine.WorksheetRequestTiming.Stage as WorksheetStage
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetCellRange
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.engine.SheetRenderAdmission
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.engine.SheetRenderSuperseded
import app.smallthingz.alldoc.engine.WorksheetPatchPixels
import app.smallthingz.alldoc.engine.WorkbookInfo
import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import org.json.JSONArray
import org.json.JSONObject
import app.smallthingz.alldoc.fonts.DocumentFontSnapshot
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Reader palette is explicit request identity; image pixels are never post-processed. */
internal data class WorksheetReaderPalette(val paper: Int, val body: Int) {
    init { require(paper ushr 24 == 255 && body ushr 24 == 255) }
    fun json(): JSONObject = JSONObject().put("version", 1).put("paper", paper and 0xffffff).put("body", body and 0xffffff)
    companion object {
        fun forSettings(settings: ThemeSettings): WorksheetReaderPalette? {
            val normalized = settings.normalized()
            if (normalized.mode != ReadingMode.ADAPTIVE && normalized.mode != ReadingMode.ADAPTIVE_LIGHT) return null
            val colors = DocumentColors.palette(normalized)
            return WorksheetReaderPalette(colors.background, colors.foreground)
        }
    }
}

/** Every request shares the visual-render permit. The owning session keeps [fonts] until close. */
internal class WorkbookProcess(private val module: RenderProcess.Module, private val snapshot: File,
    private val fonts: DocumentFontSnapshot? = null,
    private val launch: (ProcessBuilder) -> Process = { it.start() },
    private val allocateRaster: (Int, Int) -> Bitmap = { width, height ->
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    }) : Closeable {
    private var closed = false
    private var info: WorkbookInfo? = null
    fun workbook(signal: CancellationSignal): WorkbookInfo = request(signal) { info ?: error("Workbook metadata missing") }
    fun sheet(index: Int, signal: CancellationSignal): SheetGeometry = request(signal) { worker ->
        val frame = worker.exchange(JSONObject().put("op", "sheet").put("sheet", index), 2, signal)
        val sheet = WorkbookWire.sheet(frame.json)
        require(sheet.index == index && info!!.sheets.any { it.index == index }) { "Worksheet changed" }
        SheetGeometry(sheet, WorkbookWire.edges(frame.json, "rowEdges", sheet.rowCount, sheet.height),
            WorkbookWire.edges(frame.json, "columnEdges", sheet.columnCount, sheet.width), merges = WorkbookWire.merges(frame.json, sheet),
            omittedMergeBounds = WorkbookWire.omittedMergeBounds(frame.json, sheet))
    }
    data class Image(val bitmap: Bitmap, val regions: List<RasterRegion>?, val semanticApplied: Boolean = false)
    fun sheetText(range: SheetCellRange, signal: CancellationSignal): String = request(signal) { worker ->
        range.checked()
        val sheet = info!!.sheets.firstOrNull { it.index == range.sheet } ?: error("Worksheet unavailable")
        require(range.lastRow < sheet.rowCount && range.lastColumn < sheet.columnCount) { "Selection exceeds worksheet bounds" }
        val frame = worker.exchange(JSONObject().put("op", "text").put("sheet", range.sheet)
            .put("firstRow", range.firstRow).put("firstColumn", range.firstColumn)
            .put("lastRow", range.lastRow).put("lastColumn", range.lastColumn), 4, signal)
        val value = frame.json
        check(value.getInt("sheet") == range.sheet && value.getInt("firstRow") == range.firstRow &&
            value.getInt("firstColumn") == range.firstColumn && value.getInt("lastRow") == range.lastRow &&
            value.getInt("lastColumn") == range.lastColumn) { "Worksheet selection changed" }
        value.getString("text").also { check(it.length <= 131_072) { "Selection exceeds worksheet copy limit" } }
    }
    fun render(viewport: SheetViewport, signal: CancellationSignal,
        admission: SheetRenderAdmission<*>?, reader: WorksheetReaderPalette? = null): Image? =
        renderPatch(viewport, signal, admission, reader, null)?.fullImage()

    data class Patch(val pixels: WorksheetPatchPixels, val regions: List<RasterRegion>?, val semanticApplied: Boolean) {
        fun fullImage(): Image = try {
            Image((pixels as WorksheetPatchPixels.Full).bitmap, regions, semanticApplied)
        } catch (failure: Throwable) { pixels.close(); throw failure }
    }

    fun renderPatch(viewport: SheetViewport, signal: CancellationSignal,
        admission: SheetRenderAdmission<*>?, reader: WorksheetReaderPalette?, crops: List<Rect>?): Patch? = request(signal) { worker ->
        val deadline = worker.deadline
        val timing = if (app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING)
            WorksheetRequestTiming.current() else null
        viewport.checked()
        val request = JSONObject().put("op", "render").put("sheet", viewport.sheet)
            .put("x", viewport.x).put("y", viewport.y).put("scale", viewport.scale)
            .put("width", viewport.width).put("height", viewport.height)
        reader?.let { request.put("readerPalette", it.json()) }
        // Demand may change while this request waits for the render permit.
        if (admission?.isObsolete() == true) {
            check(signal, deadline)
            timing?.superseded(beforeWrite = true)
            return@request null
        }
        // Validate the actual target layout before opting in; an unsupported layout sends PNG
        // on the first exchange. The target is request-owned until a successful raw copy transfers it.
        val raw = crops?.let {
            WorkbookWire.prepareRawTiles(viewport, it, worker.supportsRawRaster, allocateRaster) { check(signal, deadline) }
        } ?: WorkbookWire.prepareRawTarget(viewport, worker.supportsRawRaster, allocateRaster)
        try {
            check(signal, deadline)
            if (admission?.isObsolete() == true) {
                check(signal, deadline)
                timing?.superseded(beforeWrite = true)
                return@request null
            }
            if (raw != null) request.put("rasterEncoding", WorkbookWire.RAW_ENCODING)
            Trace.beginSection("AllDoc.sheet.exchange")
            val frame = try {
                timing?.mark(WorksheetStage.EXCHANGE_START)
                try { worker.exchange(request, 3, signal) }
                finally { timing?.mark(WorksheetStage.EXCHANGE_END) }
            } finally { Trace.endSection() }
            val image = WorkbookWire.decodePatch(frame, viewport, signal, admission, reader = reader,
                raw = raw, checkCurrent = { check(signal, deadline) })
            // A skipped frame leaves the worker at the next reply.
            if (image == null) check(signal, deadline)
            image
        } finally { raw?.close() }
    }

    fun pause() = synchronized(monitor) { if (active?.owner === this) stop() }
    override fun close() = synchronized(monitor) { closed = true; if (active?.owner === this) stop() }

    private fun <T> request(signal: CancellationSignal, action: (Worker) -> T): T {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        val timing = if (app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING)
            WorksheetRequestTiming.current() else null
        timing?.mark(WorksheetStage.PERMIT_START)
        try { RetainedSlideProcess.acquireCompetingSlot { check(signal, deadline) } }
        catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Worksheet cancelled")
        }
        try {
            timing?.mark(WorksheetStage.PERMIT_ACQUIRED)
            return synchronized(monitor) {
                timing?.mark(WorksheetStage.MONITOR_ENTER)
                check(!closed) { "Workbook is closed" }
                try {
                    if (active?.owner !== this) {
                        stop()
                        timing?.mark(WorksheetStage.WORKER_START)
                        active = Worker(this, signal, deadline)
                        info = WorkbookWire.workbook(requireNotNull(active).startup.json)
                        timing?.mark(WorksheetStage.WORKER_READY)
                    }
                    check(signal, deadline)
                    action(requireNotNull(active).also { it.deadline = deadline })
                } catch (failure: Throwable) { stop(); throw failure }
            }
        } finally { RenderProcess.SLOT.release() }
    }

    private class Worker(val owner: WorkbookProcess, signal: CancellationSignal, var deadline: Long) : Closeable {
        private val directory = prepareRenderScratch(owner.module.cache)
        private val readers = Executors.newFixedThreadPool(2) { task -> Thread(task, "alldoc-sheet-pipe").apply { isDaemon = true } }
        private var child: Process? = null
        private var stderr: Future<Int>? = null
        private var nextId = 1
        val startup: WorkbookWire.Frame
        val supportsRawRaster: Boolean
        init {
            try {
                if (!owner.module.available() || !owner.snapshot.isFile || owner.snapshot.length() !in 1..DocRenderCore.INPUT_LIMIT.toLong())
                    throw IOException("Worksheet renderer unavailable")
                val module = owner.module
                val builder = ProcessBuilder(module.launcher.path, android.os.Process.myPid().toString(), module.executable.path,
                    "--sheets", owner.snapshot.absolutePath).directory(directory)
                builder.environment()["LC_ALL"] = "C.UTF-8"
                builder.environment()["RAYON_NUM_THREADS"] = "2"
                RenderProcess.bindFontEnvironment(builder, owner.fonts)
                child = owner.launch(builder)
                stderr = readers.submit(Callable {
                    val bytes = ByteArray(4096); var total = 0
                    while (true) {
                        val count = requireNotNull(child).errorStream.read(bytes)
                        if (count < 0) break
                        total += count
                        if (total > 16_384) throw IOException("Worksheet diagnostics exceed limit")
                    }
                    total
                })
                startup = receive(0, 1, signal)
                supportsRawRaster = WorkbookWire.supportsRawRaster(startup.json)
            } catch (failure: Throwable) { close(); throw failure }
        }
        fun exchange(value: JSONObject, kind: Int, signal: CancellationSignal): WorkbookWire.Frame {
            check(signal, deadline)
            check(nextId < Int.MAX_VALUE) { "Worksheet session exhausted" }
            val id = nextId++
            val bytes = value.put("id", id).toString().toByteArray(Charsets.UTF_8)
            check(bytes.size <= 1024) { "Worksheet request too large" }
            requireNotNull(child).outputStream.apply { write(bytes); write('\n'.code); flush() }
            return receive(id, kind, signal)
        }
        private fun receive(id: Int, kind: Int, signal: CancellationSignal): WorkbookWire.Frame {
            val pending = readers.submit(Callable { WorkbookWire.read(requireNotNull(child).inputStream) })
            try {
                while (true) {
                    check(signal, deadline)
                    stderr?.takeIf { it.isDone }?.get()
                    try {
                        val frame = pending.get(20, TimeUnit.MILLISECONDS)
                        check(frame.id == id) { "Worksheet response changed" }
                        if (frame.kind == 0) throw IOException(frame.json.optString("message", "Worksheet unavailable").take(256))
                        check(frame.kind == kind) { "Invalid worksheet response" }
                        return frame
                    } catch (_: TimeoutException) { }
                }
            } catch (failure: ExecutionException) {
                val cause = failure.cause
                if (cause is Error) throw cause
                throw IOException("Worksheet response unavailable", cause ?: failure)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Worksheet cancelled")
            } finally { pending.cancel(true) }
        }
        override fun close() {
            try { child?.let { retireRenderChild(it) }?.let { throw it } }
            finally {
                try { stderr?.cancel(true); readers.shutdownNow() }
                finally { directory.deleteRecursively() }
            }
        }
    }
    companion object {
        private val monitor = Any()
        private var active: Worker? = null
        /** Called after acquiring RenderProcess.SLOT, so print work can reclaim the native heap. */
        internal fun pauseActive() {
            RetainedSlideProcess.evictUnderSlot()
            pauseWorkbookUnderSlot()
        }
        internal fun pauseWorkbookUnderSlot() = synchronized(monitor) { stop() }
        private fun stop() { val old = active; active = null; old?.close() }
        private fun check(signal: CancellationSignal, deadline: Long) {
            signal.throwIfCanceled()
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Worksheet cancelled")
            if (System.nanoTime() >= deadline) throw IOException("Worksheet rendering timed out")
        }
    }
}

internal object WorkbookWire {
    const val RAW_ENCODING = "rgba8888-premul-srgb-v1"

    /** Negotiation belongs to this worker's startup, never cached workbook metadata. */
    fun supportsRawRaster(startup: JSONObject): Boolean {
        val encodings = startup.optJSONArray("rasterEncodings") ?: return false
        return encodings.length() <= 8 && (0 until encodings.length()).any { encodings.opt(it) == RAW_ENCODING }
    }

    interface RawDestination : Closeable {
        fun matches(viewport: SheetViewport): Boolean
        fun read(bytes: ByteArray, checkCurrent: () -> Unit, checkTiles: () -> Unit): WorksheetPatchPixels
    }

    class RawTarget internal constructor(internal val bitmap: Bitmap) : RawDestination {
        private var owned = true

        internal fun transfer(): Bitmap {
            check(owned && !bitmap.isRecycled) { "Worksheet raw target was retired" }
            owned = false
            return bitmap
        }

        override fun matches(viewport: SheetViewport) =
            owned && !bitmap.isRecycled && bitmap.width == viewport.width && bitmap.height == viewport.height

        override fun read(bytes: ByteArray, checkCurrent: () -> Unit, checkTiles: () -> Unit): WorksheetPatchPixels {
            bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(bytes))
            checkCurrent()
            bitmap.setHasAlpha(false) // The complete reply was validated before copying any pixels.
            return WorksheetPatchPixels.Full(bitmap).also { transfer() }
        }

        override fun close() { if (owned) { owned = false; bitmap.recycle() } }
    }

    private fun supportsRawTarget(viewport: SheetViewport, supported: Boolean): Boolean {
        if (!supported || Build.VERSION.SDK_INT < 26 || ByteOrder.nativeOrder() != ByteOrder.LITTLE_ENDIAN) return false
        viewport.checked()
        return viewport.width.toLong() * viewport.height * 4L <= DocRenderCore.OUTPUT_LIMIT
    }

    fun prepareRawTarget(viewport: SheetViewport, supported: Boolean,
        allocate: (Int, Int) -> Bitmap = { width, height -> Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888) }): RawTarget? {
        if (!supportsRawTarget(viewport, supported)) return null
        return allocateRawTarget(viewport.width, viewport.height, allocate)
    }

    private fun allocateRawTarget(width: Int, height: Int, allocate: (Int, Int) -> Bitmap): RawTarget? {
        val rowBytes = width.toLong() * 4L
        val bitmap = allocate(width, height)
        var transferred = false
        try {
            if (bitmap.width != width || bitmap.height != height || bitmap.rowBytes.toLong() != rowBytes ||
                bitmap.allocationByteCount.toLong() != rowBytes * height || bitmap.config != Bitmap.Config.ARGB_8888 ||
                !bitmap.isPremultiplied || bitmap.colorSpace != ColorSpace.get(ColorSpace.Named.SRGB)) return null
            return RawTarget(bitmap).also { transferred = true }
        } finally { if (!transferred) bitmap.recycle() }
    }

    fun prepareRawTiles(viewport: SheetViewport, crops: List<Rect>, supported: Boolean,
        allocate: (Int, Int) -> Bitmap, checkCurrent: () -> Unit): RawDestination? {
        viewport.checked()
        require(crops.isNotEmpty() && crops.all {
            it.left >= 0 && it.top >= 0 && it.right <= viewport.width && it.bottom <= viewport.height &&
                it.left < it.right && it.top < it.bottom
        }) { "Invalid admitted worksheet crops" }
        for (i in crops.indices) for (j in 0 until i)
            require(!Rect.intersects(crops[i], crops[j])) { "Admitted worksheet crops overlap" }
        if (!supportsRawTarget(viewport, supported)) return null
        fun bytes(crop: Rect) = crop.width().toLong() * crop.height() * 4L
        // Dense strided crops keep the old path if the scratch would raise peak live pixel bytes.
        val scratchBytes = crops.maxOf { if (it.width() == viewport.width || it.height() == 1) 0L else bytes(it) }
        if (scratchBytes > 1024 * 1024 ||
            crops.sumOf(::bytes) + scratchBytes > viewport.width.toLong() * viewport.height * 4L) return null
        val rects = crops.map { Rect(it) }
        val targets = ArrayList<RawTarget>(rects.size)
        var transferred = false
        try {
            for (crop in rects) {
                checkCurrent()
                targets.add(allocateRawTarget(crop.width(), crop.height(), allocate) ?: return null)
            }
            return RawTileTargets(viewport, rects, targets, scratchBytes.toInt()).also { transferred = true }
        } finally { if (!transferred) targets.forEach(RawTarget::close) }
    }

    private class RawTileTargets(private val viewport: SheetViewport, private val crops: List<Rect>,
        private val targets: List<RawTarget>, private val scratchBytes: Int) : RawDestination {
        private var owned = true

        override fun matches(viewport: SheetViewport) =
            owned && this.viewport == viewport && targets.none { it.bitmap.isRecycled }

        override fun read(bytes: ByteArray, checkCurrent: () -> Unit, checkTiles: () -> Unit): WorksheetPatchPixels =
            RawTilePatch(bytes, viewport.width * 4, crops, targets, scratchBytes, checkTiles).also { owned = false }

        override fun close() { if (owned) { owned = false; targets.forEach(RawTarget::close) } }
    }

    private class RawTilePatch(bytes: ByteArray, private val patchStride: Int, private val crops: List<Rect>,
        private val targets: List<RawTarget>, private val scratchBytes: Int,
        private val checkCurrent: () -> Unit) : WorksheetPatchPixels.RawTiles {
        private var bytes: ByteArray? = bytes

        override fun <T> copyTiles(consume: (List<Bitmap>) -> T): T {
            val pixels = checkNotNull(bytes) { "Worksheet tile reply was retired" }
            try {
                checkCurrent()
                var contiguousSource: ByteBuffer? = null
                val scratch = if (scratchBytes == 0) null else ByteBuffer.wrap(ByteArray(scratchBytes))
                for ((index, crop) in crops.withIndex()) {
                    checkCurrent()
                    val stride = crop.width() * 4
                    val size = stride * crop.height()
                    val buffer = if (stride == patchStride || crop.height() == 1) {
                        val source = contiguousSource ?: ByteBuffer.wrap(pixels).also { contiguousSource = it }
                        val start = crop.top * patchStride + crop.left * 4
                        source.clear()
                        source.limit(start + size)
                        source.position(start)
                        source
                    } else {
                        val staging = checkNotNull(scratch)
                        val rowsPerCheck = maxOf(1, 0x10000 / stride)
                        for (row in 0 until crop.height()) {
                            if (row % rowsPerCheck == 0) checkCurrent()
                            val start = (crop.top + row) * patchStride + crop.left * 4
                            System.arraycopy(pixels, start, staging.array(), row * stride, stride)
                        }
                        staging.position(0)
                        staging.limit(size)
                        staging
                    }
                    val bitmap = targets[index].bitmap
                    bitmap.copyPixelsFromBuffer(buffer)
                    checkCurrent()
                    bitmap.setHasAlpha(false)
                    bitmap.prepareToDraw()
                }
                checkCurrent()
                val result = consume(targets.map { it.bitmap })
                targets.forEach { it.transfer() }
                bytes = null
                return result
            } catch (failure: Throwable) { close(); throw failure }
        }

        override fun close() {
            bytes = null
            targets.forEach(RawTarget::close)
        }
    }

    fun sameCoordinate(actual: Double, expected: Double) = actual.isFinite() &&
        kotlin.math.abs(actual - expected) <= maxOf(Math.ulp(expected) * 4, 1e-12)
    // Legacy field name is retained for diagnostic PNG consumers, which never opt in.
    data class Frame(val kind: Int, val id: Int, val json: JSONObject, val png: ByteArray)
    fun read(stream: java.io.InputStream): Frame {
        val input = DataInputStream(stream)
        val header = ByteArray(20).also(input::readFully)
        check(header.copyOfRange(0, 4).contentEquals("ZSG1".toByteArray())) { "Invalid worksheet receipt" }
        val values = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).apply { position(4) }
        val kind = values.int; val id = values.int; val jsonLength = values.int; val pngLength = values.int
        check(kind in 0..4 && id >= 0 && jsonLength in 2..512 * 1024 && pngLength in 0..DocRenderCore.OUTPUT_LIMIT &&
            (kind == 3 || pngLength == 0)) { "Worksheet receipt exceeds limits" }
        val bytes = ByteArray(jsonLength).also(input::readFully)
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        return Frame(kind, id, JSONObject(text), ByteArray(pngLength).also(input::readFully))
    }
    /** The caller has already drained the frame and checked its kind and request id. */
    fun decodeRaster(frame: Frame, viewport: SheetViewport, signal: CancellationSignal,
        admission: SheetRenderAdmission<*>?,
        decodeFull: (ByteArray) -> Bitmap? = { BitmapFactory.decodeByteArray(it, 0, it.size) },
        reader: WorksheetReaderPalette? = null, raw: RawTarget? = null,
        checkCurrent: () -> Unit = { signal.throwIfCanceled() }): WorkbookProcess.Image? =
        decodePatch(frame, viewport, signal, admission, decodeFull, reader, raw, checkCurrent)?.fullImage()

    fun decodePatch(frame: Frame, viewport: SheetViewport, signal: CancellationSignal,
        admission: SheetRenderAdmission<*>?,
        decodeFull: (ByteArray) -> Bitmap? = { BitmapFactory.decodeByteArray(it, 0, it.size) },
        reader: WorksheetReaderPalette? = null, raw: RawDestination? = null,
        checkCurrent: () -> Unit = { signal.throwIfCanceled() }): WorkbookProcess.Patch? {
        val timing = if (app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING)
            WorksheetRequestTiming.current() else null
        val value = frame.json
        check(value.getInt("sheet") == viewport.sheet && sameCoordinate(value.getDouble("x"), viewport.x) &&
            sameCoordinate(value.getDouble("y"), viewport.y) && sameCoordinate(value.getDouble("scale"), viewport.scale) &&
            value.getInt("width") == viewport.width && value.getInt("height") == viewport.height) { "Worksheet viewport changed" }
        val applied = readerApplied(value, reader)
        val regions = regions(value)
        val encoding = if (value.has("rasterEncoding")) value.getString("rasterEncoding") else "png"
        check(encoding == "png" || encoding == RAW_ENCODING && raw != null) { "Unexpected worksheet raster encoding" }
        if (encoding == "png") raw?.close() // Native may fall back without another render; release the unused target first.
        Trace.beginSection("AllDoc.sheet.decode")
        val image = try {
            timing?.mark(WorksheetStage.BOUNDS_START)
            try {
                if (encoding == RAW_ENCODING) {
                    val rowBytes = viewport.width.toLong() * 4L
                    val bytes = rowBytes * viewport.height
                    check(bytes in 1..DocRenderCore.OUTPUT_LIMIT.toLong() && frame.png.size.toLong() == bytes &&
                        value.getLong("rowBytes") == rowBytes && value.getDouble("rowBytes") == rowBytes.toDouble() &&
                        raw!!.matches(viewport)) { "Invalid worksheet raw raster" }
                } else {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(frame.png, 0, frame.png.size, bounds)
                    check(bounds.outWidth == viewport.width && bounds.outHeight == viewport.height) { "Invalid worksheet raster" }
                }
            } finally { timing?.mark(WorksheetStage.BOUNDS_END) }
            timing?.rasterEncoding(if (encoding == RAW_ENCODING) WorksheetRequestTiming.RasterEncoding.RGBA_OPAQUE
                else WorksheetRequestTiming.RasterEncoding.PNG)
            val obsolete = admission?.isObsolete() == true
            signal.throwIfCanceled()
            checkCurrent()
            if (obsolete) { timing?.superseded(beforeWrite = false); return null }
            timing?.mark(WorksheetStage.DECODE_START)
            try {
                if (encoding == RAW_ENCODING) {
                    // Opaque final surfaces preserve exact PNG pixels without alpha-rounding differences.
                    // Authored translucent images have already been composited by the renderer.
                    val pixels = frame.png
                    var offset = 0
                    while (offset < pixels.size) {
                        // Preserve the existing cancellation/owner checks every 64 KiB.
                        signal.throwIfCanceled(); checkCurrent()
                        val end = minOf(pixels.size, offset + 0x10000)
                        var alphaAnd = -1
                        while (offset + 16 <= end) {
                            alphaAnd = alphaAnd and pixels[offset + 3].toInt() and pixels[offset + 7].toInt() and
                                pixels[offset + 11].toInt() and pixels[offset + 15].toInt()
                            offset += 16
                        }
                        while (offset < end) {
                            alphaAnd = alphaAnd and pixels[offset + 3].toInt()
                            offset += 4
                        }
                        // Signed AND stays -1 only if every alpha byte in this chunk is 0xff.
                        check(alphaAnd == -1) { "Unsupported worksheet raw alpha" }
                    }
                    signal.throwIfCanceled(); checkCurrent()
                    if (admission?.isObsolete() == true) {
                        signal.throwIfCanceled(); checkCurrent()
                        timing?.superseded(beforeWrite = false)
                        return null
                    }
                    val target = requireNotNull(raw)
                    target.read(pixels, checkCurrent = {
                        signal.throwIfCanceled(); checkCurrent()
                    }, checkTiles = {
                        signal.throwIfCanceled(); checkCurrent()
                        // Optional invalidation is monotonic. Required work can become usable
                        // again after a reversal, so the reader's final scale gate still decides.
                        if (admission != null && !admission.isRequired && admission.isObsolete())
                            throw SheetRenderSuperseded()
                    })
                } else {
                    val bitmap = decodeFull(frame.png) ?: throw IOException("Cannot decode worksheet")
                    try { WorksheetPatchPixels.Full(bitmap) }
                    catch (failure: Throwable) { bitmap.recycle(); throw failure }
                }
            } finally { timing?.mark(WorksheetStage.DECODE_END) }
        } finally { Trace.endSection() }
        try {
            signal.throwIfCanceled()
            return WorkbookProcess.Patch(image, regions, applied)
        } catch (failure: Throwable) { image.close(); throw failure }
    }

    fun readerApplied(value: JSONObject, requested: WorksheetReaderPalette?): Boolean {
        val receipt = value.opt("readerPalette")
        if (requested == null) {
            check(receipt == null || receipt === JSONObject.NULL) { "Unexpected worksheet reader palette" }
            return false
        }
        check(receipt is JSONObject && receipt.getInt("version") == 1 &&
            receipt.getInt("paper") == (requested.paper and 0xffffff) &&
            receipt.getInt("body") == (requested.body and 0xffffff) && receipt.get("applied") is Boolean) {
            "Worksheet reader palette changed or was not acknowledged"
        }
        return receipt.getBoolean("applied")
    }

    fun workbook(value: JSONObject): WorkbookInfo {
        check(value.getInt("version") == 1)
        val values = value.getJSONArray("sheets")
        check(values.length() in 1..1024)
        val sheets = List(values.length()) { sheet(values.getJSONObject(it)) }
        check(sheets.map { it.index }.toSet().size == sheets.size)
        val active = value.getInt("activeSheet")
        check(sheets.any { it.index == active })
        val warnings = value.optJSONArray("warnings") ?: JSONArray()
        check(warnings.length() <= 64)
        return WorkbookInfo(sheets, active, List(warnings.length()) { warnings.getString(it).also { text -> check(text.length <= 2048) } })
    }
    fun sheet(value: JSONObject): SheetInfo {
        val result = SheetInfo(value.getInt("index"), value.getString("name"), value.getInt("rowCount"),
            value.getInt("columnCount"), value.getInt("usedRows"), value.getInt("usedColumns"),
            value.getDouble("width"), value.getDouble("height"), value.getBoolean("showGridlines"),
            value.getBoolean("showHeadings"), value.getBoolean("rightToLeft"), value.getInt("freezeRows"), value.getInt("freezeColumns"))
        check(result.index in 0..1023 && result.name.length <= 512 && result.rowCount in 1..16384 && result.columnCount in 1..512 &&
            result.usedRows in 0..result.rowCount && result.usedColumns in 0..result.columnCount && result.width.isFinite() && result.height.isFinite() &&
            result.width in 0.0..1e9 && result.height in 0.0..1e9 && result.freezeRows in 0..result.rowCount && result.freezeColumns in 0..result.columnCount)
        return result
    }
    fun edges(value: JSONObject, key: String, count: Int, extent: Double): DoubleArray {
        val array = value.getJSONArray(key)
        check(array.length() == count + 1)
        var previous = 0.0
        return DoubleArray(array.length()) { index ->
            array.getDouble(index).also {
                check(it.isFinite() && it >= previous && it <= 1e9 && (index != 0 || it == 0.0))
                previous = it
            }
        }.also { check(kotlin.math.abs(it.last() - extent) <= .01) }
    }
    fun merges(value: JSONObject, sheet: SheetInfo): List<SheetCellRange> {
        val ranges = value.optJSONArray("merges") ?: return emptyList()
        check(ranges.length() <= 4096) { "Worksheet merge metadata exceeds its limit" }
        return List(ranges.length()) { index -> merge(ranges.getJSONArray(index), sheet) }
    }
    fun omittedMergeBounds(value: JSONObject, sheet: SheetInfo): SheetCellRange? {
        if (!value.has("omittedMergeBounds") || value.isNull("omittedMergeBounds")) return null
        return merge(value.getJSONArray("omittedMergeBounds"), sheet)
    }
    private fun merge(range: JSONArray, sheet: SheetInfo): SheetCellRange {
        check(range.length() == 4)
        return SheetCellRange(sheet.index, range.getInt(0), range.getInt(1), range.getInt(2), range.getInt(3)).also {
            check(it.firstRow >= 0 && it.firstColumn >= 0 && it.lastRow >= it.firstRow && it.lastColumn >= it.firstColumn &&
                it.lastRow < sheet.rowCount && it.lastColumn < sheet.columnCount) { "Invalid merged cell bounds" }
        }
    }
    fun regions(value: JSONObject): List<RasterRegion>? {
        val array = value.optJSONArray("rasterRegions") ?: return null
        if (array.length() > RasterRegion.LIMIT) return null
        val result = ArrayList<RasterRegion>(array.length())
        for (index in 0 until array.length()) {
            val row = array.optJSONArray(index) ?: return null
            if (row.length() != 4) return null
            val l = row.optDouble(0).toFloat(); val t = row.optDouble(1).toFloat()
            val r = row.optDouble(2).toFloat(); val b = row.optDouble(3).toFloat()
            if (!l.isFinite() || !t.isFinite() || !r.isFinite() || !b.isFinite() || l < 0 || t < 0 || r > 1 || b > 1 || r <= l || b <= t) return null
            result += RasterRegion(l, t, r, b)
        }
        return result
    }
}
