package app.smallthingz.alldoc.render

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.CancellationSignal
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.theme.RasterRegion
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.json.JSONObject

/** Instrumentation-only observer of the ordinary worksheet wire protocol. */
internal class WorksheetRasterTraceProcess(
    private val module: RenderProcess.Module,
    private val snapshot: File,
    private val signal: CancellationSignal,
) : Closeable {
    data class Image(val bitmap: Bitmap, val regions: List<RasterRegion>?, val metadata: JSONObject)
    private val readers = Executors.newFixedThreadPool(2) { task ->
        Thread(task, "alldoc-raster-trace-pipe").apply { isDaemon = true }
    }
    private var child: Process? = null
    private var stderr: Future<Int>? = null
    private var slotOwned = false
    private var closed = false
    private var healthy = true
    private var nextId = 1
    val startup: WorkbookWire.Frame
    var exitCode: Int? = null
        private set

    init {
        try {
            require(module.available() && snapshot.isFile && snapshot.canonicalFile == snapshot &&
                snapshot.length() in 1..DocRenderCore.INPUT_LIMIT.toLong())
            require(module.cache.isDirectory && module.cache.canonicalFile == module.cache)
            acquireRenderSlot(RenderProcess.SLOT) { checkCancellation() }
            slotOwned = true
            WorkbookProcess.pauseActive()
            checkCancellation()
            val directory = prepareRenderScratch(module.cache)
            val builder = ProcessBuilder(module.launcher.path, android.os.Process.myPid().toString(),
                module.executable.path, "--sheets", snapshot.path).directory(directory)
            builder.environment()["LC_ALL"] = "C.UTF-8"
            // Same native configuration as the ordinary worker, not a whole-case test cap.
            builder.environment()["RAYON_NUM_THREADS"] = "2"
            val owned = builder.start()
            child = owned
            stderr = readers.submit(Callable {
                val buffer = ByteArray(4096)
                var count = 0
                while (true) {
                    val read = owned.errorStream.read(buffer)
                    if (read < 0) break
                    count += read
                    check(count <= 16_384) { "Worksheet diagnostics exceed limit" }
                }
                count
            })
            startup = receive(0, 1)
            WorkbookWire.workbook(startup.json)
        } catch (failure: Throwable) {
            healthy = false
            try { close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    fun render(viewport: SheetViewport, target: JSONObject? = null): Image {
        check(!closed)
        viewport.checked()
        val request = JSONObject().put("op", "render").put("sheet", viewport.sheet)
            .put("x", viewport.x).put("y", viewport.y).put("scale", viewport.scale)
            .put("width", viewport.width).put("height", viewport.height)
        if (target != null) request.put("diagnostic", JSONObject().put("schemaVersion", 1).put("target", target))
        val frame = exchange(request, 3)
        val value = frame.json
        check(value.getInt("sheet") == viewport.sheet && WorkbookWire.sameCoordinate(value.getDouble("x"), viewport.x) &&
            WorkbookWire.sameCoordinate(value.getDouble("y"), viewport.y) &&
            WorkbookWire.sameCoordinate(value.getDouble("scale"), viewport.scale) &&
            value.getInt("width") == viewport.width && value.getInt("height") == viewport.height)
        if (target == null) check(!value.has("diagnostic")) { "Unrequested diagnostic metadata" }
        else {
            val diagnostic = value.getJSONObject("diagnostic")
            check(diagnostic.getInt("schemaVersion") == 1 && diagnostic.getString("feature") == "raster-diagnostics" &&
                diagnostic.getInt("requestId") == frame.id && diagnostic.getString("scope") == "selected-inputs")
            val actual = diagnostic.getJSONObject("target")
            check(actual.getString("kind") == target.getString("kind") &&
                actual.getDouble("x").toBits() == target.getDouble("x").toBits() &&
                actual.getDouble("y").toBits() == target.getDouble("y").toBits())
            check(diagnostic.getString("status") in setOf("captured", "unsupported", "ineligible-no-match",
                "ineligible-overflow", "ineligible-incomplete"))
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(frame.png, 0, frame.png.size, bounds)
        check(bounds.outWidth == viewport.width && bounds.outHeight == viewport.height)
        checkCancellation()
        val bitmap = BitmapFactory.decodeByteArray(frame.png, 0, frame.png.size)
            ?: throw IOException("Cannot decode worksheet trace raster")
        return try {
            checkCancellation()
            Image(bitmap, WorkbookWire.regions(value), value)
        } catch (failure: Throwable) { bitmap.recycle(); throw failure }
    }

    private fun exchange(request: JSONObject, kind: Int): WorkbookWire.Frame {
        try {
            checkCancellation()
            check(nextId < Int.MAX_VALUE)
            val id = nextId++
            val bytes = request.put("id", id).toString().toByteArray(Charsets.UTF_8)
            check(bytes.size <= 1024)
            requireNotNull(child).outputStream.apply { write(bytes); write('\n'.code); flush() }
            return receive(id, kind)
        } catch (failure: Throwable) { healthy = false; throw failure }
    }

    private fun receive(id: Int, kind: Int): WorkbookWire.Frame {
        val owned = requireNotNull(child)
        val pending = readers.submit(Callable { WorkbookWire.read(owned.inputStream) })
        try {
            while (true) {
                checkCancellation()
                stderr?.takeIf { it.isDone }?.get()
                try {
                    val frame = pending.get(20, TimeUnit.MILLISECONDS)
                    check(frame.id == id)
                    if (frame.kind == 0) throw IOException(frame.json.optString("message", "Worksheet unavailable"))
                    check(frame.kind == kind)
                    return frame
                } catch (_: TimeoutException) { /* Cancellation polling, no whole-case deadline. */ }
            }
        } catch (failure: ExecutionException) {
            val cause = failure.cause
            if (cause is Error) throw cause
            throw IOException("Worksheet trace response unavailable", cause ?: failure)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Worksheet trace cancelled")
        } finally { pending.cancel(true) }
    }

    private fun checkCancellation() {
        signal.throwIfCanceled()
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Worksheet trace cancelled")
    }

    override fun close() {
        if (closed) return
        closed = true
        var interrupted = Thread.interrupted()
        var failure: Throwable? = null
        var stderrReconciled = false
        try {
            child?.let { owned ->
                if (healthy && !signal.isCanceled && !interrupted) {
                    try {
                        val bytes = JSONObject().put("op", "close").put("id", nextId).toString().toByteArray(Charsets.UTF_8)
                        owned.outputStream.apply { write(bytes); write('\n'.code); flush(); close() }
                    } catch (error: Throwable) { failure = error; owned.destroyForcibly() }
                } else owned.destroyForcibly()
                while (true) {
                    if (signal.isCanceled || interrupted) owned.destroyForcibly()
                    // A failed drainer no longer consumes the pipe; retire our child before
                    // waiting for exit so late stderr overflow cannot deadlock shutdown.
                    if (!stderrReconciled && stderr?.isDone == true) {
                        try { stderr?.get(); stderrReconciled = true }
                        catch (_: InterruptedException) { interrupted = true; owned.destroyForcibly() }
                        catch (error: Throwable) {
                            stderrReconciled = true
                            if (failure == null) failure = error else failure?.addSuppressed(error)
                            owned.destroyForcibly()
                        }
                    }
                    try { if (owned.waitFor(20, TimeUnit.MILLISECONDS)) break }
                    catch (_: InterruptedException) { interrupted = true; owned.destroyForcibly() }
                }
                exitCode = owned.exitValue()
                while (!stderrReconciled) {
                    try { stderr?.get(); stderrReconciled = true }
                    catch (_: InterruptedException) { interrupted = true }
                    catch (error: Throwable) {
                        stderrReconciled = true
                        if (failure == null) failure = error else failure?.addSuppressed(error)
                    }
                }
                for (stream in listOf(owned.inputStream, owned.errorStream, owned.outputStream)) {
                    try { stream.close() } catch (error: Throwable) {
                        if (failure == null) failure = error else failure?.addSuppressed(error)
                    }
                }
                if (healthy && !signal.isCanceled && !interrupted && exitCode != 0) {
                    val exitFailure = IOException("Worksheet trace process exited with $exitCode")
                    if (failure == null) failure = exitFailure else failure?.addSuppressed(exitFailure)
                }
            }
        } finally {
            stderr?.cancel(true)
            readers.shutdownNow()
            while (true) {
                try { if (readers.awaitTermination(20, TimeUnit.MILLISECONDS)) break }
                catch (_: InterruptedException) { interrupted = true }
            }
            if (slotOwned) { slotOwned = false; RenderProcess.SLOT.release() }
            if (interrupted) Thread.currentThread().interrupt()
        }
        val cancellation = when {
            signal.isCanceled -> android.os.OperationCanceledException("Worksheet trace cancelled")
            interrupted -> InterruptedIOException("Worksheet trace interrupted")
            else -> null
        }
        if (cancellation != null) {
            if (failure == null) failure = cancellation else failure?.addSuppressed(cancellation)
        }
        failure?.let { throw it }
    }
}
