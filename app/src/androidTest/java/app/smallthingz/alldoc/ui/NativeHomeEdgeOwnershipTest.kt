package app.smallthingz.alldoc.ui

import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import android.view.View
import android.view.ViewGroup
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.recyclerview.widget.RecyclerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.math.hypot
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real settling gestures must hand off only the pointer sequence that belongs to the pager. */
@RunWith(AndroidJUnit4::class)
class NativeHomeEdgeOwnershipTest {
    @get:Rule val persistence = ReaderActivityPersistenceRule()

    @Test fun edgeTabsAndTransitionsFollowMirroredTabOrder() {
        for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
            NativeHomeMotionFixture().use { fixture ->
                fixture.ui { home.layoutDirection = direction }
                fixture.await("the requested tab direction is laid out") {
                    home.layoutDirection == direction && !home.isLayoutRequested && library.isPointerInputAdmitted && !library.isLayoutRequested
                }
                val sign = if (direction == View.LAYOUT_DIRECTION_RTL) -1f else 1f
                fixture.ui {
                    assertTrue("Tab placement must establish the physical order",
                        (bounds(button("Library")).centerX() - bounds(button("Recents")).centerX()) * sign > 0f)
                }
                for (fromLibrary in listOf(true, false)) {
                    val pointer = beginSettling(fixture, library = fromLibrary)
                    val delta = (if (fromLibrary) 1f else -1f) * sign
                    move(fixture, pointer, dx = 96f * delta)
                    fixture.ui {
                        assertEquals("An inward claim cancels the collection before changing tabs",
                            MotionEvent.ACTION_CANCEL, pointer.target.pointerSequenceEndAction)
                        assertEquals(if (fromLibrary) 1 else 0, home.saveHomeState().getInt("tab"))
                        assertTrue(dispatch(MotionEvent.ACTION_UP, pointer.x + 144f * delta * density, pointer.y, pointer.downTime))
                        val incoming = if (fromLibrary) recent else library
                        assertTrue("The new tab must enter from its mirrored physical side", incoming.translationX * delta < 0f)
                    }
                    fixture.await("the selected tab settles and owns input") {
                        val selected = if (fromLibrary) recent else library
                        selected.isPointerInputAdmitted && selected.translationX == 0f && !selected.isLayoutRequested &&
                            home.saveHomeState().getInt("tab") == if (fromLibrary) 0 else 1
                    }
                }
                fixture.ui { assertUnchanged(1) }
            }
        }
    }

    @Test fun singleFingerDragAfterStoppingAFlingScrollsTheLibrary() {
        NativeHomeMotionFixture().use { fixture ->
            fixture.ui {
                val viewport = bounds(library)
                val x = viewport.centerX()
                val y = viewport.top + viewport.height() * .75f
                val drag = viewport.height() * .4f
                val now = SystemClock.uptimeMillis()
                val firstDown = now - 180
                val secondDown = now - 80
                fun touch(action: Int, down: Long, time: Long, atY: Float) {
                    val event = MotionEvent.obtain(down, time, action, x, atY, 0)
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    try { assertTrue(activity.dispatchTouchEvent(event)) } finally { event.recycle() }
                }

                val covers = densityDescription(library)
                assertTrue(library.fling(0, (2200f * density).roundToInt()))
                touch(MotionEvent.ACTION_DOWN, firstDown, firstDown, y)
                touch(MotionEvent.ACTION_UP, firstDown, firstDown + 15, y)
                val start = nativeHomeScrollPosition(library)
                touch(MotionEvent.ACTION_DOWN, secondDown, secondDown, y)
                touch(MotionEvent.ACTION_MOVE, secondDown, secondDown + 25, y - drag / 2)
                touch(MotionEvent.ACTION_MOVE, secondDown, secondDown + 50, y - drag)
                assertTrue("The second touch must move the list", nativeHomeScrollPosition(library) > start)
                touch(MotionEvent.ACTION_UP, secondDown, now, y - drag)
                assertEquals(covers, densityDescription(library))
                assertTrue(openedDocuments.isEmpty())
            }
        }
    }

    @Test fun geometryChangesRetireAnAcceptedEdgeGesture() {
        NativeHomeMotionFixture().use { fixture ->
            fixture.ui { home.layoutDirection = View.LAYOUT_DIRECTION_LTR }
            fixture.await("the initial left-to-right layout is admitted") {
                !home.isLayoutRequested && !library.isLayoutRequested && library.isPointerInputAdmitted
            }
            val directionChange = beginSettling(fixture)
            claim(fixture, directionChange)
            fixture.ui { home.layoutDirection = View.LAYOUT_DIRECTION_RTL }
            fixture.await("the mirrored layout settles without committing the old gesture") {
                !home.isLayoutRequested && !library.isLayoutRequested && library.isPointerInputAdmitted
            }
            end(fixture, directionChange, dx = 144f)
            fixture.ui { assertUnchanged(1); home.layoutDirection = View.LAYOUT_DIRECTION_LTR }
            fixture.await("the original direction is restored") {
                !home.isLayoutRequested && !library.isLayoutRequested && library.isPointerInputAdmitted
            }
            val resize = beginSettling(fixture)
            claim(fixture, resize)
            fixture.ui { home.layoutParams = home.layoutParams.apply { width = home.width - (16f * density).roundToInt() } }
            fixture.await("the narrower layout settles without committing the old gesture") {
                !home.isLayoutRequested && !library.isLayoutRequested && library.isPointerInputAdmitted
            }
            end(fixture, resize, dx = 144f)
            fixture.ui { assertUnchanged(1) }
        }
    }

    @Test fun settlingEdgeVerticalAndOutwardMotionRemainWithTheCollection() {
        NativeHomeMotionFixture().use { fixture ->
            val vertical = beginSettling(fixture)
            var beforeMove = 0
            fixture.ui { beforeMove = nativeHomeScrollPosition(vertical.target) }
            move(fixture, vertical, dx = 1f, dy = -96f)
            fixture.ui {
                assertTrue("A vertical edge drag must scroll the actual collection: ${snapshot()}",
                    nativeHomeScrollPosition(vertical.target) > beforeMove)
                assertTrue("Vertical movement must retain the child pointer", vertical.target.isPointerSequenceActive)
            }
            // A later horizontal turn cannot revive an edge candidate that already yielded vertically.
            move(fixture, vertical, dx = 144f, dy = -96f)
            end(fixture, vertical, dx = 144f, dy = -96f)
            fixture.ui {
                assertEquals(MotionEvent.ACTION_UP, vertical.target.pointerSequenceEndAction)
                assertUnchanged(1)
            }

            val outward = beginSettling(fixture)
            move(fixture, outward, dx = -48f)
            fixture.ui { assertTrue("Outward movement remains child-owned", outward.target.isPointerSequenceActive) }
            move(fixture, outward, dx = 144f)
            fixture.ui { assertTrue("Reversing direction cannot revive the yielded edge candidate", outward.target.isPointerSequenceActive) }
            end(fixture, outward, dx = 144f)
            fixture.ui {
                assertEquals(MotionEvent.ACTION_UP, outward.target.pointerSequenceEndAction)
                assertUnchanged(1)
            }
        }
    }

    @Test fun pinchAdditionalPointersAndCancellationCannotCommitAnEdgeTab() {
        NativeHomeMotionFixture().use { fixture ->
            val pinch = beginSettling(fixture)
            var initialColumns = 0
            lateinit var stroke: PinchStroke
            fixture.ui {
                initialColumns = (pinch.target.layoutManager as androidx.recyclerview.widget.StaggeredGridLayoutManager).spanCount
                assertEquals("Small document covers", densityDescription(pinch.target))
                stroke = pinchStroke(pinch)
            }
            pointers(fixture, pinch, POINTER_DOWN, 0f to 0f, stroke.initial)
            pointers(fixture, pinch, MotionEvent.ACTION_MOVE, 0f to 0f, stroke.begin)
            // The begin event initializes the detector's previous span. Only this subsequent
            // expansion supplies the real scale factor needed to enlarge the document covers.
            pointers(fixture, pinch, MotionEvent.ACTION_MOVE, 0f to 0f, stroke.expanded)
            pointers(fixture, pinch, POINTER_UP, 0f to 0f, stroke.expanded)
            move(fixture, pinch, dx = 144f)
            end(fixture, pinch, dx = 144f)
            fixture.await("a real pinch changes cover density without switching tabs") {
                densityDescription(pinch.target) == "Medium document covers"
            }
            fixture.ui {
                if (initialColumns > 2) assertTrue("The accepted density change must enlarge the real cover lanes",
                    (pinch.target.layoutManager as androidx.recyclerview.widget.StaggeredGridLayoutManager).spanCount < initialColumns)
                assertEquals("The pinch must finish through the native collection", MotionEvent.ACTION_UP, pinch.target.pointerSequenceEndAction)
                assertUnchanged(1)
            }

            val claimed = beginSettling(fixture)
            claim(fixture, claimed)
            pointers(fixture, claimed, POINTER_DOWN, 96f to 0f, 160f to 0f)
            pointers(fixture, claimed, MotionEvent.ACTION_MOVE, 112f to 0f, 176f to 0f)
            pointers(fixture, claimed, POINTER_UP, 112f to 0f, 176f to 0f)
            end(fixture, claimed, dx = 160f)
            fixture.ui { assertUnchanged(1) }

            val cancelled = beginSettling(fixture)
            claim(fixture, cancelled)
            fixture.ui {
                dispatch(MotionEvent.ACTION_CANCEL, cancelled.x + 96f * density, cancelled.y, cancelled.downTime)
                // A retained release after cancellation must not resurrect the old owner.
                dispatch(MotionEvent.ACTION_UP, cancelled.x + 160f * density, cancelled.y, cancelled.downTime)
                assertUnchanged(1)
            }
        }
    }

    @Test fun ownerLossAndTheHeaderOpenControlCannotCommitAStaleEdgeTab() {
        NativeHomeMotionFixture().use { fixture ->
            val covered = beginSettling(fixture)
            claim(fixture, covered)
            fixture.ui {
                acceptInput = false
                dispatch(MotionEvent.ACTION_MOVE, covered.x + 112f * density, covered.y, covered.downTime)
                acceptInput = true
                dispatch(MotionEvent.ACTION_UP, covered.x + 160f * density, covered.y, covered.downTime)
                assertUnchanged(1)
            }

            val inactive = beginSettling(fixture)
            claim(fixture, inactive)
            fixture.ui {
                state = state.copy(active = false)
                home.render(state)
                assertFalse(library.isPointerInputAdmitted)
                dispatch(MotionEvent.ACTION_MOVE, inactive.x + 112f * density, inactive.y, inactive.downTime)
                state = state.copy(active = true)
                home.render(state)
                dispatch(MotionEvent.ACTION_UP, inactive.x + 160f * density, inactive.y, inactive.downTime)
                assertUnchanged(1)
            }

            val detached = beginSettling(fixture)
            claim(fixture, detached)
            fixture.ui {
                val parent = home.parent as ViewGroup
                val index = parent.indexOfChild(home)
                val params = home.layoutParams
                parent.removeView(home)
                assertFalse("The real owner must cross View detachment", home.isAttachedToWindow)
                parent.addView(home, index, params)
            }
            fixture.await("the same Home has reattached without a new pointer DOWN") {
                home.isAttachedToWindow && library.isPointerInputAdmitted && !home.isLayoutRequested && !library.isLayoutRequested
            }
            fixture.ui {
                dispatch(MotionEvent.ACTION_UP, detached.x + 160f * density, detached.y, detached.downTime)
                assertUnchanged(1)
                assertTrue(button("Recents").performClick())
            }
            fixture.await("Recents owns input before the header Open gesture") {
                recent.isPointerInputAdmitted && !recent.isLayoutRequested && !recent.isComputingLayout &&
                    home.saveHomeState().getInt("tab") == 0
            }
            val headerOpen = beginSettling(fixture, library = false, onOpen = true)
            move(fixture, headerOpen, dx = -144f)
            end(fixture, headerOpen, dx = -144f)
            fixture.ui {
                assertFalse("An Open-origin drag must not become a collection pointer", headerOpen.target.isPointerSequenceActive)
                assertUnchanged(0)
                val open = bounds(button("Open"))
                val time = SystemClock.uptimeMillis()
                assertTrue(dispatch(MotionEvent.ACTION_DOWN, open.centerX(), open.centerY(), time))
                assertTrue(dispatch(MotionEvent.ACTION_UP, open.centerX(), open.centerY(), time))
            }
            fixture.await("the header Open action accepts its own ordinary tap") { openCount == 1 }
            fixture.ui {
                assertEquals(0, home.saveHomeState().getInt("tab"))
                assertTrue(openedDocuments.isEmpty())
                assertTrue(openedRecent.isEmpty())
                assertEquals("kept query", filteredQuery)
            }
        }
    }

    private data class Pointer(
        val target: NativeHomeCollectionView,
        val x: Float,
        val y: Float,
        val downTime: Long,
    )

    /** Witness a moving native fling, then dispatch DOWN in the same admitted UI turn. */
    private fun beginSettling(fixture: NativeHomeMotionFixture, library: Boolean = true, onOpen: Boolean = false): Pointer {
        lateinit var target: NativeHomeCollectionView
        var initialOffset = 0
        fixture.await("the collection is ready for a real fling") {
            val candidate = if (library) this.library else recent
            candidate.isPointerInputAdmitted && !candidate.isLayoutRequested && !candidate.isComputingLayout &&
                candidate.canScrollVertically(1)
        }
        fixture.ui {
            target = if (library) this.library else recent
            initialOffset = nativeHomeScrollPosition(target)
            assertTrue("A real native fling must start: ${snapshot()}", target.fling(0, (2200f * density).roundToInt()))
            assertEquals("The fixture must exercise RecyclerView's SETTLING branch", RecyclerView.SCROLL_STATE_SETTLING, target.scrollState)
        }
        var pointer: Pointer? = null
        fixture.await("the fling moves before an owned settling DOWN") {
            if (target.scrollState != RecyclerView.SCROLL_STATE_SETTLING || !target.isPointerInputAdmitted ||
                target.isLayoutRequested || target.isComputingLayout || home.isLayoutRequested ||
                nativeHomeScrollPosition(target) <= initialOffset) false
            else {
                val area = bounds(target)
                val fromLeft = library != (home.layoutDirection == View.LAYOUT_DIRECTION_RTL)
                val openArea = if (onOpen) bounds(button("Open")) else null
                val x = openArea?.centerX() ?: if (fromLeft) area.left + 24f * density else area.right - 24f * density
                val y = openArea?.centerY() ?: (area.top + area.height() * .45f)
                if (onOpen) {
                    assertFalse("Header Open must begin outside the collection hit area", area.contains(x, y))
                    assertFalse("The joined Settings action must not own Open's point", bounds(button("Settings")).contains(x, y))
                }
                val next = Pointer(target, x, y, SystemClock.uptimeMillis())
                assertTrue("The owned Activity must receive settling DOWN: ${snapshot()}", dispatch(MotionEvent.ACTION_DOWN, x, y, next.downTime))
                if (onOpen) assertFalse("The Open control must own its DOWN", target.isPointerSequenceActive)
                else {
                    assertTrue("The actual collection must own settling DOWN", target.isPointerSequenceActive)
                    assertEquals("Native settling DOWN must retain its DRAGGING/click-suppression behavior",
                        RecyclerView.SCROLL_STATE_DRAGGING, target.scrollState)
                }
                pointer = next
                true
            }
        }
        return requireNotNull(pointer)
    }

    private fun move(fixture: NativeHomeMotionFixture, pointer: Pointer, dx: Float = 0f, dy: Float = 0f) {
        SystemClock.sleep(16)
        fixture.ui {
            assertTrue("The owned MOVE must be delivered: ${snapshot()}",
                dispatch(MotionEvent.ACTION_MOVE, pointer.x + dx * density, pointer.y + dy * density, pointer.downTime))
        }
    }

    private fun end(fixture: NativeHomeMotionFixture, pointer: Pointer, dx: Float = 0f, dy: Float = 0f) {
        SystemClock.sleep(16)
        fixture.ui {
            assertTrue("The owned UP must be delivered: ${snapshot()}",
                dispatch(MotionEvent.ACTION_UP, pointer.x + dx * density, pointer.y + dy * density, pointer.downTime))
        }
    }

    private fun claim(fixture: NativeHomeMotionFixture, pointer: Pointer) {
        move(fixture, pointer, dx = 96f)
        fixture.ui {
            assertFalse("An inward edge claim must revoke the child pointer", pointer.target.isPointerSequenceActive)
            assertEquals("Normal ViewGroup arbitration must cancel the child", MotionEvent.ACTION_CANCEL, pointer.target.pointerSequenceEndAction)
            assertEquals("The tab is committed only by an eligible release", 1, home.saveHomeState().getInt("tab"))
        }
    }

    private fun pointers(fixture: NativeHomeMotionFixture, pointer: Pointer, action: Int, vararg offsets: Pair<Float, Float>) {
        SystemClock.sleep(16)
        fixture.ui {
            assertTrue("The owned multi-pointer event must be delivered: ${snapshot()}", dispatchPointers(action,
                offsets.map { (dx, dy) -> pointer.x + dx * density to pointer.y + dy * density }, pointer.downTime))
        }
    }

    private fun NativeHomeMotionFixture.assertUnchanged(tab: Int) {
        assertEquals("Rejected ownership must not commit a tab: ${snapshot()}", tab, home.saveHomeState().getInt("tab"))
        assertEquals("Rejected gestures must not click Open", 0, openCount)
        assertTrue("Rejected gestures must not open a Library document", openedDocuments.isEmpty())
        assertTrue("Rejected gestures must not open a recent document", openedRecent.isEmpty())
        assertEquals("Rejected gestures must preserve the filter", "kept query", filteredQuery)
    }

    private data class PinchStroke(
        val initial: Pair<Float, Float>,
        val begin: Pair<Float, Float>,
        val expanded: Pair<Float, Float>,
    )

    /** Keep both actual pointers inside the collection and grow again after native scale begins. */
    private fun NativeHomeMotionFixture.pinchStroke(pointer: Pointer): PinchStroke {
        val visible = requireNotNull(nativeHomeBounds(pointer.target))
        assertTrue("The first pinch pointer must remain inside the visible collection", visible.contains(pointer.x, pointer.y))
        val margin = 8f * density
        val right = (visible.right - margin - pointer.x).coerceAtLeast(0f)
        val below = (visible.bottom - margin - pointer.y).coerceAtLeast(0f)
        val above = (pointer.y - visible.top - margin).coerceAtLeast(0f)
        val vertical = if (below >= above) below else -above
        val available = hypot(right.toDouble(), vertical.toDouble()).toFloat()
        val configuration = ViewConfiguration.get(pointer.target.context)
        val spanSlop = configuration.scaledTouchSlop * 2f
        val initial = 16f * density
        val begin = if (Build.VERSION.SDK_INT >= 29) {
            maxOf(configuration.scaledMinimumScalingSpan + 1f, initial + spanSlop + 1f)
        } else {
            // API 28 has no public minimum-span getter. Observe a fresh public framework
            // detector locally; no private resource, field, or application input is changed.
            observeScaleBegin(pointer.target, initial, available / 1.35f, spanSlop)
        }
        val expanded = begin * 1.35f
        assertTrue("The visible collection must fit scale begin and subsequent 1.35x expansion: " +
            "initial=$initial begin=$begin expanded=$expanded available=$available bounds=$visible", expanded <= available)
        val unitX = if (expanded <= right) 1f else right / available
        val unitY = if (expanded <= right) 0f else vertical / available
        fun offset(span: Float): Pair<Float, Float> {
            val offset = unitX * span / density to unitY * span / density
            assertTrue("Every delivered pinch point must remain in its owned viewport",
                visible.contains(pointer.x + offset.first * density, pointer.y + offset.second * density))
            return offset
        }
        return PinchStroke(offset(initial), offset(begin), offset(expanded))
    }

    /** API-28-only calibration using public callbacks; the actual assertion still drives Home. */
    private fun observeScaleBegin(target: NativeHomeCollectionView, initial: Float, maximum: Float, spanSlop: Float): Float {
        assertTrue("The viewport must allow movement beyond native span slop", maximum > initial + spanSlop)
        var beganAt: Float? = null
        val detector = ScaleGestureDetector(target.context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                beganAt = detector.currentSpan
                return true
            }
            override fun onScale(detector: ScaleGestureDetector) = true
        })
        val downTime = SystemClock.uptimeMillis()
        var sequence = 0L
        var count = 1
        var current = initial
        fun probe(action: Int) {
            val properties = Array(count) { index -> MotionEvent.PointerProperties().apply {
                id = index; toolType = MotionEvent.TOOL_TYPE_FINGER
            } }
            val coordinates = Array(count) { index -> MotionEvent.PointerCoords().apply {
                x = if (index == 0) 0f else current; y = 0f; pressure = 1f; size = 1f
            } }
            val event = MotionEvent.obtain(downTime, downTime + sequence++ * 16, action, count,
                properties, coordinates, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            try { detector.onTouchEvent(event) } finally { event.recycle() }
        }
        try {
            probe(MotionEvent.ACTION_DOWN)
            count = 2
            probe(POINTER_DOWN)
            while (beganAt == null && current < maximum) {
                current = minOf(maximum, current + spanSlop + 1f)
                probe(MotionEvent.ACTION_MOVE)
            }
            return requireNotNull(beganAt) {
                "Native scale did not begin within the viewport's expansion budget: maximum=$maximum spanSlop=$spanSlop"
            }
        } finally { probe(MotionEvent.ACTION_CANCEL) }
    }

    private fun densityDescription(target: NativeHomeCollectionView): String? {
        val node = target.createAccessibilityNodeInfo()
        return try { AccessibilityNodeInfoCompat.wrap(node).stateDescription?.toString() }
        finally { @Suppress("DEPRECATION") node.recycle() }
    }

    private companion object {
        const val POINTER_DOWN = MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        const val POINTER_UP = MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
    }
}
