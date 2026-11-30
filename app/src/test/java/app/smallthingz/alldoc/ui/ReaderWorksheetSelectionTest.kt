package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.SheetCellRange
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.state.SheetPosition
import org.junit.Assert.*
import org.junit.Test

class ReaderWorksheetSelectionTest {
    @Test fun firstVisibleSelectionUsesOriginAcrossResizeHiddenBandsAndMerges() {
        val info = SheetInfo(3, "Visible", 5, 5, 5, 5, 80.0, 80.0)
        val merge = SheetCellRange(3, 1, 1, 3, 3)
        val geometry = SheetGeometry(info,
            rowEdges = doubleArrayOf(0.0, 0.0, 20.0, 20.0, 60.0, 80.0),
            columnEdges = doubleArrayOf(0.0, 0.0, 20.0, 20.0, 60.0, 80.0), merges = listOf(merge))
        // Hidden leading bands have no area; a covered merge resolves to its full range.
        assertEquals(merge, worksheetFirstVisibleCell(geometry, SheetPosition(3), WorksheetSize(1f, 1f)))
        val offset = SheetPosition(3, 20.0, 20.0, 2f)
        assertEquals(merge, worksheetFirstVisibleCell(geometry, offset, WorksheetSize(300f, 240f)))
        assertEquals(merge, worksheetFirstVisibleCell(geometry, offset, WorksheetSize(300f, 2400f)))
        assertEquals(SheetCellRange(3, 4, 4), worksheetFirstVisibleCell(geometry,
            SheetPosition(3, 60.0, 60.0), WorksheetSize(1f, 1f)))
        assertNull(worksheetFirstVisibleCell(geometry, SheetPosition(2), WorksheetSize(300f, 240f)))
        assertNull(worksheetFirstVisibleCell(geometry, SheetPosition(3), WorksheetSize(0f, 0f)))
        assertNull(worksheetFirstVisibleCell(geometry, SheetPosition(3, 80.0, 0.0), WorksheetSize(300f, 240f)))
        assertNull(worksheetFirstVisibleCell(geometry, SheetPosition(3, 0.0, Double.NaN), WorksheetSize(300f, 240f)))
    }

    @Test fun acceptedHandleDisplacementKeepsExclusiveEdgesGrabOffsetAndHiddenMergedBands() {
        val info = SheetInfo(0, "Hidden", 8, 6, 8, 6, 240.0, 280.0)
        val initial = SheetCellRange(0, 4, 1, 4, 2)
        val reached = SheetCellRange(0, 6, 3, 6, 4)
        val geometry = SheetGeometry(info,
            rowEdges = doubleArrayOf(0.0, 40.0, 80.0, 120.0, 160.0, 200.0, 200.0, 240.0, 280.0),
            columnEdges = doubleArrayOf(0.0, 40.0, 80.0, 120.0, 160.0, 200.0, 240.0),
            merges = listOf(initial, reached))
        val end = WorksheetSelectionHandle.END
        assertEquals(initial, worksheetSelectionDragCell(geometry, initial, end, WorksheetPoint.Zero, 3.0))
        assertEquals(initial, worksheetSelectionDragCell(geometry, initial, end, WorksheetPoint(-9f, -9f), 3.0))
        assertEquals(reached, worksheetSelectionDragCell(geometry, initial, end, WorksheetPoint(120f, 120f), 3.0))
        assertEquals(SheetCellRange(0, 4, 1, 6, 4), geometry.expandSelection(
            worksheetSelectionFixedCell(geometry, initial, end).bounds(reached)))
        assertEquals(initial, worksheetSelectionDragCell(geometry, initial, end, WorksheetPoint.Zero, 3.0))
        assertEquals(SheetCellRange(0, 3, 0), worksheetSelectionDragCell(geometry, initial,
            WorksheetSelectionHandle.START, WorksheetPoint(-120f, -120f), 3.0))
        // The ordinary cell hit-test still enters the next visible band at an exact boundary.
        assertEquals(SheetCellRange(0, 6, 3, 6, 4), worksheetCellAt(geometry,
            SheetPosition(0), WorksheetPoint.Zero, WorksheetSize(240f, 280f), WorksheetPoint(120f, 200f), 1.0))
    }

