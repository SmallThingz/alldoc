package app.smallthingz.alldoc.render

import android.os.CancellationSignal
import app.smallthingz.alldoc.engine.OwnedDocumentInput
import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.fonts.DocumentFontSnapshot
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

/** Blocking I/O API. Each child owns fresh lease handles until confirmed exit.
 * A Full token belongs to the exact child and latest successful full exchange. */
internal class RetainedSlideProcess(
    private val module: RenderProcess.Module,
    private val input: OwnedDocumentInput,
    private val fonts: DocumentFontSnapshot?,
    private val stamp: WordReaderStamp,
    private val launch: (ProcessBuilder) -> Process = { it.start() },
) : Closeable {
    init {
        require(module.packaged && stamp.format == OfficeReaderFormat.PPTX && stamp.inputPath == input.file.absolutePath)
        require(stamp.fontGeneration == (fonts?.generation ?: EMPTY_GENERATION))
    }

    class BaseUnavailable : IOException("Retained slide base retired")

    class Full internal constructor(page: DocRenderCore.RenderedPage, val context: DocRenderCore.WordReaderContext,
        internal val id: Int, val stamp: WordReaderStamp) {
        private var encoded: DocRenderCore.RenderedPage? = page
        val page: DocRenderCore.RenderedPage get() = checkNotNull(encoded)
        /** Transfer the bounded encoded result to the decoder before storing this token with UI pixels. */
        fun takePage(): DocRenderCore.RenderedPage = page.also { encoded = null }
    }
    @Volatile private var closed = false
    private val epoch = AtomicLong()

    fun acceptsPublication(candidate: WordReaderStamp): Boolean =
        candidate.format == stamp.format && candidate.owner === stamp.owner && candidate.inputPath == stamp.inputPath &&
            candidate.state.sourceKey == stamp.state.sourceKey && candidate.state.page == stamp.state.page &&
            candidate.state.readOnly == stamp.state.readOnly && candidate.fontGeneration == stamp.fontGeneration &&
            candidate.palette == stamp.palette

    fun full(side: Int, signal: CancellationSignal, deadlineNanos: Long = deadline(),
        publicationStamp: WordReaderStamp = stamp): Full? {
        require(acceptsPublication(publicationStamp)) { "Slide publication changed immutable worker inputs" }
        require(side in 128..DocRenderCore.SIDE_LIMIT)
        return transaction(signal, deadlineNanos) { check ->
            var w = resident
            if (w == null || w.owner !== this || w.exchanges >= MAX_EXCHANGES || w.expired() || w.ownerEpoch != epoch.get() || !w.child.isAlive) {
                evictUnderSlot()
                check()
                WorkbookProcess.pauseWorkbookUnderSlot()
                check()
                w = start()
                resident = w
                val opening = w
                val ready = opening.io(check) { opening.read(0, PpsWire.READY) }
                if (ready.kind == PpsWire.DECLINED) {
                    opening.verifyTerminal(check)
                    evictUnderSlot()
                    check()
                    return@transaction null
                }
                require(ready.integer("slide") == stamp.state.page && ready.fields["generation"] == fonts?.generation)
                w.pages = ready.integer("pages").also { require(it in 1..DocRenderCore.PAGE_LIMIT && stamp.state.page < it) }
                w.width = ready.dimension("width_pt")
                w.height = ready.dimension("height_pt")
            }
            val id = w.exchanges + 1
            val frame = w.exchange("full", PpsWire.FULL, JSONObject().put("side", side), check)
            val expectedVersion = if (side >= 1400) '4' else '2'
            if (frame.raster[19] != expectedVersion.code.toByte()) throw IOException("Invalid full slide receipt")
            val decoded = w.page(frame, id, publicationStamp, null, null)
            val scale = minOf(side.toDouble() / maxOf(w.width, w.height), if (side <= 1400) 2.0 else 4.0)
            fun extent(value: Double) = ceil(value * scale).toInt().coerceIn(1, side)
            require(decoded.page.width == extent(w.width) && decoded.page.height == extent(w.height))
            check()
            Full(decoded.page, decoded.context, id, publicationStamp).also { w.base = java.lang.ref.WeakReference(it) }
        }
    }

    fun detail(base: Full, region: PageRegion, signal: CancellationSignal,
        deadlineNanos: Long = deadline()): DocRenderCore.RenderedPage = transaction(signal, deadlineNanos, expectedBase = base) { check ->
        val w = checkNotNull(resident)
        val args = JSONObject().put("base", base.id).put("left", region.left.toDouble()).put("top", region.top.toDouble())
            .put("right", region.right.toDouble()).put("bottom", region.bottom.toDouble())
            .put("width", region.width).put("height", region.height)
        val frame = w.exchange("detail", PpsWire.DETAIL, args, check)
        w.page(frame, base.id, base.stamp, region, base.context).page
    }

    private fun <T> transaction(signal: CancellationSignal, requestedDeadline: Long, expectedBase: Full? = null, action: (() -> Unit) -> T): T {
        val until = minOf(requestedDeadline, deadline())
        val captured = epoch.get()
        val abandoned = AtomicBoolean()
        fun check() {
            signal.throwIfCanceled()
            if (abandoned.get() || closed || epoch.get() != captured || Thread.currentThread().isInterrupted)
                throw InterruptedIOException("Slide request retired")
            if (System.nanoTime() >= until) throw IOException("Slide worker timed out")
        }

        // The permit moves exactly once, at submission. Only the transaction thread
        // may touch this child/scratch or release the permit after that. The caller
        // can stop waiting even during launch, workbook eviction or a blocked reap.
        val job = FutureTask(Callable {
            try { underSlot(expectedBase, ::check, action) }
            finally { RenderProcess.SLOT.release() }
        })
        try { acquireRenderSlot(RenderProcess.SLOT, ::check) }
        catch (_: InterruptedException) { Thread.currentThread().interrupt(); throw InterruptedIOException("Slide request interrupted") }
        try { transactions.execute(job) }
        catch (failure: Throwable) { RenderProcess.SLOT.release(); throw failure }

        try {
            while (true) {
                check()
                val remaining = until - System.nanoTime()
                if (remaining <= 0) throw IOException("Slide worker timed out")
                try {
                    val result = job.get(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(10)), TimeUnit.NANOSECONDS)
                    check()
                    return result
                } catch (_: TimeoutException) { }
            }
        } catch (failure: ExecutionException) { throw failure.cause ?: failure }
        catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Slide request interrupted")
        } finally {
            // Never cancel the task. It owns the permit even if it has not started.
            abandoned.set(true)
        }
    }

    private fun <T> underSlot(expectedBase: Full?, check: () -> Unit, action: (() -> Unit) -> T): T {
        var engaged = false
        try {
            check()
            val active = resident
            if (expectedBase != null) {
                if (active == null || active.owner !== this || active.base?.get() !== expectedBase ||
                    active.ownerEpoch != epoch.get()) throw BaseUnavailable()
                engaged = true
                active.requireDetailAvailable()
            }
            engaged = true
            resident?.takeIf { it.owner === this }?.disarm()
            val result = action(check)
            check()
            resident?.takeIf { it.owner === this }?.let { w ->
                if (!w.child.isAlive) throw IOException("Slide worker terminated")
                if (w.stderr.isDone) w.stderr.get()
                if (w.exchanges >= MAX_EXCHANGES || w.expired()) evictUnderSlot() else w.arm()
            }
            check()
            return result
        } catch (failure: Throwable) {
            if (engaged && resident?.owner === this) try { evictUnderSlot() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private fun start(): Worker {
        if (!module.available() || input.file.length() !in 1..DocRenderCore.INPUT_LIMIT.toLong()) throw IOException("Slide input unavailable")
        val source = input.retain()
        var lease: DocumentFontSnapshot? = null
        var dir: File? = null
        var child: Process? = null
        var pool: ExecutorService? = null
        try {
            lease = fonts?.retain()
            dir = prepareRenderScratch(module.cache)
            val nonce = UUID.randomUUID().toString().replace("-", "")
            val builder = ProcessBuilder(module.launcher.path, android.os.Process.myPid().toString(), module.executable.path,
                "--pptx-session-v1", source.file.absolutePath, stamp.state.page.toString(),
                Integer.toHexString(stamp.palette.paper), Integer.toHexString(stamp.palette.body), nonce).directory(dir)
            builder.environment()["LC_ALL"] = "C.UTF-8"
            builder.environment()["RAYON_NUM_THREADS"] = "2"
            RenderProcess.bindFontEnvironment(builder, lease)
            pool = Executors.newFixedThreadPool(2) { Thread(it, "alldoc-slide-pipe").apply { isDaemon = true } }
            child = launch(builder)
            return Worker(child, source, lease, dir, nonce, pool)
        } catch (failure: Throwable) {
            try { child?.let { retireRenderChild(it, failure) } }
            finally { try { pool?.shutdownNow(); dir?.deleteRecursively() }
                finally { try { lease?.close() } finally { source.release() } } }
            throw failure
        }
    }

    private inner class Worker(val child: Process, val source: OwnedDocumentInput, val lease: DocumentFontSnapshot?,
        val directory: File, val nonce: String, val pool: ExecutorService) {
        val owner get() = this@RetainedSlideProcess
        var pages = 0
        var width = 0.0
        var height = 0.0
        val ownerEpoch = epoch.get()
        var base: java.lang.ref.WeakReference<Full>? = null
        private var idleUntil = Long.MAX_VALUE
        fun expired() = System.nanoTime() >= idleUntil
        fun requireDetailAvailable() {
            if (expired() || !child.isAlive) throw BaseUnavailable()
        }
        var exchanges = 0
        var idleSequence = 0L
        var idle: ScheduledFuture<*>? = null
        val stderr = pool.submit(Callable {
            val buffer = ByteArray(4096)
            var total = 0
            while (true) {
                val n = child.errorStream.read(buffer)
                if (n < 0) break
                total += n
                if (total > 16384) throw IOException("Slide diagnostics exceed limit")
            }
        })

        fun read(id: Int, kind: Int) = PpsWire.read(child.inputStream, nonce, id, kind, lease != null)

        fun <T> io(check: () -> Unit, block: () -> T): T {
            val job = pool.submit(Callable { block() })
            try {
                while (true) {
                    check()
                    if (stderr.isDone) stderr.get()
                    try { return job.get(20, TimeUnit.MILLISECONDS) } catch (_: TimeoutException) { }
                }
            } catch (e: ExecutionException) {
                if (!child.isAlive && child.exitValue() == 125)
                    throw IOException("Native process memory limit unavailable", e.cause)
                throw e.cause ?: e
            }
            catch (e: InterruptedException) { Thread.currentThread().interrupt(); throw InterruptedIOException("Slide I/O interrupted") }
            finally { job.cancel(true) }
        }

        fun exchange(op: String, kind: Int, args: JSONObject, check: () -> Unit): PpsWire.Frame {
            val id = ++exchanges
            val bytes = (args.put("op", op).put("id", id).put("nonce", nonce).toString() + "\n").toByteArray(Charsets.UTF_8)
            require(bytes.size <= 1024)
            return io(check) {
                check()
                // Last recoverable gate. After the first write, any pipe, frame or
                // process failure is terminal for this exchange.
                if (kind == PpsWire.DETAIL) requireDetailAvailable()
                if (kind == PpsWire.FULL || kind == PpsWire.DETAIL)
                    idleUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                child.outputStream.write(bytes)
                child.outputStream.flush()
                read(id, kind)
            }
        }

        fun page(frame: PpsWire.Frame, baseId: Int, publication: WordReaderStamp, region: PageRegion?,
            context: DocRenderCore.WordReaderContext?): DocRenderCore.WordReaderPage {
            require(frame.integer("slide") == stamp.state.page && frame.integer("base") == baseId)
            val decoded = DocRenderCore.decodeReaderPayload(frame.raster, publication.state, publication.palette,
                publication.owner, publication.fontGeneration, region, context, publication.format)
            require(decoded.context.semanticApplied && decoded.page.pageCount == pages)
            if (!child.isAlive) throw IOException("Slide worker exited before page acceptance")
            lease?.let { decoded.page.fontUsage = NativeDocumentFonts.usage(frame.report, it.generation, stamp.state.page) }
            return decoded
        }

        fun verifyTerminal(check: () -> Unit) = io(check) {
            if (child.inputStream.read() != -1 || child.waitFor() != 0) throw IOException("Slide worker termination mismatch")
            stderr.get()
            Unit
        }

        fun disarm() { idleSequence++; idle?.cancel(false); idle = null }
        fun arm() {
            disarm()
            val sequence = idleSequence
            idle = timer.schedule({ withSlot { if (resident === this && sequence == idleSequence) evictUnderSlot() } },
                (idleUntil - System.nanoTime()).coerceAtLeast(0L), TimeUnit.NANOSECONDS)
        }

        fun retire() {
            disarm()
            base = null
            try { retireRenderChild(child)?.let { throw it } }
            finally {
                try { pool.shutdownNow(); if (!directory.deleteRecursively()) throw IOException("Slide scratch cleanup failed") }
                finally { try { lease?.close() } finally { source.release() } }
            }
        }
    }

    fun pause() {
        val currentEpoch = epoch.incrementAndGet()
        withSlot {
            val w = resident
            if (w?.owner === this && w.ownerEpoch < currentEpoch) evictUnderSlot()
        }
    }

    override fun close() {
        closed = true
        epoch.incrementAndGet()
        withSlot {
            val w = resident
            if (w?.owner === this) {
                try {
                    val until = deadline()
                    val check = { if (System.nanoTime() >= until) throw IOException("Slide close timed out"); Unit }
                    w.exchange("close", PpsWire.CLOSED, JSONObject(), check)
                    w.verifyTerminal(check)
                } finally { evictUnderSlot() }
            }
        }
    }

    companion object {
        const val EMPTY_GENERATION = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        private const val MAX_EXCHANGES = 64
        private val transactions = Executors.newSingleThreadExecutor { task ->
            Thread(task, "alldoc-slide-transaction").apply { isDaemon = true }
        }
        private val timer = ScheduledThreadPoolExecutor(1) { task -> Thread(task, "alldoc-slide-idle").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }
        @Volatile private var resident: Worker? = null
        fun deadline(): Long = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        private fun withSlot(block: () -> Unit) {
            RenderProcess.SLOT.acquireUninterruptibly()
            try { block() } finally { RenderProcess.SLOT.release() }
        }
        /** Returns holding the visual permit and with no resident PPTX. A competitor
         * never owns scratch or a release obligation until this returns normally. */
        fun acquireCompetingSlot(check: () -> Unit) {
            while (true) {
                acquireRenderSlot(RenderProcess.SLOT, check)
                val retirement = try {
                    check()
                    val old = resident ?: return
                    val task = FutureTask(Callable {
                        try { old.retire() } finally { RenderProcess.SLOT.release() }
                    })
                    resident = null
                    try { transactions.execute(task) }
                    catch (failure: Throwable) { resident = old; throw failure }
                    task
                } catch (failure: Throwable) {
                    // Submission did not happen. The existing resident still owns its heap.
                    RenderProcess.SLOT.release()
                    throw failure
                }
                // Only the reaper releases this acquisition. On cancellation or timeout
                // we simply leave. If cleanup finishes, compete fairly again because
                // another caller may already have installed a different resident.
                while (true) {
                    check()
                    try { retirement.get(10, TimeUnit.MILLISECONDS); break }
                    catch (_: TimeoutException) { }
                    catch (failure: ExecutionException) { throw failure.cause ?: failure }
                }
            }
        }

        internal fun evictUnderSlot() {
            val old = resident
            resident = null
            old?.retire()
        }
        fun trim() {
            val target = resident ?: return
            withSlot { if (resident === target) evictUnderSlot() }
        }
    }
}
