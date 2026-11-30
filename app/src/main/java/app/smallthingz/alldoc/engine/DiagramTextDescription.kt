package app.smallthingz.alldoc.engine

/** Text and connections only: this does not describe visual color, style or shape. */
internal sealed interface DiagramTextDescription {
    data class Available(val text: String) : DiagramTextDescription
    data class Unavailable(val reason: String) : DiagramTextDescription
}

internal enum class FlowchartNodeKind(val wireValue: String) {
    NODE("node"), GROUP("group"), COLLAPSED_GROUP("collapsed-group")
}

internal enum class FlowchartEdgeMarker(val wireValue: String) {
    NONE("none"), POINT("point"), CIRCLE("circle"), CROSS("cross")
}

internal data class FlowchartSemanticNode(
    val id: String,
    val label: String,
    val parentId: String?,
    val kind: FlowchartNodeKind,
)

internal data class FlowchartSemanticEdge(
    val id: String,
    val start: String,
    val end: String,
    val label: String,
    val startMarker: FlowchartEdgeMarker,
    val endMarker: FlowchartEdgeMarker,
    val layoutOnly: Boolean,
)

/** Worker-owned input; the graph is not retained by the returned description. */
internal data class FlowchartSemanticGraph(
    val nodes: List<FlowchartSemanticNode>,
    val edges: List<FlowchartSemanticEdge>,
    val title: String? = null,
    val description: String? = null,
    val version: Int = 1,
)

internal const val MAX_FLOWCHART_NODES = 256
internal const val MAX_FLOWCHART_EDGES = 500
internal const val MAX_FLOWCHART_INPUT_UNITS = 32_768
internal const val MAX_DIAGRAM_DESCRIPTION_CHARS = 32_768