    @Test fun partialMergeMetadataGatesOnlyMulticellRangesAfterClosure() {
        val geometry = SheetGeometry(SheetInfo(0, "Partial", 10, 10, 4, 4, 1200.0, 280.0),
            merges = listOf(SheetCellRange(0, 1, 0, 1, 1)),
            omittedMergeBounds = SheetCellRange(0, 2, 0))
        assertTrue(geometry.canCopySelection(SheetCellRange(0, 2, 0))) // Native resolves one covered cell.
        assertFalse(geometry.canCopySelection(SheetCellRange(0, 2, 0, 2, 1)))
        assertTrue(geometry.canCopySelection(SheetCellRange(0, 1, 0, 1, 1))) // Fully known merge.
        assertTrue(geometry.canCopySelection(SheetCellRange(0, 6, 6, 7, 7)))
        assertFalse(geometry.canCopySelection(SheetCellRange(1, 0, 0)))
        val endpoints = SheetCellRange(0, 0, 1, 2, 2)
        assertTrue(geometry.canCopySelection(endpoints))
        assertFalse(geometry.canCopySelection(geometry.expandSelection(endpoints)))
        assertTrue(SheetGeometry(geometry.sheet).canCopySelection(SheetCellRange(0, 0, 0, 9, 9)))
        assertEquals(SheetCellRange(0, 2, 0), worksheetTextCell(geometry, SheetCellRange(0, 2, 0)))
        assertEquals(SheetCellRange(0, 1, 0), worksheetTextCell(geometry, SheetCellRange(0, 1, 0, 1, 1)))
        assertNull(worksheetTextCell(geometry, SheetCellRange(0, 6, 6, 7, 7)))
        val hiddenOrigin = SheetCellRange(0, 0, 0, 1, 1)
        val hidden = SheetGeometry(SheetInfo(0, "Hidden origin", 2, 2, 2, 2, 20.0, 20.0),
            rowEdges = doubleArrayOf(0.0, 0.0, 20.0), columnEdges = doubleArrayOf(0.0, 0.0, 20.0),
            merges = listOf(hiddenOrigin))
        assertEquals(SheetCellRange(0, 1, 1), worksheetTextCell(hidden, hiddenOrigin))
    }

    @Test fun cellRangesNormalizeAndEnforceCopyAndSheetBounds() {
        val reversed = SheetCellRange(3, 8, 6, 2, 1)
        assertEquals(SheetCellRange(3, 2, 1, 8, 6), reversed.normalized())
        assertEquals(SheetCellRange(3, 1, 0, 8, 6), reversed.bounds(SheetCellRange(3, 1, 0)))
        assertEquals(65_536L, SheetCellRange(3, 0, 0, 255, 255).checked().cellCount)
        assertThrows(IllegalArgumentException::class.java) {
            SheetCellRange(3, 0, 0, 256, 255).checked()
        }
        val info = SheetInfo(3, "Range", 20, 10, 5, 5, 100.0, 200.0)
        assertEquals(SheetCellRange(3, 0, 0, 19, 9), SheetCellRange(3, 0, 0, 19, 9).checked(info))
        assertThrows(IllegalArgumentException::class.java) { SheetCellRange(3, 0, 0, 20, 9).checked(info) }
        assertThrows(IllegalArgumentException::class.java) { SheetCellRange(2, 0, 0).checked(info) }
        assertEquals("plain 😀", worksheetCellText("plain 😀\n"))
        assertEquals("", worksheetCellText("\n"))
        assertEquals("A \"quoted\"\t😀\nnext\rline", worksheetCellText("\"A \"\"quoted\"\"\t😀\nnext\rline\"\n"))
        for (invalid in listOf("missing row terminator", "two\tcells\n", "two\nrows\n", "\"unclosed\n", "\"bad\"quote\"\n",
            "x".repeat(SheetCellRange.MAX_TEXT_BYTES) + "\n")) {
            assertThrows(IllegalArgumentException::class.java) { worksheetCellText(invalid) }
        }
    }

