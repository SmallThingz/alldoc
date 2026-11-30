package app.smallthingz.alldoc.engine

import org.junit.Assert.*
import org.junit.Test

class DiagramTextDescriptionTest {
    @Test fun completeDescriptionKeepsAuthoredTextNestedGroupsAndEveryConnection() {
        val graph = FlowchartSemanticGraph(
            nodes = listOf(
                node("root", "Planning", kind = FlowchartNodeKind.GROUP),
                node("nested", "Checks", "root", FlowchartNodeKind.GROUP),
                node("a", "Draft", "nested"),
                node("collapsed", "Archived", "root", FlowchartNodeKind.COLLAPSED_GROUP),
                node("b", "Preview", "root"),
            ),
            edges = listOf(edge("e1", label = "review"), edge("e2", "root", "nested", end = FlowchartEdgeMarker.NONE)),
            title = "Publication", description = "Check before sharing.",
        )
        val text = available(graph)
        assertTrue(text.startsWith("Diagram text and connections\n"))
        assertTrue(text.contains("Title: Publication\nCheck before sharing.\n"))
        assertTrue(text.contains("- Planning (group)\n"))
        assertTrue(text.contains("- Checks (group), in Planning\n"))
        assertTrue(text.contains("- Draft, in Checks\n"))
        assertTrue(text.contains("- Archived (collapsed group), in Planning\n"))
        assertTrue(text.contains("- Preview, in Planning\n"))
        assertTrue(text.contains("- Draft points to Preview (review).\n"))
        assertTrue(text.contains("- Planning is connected to Checks.\n"))
        assertFalse(text.contains("root"))
        assertFalse(text.contains("nested"))
        assertFalse(text.contains("no parent"))
        assertFalse(text.contains("marker"))
        assertFalse(text.contains("item 1"))
    }

    @Test fun onlyPointMarkersDeclareDirectionAndBothEndpointMarkersStayDistinct() {
        for (start in FlowchartEdgeMarker.entries) for (end in FlowchartEdgeMarker.entries) {
            val graph = FlowchartSemanticGraph(listOf(node("a", "Draft"), node("b", "Preview")),
                listOf(edge("e", start = start, end = end)))
            val text = available(graph)
            val detail = "$start/$end: $text"
            when {
                start == FlowchartEdgeMarker.POINT && end == FlowchartEdgeMarker.POINT -> {
                    assertTrue(detail, text.contains("Draft and Preview point to each other"))
                    assertFalse(detail, text.contains(" points to "))
                }
                end == FlowchartEdgeMarker.POINT -> assertTrue(detail, text.contains("Draft points to Preview"))
                start == FlowchartEdgeMarker.POINT -> assertTrue(detail, text.contains("Preview points to Draft"))
                else -> {
                    assertFalse(detail, text.contains("points to"))
                    assertFalse(detail, text.contains("point to each other"))
                    assertTrue(detail, text.contains("Draft is connected to Preview"))
                }
            }
            if (start == FlowchartEdgeMarker.CIRCLE || start == FlowchartEdgeMarker.CROSS)
                assertTrue(detail, text.contains("a ${start.wireValue} at Draft"))
            if (end == FlowchartEdgeMarker.CIRCLE || end == FlowchartEdgeMarker.CROSS)
                assertTrue(detail, text.contains("a ${end.wireValue} at Preview"))
            assertFalse(detail, text.contains("none"))
            assertFalse(detail, text.contains("marker:"))
        }
    }

    @Test fun layoutOnlyParallelAndSelfConnectionsAreNotSilentlyDropped() {
        val text = available(FlowchartSemanticGraph(listOf(node("a", "Draft"), node("b", "Preview")), listOf(
            edge("first", label = "visible"),
            edge("spacing", label = "spacing", layoutOnly = true),
            edge("loop", "b", "b", start = FlowchartEdgeMarker.CROSS, end = FlowchartEdgeMarker.CIRCLE),
        )))
        assertTrue(text.contains("- Draft points to Preview (visible).\n"))
        assertTrue(text.contains("- Layout only: Draft points to Preview (spacing).\n"))
        assertTrue(text.contains("- Preview has a self-connection with a cross at the start and a circle at the end.\n"))
        for ((start, end, position) in listOf(
            Triple(FlowchartEdgeMarker.POINT, FlowchartEdgeMarker.NONE, "start"),
            Triple(FlowchartEdgeMarker.NONE, FlowchartEdgeMarker.POINT, "end"),
        )) {
            val self = available(FlowchartSemanticGraph(listOf(node("a", "Draft")),
                listOf(edge("e", "a", "a", start = start, end = end))))
            assertTrue(self.contains("Draft has a self-connection with an arrow at the $position."))
        }
    }

