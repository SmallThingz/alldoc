package app.smallthingz.alldoc.ipc

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.os.Binder
import android.os.Bundle
import android.os.CancellationSignal
import android.os.IBinder
import android.os.ParcelFileDescriptor
import app.smallthingz.alldoc.api.AllDocClient
import app.smallthingz.alldoc.api.IAllDocCallback
import app.smallthingz.alldoc.api.IAllDocService
import app.smallthingz.alldoc.api.IAllDocSession
import app.smallthingz.alldoc.core.takeScalarSafe
import app.smallthingz.alldoc.engine.DocumentEngine
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.withLock

/** Source access is a descriptor capability. No path or URI is opened on a caller's behalf. */
class DocumentService : Service() {
    private val sessions = HashSet<Session>()
    @Volatile private var stopping = false
    private val workers = ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, ArrayBlockingQueue(8),
        { task -> Thread(task, "alldoc-document").apply { isDaemon = true } })
    private val closers = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(8),
        { task -> Thread(task, "alldoc-close").apply { isDaemon = true } })
    private val timer = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private val service = object : IAllDocService.Stub() {
        override fun version() = AllDocClient.VERSION
        override fun capabilities(): Bundle = DocumentCapabilities.snapshot()
        override fun open(input: ParcelFileDescriptor?, name: String?, mime: String?, password: String?,
                          callback: IAllDocCallback?): IAllDocSession =
            openSession(input, name, mime, password, callback, false)
        override fun openForPreview(input: ParcelFileDescriptor?, name: String?, mime: String?, password: String?,
                                    callback: IAllDocCallback?): IAllDocSession =
            openSession(input, name, mime, password, callback, true)
    }

    private fun openSession(input: ParcelFileDescriptor?, name: String?, mime: String?, password: String?,
                            callback: IAllDocCallback?, preview: Boolean): IAllDocSession = memorySafe {
        requireNotNull(input) { "Source descriptor required" }
        var adopted = false
        try {
            requireNotNull(name); requireNotNull(mime); requireNotNull(password); requireNotNull(callback)
            require(name.length <= 512 && mime.length <= 128 && password.length <= 256) { "Input metadata is too long" }
            val owner = Binder.getCallingUid()
            val session = synchronized(sessions) {
                check(!stopping) { "Document service is stopping" }
                check(sessions.size < DocumentApiLimits.SESSIONS_TOTAL &&
                    sessions.count { it.owner == owner && !it.closed } < DocumentApiLimits.SESSIONS_PER_UID) { "Too many open documents" }
                Session(owner, callback).also { sessions.add(it) }
            }
            try {
                memorySafe {
                    session.linkCallback()
                    session.start(input, name, mime, password, preview)
                }
                adopted = true
                session
            } catch (error: Exception) {
                session.finish()
                throw error
            }
        } finally { if (!adopted) input.close() }
    }

    override fun onBind(intent: Intent): IBinder = service
    override fun onDestroy() {
        stopping = true
        synchronized(sessions) { sessions.toList() }.forEach { it.finish() }
        workers.shutdown()
        closers.shutdown()
        timer.shutdownNow()
        super.onDestroy()
    }

    private inner class Job {
        val signal = CancellationSignal()
    }

    private inline fun <T> memorySafe(work: () -> T): T = try { work() }
        catch (_: OutOfMemoryError) { throw IllegalStateException("Not enough memory to read this document") }

    private fun submit(job: Job, work: () -> Unit) = memorySafe {
        val deadline = timer.schedule({ job.signal.cancel() }, DocumentApiLimits.CANCEL_AFTER_MILLIS, TimeUnit.MILLISECONDS)
        // Cancelled queued jobs still run their ownership cleanup.
        try { memorySafe { workers.execute { try { work() } finally { deadline.cancel(false) } } } }
        catch (error: RuntimeException) { deadline.cancel(false); job.signal.cancel(); throw error }
    }

    private inner class Session(val owner: Int, private val callback: IAllDocCallback) :
        IAllDocSession.Stub(), IBinder.DeathRecipient {
        private val access = ReentrantLock()
        // Immutable text streams retain their session without holding the native render mutex.
        private val streamLifetime = ReentrantReadWriteLock()
        private val stateLock = Any()
        private val jobs = HashMap<Long, Job>()
        private var stateRevision = 0L
        private var notifiedRevision = 0L
        private var notifying = false
        private val opening = Job()
        @Volatile private var document: DocumentSession? = null
        @Volatile var closed = false
            private set
        private var state = Bundle().apply { putString("state", "opening"); putInt("version", AllDocClient.VERSION) }

        fun linkCallback() {
            val binder = callback.asBinder()
            synchronized(stateLock) {
                check(!closed) { "Document is closed" }
                binder.linkToDeath(this, 0)
            }
        }

        private fun checkOwner() {
            if (Binder.getCallingUid() != owner) throw SecurityException("Document belongs to another caller")
        }
        override fun status(): Bundle { checkOwner(); return synchronized(stateLock) { Bundle(state) } }
        private fun publish(value: Bundle) {
            synchronized(stateLock) { if (closed) return; state = value; stateRevision++ }
            notifyState()
        }

        // One caller drains the latest revisions. No remote callback runs under stateLock.
        private fun notifyState() {
            synchronized(stateLock) { if (closed || notifying) return; notifying = true }
            while (true) {
                val value = try {
                    synchronized(stateLock) {
                        if (closed || notifiedRevision == stateRevision) { notifying = false; return }
                        val snapshot = Bundle(state)
                        notifiedRevision = stateRevision
                        snapshot
                    }
                } catch (error: Throwable) {
                    // This caller still owns the drain claim; no other drainer can have started.
                    synchronized(stateLock) { notifying = false }
                    throw error
                }
                try { callback.onState(value) }
                catch (_: Exception) {
                    try { finish() } finally { synchronized(stateLock) { notifying = false } }
                    return
                } catch (error: Throwable) {
                    synchronized(stateLock) { notifying = false }
                    throw error
                }
            }
        }

        private fun completeRender(requestId: Long, job: Job,
                                   rendered: Pair<DocumentSession, List<String>>): Boolean = synchronized(stateLock) {
            job.signal.throwIfCanceled()
            // Identity is volatile; only the immutable captured warnings are read here.
            // Finishing this producer must not wait for another request's render under access.
            if (closed || document !== rendered.first || jobs[requestId] !== job ||
                state.getString("state") != "ready") return false
            val previous = state.getStringArrayList("warnings").orEmpty()
            val warnings = (previous + rendered.second).distinct().take(16)
            if (warnings == previous) return false
            state = Bundle(state).apply { putStringArrayList("warnings", ArrayList(warnings)) }
            stateRevision++
            true
        }

        fun start(input: ParcelFileDescriptor, name: String, mime: String, password: String, preview: Boolean) {
            submit(opening) {
                access.withLock {
                    try {
                        memorySafe {
                            opening.signal.throwIfCanceled()
                            document = DocumentEngine.open(this@DocumentService, input, name, mime.ifBlank { null },
                                opening.signal, password.ifEmpty { null })
                            opening.signal.throwIfCanceled()
                            publish(documentState(checkNotNull(document), preview, opening.signal))
                        }
                    } catch (error: Exception) {
                        runCatching { input.close() }
                        runCatching { release() }
                        publish(Bundle().apply {
                            putInt("version", AllDocClient.VERSION); putString("state", "error")
                            putString("error", error.message?.takeScalarSafe(240) ?: "Document could not be opened")
                        })
                    } finally { if (closed) release() }
                }
            }
        }

        override fun read(requestId: Long, format: String, page: Int, width: Int,
                          theme: String, imageTreatment: String): ParcelFileDescriptor = memorySafe {
            checkOwner()
            output(requestId, format, page, width, settings(theme, imagePolicy(imageTreatment)))
        }

        override fun readSheet(requestId: Long, sheet: Int, x: Double, y: Double, scale: Double,
                               width: Int, height: Int, theme: String, imageTreatment: String): ParcelFileDescriptor = memorySafe {
            checkOwner()
            require(width in DocumentApiLimits.IMAGE_MIN..DocumentApiLimits.IMAGE_MAX &&
                height in DocumentApiLimits.IMAGE_MIN..DocumentApiLimits.IMAGE_MAX) { "Invalid worksheet image size" }
            require(scale <= DocumentApiLimits.SHEET_MAX_SCALE) { "Invalid worksheet scale" }
            val images = imagePolicy(imageTreatment)
            val viewport = SheetViewport(sheet, x, y, scale, width, height).checked()
            output(requestId, "png", 0, width, settings(theme, images), viewport)
        }

        override fun readPageRegion(requestId: Long, page: Int, left: Float, top: Float, right: Float, bottom: Float,
                                    width: Int, height: Int, theme: String, imageTreatment: String): ParcelFileDescriptor = memorySafe {
            checkOwner()
            require(width in DocumentApiLimits.PAGE_REGION_MIN..DocumentApiLimits.PAGE_REGION_MAX &&
                height in DocumentApiLimits.PAGE_REGION_MIN..DocumentApiLimits.PAGE_REGION_MAX &&
                width.toLong() * height <= DocumentApiLimits.PAGE_REGION_PIXELS) { "Invalid page region size" }
            val region = app.smallthingz.alldoc.engine.PageRegion(left, top, right, bottom, width, height)
            output(requestId, "png", page, width, settings(theme, imagePolicy(imageTreatment)), region = region)
        }

        private fun imagePolicy(value: String): ImageTreatment {
            require(value.length <= 8) { "Unknown image treatment" }
            return when (value.lowercase(Locale.ROOT)) {
                "auto" -> ImageTreatment.AUTO
                "keep" -> ImageTreatment.KEEP
                "all" -> ImageTreatment.RECOLOR
                else -> throw IllegalArgumentException("Unknown image treatment")
            }
        }

        private fun settings(theme: String, images: ImageTreatment): ThemeSettings {
            require(theme.length <= 20) { "Unknown theme" }
            return ThemeSettings(ReadingMode.valueOf(theme.uppercase(Locale.ROOT)), imageTreatment = images).resolved(
                resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES)
        }

        private fun output(requestId: Long, format: String, page: Int, width: Int, settings: ThemeSettings,
                           viewport: SheetViewport? = null,
                           region: app.smallthingz.alldoc.engine.PageRegion? = null): ParcelFileDescriptor {
            require(requestId > 0 && format in setOf("text", "json", "png")) { "Unknown output request" }
            require(page >= 0 && (if (region == null) width in DocumentApiLimits.IMAGE_MIN..DocumentApiLimits.IMAGE_MAX
                else width == region.width)) { "Invalid page or width" }
            val job = Job()
            synchronized(stateLock) {
                check(!closed && state.getString("state") == "ready") { "Document is not ready" }
                if (region != null) check(state.getBoolean("supportsPageRegions")) { "Page regions unavailable for this document view" }
                check(jobs.size < DocumentApiLimits.REQUESTS_PER_SESSION && requestId !in jobs) { "Too many requests or duplicate request id" }
                jobs[requestId] = job
            }
            val pipe = try { memorySafe { ParcelFileDescriptor.createReliablePipe() } }
                catch (error: Exception) { synchronized(stateLock) { jobs.remove(requestId, job) }; throw error }
            return try {
                submit(job) {
                    try {
                        memorySafe {
                            var rendered: Pair<DocumentSession, List<String>>? = null
                            var changed = false
                            try {
                                DescriptorOutput(pipe[1], job.signal).use { output ->
                                    when (format) {
                                        "text", "json" -> {
                                            var streaming: DocumentSession? = null
                                            try {
                                                val text = access.withLock {
                                                    job.signal.throwIfCanceled()
                                                    val current = checkNotNull(document) { "Document is closed" }
                                                    if (current.info.windowedText) {
                                                        streamLifetime.readLock().lock()
                                                        streaming = current
                                                        null
                                                    } else if (format == "text") current.text(job.signal)
                                                    else current.json(job.signal)
                                                }
                                                // Pipe backpressure must not serialize unrelated page requests.
                                                output.bufferedWriter(Charsets.UTF_8).use { writer ->
                                                    val current = streaming
                                                    if (current == null) writer.write(checkNotNull(text))
                                                    else if (format == "text") current.writeText(writer, job.signal)
                                                    else current.writeJson(writer, job.signal)
                                                }
                                            } finally {
                                                if (streaming != null) streamLifetime.readLock().unlock()
                                            }
                                        }
                                        else -> {
                                            val bitmap = access.withLock {
                                                job.signal.throwIfCanceled()
                                                val current = checkNotNull(document) { "Document is closed" }
                                                val bitmap = when {
                                                    region != null -> {
                                                        check(current.supportsPageRegions) { "Page regions unavailable" }
                                                        current.renderRegionWithContext(page, region, settings, job.signal,
                                                            current.pageThemeContext(page, settings, job.signal))
                                                            ?: throw UnsupportedOperationException("Page regions unavailable")
                                                    }
                                                    viewport != null -> current.renderSheet(viewport, settings, job.signal)
                                                    else -> current.renderPage(page, width, settings, job.signal)
                                                }
                                                try {
                                                    if (region != null && (bitmap.width != region.width || bitmap.height != region.height))
                                                        throw IOException("Rendered region dimensions changed")
                                                    rendered = current to current.info.warnings.asSequence()
                                                        .map { it.takeScalarSafe(256) }.distinct().take(16).toList()
                                                    bitmap
                                                } catch (error: Throwable) { bitmap.recycle(); throw error }
                                            }
                                            try {
                                                job.signal.throwIfCanceled()
                                                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                                                    throw IOException("Page encoding failed")
                                            } finally { bitmap.recycle() }
                                        }
                                    }
                                    job.signal.throwIfCanceled()
                                    // Commit successful producer metadata while this exact job still owns its ID.
                                    // status() after the writer's EOF can therefore observe it even if callback delivery lags.
                                    rendered?.let { changed = completeRender(requestId, job, it) }
                                }
                            } finally {
                                // EOF permits immediate ID reuse; retire only this completed request first.
                                synchronized(stateLock) { jobs.remove(requestId, job) }
                            }
                            pipe[1].close()
                            if (changed) notifyState()
                        }
                    } catch (error: Exception) {
                        try { pipe[1].closeWithError(error.message?.takeScalarSafe(200) ?: "Document request failed") }
                        catch (_: IOException) { }
                    } finally {
                        synchronized(stateLock) { jobs.remove(requestId, job) }
                        if (closed) access.withLock { release() }
                    }
                }
                pipe[0]
            } catch (error: Exception) {
                synchronized(stateLock) { jobs.remove(requestId, job) }
                pipe.forEach { it.close() }
                throw error
            }
        }

        override fun cancel(requestId: Long) {
            checkOwner()
            synchronized(stateLock) { jobs[requestId] }?.signal?.cancel()
        }
        override fun close() { checkOwner(); finish() }
        override fun binderDied() = finish()

        fun finish() {
            synchronized(stateLock) {
                if (closed) return
                closed = true
                state = Bundle().apply { putString("state", "closed"); putInt("version", AllDocClient.VERSION) }
                opening.signal.cancel()
                jobs.values.forEach { it.signal.cancel() }
                // Publish closure and enqueue it atomically with respect to onDestroy's finish pass.
                // Keep admission occupied until document resources are released.
                closers.execute {
                    try { access.withLock { release() } }
                    finally { synchronized(sessions) { sessions.remove(this) } }
                }
            }
            try { callback.asBinder().unlinkToDeath(this, 0) } catch (_: NoSuchElementException) { }
        }
        private fun release() {
            streamLifetime.writeLock().withLock {
                val previous = document
                document = null
                try { previous?.close() } catch (_: Exception) { } catch (_: OutOfMemoryError) { }
            }
        }
    }

}

