package app.smallthingz.alldoc.pdf

import app.smallthingz.alldoc.engine.validPdfPaperRoughness
import app.smallthingz.alldoc.engine.OwnedDocumentInput

import android.content.Context
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.ErrnoException
import app.smallthingz.alldoc.BuildConfig
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

// The debug QA projection carries the matching diagnostic PDF worker.
internal val PDF_COLD_PHASE_TRACE = BuildConfig.DEBUG

internal inline fun <T> tracePdfColdPhase(stage: PdfColdStage, enabled: Boolean = PDF_COLD_PHASE_TRACE, block: () -> T): T {
    if (!enabled) return block()
    val probe = PdfColdPhaseProbe.active()
    val tracing = android.os.Build.VERSION.SDK_INT >= 29 && android.os.Trace.isEnabled()
    if (probe == null && !tracing) return block()
    if (tracing) android.os.Trace.beginSection(stage.traceName)
    try {
        val start = if (probe != null) System.nanoTime() else 0L
        var returned = false
        try {
            val result = block()
            returned = true
            return result
        } finally { if (probe != null) probe.record(stage, System.nanoTime() - start, returned) }
    } finally { if (tracing) android.os.Trace.endSection() }
}

class PdfTextUnavailableException : IOException("PDF text extraction is unavailable. Image pages remain available.")

/** Read PDF contents and notes, or text on older Android, in a disposable, memory-limited native child. */
internal object NativePdfExports {
    private data class Module(val executable: File, val launcher: File, val cache: File)
    @Volatile private var module: Module? = null
    private val slot = Semaphore(1, true)
    private const val MAX_INPUT = 128L * 1024 * 1024
    private const val MAX_OUTPUT = 16L * 1024 * 1024

    @Synchronized fun configure(context: Context) {
        if (module != null) return
        val app = context.applicationContext
        val libs = File(app.applicationInfo.nativeLibraryDir)
        val cache = File(app.cacheDir, "pdf-exports-${android.os.Process.myPid()}")
        app.cacheDir.listFiles()?.filter { it.name.matches(Regex("pdf-exports-[0-9]+")) }?.forEach {
            if (it == cache || !File("/proc/${it.name.substringAfterLast('-')}").exists()) it.deleteRecursively()
        }
        if (!cache.isDirectory && !cache.mkdirs()) throw IOException("Cannot prepare private PDF storage")
        module = Module(File(libs, "liballpdf.so"), File(libs, "liballrun.so"), cache)
    }

    fun available(): Boolean = module?.let { it.executable.canExecute() && it.launcher.canExecute() } == true

    fun json(fd: ParcelFileDescriptor, signal: CancellationSignal, snapshot: File? = null): String = run(fd, signal, snapshot = snapshot)

    fun outline(fd: ParcelFileDescriptor, password: String?, signal: CancellationSignal, snapshot: File? = null): String = run(fd, signal, password, "outline", snapshot)

    fun notes(fd: ParcelFileDescriptor, password: String?, signal: CancellationSignal, snapshot: File? = null): String = run(fd, signal, password, "notes", snapshot)

    private fun run(fd: ParcelFileDescriptor, signal: CancellationSignal, password: String? = null, mode: String? = null, snapshot: File? = null): String {
        return run(fd, signal, password, mode, snapshot, emptyList()) { receipt, _ -> receipt }
    }

    internal enum class ReaderStatus { APPLIED, PROVEN_SOURCE_COLOR, UNCLASSIFIED }
    internal sealed class ReaderPageResult {
        class Applied(val descriptor: ParcelFileDescriptor) : ReaderPageResult()
        object ProvenImmutableSourceReject : ReaderPageResult()
        object UnclassifiedFallback : ReaderPageResult()
    }

