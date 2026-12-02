package app.smallthingz.alldoc.engine

import android.content.Context
import android.os.CancellationSignal
import android.os.Looper
import app.smallthingz.alldoc.render.DocRenderCore
import java.io.IOException

/** Ordinary native layout binding for the combined isolated worker. */
internal object NativeDiagramWorkerBinding {
    private val mermaidIdentity = DiagramBackendIdentity(
        id = "native-mermaid",
        version = "merman-e0e75bcab2fa8e39dd7a09465b7f2e035eda82ef-implementation-4d8c77f183fdd0e9b9162ee5c74dfdea98c63cb31958c463039ea20eea926317",
        outputPolicyVersion = 4,
        semanticVersion = 1,
    )
    // A selected plain sequence includes validated message rows and authored occurrence order.
    // Ordinary renders and the other diagram families retain their own cache identities.
    private val sequenceSelectionIdentity = mermaidIdentity.copy(
        version = "merman-e0e75bcab2fa8e39dd7a09465b7f2e035eda82ef-implementation-e02fcbc14daaf39c865737aa36ea8eb22d8b7b964d833211f585a2a5e32597c8",
    )
    private val classSelectionIdentity = mermaidIdentity.copy(
        version = "merman-e0e75bcab2fa8e39dd7a09465b7f2e035eda82ef-implementation-8748685b690cbb8dbf4ece28c4c371f7a65e52d9ca6857c304b0134deb6fedbd",
    )
    private val erSelectionIdentity = mermaidIdentity.copy(version = "merman-er-viewport-selection-v2")
    private val flowMathSelectionIdentity = mermaidIdentity.copy(version = "merman-flow-math-selection-v1")
    private val flowSelectionIdentity = mermaidIdentity.copy(version = "merman-flow-inventory-v1")
    private val mindmapSelectionIdentity = mermaidIdentity.copy(version = "merman-mindmap-viewport-selection-v1")
    private val configuredSelectionIdentity = mermaidIdentity.copy(version = "merman-configured-selection-v2")
    private val ganttSelectionIdentity = mermaidIdentity.copy(version = "merman-gantt-selection-v1")
    private val pieSelectionIdentity = mermaidIdentity.copy(version = "merman-pie-selection-v1")
    private val kanbanSelectionIdentity = mermaidIdentity.copy(version = "merman-kanban-selection-v1")
    private val stateSelectionIdentity = mermaidIdentity.copy(version = "merman-state-viewport-selection-v1")
    private val dotIdentity = DiagramBackendIdentity(
        id = "native-dot",
        version = "graphviz-16.1.0-beea483ab130f456-implementation-930164fa8e19024643193e65aaef6bd6cb72af31b194cd48fb59c31452efdaaf",
        outputPolicyVersion = 2,
        semanticVersion = 1,
    )

    private val mathIdentity = DiagramBackendIdentity(
        id = "native-math",
        version = "math-outline-v1",
        outputPolicyVersion = 2,
        semanticVersion = 1,
    )

    private val selectedMathIdentity = mathIdentity.copy(version = "math-outline-selection-v2")

    // Math SVG contains native glyph outlines and carries no font aliases.
    fun renderMath(context: Context, source: String, signal: CancellationSignal,
        selectionMode: DiagramSelectionMode = DiagramSelectionMode.NONE): DiagramGraphic =
        renderBound(context, source, "math", signal,
            if (selectionMode == DiagramSelectionMode.SELECTION) selectedMathIdentity else mathIdentity, null, selectionMode)

    /** Graphviz and Mermaid receive the captured document font plan. */
    fun renderWithFonts(context: Context, source: String, engine: String, signal: CancellationSignal,
        plan: DiagramFontPlan, selectionMode: DiagramSelectionMode = DiagramSelectionMode.NONE,
        readerPaper: DiagramReaderPaper? = null): DiagramGraphic {
        val identity = when (engine) {
            "mermaid" -> if (selectionMode != DiagramSelectionMode.SELECTION) mermaidIdentity else {
                val header = source.trimStart { it.isWhitespace() || it == '\u0085' }
                when {
                    header.substringBefore('\n').trimEnd { it.isWhitespace() || it == '\u0085' } == "kanban" -> kanbanSelectionIdentity
                    header.lineSequence().firstOrNull()?.trimEnd() == "mindmap" && !source.contains("%%{") -> mindmapSelectionIdentity
                    header.startsWith("%%{") -> if (header.contains("\$\$")) flowMathSelectionIdentity else configuredSelectionIdentity
                    header.startsWith("sequenceDiagram") -> sequenceSelectionIdentity
                    DiagramTextGeometry.isInventoryFlowHeader(header.lineSequence().firstOrNull()?.trimEnd()) ->
                        if (header.contains("\$\$")) flowMathSelectionIdentity else flowSelectionIdentity
                    DiagramTextGeometry.isStateHeader(header.lineSequence().firstOrNull()?.trimEnd()) -> stateSelectionIdentity
                    header.startsWith("erDiagram") -> erSelectionIdentity
                    header.startsWith("classDiagram") -> classSelectionIdentity
                    DiagramTextGeometry.isGanttSource(header) -> ganttSelectionIdentity
                    DiagramTextGeometry.isPieSource(header) -> pieSelectionIdentity
                    header.contains("\$\$") -> flowMathSelectionIdentity
                    else -> mermaidIdentity
                }
            }
            "dot" -> dotIdentity
            else -> throw IOException("Unsupported diagram language: $engine")
        }
        return renderBound(context, source, engine, signal, identity, plan, selectionMode, readerPaper)
    }

    private fun renderBound(context: Context, source: String, engine: String, signal: CancellationSignal,
        identity: DiagramBackendIdentity, plan: DiagramFontPlan?,
        selectionMode: DiagramSelectionMode = DiagramSelectionMode.NONE,
        readerPaper: DiagramReaderPaper? = null): DiagramGraphic {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Diagram layout must run on a worker." }
        signal.throwIfCanceled()
        // Share Office's process cache owner; a second RenderCache could retire its live scratch.
        val module = DocRenderCore.moduleFor(context.applicationContext)
        signal.throwIfCanceled()
        // Original stays white. An atomically bound paint variant owns both SVG and paper.
        return DiagramRenderer.renderWithBackend(context, source, engine, signal,
            NativeDiagramProcess(module, identity, whiteRasterBackground = engine == "mermaid"), plan, selectionMode, readerPaper)
    }
}