/** Every admitted entity is described, or the result explicitly says it is unavailable. */
internal fun describeFlowchart(graph: FlowchartSemanticGraph): DiagramTextDescription {
    fun invalid() = DiagramTextDescription.Unavailable("invalid_graph")
    fun limited() = DiagramTextDescription.Unavailable("limit_exceeded")
    if (graph.version != 1) return invalid()
    if (graph.nodes.size > MAX_FLOWCHART_NODES || graph.edges.size > MAX_FLOWCHART_EDGES) return limited()

    // Include every scalar string value in the available wire payload, including
    // marker/kind tokens and its status. JSON property names are not values.
    var inputUnits = "available".length
    var malformedText = false
    fun admit(value: String?): Boolean {
        if (value == null) return true
        if (value.length > MAX_FLOWCHART_INPUT_UNITS - inputUnits) return false
        inputUnits += value.length
        var offset = 0
        while (offset < value.length) {
            val char = value[offset++]
            if (char.isHighSurrogate()) {
                if (offset == value.length || !value[offset].isLowSurrogate()) malformedText = true
                else offset++
            } else if (char.isLowSurrogate()) malformedText = true
        }
        return true
    }
    if (!admit(graph.title) || !admit(graph.description)) return limited()
    for (node in graph.nodes) {
        if (!admit(node.id) || !admit(node.label) || !admit(node.parentId) || !admit(node.kind.wireValue)) return limited()
    }
    for (edge in graph.edges) {
        if (!admit(edge.id) || !admit(edge.start) || !admit(edge.end) || !admit(edge.label) ||
            !admit(edge.startMarker.wireValue) || !admit(edge.endMarker.wireValue)) return limited()
    }
    if (malformedText) return invalid()

    val indexById = HashMap<String, Int>(graph.nodes.size)
    for ((index, node) in graph.nodes.withIndex()) {
        if (node.id.isEmpty() || indexById.put(node.id, index) != null) return invalid()
    }
    val parents = IntArray(graph.nodes.size) { -1 }
    for ((index, node) in graph.nodes.withIndex()) {
        val parentId = node.parentId ?: continue
        val parent = indexById[parentId] ?: return invalid()
        if (parent == index || graph.nodes[parent].kind != FlowchartNodeKind.GROUP) return invalid()
        parents[index] = parent
    }
    // Iterative ownership validation avoids recursion even for a maximally deep group chain.
    val visited = IntArray(graph.nodes.size)
    val path = IntArray(graph.nodes.size)
    for (start in graph.nodes.indices) {
        if (visited[start] != 0) continue
        var cursor = start
        var length = 0
        while (cursor != -1 && visited[cursor] == 0) {
            visited[cursor] = 1
            path[length++] = cursor
            cursor = parents[cursor]
        }
        if (cursor != -1 && visited[cursor] == 1) return invalid()
        for (index in 0 until length) visited[path[index]] = 2
    }
    val edgeIds = HashSet<String>(graph.edges.size)
    for (edge in graph.edges) {
        if (edge.id.isEmpty() || !edgeIds.add(edge.id) || edge.start !in indexById || edge.end !in indexById) return invalid()
    }

    // Preserve complete rendered labels. Number only ambiguous/blank labels, then
    // resolve collisions with literal labels that happen to resemble a generated name.
    val referenceLabels = graph.nodes.map { flowchartReferenceText(it.label) }
    val labelCounts = HashMap<String, Int>()
    for (label in referenceLabels) labelCounts[label] = (labelCounts[label] ?: 0) + 1
    val numbered = BooleanArray(graph.nodes.size) { index ->
        val label = referenceLabels[index]
        label.isEmpty() || labelCounts.getValue(label) > 1
    }
    fun references() = graph.nodes.mapIndexed { index, node ->
        when {
            referenceLabels[index].isEmpty() -> "Unnamed ${node.kind.description()} ${index + 1}"
            numbered[index] -> "${referenceLabels[index]} (${node.kind.description()} ${index + 1})"
            else -> referenceLabels[index]
        }
    }
    var names = references()
    var presentations: List<String> = emptyList()
    while (true) {
        val items = ArrayList<String>(graph.nodes.size)
        var itemUnits = 0
        for ((index, node) in graph.nodes.withIndex()) {
            val rawItem = buildString {
                if (referenceLabels[index].isEmpty()) {
                    append(names[index])
                    if (node.label.isNotEmpty()) { append(": "); append(node.label) }
                } else {
                    append(node.label)
                    if (numbered[index]) append(" (${node.kind.description()} ${index + 1})")
                    else if (node.kind != FlowchartNodeKind.NODE) append(" (${node.kind.description()})")
                }
                val parent = parents[index]
                if (parent != -1) { append(", in "); append(names[parent]) }
            }
            val item = flowchartIndentedDetail(rawItem) ?: return limited()
            if (item.length > MAX_DIAGRAM_DESCRIPTION_CHARS - itemUnits) return limited()
            itemUnits += item.length
            items.add(item)
        }
        presentations = items
        val seen = HashMap<String, Int>()
        var collision = false
        var newlyNumbered = false
        for (index in names.indices) {
            for (value in arrayOf(names[index], presentations[index])) {
                val earlier = seen.putIfAbsent(flowchartReferenceText(value), index) ?: continue
                if (earlier == index) continue
                collision = true
                for (item in intArrayOf(earlier, index)) if (!numbered[item]) {
                    numbered[item] = true
                    newlyNumbered = true
                }
            }
        }
        if (!collision) break
        // Each retry numbers at least one additional node, so there are at most256.
        if (!newlyNumbered) return DiagramTextDescription.Unavailable("label_unavailable")
        names = references()
    }

    val out = FlowchartDescriptionWriter()
    out.append("Diagram text and connections\n")
    graph.title?.let { out.append("Title: "); out.append(it); out.append("\n") }
    graph.description?.let { out.append(it); out.append("\n") }
    if (graph.nodes.isEmpty()) out.append("No nodes or connections.\n")
    else {
        out.append("Nodes and groups\n")
        for (item in presentations) {
            out.append("- ")
            out.append(item)
            out.append("\n")
            if (out.exceededLimit) return limited()
        }
        if (graph.edges.isEmpty()) out.append("No connections.\n")
        else out.append("Connections\n")
    }
    for (edge in graph.edges) {
        val start = names[indexById.getValue(edge.start)]
        val end = names[indexById.getValue(edge.end)]
        out.append("- ")
        if (edge.layoutOnly) out.append("Layout only: ")
        if (edge.start == edge.end) {
            val markers = ArrayList<String>(2)
            edge.startMarker.presentDescription()?.let { markers.add("$it at the start") }
            edge.endMarker.presentDescription()?.let { markers.add("$it at the end") }
            out.append(start)
            if (markers.isEmpty()) out.append(" is connected to itself")
            else { out.append(" has a self-connection with "); out.append(markers.joinToString(" and ")) }
        } else {
            when {
                edge.startMarker == FlowchartEdgeMarker.POINT && edge.endMarker == FlowchartEdgeMarker.POINT -> {
                    out.append(start); out.append(" and "); out.append(end); out.append(" point to each other")
                }
                edge.startMarker == FlowchartEdgeMarker.POINT -> {
                    out.append(end); out.append(" points to "); out.append(start)
                }
                edge.endMarker == FlowchartEdgeMarker.POINT -> {
                    out.append(start); out.append(" points to "); out.append(end)
                }
                else -> { out.append(start); out.append(" is connected to "); out.append(end) }
            }
            val markers = ArrayList<String>(2)
            if (edge.startMarker == FlowchartEdgeMarker.CIRCLE || edge.startMarker == FlowchartEdgeMarker.CROSS)
                markers.add("${edge.startMarker.presentDescription()} at $start")
            if (edge.endMarker == FlowchartEdgeMarker.CIRCLE || edge.endMarker == FlowchartEdgeMarker.CROSS)
                markers.add("${edge.endMarker.presentDescription()} at $end")
            if (markers.isNotEmpty()) { out.append(", with "); out.append(markers.joinToString(" and ")) }
        }
        if (edge.label.isNotEmpty()) { out.append(" ("); out.append(edge.label); out.append(")") }
        out.append(".\n")
        if (out.exceededLimit) return limited()
    }
    return out.finish()?.let { DiagramTextDescription.Available(it) } ?: limited()
}