    @Test fun hitTestingUsesTheSamePanZoomEdgesAndResolvesMergedOrigins() {
        val info = SheetInfo(3, "Merged", 4, 3, 4, 3, 70.0, 70.0)
        val merge = SheetCellRange(3, 2, 2, 3, 2)
        val geometry = SheetGeometry(info, rowEdges = doubleArrayOf(0.0, 10.0, 10.0, 30.0, 70.0),
            columnEdges = doubleArrayOf(0.0, 20.0, 20.0, 70.0), merges = listOf(merge))
        val pose = SheetPosition(3, x = 5.0, y = 2.0, zoom = 2f)
        val origin = WorksheetPoint(40f, 30f)
        val viewport = WorksheetSize(300f, 240f)
        // Logical (30, 15), after pan at a 3 px/unit presentation scale.
        assertEquals(merge, worksheetCellAt(geometry, pose, origin, viewport, WorksheetPoint(115f, 69f), 1.5))
        // The duplicate hidden-column edge has no hit area; its boundary enters the next visible cell.
        assertEquals(merge, worksheetCellAt(geometry, pose, origin, viewport, WorksheetPoint(85f, 69f), 1.5))
        assertNull(worksheetCellAt(geometry, pose, origin, viewport, WorksheetPoint(39f, 69f), 1.5))
        assertNull(worksheetCellAt(geometry, pose, origin, viewport, WorksheetPoint(400f, 69f), 1.5))
    }

    @Test fun selectionBoundsAndHandlesRemainAttachedAcrossPanAndZoom() {
        val info = SheetInfo(1, "Cells", 20, 20, 20, 20, 2400.0, 560.0)
        val geometry = SheetGeometry(info)
        val selected = SheetCellRange(1, 2, 1, 4, 3)
        val bounds = worksheetSelectionBounds(geometry, SheetPosition(1, 60.0, 14.0, 2f),
            WorksheetPoint(44f, 28f), selected, 1.5)
        assertEquals(WorksheetRect(224f, 154f, 1304f, 406f), bounds)
        val pane = WorksheetRect(44f, 28f, 1400f, 800f)
        assertEquals(WorksheetSelectionHandle.START,
            worksheetSelectionHandle(bounds, WorksheetPoint(bounds.left + 3f, bounds.top + 4f), 24f, pane))
        assertEquals(WorksheetSelectionHandle.END,
            worksheetSelectionHandle(bounds, bounds.bottomRight - WorksheetPoint(4f, 3f), 24f, pane))
        assertNull(worksheetSelectionHandle(bounds, WorksheetPoint((bounds.left + bounds.right) / 2, (bounds.top + bounds.bottom) / 2), 24f, pane))
        assertEquals("B3:D5", worksheetSelectionLabel(selected))
    }

    @Test fun frozenPaneHandleOwnershipUsesTheTrueCornerEvenWhenItsHaloCrossesTheSeam() {
        val geometry = SheetGeometry(SheetInfo(0, "Frozen edges", 10, 10, 10, 10, 1000.0, 400.0,
            freezeRows = 2, freezeColumns = 1), rowHeight = 40.0, columnWidth = 100.0)
        val origin = WorksheetPoint(44f, 28f)
        val frozenCell = geometry.cellRange(1, 0)
        fun clip(pane: WorksheetPane) = WorksheetRect(origin.x + pane.left.toFloat(), origin.y + pane.top.toFloat(),
            origin.x + pane.right.toFloat(), origin.y + pane.bottom.toFloat())
        fun project(pose: SheetPosition, pane: WorksheetPane, range: SheetCellRange) =
            worksheetSelectionBounds(geometry, pose.copy(x = pane.x, y = pane.y), origin, range, 1.0)
        for (pose in listOf(SheetPosition(0), SheetPosition(0, 300.0, 120.0))) {
            val panes = worksheetPanes(geometry, pose.x, pose.y, 400.0, 200.0, true)
            val cornerPane = panes.single { it.left == 0.0 && it.top == 0.0 }
            val visibleEnds = panes.filter { pane -> worksheetSelectionCornerVisible(
                project(pose, pane, frozenCell).bottomRight, clip(pane), WorksheetSelectionHandle.END) }
            assertEquals("The frozen cell's exclusive end belongs only to its real corner pane", listOf(cornerPane), visibleEnds)
            val endpoint = project(pose, cornerPane, frozenCell).bottomRight
            val halo = WorksheetPoint(endpoint.x + 4f, endpoint.y + 4f)
            assertNotEquals("The handle halo really enters an adjacent pane", cornerPane,
                panes.paneAt((halo.x - origin.x).toDouble(), (halo.y - origin.y).toDouble()))
            val hits = panes.mapNotNull { pane ->
                worksheetSelectionHandle(project(pose, pane, frozenCell), halo, 24f, clip(pane))
            }
            assertEquals("Enumerated visible endpoints keep the frozen handle actionable across its halo", listOf(WorksheetSelectionHandle.END), hits)
        }
        val panes = worksheetPanes(geometry, 0.0, 0.0, 400.0, 200.0, true)
        val nextCell = geometry.cellRange(2, 1)
        val starts = panes.filter { pane -> worksheetSelectionCornerVisible(
            project(SheetPosition(0), pane, nextCell).topLeft, clip(pane), WorksheetSelectionHandle.START) }
        assertEquals("The next cell starts in the scrolling body, without a duplicate frozen handle",
            listOf(panes.single { it.left > 0.0 && it.top > 0.0 }), starts)

        val ordinaryPane = worksheetPanes(geometry, 0.0, 0.0, 400.0, 200.0, false).single()
        val offscreen = project(SheetPosition(0), ordinaryPane, geometry.cellRange(0, 4))
        val visibleClip = clip(ordinaryPane)
        val nearby = WorksheetPoint(visibleClip.right - 1f, visibleClip.top + 1f)
        assertTrue("The rejected endpoint is genuinely within the old24px hit radius",
            (nearby - offscreen.topLeft).getDistanceSquared() < 24f * 24f)
        assertFalse(worksheetSelectionCornerVisible(offscreen.topLeft, visibleClip, WorksheetSelectionHandle.START))
        assertNull("An offscreen cell must not acquire a pinned edge handle",
            worksheetSelectionHandle(offscreen, nearby, 24f, visibleClip))
    }