/** Worker-only metadata; an unpaginated workbook never claims to contain zero print pages. */
internal fun documentState(session: DocumentSession, preview: Boolean, signal: CancellationSignal): Bundle {
    signal.throwIfCanceled()
    val workbook = if (preview && session.info.supportsSheets) checkNotNull(session.workbook(signal)) else null
    val info = if (workbook == null) session.printInfo(signal) else session.info
    val textInfo = session.textInfo
    return Bundle().apply {
        putInt("version", AllDocClient.VERSION); putString("state", "ready")
        putString("title", info.title.takeScalarSafe(512)); putString("mimeType", info.mimeType)
        putString("format", info.format); putBoolean("reflowable", info.reflowable)
        putBoolean("continuous", info.continuous); putBoolean("supportsSheets", info.supportsSheets)
        putBoolean("supportsPageRegions", workbook == null && !info.continuous && session.supportsPageRegions)
        putBoolean("textAvailable", info.textAvailable); putString("fidelity", info.fidelity)
        putStringArrayList("warnings", ArrayList((info.warnings + workbook?.warnings.orEmpty()).distinct().take(16).map { it.takeScalarSafe(256) }))
        putString("textFidelity", textInfo.fidelity.takeScalarSafe(80))
        putStringArrayList("textWarnings", ArrayList(textInfo.warnings.distinct().take(16).map { it.takeScalarSafe(256) }))
        putString("view", if (workbook == null) "page" else "worksheet")
        putBoolean("paginationKnown", workbook == null)
        if (workbook == null) putInt("pageCount", info.pageCount)
        else {
            require(workbook.sheets.size in 1..1024) { "Invalid worksheet count" }
            require(workbook.sheets.map { it.index }.toSet().size == workbook.sheets.size) { "Duplicate worksheet index" }
            putInt("activeSheet", workbook.activeSheet.takeIf { active -> workbook.sheets.any { it.index == active } } ?: workbook.sheets.first().index)
            putParcelableArrayList("sheets", ArrayList(workbook.sheets.map { sheet ->
                require(sheet.index in 0..1023) { "Invalid worksheet index" }
                Bundle().apply {
                    putInt("index", sheet.index); putString("name", sheet.name.takeScalarSafe(80))
                    putInt("rowCount", sheet.rowCount); putInt("columnCount", sheet.columnCount)
                    putInt("usedRows", sheet.usedRows); putInt("usedColumns", sheet.usedColumns)
                    putDouble("width", sheet.width); putDouble("height", sheet.height)
                }
            }))
        }
        signal.throwIfCanceled()
    }
}