    internal fun parseReaderStatus(receipt: String, index: Int, paper: String, ink: String, roughness: Int = 0): ReaderStatus {
        require(validPdfPaperRoughness(roughness))
        val textured = roughness != 0
        val version = if (textured) "3" else "2"
        val seen = mutableSetOf<String>()
        var applied = false
        var sourceColor = false
        android.util.JsonReader(receipt.reader()).use { json ->
            json.beginObject()
            while (json.hasNext()) {
                val key = json.nextName()
                require(seen.add(key))
                when (key) {
                    "version" -> require(json.peek() == android.util.JsonToken.NUMBER && json.nextString() == version)
                    "roughness" -> require(textured && json.peek() == android.util.JsonToken.NUMBER &&
                        json.nextString() == roughness.toString())
                    "page" -> require(json.peek() == android.util.JsonToken.NUMBER && json.nextString() == index.toString())
                    "format", "paper", "ink" -> {
                        require(json.peek() == android.util.JsonToken.STRING)
                        val expected = when (key) { "format" -> "pdf-reader-page"; "paper" -> paper; else -> ink }
                        require(json.nextString() == expected)
                    }
                    "applied" -> {
                        require(json.peek() == android.util.JsonToken.BOOLEAN)
                        applied = json.nextBoolean()
                    }
                    "immutableSourceReason" -> {
                        if (json.peek() == android.util.JsonToken.NULL) json.nextNull()
                        else {
                            require(json.peek() == android.util.JsonToken.STRING && json.nextString() == "source-color")
                            sourceColor = true
                        }
                    }
                    else -> throw IOException("Unknown reader page receipt field")
                }
            }
            json.endObject()
            require(seen.size == (if (textured) 8 else 7) && json.peek() == android.util.JsonToken.END_DOCUMENT)
        }
        require(!applied || !sourceColor)
        return when { applied -> ReaderStatus.APPLIED; sourceColor -> ReaderStatus.PROVEN_SOURCE_COLOR; else -> ReaderStatus.UNCLASSIFIED }
    }

    fun readerPage(fd: ParcelFileDescriptor, snapshot: File?, index: Int, paper: String, ink: String,
        signal: CancellationSignal, roughness: Int = 0): ReaderPageResult =
        readerPageInput(fd, snapshot, index, paper, ink, signal, roughness, null) {}

    // Only the retained app-owned input bridge uses this route. The path is
    // never accepted from an Intent, picker metadata or a caller assertion.
    internal fun readerOwnedPage(fd: ParcelFileDescriptor, owner: OwnedDocumentInput, index: Int,
        paper: String, ink: String, signal: CancellationSignal, roughness: Int,
        cleanup: OwnedPdfExportCleanup, checkCurrent: () -> Unit): ReaderPageResult = try {
        val result = readerPageInput(fd, owner.file, index, paper, ink, signal, roughness, cleanup, checkCurrent)
        cleanup.handoffCandidate()
        result
    } catch (failure: Throwable) {
        try { cleanup.closeCandidate() } catch (closeFailure: Throwable) {
            if (closeFailure !== failure) failure.addSuppressed(closeFailure)
        }
        if (failure is OwnedInputUnavailable && !cleanup.pending) ReaderPageResult.UnclassifiedFallback
        else throw failure
    }

