package app.smallthingz.alldoc.engine

import android.content.Context
import app.smallthingz.alldoc.theme.ThemeSettings
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import android.os.CancellationSignal
import android.os.Looper
import android.os.SystemClock
import com.caverock.androidsvg.SVG
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

/** Verified parser/source failure, distinct from cancellation, limits and renderer faults. */
internal class DiagramSourceException(message: String) : IOException(message)

/** A sanitized SVG result; each raster is caller-owned and independent of its layout worker. */
internal class DiagramGraphic private constructor(private val state: State) : java.io.Closeable {
    internal constructor(svg: String, width: Float, height: Float,
        textDescription: DiagramTextDescription = DiagramTextDescription.Unavailable("unsupported_diagram"),
        timing: DiagramTiming? = null, onRasterReady: ((CancellationSignal) -> Unit)? = null,
        retainedSourceUtf16Bytes: Long = 0L, fonts: DiagramTypefaceResolver? = null,
        fontUsage: DiagramFontUsage? = null, textGeometry: DiagramTextGeometry? = null,
    ) : this(DiagramSvgPayload.fromString(svg), width, height, textDescription, timing, onRasterReady, retainedSourceUtf16Bytes, fonts, fontUsage, textGeometry)

    internal constructor(svg: DiagramSvgPayload, width: Float, height: Float,
        textDescription: DiagramTextDescription = DiagramTextDescription.Unavailable("unsupported_diagram"),
        timing: DiagramTiming? = null, onRasterReady: ((CancellationSignal) -> Unit)? = null,
        retainedSourceUtf16Bytes: Long = 0L, fonts: DiagramTypefaceResolver? = null,
        fontUsage: DiagramFontUsage? = null, textGeometry: DiagramTextGeometry? = null,
    ) : this(State(svg, width, height, textDescription, timing, onRasterReady, retainedSourceUtf16Bytes, fonts, fontUsage, textGeometry))

    private class State(val svg: DiagramSvgPayload, val width: Float, val height: Float,
        val description: DiagramTextDescription, val timing: DiagramTiming?,
        var onRasterReady: ((CancellationSignal) -> Unit)?, val retainedSourceUtf16Bytes: Long,
        val fonts: DiagramTypefaceResolver?, val fontUsage: DiagramFontUsage?, val textGeometry: DiagramTextGeometry?) {
        var references = 1
        @Synchronized fun acquire() {
            check(references in 1 until Int.MAX_VALUE) { "Diagram resource is closed" }
            references++
        }
        @Synchronized fun release() {
            check(references > 0)
            if (--references == 0) {
                onRasterReady = null
                fonts?.close()
            }
        }
    }
    private var closed = false
    private val svg: DiagramSvgPayload get() = state.svg
    internal val appliedReaderPaper: DiagramReaderPaper? get() = svg.appliedReaderPaper
    val width: Float get() = state.width
    val height: Float get() = state.height
    val textDescription: DiagramTextDescription get() = state.description
    internal val timing: DiagramTiming? get() = state.timing
    internal val fontUsage: DiagramFontUsage? get() = state.fontUsage
    val textGeometry: DiagramTextGeometry? get() = state.textGeometry
    val pageText: PageText? get() = textGeometry?.takeUnless {
        it.minVectorGap != null
    }?.pageText