    @Test fun duplicateAndBlankLabelsHaveDistinctReferencesWithoutCollidingWithLiteralLabels() {
        val text = available(FlowchartSemanticGraph(listOf(
            node("a", "Draft"), node("b", "Draft"), node("literal", "Draft (node 1)"),
            node("blank", ""), node("literalBlank", "Unnamed node 4"),
            node("planning", "Planning", kind = FlowchartNodeKind.GROUP),
            node("literalGroup", "Planning (group)"), node("review", "Review", parent = "planning"),
            node("literalParent", "Review, in Planning"),
            node("saved", "Saved", kind = FlowchartNodeKind.COLLAPSED_GROUP),
            node("literalCollapsed", "Saved (collapsed group)"),
        ), listOf(edge("e1"), edge("e2", "literal", "blank"), edge("e3", "literalBlank", "a"),
            edge("e4", "planning", "literalGroup"), edge("e5", "review", "literalParent"),
            edge("e6", "saved", "literalCollapsed"))))
        assertTrue(text.contains("- Draft (node 1)\n"))
        assertTrue(text.contains("- Draft (node 2)\n"))
        assertTrue(text.contains("- Draft (node 1) (node 3)\n"))
        assertTrue(text.contains("- Unnamed node 4\n"))
        assertTrue(text.contains("- Unnamed node 4 (node 5)\n"))
        assertTrue(text.contains("Draft (node 1) points to Draft (node 2)."))
        assertTrue(text.contains("Draft (node 1) (node 3) points to Unnamed node 4."))
        assertTrue(text.contains("Unnamed node 4 (node 5) points to Draft (node 1)."))
        assertTrue(text.contains("- Planning (group 6)\n"))
        assertTrue(text.contains("- Planning (group) (node 7)\n"))
        assertTrue(text.contains("- Review (node 8), in Planning (group 6)\n"))
        assertTrue(text.contains("- Review, in Planning (node 9)\n"))
        assertTrue(text.contains("Planning (group 6) points to Planning (group) (node 7)."))
        assertTrue(text.contains("Review (node 8) points to Review, in Planning (node 9)."))
        assertTrue(text.contains("Saved (collapsed group 10) points to Saved (collapsed group) (node 11)."))
    }

    @Test fun unicodeAuthoredWhitespaceAndMultilineLabelsRemainReadable() {
        val label = "café 😀 e\u0301 العربية\r\nSecond \"line\"\twith \\ slash"
        val text = available(FlowchartSemanticGraph(listOf(
            node("private_source_id", label), node("a", "Review\nDraft"), node("b", "Review Draft"),
            node("literal", "Review Draft (node 2)"),
        ), listOf(edge("e1", "private_source_id", "a"), edge("e2"), edge("e3", "literal", "a")),
            title = "Heading\n第二行", description = "Description\r\nkeeps its lines."))
        assertTrue(text.contains("- café 😀 e\u0301 العربية\r\n  Second \"line\"\twith \\ slash\n"))
        assertTrue(text.contains("- Review\n  Draft (node 2)\n"))
        assertTrue(text.contains("- Review Draft (node 3)\n"))
        assertTrue(text.contains("- Review Draft (node 2) (node 4)\n"))
        assertTrue(text.contains("- café 😀 e\u0301 العربية Second \"line\" with \\ slash points to Review Draft (node 2).\n"))
        assertTrue(text.contains("- Review Draft (node 2) points to Review Draft (node 3).\n"))
        assertTrue(text.contains("- Review Draft (node 2) (node 4) points to Review Draft (node 2).\n"))
        assertFalse(text.contains("- Review\nDraft points to"))
        assertTrue(text.contains("Heading\n第二行"))
        assertTrue(text.contains("Description\r\nkeeps its lines."))
        assertFalse(text.contains("\\r\\nSecond"))
        assertFalse(text.contains("private_source_id"))
    }