    private fun readerPageInput(fd: ParcelFileDescriptor, snapshot: File?, index: Int,
        paper: String, ink: String, signal: CancellationSignal, roughness: Int,
        owned: OwnedPdfExportCleanup?, checkCurrent: () -> Unit): ReaderPageResult {
        require(validPdfPaperRoughness(roughness))
        val mode = if (roughness == 0) "reader-page-v2" else "reader-page-v3"
        val arguments = listOf(index.toString(), paper, ink).let {
            if (roughness == 0) it else it + roughness.toString()
        }
        return run(fd, signal, null, mode, snapshot, arguments, index, owned, checkCurrent) { receipt, directory ->
            val status = parseReaderStatus(receipt, index, paper, ink, roughness)
            val sibling = File(directory, "reader-page.pdf")
            if (status == ReaderStatus.APPLIED) {
                require(Files.isRegularFile(sibling.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                require(sibling.length() in 1..MAX_OUTPUT)
                val descriptor = ParcelFileDescriptor.open(sibling, ParcelFileDescriptor.MODE_READ_ONLY)
                owned?.ownCandidate(descriptor)
                if (owned != null) return@run ReaderPageResult.Applied(descriptor)
                try { ReaderPageResult.Applied(descriptor) }
                catch (failure: Throwable) {
                    try { descriptor.close() }
                    catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
                    throw failure
                }
            } else {
                require(!Files.exists(sibling.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                if (status == ReaderStatus.PROVEN_SOURCE_COLOR) ReaderPageResult.ProvenImmutableSourceReject
                else ReaderPageResult.UnclassifiedFallback
            }
        }
    }

    private fun <T> run(fd: ParcelFileDescriptor, signal: CancellationSignal, password: String?, mode: String?,
        snapshot: File?, arguments: List<String>, readerPage: Int? = null,
        owned: OwnedPdfExportCleanup? = null, checkCurrent: () -> Unit = {}, consume: (String, File) -> T): T {
        val config = module?.takeIf { available() } ?: throw PdfTextUnavailableException()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        fun check() {
            checkCurrent()
            signal.throwIfCanceled()
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("PDF text export cancelled")
            if (System.nanoTime() >= deadline) throw IOException("PDF text export exceeded its time limit")
        }
        val traceCold = PDF_COLD_PHASE_TRACE && readerPage != null
        val probe = if (traceCold) PdfColdPhaseProbe.active() else null
        val readPhases = probe != null
        var acquired = false
        var directory: File? = null
        var child: Process? = null
        var failure: Throwable? = null
        val workers = Executors.newFixedThreadPool(3) { task -> Thread(task, "alldoc-pdf-worker").apply { isDaemon = true } }
        owned?.ownDrains(workers)
        try {
            tracePdfColdPhase(PdfColdStage.SLOT, traceCold) {
                fun tryAcquire(): Boolean =
                    if (owned == null) slot.tryAcquire().also { acquired = it } else owned.tryAcquireSlot(slot)
                while (!tryAcquire()) { check(); Thread.sleep(10) }
            }
            check()
            if (!config.cache.isDirectory && !config.cache.mkdirs()) throw IOException("Cannot prepare private PDF storage")
            directory = if (owned == null) Files.createTempDirectory(config.cache.toPath(), "pdf-export-").toFile()
                else owned.createDirectory(config.cache.toPath())
            val input = File(directory, "input.pdf")
            val output = File(directory, "result.json")
            val readerOutput = if (readerPage != null) File(directory, "reader-page.pdf") else null
            val limit = if (readerOutput != null) 1024L else MAX_OUTPUT
            tracePdfColdPhase(PdfColdStage.PREPARE_INPUT, traceCold) {
                prepareInput(fd, input, snapshot, ownedOnly = owned != null, cleanupByRequest = owned != null, check = ::check)
            }
            check()
            val command = mutableListOf(config.launcher.absolutePath, android.os.Process.myPid().toString(), config.executable.absolutePath,
                input.absolutePath, output.absolutePath)
            if (mode != null) command += mode
            command.addAll(arguments)
            val secret = if (mode != null) password.orEmpty().toByteArray(Charsets.UTF_8) else ByteArray(0)
            try {
                if (secret.size > 4096) throw IOException("PDF password exceeds the contents limit")
                child = tracePdfColdPhase(PdfColdStage.START_PROCESS, traceCold) {
                    ProcessBuilder(command).directory(directory).start().also { owned?.ownChild(it) }
                }
                child.outputStream.use { it.write(secret) }
            } finally { secret.fill(0) }
            val process = checkNotNull(child)
            val stdout = workers.submit(Callable {
                if (readPhases) readPhaseLine(process.inputStream)
                else { drain(process.inputStream); null }
            })
            val stderr = workers.submit(Callable { drain(process.errorStream) })
            val exitCode = tracePdfColdPhase(PdfColdStage.WAIT_FOR_CHILD, traceCold) {
                // Pipe EOF can precede process exit. A separate waiter leaves both drains runnable.
                // Only an explicit caller probe instruments the waiter. Successful Future.get
                // publishes both task timestamps before the caller reads them.
                val ticks = if (probe != null) LongArray(2) else null
                val submit = if (ticks != null) System.nanoTime() else 0L
                val exit = if (ticks == null) workers.submit(Callable { process.waitFor() })
                else workers.submit(Callable {
                    ticks[0] = System.nanoTime()
                    val status = process.waitFor()
                    ticks[1] = System.nanoTime()
                    status
                })
                val acceptedStatus = awaitPdfChildExit(exit, stdout, stderr, ::check) {
                    if (output.length() > limit || (readerOutput?.length() ?: 0L) > MAX_OUTPUT) throw IOException("PDF text export exceeds its output limit")
                }
                if (ticks != null) probe?.recordWait(submit, ticks[0], ticks[1], System.nanoTime())
                acceptedStatus
            }
            val phases = stdout.get(1, TimeUnit.SECONDS)
            stderr.get(1, TimeUnit.SECONDS)
            if (exitCode == 125) throw IOException("PDF native memory limit unavailable")
            if (exitCode != 0) throw IOException(when (mode) { "outline" -> "PDF contents could not be read."; "notes" -> "PDF notes could not be read."; else -> "PDF text extraction failed safely" })
            val length = output.length()
            if (length !in 2..limit) throw IOException("PDF text export is empty or exceeds its output limit")
            val bytes = output.inputStream().use { stream ->
                val result = ByteArray(length.toInt())
                var at = 0
                while (at < result.size) {
                    check()
                    val n = stream.read(result, at, minOf(64 * 1024, result.size - at))
                    if (n < 0) throw IOException("PDF text export is incomplete")
                    at += n
                }
                result
            }
            check()
            val result = tracePdfColdPhase(PdfColdStage.ADMIT_RECEIPT, traceCold) {
                consume(bytes.toString(Charsets.UTF_8), directory)
            }
            if (readerPage != null) probe?.recordNative(readerPage, phases)
            return result
        } catch (error: Throwable) {
            val reported = if (error is InterruptedException) {
                Thread.currentThread().interrupt()
                java.io.InterruptedIOException("PDF text export cancelled")
            } else error
            failure = reported
            throw reported
        } finally {
            if (owned == null) {
                child?.let(::stopPdfChild)
                workers.shutdownNow()
                directory?.listFiles()?.forEach { it.delete() }
                directory?.delete()
                if (acquired) slot.release()
            } else {
                val failures = PdfCleanupFailures(failure)
                failures.attempt { owned.finishProducer() }
                failures.throwIfFailed()
            }
        }
    }

    private class OwnedInputUnavailable : IOException("Owned PDF input could not be linked unchanged")

    /** Only engine-owned immutable snapshots may be linked; external descriptors are copied. */
    internal fun prepareInput(fd: ParcelFileDescriptor, input: File, snapshot: File?,
        ownedOnly: Boolean = false, check: () -> Unit) =
        prepareInput(fd, input, snapshot, ownedOnly, cleanupByRequest = false, check = check)

    private fun prepareInput(fd: ParcelFileDescriptor, input: File, snapshot: File?,
        ownedOnly: Boolean, cleanupByRequest: Boolean, check: () -> Unit) {
        try {
            check()
            val source = Os.fstat(fd.fileDescriptor)
            if (source.st_size > MAX_INPUT) throw IOException("PDF exceeds the 128 MiB text export limit")
            if (snapshot != null) {
                try {
                    Os.link(snapshot.absolutePath, input.absolutePath)
                    val linked = Os.stat(input.absolutePath)
                    if (linked.st_dev == source.st_dev && linked.st_ino == source.st_ino) {
                        check()
                        return
                    }
                } catch (_: ErrnoException) { }
                catch (_: SecurityException) { }
                if (cleanupByRequest) throw OwnedInputUnavailable()
                if (input.exists() && !input.delete()) throw IOException("Cannot prepare PDF input")
            }
            if (ownedOnly) throw OwnedInputUnavailable()
            input.outputStream().use { destination ->
                val buffer = ByteArray(64 * 1024)
                var offset = 0L
                while (true) {
                    check()
                    val count = Os.pread(fd.fileDescriptor, buffer, 0, buffer.size, offset)
                    if (count <= 0) break
                    offset += count
                    if (offset > MAX_INPUT) throw IOException("PDF exceeds the 128 MiB text export limit")
                    destination.write(buffer, 0, count)
                }
            }
            check()
        } catch (failure: Throwable) {
            if (!cleanupByRequest) input.delete()
            throw failure
        }
    }

    private fun readPhaseLine(input: InputStream): String? {
        val captured = ByteArray(PdfColdPhaseProbe.MAX_RECORD_CHARS)
        val buffer = ByteArray(4096)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            val next = total + count
            if (next > 16384) throw IOException("PDF diagnostics exceed limit")
            if (next <= captured.size) buffer.copyInto(captured, total, 0, count)
            total = next
        }
        if (total !in 1..captured.size) return null
        return String(captured, 0, total, Charsets.US_ASCII).removeSuffix("\n")
    }

    private fun drain(input: InputStream) {
        val buffer = ByteArray(4096)
        var total = 0
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return
            total += n
            if (total > 16384) throw IOException("PDF diagnostics exceed limit")
        }
    }
}