/** Reference wording is single-line; complete original label text remains in the detail list. */
private fun flowchartReferenceText(value: String): String {
    val text = StringBuilder(value.length)
    var separating = false
    for (char in value) {
        if (char.isWhitespace() || char == '\ufeff') separating = text.isNotEmpty()
        else {
            if (separating) text.append(' ')
            text.append(char)
            separating = false
        }
    }
    return text.toString()
}

/** Preserve every original character while indenting continuation lines, within the same output cap. */
private fun flowchartIndentedDetail(value: String): String? {
    val text = FlowchartDescriptionWriter()
    var begin = 0
    var offset = 0
    while (offset < value.length) {
        val char = value[offset]
        if (char == '\n' || char == '\r' || char == '\u2028' || char == '\u2029') {
            var end = offset + 1
            if (char == '\r' && end < value.length && value[end] == '\n') end++
            text.append(value.substring(begin, end))
            if (end < value.length) text.append("  ")
            if (text.exceededLimit) return null
            begin = end
            offset = end
        } else offset++
    }
    text.append(value.substring(begin))
    return text.finish()
}

private fun FlowchartNodeKind.description(): String = when (this) {
    FlowchartNodeKind.NODE -> "node"
    FlowchartNodeKind.GROUP -> "group"
    FlowchartNodeKind.COLLAPSED_GROUP -> "collapsed group"
}

private fun FlowchartEdgeMarker.presentDescription(): String? = when (this) {
    FlowchartEdgeMarker.NONE -> null
    FlowchartEdgeMarker.POINT -> "an arrow"
    FlowchartEdgeMarker.CIRCLE -> "a circle"
    FlowchartEdgeMarker.CROSS -> "a cross"
}

/** Never returns a prefix after exceeding the complete-description budget. */
private class FlowchartDescriptionWriter {
    private val text = StringBuilder()
    private var exceeded = false
    val exceededLimit: Boolean get() = exceeded

    fun append(value: String) {
        if (exceeded) return
        if (value.length > MAX_DIAGRAM_DESCRIPTION_CHARS - text.length) exceeded = true
        else text.append(value)
    }

    fun finish(): String? = if (exceeded) null else text.toString()
}
