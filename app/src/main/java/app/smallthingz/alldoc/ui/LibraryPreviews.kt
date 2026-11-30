package app.smallthingz.alldoc.ui

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.CancellationSignal
import android.os.Process
import app.smallthingz.alldoc.fonts.DocumentFontSnapshot
import app.smallthingz.alldoc.fonts.DocumentFontStores
import app.smallthingz.alldoc.sources.DocumentSources
import app.smallthingz.alldoc.sources.LibraryInput
import app.smallthingz.alldoc.sources.LibrarySourceChangedException
import app.smallthingz.alldoc.sources.LibrarySourceMissingException
import app.smallthingz.alldoc.state.LibraryCategory
import app.smallthingz.alldoc.state.LibraryDocument
import app.smallthingz.alldoc.engine.DiagramFontPlan
import app.smallthingz.alldoc.theme.BitmapTheme
import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.Closeable
import java.io.File
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Optional, visible-only covers. Never opens the reader or changes its history/retained copies. */
internal class LibraryPreviews(
    private val directory: () -> File,
    private val load: (LibraryDocument, CancellationSignal, String?) -> Preview,
    private val executor: Executor = worker,
    private val onSourceChanged: (LibraryDocument) -> Unit = {},
    private val onSourceMissing: (LibraryDocument) -> Unit = {},
    private val validate: (LibraryDocument) -> Unit = {},
    private val memory: PreviewMemory? = null,
    private val cachedReader: (File, Int, Int, Int, CancellationSignal, (PreviewFontDependency?) -> Boolean) -> DocumentPreviews.Companion.Cached? = DocumentPreviews.Companion::readCached,
    private val loadWithEnvironment: ((LibraryDocument, CancellationSignal, String?, DiagramFontPlan?) -> Preview)? = null,
    private val onDiagramEnvironmentNeeded: () -> Unit = {},
    private val publish: (LibraryDocument, Bitmap, Long) -> Unit,
) : Closeable {
    data class Preview(val hash: String, val image: Bitmap, val mimeType: String?, val regions: List<RasterRegion>? = null,
        val shadow: Bitmap? = null, val fontGeneration: String? = null, val fontDependency: PreviewFontDependency? = null)
    private data class Work(val document: LibraryDocument, val signal: CancellationSignal, val generation: Long,
        val appearance: ThemeSettings, val memoryGeneration: Long, val fontGeneration: String?) {
        var diagramFonts: DiagramFontPlan? = null
    }

    constructor(directory: () -> File, load: (LibraryDocument, CancellationSignal) -> Preview,
        executor: Executor = worker, onSourceChanged: (LibraryDocument) -> Unit = {},
        onSourceMissing: (LibraryDocument) -> Unit = {}, validate: (LibraryDocument) -> Unit = {},
        memory: PreviewMemory? = null,
        cachedReader: (File, Int, Int, Int, CancellationSignal, (PreviewFontDependency?) -> Boolean) -> DocumentPreviews.Companion.Cached? = DocumentPreviews.Companion::readCached,
        publish: (LibraryDocument, Bitmap, Long) -> Unit,
    ) : this(directory, { document, signal, fonts ->
        check(fonts == null) { "Legacy preview loaders cannot label custom fonts." }
        load(document, signal)
    }, executor, onSourceChanged, onSourceMissing, validate, memory, cachedReader, publish = publish)

    constructor(context: Context, onSourceChanged: (LibraryDocument) -> Unit = {},
        onSourceMissing: (LibraryDocument) -> Unit = {},
        acquireDiagramFonts: ((DocumentFontSnapshot, CancellationSignal) -> DiagramFontPlan)? = null,
        onDiagramEnvironmentNeeded: () -> Unit = {}, publish: (LibraryDocument, Bitmap, Long) -> Unit) : this(
        DocumentPreviews.cacheDirectory(context, DocumentPreviews.LIBRARY_CACHE_DIRECTORY),
        { document, signal, fonts -> render(context.applicationContext, document, signal, fontGeneration = fonts) }, onSourceChanged = onSourceChanged,
        onSourceMissing = onSourceMissing, validate = { document ->
            if (LibraryInput.isMissingPrivateFile(context.applicationContext, Uri.parse(document.uri)))
                throw LibrarySourceMissingException()
        }, memory = PreviewMemory.forApplication(context),
        loadWithEnvironment = { document, signal, fonts, plan -> render(context.applicationContext, document, signal,
            fontGeneration = fonts, preparedDiagramFonts = plan, acquireDiagramFonts = acquireDiagramFonts) },
        onDiagramEnvironmentNeeded = onDiagramEnvironmentNeeded, publish = publish)

    private val lock = Any()
    private var visible: Map<Long, LibraryDocument> = emptyMap()
    private val attempted = HashMap<Long, Long>()
    private var running: Work? = null
    private var scheduled = false
    private var clearing = false
    private var prepared = false
    private var closed = false
    private var scrolling = false
    private var generation = 0L
    private var appearance = ThemeSettings(ReadingMode.ORIGINAL)
    private var fontGeneration: String? = null
    private var diagramFonts: DiagramFontPlan? = null
    private val retiringPlans = ArrayDeque<DiagramFontPlan>()
    private val awaitingFontEnvironment = LinkedHashMap<Long, Long>()
    private var fontEnvironmentRetryReady = false
    private var fontEnvironmentRequestPending = false

    fun fontEnvironmentPreparationFailed(value: String?) = synchronized(lock) {
        if (!closed && value == fontGeneration && diagramFonts == null) {
            fontEnvironmentRequestPending = false
            fontEnvironmentRetryReady = awaitingFontEnvironment.isNotEmpty()
        }
    }

    private fun retryFontEnvironmentOnAdmission() {
        if (!fontEnvironmentRetryReady) return
        fontEnvironmentRetryReady = false
        awaitingFontEnvironment.forEach { (id, revision) ->
            if (visible[id]?.revision == revision && attempted[id] == revision) attempted.remove(id)
        }
        awaitingFontEnvironment.clear()
    }

    fun setFontGeneration(value: String?): Boolean = setFontEnvironment(value, null)
    fun setFontEnvironment(value: String?, plan: DiagramFontPlan?): Boolean {
        require(value == null || DocumentPreviews.validHash(value))
        require(plan == null || plan.managedGeneration == value)
        val cancel = synchronized(lock) {
            if (closed || fontGeneration == value && diagramFonts?.fingerprint == plan?.fingerprint) return false
            val replacement = plan?.retain()
            diagramFonts?.let(retiringPlans::addLast)
            diagramFonts = replacement
            fontGeneration = value
            generation++
            attempted.clear()
            awaitingFontEnvironment.clear(); fontEnvironmentRetryReady = false; fontEnvironmentRequestPending = false
            if (retiringPlans.isNotEmpty() || !scrolling && visible.isNotEmpty()) schedule()
            running?.signal
        }
        cancel?.cancel()
        return true
    }

    /** Disk covers stay original; only the bounded visible window is color-treated. */
    fun setAppearance(value: ThemeSettings) {
        val cancel = synchronized(lock) {
            if (closed || appearance == value) return
            appearance = value
            generation++
            attempted.clear()
            awaitingFontEnvironment.clear(); fontEnvironmentRetryReady = false; fontEnvironmentRequestPending = false
            if (retiringPlans.isNotEmpty() || !scrolling && visible.isNotEmpty()) schedule()
            running?.signal
        }
        cancel?.cancel()
    }

    /** Supply only actual viewport items; one job is selected at a time, without per-item executor tasks. */
    fun setVisible(documents: Collection<LibraryDocument>, active: Boolean = true) {
        val cancel = synchronized(lock) {
            if (closed) return
            val next = if (active && documents.isNotEmpty()) LinkedHashMap<Long, LibraryDocument>().apply {
                for (document in documents) {
                    if (document.hash == null || DocumentPreviews.validHash(document.hash)) putIfAbsent(document.id, document)
                }
            } else emptyMap()
            val windowChanged = visible != next
            // Map equality ignores order, so install the newest order even on an equal window.
            visible = next
            if (windowChanged) {
                awaitingFontEnvironment.entries.removeAll { (id, revision) -> visible[id]?.revision != revision }
                attempted.entries.removeAll { (id, revision) -> visible[id]?.revision != revision }
                retryFontEnvironmentOnAdmission()
            }
            if (!active) generation++
            val previous = running?.takeIf { visible[it.document.id]?.revision != it.document.revision }
            if (clearing || !scrolling && visible.values.any { attempted[it.id] != it.revision }) schedule()
            previous?.signal
        }
        cancel?.cancel()
    }

    /** Keep published covers while moving; admit optional I/O only for the latest idle viewport. */
    fun setScrolling(value: Boolean) {
        val cancel = synchronized(lock) {
            if (closed) return
            if (scrolling == value) {
                if (clearing) schedule()
                return
            }
            scrolling = value
            if (value) {
                // Retry an explicit cache clear even while ordinary thumbnail work pauses.
                if (clearing) schedule()
                // Completed, still-current covers may publish as warm content while moving.
                // Retire unfinished work by signal; viewport/revision changes retain their own guard.
                running?.let { work ->
                    if (attempted[work.document.id] == work.document.revision) attempted.remove(work.document.id)
                }
                running?.signal
            } else {
                retryFontEnvironmentOnAdmission()
                if (clearing || visible.values.any { attempted[it.id] != it.revision }) schedule()
                null
            }
        }
        cancel?.cancel()
    }

    /** A warm cover is safe to display immediately; source validation still runs on the worker. */
    fun cached(document: LibraryDocument): Bitmap? = synchronized(lock) {
        if (closed) null else document.hash?.takeIf(DocumentPreviews::validHash)?.let {
            memory?.get(memoryKey(it, document.mimeType, appearance, fontGeneration)) { dependency ->
                dependency?.matches(diagramFonts?.fingerprint) == true
            }
                ?.takeIf { image -> image.width >= DocumentPreviews.minimumCoverWidth(document.title, document.mimeType, WIDTH) }
        }
    }

    fun isCurrent(id: Long, revision: Long, value: Long): Boolean = synchronized(lock) {
        !closed && generation == value && visible[id]?.revision == revision
    }

    fun clear() {
        val cancel = synchronized(lock) {
            if (closed) return
            generation++
            attempted.clear()
            awaitingFontEnvironment.clear(); fontEnvironmentRetryReady = false; fontEnvironmentRequestPending = false
            clearing = true
            memory?.clear("library:")
            schedule()
            running?.signal
        }
        cancel?.cancel()
    }

    override fun close() {
        val cancel = synchronized(lock) {
            closed = true
            diagramFonts?.let(retiringPlans::addLast); diagramFonts = null
            if (retiringPlans.isNotEmpty()) schedule()
            generation++
            visible = emptyMap()
            attempted.clear()
            awaitingFontEnvironment.clear(); fontEnvironmentRetryReady = false; fontEnvironmentRequestPending = false
            running?.signal
        }
        cancel?.cancel()
    }

    private fun schedule() {
        if (!scheduled) {
            scheduled = true
            try { executor.execute(::drain) }
            catch (_: OutOfMemoryError) { scheduled = false } // A later visible request can retry.
            catch (failure: Throwable) { scheduled = false; throw failure }
        }
    }

    private fun retirePlan(plan: DiagramFontPlan?) {
        try { plan?.close() }
        catch (failure: Exception) { android.util.Log.w("AllDoc", "Preview font lease retirement failed", failure) }
        catch (_: OutOfMemoryError) { /* Keep the optional worker and its remaining retirements available. */ }
    }

    private fun drain() {
        try { drainPending() }
        finally { synchronized(lock) {
            scheduled = false
            if (retiringPlans.isNotEmpty() || clearing || !closed && !scrolling && visible.values.any { attempted[it.id] != it.revision }) schedule()
        } }
    }

    private fun drainPending() {
        while (true) {
            val retired = synchronized(lock) { retiringPlans.pollFirst() }
            if (retired != null) { retirePlan(retired); continue }
            val clear: Boolean
            val work: Work?
            synchronized(lock) {
                clear = clearing
                clearing = false
                if (clear) memory?.clear("library:")
                val next = if (clear || closed || scrolling) null else visible.values.firstOrNull { attempted[it.id] != it.revision }
                if (!clear && next == null) { running = null; return }
                work = next?.let {
                    attempted[it.id] = it.revision
                    Work(it, CancellationSignal(), generation, appearance, memory?.generation() ?: 0, fontGeneration)
                }
                running = work
            }
            var image: Bitmap? = null
            var shadow: Bitmap? = null
            var deadline: java.util.concurrent.Future<*>? = null
            try {
                if (work != null) {
                    synchronized(lock) { if (current(work)) work.diagramFonts = diagramFonts?.retain() }
                    deadline = cancelAfterTimeout(work.signal)
                }
                if (work != null) {
                    work.signal.throwIfCanceled()
                    validate(work.document)
                    work.signal.throwIfCanceled()
                    val warm = work.document.hash?.let { memory?.get(memoryKey(it, work.document.mimeType, work.appearance, work.fontGeneration)) { dependency ->
                        dependency?.matches(work.diagramFonts?.fingerprint) == true
                    } }
                    if (warm != null && warm.width >= DocumentPreviews.minimumCoverWidth(work.document.title, work.document.mimeType, WIDTH)) {
                        if (current(work)) publish(work.document, warm, work.generation)
                        continue
                    }
                }
                val folder = try {
                    directory().also {
                        check(it.isDirectory || it.mkdirs())
                        if (!prepared || clear) {
                            it.listFiles()?.forEach { file ->
                                if (file.name.startsWith(".pending-") || clear && file.name.matches(DocumentPreviews.CACHE_FILE_NAME)) file.delete()
                            }
                            DocumentPreviews.trim(it)
                            prepared = true
                        }
                    }
                } catch (_: Exception) { null } // Unavailable cache storage must not prevent a visible preview.
                if (work != null) {
                    val document = work.document
                    work.signal.throwIfCanceled()
                    var needsEnvironment = false
                    val cached = if (folder != null && document.hash != null)
                        cachedReader(cacheFile(folder, document.hash, document.mimeType, work.fontGeneration), WIDTH, HEIGHT,
                            DocumentPreviews.minimumCoverWidth(document.title, document.mimeType, WIDTH), work.signal) { dependency ->
                                if (dependency?.diagramFingerprint != null && work.diagramFonts == null) needsEnvironment = true
                                dependency?.matches(work.diagramFonts?.fingerprint) == true
                            } else null
                    if (needsEnvironment) {
                        val admitted = synchronized(lock) {
                            if (!current(work)) false else {
                                awaitingFontEnvironment[document.id] = document.revision
                                if (fontEnvironmentRequestPending || fontEnvironmentRetryReady) false
                                else { fontEnvironmentRequestPending = true; true }
                            }
                        }
                        if (admitted) try { onDiagramEnvironmentNeeded() }
                        catch (failure: Throwable) {
                            fontEnvironmentPreparationFailed(work.fontGeneration)
                            throw failure
                        }
                        continue
                    }
                    image = cached?.image
                    shadow = cached?.shadow
                    var regions = cached?.regions
                    var fontDependency = cached?.fontDependency
                    var hash = document.hash
                    var mime = document.mimeType
                    if (image == null) {
                        val loaded = loadWithEnvironment?.invoke(document, work.signal, work.fontGeneration, work.diagramFonts)
                            ?: load(document, work.signal, work.fontGeneration)
                        try {
                            work.signal.throwIfCanceled()
                            check(loaded.fontGeneration == work.fontGeneration) { "Cover used a different font generation." }
                            check(DocumentPreviews.validHash(loaded.hash) && (hash == null || hash == loaded.hash))
                            hash = loaded.hash
                            mime = loaded.mimeType
                            regions = RasterRegion.snapshot(loaded.regions)
                            fontDependency = loaded.fontDependency
                            image = DocumentPreviews.page(loaded.image, android.graphics.Color.TRANSPARENT, WIDTH, HEIGHT)
                            shadow = DocumentPreviews.copyShadow(loaded.shadow, loaded.image.width, loaded.image.height,
                                requireNotNull(image).width, requireNotNull(image).height)
                        } finally { loaded.image.recycle(); loaded.shadow?.recycle() }
                        if (folder != null && fontDependency != null && current(work)) try {
                            DocumentPreviews.write(folder, cacheFile(folder, requireNotNull(hash), mime, work.fontGeneration), requireNotNull(image), regions, shadow = shadow, fontDependency = fontDependency)
                        } catch (_: Exception) { /* The in-memory preview remains useful. */ }
                    }
                    if (fontDependency?.matches(work.diagramFonts?.fingerprint) == true && current(work)) {
                        val original = requireNotNull(image)
                        image = BitmapTheme.apply(original, work.appearance, work.signal, regions, shadow = shadow,
                            pdfCover = mime == "application/pdf")
                        if (image !== original) original.recycle()
                    }
                    val delivered = synchronized(lock) {
                        if (fontDependency?.matches(work.diagramFonts?.fingerprint) != true || !current(work)) null else requireNotNull(image).also {
                            memory?.put(memoryKey(requireNotNull(hash), mime, work.appearance, work.fontGeneration), it, work.memoryGeneration, fontDependency)
                            image = null // Shared bitmaps may outlive this worker and its visible map.
                        }
                    }
                    if (delivered != null) publish(document.copy(hash = requireNotNull(hash), mimeType = mime,
                        category = LibraryCategory.of(document.title, mime)), delivered, work.generation)
                }
            } catch (_: LibrarySourceChangedException) {
                if (work != null && current(work)) try { onSourceChanged(work.document) }
                catch (_: OutOfMemoryError) { /* Optional notification; keep the worker usable. */ }
                catch (_: Exception) { /* The owner may have closed before notification. */ }
            } catch (_: LibrarySourceMissingException) {
                if (work != null && current(work)) try { onSourceMissing(work.document) }
                catch (_: OutOfMemoryError) { /* Optional notification; keep the worker usable. */ }
                catch (_: Exception) { /* The owner may have closed before notification. */ }
            } catch (_: OutOfMemoryError) {
                // A failed optional cover must not terminate this worker or block the next item.
            } catch (_: Exception) {
                // Unsupported, protected, changed or unavailable documents keep their format fallback.
            } finally {
                deadline?.cancel(false)
                image?.recycle()
                shadow?.recycle()
                synchronized(lock) { if (running === work) running = null }
                retirePlan(work?.diagramFonts)
            }
        }
    }

    private fun current(work: Work) = !work.signal.isCanceled &&
        isCurrent(work.document.id, work.document.revision, work.generation)

    companion object {
        internal const val WIDTH = 240
        internal const val HEIGHT = 320
        private const val TIMEOUT_SECONDS = 15L
        private val worker = Executors.newSingleThreadExecutor { task -> Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            task.run()
        }, "alldoc-library-previews").apply { isDaemon = true } }
        private val timeouts = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "alldoc-preview-deadline").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

        // Include the parsed type: a cover cannot confirm an old alias's provisional MIME.
        private fun memoryKey(hash: String, mime: String?, appearance: ThemeSettings, fontGeneration: String?) =
            PreviewMemory.Key("library:${PreviewCacheIdentity.libraryContentIdentity(hash, mime)}:${DocumentPreviews.CACHE_MEMORY_ROLES}", WIDTH, HEIGHT, appearance, fontGeneration)

        private fun cacheFile(folder: File, hash: String, mime: String?, fontGeneration: String?): File {
            val key = MessageDigest.getInstance("SHA-256").digest(PreviewCacheIdentity.libraryContentIdentity(hash, mime).toByteArray()).toHexString()
            return File(folder, "${PreviewCacheIdentity.withFontGeneration(key, fontGeneration)}.png")
        }

        internal fun cancelAfterTimeout(signal: CancellationSignal) = timeouts.schedule({ signal.cancel() }, TIMEOUT_SECONDS, TimeUnit.SECONDS)

        internal fun render(context: Context, document: LibraryDocument, signal: CancellationSignal,
            width: Int = WIDTH, height: Int = HEIGHT, fontGeneration: String? = null,
            acquireFonts: (CancellationSignal) -> DocumentFontSnapshot = { request ->
                DocumentFontStores.forApplication(context).acquire { request.throwIfCanceled() }
            }, preparedDiagramFonts: DiagramFontPlan? = null,
            acquireDiagramFonts: ((DocumentFontSnapshot, CancellationSignal) -> DiagramFontPlan)? = null): Preview {
            require(preparedDiagramFonts == null || preparedDiagramFonts.managedGeneration == fontGeneration)
            var image: Bitmap? = null
            var mime: String? = null
            var shadow: Bitmap? = null
            var regions: List<RasterRegion>? = null
            var acquiredFontGeneration: String? = null
            var fontDependency: PreviewFontDependency? = null
            try {
                val hash = DocumentSources(context).use { sources ->
                    val preparedInput = if (fontGeneration == null) sources.openIndexed(document, signal)
                    else sources.openIndexedWithFonts(document, signal, acquireFonts = { request ->
                        val snapshot = acquireFonts(request)
                        if (snapshot.generation != fontGeneration) {
                            val failure = IllegalStateException("Document fonts changed before the cover opened.")
                            try { snapshot.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                            throw failure
                        }
                        snapshot
                    }, preparedDiagramFonts = preparedDiagramFonts, acquireDiagramFonts = acquireDiagramFonts)
                    preparedInput.use { prepared ->
                        acquiredFontGeneration = prepared.fontGeneration
                        val session = prepared.session
                        mime = session.info.mimeType
                        image = if (session.info.supportsSheets) {
                            val cover = DocumentPreviews.nativeSheet(session, signal, width, height)
                            regions = cover.regions
                            shadow = cover.shadow
                            cover.image
                        } else if (session.info.reflowable && !session.info.continuous) {
                            regions = emptyList()
                            DocumentPreviews.text(session.bodyTextPrefix(768, signal), width, height)
                        } else {
                            val cover = DocumentPreviews.nativePageCover(session, 0, signal, width, height)
                            regions = cover.regions
                            shadow = cover.shadow
                            cover.image
                        }
                        signal.throwIfCanceled()
                        fontDependency = PreviewFontDependency.from(session)
                        prepared.hash
                    }
                }
                return Preview(hash, requireNotNull(image), mime, regions, shadow, acquiredFontGeneration, fontDependency).also { image = null; shadow = null }
            } finally { image?.recycle(); shadow?.recycle() }
        }
    }
}