    @Test fun duplicateNodeOrEdgeIdsAndEmptyIdsNeverProduceACompleteDescription() {
        invalid(FlowchartSemanticGraph(listOf(node("a"), node("a", "other")), emptyList()))
        invalid(FlowchartSemanticGraph(listOf(node("a"), node("b")), listOf(edge("e"), edge("e"))))
        invalid(FlowchartSemanticGraph(listOf(node("")), emptyList()))
        invalid(graph(connection = edge("")))
        // Node and connection IDs belong to separate namespaces; neither is presented as a label.
        assertTrue(available(graph(connection = edge("a"))).contains("a points to b."))
    }

    @Test fun missingEndpointsAndInvalidParentOwnershipRejectTheWholeGraph() {
        invalid(graph(connection = edge("e", "missing", "b")))
        invalid(graph(connection = edge("e", "a", "missing")))
        invalid(FlowchartSemanticGraph(listOf(node("a", parent = "missing")), emptyList()))
        invalid(FlowchartSemanticGraph(listOf(node("a"), node("b", parent = "a")), emptyList()))
        invalid(FlowchartSemanticGraph(listOf(node("a", kind = FlowchartNodeKind.COLLAPSED_GROUP),
            node("b", parent = "a")), emptyList()))
        invalid(FlowchartSemanticGraph(listOf(node("a", parent = "a", kind = FlowchartNodeKind.GROUP)), emptyList()))
    }

    @Test fun parentCyclesRejectWithoutReturningOtherwiseValidNodesOrEdges() {
        val nodes = listOf(node("a", parent = "b", kind = FlowchartNodeKind.GROUP),
            node("b", parent = "c", kind = FlowchartNodeKind.GROUP),
            node("c", parent = "a", kind = FlowchartNodeKind.GROUP), node("unrelated"))
        invalid(FlowchartSemanticGraph(nodes, listOf(edge("e", "unrelated", "a"))))
    }

    @Test fun aMaximumDepthGroupChainIsCompleteWithoutRecursiveExpansion() {
        val nodes = List(MAX_FLOWCHART_NODES) { index ->
            node("g$index", "Group $index", if (index == 0) null else "g${index - 1}", FlowchartNodeKind.GROUP)
        }
        val text = available(FlowchartSemanticGraph(nodes, emptyList()))
        assertTrue(text.contains("- Group 255 (group), in Group 254\n"))
        assertTrue(text.length <= MAX_DIAGRAM_DESCRIPTION_CHARS)
        invalid(FlowchartSemanticGraph(nodes.mapIndexed { index, node ->
            if (index == 0) node.copy(parentId = "g255") else node
        }, emptyList()))
    }

    @Test fun aggregateInputBudgetCountsHiddenIdsAndDoesNotBecomeAPerLabelLimit() {
        // Status available(9), one kind node(4), label X(1), and the ID use the full budget.
        val id = "i".repeat(MAX_FLOWCHART_INPUT_UNITS - 14)
        val graph = FlowchartSemanticGraph(listOf(node(id, "X")), emptyList())
        assertTrue(available(graph).contains("- X\n"))
        limited(graph.copy(nodes = listOf(node(id + "i", "X"))))
        limited(FlowchartSemanticGraph(emptyList(), emptyList(), "x".repeat(16_384), "y".repeat(16_384)))
    }

    @Test fun repeatedParentAndEndpointStringsParticipateInTheAggregateInputBudget() {
        val id = "g".repeat(12_000)
        val parent = node(id, "Group", kind = FlowchartNodeKind.GROUP)
        // Each scalar is short enough alone; repeated ownership and endpoint values are not free.
        limited(FlowchartSemanticGraph(listOf(parent, node("child", parent = id)),
            listOf(edge("e", id, "child"))))
    }