    @Test fun selectionGutterKeepsTheRealLastCellHandleInsideTheViewAtSheetEnd() {
        val geometry = SheetGeometry(SheetInfo(0, "Sheet end", 10, 10, 10, 10, 1000.0, 400.0), rowHeight = 40.0, columnWidth = 100.0)
        val outer = WorksheetSize(380f, 260f)
        val origin = WorksheetPoint(44f, 28f)
        val density = 1.5
        val radius = 7f * density.toFloat()
        val selectedBody = WorksheetSize(outer.width - origin.x - radius, outer.height - origin.y - radius)
        val requested = SheetPosition(0, geometry.sheet.width, geometry.sheet.height, 2f)
        fun clamp(body: WorksheetSize) = worksheetTransform(requested, geometry.sheet.width, geometry.sheet.height,
            body.width.toDouble(), body.height.toDouble(), density, 0.0, 0.0, 0.0, 0.0, 1f)
        val last = geometry.cellRange(9, 9)
        val withoutGutter = worksheetSelectionBounds(geometry,
            clamp(WorksheetSize(outer.width - origin.x, outer.height - origin.y)), origin, last, density)
        assertTrue("The original end clamp clips the right handle half", withoutGutter.right + radius > outer.width)
        assertTrue("The original end clamp clips the bottom handle half", withoutGutter.bottom + radius > outer.height)
        val pose = clamp(selectedBody)
        val bounds = worksheetSelectionBounds(geometry, pose, origin, last, density)
        val pane = WorksheetRect(origin.x, origin.y, origin.x + selectedBody.width, origin.y + selectedBody.height)
        assertEquals("The true last-cell edge stays on the body boundary", pane.right, bounds.right, .001f)
        assertEquals(pane.bottom, bounds.bottom, .001f)
        assertTrue("The gutter fits the complete raw handle without shifting it over cell text", bounds.right + radius <= outer.width + .001f &&
            bounds.bottom + radius <= outer.height + .001f)
        assertEquals(requested.zoom, pose.zoom, 0f)
        val scale = worksheetScale(pose.zoom, density)
        assertEquals(geometry.sheet.width, pose.x + selectedBody.width / scale, 1e-6)
        assertEquals(geometry.sheet.height, pose.y + selectedBody.height / scale, 1e-6)
        val halo = WorksheetPoint(bounds.right + radius / 2f, bounds.bottom + radius / 2f)
        assertTrue("The tested touch lies in the gutter, outside the cell viewport", halo.x > pane.right && halo.y > pane.bottom)
        assertEquals(WorksheetSelectionHandle.END, worksheetSelectionHandle(bounds, halo, 24f, pane))
    }

