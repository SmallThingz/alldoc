package app.smallthingz.alldoc.api

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.InputStream
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Bind once and reuse the connection. Open the source with your own URI permission. */
class AllDocClient private constructor(
    private val context: Context,
    private val executor: Executor,
    private val connected: (AllDocClient) -> Unit,
    private val disconnected: () -> Unit
) : Closeable {
    @Volatile private var service: IAllDocService? = null
    private var bound = false
    private var binding = false
    @Volatile private var closed = false
    @Volatile private var terminal = false
    @Volatile private var generation = 0L
    private val openingInputs = LinkedHashSet<OpeningInput>()
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val connectedGeneration = synchronized(this@AllDocClient) {
                if (closed || terminal || (!bound && !binding)) return
                service = IAllDocService.Stub.asInterface(binder)
                ++generation
            }
            executor.execute {
                if (!closed && !terminal && generation == connectedGeneration) connected(this@AllDocClient)
            }
        }
        override fun onServiceDisconnected(name: ComponentName) = notifyDisconnected(false)
        override fun onBindingDied(name: ComponentName) = notifyDisconnected(true)
        override fun onNullBinding(name: ComponentName) = notifyDisconnected(true)
    }

    private fun notifyDisconnected(isTerminal: Boolean) {
        val (disconnectedGeneration, inputs) = synchronized(this) {
            if (closed || terminal || (!bound && !binding)) return
            service = null
            if (isTerminal) terminal = true
            ++generation to openingInputs.toList()
        }
        retireInputs(inputs)
        // The owner unbinds on its RPC lane. A platform callback must never wait for cleanup.
        executor.execute { if (!closed && generation == disconnectedGeneration) disconnected() }
    }

    private fun retireInputs(inputs: List<OpeningInput>) {
        if (inputs.isNotEmpty()) inputRelease.execute {
            // This snapshot belongs to the retired connection, even if a new one is now live.
            inputs.forEach { runCatching { it.close() } }
        }
    }

    /** Static input hints and output bounds; call on a worker, then inspect ready metadata after open. */
    fun capabilities(checkRequest: () -> Unit = {}): Bundle {
        val (remote, requestGeneration) = synchronized(this) {
            check(!closed) { "AllDoc is closed" }
            checkNotNull(service) { "AllDoc is not connected" } to generation
        }
        fun checkCurrent() {
            checkRequest()
            check(!closed && generation == requestGeneration && service === remote) { "AllDoc connection changed" }
        }
        checkCurrent()
        check(remote.version() == VERSION) { "This AllDoc version is incompatible" }
        checkCurrent()
        val result = remote.capabilities()
        checkCurrent()
        validateCapabilities(result)
        return result
    }

    /** Consumes input even on failure; retains it until opening finishes or is cancelled.
     * Callbacks carry their owner and may run before open returns. */
    fun open(input: ParcelFileDescriptor, name: String, mime: String = "",
             password: String = "", checkOpen: () -> Unit = {}, onState: (Document, Bundle) -> Unit): Document =
        open(input, name, mime, password, false, checkOpen, onState)

    /** Workbook previews keep their worksheet grid without resolving print pages. */
    fun openForPreview(input: ParcelFileDescriptor, name: String, mime: String = "",
                       password: String = "", checkOpen: () -> Unit = {}, onState: (Document, Bundle) -> Unit): Document =
        open(input, name, mime, password, true, checkOpen, onState)

    private fun open(input: ParcelFileDescriptor, name: String, mime: String, password: String,
                     preview: Boolean, checkOpen: () -> Unit, onState: (Document, Bundle) -> Unit): Document {
        val active = AtomicBoolean(true)
        val publication = Any()
        var document: Document? = null
        var pending: Bundle? = null
        val inputOwner = OpeningInput(input) { owner ->
            synchronized(this) { openingInputs.remove(owner) }
        }
        var remote: IAllDocSession? = null
        try {
            val (bound, requestGeneration) = synchronized(this) {
                check(!closed) { "AllDoc is closed" }
                val current = checkNotNull(service) { "AllDoc is not connected" }
                openingInputs.add(inputOwner)
                current to generation
            }
            fun checkCurrent() {
                checkOpen()
                check(!closed && generation == requestGeneration && service === bound) { "AllDoc connection changed" }
            }
            fun dispatch(owner: Document, status: Bundle) {
                executor.execute {
                    if (active.get() && !closed && generation == requestGeneration && service === bound)
                        onState(owner, status)
                }
            }
            val callback = object : IAllDocCallback.Stub() {
                override fun onState(status: Bundle) {
                    // Binder copied the descriptor, including its reliable-close channel. Closing
                    // our copy before the service finishes can make its EOF look like provider death.
                    val state = if (status.getString("state") in setOf("ready", "error", "closed") &&
                        runCatching { inputOwner.close() }.isFailure) Bundle().apply {
                        putInt("version", VERSION); putString("state", "error")
                        putString("error", "The document source could not be closed")
                    } else status
                    if (!active.get()) return
                    val owner = synchronized(publication) {
                        document ?: run { pending = Bundle(state); return }
                    }
                    dispatch(owner, state)
                }
            }
            checkCurrent()
            check(bound.version() == VERSION) { "This AllDoc version is incompatible" }
            checkCurrent()
            remote = if (preview) bound.openForPreview(input, name, mime, password, callback)
                else bound.open(input, name, mime, password, callback)
            checkCurrent()
            val opened = Document(remote, callback, active, inputOwner)
            val status = synchronized(publication) {
                document = opened
                pending.also { pending = null }
            }
            status?.let { dispatch(opened, it) }
            return opened
        } catch (error: Throwable) {
            active.set(false)
            runCatching { inputOwner.close() }.exceptionOrNull()?.let { if (it !== error) error.addSuppressed(it) }
            runCatching { remote?.close() }.exceptionOrNull()?.let { if (it !== error) error.addSuppressed(it) }
            throw error
        }
    }

    /** Close on the owner's RPC lane; neither platform callbacks nor ownership monitors unbind. */
    override fun close() {
        val (unbind, inputs) = synchronized(this) {
            if (closed) return
            closed = true
            terminal = true
            service = null
            ++generation
            // An in-flight bind owns its registration until bindService returns.
            val registered = bound
            bound = false
            registered to openingInputs.toList()
        }
        var failure: Throwable? = null
        for (input in inputs) try { input.close() } catch (error: Throwable) {
            if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
        }
        if (unbind) try { context.unbindService(connection) } catch (error: Throwable) {
            failure?.let { if (it !== error) error.addSuppressed(it) }
            throw error
        }
        failure?.let { throw it }
    }

    private class OpeningInput(
        private var descriptor: ParcelFileDescriptor?,
        private val released: (OpeningInput) -> Unit
    ) : Closeable {
        private var failure: Throwable? = null
        @Synchronized override fun close() {
            val source = descriptor
            descriptor = null
            if (source != null) try { source.close() } catch (error: Throwable) {
                failure = error
            } finally { released(this) }
            // Keep a failed close observable when the Document owner later releases its lease.
            failure?.let { throw it }
        }
    }

    class Document internal constructor(
        private val remote: IAllDocSession,
        @Suppress("unused") private val callback: IAllDocCallback,
        private val active: AtomicBoolean,
        private val input: Closeable
    ) : Closeable {
        private val ids = AtomicLong()
        fun status(): Bundle = remote.status()
        /** Wait for ready first. Read the returned stream on a worker; close it promptly. */
        fun read(format: String, page: Int = 0, width: Int = 1200,
                 theme: String = "original", imageTreatment: String = "auto"): Result {
            check(active.get()) { "Document is closed" }
            val id = ids.incrementAndGet()
            return Result(remote, id, remote.read(id, format, page, width, theme, imageTreatment))
        }
        /** Sheet IDs come from ready metadata; x/y are logical pixels, not row/column indices. */
        fun readSheet(sheet: Int, x: Double = 0.0, y: Double = 0.0, scale: Double = 1.0,
                      width: Int = 1200, height: Int = 800, theme: String = "original",
                      imageTreatment: String = "auto"): Result {
            check(active.get()) { "Document is closed" }
            val id = ids.incrementAndGet()
            return Result(remote, id, remote.readSheet(id, sheet, x, y, scale, width, height, theme, imageTreatment))
        }
        /** Direct PNG detail in normalized, unrotated PAGE coordinates. Requires ready supportsPageRegions.
         * The chosen rectangle maps exactly to width/height; preserve its page aspect in the caller.
         * Each dimension is 1..2048 and the output is at most 2,000,000 pixels. */
        fun readPageRegion(page: Int, left: Float, top: Float, right: Float, bottom: Float,
                           width: Int, height: Int, theme: String = "original",
                           imageTreatment: String = "auto"): Result {
            check(active.get()) { "Document is closed" }
            val id = ids.incrementAndGet()
            return Result(remote, id, remote.readPageRegion(id, page, left, top, right, bottom,
                width, height, theme, imageTreatment))
        }
        override fun close() {
            if (!active.getAndSet(false)) return
            // A stalled service must not keep the caller's provider descriptor alive.
            var inputFailure: Throwable? = null
            try { input.close() } catch (error: Throwable) { inputFailure = error }
            try { remote.close() } catch (error: Throwable) {
                inputFailure?.let { if (it !== error) error.addSuppressed(it) }
                throw error
            }
            inputFailure?.let { throw it }
        }
    }

    class Result internal constructor(
        private val session: IAllDocSession,
        private val id: Long,
        val descriptor: ParcelFileDescriptor
    ) : Closeable {
        private val closed = AtomicBoolean()
        /** One reader only. Reliable-pipe errors surface as IOException at EOF. */
        fun inputStream(): InputStream = ParcelFileDescriptor.AutoCloseInputStream(descriptor)
        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            var failure: Throwable? = null
            try { descriptor.close() } catch (error: Throwable) { failure = error }
            try { session.cancel(id) } catch (error: Throwable) {
                failure?.addSuppressed(error) ?: run { failure = error }
            }
            failure?.let { throw it }
        }
    }

    companion object {
        // One shared worker for local descriptor retirement; no per-client thread or remote RPC.
        private val inputRelease by lazy {
            Executors.newSingleThreadExecutor { task ->
                Thread(task, "AllDoc-input-release").apply { isDaemon = true }
            }
        }
        const val PACKAGE = "app.smallthingz.alldoc"
        const val SERVICE = "app.smallthingz.alldoc.ipc.DocumentService"
        const val VERSION = 4
        const val CAPABILITIES_SCHEMA_VERSION = 4
        /** Historical schema 3 ACTION_VIEW extra for the whole-file plain-text reader. */
        const val EXTRA_RAW_TEXT = "app.smallthingz.alldoc.extra.RAW_TEXT"
        private fun validateCapabilities(value: Bundle) {
            fun valid(condition: Boolean) = check(condition) { "Invalid AllDoc capabilities" }
            fun strings(bundle: Bundle, key: String, limit: Int, length: Int): List<String> {
                val values = bundle.getStringArrayList(key)
                valid(values != null && values.size <= limit)
                return checkNotNull(values).also { list ->
                    valid(list.all { it.isNotEmpty() && it.length <= length } && list.distinct().size == list.size)
                }
            }
            valid(!value.hasFileDescriptors() && value.keySet() == setOf(
                "protocolVersion", "schemaVersion", "inputIdentification", "formats", "worksheetExtensions", "limits", "plainTextReader"))
            val schema = value.getInt("schemaVersion")
            valid(value.getInt("protocolVersion") == VERSION &&
                (schema == 3 || schema == CAPABILITIES_SCHEMA_VERSION) &&
                value.getString("inputIdentification") == "content_verified")
            if (schema == 3) {
                val plainText = checkNotNull(value.getBundle("plainTextReader")) { "Invalid AllDoc capabilities" }
                valid(plainText.keySet() == setOf("version", "viewExtra", "completeRead", "completeFind", "searchMode", "encodings"))
                valid(plainText.getInt("version") == 1 && plainText.getString("viewExtra") == EXTRA_RAW_TEXT &&
                    plainText.getBoolean("completeRead") && plainText.getBoolean("completeFind") &&
                    plainText.getString("searchMode") == "literal")
                valid(strings(plainText, "encodings", 5, 16).toSet() ==
                    setOf("UTF-8", "UTF-16LE", "UTF-16BE", "UTF-32LE", "UTF-32BE"))
            } else {
                // A missing or mistyped Boolean takes the rejecting default.
                valid(!value.getBoolean("plainTextReader", true))
            }
            val formats = value.getParcelableArrayList<Bundle>("formats")
            valid(formats != null && formats.size in 1..16)
            val ids = HashSet<String>()
            val extensions = HashSet<String>()
            val mimes = HashSet<String>()
            for (format in checkNotNull(formats)) {
                valid(format.keySet() == setOf("id", "extensions", "mimeTypes", "outputs", "contentScope"))
                val id = format.getString("id")
                valid(id != null && id.length in 1..32 && id.all { it in 'a'..'z' || it == '_' } && ids.add(id))
                val suffixes = strings(format, "extensions", 16, 16)
                valid(suffixes.isNotEmpty() && suffixes.all { suffix ->
                    suffix.all { it in 'a'..'z' || it in '0'..'9' } && extensions.add(suffix)
                })
                valid(strings(format, "mimeTypes", 16, 128).all { mime ->
                    mime.count { it == '/' } == 1 && !mime.startsWith('/') && !mime.endsWith('/') &&
                        mime.all { it in 'a'..'z' || it in '0'..'9' || it in "/.+-" } && mimes.add(mime)
                })
                val outputs = strings(format, "outputs", 3, 16)
                valid(outputs.isNotEmpty() && outputs.all { it in setOf("text", "json", "pagePng") })
                valid(format.getString("contentScope") in setOf("document", "embeddedPreview"))
            }
            valid(extensions.size <= 64 && mimes.size <= 128)
            if (schema == CAPABILITIES_SCHEMA_VERSION) {
                valid("plain_text" !in ids && "txt" !in extensions && "log" !in extensions && "text/plain" !in mimes)
            }
            valid(strings(value, "worksheetExtensions", 16, 16).all { it in extensions })
            val limits = checkNotNull(value.getBundle("limits")) { "Invalid AllDoc capabilities" }
            valid(limits.keySet() == setOf("sessionsTotal", "sessionsPerUid", "requestsPerSession", "outputBytes",
                "cancelAfterMillis", "snapshotBytes", "pdfSnapshotBytes", "textPrefixBytes", "imageMinDimension",
                "imageMaxDimension", "sheetMinScale", "sheetMaxScale", "pageRegionMinDimension",
                "pageRegionMaxDimension", "pageRegionMaxPixels"))
            valid(limits.getInt("sessionsTotal") in 1..64 && limits.getInt("sessionsPerUid") in 1..limits.getInt("sessionsTotal") &&
                limits.getInt("requestsPerSession") in 1..64)
            for (key in listOf("outputBytes", "snapshotBytes", "pdfSnapshotBytes", "textPrefixBytes"))
                valid(limits.getLong(key) in 1..(1024L * 1024 * 1024))
            valid(limits.getLong("cancelAfterMillis") in 1..3_600_000L &&
                limits.getInt("imageMinDimension") in 1..limits.getInt("imageMaxDimension") &&
                limits.getInt("imageMaxDimension") <= 8192)
            valid(limits.getInt("pageRegionMinDimension") in 1..limits.getInt("pageRegionMaxDimension") &&
                limits.getInt("pageRegionMaxDimension") <= 2048 &&
                limits.getLong("pageRegionMaxPixels") in 1..2_000_000L)
            val minimum = limits.getDouble("sheetMinScale")
            val maximum = limits.getDouble("sheetMaxScale")
            valid(minimum.isFinite() && maximum.isFinite() && minimum > 0 && maximum >= minimum && maximum <= 256)
        }
        fun connect(context: Context, executor: Executor = context.mainExecutor,
                    onDisconnected: () -> Unit = {}, onConnected: (AllDocClient) -> Unit): AllDocClient {
            val client = AllDocClient(context.applicationContext, executor, onConnected, onDisconnected)
            synchronized(client) { client.binding = true }
            val accepted = try {
                client.context.bindService(
                    Intent().setComponent(ComponentName(PACKAGE, SERVICE)), client.connection, Context.BIND_AUTO_CREATE
                )
            } catch (failure: Exception) {
                val inputs = synchronized(client) {
                    client.binding = false
                    client.closed = true
                    client.terminal = true
                    client.service = null
                    ++client.generation
                    client.openingInputs.toList()
                }
                client.retireInputs(inputs)
                try { client.context.unbindService(client.connection) }
                catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
                throw failure
            }
            val (usable, inputs) = synchronized(client) {
                client.binding = false
                if (accepted && !client.closed && !client.terminal) {
                    client.bound = true
                    true to emptyList()
                } else {
                    client.closed = true
                    client.terminal = true
                    client.service = null
                    ++client.generation
                    false to client.openingInputs.toList()
                }
            }
            client.retireInputs(inputs)
            // Android retains a registration for a failed bind too. Retire it outside the monitor.
            if (!usable) client.context.unbindService(client.connection)
            check(usable) { "AllDoc is not installed or its service is unavailable" }
            return client
        }
    }
}