    @Test fun descriptionAtOutputLimitIsCompleteAndTheNextUnitIsUnavailable() {
        // Header29 + node heading17 + bullet/newline3 + no-connections16 =65 beyond the label.
        val label = "x".repeat(MAX_DIAGRAM_DESCRIPTION_CHARS - 65)
        val graph = FlowchartSemanticGraph(listOf(node("a", label)), emptyList())
        val text = available(graph)
        assertEquals(MAX_DIAGRAM_DESCRIPTION_CHARS, text.length)
        assertTrue(text.endsWith("\nNo connections.\n"))
        assertTrue(text.contains(label))
        limited(graph.copy(nodes = listOf(node("a", label + "x"))))
        // The two added continuation spaces are part of the exact same output budget.
        val multilineLabel = "x".repeat(MAX_DIAGRAM_DESCRIPTION_CHARS - 65 - 4) + "\nx"
        val multiline = graph.copy(nodes = listOf(node("a", multilineLabel)))
        val indented = available(multiline)
        assertEquals(MAX_DIAGRAM_DESCRIPTION_CHARS, indented.length)
        assertTrue(indented.endsWith("\n  x\nNo connections.\n"))
        limited(multiline.copy(nodes = listOf(node("a", multilineLabel + "x"))))
    }

    @Test fun outputExpansionNeverReturnsAPartialDescriptionAsAvailable() {
        val longNodes = listOf(node("a", "Draft ".repeat(150)), node("b", "Preview ".repeat(150)))
        // Repeating complete unique rendered labels can exceed output despite small graph input.
        // Do not invent abbreviations or return the first relationships as a complete description.
        limited(FlowchartSemanticGraph(longNodes, List(20) { edge("e$it") }))
        val text = available(FlowchartSemanticGraph(listOf(node("a", "Draft"), node("b", "Preview")),
            List(100) { edge("e$it") }))
        assertEquals(100, occurrences(text, "- Draft points to Preview.\n"))
    }

    @Test fun entityCountsAreBoundedBeforeBuildingIndexesOrDescriptions() {
        limited(FlowchartSemanticGraph(List(257) { node("n$it") }, emptyList()))
        val nodes = listOf(node("a"), node("b"))
        assertEquals(500, occurrences(available(FlowchartSemanticGraph(nodes, List(500) { edge("e$it") })),
            "- a points to b.\n"))
        limited(FlowchartSemanticGraph(nodes, List(501) { edge("e$it") }))
    }

    @Test fun unsupportedVersionsAndMalformedUtf16RemainUnavailable() {
        invalid(graph().copy(version = 2))
        invalid(FlowchartSemanticGraph(listOf(node("a", "\ud800")), emptyList()))
        invalid(FlowchartSemanticGraph(listOf(node("a", "\udc00")), emptyList()))
        assertTrue(available(FlowchartSemanticGraph(listOf(node("a", "😀")), emptyList())).contains("😀"))
    }

    @Test fun anEmptyAvailableGraphDoesNotInventNodesOrConnections() {
        assertEquals("Diagram text and connections\nNo nodes or connections.\n",
            available(FlowchartSemanticGraph(emptyList(), emptyList())))
    }

    private fun node(id: String, label: String = id, parent: String? = null,
        kind: FlowchartNodeKind = FlowchartNodeKind.NODE) = FlowchartSemanticNode(id, label, parent, kind)

    private fun edge(id: String, from: String = "a", to: String = "b", label: String = "",
        start: FlowchartEdgeMarker = FlowchartEdgeMarker.NONE,
        end: FlowchartEdgeMarker = FlowchartEdgeMarker.POINT, layoutOnly: Boolean = false) =
        FlowchartSemanticEdge(id, from, to, label, start, end, layoutOnly)

    private fun graph(connection: FlowchartSemanticEdge = edge("e")) =
        FlowchartSemanticGraph(listOf(node("a"), node("b")), listOf(connection))

    private fun available(graph: FlowchartSemanticGraph): String {
        val description = describeFlowchart(graph)
        assertTrue(description.toString(), description is DiagramTextDescription.Available)
        return (description as DiagramTextDescription.Available).text
    }

    private fun invalid(graph: FlowchartSemanticGraph) =
        assertEquals(DiagramTextDescription.Unavailable("invalid_graph"), describeFlowchart(graph))

    private fun limited(graph: FlowchartSemanticGraph) =
        assertEquals(DiagramTextDescription.Unavailable("limit_exceeded"), describeFlowchart(graph))

    private fun occurrences(text: String, fragment: String): Int {
        var count = 0
        var offset = 0
        while (true) {
            val found = text.indexOf(fragment, offset)
            if (found == -1) return count
            count++
            offset = found + fragment.length
        }
    }
}