    @Test fun draggingEitherHandleIncludesTheMergedCellUnderThatEndpoint() {
        val info = SheetInfo(0, "Merge", 10, 10, 10, 10, 1200.0, 280.0)
        val merged = SheetCellRange(0, 1, 1, 2, 3)
        val geometry = SheetGeometry(info, merges = listOf(merged))
        val current = SheetCellRange(0, 5, 5, 7, 7)
        assertEquals(SheetCellRange(0, 1, 1, 7, 7),
            worksheetResizeSelection(geometry, current, merged, WorksheetSelectionHandle.START))
        assertEquals(SheetCellRange(0, 1, 1, 5, 5),
            worksheetResizeSelection(geometry, current, merged, WorksheetSelectionHandle.END))
        val fixed = worksheetSelectionFixedCell(geometry, current, WorksheetSelectionHandle.START)
        assertEquals(SheetCellRange(0, 7, 7), fixed)
        assertEquals(SheetCellRange(0, 7, 7, 9, 9), fixed.bounds(SheetCellRange(0, 9, 9)))
        assertEquals("B2:H8", worksheetSelectionLabel(SheetCellRange(0, 7, 7, 1, 1)))
    }

    @Test fun keyboardFocusSkipsHiddenBandsAroundMergedEndpoints() {
        val info = SheetInfo(0, "Hidden", 6, 6, 6, 6, 110.0, 90.0)
        val merged = SheetCellRange(0, 2, 2, 2, 4)
        val geometry = SheetGeometry(info,
            rowEdges = doubleArrayOf(0.0, 10.0, 10.0, 30.0, 30.0, 60.0, 90.0),
            columnEdges = doubleArrayOf(0.0, 20.0, 20.0, 50.0, 50.0, 80.0, 110.0),
            merges = listOf(merged))
        assertEquals(merged, geometry.cellRange(2, 2))
        val up = worksheetSelectionFocusStep(geometry, merged, -1, 0)
        val down = worksheetSelectionFocusStep(geometry, merged, 1, 0)
        assertEquals(SheetCellRange(0, 0, 2), up)
        assertEquals(SheetCellRange(0, 4, 2), down)
        assertEquals(SheetCellRange(0, 2, 0), worksheetSelectionFocusStep(geometry, merged, 0, -1))
        assertEquals(SheetCellRange(0, 2, 5), worksheetSelectionFocusStep(geometry, merged, 0, 1))
        assertEquals(SheetCellRange(0, 0, 0), worksheetSelectionFocusStep(geometry, SheetCellRange(0, 0, 0), -1, 0))
        assertEquals(SheetCellRange(0, 5, 5), worksheetSelectionFocusStep(geometry, SheetCellRange(0, 5, 5), 1, 0))
        assertEquals(SheetCellRange(0, 2, 2, 4, 4), merged.bounds(down))
    }

