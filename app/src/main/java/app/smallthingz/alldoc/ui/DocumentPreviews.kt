package app.smallthingz.alldoc.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.Trace
import app.smallthingz.alldoc.state.StoredDocument
import app.smallthingz.alldoc.state.LibraryDocument
import app.smallthingz.alldoc.state.LibraryCatalog
import app.smallthingz.alldoc.sources.DocumentSources
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import app.smallthingz.alldoc.core.takeScalarSafe
import app.smallthingz.alldoc.core.DocumentFormats
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.fonts.DocumentFontSnapshot
import app.smallthingz.alldoc.engine.DiagramFontPlan
import app.smallthingz.alldoc.theme.BitmapTheme
import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.math.min
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/** Bounded original covers, with visible-only recovery when the disposable cache is missing.
 * Requests, saves and publication use [key]; content hashes remain unchanged in history. */
internal class DocumentPreviews(private val directory: () -> File,
    private val executor: Executor = worker, private val memory: PreviewMemory? = null,
    private val recover: ((StoredDocument, CancellationSignal) -> Cached?)? = null,
    private val recoverWithFonts: ((StoredDocument, CancellationSignal, String?) -> Cached?)? = null,
    private val recoverWithEnvironment: ((StoredDocument, CancellationSignal, String?, DiagramFontPlan?) -> Cached?)? = null,
    private val onDiagramEnvironmentNeeded: () -> Unit = {},
    private val publish: (String, Bitmap, Long) -> Unit) : Closeable {
    constructor(context: Context,
        acquireDiagramFonts: ((DocumentFontSnapshot, CancellationSignal) -> DiagramFontPlan)? = null,
        onDiagramEnvironmentNeeded: () -> Unit = {}, publish: (String, Bitmap, Long) -> Unit) :
        this(cacheDirectory(context, RECENT_CACHE_DIRECTORY), memory = PreviewMemory.forApplication(context),
            recoverWithEnvironment = { document, signal, fonts, plan ->
                recoverCover(context.applicationContext, document, signal, fonts, plan, acquireDiagramFonts)
            }, onDiagramEnvironmentNeeded = onDiagramEnvironmentNeeded, publish = publish)

    private data class Save(val hash: String, val image: Bitmap?, val text: String?, val regions: List<RasterRegion>? = null,
        val shadow: Bitmap? = null, val fontDependency: PreviewFontDependency? = null, var displayRequested: Boolean = false) {
        fun recycle() { image?.recycle(); shadow?.recycle() }
    }
    private val lock = Any()
    private val loads = LinkedHashSet<String>()
    private val visible = LinkedHashMap<String, StoredDocument>()
    // Once an owner supplies visibility, persistence alone cannot create display demand.
    private var visibilityKnown = false
    private var paintedHashes: Set<String>? = null
    private val explicitDisplay = LinkedHashSet<String>()
    private val attempted = HashSet<String>()
    private var recovering: Pair<StoredDocument, CancellationSignal>? = null
    private var pending: Save? = null
    private data class DisplayLoad(val hash: String, val signal: CancellationSignal = CancellationSignal()) {
        var diagramFonts: DiagramFontPlan? = null
        val fontGeneration = PreviewCacheIdentity.fontGeneration(hash)
    }
    private var displayLoad: DisplayLoad? = null
    private var scheduled = false
    private var scrolling = false
    private enum class CacheClear { NONE, QUEUED, RUNNING, FAILED }
    private var clearState = CacheClear.NONE
    private var closed = false
    private var revision = 0L
    private var cacheRevision = 0L // Appearance changes cannot discard an original cover save.
    private var prepared = false
    private var appearance = ThemeSettings(ReadingMode.ORIGINAL)
    private var fontGeneration: String? = null
    private var diagramFonts: DiagramFontPlan? = null
    private val retiringPlans = ArrayDeque<DiagramFontPlan>()
    private val awaitingFontEnvironment = LinkedHashSet<String>()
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
        awaitingFontEnvironment.forEach { key ->
            if (key in visible && loads.size < MAX_LOADS) { attempted.remove(key); loads.add(key) }
        }
        awaitingFontEnvironment.clear()
    }

    fun setFontGeneration(value: String?): Boolean = setFontEnvironment(value, null)
    fun keyFor(hash: String, mime: String?): String = synchronized(lock) { key(hash, mime, fontGeneration) }

    fun setFontEnvironment(value: String?, plan: DiagramFontPlan?): Boolean {
        require(value == null || validHash(value))
        require(plan == null || plan.managedGeneration == value)
        val cancelled = synchronized(lock) {
            if (closed || fontGeneration == value && diagramFonts?.fingerprint == plan?.fingerprint) return false
            val replacement = plan?.retain()
            diagramFonts?.let(retiringPlans::addLast)
            diagramFonts = replacement
            fontGeneration = value
            revision++
            val documents = visible.values.toList()
            visible.clear()
            documents.forEach { visible[key(it.hash, it.metadata.mimeType, value)] = it }
            loads.clear(); explicitDisplay.clear(); attempted.clear()
            awaitingFontEnvironment.clear(); fontEnvironmentRetryReady = false; fontEnvironmentRequestPending = false
            visible.keys.take(MAX_LOADS).forEach(loads::add)
            pending?.displayRequested = false
            if (pending != null || loads.isNotEmpty() || retiringPlans.isNotEmpty()) schedule()
            displayLoad?.also { displayLoad = null }?.signal
        }
        cancelled?.cancel()
        return true
    }

    fun setAppearance(value: ThemeSettings): Boolean {
        val cancelled = synchronized(lock) {
            if (closed || appearance == value) return false
            appearance = value
            revision++
            recovering?.first?.let { attempted.remove(key(it.hash, it.metadata.mimeType, fontGeneration)) }
            displayLoad?.hash?.let { if (loads.size < MAX_LOADS) loads.add(it) }
            if (pending != null || loads.isNotEmpty() || retiringPlans.isNotEmpty()) schedule()
            displayLoad?.also { displayLoad = null }?.signal
        }
        cancelled?.cancel()
        return true
    }

    /** A retained/offscreen Home may keep its pixels, but must not reopen documents. */
    fun setVisible(documents: List<StoredDocument>, paintedHashes: Set<String>? = null) {
        val cancelled = synchronized(lock) {
            if (closed) return
            val next = documents.asSequence().filter { validHash(it.hash) && validKey(key(it.hash, it.metadata.mimeType, fontGeneration)) }
                .distinctBy { it.hash }.take(50).associateBy { key(it.hash, it.metadata.mimeType, fontGeneration) }
            visibilityKnown = true
            val emptyViewport = next.isEmpty() && paintedHashes.isNullOrEmpty()
            if (!emptyViewport && visible == next && this.paintedHashes == paintedHashes) { schedule(); return }
            this.paintedHashes = paintedHashes
            val retired = visible.keys - next.keys
            fun retiresDemand(key: String): Boolean {
                val hash = contentHash(key)
                if (paintedHashes != null && hash !in paintedHashes) return true
                if (key !in retired) return false
                // A painted explicit card may outlive its history row. Keep its disk demand,
                // but retire the old key when the row remains present under a new interpretation.
                return paintedHashes == null || key !in explicitDisplay || next.values.any { it.hash == hash }
            }
            val changed = next.filter { (hash, document) -> visible[hash] != document }.keys
            // A current-document request can lack a StoredDocument in this window. Preserve
            // that explicit request while rows change, but retire all display demand on exit.
            if (emptyViewport) { loads.clear(); explicitDisplay.clear() }
            else {
                loads.removeAll(::retiresDemand)
            }
            pending?.takeIf { emptyViewport || retiresDemand(it.hash) }?.displayRequested = false
            val interrupted = displayLoad?.takeIf { emptyViewport || retiresDemand(it.hash) || it.hash in retired || it.hash in changed }
            if (interrupted != null) {
                if (!emptyViewport && !retiresDemand(interrupted.hash) && loads.size < MAX_LOADS) loads.add(interrupted.hash)
                displayLoad = null
            }
            explicitDisplay.removeAll(::retiresDemand)
            attempted.retainAll(next.keys)
            attempted.removeAll(changed)
            visible.clear(); visible.putAll(next)
            awaitingFontEnvironment.retainAll(next.keys)
            retryFontEnvironmentOnAdmission()
            changed.forEach { if (loads.size < MAX_LOADS) loads.add(it) }
            if (loads.isNotEmpty()) schedule()
            interrupted?.signal
        }
        cancelled?.cancel()
    }

    fun cached(hash: String): Bitmap? = synchronized(lock) {
        if (closed || clearState != CacheClear.NONE || !validKey(hash) ||
            PreviewCacheIdentity.fontGeneration(hash) != fontGeneration) null
        else memory?.get(memoryKey(hash, appearance)) { it?.matches(diagramFonts?.fingerprint) == true }?.takeIf { image ->
            image.width >= (visible[hash]?.let { minimumCoverWidth(it.title, it.metadata.mimeType, WIDTH) } ?: 1)
        }
    }

    /** Validate beside the writer: readCached removes invalid PNG/metadata pairs. */
    suspend fun hasPageCover(hash: String, minimumWidth: Int, signal: CancellationSignal,
        fontDependency: PreviewFontDependency? = null): Boolean =
        suspendCancellableCoroutine { continuation ->
            val generation = synchronized(lock) { cacheRevision }
            try {
                executor.execute {
                    if (!continuation.isActive) return@execute
                    val result = runCatching {
                        signal.throwIfCanceled()
                        if (synchronized(lock) { closed || clearState != CacheClear.NONE || cacheRevision != generation || !validKey(hash) }) false
                        else {
                            val cover = readCached(File(prepareFolder(), "$hash.png"), minimumWidth = minimumWidth, signal = signal,
                                acceptsFonts = { fontDependency != null && it == fontDependency })
                            try {
                                signal.throwIfCanceled()
                                cover != null && synchronized(lock) { !closed && clearState == CacheClear.NONE && cacheRevision == generation }
                            } finally { cover?.recycle() }
                        }
                    }
                    continuation.resumeWith(result)
                }
            } catch (failure: Throwable) { continuation.resumeWith(Result.failure(failure)) }
        }

    /** Defer display I/O during motion without pausing original-cover persistence. */
    fun setScrolling(value: Boolean) {
        val cancel = synchronized(lock) {
            if (closed || scrolling == value) return
            scrolling = value
            if (!value) {
                schedule()
                null
            } else {
                displayLoad?.also { load ->
                    displayLoad = null
                    if (!visibilityKnown || load.hash in visible || load.hash in explicitDisplay) {
                        attempted.remove(load.hash)
                        if (loads.size < MAX_LOADS) loads.add(load.hash)
                    }
                }?.signal
            }
        }
        cancel?.cancel()
    }

    fun request(hash: String) = synchronized(lock) {
        if (!closed && validKey(hash) && PreviewCacheIdentity.fontGeneration(hash) == fontGeneration &&
            paintedHashes?.contains(contentHash(hash)) != false &&
            (displayLoad?.hash == hash || hash in loads || loads.size < MAX_LOADS)) {
            // Retain a current-document request even after its worker completes; it may lack
            // a StoredDocument row. The next exit retires it along with the viewport demand.
            val retryWaiting = fontEnvironmentRetryReady && hash in awaitingFontEnvironment
            awaitingFontEnvironment.remove(hash)
            fontEnvironmentRetryReady = false // An explicit request is a new admission, not a UI bind.
            explicitDisplay.remove(hash)
            explicitDisplay.add(hash)
            while (explicitDisplay.size > MAX_LOADS) explicitDisplay.remove(explicitDisplay.first())
            if (displayLoad?.hash != hash || retryWaiting) {
                loads.add(hash)
                schedule()
            }
        }
    }
    /** Off-main preparation owns its copy until one synchronous admission or close.
     * The caller must serialize isCurrent and onAdmitted with its owner mutations (Main for
     * ReaderModel). Both run inside the queue lock, with no suspension or image preparation between.
     * Queue ownership survives a scheduling failure, as it does for ordinary savePage. */
    internal class PreparedPage internal constructor(
        enqueue: (() -> Boolean, () -> Unit) -> Boolean,
        discard: () -> Unit
    ) : Closeable {
        private var enqueue: ((() -> Boolean, () -> Unit) -> Boolean)? = enqueue
        private var discard: (() -> Unit)? = discard

        @Synchronized fun admit(isCurrent: () -> Boolean, onAdmitted: () -> Unit = {}): Boolean {
            val action = enqueue ?: return false
            enqueue = null
            discard = null // admitSave now owns cleanup, including a throwing predicate.
            return action(isCurrent, onAdmitted)
        }

        @Synchronized override fun close() {
            enqueue = null
            val release = discard
            discard = null
            release?.invoke()
        }
    }

    /** Call off-main with a native thumbnail. The owned copy outlives the source bitmap. */
    fun savePage(hash: String, image: Bitmap, paper: Int, regions: List<RasterRegion>? = null, shadow: Bitmap? = null,
        fontDependency: PreviewFontDependency? = null) {
        preparePage(hash, image, paper, regions, shadow, fontDependency)?.use { it.admit({ true }) }
    }

    /** Copy/snapshot only; this cannot replace pending work or schedule a cache write. */
    internal fun preparePage(hash: String, image: Bitmap, paper: Int, regions: List<RasterRegion>? = null,
        shadow: Bitmap? = null, fontDependency: PreviewFontDependency? = null): PreparedPage? {
        val generation = synchronized(lock) {
            if (closed || !validKey(hash)) return null
            cacheRevision
        }
        require(image.width <= WIDTH && image.height <= HEIGHT)
        val snapshot = RasterRegion.snapshot(regions)
        val owned = page(image, paper)
        var mask: Bitmap? = null
        return try {
            mask = copyShadow(shadow, image.width, image.height, owned.width, owned.height)
            val value = Save(hash, owned, null, snapshot, mask, fontDependency)
            PreparedPage({ isCurrent, onAdmitted -> admitSave(value, isCurrent, onAdmitted, generation) }, value::recycle)
        } catch (failure: Throwable) { owned.recycle(); mask?.recycle(); throw failure }
    }
    fun saveText(hash: String, text: String, fontDependency: PreviewFontDependency? = null) =
        save(Save(hash, null, text.takeScalarSafe(768), fontDependency = fontDependency))
    private fun save(value: Save) { admitSave(value, { true }, {}) }

    private fun admitSave(value: Save, isCurrent: () -> Boolean, onAdmitted: () -> Unit,
        preparedGeneration: Long? = null): Boolean = synchronized(lock) {
        var transferred = false
        try {
            val generation = preparedGeneration ?: cacheRevision
            if (closed || generation != cacheRevision || !validKey(value.hash) || value.fontDependency == null)
                return@synchronized false
            if (!isCurrent() || generation != cacheRevision) return@synchronized false
            value.displayRequested = value.fontDependency.matches(diagramFonts?.fingerprint) &&
                PreviewCacheIdentity.fontGeneration(value.hash) == fontGeneration &&
                (!visibilityKnown || value.hash in visible || value.hash in explicitDisplay)
            val previous = pending
            pending = value // Linearization point: caller is still current; the queue owns the copy.
            transferred = true
            previous?.recycle()
            onAdmitted() // Record acceptance even if scheduling subsequently throws; pending retains ownership.
            memory?.clear("recent:${value.hash}:")
            if (!scrolling) loads.remove(value.hash)
            schedule()
            true
        } finally { if (!transferred) value.recycle() }
    }
    fun clear() {
        val cancelled = synchronized(lock) {
            if (closed) return
            revision++; cacheRevision++
            pending?.recycle()
            pending = null
            loads.clear(); visible.clear(); explicitDisplay.clear(); attempted.clear()
            awaitingFontEnvironment.clear(); fontEnvironmentRetryReady = false; fontEnvironmentRequestPending = false
            clearState = CacheClear.QUEUED
            memory?.clear("recent:")
            schedule()
            displayLoad?.also { displayLoad = null }?.signal
        }
        cancelled?.cancel()
    }
    fun isCurrent(value: Long) = synchronized(lock) { !closed && revision == value }
    override fun close() {
        val cancelled = synchronized(lock) {
            closed = true; revision++; cacheRevision++; pending?.recycle(); pending = null
            diagramFonts?.let(retiringPlans::addLast); diagramFonts = null
            loads.clear(); visible.clear(); explicitDisplay.clear(); attempted.clear()
            awaitingFontEnvironment.clear(); fontEnvironmentRetryReady = false; fontEnvironmentRequestPending = false
            val signal = displayLoad?.also { displayLoad = null }?.signal
            schedule()
            signal
        }
        cancelled?.cancel()
    }
    private fun current(load: DisplayLoad?) = synchronized(lock) {
        load != null && displayLoad === load && load.fontGeneration == fontGeneration && !load.signal.isCanceled
    }

    private fun canPersist(generation: Long) = synchronized(lock) { !closed && cacheRevision == generation }

    private fun hasWork() = retiringPlans.isNotEmpty() || clearState == CacheClear.QUEUED ||
        clearState == CacheClear.NONE && !closed && (pending != null || !scrolling && loads.isNotEmpty())

    private fun schedule(retryClear: Boolean = true) {
        // Inbound work may retry once. The drain's own completion must not spin on a failed clear.
        if (retryClear && clearState == CacheClear.FAILED) clearState = CacheClear.QUEUED
        if (!scheduled && hasWork()) {
            scheduled = true
            try { executor.execute(::drain) }
            catch (failure: Throwable) { scheduled = false; throw failure }
        }
    }

    /** Called only by this owner's existing serial preview worker. */
    private fun prepareFolder(clear: Boolean = false): File {
        val folder = directory()
        check(folder.isDirectory || folder.mkdirs())
        if (!prepared || clear) {
            PreviewCacheIdentity.cleanupRecent(folder, clear)
            if (clear) check(folder.listFiles()?.none { it.name.matches(CACHE_FILE_NAME) } == true) {
                "Recent preview clear is incomplete"
            }
            trim(folder)
            prepared = true
        }
        return folder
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
            schedule(retryClear = false)
        } }
    }

    private fun drainPending() {
        while (true) {
            val retired = synchronized(lock) { retiringPlans.pollFirst() }
            if (retired != null) { retirePlan(retired); continue }
            val save: Save?
            val hash: String?
            val clear: Boolean
            val generation: Long
            val cacheGeneration: Long
            val memoryGeneration: Long
            val treatment: ThemeSettings
            val minimumWidth: Int
            val load: DisplayLoad?
            synchronized(lock) {
                if (!hasWork()) return
                // A lease may have been queued after the poll above.
                clear = clearState == CacheClear.QUEUED
                if (!clear && (clearState != CacheClear.NONE || closed ||
                        pending == null && (scrolling || loads.isEmpty()))) continue
                generation = revision
                cacheGeneration = cacheRevision
                treatment = appearance
                if (clear) clearState = CacheClear.RUNNING
                save = if (clear) null else pending.also { pending = null }
                hash = if (clear) null else save?.hash ?: loads.first().also { loads.remove(it) }
                // Saves own persistence independently. Their optional display request can retire
                // before selection; a later explicit request can admit it again.
                load = if (!scrolling && hash != null && (save == null || save.displayRequested || hash in loads)) DisplayLoad(hash) else null
                if (scrolling && save?.displayRequested == true && loads.size < MAX_LOADS) loads.add(save.hash)
                if (!scrolling) loads.remove(hash)
                displayLoad = load
                minimumWidth = visible[hash]?.let { minimumCoverWidth(it.title, it.metadata.mimeType, WIDTH) } ?: 1
                // Another owner may have read the old disk cover after this save was queued.
                if (save != null) memory?.clear("recent:$hash:")
                memoryGeneration = memory?.generation() ?: 0
            }
            var image: Bitmap? = save?.image
            var shadow: Bitmap? = save?.shadow
            var regions = save?.regions
            var fontDependency = save?.fontDependency
            var needsEnvironment = false
            var replaceEnvironment = false
            var recovery: Pair<StoredDocument, CancellationSignal>? = null
            var cleared = false
            try {
                if (clear) memory?.clear("recent:")
                if (load != null) synchronized(lock) {
                    if (current(load)) load.diagramFonts = diagramFonts?.retain()
                }
                if (save == null) load?.signal?.throwIfCanceled()
                if (hash != null && save == null) {
                    val warm = memory?.get(memoryKey(hash, treatment)) { it?.matches(load?.diagramFonts?.fingerprint) == true }
                    if (warm != null && warm.width >= minimumWidth) {
                        if (isCurrent(generation) && current(load)) publish(hash, warm, generation)
                        continue
                    }
                }
                val folder = prepareFolder(clear)
                cleared = clear
                if (hash != null) {
                    val file = File(folder, "$hash.png")
                    // Keep an existing page preview when a user later opens its text view.
                    if (save == null && !current(load) || save != null && !canPersist(cacheGeneration)) continue
                    if (image == null) readCached(file, minimumWidth = minimumWidth,
                        signal = if (save == null) load?.signal else null, acceptsFonts = { dependency ->
                            if (save != null) dependency != null && dependency == save.fontDependency else {
                                if (dependency?.diagramFingerprint != null && load?.diagramFonts == null) needsEnvironment = true
                                if (dependency?.matches(load?.diagramFonts?.fingerprint) != true) replaceEnvironment = true
                                dependency?.matches(load?.diagramFonts?.fingerprint) == true
                            }
                        })?.let { cached ->
                        image = cached.image
                        shadow = cached.shadow
                        regions = cached.regions
                        fontDependency = cached.fontDependency
                    }
                    if (needsEnvironment && save == null) {
                        val admitted = synchronized(lock) {
                            if (!current(load)) false else {
                                awaitingFontEnvironment.add(hash)
                                if (fontEnvironmentRequestPending || fontEnvironmentRetryReady) false
                                else { fontEnvironmentRequestPending = true; true }
                            }
                        }
                        if (admitted) try { onDiagramEnvironmentNeeded() }
                        catch (failure: Throwable) {
                            fontEnvironmentPreparationFailed(requireNotNull(load).fontGeneration)
                            throw failure
                        }
                        continue
                    }
                    if (image == null && save != null) {
                        image = text(save.text.orEmpty())
                        regions = emptyList()
                    }
                    if (image == null && (recover != null || recoverWithFonts != null || recoverWithEnvironment != null)) {
                        recovery = synchronized(lock) {
                            visible[hash]?.takeIf { isCurrent(generation) && current(load) && attempted.add(hash) }?.let {
                                (it to requireNotNull(load).signal).also { work -> recovering = work }
                            }
                        }
                        recovery?.let { (document, signal) ->
                            val deadline = LibraryPreviews.cancelAfterTimeout(signal)
                            try {
                                val expectedFonts = requireNotNull(load).fontGeneration
                                val loaded = if (recoverWithEnvironment != null) recoverWithEnvironment.invoke(document, signal, expectedFonts, load.diagramFonts)
                                    else if (recoverWithFonts != null) recoverWithFonts.invoke(document, signal, expectedFonts)
                                    else {
                                        check(expectedFonts == null) { "Legacy preview recovery cannot label custom fonts." }
                                        recover?.invoke(document, signal)
                                    }
                                loaded?.let {
                                    if (it.fontGeneration != expectedFonts) {
                                        it.recycle()
                                        error("Recovered cover used a different font generation.")
                                    }
                                    image = it.image; shadow = it.shadow; regions = it.regions; fontDependency = it.fontDependency
                                }
                                signal.throwIfCanceled()
                            } finally { deadline.cancel(false) }
                        }
                    }
                    if (image != null && fontDependency != null && (save != null && canPersist(cacheGeneration) &&
                            (save.image != null || !file.isFile) || recovery != null && isCurrent(generation))) {
                        recovery?.second?.throwIfCanceled()
                        write(folder, file, requireNotNull(image), regions, shadow = shadow, fontDependency = fontDependency, replaceExisting = replaceEnvironment, valid = recovery?.let { work -> {
                            synchronized(lock) { isCurrent(generation) && !work.second.isCanceled && visible[hash] == work.first }
                        } })
                    }
                    if (image != null && fontDependency?.matches(load?.diagramFonts?.fingerprint) == true && isCurrent(generation) && current(load)) {
                        val original = requireNotNull(image)
                        image = BitmapTheme.apply(original, treatment, requireNotNull(load).signal, regions, shadow = shadow)
                        if (image !== original) original.recycle()
                    }
                    val delivered = synchronized(lock) {
                        if (fontDependency?.matches(load?.diagramFonts?.fingerprint) != true || !isCurrent(generation) || !current(load) || recovery?.let { it.second.isCanceled || visible[hash] != it.first } == true) null else image?.also {
                            memory?.put(memoryKey(hash, treatment), it, memoryGeneration, fontDependency)
                            image = null // Shared bitmaps may still be held by Compose after LRU eviction.
                        }
                    }
                    if (delivered != null) publish(hash, delivered, generation)
                }
            } catch (_: OutOfMemoryError) {
                // Drop this optional preview and keep the worker available for later requests.
            } catch (_: Exception) {
                // Previews are optional. Reading the document must not depend on cache availability.
            } finally {
                image?.recycle()
                shadow?.recycle()
                synchronized(lock) {
                    if (clear && clearState == CacheClear.RUNNING)
                        clearState = if (cleared) CacheClear.NONE else CacheClear.FAILED
                    if (displayLoad === load) displayLoad = null
                    if (recovering === recovery) recovering = null
                }
                retirePlan(load?.diagramFonts)
            }
        }
    }

    companion object {
        /** Each candidate is rehashed before parsing; neither history nor retained copies are changed. */
        internal fun recoverCover(context: Context, document: StoredDocument, signal: CancellationSignal,
            fontGeneration: String? = null, preparedDiagramFonts: DiagramFontPlan? = null,
            acquireDiagramFonts: ((DocumentFontSnapshot, CancellationSignal) -> DiagramFontPlan)? = null): Cached? {
            val expectedKey = key(document.hash, document.metadata.mimeType, fontGeneration)
            if (!validKey(expectedKey)) return null
            val tried = HashSet<String>()
            fun load(uri: String?): Cached? {
                if (uri == null || !tried.add(uri)) return null
                signal.throwIfCanceled()
                return try {
                    val metadata = document.metadata
                    val input = LibraryDocument(0, document.hash, document.title, metadata.mimeType, metadata.sizeBytes, uri, 0, 0)
                    val result = LibraryPreviews.render(context, input, signal, WIDTH, HEIGHT,
                        fontGeneration = fontGeneration,
                        preparedDiagramFonts = preparedDiagramFonts, acquireDiagramFonts = acquireDiagramFonts)
                    var accepted = false
                    try {
                        signal.throwIfCanceled()
                        if (result.fontGeneration == fontGeneration && key(result.hash, result.mimeType, result.fontGeneration) == expectedKey)
                            Cached(result.image, result.regions, result.shadow, result.fontGeneration, result.fontDependency).also { accepted = true } else null
                    } finally { if (!accepted) { result.image.recycle(); result.shadow?.recycle() } }
                } catch (cancelled: OperationCanceledException) { throw cancelled }
                catch (_: Exception) { signal.throwIfCanceled(); null }
            }
            load(document.metadata.sourceUri)?.let { return it }
            load(document.metadata.importUri)?.let { return it }
            signal.throwIfCanceled()
            val retained = try { DocumentSources(context).use { it.importUri(document.hash)?.toString() } }
                catch (cancelled: OperationCanceledException) { throw cancelled }
                catch (_: Exception) { signal.throwIfCanceled(); null }
            load(retained)?.let { return it }
            signal.throwIfCanceled()
            return LibraryCatalog(context).use { catalog ->
                for (uri in catalog.locationsForHash(document.hash, 16)) load(uri)?.let { return@use it }
                null
            }
        }

        private fun memoryKey(hash: String, appearance: ThemeSettings) =
            PreviewMemory.Key("recent:$hash:$CACHE_MEMORY_ROLES", WIDTH, HEIGHT, appearance, PreviewCacheIdentity.fontGeneration(hash))

        internal fun cacheDirectory(context: Context, name: String, vararg obsolete: String): () -> File {
            val application = context.applicationContext
            var folder: File? = null
            return {
                folder ?: application.cacheDir.let { root ->
                    obsolete.forEach { File(root, it).deleteRecursively() }
                    File(root, name).also { folder = it }
                }
            }
        }
        internal data class Cached(val image: Bitmap, val regions: List<RasterRegion>?, val shadow: Bitmap? = null,
            val fontGeneration: String? = null, val fontDependency: PreviewFontDependency? = null) {
            fun recycle() { image.recycle(); shadow?.recycle() }
        }

        /** Metadata is bound to the exact original PNG, including partial-write recovery. */
        internal fun minimumCoverWidth(name: String, mime: String?, width: Int): Int =
            if ((DocumentFormats.find(DocumentFormats.routingName("", mime)) ?: DocumentFormats.find(name))?.id == "markdown") width else 1

        internal fun readCached(file: File, width: Int = WIDTH, height: Int = HEIGHT, minimumWidth: Int = 1,
            signal: CancellationSignal? = null, acceptsFonts: (PreviewFontDependency?) -> Boolean = { true }): Cached? {
            val metadata = regionsFile(file)
            var image: Bitmap? = null
            var shadow: Bitmap? = null
            try {
                val encodedMetadata = readBounded(metadata, MAX_METADATA_BYTES, signal) ?: error("Missing preview metadata")
                val input = DataInputStream(ByteArrayInputStream(encodedMetadata))
                val magic = input.readInt()
                check(magic == REGION_MAGIC || magic == SHADOW_MAGIC)
                val count = input.readInt()
                check(count in -1..RasterRegion.LIMIT)
                val digest = ByteArray(32).also(input::readFully)
                val dependencyBytes = when (val kind = input.readUnsignedByte()) {
                    0, 1 -> byteArrayOf(kind.toByte())
                    2 -> byteArrayOf(2) + ByteArray(32).also(input::readFully)
                    else -> error("Invalid preview font provenance")
                }
                val fontDependency = when (dependencyBytes[0].toInt()) {
                    1 -> PreviewFontDependency.NONE
                    2 -> PreviewFontDependency(dependencyBytes.drop(1).toByteArray().toHexString())
                    else -> null
                }
                val regions = if (count < 0) null else {
                    val values = List(count) { RasterRegion(input.readFloat(), input.readFloat(), input.readFloat(), input.readFloat()) }
                    requireNotNull(RasterRegion.snapshot(values))
                }
                val shadowWidth = if (magic == SHADOW_MAGIC) input.readInt() else 0
                val shadowHeight = if (magic == SHADOW_MAGIC) input.readInt() else 0
                val weights = if (magic == SHADOW_MAGIC) {
                    check(shadowWidth in 1..LibraryPreviews.WIDTH && shadowHeight in 1..LibraryPreviews.HEIGHT)
                    ByteArray(shadowWidth * shadowHeight).also(input::readFully)
                } else null
                check(input.available() == 0)
                check(weights != null || encodedMetadata.size <= MAX_REGION_BYTES)
                val encoded = readBounded(file, MAX_FILE_BYTES.toInt(), signal) ?: error("Missing preview")
                if (weights != null) check(encoded.size.toLong() + encodedMetadata.size <= MAX_FILE_BYTES)
                val actualDigest = MessageDigest.getInstance("SHA-256").apply {
                    update(dependencyBytes); update(encoded); weights?.let { update(it) }
                }.digest()
                check(MessageDigest.isEqual(digest, actualDigest))
                // Verify the bounded pair before even requesting an environment. A valid
                // different environment is a miss; its pixels still need no bitmap decode.
                if (!acceptsFonts(fontDependency)) return null
                signal?.throwIfCanceled()
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(encoded, 0, encoded.size, bounds)
                check(bounds.outWidth in minimumWidth..width && bounds.outHeight in 1..height)
                if (weights != null) check(bounds.outWidth == shadowWidth && bounds.outHeight == shadowHeight)
                signal?.throwIfCanceled()
                image = requireNotNull(BitmapFactory.decodeByteArray(encoded, 0, encoded.size,
                    BitmapFactory.Options().apply { inScaled = false }))
                signal?.throwIfCanceled()
                if (weights != null) shadow = shadowFromBytes(weights, shadowWidth, shadowHeight)
                signal?.throwIfCanceled()
                file.setLastModified(System.currentTimeMillis())
                return Cached(requireNotNull(image), regions, shadow, fontDependency = fontDependency).also { image = null; shadow = null }
            } catch (cancelled: OperationCanceledException) {
                throw cancelled // Cancellation does not make a valid cover corrupt.
            } catch (_: Exception) {
                signal?.throwIfCanceled()
                file.delete()
                metadata.delete()
                return null
            } finally { image?.recycle(); shadow?.recycle() }
        }

        private fun readBounded(file: File, limit: Int, signal: CancellationSignal? = null): ByteArray? {
            signal?.throwIfCanceled()
            val size = file.length()
            if (!file.isFile || size !in 1..limit.toLong()) return null
            return file.inputStream().use { input ->
                val bytes = ByteArray(size.toInt())
                var offset = 0
                while (offset < bytes.size) {
                    signal?.throwIfCanceled()
                    val count = input.read(bytes, offset, minOf(16 * 1024, bytes.size - offset))
                    check(count > 0)
                    offset += count
                }
                signal?.throwIfCanceled()
                check(input.read() == -1)
                bytes
            }
        }

        internal fun regionsFile(file: File) = File(file.parentFile, "${file.nameWithoutExtension}.regions")

        internal fun write(folder: File, file: File, image: Bitmap, regions: List<RasterRegion>? = null,
            valid: (() -> Boolean)? = null, shadow: Bitmap? = null, fontDependency: PreviewFontDependency? = null, replaceExisting: Boolean = false) {
            val snapshot = RasterRegion.snapshot(regions)
            val weights = shadow?.let { shadowBytes(it, image.width, image.height) }
            val dependencyBytes = when {
                fontDependency == null -> byteArrayOf(0)
                fontDependency.diagramFingerprint == null -> byteArrayOf(1)
                else -> byteArrayOf(2) + fontDependency.diagramFingerprint.hexToByteArray()
            }
            val temporary = File.createTempFile(".pending-", ".png", folder)
            var metadataTemporary: File? = null
            var replaced = false
            var committed = false
            try {
                val digest = MessageDigest.getInstance("SHA-256").apply { update(dependencyBytes) }
                DigestOutputStream(temporary.outputStream(), digest).use {
                    check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
                check(temporary.length() in 1..MAX_FILE_BYTES)
                weights?.let { digest.update(it) }
                metadataTemporary = File.createTempFile(".pending-", ".regions", folder)
                DataOutputStream(metadataTemporary.outputStream()).use { output ->
                    output.writeInt(if (weights == null) REGION_MAGIC else SHADOW_MAGIC)
                    output.writeInt(snapshot?.size ?: -1)
                    output.write(digest.digest())
                    output.write(dependencyBytes)
                    snapshot?.forEach { region ->
                        output.writeFloat(region.left); output.writeFloat(region.top)
                        output.writeFloat(region.right); output.writeFloat(region.bottom)
                    }
                    if (weights != null) {
                        output.writeInt(image.width); output.writeInt(image.height); output.write(weights)
                    }
                }
                if (weights != null) check(temporary.length() + metadataTemporary.length() <= MAX_FILE_BYTES)
                if (valid != null) {
                    check(valid())
                    // Recovery only fills a miss. A cover already restored by another queued save wins.
                    if (!replaceExisting && (file.exists() || regionsFile(file).exists())) return
                }
                check(temporary.renameTo(file))
                replaced = true
                check(metadataTemporary.renameTo(regionsFile(file)))
                if (valid != null) check(valid())
                committed = true
                trim(folder)
            } finally {
                temporary.delete()
                metadataTemporary?.delete()
                if (replaced && !committed) { file.delete(); regionsFile(file).delete() }
            }
        }
        internal fun trim(folder: File) {
            val entries = folder.listFiles() ?: return
            entries.filter { it.extension == "regions" && it.name.matches(CACHE_FILE_NAME) && it.isFile }
                .forEach { if (!File(folder, "${it.nameWithoutExtension}.png").isFile) it.delete() }
            val files = entries.mapNotNull { file ->
                if (file.name.matches(FILE_NAME) && file.isFile) file to file.lastModified() else null
            }.sortedByDescending { it.second }
            var bytes = 0L
            var count = 0
            files.forEach { (file, _) ->
                val metadata = regionsFile(file)
                val size = file.length() + metadata.length()
                if (!metadata.isFile || count >= MAX_FILES || bytes + size > MAX_BYTES) {
                    file.delete(); metadata.delete()
                } else { count++; bytes += size }
            }
        }
        /** Covers keep authored pixels; bitmap display no longer consumes coverage metadata. */
        internal fun nativePageCover(session: DocumentSession, index: Int, signal: CancellationSignal,
            width: Int = WIDTH, height: Int = HEIGHT): Cached {
            val image = nativePage(session, index, signal, width, height)
            try {
                signal.throwIfCanceled()
                return Cached(image, regions = null)
            } catch (failure: Throwable) { image.recycle(); throw failure }
        }

        /** Render at cover size so a filtered resize cannot change paper/ink classification. */
        internal fun nativePage(session: DocumentSession, index: Int, signal: CancellationSignal,
            width: Int = WIDTH, height: Int = HEIGHT): Bitmap {
            require(width > 0 && height > 0)
            signal.throwIfCanceled()
            if (session.info.continuous) session.renderCover(index, width, height, signal)?.let { image ->
                try {
                    signal.throwIfCanceled()
                    check(image.width == width && image.height in 1..height) { "Preview exceeds its size limit." }
                    return image
                } catch (failure: Throwable) { image.recycle(); throw failure }
            }
            var aspect = session.pageAspect(index, signal)
            require(aspect.isFinite() && aspect > 0f)
            // Some formats use a placeholder until their first page has rendered.
            for (attempt in 0..1) {
                signal.throwIfCanceled()
                val requested = min(width, (height / aspect).toInt()).coerceAtLeast(1)
                val image = session.renderPage(index, requested, ThemeSettings(ReadingMode.ORIGINAL), signal)
                try {
                    signal.throwIfCanceled()
                    if (image.width <= width && image.height <= height) return image
                    aspect = image.height.toFloat() / image.width
                } catch (failure: Throwable) { image.recycle(); throw failure }
                image.recycle()
                if (requested == 1) break
            }
            error("Preview exceeds its size limit.")
        }

        /** Borrow original viewport pixels before theming. Whole-image scaling preserves
         * the receipt's normalized image bounds; this copy never owns the source bitmap. */
        internal fun sheetRasterCover(source: Bitmap, regions: List<RasterRegion>?, signal: CancellationSignal): Cached {
            signal.throwIfCanceled()
            Trace.beginSection("AllDoc.sheet.captureCover")
            try {
                val image = page(source, android.graphics.Color.TRANSPARENT)
                try {
                    val snapshot = RasterRegion.snapshot(regions)
                    signal.throwIfCanceled()
                    return Cached(image, snapshot)
                } catch (failure: Throwable) { image.recycle(); throw failure }
            } finally { Trace.endSection() }
        }

        /** Grid covers do not resolve workbook print pages or borrow their raster masks. */
        internal fun nativeSheet(session: DocumentSession, signal: CancellationSignal,
            width: Int = WIDTH, height: Int = HEIGHT, viewport: SheetViewport? = null): Cached {
            require(width in 1..512 && height in 1..512)
            signal.throwIfCanceled()
            val request = if (viewport != null) {
                viewport.checked()
                val fit = min(1.0, min(width.toDouble() / viewport.width, height.toDouble() / viewport.height))
                // At minimum zoom, preserve the viewed area before reducing its bounded raster.
                val factor = max(fit, .0625 / viewport.scale)
                viewport.copy(scale = (viewport.scale * factor).coerceIn(.0625, 32.0),
                    width = ceil(viewport.width * factor).toInt().coerceAtMost(viewport.width),
                    height = ceil(viewport.height * factor).toInt().coerceAtMost(viewport.height))
            } else {
                val workbook = requireNotNull(session.workbook(signal))
                val sheet = requireNotNull(workbook.sheets.firstOrNull { it.index == workbook.activeSheet } ?: workbook.sheets.firstOrNull())
                val geometry = requireNotNull(session.sheetGeometry(sheet.index, signal))
                require(geometry.sheet.index == sheet.index)
                SheetViewport(sheet.index, 0.0, 0.0, min(width / 480.0, height / 640.0).coerceIn(.0625, 1.0), width, height)
            }.checked()
            var image = session.renderSheet(request, ThemeSettings(ReadingMode.ORIGINAL), signal)
            try {
                signal.throwIfCanceled()
                check(image.width == request.width && image.height == request.height) { "Preview exceeds its size limit." }
                val regions = RasterRegion.snapshot(session.sheetRasterRegions(request, signal))
                signal.throwIfCanceled()
                if (image.width > width || image.height > height) {
                    val source = image
                    image = page(source, android.graphics.Color.TRANSPARENT, width, height)
                    source.recycle()
                }
                signal.throwIfCanceled()
                return Cached(image, regions)
            } catch (failure: Throwable) { image.recycle(); throw failure }
        }

        internal fun page(source: Bitmap, paper: Int, width: Int = WIDTH, height: Int = HEIGHT): Bitmap {
            check(!source.isRecycled)
            val scale = min(1f, min(width.toFloat() / source.width, height.toFloat() / source.height))
            val image = Bitmap.createBitmap((source.width * scale).roundToInt().coerceAtLeast(1),
                (source.height * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            try {
                image.eraseColor(paper)
                Canvas(image).drawBitmap(source, null, RectF(0f, 0f, image.width.toFloat(), image.height.toFloat()),
                    Paint(Paint.FILTER_BITMAP_FLAG))
                return image
            } catch (failure: Throwable) { image.recycle(); throw failure }
        }
        /** Copy raw premultiplied W with the same filter/rectangle as page(), never normalize before filtering.
         * A paper background changes the cover's scene alpha but does not change this black-shadow weight. */
        internal fun copyShadow(source: Bitmap?, sourceWidth: Int, sourceHeight: Int, width: Int, height: Int): Bitmap? {
            if (source == null) return null
            require(!source.isRecycled && source.config == Bitmap.Config.ALPHA_8 &&
                source.width == sourceWidth && source.height == sourceHeight)
            require(width in 1..LibraryPreviews.WIDTH && height in 1..LibraryPreviews.HEIGHT)
            val image = Bitmap.createBitmap(width, height, Bitmap.Config.ALPHA_8)
            try {
                Canvas(image).drawBitmap(source, null, RectF(0f, 0f, width.toFloat(), height.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG))
                return image
            } catch (failure: Throwable) { image.recycle(); throw failure }
        }

        /** Packed rows exclude ALPHA_8's allocation padding; only this bounded plane is persisted. */
        private fun shadowBytes(image: Bitmap, width: Int, height: Int): ByteArray {
            require(!image.isRecycled && image.config == Bitmap.Config.ALPHA_8 &&
                image.width == width && image.height == height)
            require(width in 1..LibraryPreviews.WIDTH && height in 1..LibraryPreviews.HEIGHT)
            val allocated = ByteArray(image.byteCount)
            image.copyPixelsToBuffer(ByteBuffer.wrap(allocated))
            if (image.rowBytes == width && allocated.size == width * height) return allocated
            return ByteArray(width * height).also { packed ->
                for (row in 0 until height) allocated.copyInto(packed, row * width, row * image.rowBytes, row * image.rowBytes + width)
            }
        }

        private fun shadowFromBytes(weights: ByteArray, width: Int, height: Int): Bitmap {
            val image = Bitmap.createBitmap(width, height, Bitmap.Config.ALPHA_8)
            try {
                val pixels = if (image.rowBytes == width && image.byteCount == weights.size) weights
                else ByteArray(image.byteCount).also { padded ->
                    for (row in 0 until height) weights.copyInto(padded, row * image.rowBytes, row * width, (row + 1) * width)
                }
                image.copyPixelsFromBuffer(ByteBuffer.wrap(pixels))
                return image
            } catch (failure: Throwable) { image.recycle(); throw failure }
        }

        internal fun text(value: String, width: Int = WIDTH, height: Int = HEIGHT): Bitmap {
            val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                image.eraseColor(PAPER)
                val padding = 10f * width / WIDTH
                val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11f * width / WIDTH; color = 0xff202124.toInt() }
                val layout = StaticLayout.Builder.obtain(value, 0, value.length, paint, width - (2 * padding).roundToInt())
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false).setMaxLines(12).build()
                val canvas = Canvas(image)
                canvas.clipRect(padding, padding, width - padding, height - padding)
                canvas.translate(padding, padding)
                layout.draw(canvas)
                return image
            } catch (failure: Throwable) { image.recycle(); throw failure }
        }
        internal const val WIDTH = 144
        // Cover pixels depend on EPUB text, SVG/Markdown and native Word/Grid semantics, not only source bytes.
        // Bump this shared identity when those semantics change; keep content hashes and old generations intact.
        private const val RENDERER_REVISION = 5
        internal const val RECENT_CACHE_DIRECTORY = "previews-v11-renderer$RENDERER_REVISION"
        internal const val LIBRARY_CACHE_DIRECTORY = "library-previews-v10-renderer$RENDERER_REVISION"
        internal const val CACHE_MEMORY_ROLES = "roles4-renderer$RENDERER_REVISION"
        internal const val HEIGHT = 192
        internal const val MAX_FILES = 64
        internal const val MAX_BYTES = 8L * 1024 * 1024
        private const val MAX_FILE_BYTES = 256L * 1024
        private const val MAX_LOADS = 64
        private const val REGION_MAGIC = 0x41525033 // ARP3: verified renderer-font provenance.
        private const val MAX_REGION_BYTES = 73 + 16 * RasterRegion.LIMIT
        private const val SHADOW_MAGIC = 0x41525034 // ARP4: digest covers provenance, PNG and shadow weights.
        private const val MAX_METADATA_BYTES = MAX_REGION_BYTES + 8 + LibraryPreviews.WIDTH * LibraryPreviews.HEIGHT
        internal const val PAPER = 0xffF7F8FA.toInt()
        internal val FILE_NAME = PreviewCacheIdentity.FILE_NAME
        internal val CACHE_FILE_NAME = PreviewCacheIdentity.CACHE_FILE_NAME
        internal fun key(hash: String, mime: String?, fontGeneration: String? = null) = PreviewCacheIdentity.key(hash, mime, fontGeneration)
        internal fun contentHash(key: String) = PreviewCacheIdentity.contentHash(key)
        private fun validKey(value: String) = PreviewCacheIdentity.validKey(value)

        internal fun validHash(value: String) = value.length == 64 && value.all { it in 'a'..'f' || it in '0'..'9' }
        private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "alldoc-previews").apply { isDaemon = true } }
    }
}
