package app.smallthingz.alldoc.engine

import android.os.CancellationSignal
import android.os.Looper
import android.os.SystemClock
import app.smallthingz.alldoc.render.RenderProcess
import app.smallthingz.alldoc.render.WorkbookProcess
import app.smallthingz.alldoc.render.RetainedSlideProcess
import app.smallthingz.alldoc.render.prepareRenderScratch
import app.smallthingz.alldoc.render.retireRenderChild
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONException
import org.json.JSONObject

/** One offline worker. Its binary must enforce the selected sanitized-SVG policy.
 * The facade owns admission, backend identity selection, cache publication and rasterization. */
internal class NativeDiagramProcess(
    private val module: RenderProcess.Module,
    override val identity: DiagramBackendIdentity,
    private val startRetirement: (Runnable) -> Unit = { work ->
        Thread(work, "alldoc-diagram-retire").apply { isDaemon = true }.start()
    },
    private val whiteRasterBackground: Boolean = false,
) : DiagramLayoutBackend {
    override fun layout(request: DiagramLayoutRequest, signal: CancellationSignal): DiagramLayoutResult {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Diagram layout must run on a worker." }
        fun checkActive() {
            signal.throwIfCanceled()
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Diagram rendering cancelled.")
            if (SystemClock.uptimeMillis() >= request.deadlineUptimeMillis)
                throw IOException("This diagram took too long to render.")
        }
        checkActive()
        val mode = when (request.engine) {
            "math" -> "--math"
            "dot" -> "--dot"
            // The ordinary binding always supplies a plan. The baseline entry is only a lower-level evaluation route.
            "mermaid" -> if (request.fontPlan != null) "--mermaid-with-font-plan" else "--mermaid"
            else -> throw IOException("Unsupported diagram language: ${request.engine}")
        }
        val source = NativeDiagramOutput.sourceBytes(request.source)
        val fontLease = request.fontPlan?.retain()
        var admitted = false
        var directory: File? = null
        var child: Process? = null
        var failure: Throwable? = null
        try {
            RetainedSlideProcess.acquireCompetingSlot(::checkActive)
            admitted = true
            WorkbookProcess.pauseWorkbookUnderSlot()
            checkActive()
            if (!module.available()) throw IOException("Native diagram renderer is unavailable.")
            val scratch = prepareRenderScratch(module.cache)
            directory = scratch
            val input = File(scratch, "input.utf8")
            val svg = File(scratch, "layout.svg")
            val result = File(scratch, "result.json")
            val diagnostics = File(scratch, "diagnostics")
            FileOutputStream(input).use { stream ->
                var offset = 0
                while (offset < source.size) {
                    checkActive()
                    val count = minOf(8192, source.size - offset)
                    stream.write(source, offset, count)
                    offset += count
                }
            }
            checkActive()
            val builder = ProcessBuilder(module.launcher.path, android.os.Process.myPid().toString(),
                module.executable.path, mode, input.path, svg.path, result.path)
                .directory(scratch).redirectErrorStream(true).redirectOutput(diagnostics)
            builder.environment()["LC_ALL"] = "C.UTF-8"
            listOf("ALLDOC_FONT_MANIFEST", "ALLDOC_FONT_GENERATION", "ALLDOC_FONT_REPORT",
                "ALLDOC_DIAGRAM_FONT_PLAN", "ALLDOC_DIAGRAM_SELECTION", "ALLDOC_DIAGRAM_WHITE_RASTER", "ALLDOC_DIAGRAM_READER_PAINT")
                .forEach { builder.environment().remove(it) }
            request.readerPaper?.let { builder.environment()["ALLDOC_DIAGRAM_READER_PAINT"] = it.wire() }
            if (whiteRasterBackground && mode == "--mermaid-with-font-plan")
                builder.environment()["ALLDOC_DIAGRAM_WHITE_RASTER"] = "1"
            if (request.selectionMode == DiagramSelectionMode.SELECTION)
                builder.environment()["ALLDOC_DIAGRAM_SELECTION"] = "1"
            fontLease?.let { captured ->
                val planFile = File(scratch, "font-plan.json")
                captured.writeTo(planFile)
                builder.environment()["ALLDOC_FONT_MANIFEST"] = captured.snapshotManifest.absolutePath
                builder.environment()["ALLDOC_FONT_GENERATION"] = captured.generation
                builder.environment()["ALLDOC_DIAGRAM_FONT_PLAN"] = planFile.absolutePath
            }
            val owned = builder.start()
            child = owned
            owned.outputStream.close()
            fun checkOutputs() {
                NativeDiagramOutput.checkSize(svg, NativeDiagramOutput.MAX_SVG_BYTES)
                NativeDiagramOutput.checkSize(result, NativeDiagramOutput.MAX_METADATA_BYTES)
                NativeDiagramOutput.checkSize(diagnostics, 16 * 1024)
            }
            while (!owned.waitFor(20, TimeUnit.MILLISECONDS)) {
                checkActive()
                checkOutputs()
            }
            checkActive()
            checkOutputs()
            // A completed wait, not file existence, establishes this producer's terminal result.
            return NativeDiagramOutput.read(owned.exitValue(), svg, result, request, ::checkActive).also { checkActive() }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            val cancelled = InterruptedIOException("Diagram rendering cancelled.").apply { initCause(interrupted) }
            failure = cancelled
            throw cancelled
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            if (fontLease != null) {
                // Font paths and plan scratch stay live through exact child retirement.
                // This runs on the existing layout worker; no asynchronous owner loses its lease.
                var retirementFailure: Throwable? = null
                var releaseFailure: Throwable? = null
                var fontFailure: Throwable? = null
                if (child != null) try { retirementFailure = retireRenderChild(child) }
                catch (error: Throwable) { retirementFailure = error } // Only after confirmed exit.
                if (admitted) try { release(null, directory) }
                catch (error: Throwable) { releaseFailure = error }
                try { fontLease.close() } catch (error: Throwable) { fontFailure = error }
                // Attaching diagnostics can itself allocate. All owned resources are retired first.
                val outcome = failure ?: retirementFailure ?: releaseFailure ?: fontFailure
                if (outcome != null) {
                    try {
                        for (error in arrayOf(retirementFailure, releaseFailure, fontFailure))
                            if (error != null && outcome !== error) outcome.addSuppressed(error)
                    } catch (_: Throwable) { throw outcome }
                    if (failure == null) throw outcome
                }
            } else if (admitted) {
                try { retire(child, directory) }
                catch (cleanup: Throwable) {
                    if (failure != null) failure.addSuppressed(cleanup) else throw cleanup
                }
            }
        }
    }

    private fun retire(child: Process?, directory: File?) {
        if (child == null) { release(null, directory); return }
        if (!child.isAlive) { release(child, directory); return }
        val retirement = try { Retirement(child, directory) }
        catch (allocationFailure: Throwable) {
            var cancellationFailure: Throwable? = null
            try {
                child.destroy()
                if (child.isAlive) child.destroyForcibly()
            } catch (error: Throwable) { cancellationFailure = error }
            var cleanupFailure: Throwable? = null
            try {
                awaitTerminal(child)
                release(child, directory)
            } catch (error: Throwable) { cleanupFailure = error }
            cancellationFailure?.let(allocationFailure::addSuppressed)
            cleanupFailure?.let(allocationFailure::addSuppressed)
            throw allocationFailure
        }
        pendingRetirement.set(retirement)
        var cancellationFailure: Throwable? = null
        if (child.isAlive) try {
            child.destroy()
            if (child.isAlive) child.destroyForcibly()
        } catch (error: Throwable) { cancellationFailure = error }
        if (!child.isAlive) {
            finishRetirement(retirement)
            cancellationFailure?.let { throw IOException("Native diagram cancellation failed.", it) }
            return
        }
        // Never delete this child's scratch or release its slot while it can still write.
        try {
            startRetirement(Runnable {
                awaitTerminal(child)
                try { finishRetirement(retirement) }
                catch (_: IOException) { /* The next scratch admission retries removal before writing. */ }
            })
        } catch (startFailure: Throwable) {
            var cleanupFailure: Throwable? = null
            try {
                // Rare fallback on this already-owned worker, never Main. Cleanup may outlast
                // the production deadline, but no replacement can overlap the exact live child.
                awaitTerminal(child)
                finishRetirement(retirement)
            } catch (error: Throwable) { cleanupFailure = error }
            // Thread creation can fail under memory pressure: retire before allocating diagnostics.
            val failure = IOException("Native diagram cleanup waiter could not start.", startFailure)
            cancellationFailure?.let(failure::addSuppressed)
            cleanupFailure?.let(failure::addSuppressed)
            throw failure
        }
        cancellationFailure?.let { throw IOException("Native diagram cancellation remains pending.", it) }
    }

    private fun awaitTerminal(child: Process) {
        var interrupted = Thread.interrupted()
        try {
            while (true) {
                try { child.waitFor(); return }
                catch (_: InterruptedException) { interrupted = true }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt() }
    }

    private fun finishRetirement(retirement: Retirement) {
        if (retirement.child.isAlive) throw IOException("Native diagram cleanup remains pending.")
        if (!retirement.released.compareAndSet(false, true)) return
        try { release(retirement.child, retirement.directory) }
        finally { pendingRetirement.compareAndSet(retirement, null) }
    }

    private fun release(child: Process?, directory: File?) {
        try {
            child?.let { close(it.inputStream); close(it.errorStream); close(it.outputStream) }
            if (directory != null && directory.exists() && !directory.deleteRecursively())
                throw IOException("Cannot remove native diagram scratch.")
        } finally { RenderProcess.SLOT.release() }
    }

    private fun close(stream: Closeable) { try { stream.close() } catch (_: IOException) { } }

    private class Retirement(val child: Process, val directory: File?) {
        val released = AtomicBoolean(false)
    }
    private companion object {
        // At most one exists: it retains the same process-wide native render slot until exit.
        val pendingRetirement = AtomicReference<Retirement?>(null)
    }
}

/** Bounded wire validation only. SVG sanitization belongs to the selected worker's output policy. */
internal object NativeDiagramOutput {
    const val MAX_SVG_BYTES = 12 * 1024 * 1024
    // Geometry shares the existing semantic/font envelope; requesting it grants no larger allowance.
    const val MAX_METADATA_BYTES = 64 * 1024 + DiagramFontUsage.MAX_WIRE_BYTES

    fun sourceBytes(source: String): ByteArray {
        if (source.length > DiagramRenderer.MAX_SOURCE_BYTES)
            throw IOException("Diagram source exceeds the 64 KiB reading limit.")
        val encoded = try {
            Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(source))
        } catch (error: CharacterCodingException) {
            throw IOException("Diagram source contains invalid Unicode.", error)
        }
        if (encoded.remaining() > DiagramRenderer.MAX_SOURCE_BYTES)
            throw IOException("Diagram source exceeds the 64 KiB reading limit.")
        return ByteArray(encoded.remaining()).also { encoded.get(it) }
    }

    fun checkSize(file: File, maximum: Int) {
        if (file.length() > maximum) throw IOException("Native diagram output exceeds its reading limit.")
    }

    fun read(exit: Int, svg: File, result: File, request: DiagramLayoutRequest? = null,
        check: () -> Unit): DiagramLayoutResult {
        check()
        if (exit !in 0..2) throw IOException("Native diagram renderer failed safely (exit $exit).")
        val metadata = try { JSONObject(readDiagramMetadata(result, MAX_METADATA_BYTES, check)) }
        catch (error: JSONException) { throw IOException("Native diagram metadata is invalid.", error) }
        check()
        if (metadata.opt("ok") != true) {
            if (metadata.opt("ok") != false) throw IOException("Native diagram result is incomplete.")
            val message = (metadata.opt("error") as? String)?.takeIf { it.isNotBlank() }
                ?: throw IOException("Native diagram error metadata is incomplete.")
            if (exit == 1 && metadata.opt("errorKind") == "source") throw DiagramSourceException(message)
            throw IOException(message)
        }
        if (exit != 0) throw IOException("Native diagram result disagrees with the worker exit.")
        val graph = metadata.optJSONObject("semanticGraph")
            ?: throw IOException("Native diagram semantic metadata is missing.")
        if (graph.opt("version") != 1) throw IOException("Native diagram semantic version is unsupported.")
        val width: Float
        val height: Float
        try {
            width = metadata.getDouble("width").toFloat()
            height = metadata.getDouble("height").toFloat()
        } catch (error: JSONException) { throw IOException("Native diagram dimensions are missing.", error) }
        if (!width.isFinite() || !height.isFinite() || width <= 0f || height <= 0f)
            throw IOException("Native diagram dimensions are invalid.")
        val vector = DiagramSvgPayload.read(svg, MAX_SVG_BYTES, DiagramRenderer.MAX_SVG_CHARS, check)
        check()
        val usage = metadata.optJSONObject("fontUsage")?.let {
            DiagramFontUsage.read(it, metadata.opt("rasterFontsUnused") == true)
        }
        val viewportFamilies = DiagramTextGeometry.ViewportFamily.values().filter { metadata.has(it.wireKey) }
        val hasKanbanClip = metadata.has("kanbanViewportSelection")
        val hasMindmapClip = metadata.has("mindmapViewportSelection")
        var owned = vector
        fun dimension(key: String) = (metadata.opt(key) as? Number)?.toDouble() ?: throw IOException("Invalid measured dimension")
        val geometry = when (request?.selectionMode ?: DiagramSelectionMode.NONE) {
            DiagramSelectionMode.NONE -> {
                if (metadata.has("textGeometry") || metadata.has("dotCompleteViewport") || metadata.has("configuredFlowSelection") || viewportFamilies.isNotEmpty() || hasKanbanClip || hasMindmapClip) throw IOException("The diagram returned unrequested selection geometry.")
                null
            }
            DiagramSelectionMode.SELECTION -> {
                if (viewportFamilies.size > 1 || (hasKanbanClip || hasMindmapClip) && viewportFamilies.isNotEmpty() || hasKanbanClip && hasMindmapClip) throw IOException("The diagram returned conflicting viewport geometry.")
                val text = metadata.optJSONObject("textGeometry") ?: throw IOException("The diagram omitted its requested selection geometry.")
                if (text.has("configuredMindmapSourceSha256")) {
                    val plan = request?.fontPlan ?: throw IOException("Configured Mindmap geometry requires its captured font plan.")
                    if (usage?.rasterFontsUnused != true || hasKanbanClip || viewportFamilies.isNotEmpty()) throw IOException("Configured Mindmap geometry has conflicting paint evidence.")
                    usage.requirePlan(plan)
                }
                val baseline = DiagramTextGeometry.read(text, request, vector, usage?.rasterFontsUnused)
                if (viewportFamilies.isNotEmpty()) {
                    val family = viewportFamilies.single()
                    val node = metadata.optJSONObject(family.wireKey)
                    val enriched = baseline.withNodeViewport(node, request, family, vector, usage?.rasterFontsUnused)
                    if (enriched.classViewport?.geometry?.order == DiagramTextGeometry.Order.FLOW_MATH_ORDER) {
                        try {
                            owned = vector.bindFlowMathViewport(baseline, enriched, dimension("width"), dimension("height"),
                                text.getJSONArray("viewBox"), requireNotNull(node).getJSONObject("geometry").getJSONArray("viewBox"))
                            requireNotNull(owned.mathViewport).geometry
                        } catch (_: IOException) { null } // Keep the drawable when its selection root cannot be proved.
                    } else enriched
                } else when {
                    hasKanbanClip -> baseline.withViewportClip(metadata.optJSONObject("kanbanViewportSelection"))
                    hasMindmapClip -> baseline.withViewportClip(metadata.optJSONObject("mindmapViewportSelection"), mindmap = true)
                    metadata.has("configuredFlowSelection") && baseline.status == DiagramTextGeometry.Status.UNAVAILABLE &&
                        baseline.reasons == listOf("coverage_unverified", "no_supported_visible_labels", "unsupported_label_paint") -> {
                        val optional = metadata.optJSONObject("configuredFlowSelection")
                        if (optional == null) baseline else try {
                            val measured = DiagramTextGeometry.readConfiguredFlow(optional, request, usage)
                            owned = vector.bindConfiguredFlow(measured, dimension("width"), dimension("height"),
                                optional.getJSONObject("geometry").getJSONArray("viewBox"))
                            measured
                        } catch (_: IOException) { baseline }
                    }
                    metadata.has("dotCompleteViewport") -> baseline.withDotCompleteViewport(metadata.optJSONObject("dotCompleteViewport"), request, usage, vector)
                    else -> baseline
                }
            }
        }
        check()
        if (geometry?.order == DiagramTextGeometry.Order.MATH_ORDER) {
            owned = vector.bindMathViewport(geometry, dimension("width"), dimension("height"),
                metadata.getJSONObject("textGeometry").getJSONArray("viewBox"))
        }
        // The stock draw uses only ordinary viewport rasterization, not a selection-probe branch.
        if (request?.engine == "mermaid" && geometry?.classViewport == null && geometry?.viewportClip == null)
            owned = owned.withStockTreemapStrokes(metadata.optJSONObject("stockTreemapLeafStrokes"), check)
        owned = owned.withReaderPaint(metadata.optJSONObject("readerPaint"), request?.readerPaper, request?.engine, check)
        return DiagramLayoutResult(owned, width, height, readDiagramLayoutSemantics(metadata), usage, geometry)
    }

}