    @Test fun keyboardRevealTracksReachedMergeAtZoomButLeavesBlockedHiddenEdgeAlone() {
        val info = SheetInfo(0, "Reveal", 8, 8, 8, 8, 800.0, 240.0)
        val merged = SheetCellRange(0, 2, 3, 4, 5)
        val rows = DoubleArray(9) { it.toDouble() * 30.0 }
        val geometry = SheetGeometry(info, rowEdges = rows,
            columnEdges = DoubleArray(9) { it.toDouble() * 100.0 }, merges = listOf(merged))
        val viewport = WorksheetSize(180f, 120f) // 60 x 40 logical units at 2x zoom and 1.5 density.

        val reachedFromLeft = worksheetSelectionFocusStep(geometry, geometry.cellRange(2, 2), 0, 1)
        assertEquals(merged, reachedFromLeft)
        assertEquals(SheetPosition(0, 540.0, 40.0, 2f), worksheetSelectionRevealPosition(
            geometry, SheetPosition(0, 200.0, 40.0, 2f), geometry.cellRange(2, 2), reachedFromLeft,
            viewport, 1.5, 0, 1))
        assertEquals(SheetCellRange(0, 0, 0, 4, 5), geometry.cellRange(0, 0).bounds(reachedFromLeft))

        val reachedFromRight = worksheetSelectionFocusStep(geometry, geometry.cellRange(2, 6), 0, -1)
        assertEquals(merged, reachedFromRight)
        assertEquals(SheetPosition(0, 300.0, 110.0, 2f), worksheetSelectionRevealPosition(
            geometry, SheetPosition(0, 600.0, 110.0, 2f), geometry.cellRange(2, 6), reachedFromRight,
            viewport, 1.5, 0, -1))

        val reachedFromAbove = worksheetSelectionFocusStep(geometry, geometry.cellRange(1, 3), 1, 0)
        assertEquals(merged, reachedFromAbove)
        assertEquals(SheetPosition(0, 320.0, 110.0, 2f), worksheetSelectionRevealPosition(
            geometry, SheetPosition(0, 320.0, 30.0, 2f), geometry.cellRange(1, 3), reachedFromAbove,
            viewport, 1.5, 1, 0))
        val reachedFromBelow = worksheetSelectionFocusStep(geometry, geometry.cellRange(5, 3), -1, 0)
        assertEquals(merged, reachedFromBelow)
        assertEquals(SheetPosition(0, 520.0, 60.0, 2f), worksheetSelectionRevealPosition(
            geometry, SheetPosition(0, 520.0, 150.0, 2f), geometry.cellRange(5, 3), reachedFromBelow,
            viewport, 1.5, -1, 0))

        val ordinary = SheetGeometry(info.copy(width = 240.0), rowEdges = rows,
            columnEdges = DoubleArray(9) { it.toDouble() * 30.0 })
        val right = worksheetSelectionFocusStep(ordinary, ordinary.cellRange(2, 0), 0, 1)
        assertEquals(SheetPosition(0, 30.0, 60.0, 2f), worksheetSelectionRevealPosition(
            ordinary, SheetPosition(0, 180.0, 60.0, 2f), ordinary.cellRange(2, 0), right,
            viewport, 1.5, 0, 1))
        val left = worksheetSelectionFocusStep(ordinary, ordinary.cellRange(2, 7), 0, -1)
        assertEquals(SheetPosition(0, 150.0, 60.0, 2f), worksheetSelectionRevealPosition(
            ordinary, SheetPosition(0, 0.0, 60.0, 2f), ordinary.cellRange(2, 7), left,
            viewport, 1.5, 0, -1))
        val visible = SheetPosition(0, 0.0, 60.0, 2f)
        assertEquals(visible, worksheetSelectionRevealPosition(ordinary, visible,
            ordinary.cellRange(2, 0), right, viewport, 1.5, 0, 1))

        val hiddenTail = SheetGeometry(info.copy(width = 600.0), rowEdges = rows,
            columnEdges = doubleArrayOf(0.0, 100.0, 200.0, 300.0, 400.0, 500.0, 600.0, 600.0, 600.0))
        val blocked = hiddenTail.cellRange(2, 5)
        val unchanged = SheetPosition(0, 0.0, 0.0, 2f)
        val blockedStep = worksheetSelectionFocusStep(hiddenTail, blocked, 0, 1)
        assertEquals(blocked, blockedStep)
        assertSame(unchanged, worksheetSelectionRevealPosition(hiddenTail, unchanged, blocked, blockedStep,
            viewport, 1.5, 0, 1))
    }
    @Test fun interactiveRectangleIncludesAnInteriorMergeWhoseOriginIsOutsideTheEndpoints() {
        val merge = SheetCellRange(0, 1, 0, 1, 1) // A2:B2
        val geometry = SheetGeometry(SheetInfo(0, "Interior merge", 10, 10, 3, 3, 1200.0, 280.0),
            merges = listOf(merge))
        val explicit = SheetCellRange(0, 0, 1, 2, 2) // B1:C3
        val expanded = geometry.expandSelection(explicit)
        assertEquals(SheetCellRange(0, 0, 0, 2, 2), expanded)
        assertEquals(expanded, geometry.expandSelection(expanded))
        assertEquals(expanded, geometry.expandSelection(SheetCellRange(0, 2, 2, 0, 1)))
        assertEquals(explicit, explicit.checked()) // Explicit API rectangles are not broadened.
    }

    @Test fun interactiveMergeClosureIsTransitiveAndIndependentOfMergeOrder() {
        val merges = listOf(
            SheetCellRange(0, 1, 0, 1, 1), // A2:B2 adds A.
            SheetCellRange(0, 2, 0, 3, 0), // A3:A4 adds row 4.
            SheetCellRange(0, 3, 2, 3, 3), // C4:D4 adds D.
            SheetCellRange(0, 0, 3, 0, 4), // D1:E1 adds E.
        )
        val info = SheetInfo(0, "Transitive", 10, 10, 4, 5, 1200.0, 280.0)
        for (order in listOf(merges, merges.reversed())) {
            val geometry = SheetGeometry(info, merges = order)
            assertEquals(SheetCellRange(0, 0, 0, 3, 4),
                geometry.expandSelection(SheetCellRange(0, 0, 1, 2, 2)))
            val distant = SheetCellRange(0, 7, 7, 8, 8)
            assertEquals(distant, geometry.expandSelection(distant))
        }
    }