    /** Each retained row, worker or session owns its own handle. */
    @Synchronized fun retain(): DiagramGraphic {
        check(!closed) { "Diagram handle is closed" }
        state.acquire()
        return try { DiagramGraphic(state) }
        catch (failure: Throwable) {
            try { state.release() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    @Synchronized override fun close() {
        if (!closed) { closed = true; state.release() }
    }

    /** Conservative retained payload estimate; excludes temporary raster/parser storage. */
    internal val svgUtf16Bytes: Long get() = svg.utf16Units.toLong() * 2L
    internal val retainedUtf16Bytes: Long get() = svg.retentionCharge + when (val value = textDescription) {
        is DiagramTextDescription.Available -> value.text.length.toLong() * 2L
        is DiagramTextDescription.Unavailable -> value.reason.length.toLong() * 2L
    } + (fontUsage?.retainedUtf16Bytes ?: 0L) + (textGeometry?.retainedBytes ?: 0L) +
        if (synchronized(state) { state.onRasterReady != null }) state.retainedSourceUtf16Bytes else 0L

    private fun retainCompleted(signal: CancellationSignal) {
        if (signal.isCanceled) return
        val publish = synchronized(state) { state.onRasterReady.also { state.onRasterReady = null } } ?: return
        // Optional retention is outside raster failure/recycle handling; never replace its result.
        try { publish(signal) } catch (_: Exception) { } catch (_: OutOfMemoryError) { }
    }

    /** Redraw a normalized crop of the supplied base raster plane, without enlarging its bitmap. */
    fun rasterRegion(region: PageRegion, baseWidth: Int, baseHeight: Int, signal: CancellationSignal,
        appearance: ThemeSettings? = null): Bitmap =
        rasterLoan { it.rasterRegionOwned(region, baseWidth, baseHeight, signal, appearance) }

    private inline fun rasterLoan(draw: (DiagramGraphic) -> Bitmap): Bitmap {
        var output: Bitmap? = null
        try { return retain().use { draw(it).also { bitmap -> output = bitmap } } }
        catch (failure: Throwable) {
            // A last-lease cleanup failure can follow a successful draw before handoff.
            try { output?.takeUnless { it.isRecycled }?.recycle() }
            catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private fun rasterRegionOwned(region: PageRegion, baseWidth: Int, baseHeight: Int, signal: CancellationSignal,
        appearance: ThemeSettings?): Bitmap {
        signal.throwIfCanceled()
        if (!width.isFinite() || !height.isFinite() || width <= 0f || height <= 0f)
            throw IOException("The diagram has invalid dimensions.")
        if (baseWidth !in 1..4096 || baseHeight !in 1..8192 || baseWidth.toLong() * baseHeight > 8_000_000L)
            throw IOException("The diagram base viewport is outside the supported range.")
        val scaleX = (region.width / (baseWidth.toDouble() * region.widthFraction)).toFloat()
        val scaleY = (region.height / (baseHeight.toDouble() * region.heightFraction)).toFloat()
        if (!scaleX.isFinite() || !scaleY.isFinite() || scaleX <= 0f || scaleY <= 0f)
            throw IOException("The diagram region has an unsupported scale.")
        val document = try { SVG.getFromInputStream(svg.openRasterStream(appearance)) }
        catch (failure: Exception) { throw IOException("The diagram renderer returned invalid SVG.", failure) }
        state.fonts?.bind(document)
        signal.throwIfCanceled()
        // Preserve authored placement at the exact published base viewport, including its
        // rounded-height letterboxing. Detail output rounding changes sampling, not SVG layout.
        document.setDocumentWidth(baseWidth.toFloat())
        document.setDocumentHeight(baseHeight.toFloat())
        val output = Bitmap.createBitmap(region.width, region.height, Bitmap.Config.ARGB_8888)
        try {
            output.eraseColor(svg.rasterPaper(appearance))
            val canvas = Canvas(output)
            canvas.clipRect(0, 0, region.width, region.height)
            canvas.scale(scaleX, scaleY)
            canvas.translate(-region.left * baseWidth, -region.top * baseHeight)
            svg.applyStockTreemapStrokes(document, appearance, signal)
            document.renderToCanvas(canvas, RectF(0f, 0f, baseWidth.toFloat(), baseHeight.toFloat()))
            // AndroidSVG has no in-render cancellation hook; discard a completed cancelled tile.
            signal.throwIfCanceled()
        } catch (failure: Throwable) {
            output.recycle()
            throw failure
        }
        retainCompleted(signal)
        return output
    }

    fun raster(width: Int, signal: CancellationSignal, appearance: ThemeSettings? = null): Bitmap =
        rasterLoan { it.rasterOwned(width, signal, appearance) }

    /** Interactive requests return only label coordinates belonging to this exact raster. */
    fun rasterWithLabels(width: Int, signal: CancellationSignal,
        appearance: ThemeSettings? = null): DiagramSelectionRaster {
        var labels: PageText? = null
        val bitmap = rasterLoan { owned ->
            owned.rasterOwned(width, signal, appearance) { document, height, measured, clip, fit ->
                labels = measured?.let { diagramLabelsForRaster(document, it, width, height, clip, fit) } ?: owned.viewportLabels(document, width, height, fit)
            }
        }
        try { return DiagramSelectionRaster(bitmap, labels) }
        catch (failure: Throwable) { bitmap.recycle(); throw failure }
    }

    /** A whole fence can use a conditional inventory only after its actual raster probe clears. */
    fun labelsForMarkdownCopy(width: Int, whole: Boolean, signal: CancellationSignal,
        appearance: ThemeSettings? = null): PageText? {
        if (textGeometry?.viewportClip != null) {
            labelsForViewport(width, signal)?.let { return it }
            val selected = rasterWithLabels(width, signal, appearance)
            return try { selected.labels } finally { selected.bitmap.recycle() }
        }
        val candidate = textGeometry?.classViewport?.geometry
        if ((!whole && pageText != null && candidate?.order != DiagramTextGeometry.Order.FLOW_MATH_ORDER) || pageText?.complete == true || (candidate?.status != DiagramTextGeometry.Status.AVAILABLE && candidate?.completeMinVectorGap == null))
            return labelsForViewport(width, signal)
        if (whole && candidate?.completeMinVectorGap != null) {
            signal.throwIfCanceled()
            val box = requireNotNull(candidate.viewBox)
            // The normalized fitted image occupies at most one whole bitmap in each axis.
            // Use the same Float divisions and rounded-up raster height as the final fit check.
            val maxFit = minOf(width / box.width, rasterHeight(width) / box.height)
            if (maxFit * candidate.completeMinVectorGap <= 2.0) return null
        }
        val selected = rasterWithLabels(width, signal, appearance)
        return try { selected.labels } finally { selected.bitmap.recycle() }
    }

    /** Validate the selected SVG's viewport and measured inventory without producing a bitmap. */
    fun labelsForViewport(width: Int, signal: CancellationSignal): PageText? = retain().use { owned ->
        signal.throwIfCanceled()
        val geometry = owned.textGeometry ?: return@use null
        if (geometry.pageText == null) return@use null
        val height = owned.rasterHeight(width)
        val document = owned.viewportDocument(signal)
        val fit = owned.svg.mathViewport?.let { MeasuredMathFit(document, it, width, height) }
        owned.viewportLabels(document, width, height, fit).also { signal.throwIfCanceled() }
    }

    private fun viewportLabels(document: SVG, width: Int, height: Int, fit: MeasuredMathFit?): PageText? = textGeometry?.let { geometry ->
        try { diagramLabelsForRaster(document, geometry, width, height, mathViewport = fit) }
        catch (_: IllegalArgumentException) { null }
    }

    private fun rasterHeight(width: Int): Int {
        if (width !in 1..4096) throw IOException("Diagram image width is outside the supported range.")
        val height = ceil(width.toDouble() * this.height / this.width).toLong()
        if (height !in 1..8192 || width.toLong() * height > 8_000_000)
            throw IOException("The complete diagram exceeds the image size limit.")
        return height.toInt()
    }

    private fun viewportDocument(signal: CancellationSignal, appearance: ThemeSettings? = null): SVG {
        val document = try { SVG.getFromInputStream(svg.openRasterStream(appearance)) }
        catch (failure: Exception) { throw IOException("The diagram renderer returned invalid SVG.", failure) }
        state.fonts?.bind(document)
        signal.throwIfCanceled()
        return document
    }

    private fun rasterOwned(width: Int, signal: CancellationSignal,
        appearance: ThemeSettings?,
        readLabels: ((SVG, Int, DiagramTextGeometry?, LabelClipProbe?, MeasuredMathFit?) -> Unit)? = null): Bitmap {
        signal.throwIfCanceled()
        val measurement = timing?.firstRaster()
        measurement?.mark(DiagramTiming.Stage.RASTER_START)
        val height = rasterHeight(width)
        val document = viewportDocument(signal, appearance)
        val fit = if (readLabels == null) null else svg.mathViewport?.let { MeasuredMathFit(document, it, width, height) }
        document.setDocumentWidth(width.toFloat())
        document.setDocumentHeight(height.toFloat())
        measurement?.mark(DiagramTiming.Stage.SVG_PARSED)
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            output.eraseColor(svg.rasterPaper(appearance))
            val candidate = if (readLabels != null) textGeometry?.classViewport else null
            val probe = candidate?.let { ClassRasterProbe.create(document, it, width, height, signal, timing != null, fit) }
            val canvas = Canvas(output)
            val mixed = candidate?.geometry?.takeIf { it.order == DiagramTextGeometry.Order.FLOW_MATH_ORDER }
            val clip = if (readLabels != null) LabelClipProbe.create(document, mixed ?: textGeometry, width, height, signal, fit) else null
            if (mixed != null && probe != null && clip != null) {
                document.renderToCanvasCheckingMathLabels(canvas, probe, clip)
                probe.report(timing)
            } else if (mixed != null) document.renderToCanvas(canvas)
            else if (clip != null) document.renderToCanvasCheckingLabelClips(canvas, clip)
            else if (probe == null) {
                svg.applyStockTreemapStrokes(document, appearance, signal)
                document.renderToCanvas(canvas)
            } else {
                document.renderToCanvasCheckingClassShadows(canvas, probe)
                probe.report(timing)
            }
            signal.throwIfCanceled()
            measurement?.mark(DiagramTiming.Stage.RASTER_READY)
            if (readLabels != null) {
                val measured = when {
                    mixed != null -> mixed.takeIf { probe?.cleared == true && clip?.confirms(document, it, width, height) == true }
                    clip != null -> textGeometry
                    probe?.cleared == true -> candidate?.geometry
                    else -> null
                }
                readLabels(document, height, measured, clip, fit)
                signal.throwIfCanceled()
            }
        } catch (failure: Throwable) {
            output.recycle()
            throw failure
        }
        retainCompleted(signal)
        return output
    }
}

/** Decode only the bounded metadata produced by the same successful offline render. */
internal fun readDiagramTextDescription(result: JSONObject): DiagramTextDescription =
    readDiagramLayoutSemantics(result).describe()

internal fun readDiagramLayoutSemantics(result: JSONObject): DiagramLayoutSemantics {
    val graph = result.optJSONObject("semanticGraph")
        ?: return DiagramLayoutSemantics.Unavailable("unsupported_diagram")
    fun unavailable(reason: String) = DiagramLayoutSemantics.Unavailable(reason)
    fun string(value: JSONObject, name: String): String = value.opt(name) as? String
        ?: throw IllegalArgumentException("Missing diagram semantic string: $name")
    fun optionalString(value: JSONObject, name: String): String? {
        val raw = value.opt(name)
        return if (raw == null || raw === JSONObject.NULL) null else raw as? String
            ?: throw IllegalArgumentException("Invalid diagram semantic string: $name")
    }
    return try {
        require(graph.opt("version") == 1)
        if (graph.opt("status") == "unavailable") {
            val reason = string(graph, "reason")
            require(reason in setOf("unsupported_diagram", "unsupported_layout", "unsupported_node",
                "invalid_graph", "limit_exceeded", "label_unavailable"))
            unavailable(reason)
        } else {
            require(graph.opt("status") == "available")
            val nodes = graph.optJSONArray("nodes") ?: throw IllegalArgumentException("Missing diagram nodes")
            val edges = graph.optJSONArray("edges") ?: throw IllegalArgumentException("Missing diagram edges")
            if (nodes.length() > MAX_FLOWCHART_NODES || edges.length() > MAX_FLOWCHART_EDGES) {
                unavailable("limit_exceeded")
            } else {
                DiagramLayoutSemantics.Flowchart(FlowchartSemanticGraph(
                    nodes = List(nodes.length()) { index ->
                        val node = nodes.optJSONObject(index) ?: throw IllegalArgumentException("Invalid diagram node")
                        require(node.has("parentId")) { "Missing diagram parent membership" }
                        FlowchartSemanticNode(
                            id = string(node, "id"), label = string(node, "label"),
                            parentId = optionalString(node, "parentId"),
                            kind = FlowchartNodeKind.entries.firstOrNull { it.wireValue == node.opt("kind") }
                                ?: throw IllegalArgumentException("Invalid diagram node kind"),
                        )
                    },
                    edges = List(edges.length()) { index ->
                        val edge = edges.optJSONObject(index) ?: throw IllegalArgumentException("Invalid diagram edge")
                        FlowchartSemanticEdge(
                            id = string(edge, "id"), start = string(edge, "start"), end = string(edge, "end"),
                            label = string(edge, "label"),
                            startMarker = FlowchartEdgeMarker.entries.firstOrNull { it.wireValue == edge.opt("startMarker") }
                                ?: throw IllegalArgumentException("Invalid diagram start marker"),
                            endMarker = FlowchartEdgeMarker.entries.firstOrNull { it.wireValue == edge.opt("endMarker") }
                                ?: throw IllegalArgumentException("Invalid diagram end marker"),
                            layoutOnly = edge.opt("layoutOnly") as? Boolean
                                ?: throw IllegalArgumentException("Invalid diagram edge visibility"),
                        )
                    },
                    title = optionalString(graph, "title"), description = optionalString(graph, "description"),
                ))
            }
        }
    } catch (_: IllegalArgumentException) {
        unavailable("invalid_graph")
    }
}

/** Worker-only offline layout. Only the app's pinned runtime executes; document source is data. */
internal object DiagramRenderer {
    internal const val MAX_SOURCE_BYTES = 65_536
    internal const val MAX_SVG_CHARS = 4 * 1024 * 1024
    private const val RENDER_MILLIS = 15_000L
    private val admission = Semaphore(1, true)

    internal fun exceedsSourceByteLimit(source: String): Boolean {
        // UTF-8 uses at most three bytes per UTF-16 unit, including supplementary pairs.
        if (source.length <= MAX_SOURCE_BYTES / 3) return false
        return source.length > MAX_SOURCE_BYTES || source.toByteArray(Charsets.UTF_8).size > MAX_SOURCE_BYTES
    }

    fun render(context: Context, source: String, engine: String, signal: CancellationSignal): DiagramGraphic {
        val owner = NativeDiagramRenderSession(context)
        var result: DiagramGraphic? = null
        var primary: Throwable? = null
        try {
            result = owner.render(source, engine, signal)
            return result
        } catch (failure: Throwable) { primary = failure; throw failure }
        finally {
            try { owner.close() } catch (cleanup: Throwable) {
                if (primary != null) {
                    if (cleanup !== primary) primary.addSuppressed(cleanup)
                } else {
                    try { result?.close() } catch (closing: Throwable) { if (closing !== cleanup) cleanup.addSuppressed(closing) }
                    throw cleanup
                }
            }
        }
    }

    /** Native adapters use the same admission, cache and raster-publication contract. */
    internal fun renderWithBackend(context: Context, source: String, engine: String, signal: CancellationSignal,
        backend: DiagramLayoutBackend, fontPlan: DiagramFontPlan? = null,
        selectionMode: DiagramSelectionMode = DiagramSelectionMode.NONE,
        readerPaper: DiagramReaderPaper? = null): DiagramGraphic {
        val captured = fontPlan?.retain()
        return captured.use {
            renderLayout(context, source, engine, signal, backend, captured, selectionMode, readerPaper)
        }
    }

    private fun renderLayout(context: Context, source: String, engine: String, signal: CancellationSignal,
        backend: DiagramLayoutBackend, fontPlan: DiagramFontPlan? = null,
        selectionMode: DiagramSelectionMode = DiagramSelectionMode.NONE,
        readerPaper: DiagramReaderPaper? = null): DiagramGraphic {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Diagram layout must run on a worker." }
        signal.throwIfCanceled()
        if (engine != "mermaid" && engine != "dot" && engine != "math") throw IOException("Unsupported diagram language: $engine")
        if (exceedsSourceByteLimit(source))
            throw IOException("Diagram source exceeds the 64 KiB reading limit.")
        val backendIdentity = backend.identity
        val layoutIdentity = DiagramLayoutIdentity(backendIdentity, fontPlan?.fingerprint, selectionMode, readerPaper)
        val timing = DiagramTiming.start(engine)
        // Cache availability is optional; source and the selected native identity remain mandatory.
        val reusable = try { DiagramSvgReuse.probe(context, source, engine, layoutIdentity) }
            catch (_: Exception) { null } catch (_: OutOfMemoryError) { null } catch (_: LinkageError) { null }
        fun graphic(svg: DiagramSvgPayload, width: Float, height: Float, description: DiagramTextDescription,
            usage: DiagramFontUsage?, geometry: DiagramTextGeometry?,
            publish: ((CancellationSignal) -> Unit)? = null): DiagramGraphic {
            if (selectionMode == DiagramSelectionMode.NONE && geometry != null)
                throw IOException("The diagram returned unrequested selection geometry.")
            if (selectionMode == DiagramSelectionMode.SELECTION && geometry == null)
                throw IOException("The diagram omitted its requested selection geometry.")
            val fonts = if (fontPlan == null) {
                if (usage != null) throw IOException("The diagram returned an unrequested font binding")
                null
            } else {
                if (usage == null) throw IOException("The diagram omitted its captured font binding")
                usage.requirePlan(fontPlan)
                val rasterAliases = if (usage.rasterFontsUnused) emptySet() else usage.usedAliases
                DiagramTypefaceResolver.create(fontPlan, rasterAliases) { signal.throwIfCanceled() }
            }
            try {
                signal.throwIfCanceled()
                return DiagramGraphic(svg, width, height, description, timing, publish,
                    if (publish == null) 0L else source.length.toLong() * 2L, fonts, usage, geometry)
            } catch (failure: Throwable) {
                try { fonts?.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }
        fun completedGraphic(): DiagramGraphic? {
            val value = reusable?.cached() ?: return null
            signal.throwIfCanceled()
            timing?.cacheHit(value.producerJobId)
            return graphic(value.svg, value.width, value.height, value.description, value.fontUsage, value.textGeometry)
        }
        fun completedLayout(value: DiagramLayoutResult): DiagramGraphic {
            if (value.svg.utf16Units > MAX_SVG_CHARS || !value.width.isFinite() || !value.height.isFinite() ||
                value.width <= 0f || value.height <= 0f)
                throw IOException("The diagram renderer returned invalid image dimensions.")
            signal.throwIfCanceled()
            val description = value.semantics.describe()
            val publish = reusable?.publisher(value.svg, value.width, value.height, description, timing?.jobId,
                value.fontUsage, value.textGeometry)
            timing?.mark(DiagramTiming.Stage.SVG_READY)
            return graphic(value.svg, value.width, value.height, description, value.fontUsage, value.textGeometry, publish)
        }
        completedGraphic()?.let { return it }
        var admitted = false
        try {
            while (!admitted) {
                signal.throwIfCanceled()
                admitted = admission.tryAcquire(50, TimeUnit.MILLISECONDS)
                // Another layout may still own admission after our immutable result is ready.
                if (!admitted) completedGraphic()?.let {
                    timing?.mark(DiagramTiming.Stage.CACHE_HIT_WHILE_WAITING)
                    return it
                }
            }
            signal.throwIfCanceled()
            timing?.mark(DiagramTiming.Stage.ADMITTED)
            // A completed value may have appeared while this caller waited for admission.
            // Reuse the original ticket so a configuration/memory clear still invalidates it.
            completedGraphic()?.let { return it }
            signal.throwIfCanceled()
            val end = SystemClock.uptimeMillis() + RENDER_MILLIS
            val value = backend.layout(DiagramLayoutRequest(source, engine, end, fontPlan, selectionMode, readerPaper), signal)
            signal.throwIfCanceled()
            if (SystemClock.uptimeMillis() >= end) throw IOException("This diagram took too long to render.")
            return completedLayout(value)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            signal.throwIfCanceled()
            throw IOException("Diagram rendering was interrupted.", failure)
        } finally {
            // NativeDiagramProcess retains child/SLOT ownership until retirement, including async cancellation.
            if (admitted) admission.release()
            timing?.mark(DiagramTiming.Stage.WORKER_FINISHED)
        }
    }

}
