package app.smallthingz.alldoc.engine

import android.os.CancellationSignal

/** Process-local cache identity includes the producer and the meaning of its output. */
internal data class DiagramBackendIdentity(
    val id: String,
    val version: String,
    val outputPolicyVersion: Int,
    val semanticVersion: Int,
)

/** Only interactive reader requests collect text hit geometry during their existing layout. */
internal enum class DiagramSelectionMode { NONE, SELECTION }

/** The existing admitted deadline is absolute uptime, not a fresh per-stage allowance. */
internal data class DiagramLayoutRequest(val source: String, val engine: String, val deadlineUptimeMillis: Long,
    val fontPlan: DiagramFontPlan? = null,
    val selectionMode: DiagramSelectionMode = DiagramSelectionMode.NONE,
    val readerPaper: DiagramReaderPaper? = null)

/** Captured once before the cache probe; the same plan accompanies layout and raster. */
internal data class DiagramLayoutIdentity(val backend: DiagramBackendIdentity, val fontFingerprint: String?,
    val selectionMode: DiagramSelectionMode = DiagramSelectionMode.NONE,
    val readerPaper: DiagramReaderPaper? = null)

/** Same-render metadata. No backend invents descriptions from pixels or a second source parser. */
internal sealed interface DiagramLayoutSemantics {
    data class Flowchart(val graph: FlowchartSemanticGraph) : DiagramLayoutSemantics
    data class Unavailable(val reason: String) : DiagramLayoutSemantics
}

internal fun DiagramLayoutSemantics.describe(): DiagramTextDescription = when (this) {
    is DiagramLayoutSemantics.Flowchart -> describeFlowchart(graph)
    is DiagramLayoutSemantics.Unavailable -> DiagramTextDescription.Unavailable(
        reason.takeIf { it in setOf("unsupported_diagram", "unsupported_layout", "unsupported_node",
            "invalid_graph", "limit_exceeded", "label_unavailable") } ?: "invalid_graph")
}

/** Bounded, sanitized vector output. Raster and cache-publication ownership remain with the facade. */
internal data class DiagramLayoutResult(
    val svg: DiagramSvgPayload,
    val width: Float,
    val height: Float,
    val semantics: DiagramLayoutSemantics,
    val fontUsage: DiagramFontUsage? = null,
    val textGeometry: DiagramTextGeometry? = null,
)

/** Worker-only producer. It must observe cancellation and the request's existing deadline. */
internal interface DiagramLayoutBackend {
    val identity: DiagramBackendIdentity
    @Throws(java.io.IOException::class)
    fun layout(request: DiagramLayoutRequest, signal: CancellationSignal): DiagramLayoutResult
}