    @Test fun mergeClosureKeepsTheCompleteHighlightWhenItExceedsTheCopyLimit() {
        val geometry = SheetGeometry(SheetInfo(0, "Large merge", 300, 300, 256, 257, 36000.0, 8400.0),
            merges = listOf(SheetCellRange(0, 0, 0, 255, 255)))
        val selected = geometry.expandSelection(SheetCellRange(0, 0, 1, 255, 256))
        assertEquals(SheetCellRange(0, 0, 0, 255, 256), selected)
        assertTrue(selected.cellCount > SheetCellRange.MAX_CELLS)
        assertThrows(IllegalArgumentException::class.java) { selected.checked() }
    }

    @Test fun selectionOutsideKnownMergeBoundsSkipsAllMergeReadsAndKeepsOmittedCopyGuard() {
        val count = SheetGeometry.MAX_MERGES
        val info = SheetInfo(0, "Headers", count + 4, 20, count + 4, 20, 2400.0, (count + 4) * 28.0)
        val ranges = (0 until count).map { SheetCellRange(0, it + 2, 4, it + 2, 5) }.reversed()
        var reads = 0
        val counted = object : AbstractList<SheetCellRange>() {
            override val size: Int get() = ranges.size
            override fun get(index: Int): SheetCellRange { reads++; return ranges[index] }
        }
        val omitted = SheetCellRange(0, 1, 8, count + 2, 9)
        val geometry = SheetGeometry(info, merges = counted, omittedMergeBounds = omitted)
        reads = 0
        for (cell in listOf(SheetCellRange(0, 1, 4), SheetCellRange(0, count + 2, 4),
            SheetCellRange(0, 2, 3), SheetCellRange(0, 2, 6))) {
            assertEquals(cell, geometry.cellRange(cell.firstRow, cell.firstColumn))
            assertEquals(cell, geometry.expandSelection(cell))
        }
        val outside = SheetCellRange(0, count + 3, 7, count + 2, 2)
        assertEquals(outside.normalized(), geometry.expandSelection(outside))
        assertEquals(omitted, geometry.expandSelection(omitted))
        assertFalse(geometry.canCopySelection(omitted))
        assertEquals(0, reads)
        for (row in listOf(2, count + 1)) {
            val expected = SheetCellRange(0, row, 4, row, 5)
            for (column in 4..5) {
                assertEquals(expected, geometry.cellRange(row, column))
                assertEquals(expected, geometry.expandSelection(SheetCellRange(0, row, column)))
            }
        }
    }

    @Test fun rectangleInsideMergeEnvelopeRequiresActualIntersection() {
        val first = SheetCellRange(0, 1, 1, 3, 3)
        val last = SheetCellRange(0, 7, 7, 8, 8)
        val geometry = SheetGeometry(SheetInfo(0, "Corners", 12, 12, 9, 9, 1440.0, 336.0),
            merges = listOf(last, first))
        val gap = SheetCellRange(0, 4, 4, 6, 6)
        assertEquals(gap, geometry.expandSelection(gap))
        // Exactly one shared corner on the outermost row still includes the full first merge.
        val touches = SheetCellRange(0, 0, 3, 1, 5)
        assertEquals(SheetCellRange(0, 0, 1, 3, 5), geometry.expandSelection(touches))
    }

    @Test fun mergeClosureTraversesAFullBudgetNonoverlappingChain() {
        val count = SheetGeometry.MAX_MERGES
        val merges = (0 until count).map { row ->
            SheetCellRange(0, row, row % 2, row + 1, row % 2)
        }.reversed()
        val geometry = SheetGeometry(SheetInfo(0, "Chain", count + 1, 2, count + 1, 2,
            240.0, (count + 1) * 28.0), merges = merges)
        assertEquals(SheetCellRange(0, 0, 0, count, 1),
            geometry.expandSelection(SheetCellRange(0, 0, 0, 0, 1)))
    }

}
